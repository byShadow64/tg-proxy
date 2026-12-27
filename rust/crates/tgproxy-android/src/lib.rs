//! JNI entry points for the Android runtime and its instrumentation probe.

use std::ffi::c_void;
use std::io;
use std::net::{Ipv4Addr, SocketAddr};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::atomic::{AtomicI64, Ordering::Relaxed};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use tgproxy_core::{ProxyConfig, ProxyServer, ProxyStats};
use tokio::runtime::{Builder, Handle};
use tokio::sync::watch;
use zeroize::Zeroizing;

const FAILED: i32 = -1;
const ALREADY_RUNNING: i32 = -2;
const INVALID_CONFIGURATION: i32 = -3;
const PORT_UNAVAILABLE: i32 = -4;
const PROBE: i64 = 0;
const RUNTIME_SHUTDOWN_GRACE: Duration = Duration::from_millis(250);
const COUNTER_COUNT: usize = 10;

type JniEnv = *mut *const JniArrayFunctions;

// JNI specifies GetArrayLength and SetLongArrayRegion at offsets 171 and 212.
// The intervening entries are pointers and are never called or inspected here.
#[repr(C)]
struct JniArrayFunctions {
    before_get_array_length: [*const c_void; 171],
    get_array_length: unsafe extern "system" fn(JniEnv, *mut c_void) -> i32,
    before_set_long_array_region: [*const c_void; 40],
    set_long_array_region: unsafe extern "system" fn(JniEnv, *mut c_void, i32, i32, *const i64),
}

struct RunningProxy {
    generation: i64,
    shutdown: watch::Sender<bool>,
    network: watch::Sender<u64>,
    routes: watch::Sender<u64>,
    worker: JoinHandle<io::Result<()>>,
    stats: Arc<ProxyStats>,
    runtime_handle: Handle,
}

static PROXY: Mutex<Option<RunningProxy>> = Mutex::new(None);
static NEXT_GENERATION: AtomicI64 = AtomicI64::new(1);

fn start(config: ProxyConfig, generation: i64) -> Result<u16, i32> {
    let mut proxy = PROXY.lock().map_err(|_| FAILED)?;
    if proxy.is_some() {
        return Err(ALREADY_RUNNING);
    }
    let (port, running) = bind(config, generation)?;
    *proxy = Some(running);
    Ok(port)
}

fn bind(config: ProxyConfig, generation: i64) -> Result<(u16, RunningProxy), i32> {
    let runtime = Builder::new_current_thread()
        .enable_all()
        .build()
        .map_err(|_| FAILED)?;
    let server = runtime
        .block_on(ProxyServer::bind(config))
        .map_err(|error| match error.kind() {
            io::ErrorKind::AddrInUse | io::ErrorKind::PermissionDenied => PORT_UNAVAILABLE,
            _ => FAILED,
        })?;
    let port = server.local_addr().map_err(|_| FAILED)?.port();
    let stats = server.stats();
    let (shutdown, receiver) = watch::channel(false);
    let (network, network_changes) = watch::channel(0);
    let (routes, route_changes) = watch::channel(0);
    let finished = shutdown.clone();
    let runtime_handle = runtime.handle().clone();
    let worker = thread::Builder::new()
        .name("tgproxy-android".into())
        .spawn(move || {
            let result = catch_unwind(AssertUnwindSafe(|| {
                runtime.block_on(server.run_with_route_changes(
                    receiver,
                    network_changes,
                    route_changes,
                ))
            }));
            finished.send_replace(true);
            // Listener and session teardown is complete. System DNS calls may outlast
            // their cancelled tasks, so they cannot keep the foreground service waiting.
            runtime.shutdown_timeout(RUNTIME_SHUTDOWN_GRACE);
            result.unwrap_or_else(|_| Err(io::Error::other("proxy worker stopped")))
        })
        .map_err(|_| FAILED)?;
    Ok((
        port,
        RunningProxy {
            generation,
            shutdown,
            network,
            routes,
            worker,
            stats,
            runtime_handle,
        },
    ))
}

fn stop(generation: i64) -> i32 {
    let Ok(mut proxy) = PROXY.lock() else {
        return FAILED;
    };
    let Some(running) = proxy.take_if(|running| running.generation == generation) else {
        return 0;
    };
    running.shutdown.send_replace(true);
    if matches!(running.worker.join(), Ok(Ok(()))) {
        0
    } else {
        FAILED
    }
}

