use std::io;
use std::net::SocketAddr;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering::Relaxed};
use std::time::Duration;
#[cfg(feature = "fake-tls")]
use std::time::{SystemTime, UNIX_EPOCH};

use ctr::cipher::StreamCipher;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{Semaphore, watch};
use tokio::task::JoinSet;
use tokio::time::{Instant, timeout_at};
use zeroize::Zeroizing;

use crate::admission::{Admission, Permit};
use crate::dial::Dialer;
#[cfg(feature = "fake-tls")]
use crate::fake_tls::{self, FakeTlsIo};
#[cfg(feature = "helper")]
use crate::helper::{self, HelperRoute};
use crate::obfuscated::{self, Cipher, INIT_LEN};
#[cfg(any(feature = "websocket", feature = "helper"))]
use crate::packets::{BufferBudget, Packets};
use crate::routes::DirectRoutes;
#[cfg(feature = "websocket")]
use crate::websocket::{OpenWebSocket, WebSocketKind, WebSocketRoute};

const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);
const UPSTREAM_SETUP_TIMEOUT: Duration = Duration::from_secs(10);
pub(crate) const RELAY_WRITE_TIMEOUT: Duration = Duration::from_secs(30);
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
    #[cfg(feature = "fake-tls")]
    fake_tls_domain: Option<String>,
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
            #[cfg(feature = "fake-tls")]
            fake_tls_domain: None,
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

    #[cfg(feature = "fake-tls")]
    pub fn with_fake_tls_domain(mut self, domain: String) -> io::Result<Self> {
        let valid_label = |label: &str| {
            !label.is_empty()
                && label.len() <= 63
                && !label.starts_with('-')
                && !label.ends_with('-')
                && label
                    .bytes()
                    .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-')
        };
        if domain.len() > 253 || !domain.contains('.') || !domain.split('.').all(valid_label) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid Fake TLS domain",
            ));
        }
        self.fake_tls_domain = Some(domain.to_ascii_lowercase());
        Ok(self)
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
        self.routes.enable_desktop();
        self.websocket.get_or_insert_with(WebSocketRoute::telegram);
        self
    }

    #[cfg(feature = "websocket")]
    pub fn with_android_websocket(mut self) -> Self {
        self.routes.enable_android();
        self.websocket.get_or_insert_with(WebSocketRoute::telegram);
        self.packet_budget = Arc::new(BufferBudget::android());
        self
    }

    #[cfg(feature = "websocket")]
    pub fn with_relay_domains(mut self, domains: &[String]) -> io::Result<Self> {
        self.routes.set_relays(domains)?;
        self.websocket.get_or_insert_with(WebSocketRoute::telegram);
        Ok(self)
    }

    #[cfg(feature = "websocket")]
    pub fn with_worker_domains(mut self, domains: &[String]) -> io::Result<Self> {
        self.routes.set_workers(domains)?;
        self.websocket.get_or_insert_with(WebSocketRoute::telegram);
        Ok(self)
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

pub struct ProxyStats {
    accepted: AtomicU64,
    active: watch::Sender<u64>,
    validated: watch::Sender<u64>,
    denied: AtomicU64,
    invalid_handshakes: AtomicU64,
    upstream_failures: AtomicU64,
    bytes_up: AtomicU64,
    bytes_down: AtomicU64,
    reply_bytes: AtomicU64,
    tcp_connections: AtomicU64,
    websocket_connections: AtomicU64,
    relay_connections: AtomicU64,
    worker_connections: AtomicU64,
    helper_connections: AtomicU64,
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
    pub reply_bytes: u64,
    pub tcp_connections: u64,
    pub websocket_connections: u64,
    pub relay_connections: u64,
    pub worker_connections: u64,
    pub helper_connections: u64,
}

pub struct ActivitySubscription(watch::Receiver<u64>);

impl ActivitySubscription {
    pub fn current(&self) -> u64 {
        *self.0.borrow()
    }

    pub async fn changed(&mut self) -> Option<u64> {
        self.0.changed().await.ok()?;
        Some(*self.0.borrow_and_update())
    }
}

impl Default for ProxyStats {
    fn default() -> Self {
        Self {
            accepted: AtomicU64::default(),
            active: watch::channel(0).0,
            validated: watch::channel(0).0,
            denied: AtomicU64::default(),
            invalid_handshakes: AtomicU64::default(),
            upstream_failures: AtomicU64::default(),
            bytes_up: AtomicU64::default(),
            bytes_down: AtomicU64::default(),
            reply_bytes: AtomicU64::default(),
            tcp_connections: AtomicU64::default(),
            websocket_connections: AtomicU64::default(),
            relay_connections: AtomicU64::default(),
            worker_connections: AtomicU64::default(),
            helper_connections: AtomicU64::default(),
        }
    }
}

impl ProxyStats {
    /// Conflated session activity for native application lifecycles. Slow
    /// readers get the current count without holding up CPU or network I/O.
    pub fn subscribe_activity(&self) -> ActivitySubscription {
        ActivitySubscription(self.active.subscribe())
    }

    /// Changes only when a local header has passed validation and has a supported route.
    pub fn subscribe_validated(&self) -> ActivitySubscription {
        ActivitySubscription(self.validated.subscribe())
    }

    #[cfg(any(feature = "helper", feature = "websocket"))]
    pub(crate) fn add_upload(&self, bytes: usize) {
        self.bytes_up.fetch_add(bytes as u64, Relaxed);
    }

    #[cfg(any(feature = "helper", feature = "websocket"))]
    pub(crate) fn add_download(&self, bytes: usize, substantive: bool) {
        self.bytes_down.fetch_add(bytes as u64, Relaxed);
        if substantive {
            self.reply_bytes.fetch_add(bytes as u64, Relaxed);
        }
    }

    #[cfg(feature = "websocket")]
    pub(crate) fn record_upstream_failure(&self) {
        self.upstream_failures.fetch_add(1, Relaxed);
    }

    #[cfg(feature = "websocket")]
    fn record_websocket_setup(
        &self,
        selected: io::Result<Option<OpenWebSocket>>,
    ) -> io::Result<Option<OpenWebSocket>> {
        // Only Ok(None) permits fallback. On Err, init may already be on the
        // wire, so record the failure once and propagate it to end the session.
        let opened = selected.inspect_err(|_| self.record_upstream_failure())?;
        if let Some(socket) = &opened {
            self.websocket_connections.fetch_add(1, Relaxed);
            match socket.kind {
                WebSocketKind::Direct => {}
                WebSocketKind::Relay => {
                    self.relay_connections.fetch_add(1, Relaxed);
                }
                WebSocketKind::Worker => {
                    self.worker_connections.fetch_add(1, Relaxed);
                }
            }
        }
        Ok(opened)
    }

    pub fn snapshot(&self) -> Statistics {
        Statistics {
            accepted: self.accepted.load(Relaxed),
            active: *self.active.borrow(),
            denied: self.denied.load(Relaxed),
            invalid_handshakes: self.invalid_handshakes.load(Relaxed),
            upstream_failures: self.upstream_failures.load(Relaxed),
            bytes_up: self.bytes_up.load(Relaxed),
            bytes_down: self.bytes_down.load(Relaxed),
            reply_bytes: self.reply_bytes.load(Relaxed),
            tcp_connections: self.tcp_connections.load(Relaxed),
            websocket_connections: self.websocket_connections.load(Relaxed),
            relay_connections: self.relay_connections.load(Relaxed),
            worker_connections: self.worker_connections.load(Relaxed),
            helper_connections: self.helper_connections.load(Relaxed),
        }
    }
}

struct ConnectionGuard {
    stats: Arc<ProxyStats>,
    _permit: Permit,
}

impl ConnectionGuard {
    fn new(stats: Arc<ProxyStats>, permit: Permit) -> Self {
        stats.active.send_modify(|value| *value += 1);
        Self {
            stats,
            _permit: permit,
        }
    }
}

impl Drop for ConnectionGuard {
    fn drop(&mut self) {
        self.stats.active.send_modify(|value| *value -= 1);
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
        self.run_loop(shutdown, None, None).await
    }

    /// An increment on the network receiver closes current sessions and drops
    /// destination backoff while retaining the same listening socket.
    pub async fn run_with_network_changes(
        self,
        shutdown: watch::Receiver<bool>,
        network: watch::Receiver<u64>,
    ) -> io::Result<()> {
        self.run_loop(shutdown, Some(network), None).await
    }

    /// Refresh WebSocket route health on the same network without closing sessions.
    /// Network replacement and route refresh have independent generations, so a
    /// queued refresh cannot hide a request to retire obsolete sockets.
    #[cfg(feature = "websocket")]
    pub async fn run_with_route_changes(
        self,
        shutdown: watch::Receiver<bool>,
        network: watch::Receiver<u64>,
        routes: watch::Receiver<u64>,
    ) -> io::Result<()> {
        self.run_loop(shutdown, Some(network), Some(routes)).await
    }

    async fn run_loop(
        self,
        mut shutdown: watch::Receiver<bool>,
        mut network: Option<watch::Receiver<u64>>,
        mut routes: Option<watch::Receiver<u64>>,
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
                changed = generation_changed(&mut network), if network.is_some() => {
                    if changed {
                        sessions.shutdown().await;
                        dialer.reset();
                        #[cfg(feature = "websocket")]
                        if let Some(websocket) = &self.config.websocket {
                            websocket.network_changed();
                        }
                    } else {
                        network = None;
                    }
                }
                changed = generation_changed(&mut routes), if routes.is_some() => {
                    if changed {
                        #[cfg(feature = "websocket")]
                        if let Some(websocket) = &self.config.websocket {
                            websocket.reset();
                        }
                    } else {
                        routes = None;
                    }
                }
                Some(joined) = sessions.join_next(), if !sessions.is_empty() => {
                    if let Err(error) = joined {
                        break Err(io::Error::other(error));
                    }
                }
                accepted = accept_client(|| self.listener.accept()) => {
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

// A peer may leave before accept completes, or the OS may temporarily run out
// of resources. Keep backoff inside select so Stop and network changes win.
async fn accept_client<F>(mut accept: impl FnMut() -> F) -> io::Result<(TcpStream, SocketAddr)>
where
    F: Future<Output = io::Result<(TcpStream, SocketAddr)>>,
{
    let mut delay = Duration::from_millis(25);
    let mut retries = 0;
    loop {
        match accept().await {
            Ok((socket, peer)) => {
                // Small local replies should not wait for a previous TCP ACK.
                let _ = socket.set_nodelay(true);
                return Ok((socket, peer));
            }
            Err(error) => match error.kind() {
                io::ErrorKind::InvalidInput
                | io::ErrorKind::NotConnected
                | io::ErrorKind::PermissionDenied
                | io::ErrorKind::Unsupported => return Err(error),
                io::ErrorKind::Interrupted
                | io::ErrorKind::ConnectionAborted
                | io::ErrorKind::ConnectionReset
                | io::ErrorKind::WouldBlock => {}
                // Descriptor and socket buffer exhaustion have different
                // error codes across platforms. Surface persistent failures.
                _ if retries >= 5 => return Err(error),
                _ => retries += 1,
            },
        }
        tokio::time::sleep(delay).await;
        delay = (delay * 2).min(Duration::from_millis(400));
    }
}

async fn generation_changed(generation: &mut Option<watch::Receiver<u64>>) -> bool {
    match generation {
        Some(generation) => generation.changed().await.is_ok(),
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
    let deadline = Instant::now() + HANDSHAKE_TIMEOUT;
    #[cfg(feature = "fake-tls")]
    if let Some(domain) = &config.fake_tls_domain {
        let mut first = [0];
        if !matches!(
            timeout_at(deadline, client.peek(&mut first)).await,
            Ok(Ok(1))
        ) {
            return Ok(());
        }
        return match timeout_at(
            deadline,
            accept_masked(client, &config.secret, domain, first[0]),
        )
        .await
        {
            Ok(Ok(Some((client, init)))) => relay_client(client, init, config, dialer, stats).await,
            Ok(Ok(None)) => Ok(()),
            _ => {
                stats.invalid_handshakes.fetch_add(1, Relaxed);
                Ok(())
            }
        };
    }
    match read_client_init(&mut client, deadline).await {
        Ok(Some(init)) => relay_client(client, init, config, dialer, stats).await,
        Ok(None) => Ok(()),
        Err(_) => {
            stats.invalid_handshakes.fetch_add(1, Relaxed);
            Ok(())
        }
    }
}

// A port check can close or time out without sending any protocol bytes.
// Once one byte arrives the whole header must fit the original deadline.
async fn read_client_init(
    client: &mut (impl AsyncRead + Unpin),
    deadline: Instant,
) -> io::Result<Option<[u8; INIT_LEN]>> {
    let mut init = [0; INIT_LEN];
    let received = match timeout_at(deadline, client.read(&mut init)).await {
        Ok(Ok(n)) if n > 0 => n,
        _ => return Ok(None),
    };
    if received < INIT_LEN {
        timeout_at(deadline, client.read_exact(&mut init[received..])).await??;
    }
    Ok(Some(init))
}

#[cfg(feature = "fake-tls")]
async fn accept_masked(
    mut client: TcpStream,
    secret: &[u8; 16],
    redirect_domain: &str,
    first: u8,
) -> io::Result<Option<(FakeTlsIo<TcpStream>, [u8; INIT_LEN])>> {
    if first != 0x16 {
        let response = format!(
            "HTTP/1.1 301 Moved Permanently\r\nLocation: https://{redirect_domain}/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        );
        client.write_all(response.as_bytes()).await?;
        return Ok(None);
    }
    let hello = fake_tls::read_client_hello(&mut client).await?;
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(io::Error::other)?
        .as_secs();
    let hello = fake_tls::verify_client_hello(&hello, secret, now)
        .ok_or_else(|| io::Error::from(io::ErrorKind::PermissionDenied))?;
    let reply = fake_tls::server_hello(secret, &hello)?;
    client.write_all(&reply).await?;
    let mut client = FakeTlsIo::new(client);
    let mut init = [0; INIT_LEN];
    client.read_exact(&mut init).await?;
    Ok(Some((client, init)))
}

/// A seek can abandon a media socket before setup finishes. Drop the pending
/// dial as soon as the client closes. Preserve a bounded prefix for the one
/// transport that wins, including desktop's final TCP fallback.
async fn setup_while_connected<T>(
    client: &mut (impl AsyncRead + Unpin),
    buffered: &mut Vec<Vec<u8>>,
    opening: impl Future<Output = T>,
) -> io::Result<Option<T>> {
    if buffered.len() >= 2 {
        return Ok(Some(opening.await));
    }
    tokio::pin!(opening);
    let mut scratch = vec![0; COPY_BUFFER_SIZE];
    loop {
        tokio::select! {
            biased;
            read = client.read(&mut scratch), if buffered.len() < 2 => {
                let read = read?;
                if read == 0 {
                    return Ok(None);
                }
                buffered.push(scratch[..read].to_vec());
            }
            selected = &mut opening => return Ok(Some(selected)),
        }
    }
}

async fn relay_client(
    mut client: impl AsyncRead + AsyncWrite + Unpin + Send,
    init: [u8; INIT_LEN],
    config: &ProxyConfig,
    dialer: &Dialer,
    stats: &ProxyStats,
) -> io::Result<()> {
    let Ok(handshake) = obfuscated::inspect(&init, &config.secret, config.force_test_dc) else {
        stats.invalid_handshakes.fetch_add(1, Relaxed);
        return Ok(());
    };
    let Some(address) = config.routes.endpoint(handshake.data_center) else {
        return Ok(());
    };
    stats.validated.send_modify(|n| *n = n.wrapping_add(1));
    let relay = handshake
        .relay_init()
        .map_err(|_| io::Error::other("secure randomness unavailable"))?;
    #[cfg(feature = "helper")]
    if let Some(helper) = &config.helper
        && let Some(domain) = config.routes.helper_domain(handshake.data_center)
        && let Ok(mut socket) = helper.open(domain, &relay).await
    {
        stats.helper_connections.fetch_add(1, Relaxed);
        let ciphers = handshake.ciphers(&config.secret, &relay);
        let packets = Packets::new(handshake.transport, Arc::clone(&config.packet_budget));
        return helper::relay(&mut client, &mut socket, ciphers, packets, stats).await;
    }
    let mut buffered = Vec::new();
    #[cfg(feature = "websocket")]
    if let Some(websocket) = &config.websocket {
        let mode = config.routes.websocket_mode(handshake.data_center);
        let groups = config
            .routes
            .websocket_groups(handshake.data_center, websocket.rotation());
        for destinations in groups {
            let opening = websocket.open(mode, &destinations, &relay);
            let selected = if mode.streaming() || handshake.data_center.media {
                let Some(result) =
                    setup_while_connected(&mut client, &mut buffered, opening).await?
                else {
                    return Ok(());
                };
                result
            } else {
                opening.await
            };
            if let Some(mut opened) = stats.record_websocket_setup(selected)? {
                opened.buffered = buffered;
                let ciphers = handshake.ciphers(&config.secret, &relay);
                let packets = Packets::new(handshake.transport, Arc::clone(&config.packet_budget));
                return websocket
                    .relay(opened, &mut client, ciphers, packets, stats)
                    .await;
            }
        }
    }
    #[cfg(feature = "websocket")]
    if !config.routes.allows_direct_tcp() {
        stats.upstream_failures.fetch_add(1, Relaxed);
        return Ok(());
    }
    let open = async {
        let mut upstream = TcpStream::connect(address).await?;
        // The small relay header often immediately precedes a request.
        // Don't wait for its TCP acknowledgement before sending that request.
        let _ = upstream.set_nodelay(true);
        upstream.write_all(&relay).await?;
        Ok(upstream)
    };
    let opening = dialer.connect(address, UPSTREAM_SETUP_TIMEOUT, open);
    let selected = if handshake.data_center.media {
        let Some(result) = setup_while_connected(&mut client, &mut buffered, opening).await? else {
            return Ok(());
        };
        result
    } else {
        opening.await
    };
    let Some(mut upstream) = selected else {
        stats.upstream_failures.fetch_add(1, Relaxed);
        return Ok(());
    };
    stats.tcp_connections.fetch_add(1, Relaxed);

    let (client_reader, client_writer) = tokio::io::split(client);
    let (relay_reader, relay_writer) = upstream.split();
    let [client_read, relay_write, relay_read, client_write] =
        handshake.ciphers(&config.secret, &relay);
    tokio::select! {
        result = forward(client_reader, relay_writer, client_read, relay_write, &stats.bytes_up, buffered, None) => result,
        result = forward(relay_reader, client_writer, relay_read, client_write, &stats.bytes_down, Vec::new(), Some(&stats.reply_bytes)) => result,
    }
}

async fn forward(
    mut source: impl AsyncRead + Unpin,
    mut destination: impl AsyncWrite + Unpin,
    mut decode: Cipher,
    mut encode: Cipher,
    counter: &AtomicU64,
    buffered: Vec<Vec<u8>>,
    replies: Option<&AtomicU64>,
) -> io::Result<()> {
    for mut bytes in buffered {
        decode.apply_keystream(&mut bytes);
        encode.apply_keystream(&mut bytes);
        write_relay_chunk(&mut destination, &bytes).await?;
        counter.fetch_add(bytes.len() as u64, Relaxed);
    }
    let mut buffer = vec![0; COPY_BUFFER_SIZE];
    let mut pending = 0u64;
    loop {
        let received = source.read(&mut buffer).await?;
        if received == 0 {
            return Ok(());
        }
        let payload = &mut buffer[..received];
        decode.apply_keystream(payload);
        encode.apply_keystream(payload);
        write_relay_chunk(&mut destination, payload).await?;
        counter.fetch_add(received as u64, Relaxed);
        // A TCP read can split the initial four-byte acknowledgement.
        // Do not infer frame boundaries from individual socket reads.
        if let Some(replies) = replies {
            pending += received as u64;
            if pending > 4 {
                replies.fetch_add(pending, Relaxed);
                pending = 0;
            }
        }
    }
}

async fn write_boundary<T>(
    write: impl std::future::Future<Output = io::Result<T>>,
) -> io::Result<T> {
    let deadline = Instant::now() + RELAY_WRITE_TIMEOUT;
    let result = timeout_at(deadline, write)
        .await
        .map_err(|_| io::Error::from(io::ErrorKind::TimedOut))?;
    if Instant::now() >= deadline {
        return Err(io::ErrorKind::TimedOut.into());
    }
    result
}

/// A slow receiver can take longer than one timeout to consume a chunk.
/// Only an actual write can start the next interval.
pub(crate) async fn write_relay_chunk(
    destination: &mut (impl AsyncWrite + Unpin),
    mut payload: &[u8],
) -> io::Result<()> {
    while !payload.is_empty() {
        let n = write_boundary(destination.write(payload)).await?;
        if n == 0 {
            return Err(io::ErrorKind::WriteZero.into());
        }
        payload = &payload[n..];
    }
    write_boundary(destination.flush()).await
}

#[cfg(test)]
mod tests;
