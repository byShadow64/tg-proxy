use std::io;
use std::net::SocketAddr;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering::Relaxed};
use std::time::Duration;

use ctr::cipher::StreamCipher;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{Semaphore, watch};
use tokio::task::JoinSet;
use tokio::time::timeout;
use zeroize::Zeroizing;

use crate::admission::{Admission, Permit};
use crate::dial::Dialer;
#[cfg(feature = "helper")]
use crate::helper::{self, HelperRoute};
use crate::obfuscated::{self, Cipher, INIT_LEN};
#[cfg(any(feature = "websocket", feature = "helper"))]
use crate::packets::{BufferBudget, Packets};
use crate::routes::DirectRoutes;
#[cfg(feature = "websocket")]
use crate::websocket::{self, WebSocketRoute};

const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);
const UPSTREAM_SETUP_TIMEOUT: Duration = Duration::from_secs(10);
const MAX_CLIENTS: usize = 256;
const MAX_CLIENTS_PER_ADDRESS: usize = 64;
pub(crate) const COPY_BUFFER_SIZE: usize = 64 * 1024;

type ClientPolicy = Arc<dyn Fn(SocketAddr, SocketAddr) -> bool + Send + Sync>;

/// Configuration for the experimental direct-TCP backend.
pub struct ProxyConfig {
    bind: SocketAddr,
    secret: Zeroizing<[u8; 16]>,
    routes: DirectRoutes,
    force_test_dc: bool,
    client_limits: (usize, usize),
    client_policy: Option<ClientPolicy>,
    owner_checks: Arc<Semaphore>,
    #[cfg(any(feature = "websocket", feature = "helper"))]
    packet_budget: Arc<BufferBudget>,
    #[cfg(feature = "helper")]
    helper: Option<HelperRoute>,
    #[cfg(feature = "websocket")]
    websocket: Option<WebSocketRoute>,
}

impl ProxyConfig {
    /// Build a local proxy that connects only to the bundled Telegram TCP catalog.
    pub fn telegram_direct(bind: SocketAddr, secret: [u8; 16]) -> io::Result<Self> {
        if !matches!(bind, SocketAddr::V4(address) if address.ip().is_loopback()) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "local proxy requires an IPv4 loopback address",
            ));
        }
        Ok(Self {
            bind,
            secret: Zeroizing::new(secret),
            routes: DirectRoutes::telegram(),
            force_test_dc: false,
            client_limits: (MAX_CLIENTS, MAX_CLIENTS_PER_ADDRESS),
            client_policy: None,
            owner_checks: Arc::new(Semaphore::new(4)),
            #[cfg(any(feature = "websocket", feature = "helper"))]
            packet_budget: Arc::new(BufferBudget::default()),
            #[cfg(feature = "helper")]
            helper: None,
            #[cfg(feature = "websocket")]
            websocket: None,
        })
    }

    pub fn with_test_data_centers(mut self, enabled: bool) -> Self {
        self.force_test_dc = enabled;
        self
    }

    pub fn with_connection_limits(mut self, total: usize, per_address: usize) -> io::Result<Self> {
        if !(1..=MAX_CLIENTS).contains(&total)
            || !(1..=MAX_CLIENTS_PER_ADDRESS.min(total)).contains(&per_address)
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid client limits",
            ));
        }
        self.client_limits = (total, per_address);
        Ok(self)
    }

    #[cfg(feature = "helper")]
    pub fn with_private_helper(
        mut self,
        address: SocketAddr,
        fingerprint: [u8; 32],
        token: String,
    ) -> io::Result<Self> {
        self.helper = Some(HelperRoute::new(address, fingerprint, token)?);
        Ok(self)
    }

    #[cfg(feature = "websocket")]
    pub fn with_telegram_websocket(mut self) -> Self {
        self.websocket = Some(WebSocketRoute::telegram());
        self
    }

    /// The callback receives the actual local and peer socket addresses.
    /// A rejected client is disconnected before any handshake is read.
    pub fn with_client_policy(
        mut self,
        policy: impl Fn(SocketAddr, SocketAddr) -> bool + Send + Sync + 'static,
    ) -> Self {
        self.client_policy = Some(Arc::new(policy));
        self
    }
}