fn with_running<R>(generation: i64, read: impl FnOnce(&RunningProxy) -> R) -> Option<R> {
    let proxy = PROXY.lock().ok()?;
    let running = proxy.as_ref()?;
    (running.generation == generation && !*running.shutdown.borrow()).then(|| read(running))
}

// The VM supplies the current thread's JNI interface and a local long[] reference.
// Copy the native counters before entering the VM with no proxy locks held.
unsafe fn write_snapshot(env: *mut c_void, generation: i64, counters: *mut c_void) -> i32 {
    let env = env.cast::<*const JniArrayFunctions>();
    if env.is_null() || counters.is_null() {
        return FAILED;
    }
    let length = COUNTER_COUNT as i32;
    // SAFETY: The caller guarantees a valid JNI interface and long[] reference.
    let functions = unsafe { &**env };
    if unsafe { (functions.get_array_length)(env, counters) } != length {
        return FAILED;
    }
    let Some(stats) = with_running(generation, |run| run.stats.snapshot()) else {
        return FAILED;
    };
    // Counter order matches the Android bridge.
    let values: [i64; COUNTER_COUNT] = [
        stats.active,
        stats.accepted,
        stats.bytes_up,
        stats.bytes_down,
        stats
            .websocket_connections
            .saturating_sub(stats.relay_connections)
            .saturating_sub(stats.worker_connections)
            .saturating_add(stats.tcp_connections),
        stats
            .relay_connections
            .saturating_add(stats.worker_connections),
        stats.denied,
        stats.invalid_handshakes,
        stats.upstream_failures,
        stats.reply_bytes,
    ]
    .map(|value| i64::try_from(value).unwrap_or(i64::MAX));
    // SAFETY: The array length was checked and the VM copies the complete buffer.
    unsafe { (functions.set_long_array_region)(env, counters, 0, length, values.as_ptr()) };
    0
}

// The low byte holds the number of sockets (max 64). The remaining positive
// bits identify changes in successful local handshakes, including a new
// session replacing a closed one between two reads of the same socket count.
fn activity_state(active: u64, validated: u64) -> i32 {
    if active > 64 {
        return FAILED;
    }
    ((validated & 0x7f_ffff) << 8 | active) as i32
}

fn await_activity(generation: i64, known: i32) -> i32 {
    let Some((mut activity, mut validated, mut shutdown, runtime)) =
        with_running(generation, |run| {
            (
                run.stats.subscribe_activity(),
                run.stats.subscribe_validated(),
                run.shutdown.subscribe(),
                run.runtime_handle.clone(),
            )
        })
    else {
        return FAILED;
    };
    let current = activity_state(activity.current(), validated.current());
    if current != known {
        return current;
    }
    // The Rust worker runs the runtime; this Java thread only awaits a watch notification.
    runtime.block_on(async {
        tokio::select! {
            biased;
            _ = shutdown.wait_for(|requested| *requested) => return FAILED,
            next = activity.changed() => if next.is_none() { return FAILED; },
            next = validated.changed() => if next.is_none() { return FAILED; },
        }
        activity_state(activity.current(), validated.current())
    })
}

fn decode_secret(high: i64, low: i64) -> Zeroizing<[u8; 16]> {
    let mut secret = Zeroizing::new([0; 16]);
    secret[..8].copy_from_slice(&high.to_be_bytes());
    secret[8..].copy_from_slice(&low.to_be_bytes());
    secret
}

fn start_android(port: i32, maximum: i32, high: i64, low: i64) -> Result<i64, i32> {
    let port = u16::try_from(port)
        .ok()
        .filter(|value| *value != 0)
        .ok_or(INVALID_CONFIGURATION)?;
    let maximum = usize::try_from(maximum)
        .ok()
        .filter(|value| (1..=64).contains(value))
        .ok_or(INVALID_CONFIGURATION)?;
    let secret = decode_secret(high, low);
    let address = SocketAddr::from((Ipv4Addr::LOCALHOST, port));
    let config = ProxyConfig::telegram_direct(address, *secret)
        .and_then(|config| config.with_connection_limits(maximum, maximum))
        .map_err(|_| INVALID_CONFIGURATION)?
        .with_android_websocket();
    let generation = NEXT_GENERATION
        .try_update(Relaxed, Relaxed, |value| value.checked_add(1))
        .map_err(|_| FAILED)?;
    start(config, generation)?;
    Ok(generation)
}

