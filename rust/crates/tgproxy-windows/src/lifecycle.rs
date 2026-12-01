use std::io;
use std::net::SocketAddr;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::mpsc::{self, RecvTimeoutError, SyncSender};
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::thread;
use std::time::Duration;

use tgproxy_core::{ProxyConfig, ProxyServer, ProxyStats, Statistics};
use tokio::runtime::Builder;
use tokio::sync::watch;

const STARTUP_TIMEOUT: Duration = Duration::from_secs(5);
const STOP_TIMEOUT: Duration = Duration::from_secs(5);
const BLOCKING_JOB_GRACE: Duration = Duration::from_secs(1);

struct Bound {
    address: SocketAddr,
    stats: Arc<ProxyStats>,
}

enum Phase {
    Starting,
    Ready,
    Stopping,
    Stopped(io::Result<()>),
}

struct Lifecycle {
    phase: Mutex<Phase>,
    finished: Condvar,
}

impl Lifecycle {
    fn new() -> Self {
        Self {
            phase: Mutex::new(Phase::Starting),
            finished: Condvar::new(),
        }
    }

    fn phase(&self) -> MutexGuard<'_, Phase> {
        self.phase.lock().unwrap_or_else(|error| error.into_inner())
    }

    fn mark_ready(&self) -> bool {
        let mut phase = self.phase();
        if matches!(*phase, Phase::Starting) {
            *phase = Phase::Ready;
            true
        } else {
            false
        }
    }

    fn mark_stopping(&self) {
        let mut phase = self.phase();
        if matches!(*phase, Phase::Starting | Phase::Ready) {
            *phase = Phase::Stopping;
        }
    }

    fn finish(&self, result: io::Result<()>) {
        *self.phase() = Phase::Stopped(result);
        self.finished.notify_all();
    }

    fn wait_for_stop(&self) -> io::Result<()> {
        let (phase, _) = self
            .finished
            .wait_timeout_while(self.phase(), STOP_TIMEOUT, |phase| {
                !matches!(phase, Phase::Stopped(_))
            })
            .unwrap_or_else(|error| error.into_inner());
        match &*phase {
            Phase::Stopped(result) => result.as_ref().map(|_| ()).map_err(copy_error),
            _ => Err(io::Error::new(
                io::ErrorKind::TimedOut,
                "the proxy worker has not confirmed shutdown",
            )),
        }
    }
}

/// A single generation of the local Rust proxy running on a Windows worker thread.
pub struct WindowsProxy {
    bound: Bound,
    shutdown: watch::Sender<bool>,
    network: watch::Sender<u64>,
    lifecycle: Arc<Lifecycle>,
}

impl WindowsProxy {
    /// Start a worker and wait for the OS to bind its listener. Call off the UI thread.
    pub fn start(config: ProxyConfig) -> io::Result<Self> {
        let lifecycle = Arc::new(Lifecycle::new());
        let worker_lifecycle = Arc::clone(&lifecycle);
        let (shutdown, shutdown_rx) = watch::channel(false);
        let (network, network_rx) = watch::channel(0);
        let (ready_tx, ready_rx) = mpsc::sync_channel(1);

        // Completion is acknowledged separately so stop never blocks on a native thread join.
        drop(
            thread::Builder::new()
                .name("tgproxy-windows".into())
                .spawn(move || {
                    let result = run_worker(
                        config,
                        shutdown_rx,
                        network_rx,
                        &worker_lifecycle,
                        &ready_tx,
                    );
                    let startup_error = result.as_ref().err().map(copy_error);
                    worker_lifecycle.finish(result);
                    if let Some(error) = startup_error {
                        let _ = ready_tx.try_send(Err(error));
                    }
                })?,
        );

        let bound = match ready_rx.recv_timeout(STARTUP_TIMEOUT) {
            Ok(result) => result?,
            Err(error) => {
                lifecycle.mark_stopping();
                shutdown.send_replace(true);
                return Err(match error {
                    RecvTimeoutError::Timeout => io::Error::new(
                        io::ErrorKind::TimedOut,
                        "the proxy worker did not report a bound listener",
                    ),
                    RecvTimeoutError::Disconnected => {
                        io::Error::other("the proxy worker exited before reporting readiness")
                    }
                });
            }
        };
        {
            let phase = lifecycle.phase();
            match &*phase {
                Phase::Ready => {}
                Phase::Stopped(Err(error)) => return Err(copy_error(error)),
                _ => return Err(io::Error::other("the proxy worker stopped during startup")),
            }
        }
        Ok(Self {
            bound,
            shutdown,
            network,
            lifecycle,
        })
    }

    /// The socket address bound at startup, including the actual port when one was assigned.
    pub fn local_addr(&self) -> SocketAddr {
        self.bound.address
    }

    pub fn is_ready(&self) -> bool {
        matches!(*self.lifecycle.phase(), Phase::Ready)
    }

    pub fn snapshot(&self) -> Statistics {
        self.bound.stats.snapshot()
    }

    /// Retire sessions from the old network while keeping the local port bound.
    /// Returns false if this worker is no longer accepting changes.
    pub fn network_changed(&self) -> bool {
        let phase = self.lifecycle.phase();
        if !matches!(*phase, Phase::Ready) {
            return false;
        }
        let generation = self.network.borrow().wrapping_add(1);
        self.network.send(generation).is_ok()
    }

    /// Stop accepting clients and wait for all session sockets to close. Call off the UI thread.
    /// Concurrent and late calls observe the same worker result. A timeout can be retried.
    pub fn stop(&self) -> io::Result<()> {
        self.request_stop();
        self.lifecycle.wait_for_stop()
    }

    fn request_stop(&self) {
        self.lifecycle.mark_stopping();
        self.shutdown.send_replace(true);
    }
}

impl Drop for WindowsProxy {
    fn drop(&mut self) {
        self.request_stop();
    }
}

fn run_worker(
    config: ProxyConfig,
    shutdown: watch::Receiver<bool>,
    network: watch::Receiver<u64>,
    lifecycle: &Lifecycle,
    ready: &SyncSender<io::Result<Bound>>,
) -> io::Result<()> {
    let runtime = Builder::new_current_thread().enable_all().build()?;
    let result = catch_unwind(AssertUnwindSafe(|| {
        runtime.block_on(async move {
            if *shutdown.borrow() {
                return Ok(());
            }
            let server = ProxyServer::bind(config).await?;
            let bound = Bound {
                address: server.local_addr()?,
                stats: server.stats(),
            };
            if !lifecycle.mark_ready() || ready.try_send(Ok(bound)).is_err() {
                return Ok(());
            }
            server.run_with_network_changes(shutdown, network).await
        })
    }))
    .unwrap_or_else(|_| Err(io::Error::other("the proxy worker panicked")));
    lifecycle.mark_stopping();
    // The core has dropped all sockets. A Win32 lookup already in progress cannot be
    // canceled by Tokio, so let it finish independently if it exceeds the wait above.
    runtime.shutdown_timeout(BLOCKING_JOB_GRACE);
    result
}

fn copy_error(error: &io::Error) -> io::Error {
    if let Some(code) = error.raw_os_error() {
        io::Error::from_raw_os_error(code)
    } else {
        io::Error::new(error.kind(), error.to_string())
    }
}