#[derive(Default)]
pub struct ProxyStats {
    accepted: AtomicU64,
    active: AtomicU64,
    denied: AtomicU64,
    invalid_handshakes: AtomicU64,
    upstream_failures: AtomicU64,
    bytes_up: AtomicU64,
    bytes_down: AtomicU64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Statistics {
    pub accepted: u64,
    pub active: u64,
    pub denied: u64,
    pub invalid_handshakes: u64,
    pub upstream_failures: u64,
    pub bytes_up: u64,
    pub bytes_down: u64,
}

impl ProxyStats {
    #[cfg(any(feature = "helper", feature = "websocket"))]
    pub(crate) fn add_upload(&self, bytes: usize) {
        self.bytes_up.fetch_add(bytes as u64, Relaxed);
    }

    #[cfg(any(feature = "helper", feature = "websocket"))]
    pub(crate) fn add_download(&self, bytes: usize) {
        self.bytes_down.fetch_add(bytes as u64, Relaxed);
    }

    pub fn snapshot(&self) -> Statistics {
        Statistics {
            accepted: self.accepted.load(Relaxed),
            active: self.active.load(Relaxed),
            denied: self.denied.load(Relaxed),
            invalid_handshakes: self.invalid_handshakes.load(Relaxed),
            upstream_failures: self.upstream_failures.load(Relaxed),
            bytes_up: self.bytes_up.load(Relaxed),
            bytes_down: self.bytes_down.load(Relaxed),
        }
    }
}

struct ConnectionGuard {
    stats: Arc<ProxyStats>,
    _permit: Permit,
}

impl ConnectionGuard {
    fn new(stats: Arc<ProxyStats>, permit: Permit) -> Self {
        stats.active.fetch_add(1, Relaxed);
        Self {
            stats,
            _permit: permit,
        }
    }
}

impl Drop for ConnectionGuard {
    fn drop(&mut self) {
        self.stats.active.fetch_sub(1, Relaxed);
    }
}

pub struct ProxyServer {
    listener: TcpListener,
    config: Arc<ProxyConfig>,
    stats: Arc<ProxyStats>,
}

impl ProxyServer {
    pub async fn bind(config: ProxyConfig) -> io::Result<Self> {
        let listener = TcpListener::bind(config.bind).await?;
        Ok(Self {
            listener,
            config: Arc::new(config),
            stats: Arc::new(ProxyStats::default()),
        })
    }

    pub fn local_addr(&self) -> io::Result<SocketAddr> {
        self.listener.local_addr()
    }

    pub fn stats(&self) -> Arc<ProxyStats> {
        Arc::clone(&self.stats)
    }

    /// Stop when the receiver becomes true or the controller is dropped.
    /// When this function returns, the listener and all session sockets are closed.
    pub async fn run(self, shutdown: watch::Receiver<bool>) -> io::Result<()> {
        self.run_loop(shutdown, None).await
    }

    /// An increment on the network receiver closes current sessions and drops
    /// destination backoff while retaining the same listening socket.
    pub async fn run_with_network_changes(
        self,
        shutdown: watch::Receiver<bool>,
        network: watch::Receiver<u64>,
    ) -> io::Result<()> {
        self.run_loop(shutdown, Some(network)).await
    }

