//! JNI entry points for the Android instrumentation probe.

use std::ffi::c_void;
use std::io;
use std::net::{Ipv4Addr, SocketAddr};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};

use tgproxy_core::{ProxyConfig, ProxyServer, ProxyStats};
use tokio::runtime::Builder;
use tokio::sync::watch;

const FAILED: i32 = -1;
const ALREADY_RUNNING: i32 = -2;

struct RunningProxy {
    shutdown: watch::Sender<bool>,
    worker: JoinHandle<io::Result<()>>,
    stats: Arc<ProxyStats>,
}

static PROXY: Mutex<Option<RunningProxy>> = Mutex::new(None);

fn start(secret: [u8; 16]) -> i32 {
    let Ok(mut proxy) = PROXY.lock() else {
        return FAILED;
    };
    if proxy.is_some() {
        return ALREADY_RUNNING;
    }
    let Ok((port, running)) = bind(secret) else {
        return FAILED;
    };
    *proxy = Some(running);
    i32::from(port)
}

fn bind(secret: [u8; 16]) -> io::Result<(u16, RunningProxy)> {
    let runtime = Builder::new_current_thread().enable_all().build()?;
    let bind = SocketAddr::from((Ipv4Addr::LOCALHOST, 0));
    let config = ProxyConfig::telegram_direct(bind, secret)?;
    let server = runtime.block_on(ProxyServer::bind(config))?;
    let port = server.local_addr()?.port();
    let stats = server.stats();
    let (shutdown, receiver) = watch::channel(false);
    let worker = thread::Builder::new()
        .name("tgproxy-android-probe".into())
        .spawn(move || runtime.block_on(server.run(receiver)))?;
    Ok((
        port,
        RunningProxy {
            shutdown,
            worker,
            stats,
        },
    ))
}

fn stop() -> i32 {
    let Ok(mut proxy) = PROXY.lock() else {
        return FAILED;
    };
    let Some(running) = proxy.take() else {
        return 0;
    };
    running.shutdown.send_replace(true);
    if matches!(running.worker.join(), Ok(Ok(()))) {
        0
    } else {
        FAILED
    }
}

fn active() -> i32 {
    PROXY
        .lock()
        .ok()
        .and_then(|proxy| {
            let count = proxy.as_ref()?.stats.snapshot().active;
            i32::try_from(count).ok()
        })
        .unwrap_or(FAILED)
}

// Only primitive values cross JNI. The environment and receiver are never dereferenced.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_byshadow64_tgproxy_RustProxyInstrumentedTest_nativeStart(
    _env: *mut c_void,
    _test: *mut c_void,
    secret_high: i64,
    secret_low: i64,
) -> i32 {
    let mut secret = [0; 16];
    secret[..8].copy_from_slice(&secret_high.to_be_bytes());
    secret[8..].copy_from_slice(&secret_low.to_be_bytes());
    std::panic::catch_unwind(|| start(secret)).unwrap_or(FAILED)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_byshadow64_tgproxy_RustProxyInstrumentedTest_nativeStop(
    _env: *mut c_void,
    _test: *mut c_void,
) -> i32 {
    std::panic::catch_unwind(stop).unwrap_or(FAILED)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_byshadow64_tgproxy_RustProxyInstrumentedTest_nativeActive(
    _env: *mut c_void,
    _test: *mut c_void,
) -> i32 {
    std::panic::catch_unwind(active).unwrap_or(FAILED)
}