// The probe and the production bridge share the same local listener and statistics.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_byshadow64_tgproxy_RustProxyInstrumentedTest_nativeStart(
    _env: *mut c_void,
    _test: *mut c_void,
    secret_high: i64,
    secret_low: i64,
) -> i32 {
    catch_unwind(|| {
        let secret = decode_secret(secret_high, secret_low);
        let address = SocketAddr::from((Ipv4Addr::LOCALHOST, 0));
        ProxyConfig::telegram_direct(address, *secret)
            .map_err(|_| INVALID_CONFIGURATION)
            .and_then(|config| start(config, PROBE))
            .map_or_else(|error| error, i32::from)
    })
    .unwrap_or(FAILED)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_byshadow64_tgproxy_RustProxyInstrumentedTest_nativeStop(
    _env: *mut c_void,
    _test: *mut c_void,
) -> i32 {
    catch_unwind(|| stop(PROBE)).unwrap_or(FAILED)
}

#[unsafe(no_mangle)]
/// # Safety
/// Called by the JVM with its current JNI interface and a local long[] reference.
pub unsafe extern "system" fn Java_io_github_byshadow64_tgproxy_RustProxyInstrumentedTest_nativeSnapshot(
    env: *mut c_void,
    _test: *mut c_void,
    counters: *mut c_void,
) -> i32 {
    catch_unwind(|| unsafe { write_snapshot(env, PROBE, counters) }).unwrap_or(FAILED)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_byshadow64_tgproxy_core_RustProxyBridge_nativeAbiVersion(
    _env: *mut c_void,
    _bridge: *mut c_void,
) -> i32 {
    6
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_byshadow64_tgproxy_core_RustProxyBridge_nativeStart(
    _env: *mut c_void,
    _bridge: *mut c_void,
    port: i32,
    maximum: i32,
    secret_high: i64,
    secret_low: i64,
) -> i64 {
    catch_unwind(|| start_android(port, maximum, secret_high, secret_low).unwrap_or_else(i64::from))
        .unwrap_or(i64::from(FAILED))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_byshadow64_tgproxy_core_RustProxyBridge_nativeStop(
    _env: *mut c_void,
    _bridge: *mut c_void,
    generation: i64,
) {
    let _ = catch_unwind(|| stop(generation));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_byshadow64_tgproxy_core_RustProxyBridge_nativeNetworkChanged(
    _env: *mut c_void,
    _bridge: *mut c_void,
    generation: i64,
) {
    let _ = catch_unwind(|| {
        with_running(generation, |run| {
            run.network
                .send_modify(|current| *current = current.wrapping_add(1));
        })
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_byshadow64_tgproxy_core_RustProxyBridge_nativeRefreshRoutes(
    _env: *mut c_void,
    _bridge: *mut c_void,
    generation: i64,
) {
    let _ = catch_unwind(|| {
        with_running(generation, |run| {
            run.routes
                .send_modify(|current| *current = current.wrapping_add(1));
        })
    });
}

#[unsafe(no_mangle)]
/// # Safety
/// Called by the JVM with its current JNI interface and a local long[] reference.
pub unsafe extern "system" fn Java_io_github_byshadow64_tgproxy_core_RustProxyBridge_nativeSnapshot(
    env: *mut c_void,
    _bridge: *mut c_void,
    generation: i64,
    counters: *mut c_void,
) -> i32 {
    catch_unwind(|| unsafe { write_snapshot(env, generation, counters) }).unwrap_or(FAILED)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_byshadow64_tgproxy_core_RustProxyBridge_nativeAwaitActivity(
    _env: *mut c_void,
    _bridge: *mut c_void,
    generation: i64,
    known: i32,
) -> i32 {
    catch_unwind(|| await_activity(generation, known)).unwrap_or(FAILED)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn activity_state_preserves_count_and_validation_across_wrap() {
        assert_eq!(activity_state(0, 0), 0);
        assert_eq!(activity_state(65, 1), FAILED);
        for count in [0, 1, 64] {
            for sequence in [0, 1, 0x7f_ffff, 0x80_0000, u64::MAX] {
                let state = activity_state(count, sequence);
                assert!(state >= 0);
                assert_eq!((state & 255) as u64, count);
                assert_ne!(state, activity_state(count, sequence.wrapping_add(1)));
            }
        }
    }
}