    async fn run_loop(
        self,
        mut shutdown: watch::Receiver<bool>,
        mut network: Option<watch::Receiver<u64>>,
    ) -> io::Result<()> {
        let (total, per_address) = self.config.client_limits;
        let admission = Admission::new(total, per_address);
        let dialer = Arc::new(Dialer::default());
        let mut sessions = JoinSet::new();
        let outcome = loop {
            if *shutdown.borrow_and_update() {
                break Ok(());
            }
            tokio::select! {
                biased;
                changed = shutdown.changed() => {
                    if changed.is_err() {
                        break Ok(());
                    }
                }
                changed = network_changed(&mut network), if network.is_some() => {
                    if changed {
                        sessions.shutdown().await;
                        dialer.reset();
                        #[cfg(feature = "websocket")]
                        if let Some(websocket) = &self.config.websocket {
                            websocket.reset();
                        }
                    } else {
                        network = None;
                    }
                }
                Some(joined) = sessions.join_next(), if !sessions.is_empty() => {
                    if let Err(error) = joined {
                        break Err(io::Error::other(error));
                    }
                }
                accepted = self.listener.accept() => {
                    let (client, peer) = match accepted {
                        Ok(accepted) => accepted,
                        Err(error) => break Err(error),
                    };
                    self.stats.accepted.fetch_add(1, Relaxed);
                    let Some(permit) = admission.try_acquire(peer.ip()) else {
                        self.stats.denied.fetch_add(1, Relaxed);
                        continue;
                    };
                    let config = Arc::clone(&self.config);
                    let dialer = Arc::clone(&dialer);
                    let guard = ConnectionGuard::new(self.stats(), permit);
                    sessions.spawn(async move {
                        let _ = session(client, peer, &config, &dialer, &guard).await;
                    });
                }
            }
        };
        drop(self.listener);
        sessions.shutdown().await;
        outcome
    }
}

async fn network_changed(network: &mut Option<watch::Receiver<u64>>) -> bool {
    match network {
        Some(network) => network.changed().await.is_ok(),
        None => false,
    }
}

async fn session(
    mut client: TcpStream,
    peer: SocketAddr,
    config: &ProxyConfig,
    dialer: &Dialer,
    guard: &ConnectionGuard,
) -> io::Result<()> {
    let stats = &guard.stats;
    if let Some(policy) = &config.client_policy {
        let policy = Arc::clone(policy);
        let local = client.local_addr()?;
        let permit = Arc::clone(&config.owner_checks)
            .acquire_owned()
            .await
            .expect("client policy semaphore is never closed");
        if !tokio::task::spawn_blocking(move || {
            let _permit = permit;
            policy(local, peer)
        })
        .await
        .unwrap_or(false)
        {
            stats.denied.fetch_add(1, Relaxed);
            return Ok(());
        }
    }
    let mut init = [0; INIT_LEN];
    if !matches!(
        timeout(HANDSHAKE_TIMEOUT, client.read_exact(&mut init)).await,
        Ok(Ok(_))
    ) {
        stats.invalid_handshakes.fetch_add(1, Relaxed);
        return Ok(());
    }
    let Ok(handshake) = obfuscated::inspect(&init, &config.secret, config.force_test_dc) else {
        stats.invalid_handshakes.fetch_add(1, Relaxed);
        return Ok(());
    };
    let Some(address) = config.routes.endpoint(handshake.data_center) else {
        return Ok(());
    };
    let relay = handshake
        .relay_init()
        .map_err(|_| io::Error::other("secure randomness unavailable"))?;
    #[cfg(feature = "helper")]
    if let Some(helper) = &config.helper
        && let Some(domain) = config.routes.helper_domain(handshake.data_center)
        && let Ok(mut socket) = helper.open(domain, &relay).await
    {
        let ciphers = handshake.ciphers(&config.secret, &relay);
        let packets = Packets::new(handshake.transport, Arc::clone(&config.packet_budget));
        return helper::relay(&mut client, &mut socket, ciphers, packets, stats).await;
    }
    #[cfg(feature = "websocket")]
    if let Some(websocket) = &config.websocket {
        let destinations = config.routes.websocket_destinations(handshake.data_center);
        if let Some(mut socket) = websocket.open(&destinations, &relay).await {
            let ciphers = handshake.ciphers(&config.secret, &relay);
            let packets = Packets::new(handshake.transport, Arc::clone(&config.packet_budget));
            return websocket::relay(&mut client, &mut socket, ciphers, packets, stats).await;
        }
    }
    let Some(attempt) = dialer.begin(address) else {
        stats.upstream_failures.fetch_add(1, Relaxed);
        return Ok(());
    };
    let upstream = timeout(UPSTREAM_SETUP_TIMEOUT, async {
        let mut upstream = TcpStream::connect(address).await?;
        upstream.write_all(&relay).await?;
        Ok::<_, io::Error>(upstream)
    })
    .await;
    attempt.record(matches!(&upstream, Ok(Ok(_))));
    let Ok(Ok(mut upstream)) = upstream else {
        stats.upstream_failures.fetch_add(1, Relaxed);
        return Ok(());
    };

    let (client_reader, client_writer) = client.split();
    let (relay_reader, relay_writer) = upstream.split();
    let [client_read, relay_write, relay_read, client_write] =
        handshake.ciphers(&config.secret, &relay);
    tokio::select! {
        result = forward(client_reader, relay_writer, client_read, relay_write, &stats.bytes_up) => result,
        result = forward(relay_reader, client_writer, relay_read, client_write, &stats.bytes_down) => result,
    }
}

async fn forward(
    mut source: impl AsyncRead + Unpin,
    mut destination: impl AsyncWrite + Unpin,
    mut decode: Cipher,
    mut encode: Cipher,
    counter: &AtomicU64,
) -> io::Result<()> {
    let mut buffer = vec![0; COPY_BUFFER_SIZE];
    loop {
        let received = source.read(&mut buffer).await?;
        if received == 0 {
            return Ok(());
        }
        let payload = &mut buffer[..received];
        decode.apply_keystream(payload);
        encode.apply_keystream(payload);
        destination.write_all(payload).await?;
        counter.fetch_add(received as u64, Relaxed);
    }
}

#[cfg(test)]
mod tests;
