use std::collections::HashMap;
use std::future::{Future, pending};
use std::io;
use std::net::{IpAddr, SocketAddr, ToSocketAddrs};
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::task::{Context, Poll};
use std::time::Duration;

use ctr::cipher::StreamCipher;
use futures_util::{
    SinkExt, StreamExt,
    stream::{FuturesUnordered, SplitSink, SplitStream},
};
use socket2::{SockRef, TcpKeepalive};
#[cfg(test)]
use tokio::io::AsyncWriteExt;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, ReadBuf, ReadHalf, WriteHalf};
use tokio::net::TcpStream;
use tokio::sync::{Semaphore, watch};
use tokio::time::{Instant, sleep_until, timeout, timeout_at};
use tokio_rustls::TlsConnector;
use tokio_rustls::rustls::{
    ClientConfig, DigitallySignedStruct, Error as TlsError, RootCertStore, SignatureScheme,
    client::{
        Resumption, WebPkiServerVerifier,
        danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier},
    },
    pki_types::{CertificateDer, ServerName, UnixTime},
};
use tokio_tungstenite::tungstenite::{
    Message,
    client::IntoClientRequest,
    http::{
        HeaderValue, StatusCode,
        header::{SEC_WEBSOCKET_EXTENSIONS, SEC_WEBSOCKET_PROTOCOL},
    },
    protocol::WebSocketConfig,
};
use tokio_tungstenite::{WebSocketStream, client_async_with_config};

use crate::DataCenter;
use crate::dns::Resolver;
use crate::obfuscated::{Cipher, INIT_LEN};
use crate::packets::Packets;
use crate::server::{
    COPY_BUFFER_SIZE, ProxyStats, RELAY_WRITE_TIMEOUT as WRITE_TIMEOUT, write_relay_chunk,
};

mod android;
mod media;
#[cfg(test)]
mod parity;

const MAX_HEADERS: usize = 32 * 1024;
const MAX_MESSAGE: usize = 16 * 1024 * 1024;
const WORKER_MAX_MESSAGE: usize = 2 * 1024 * 1024;
const SETUP_TIMEOUT: Duration = Duration::from_secs(8);
const CONNECT_HEDGE: Duration = Duration::from_millis(150);
// Give the next independent route a head start over a second IP on this one.
const ADDRESS_HEDGE: Duration = Duration::from_millis(250);
const ADDRESS_ATTEMPT: Duration = Duration::from_millis(1500);
const COOLDOWN: Duration = Duration::from_secs(30);
const CLOSE_TIMEOUT: Duration = Duration::from_secs(1);
const MAX_ROUTE_ATTEMPTS: usize = 4;
const MAX_DIALS: usize = 8;
const MAX_DNS_ADDRESSES: usize = 8;
const INITIAL_RESPONSE_BUDGET: Duration = Duration::from_secs(20);
const QUICK_ACK_BYTES: usize = 4;
const KEEPALIVE_INTERVAL: Duration = Duration::from_secs(30);
const KEEPALIVE_REPLY_TIMEOUT: Duration = Duration::from_secs(30);

#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug)]
pub(crate) enum WebSocketKind {
    Direct,
    Relay,
    Worker,
}

// Keep the choice of framing independent of media feedback. Desktop uses
// Tungstenite even for measured transfers and never acquires Android probes.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub(crate) enum WebSocketMode {
    Desktop,
    DesktopMedia(DataCenter),
    Android(DataCenter),
}

impl WebSocketMode {
    pub(crate) fn streaming(self) -> bool {
        matches!(self, Self::Android(_))
    }

    fn key(self) -> Option<DataCenter> {
        match self {
            Self::Desktop => None,
            Self::DesktopMedia(key) | Self::Android(key) => Some(key),
        }
    }
}

#[derive(Clone, PartialEq, Eq, Hash, Debug)]
pub(crate) struct Destination {
    pub(crate) address: Option<SocketAddr>,
    pub(crate) domain: String,
    pub(crate) path: String,
    pub(crate) alternate_sni: Option<&'static str>,
    pub(crate) kind: WebSocketKind,
}

impl Destination {
    pub(crate) fn fixed(
        domain: &str,
        path: &str,
        address: SocketAddr,
        alternate_sni: Option<&'static str>,
    ) -> Self {
        Self {
            address: Some(address),
            domain: domain.to_owned(),
            path: path.to_owned(),
            alternate_sni,
            kind: WebSocketKind::Direct,
        }
    }

    pub(crate) fn dns(domain: String, path: String, kind: WebSocketKind) -> Self {
        Self {
            address: None,
            domain,
            path,
            alternate_sni: None,
            kind,
        }
    }

    fn max_message(&self) -> usize {
        match self.kind {
            WebSocketKind::Worker => WORKER_MAX_MESSAGE,
            _ => MAX_MESSAGE,
        }
    }
}

type Wire = HeaderBound<tokio_rustls::client::TlsStream<TcpStream>>;
type Socket = WebSocketStream<Wire>;

pub(crate) struct OpenWebSocket {
    socket: Socket,
    mode: WebSocketMode,
    destination: Destination,
    generation: Generation,
    setup_elapsed: Duration,
    pub(crate) kind: WebSocketKind,
    pub(crate) buffered: Vec<Vec<u8>>,
}

// A network reset invalidates all pending attempts. A successful response
// invalidates only older failures for that same DC, role and destination.
#[derive(Clone, Copy, Default)]
struct Generation {
    network: u64,
    confirmations: u64,
}

#[derive(Default)]
struct RouteReport {
    confirmation: u64,
    last_interruption: Option<Instant>,
    degraded_until: Option<Instant>,
}

#[derive(Default)]
struct RouteHealth {
    reports: HashMap<Destination, RouteReport>,
    cooldowns: HashMap<Destination, Instant>,
    preferred: Option<Destination>,
    media: media::Routes,
}

#[derive(Default)]
struct RouteState {
    generation: Generation,
    health: HashMap<Option<DataCenter>, RouteHealth>,
    rate_limited_hosts: HashMap<String, Instant>,
}

impl RouteState {
    fn allows(&self, key: Option<DataCenter>, target: &Destination, now: Instant) -> bool {
        let cooling = self
            .health
            .get(&key)
            .and_then(|health| health.cooldowns.get(target))
            .is_some_and(|until| now < *until);
        let limited = target.kind != WebSocketKind::Direct
            && self
                .rate_limited_hosts
                .get(&target.domain)
                .is_some_and(|until| now < *until);
        !cooling && !limited
    }
}

pub(crate) struct WebSocketRoute {
    tls: Arc<ClientConfig>,
    verifier: Arc<WebPkiServerVerifier>,
    dial_slots: Semaphore,
    media_slots: Semaphore,
    resolver: Resolver,
    state: Mutex<RouteState>,
    rotation: AtomicUsize,
    #[cfg(test)]
    pub(crate) offline_opens: Option<Arc<AtomicUsize>>,
}

impl WebSocketRoute {
    pub(crate) fn reset(&self) {
        self.reset_routes(false);
    }

    pub(crate) fn network_changed(&self) {
        self.reset_routes(true);
    }

    fn reset_routes(&self, network_replaced: bool) {
        // A DNS-only refresh also invalidates outstanding lookups. Keep the
        // server's rate limit on this network until its original expiry.
        self.resolver.reset();
        let mut state = self.state.lock().expect("WebSocket route state");
        state.generation.network = state.generation.network.wrapping_add(1);
        state.health.clear();
        if network_replaced {
            state.rate_limited_hosts.clear();
        }
    }

    fn generation(&self) -> Generation {
        self.state.lock().expect("WebSocket route state").generation
    }

    pub(crate) fn rotation(&self) -> usize {
        self.rotation.fetch_add(1, Ordering::Relaxed)
    }

    pub(crate) fn telegram() -> Self {
        let roots = RootCertStore::from_iter(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
        Self::with_roots(roots)
    }

    fn with_roots(roots: RootCertStore) -> Self {
        let provider = Arc::new(tokio_rustls::rustls::crypto::ring::default_provider());
        let verifier =
            WebPkiServerVerifier::builder_with_provider(Arc::new(roots), Arc::clone(&provider))
                .build()
                .expect("trusted WebSocket certificate roots");
        let tls = ClientConfig::builder_with_provider(provider)
            .with_safe_default_protocol_versions()
            .expect("ring supports the default TLS versions")
            .dangerous()
            .with_custom_certificate_verifier(verifier.clone())
            .with_no_client_auth();
        Self {
            tls: Arc::new(tls),
            verifier,
            dial_slots: Semaphore::new(MAX_DIALS),
            media_slots: Semaphore::new(MAX_DIALS - 1),
            resolver: Resolver::new(),
            state: Mutex::default(),
            rotation: AtomicUsize::default(),
            #[cfg(test)]
            offline_opens: None,
        }
    }

    /// Race authenticated upgrades only. Once the first relay init may have
    /// been transmitted, a write failure ends the session rather than
    /// replaying the init on a different route.
    pub(crate) async fn open(
        &self,
        mode: WebSocketMode,
        destinations: &[Destination],
        relay_init: &[u8; INIT_LEN],
    ) -> io::Result<Option<OpenWebSocket>> {
        // Admission tests must never resolve or contact an actual destination.
        #[cfg(test)]
        if let Some(opens) = &self.offline_opens {
            opens.fetch_add(1, Ordering::Relaxed);
            return Ok(None);
        }
        let started_at = Instant::now();
        let deadline = started_at + SETUP_TIMEOUT;
        let generation = self.generation();
        let key = mode.key();
        let Some((target, mut socket)) = self.race(mode, destinations, deadline, generation).await
        else {
            return Ok(None);
        };
        if Instant::now() >= deadline {
            self.cool_down(key, target, generation, false);
            return Ok(None);
        }
        let sent = timeout_at(
            deadline,
            socket.send(Message::Binary(relay_init.to_vec().into())),
        )
        .await
        .map_err(timed_out)
        .and_then(|result| result.map_err(ws_error));
        if sent.is_err() || Instant::now() >= deadline {
            self.cool_down(key, target, generation, false);
            return Err(sent.err().unwrap_or_else(|| io::ErrorKind::TimedOut.into()));
        }
        if key.is_none() {
            // Desktop chat has setup feedback only. Never let a slower
            // concurrent setup error undo a successful authenticated upgrade.
            self.confirm(None, target, generation);
        }
        Ok(Some(OpenWebSocket {
            socket,
            mode,
            destination: target.clone(),
            generation,
            setup_elapsed: started_at.elapsed(),
            kind: target.kind,
            buffered: Vec::new(),
        }))
    }

    fn candidates<'a>(
        &self,
        mode: WebSocketMode,
        destinations: &'a [Destination],
    ) -> Vec<&'a Destination> {
        let key = mode.key();
        let mut state = self.state.lock().expect("WebSocket route state");
        let now = Instant::now();
        state
            .rate_limited_hosts
            .retain(|_, cooldown| now < *cooldown);
        let mut healthy: Vec<_> = destinations
            .iter()
            .filter(|target| state.allows(key, target, now))
            .collect();
        let health = state.health.entry(key).or_default();
        health.cooldowns.retain(|_, cooldown| now < *cooldown);
        if key.is_some_and(|dc| dc.media) {
            health.media.order(&mut healthy, now, mode.streaming());
        } else if let Some(preferred) = &health.preferred
            && let Some(index) = healthy.iter().position(|target| *target == preferred)
        {
            healthy[..=index].rotate_right(1);
        }
        // A degraded route remains eligible if the alternative also stalls.
        // The active transport is never replaced or replayed.
        if healthy.len() > 1 && !health.reports.is_empty() {
            healthy.sort_by_key(|target| {
                health
                    .reports
                    .get(*target)
                    .and_then(|report| report.degraded_until)
                    .is_some_and(|until| now < until)
            });
        }
        healthy.truncate(MAX_ROUTE_ATTEMPTS);
        healthy
    }

    fn cool_down(
        &self,
        key: Option<DataCenter>,
        destination: &Destination,
        generation: Generation,
        rate_limited: bool,
    ) {
        let mut state = self.state.lock().expect("WebSocket route state");
        if state.generation.network != generation.network {
            return;
        }
        let retry_at = Instant::now() + COOLDOWN;
        // A service-side rate limit applies to the relay hostname, including
        // other traffic groups using it. Other failures remain route-specific.
        if rate_limited && destination.kind != WebSocketKind::Direct {
            state
                .rate_limited_hosts
                .insert(destination.domain.clone(), retry_at);
        }
        let health = state.health.entry(key).or_default();
        if !rate_limited
            && health
                .reports
                .get(destination)
                .is_some_and(|report| report.confirmation > generation.confirmations)
        {
            return;
        }
        health.cooldowns.insert(destination.clone(), retry_at);
        health.media.forget(destination);
        if health.preferred.as_ref() == Some(destination) {
            health.preferred = None;
        }
    }

    fn confirm(
        &self,
        key: impl Into<Option<DataCenter>>,
        destination: &Destination,
        generation: Generation,
    ) -> u64 {
        let mut state = self.state.lock().expect("WebSocket route state");
        if state.generation.network != generation.network {
            return 0;
        }
        state.generation.confirmations = state.generation.confirmations.saturating_add(1);
        let sequence = state.generation.confirmations;
        let key = key.into();
        let health = state.health.entry(key).or_default();
        health
            .reports
            .entry(destination.clone())
            .or_default()
            .confirmation = sequence;
        health.cooldowns.remove(destination);
        if key.is_some_and(|dc| !dc.media) {
            health.preferred = Some(destination.clone());
        }
        sequence
    }

    pub(crate) async fn relay(
        &self,
        opened: OpenWebSocket,
        client: &mut (impl AsyncRead + AsyncWrite + Unpin),
        ciphers: [Cipher; 4],
        packets: Packets,
        stats: &ProxyStats,
    ) -> io::Result<()> {
        let OpenWebSocket {
            socket,
            mode,
            destination,
            generation,
            setup_elapsed,
            buffered,
            ..
        } = opened;
        let feedback = mode.key().map(|key| RouteFeedback {
            route: self,
            key,
            streaming: mode.streaming(),
            destination: &destination,
            generation,
            first_reply_window: INITIAL_RESPONSE_BUDGET.saturating_sub(setup_elapsed),
        });
        transfer(socket, client, ciphers, packets, stats, feedback, buffered).await
    }

    async fn race<'a>(
        &self,
        mode: WebSocketMode,
        destinations: &'a [Destination],
        deadline: Instant,
        generation: Generation,
    ) -> Option<(&'a Destination, Socket)> {
        let key = mode.key();
        let attempts: Vec<_> = self
            .candidates(mode, destinations)
            .into_iter()
            .map(|target| (target, Arc::new(AtomicBool::new(false))))
            .collect();
        let mut next = 0;
        let mut active = FuturesUnordered::new();
        let mut hedge = Instant::now();

        loop {
            if active.is_empty() {
                let (target, connecting) = attempts.get(next)?;
                active.push(self.attempt(
                    target,
                    Arc::clone(connecting),
                    mode,
                    generation,
                    deadline,
                ));
                next += 1;
                hedge = Instant::now() + CONNECT_HEDGE;
            }

            tokio::select! {
                biased;
                _ = sleep_until(deadline) => {
                    for (target, connecting) in &attempts {
                        if connecting.load(Ordering::Relaxed) {
                            self.cool_down(key, target, generation, false);
                        }
                    }
                    return None;
                }
                Some(attempt) = active.next() => {
                    let Some((target, result)) = attempt else { continue };
                    match result {
                        Ok(socket) => return Some((target, socket)),
                        Err(error) => self.cool_down(
                            key, target, generation,
                            error.get_ref().is_some_and(|cause| cause.is::<RateLimitedHandshake>()),
                        ),
                    }
                }
                _ = sleep_until(hedge), if next < attempts.len() => {
                    let (target, connecting) = &attempts[next];
                    active.push(self.attempt(target, Arc::clone(connecting), mode, generation, deadline));
                    next += 1;
                    hedge = Instant::now() + CONNECT_HEDGE;
                }
            }
        }
    }

    async fn attempt<'a>(
        &self,
        target: &'a Destination,
        connecting: Arc<AtomicBool>,
        mode: WebSocketMode,
        generation: Generation,
        deadline: Instant,
    ) -> Option<(&'a Destination, io::Result<Socket>)> {
        let key = mode.key();
        // DNS has its own bounded workers and shared lookups. A stalled lookup
        // must not take the TCP slot needed by a fixed-address hedge.
        let resolved;
        let addresses = if let Some(address) = &target.address {
            std::slice::from_ref(address)
        } else {
            if !self.can_attempt(key, target, generation) {
                return None;
            }
            let result = resolve_dns(&self.resolver, &target.domain, Some(&connecting)).await;
            // Only a running DNS lookup or a real dial counts at the deadline.
            // In particular, waiting for a TCP slot after a cache hit does not.
            let started = connecting.swap(false, Ordering::Relaxed);
            resolved = match result {
                Ok(addresses) => addresses,
                Err(error) => return started.then_some((target, Err(error))),
            };
            &resolved
        };
        // Wait on the media quota first. Queuing on the shared semaphore
        // would otherwise let media take the last permit ahead of a chat.
        let queued_at = Instant::now();
        let media_slots = key.is_some_and(|dc| dc.media).then_some(&self.media_slots);
        let _media = match media_slots {
            Some(slots) => Some(slots.acquire().await.expect("media setup pool")),
            None => None,
        };
        let _slot = self.dial_slots.acquire().await.expect("route setup pool");
        // DNS may have been reset or a different session may have received
        // a 429 while this candidate was waiting for a slot.
        if !self.can_attempt(key, target, generation) {
            return None;
        }
        // A slot released near the deadline may still give us a quick win.
        // If a local queue cost at least one hedge interval and left less
        // than one address attempt, don't blame the host for the global
        // timeout. An explicit error (including HTTP 429) still counts.
        let now = Instant::now();
        let count_timeout = now - queued_at < ADDRESS_HEDGE
            || deadline.saturating_duration_since(now) >= ADDRESS_ATTEMPT;
        connecting.store(count_timeout, Ordering::Relaxed);
        let result = self
            .connect(target, mode.streaming(), media_slots, addresses)
            .await;
        connecting.store(false, Ordering::Relaxed);
        Some((target, result))
    }

    fn can_attempt(
        &self,
        key: Option<DataCenter>,
        target: &Destination,
        generation: Generation,
    ) -> bool {
        let state = self.state.lock().expect("WebSocket route state");
        state.generation.network == generation.network && state.allows(key, target, Instant::now())
    }

    async fn connect_tls(
        address: SocketAddr,
        kind: WebSocketKind,
        connector: &TlsConnector,
        name: ServerName<'static>,
    ) -> io::Result<tokio_rustls::client::TlsStream<TcpStream>> {
        let peer = TcpStream::connect(address).await?;
        peer.set_nodelay(true)?;
        if kind == WebSocketKind::Direct {
            // Some Telegram API endpoints close the socket on a client Ping.
            let keepalive = TcpKeepalive::new().with_time(Duration::from_secs(60));
            #[cfg(any(
                target_os = "linux",
                target_os = "android",
                target_os = "macos",
                windows
            ))]
            let keepalive = keepalive
                .with_interval(Duration::from_secs(10))
                .with_retries(3);
            let _ = SockRef::from(&peer).set_tcp_keepalive(&keepalive);
        }
        connector.connect(name, peer).await
    }

    async fn connect(
        &self,
        destination: &Destination,
        streaming: bool,
        media_slots: Option<&Semaphore>,
        addresses: &[SocketAddr],
    ) -> io::Result<Socket> {
        let origin = ServerName::try_from(destination.domain.clone()).map_err(invalid_name)?;
        let (tls, name) = match destination.alternate_sni {
            None => (Arc::clone(&self.tls), origin),
            Some(sni) => {
                let mut config = self.tls.as_ref().clone();
                config
                    .dangerous()
                    .set_certificate_verifier(Arc::new(OriginVerifier {
                        origin,
                        inner: Arc::clone(&self.verifier),
                    }));
                // An alternate SNI is only a network handshake input. Recheck
                // the requested origin in WebPKI on each connection.
                config.resumption = Resumption::disabled();
                (
                    Arc::new(config),
                    ServerName::try_from(sni).map_err(invalid_name)?,
                )
            }
        };
        // A listening TCP port may never complete TLS. Require a verified
        // transport before picking an IP. Only that IP receives the Upgrade,
        // so an HTTP 429 can never trigger a retry on another address.
        let connector = TlsConnector::from(tls);
        let secured = connect_resolved(addresses, &self.dial_slots, media_slots, |address| {
            Self::connect_tls(address, destination.kind, &connector, name.clone())
        })
        .await?;
        let mut request = format!("wss://{}{}", destination.domain, destination.path)
            .into_client_request()
            .map_err(ws_error)?;
        request
            .headers_mut()
            .insert(SEC_WEBSOCKET_PROTOCOL, HeaderValue::from_static("binary"));
        let max_message = destination.max_message();
        let limits = WebSocketConfig::default()
            .read_buffer_size(COPY_BUFFER_SIZE)
            .write_buffer_size(COPY_BUFFER_SIZE)
            .max_write_buffer_size(max_message + 2 * COPY_BUFFER_SIZE)
            .max_frame_size(Some(max_message))
            .max_message_size(Some(max_message));
        let (socket, response) =
            client_async_with_config(request, HeaderBound::new(secured, streaming), Some(limits))
                .await
                .map_err(handshake_error)?;
        let mut protocols = response.headers().get_all(SEC_WEBSOCKET_PROTOCOL).iter();
        if protocols.next().map(|value| value.as_bytes()) != Some(b"binary")
            || protocols.next().is_some()
            || response.headers().contains_key(SEC_WEBSOCKET_EXTENSIONS)
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid upstream WebSocket protocol",
            ));
        }
        Ok(socket)
    }
}

#[cfg(feature = "cf-http2")]
pub(crate) async fn connect_dns(
    resolver: &Resolver,
    domain: &str,
    spare_slots: &Semaphore,
    media_slots: Option<&Semaphore>,
    connecting: Option<&AtomicBool>,
) -> io::Result<TcpStream> {
    let addresses = resolve_dns(resolver, domain, connecting).await?;
    connect_resolved(&addresses, spare_slots, media_slots, TcpStream::connect).await
}

async fn resolve_dns(
    resolver: &Resolver,
    domain: &str,
    connecting: Option<&AtomicBool>,
) -> io::Result<Arc<[SocketAddr]>> {
    resolver
        .resolve_for_attempt(domain, connecting, |name| {
            let source = (name, 443).to_socket_addrs()?;
            Ok(preferred_addresses(source))
        })
        .await
}

fn eligible_dns_address(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(address) => {
            let [first, second, _, _] = address.octets();
            first != 0
                && first < 224
                && !(first == 100 && (64..=127).contains(&second))
                && !address.is_loopback()
                && !address.is_private()
                && !address.is_link_local()
                && !address.is_documentation()
        }
        IpAddr::V6(address) => {
            if let Some(mapped) = address.to_ipv4_mapped() {
                return eligible_dns_address(mapped.into());
            }
            !address.is_unspecified()
                && !address.is_loopback()
                && !address.is_multicast()
                && !address.is_unique_local()
                && !address.is_unicast_link_local()
        }
    }
}

fn preferred_addresses(source: impl Iterator<Item = SocketAddr>) -> Vec<SocketAddr> {
    let mut addresses = Vec::new();
    for candidate in source
        .take(64)
        .filter(|address| eligible_dns_address(address.ip()))
    {
        if !addresses.contains(&candidate) {
            addresses.push(candidate);
        }
    }
    // Keep an IPv4 lead without spending the entire setup deadline on that
    // family before an IPv6 address has a chance.
    let (ipv4, ipv6): (Vec<_>, Vec<_>) = addresses
        .into_iter()
        .partition(|address| address.ip().to_canonical().is_ipv4());
    let mut ipv4 = ipv4.into_iter();
    let mut ipv6 = ipv6.into_iter();
    let mut ordered = Vec::with_capacity(MAX_DNS_ADDRESSES);
    for index in 0..MAX_DNS_ADDRESSES {
        let next = if index % 2 == 0 {
            ipv4.next().or_else(|| ipv6.next())
        } else {
            ipv6.next().or_else(|| ipv4.next())
        };
        let Some(address) = next else { break };
        ordered.push(address);
    }
    ordered
}

async fn connect_resolved<T, F: Future<Output = io::Result<T>>>(
    addresses: &[SocketAddr],
    spare_slots: &Semaphore,
    media_slots: Option<&Semaphore>,
    connect: impl Fn(SocketAddr) -> F,
) -> io::Result<T> {
    if let [only] = addresses {
        return connect(*only).await;
    }
    if addresses.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::NotFound,
            "no usable result from upstream DNS",
        ));
    }
    // The caller already owns one dial slot and the overall setup deadline.
    // Drop losing transports before any HTTP or application bytes are sent.
    let untried = AtomicUsize::new(addresses.len());
    let attempt = |index: usize| {
        let open = connect(addresses[index]);
        let last = untried.fetch_sub(1, Ordering::Relaxed) == 1;
        let untried = &untried;
        async move {
            if last {
                return open.await;
            }
            // Retire a slow handshake only to make room for an untried IP.
            // Once the last dial has started, either in-flight transport may
            // still win within the caller's original setup deadline.
            tokio::pin!(open);
            match timeout(ADDRESS_ATTEMPT, &mut open).await {
                Ok(result) => result,
                Err(_) if untried.load(Ordering::Relaxed) == 0 => open.await,
                Err(error) => Err(timed_out(error)),
            }
        }
    };
    // Drop active sockets before returning the extra permit, including on cancellation.
    let mut spare = None;
    let mut active = FuturesUnordered::new();
    active.push(attempt(0));
    let mut next = 1;
    let mut may_hedge = true;
    let mut hedge = Instant::now() + ADDRESS_HEDGE;
    loop {
        tokio::select! {
            biased;
            Some(result) = active.next() => {
                match result {
                    Ok(socket) => return Ok(socket),
                    Err(error) if active.is_empty() && next == addresses.len() => return Err(error),
                    Err(_) => {}
                }
                spare.take();
                if active.is_empty() {
                    active.push(attempt(next));
                    next += 1;
                    hedge = Instant::now() + ADDRESS_HEDGE;
                } else {
                    hedge = Instant::now();
                }
                may_hedge = true;
            }
            _ = sleep_until(hedge), if may_hedge && next < addresses.len() => {
                may_hedge = false;
                // Never wait while holding our first slot. Under load we
                // can still advance serially and leave queued routes alone.
                if let Ok(media) = media_slots.map(Semaphore::try_acquire).transpose()
                    && let Ok(permit) = spare_slots.try_acquire()
                {
                    spare = Some((permit, media));
                    active.push(attempt(next));
                    next += 1;
                }
            }
        }
    }
}

fn invalid_name(_: tokio_rustls::rustls::pki_types::InvalidDnsNameError) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, "invalid TLS domain")
}

fn timed_out(_: tokio::time::error::Elapsed) -> io::Error {
    io::Error::from(io::ErrorKind::TimedOut)
}

#[derive(Debug)]
struct OriginVerifier {
    origin: ServerName<'static>,
    inner: Arc<WebPkiServerVerifier>,
}

impl ServerCertVerifier for OriginVerifier {
    fn verify_server_cert(
        &self,
        end: &CertificateDer<'_>,
        intermediates: &[CertificateDer<'_>],
        _: &ServerName<'_>,
        ocsp: &[u8],
        time: UnixTime,
    ) -> Result<ServerCertVerified, TlsError> {
        self.inner
            .verify_server_cert(end, intermediates, &self.origin, ocsp, time)
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        signature: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, TlsError> {
        self.inner.verify_tls12_signature(message, cert, signature)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        signature: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, TlsError> {
        self.inner.verify_tls13_signature(message, cert, signature)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.inner.supported_verify_schemes()
    }
}

struct RouteFeedback<'a> {
    route: &'a WebSocketRoute,
    key: DataCenter,
    streaming: bool,
    destination: &'a Destination,
    generation: Generation,
    first_reply_window: Duration,
}

impl RouteFeedback<'_> {
    fn interrupted(&self, confirmation: u64, now: Instant) {
        let mut state = self.route.state.lock().expect("WebSocket route state");
        if state.generation.network != self.generation.network {
            return;
        }
        let Some(report) = state
            .health
            .get_mut(&Some(self.key))
            .and_then(|health| health.reports.get_mut(self.destination))
        else {
            return;
        };
        if report.confirmation != confirmation {
            return;
        }
        if report
            .last_interruption
            .is_some_and(|last| now.duration_since(last) <= COOLDOWN)
        {
            report.degraded_until = Some(now + COOLDOWN);
            report.last_interruption = None;
        } else {
            report.last_interruption = Some(now);
        }
    }

    fn observe_media(&self, sample: media::Observation, now: Instant) {
        let mut state = self.route.state.lock().expect("WebSocket route state");
        if state.generation.network == self.generation.network
            && state.allows(Some(self.key), self.destination, now)
        {
            state
                .health
                .entry(Some(self.key))
                .or_default()
                .media
                .observe(self.destination, sample, now);
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum FirstReply {
    WaitingForRequest,
    WaitingForReply(Instant),
    Confirmed,
}

async fn first_reply_deadline(
    enabled: bool,
    mut first_reply: watch::Receiver<FirstReply>,
) -> io::Result<()> {
    if enabled {
        loop {
            let current = *first_reply.borrow_and_update();
            match current {
                FirstReply::WaitingForRequest => {
                    if first_reply.changed().await.is_err() {
                        break;
                    }
                }
                FirstReply::WaitingForReply(deadline) => tokio::select! {
                    biased;
                    _ = sleep_until(deadline) => return Err(io::ErrorKind::TimedOut.into()),
                    _ = first_reply.changed() => {}
                },
                FirstReply::Confirmed => break,
            }
        }
    }
    pending().await
}

// Keep polling the same send: restarting a partly written WebSocket frame would
// duplicate bytes. Only successful writes to the transport extend its budget.
async fn send_frame(
    progress: &Mutex<Instant>,
    send: impl Future<Output = io::Result<()>>,
) -> io::Result<()> {
    let mut deadline = Instant::now() + WRITE_TIMEOUT;
    tokio::pin!(send);
    loop {
        let result = timeout_at(deadline, &mut send).await;
        if Instant::now() >= deadline {
            deadline = *progress.lock().expect("write progress") + WRITE_TIMEOUT;
            if Instant::now() >= deadline {
                return Err(io::ErrorKind::TimedOut.into());
            }
        }
        if let Ok(result) = result {
            return result;
        }
    }
}

async fn send_request(
    send: impl Future<Output = io::Result<()>>,
    reply: &watch::Sender<FirstReply>,
    first_reply_window: Duration,
) -> io::Result<()> {
    // The write has its own progress deadline. The server cannot reply to
    // an incomplete request. Never reset a pending or already confirmed reply.
    send.await?;
    reply.send_if_modified(|phase| {
        if *phase == FirstReply::WaitingForRequest {
            *phase = FirstReply::WaitingForReply(Instant::now() + first_reply_window);
            true
        } else {
            false
        }
    });
    Ok(())
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Inbound {
    Reading(Instant),
    Delivering(Instant),
}

async fn peer_liveness<F: Future<Output = io::Result<()>>>(
    mut inbound: watch::Receiver<Inbound>,
    mut send_ping: impl FnMut() -> F,
) -> io::Result<()> {
    loop {
        let current = *inbound.borrow_and_update();
        let Inbound::Reading(since) = current else {
            // While delivering a frame, the local write deadline applies.
            // We cannot read a Pong until the next socket read.
            inbound
                .changed()
                .await
                .map_err(|_| io::ErrorKind::ConnectionAborted)?;
            continue;
        };
        sleep_until(since + KEEPALIVE_INTERVAL).await;
        if *inbound.borrow() != current {
            continue;
        }
        send_ping().await?;
        // A successful local write alone says nothing about the peer. Allow
        // a Pong or other valid incoming progress to satisfy the probe.
        let deadline = Instant::now() + KEEPALIVE_REPLY_TIMEOUT;
        let (Inbound::Reading(received_at) | Inbound::Delivering(received_at)) =
            *timeout_at(deadline, inbound.wait_for(|state| *state != current))
                .await
                .map_err(timed_out)?
                .map_err(|_| io::ErrorKind::ConnectionAborted)?;
        if received_at >= deadline {
            return Err(io::ErrorKind::TimedOut.into());
        }
    }
}

enum UpstreamWriter<'a> {
    Desktop(SplitSink<&'a mut Socket, Message>),
    Android(WriteHalf<&'a mut Wire>),
}

impl UpstreamWriter<'_> {
    async fn binary(&mut self, data: Vec<u8>) -> io::Result<()> {
        match self {
            Self::Desktop(socket) => socket
                .send(Message::Binary(data.into()))
                .await
                .map_err(ws_error),
            Self::Android(socket) => android::send(socket, 2, data).await,
        }
    }

    async fn control(&mut self, opcode: u8, data: Vec<u8>) -> io::Result<()> {
        match self {
            Self::Desktop(_) => Ok(()), // Tungstenite handles control frames.
            Self::Android(socket) => android::send(socket, opcode, data).await,
        }
    }
}

enum UpstreamReader<'a> {
    Desktop(SplitStream<&'a mut Socket>),
    Android(android::Frames<ReadHalf<&'a mut Wire>>),
}

enum Receive<'a> {
    Streamed(&'a mut [u8], usize),
    Buffered(Message),
    Ping(Vec<u8>),
    Pong,
    Close(Vec<u8>),
    Eof,
}

impl UpstreamReader<'_> {
    async fn next<'a>(&mut self, buffer: &'a mut [u8]) -> io::Result<Receive<'a>> {
        match self {
            Self::Desktop(socket) => {
                Ok(match socket.next().await.transpose().map_err(ws_error)? {
                    Some(message) => Receive::Buffered(message),
                    None => Receive::Eof,
                })
            }
            Self::Android(socket) => Ok(match socket.next(buffer).await? {
                android::Frame::Data(count) => {
                    Receive::Streamed(&mut buffer[..count], socket.message_received())
                }
                android::Frame::Ping(payload) => Receive::Ping(payload),
                android::Frame::Pong => Receive::Pong,
                android::Frame::Close(payload) => Receive::Close(payload),
            }),
        }
    }
}

enum DownlinkData<'a> {
    Writable(&'a mut [u8]),
    Shared(&'a [u8]),
}

enum TransferError {
    Client(io::Error),
    Upstream(io::Error),
}

async fn transfer(
    socket: Socket,
    client: &mut (impl AsyncRead + AsyncWrite + Unpin),
    [
        mut client_read,
        mut relay_write,
        mut relay_read,
        mut client_write,
    ]: [Cipher; 4],
    mut packets: Packets,
    stats: &ProxyStats,
    feedback: Option<RouteFeedback<'_>>,
    buffered: Vec<Vec<u8>>,
) -> io::Result<()> {
    let (mut client_source, mut client_destination) = tokio::io::split(client);
    let android = feedback.as_ref().is_some_and(|route| route.streaming);
    let probe_peer = android
        && feedback
            .as_ref()
            .is_some_and(|route| route.destination.kind != WebSocketKind::Direct);
    let first_reply_window = feedback
        .as_ref()
        .map_or(INITIAL_RESPONSE_BUDGET, |route| route.first_reply_window);
    let (reply, replies) = watch::channel(FirstReply::WaitingForRequest);
    let (inbound, received) = watch::channel(Inbound::Reading(Instant::now()));
    let progress = Arc::clone(&socket.get_ref().write_progress);
    let mut socket = Some(socket);
    let mut wire = android.then(|| socket.take().expect("selected WebSocket").into_inner());
    let mut confirmation = 0;
    let requests = AtomicUsize::new(0);
    let outcome = {
        let (to_relay, mut from_relay) = if let Some(wire) = &mut wire {
            let (read, write) = tokio::io::split(wire);
            let limit = feedback
                .as_ref()
                .expect("Android feedback")
                .destination
                .max_message();
            (
                UpstreamWriter::Android(write),
                UpstreamReader::Android(android::Frames::new(read, limit)),
            )
        } else {
            let (write, read) = socket.as_mut().expect("selected WebSocket").split();
            (
                UpstreamWriter::Desktop(write),
                UpstreamReader::Desktop(read),
            )
        };
        let to_relay = tokio::sync::Mutex::new(to_relay);
        let write_binary = |packet: Vec<u8>| async {
            let written = packet.len();
            send_frame(&progress, async {
                to_relay.lock().await.binary(packet).await
            })
            .await?;
            stats.add_upload(written);
            if feedback.as_ref().is_some_and(|route| route.key.media) {
                requests.fetch_add(1, Ordering::Relaxed);
            }
            Ok::<_, io::Error>(())
        };
        let uplink = async {
            let mut buffer = vec![0; COPY_BUFFER_SIZE];
            let mut buffered = buffered.into_iter();
            let mut time_first_request = feedback.is_some();
            loop {
                let bytes = if let Some(chunk) = buffered.next() {
                    buffer[..chunk.len()].copy_from_slice(&chunk);
                    chunk.len()
                } else {
                    client_source
                        .read(&mut buffer)
                        .await
                        .map_err(TransferError::Client)?
                };
                if bytes == 0 {
                    let mut tail = packets.take();
                    if !tail.is_empty() {
                        relay_write.apply_keystream(&mut tail);
                        write_binary(tail).await.map_err(TransferError::Upstream)?;
                    }
                    return Ok(());
                }
                let payload = &mut buffer[..bytes];
                client_read.apply_keystream(payload);
                for mut packet in packets.push(payload) {
                    relay_write.apply_keystream(&mut packet);
                    if time_first_request && packets.started_forwarding() {
                        time_first_request = false;
                        send_request(write_binary(packet), &reply, first_reply_window).await
                    } else {
                        write_binary(packet).await
                    }
                    .map_err(TransferError::Upstream)?;
                }
            }
        };
        let downlink = async {
            let media_feedback = feedback.as_ref().filter(|feedback| feedback.key.media);
            let mut media_transfer = media::MediaTransfer::default();
            let mut measuring = false;
            let mut last_delivery = None;
            let mut last_requests = 0;
            let mut input = if android {
                vec![0; COPY_BUFFER_SIZE]
            } else {
                Vec::new()
            };
            loop {
                if probe_peer {
                    inbound.send_replace(Inbound::Reading(Instant::now()));
                }
                let message = from_relay
                    .next(&mut input)
                    .await
                    .map_err(TransferError::Upstream)?;
                let received_at = feedback.as_ref().map(|_| Instant::now());
                if probe_peer && let Some(received_at) = received_at {
                    inbound.send_replace(Inbound::Delivering(received_at));
                }
                let mut owned;
                let shared;
                let (mut data, substantive_reply) = match message {
                    Receive::Streamed(data, message_received) => (
                        DownlinkData::Writable(data),
                        message_received > QUICK_ACK_BYTES,
                    ),
                    Receive::Buffered(Message::Binary(data)) => {
                        let substantive = data.len() > QUICK_ACK_BYTES;
                        let data = match data.try_into_mut() {
                            Ok(data) => {
                                owned = data;
                                DownlinkData::Writable(&mut owned)
                            }
                            Err(data) => {
                                shared = data;
                                DownlinkData::Shared(&shared)
                            }
                        };
                        (data, substantive)
                    }
                    // Android handles control frames here. On desktop
                    // Tungstenite handles Ping internally.
                    Receive::Ping(data) => {
                        send_frame(&progress, async {
                            to_relay.lock().await.control(10, data).await
                        })
                        .await
                        .map_err(TransferError::Upstream)?;
                        continue;
                    }
                    Receive::Close(data) => {
                        let _ = timeout(CLOSE_TIMEOUT, async {
                            to_relay.lock().await.control(8, data).await
                        })
                        .await;
                        return Ok(());
                    }
                    Receive::Buffered(Message::Close(_)) | Receive::Eof => return Ok(()),
                    Receive::Buffered(Message::Text(_)) => {
                        return Err(TransferError::Upstream(io::Error::new(
                            io::ErrorKind::InvalidData,
                            "unexpected WebSocket text",
                        )));
                    }
                    _ => continue,
                };
                let size = match &data {
                    DownlinkData::Writable(bytes) => bytes.len(),
                    DownlinkData::Shared(bytes) => bytes.len(),
                };
                let first_reply = *reply.borrow();
                if android
                    && size != 0
                    && matches!(first_reply, FirstReply::WaitingForReply(deadline) if Instant::now() >= deadline)
                {
                    return Err(TransferError::Upstream(io::ErrorKind::TimedOut.into()));
                }
                let mut first_response = None;
                if let Some(feedback) = &feedback
                    && size != 0
                    && substantive_reply
                    && first_reply != FirstReply::Confirmed
                    && (android || matches!(first_reply, FirstReply::WaitingForReply(_)))
                    && reply.send_if_modified(|phase| {
                        if *phase == FirstReply::Confirmed {
                            false
                        } else {
                            *phase = FirstReply::Confirmed;
                            true
                        }
                    })
                {
                    confirmation = feedback.route.confirm(
                        feedback.key,
                        feedback.destination,
                        feedback.generation,
                    );
                    if media_feedback.is_some()
                        && let FirstReply::WaitingForReply(deadline) = first_reply
                    {
                        first_response = received_at
                            .and_then(|at| at.checked_duration_since(deadline - first_reply_window))
                            .filter(|elapsed| *elapsed < first_reply_window);
                    }
                }
                // Shared desktop frames retain their original bytes. Allocate
                // scratch only for this message and reuse it across its writes.
                let mut scratch = Vec::new();
                for offset in (0..size).step_by(COPY_BUFFER_SIZE) {
                    let range = offset..size.min(offset + COPY_BUFFER_SIZE);
                    let payload = match &mut data {
                        DownlinkData::Writable(bytes) => &mut bytes[range],
                        DownlinkData::Shared(bytes) => {
                            let segment = &bytes[range];
                            scratch.clear();
                            scratch.reserve_exact(segment.len());
                            scratch.extend_from_slice(segment);
                            &mut scratch
                        }
                    };
                    relay_read.apply_keystream(payload);
                    client_write.apply_keystream(payload);
                    write_relay_chunk(&mut client_destination, payload)
                        .await
                        .map_err(TransferError::Client)?;
                    stats.add_download(payload.len(), substantive_reply);
                    if let Some(feedback) = media_feedback {
                        let delivered_at = Instant::now();
                        if measuring && substantive_reply && offset == 0 {
                            let count = requests.load(Ordering::Relaxed);
                            if let (Some(last), Some(received)) = (last_delivery, received_at)
                                && media_transfer
                                    .stalled(received.duration_since(last), last_requests != count)
                            {
                                feedback.interrupted(confirmation, received);
                            }
                            last_requests = count;
                        }
                        if let Some(elapsed) = first_response.take() {
                            measuring = true;
                            last_requests = requests.load(Ordering::Relaxed);
                            feedback.observe_media(
                                media::Observation::FirstResponse(elapsed),
                                delivered_at,
                            );
                        }
                        // Quick acknowledgements and unsolicited frames do not
                        // start the goodput window for a later media response.
                        if measuring && substantive_reply {
                            last_delivery = Some(delivered_at);
                            if let Some(sample) =
                                media_transfer.delivered(payload.len(), delivered_at)
                            {
                                feedback.observe_media(sample, delivered_at);
                            }
                        }
                    }
                }
                if size != 0
                    && let UpstreamReader::Android(frames) = &mut from_relay
                {
                    frames.payload_progress();
                }
            }
        };
        let keepalive = async {
            if !probe_peer {
                return pending().await;
            }
            peer_liveness(received, || {
                // A Ping can queue behind a large frame on the same writer.
                send_frame(&progress, async {
                    to_relay.lock().await.control(9, Vec::new()).await
                })
            })
            .await
        };
        tokio::select! {
            result = first_reply_deadline(android, replies) => result.map_err(TransferError::Upstream).map(|()| true),
            result = downlink => result.map(|()| true),
            result = uplink => result.map(|()| false),
            result = keepalive => result.map_err(TransferError::Upstream).map(|()| true),
        }
    };
    // A client may abandon its request before the first reply. Only an
    // upstream close, write/read failure or deadline penalizes the route.
    let (result, upstream_ended) = match outcome {
        Ok(upstream_eof) => (Ok(()), upstream_eof),
        Err(TransferError::Client(error)) => (Err(error), false),
        Err(TransferError::Upstream(error)) => (Err(error), true),
    };
    if upstream_ended
        && result.is_err()
        && confirmation != 0
        && let Some(feedback) = &feedback
    {
        feedback.interrupted(confirmation, Instant::now());
    }
    if android
        && let Some(feedback) = feedback
        && upstream_ended
        && *reply.borrow() != FirstReply::Confirmed
    {
        feedback.route.cool_down(
            Some(feedback.key),
            feedback.destination,
            feedback.generation,
            false,
        );
        stats.record_upstream_failure();
    }
    if let Some(mut socket) = socket {
        // A peer Close already queued its acknowledgement in Tungstenite.
        // Drive that handshake instead of trying to send a second Close.
        let _ = timeout(CLOSE_TIMEOUT, SinkExt::close(&mut socket)).await;
    }
    result
}

fn ws_error(_: tokio_tungstenite::tungstenite::Error) -> io::Error {
    io::Error::new(
        io::ErrorKind::ConnectionAborted,
        "upstream WebSocket failed",
    )
}

#[derive(Debug)]
struct RateLimitedHandshake;

impl std::fmt::Display for RateLimitedHandshake {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("upstream WebSocket rate limited")
    }
}

impl std::error::Error for RateLimitedHandshake {}

fn handshake_error(error: tokio_tungstenite::tungstenite::Error) -> io::Error {
    if matches!(&error, tokio_tungstenite::tungstenite::Error::Http(response)
        if response.status() == StatusCode::TOO_MANY_REQUESTS)
    {
        return io::Error::other(RateLimitedHandshake);
    }
    ws_error(error)
}

/// Retains the existing HTTP upgrade header limit while streaming arbitrary
/// WebSocket data normally once CRLF-CRLF has been read.
pub(crate) struct HeaderBound<S> {
    stream: S,
    write_progress: Arc<Mutex<Instant>>,
    remaining: Option<usize>,
    marker: u32,
    defer_body: bool,
    deferred: std::io::Cursor<Vec<u8>>,
}

impl<S> HeaderBound<S> {
    fn new(stream: S, defer_body: bool) -> Self {
        Self {
            stream,
            write_progress: Arc::new(Mutex::new(Instant::now())),
            remaining: Some(MAX_HEADERS),
            marker: 0,
            defer_body,
            deferred: std::io::Cursor::default(),
        }
    }
}

impl<S: AsyncRead + Unpin> AsyncRead for HeaderBound<S> {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        destination: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        let Some(remaining) = self.remaining else {
            let position = self.deferred.position() as usize;
            let trailing = &self.deferred.get_ref()[position..];
            if !trailing.is_empty() {
                let count = destination.remaining().min(trailing.len());
                destination.put_slice(&trailing[..count]);
                self.deferred.set_position((position + count) as u64);
                return Poll::Ready(Ok(()));
            }
            return Pin::new(&mut self.stream).poll_read(cx, destination);
        };
        if destination.remaining() == 0 {
            return Poll::Ready(Ok(()));
        }
        if remaining == 0 {
            return Poll::Ready(Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "upstream WebSocket headers too large",
            )));
        }
        let mut scratch = [0; 4096];
        let available = remaining.min(destination.remaining()).min(scratch.len());
        let mut input = ReadBuf::new(&mut scratch[..available]);
        match Pin::new(&mut self.stream).poll_read(cx, &mut input) {
            Poll::Ready(Ok(())) => {
                let bytes = input.filled();
                self.remaining = Some(remaining - bytes.len());
                for (offset, &byte) in bytes.iter().enumerate() {
                    self.marker = (self.marker << 8) | u32::from(byte);
                    if self.marker == 0x0d0a0d0a {
                        self.remaining = None;
                        if self.defer_body {
                            // The HTTP parser receives only the upgrade. Preserve any
                            // coalesced WebSocket bytes for the streaming frame reader.
                            let (header, body) = bytes.split_at(offset + 1);
                            self.deferred.get_mut().extend_from_slice(body);
                            destination.put_slice(header);
                            return Poll::Ready(Ok(()));
                        }
                        break;
                    }
                }
                destination.put_slice(bytes);
                Poll::Ready(Ok(()))
            }
            other => other,
        }
    }
}

impl<S: AsyncWrite + Unpin> AsyncWrite for HeaderBound<S> {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        bytes: &[u8],
    ) -> Poll<io::Result<usize>> {
        let result = Pin::new(&mut self.stream).poll_write(cx, bytes);
        if matches!(result, Poll::Ready(Ok(n)) if n > 0) {
            *self.write_progress.lock().expect("write progress") = Instant::now();
        }
        result
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.stream).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.stream).poll_shutdown(cx)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio_rustls::TlsAcceptor;
    use tokio_rustls::rustls::{
        ServerConfig,
        pki_types::{PrivateKeyDer, PrivatePkcs8KeyDer},
    };
    use tokio_tungstenite::{
        accept_hdr_async,
        tungstenite::handshake::server::{Request, Response},
    };

    type TestSocket = WebSocketStream<tokio_rustls::server::TlsStream<TcpStream>>;

    #[tokio::test]
    async fn caps_upgrade_headers_and_removes_cap_after_the_delimiter() {
        let (mut output, input) = tokio::io::duplex(MAX_HEADERS + 32);
        output
            .write_all(&vec![b'a'; MAX_HEADERS + 1])
            .await
            .unwrap();
        let err = HeaderBound::new(input, false)
            .read_to_end(&mut Vec::new())
            .await
            .unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::InvalidData);

        let (mut output, input) = tokio::io::duplex(MAX_HEADERS + 32);
        let mut bounded = HeaderBound::new(input, false);
        output
            .write_all(b"HTTP/1.1 101 WebSocket\r\n")
            .await
            .unwrap();
        let mut first = [0; 24];
        bounded.read_exact(&mut first).await.unwrap();
        output.write_all(b"\r\n").await.unwrap();
        output
            .write_all(&vec![b'X'; MAX_HEADERS + 1])
            .await
            .unwrap();
        output.shutdown().await.unwrap();
        let mut bytes = Vec::new();
        bounded.read_to_end(&mut bytes).await.unwrap();
        assert_eq!(&bytes[..2], b"\r\n");
        assert_eq!(bytes.len(), MAX_HEADERS + 3);
    }

    fn test_tls() -> (RootCertStore, TlsAcceptor) {
        let certificate =
            rcgen::generate_simple_self_signed(vec!["kws2.web.telegram.org".into()]).unwrap();
        let mut roots = RootCertStore::empty();
        roots.add(certificate.cert.der().clone()).unwrap();
        let config = ServerConfig::builder_with_provider(Arc::new(
            tokio_rustls::rustls::crypto::ring::default_provider(),
        ))
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(
            vec![certificate.cert.der().clone()],
            PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(
                certificate.signing_key.serialize_der(),
            )),
        )
        .unwrap();
        (roots, TlsAcceptor::from(Arc::new(config)))
    }

    // Tungstenite's handshake callback fixes the error type to a full HTTP response.
    #[allow(clippy::result_large_err)]
    pub(super) async fn serve_test_socket(
        extension: bool,
        expected_sni: &'static str,
    ) -> (
        Destination,
        RootCertStore,
        tokio::task::JoinHandle<io::Result<TestSocket>>,
    ) {
        let (roots, acceptor) = test_tls();
        let relay = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = relay.local_addr().unwrap();
        let serving = tokio::spawn(async move {
            let (socket, _) = relay.accept().await.unwrap();
            let tls = acceptor.accept(socket).await?;
            assert_eq!(tls.get_ref().1.server_name(), Some(expected_sni));
            let session =
                accept_hdr_async(tls, move |request: &Request, mut response: Response| {
                    assert_eq!(request.uri().path(), "/apiws");
                    assert_eq!(request.headers()[SEC_WEBSOCKET_PROTOCOL], "binary");
                    response
                        .headers_mut()
                        .insert(SEC_WEBSOCKET_PROTOCOL, HeaderValue::from_static("binary"));
                    if extension {
                        response.headers_mut().insert(
                            SEC_WEBSOCKET_EXTENSIONS,
                            HeaderValue::from_static("permessage-deflate"),
                        );
                    }
                    Ok(response)
                })
                .await
                .unwrap();
            Ok(session)
        });
        (
            Destination::fixed("kws2.web.telegram.org", "/apiws", address, None),
            roots,
            serving,
        )
    }

    async fn serve_binary_upgrade(
        extension: bool,
        expected_sni: &'static str,
    ) -> (
        Destination,
        RootCertStore,
        tokio::task::JoinHandle<io::Result<Vec<u8>>>,
    ) {
        let (destination, roots, serving) = serve_test_socket(extension, expected_sni).await;
        let reading = tokio::spawn(async move {
            let mut session = serving.await.unwrap()?;
            let message = session
                .next()
                .await
                .ok_or_else(|| io::Error::from(io::ErrorKind::UnexpectedEof))?
                .map_err(ws_error)?;
            Ok(message.into_data().to_vec())
        });
        (destination, roots, reading)
    }

    #[tokio::test]
    async fn sends_init_only_after_authenticated_binary_upgrade() {
        timeout(Duration::from_secs(3), async {
            let (destination, roots, serving) =
                serve_binary_upgrade(false, "kws2.web.telegram.org").await;
            let transport = WebSocketRoute::with_roots(roots);
            let init = [0x5a; INIT_LEN];
            let session = transport
                .open(WebSocketMode::Desktop, &[destination], &init)
                .await
                .unwrap()
                .unwrap();
            assert_eq!(serving.await.unwrap().unwrap(), init);
            drop(session);
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn refuses_a_trusted_certificate_for_the_wrong_host() {
        timeout(Duration::from_secs(3), async {
            let (mut destination, roots, serving) =
                serve_binary_upgrade(false, "kws2.web.telegram.org").await;
            destination.domain = "kws4.web.telegram.org".to_owned();
            let transport = WebSocketRoute::with_roots(roots);
            assert!(
                transport
                    .open(WebSocketMode::Desktop, &[destination], &[0x5a; INIT_LEN])
                    .await
                    .unwrap()
                    .is_none()
            );
            assert!(serving.await.unwrap().is_err());
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn rejects_an_unrequested_websocket_extension_before_sending_init() {
        timeout(Duration::from_secs(3), async {
            let (destination, roots, serving) =
                serve_binary_upgrade(true, "kws2.web.telegram.org").await;
            let route = WebSocketRoute::with_roots(roots);
            assert!(
                route
                    .open(WebSocketMode::Desktop, &[destination], &[0x5a; INIT_LEN])
                    .await
                    .unwrap()
                    .is_none()
            );
            assert!(serving.await.unwrap().is_err());
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn alternate_sni_still_requires_a_certificate_for_the_websocket_origin() {
        timeout(Duration::from_secs(3), async {
            let (mut destination, roots, serving) =
                serve_binary_upgrade(false, "front.example.org").await;
            destination.alternate_sni = Some("front.example.org");
            let route = WebSocketRoute::with_roots(roots);
            assert!(
                route
                    .open(WebSocketMode::Desktop, &[destination], &[0x5a; INIT_LEN])
                    .await
                    .unwrap()
                    .is_some()
            );
            assert_eq!(serving.await.unwrap().unwrap(), [0x5a; INIT_LEN]);

            let (mut destination, roots, serving) =
                serve_binary_upgrade(false, "kws2.web.telegram.org").await;
            destination.alternate_sni = Some("kws2.web.telegram.org");
            destination.domain = "wrong.web.telegram.org".to_owned();
            let route = WebSocketRoute::with_roots(roots);
            assert!(
                route
                    .open(WebSocketMode::Desktop, &[destination], &[0x5a; INIT_LEN])
                    .await
                    .unwrap()
                    .is_none()
            );
            assert!(serving.await.unwrap().is_err());
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn hedged_route_sends_init_to_the_winner_and_closes_the_stalled_socket() {
        timeout(Duration::from_secs(3), async {
            let (ready, roots, serving) =
                serve_binary_upgrade(false, "kws2.web.telegram.org").await;
            let slow_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let slow = Destination::fixed(
                &ready.domain,
                &ready.path,
                slow_listener.local_addr().unwrap(),
                None,
            );
            let stalled = tokio::spawn(async move {
                let (mut socket, _) = slow_listener.accept().await.unwrap();
                let mut bytes = Vec::new();
                match socket.read_to_end(&mut bytes).await {
                    Ok(_) => {}
                    Err(error) if error.kind() == io::ErrorKind::ConnectionReset => {}
                    Err(error) => panic!("unexpected stalled socket error: {error}"),
                }
                assert_eq!(bytes.first(), Some(&0x16));
                assert!(
                    !bytes
                        .windows(INIT_LEN)
                        .any(|window| window == [0x5a; INIT_LEN])
                );
            });
            let route = WebSocketRoute::with_roots(roots);
            assert!(
                route
                    .open(WebSocketMode::Desktop, &[slow, ready], &[0x5a; INIT_LEN])
                    .await
                    .unwrap()
                    .is_some()
            );
            assert_eq!(serving.await.unwrap().unwrap(), [0x5a; INIT_LEN]);
            stalled.await.unwrap();
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn dns_second_address_can_win_when_first_accepts_tcp_but_stalls_tls() {
        timeout(Duration::from_secs(4), async {
            let (mut target, roots, serving) =
                serve_binary_upgrade(false, "kws2.web.telegram.org").await;
            let ready = target.address.take().unwrap();
            let stalled = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let first = stalled.local_addr().unwrap();
            let route = WebSocketRoute::with_roots(roots);
            route
                .resolver
                .resolve(&target.domain, move |_| Ok(vec![first, ready]))
                .await
                .unwrap();
            let peer = async {
                let (mut socket, _) = stalled.accept().await.unwrap();
                assert_eq!(socket.read_u8().await.unwrap(), 0x16);
                let mut rest = Vec::new();
                if let Err(error) = socket.read_to_end(&mut rest).await {
                    assert_eq!(error.kind(), io::ErrorKind::ConnectionReset);
                }
            };
            let mode = WebSocketMode::Android(DataCenter {
                id: 2,
                test: false,
                media: true,
            });
            let group = [target];
            let (opened, ()) = tokio::join!(route.open(mode, &group, &[0x5a; INIT_LEN]), peer);
            assert!(opened.unwrap().is_some());
            assert_eq!(serving.await.unwrap().unwrap(), [0x5a; INIT_LEN]);
            assert_eq!(route.candidates(mode, &group), vec![&group[0]]);
            assert_eq!(route.dial_slots.available_permits(), MAX_DIALS);
            assert_eq!(route.media_slots.available_permits(), MAX_DIALS - 1);
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn relay_429_stops_the_whole_host_without_retrying_another_address() {
        timeout(Duration::from_secs(4), async {
            let (roots, acceptor) = test_tls();
            let first = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let second = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let addresses = vec![first.local_addr().unwrap(), second.local_addr().unwrap()];
            let route = WebSocketRoute::with_roots(roots);
            let host = "kws2.web.telegram.org";
            route
                .resolver
                .resolve(host, move |_| Ok(addresses))
                .await
                .unwrap();
            // Prevent a speculative second TLS dial, even on a slow test host.
            let _held = route
                .dial_slots
                .acquire_many((MAX_DIALS - 1) as u32)
                .await
                .unwrap();
            let peer = async {
                let (socket, _) = first.accept().await.unwrap();
                let mut tls = acceptor.accept(socket).await.unwrap();
                let mut request = Vec::new();
                while !request.ends_with(b"\r\n\r\n") {
                    request.push(tls.read_u8().await.unwrap());
                }
                assert!(request.starts_with(b"GET /apiws HTTP/1.1\r\n"));
                tls.write_all(b"HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\n\r\n")
                    .await
                    .unwrap();
                tls.flush().await.unwrap();
            };
            let group = [Destination::dns(
                host.into(),
                "/apiws".into(),
                WebSocketKind::Relay,
            )];
            let key = DataCenter {
                id: 2,
                test: false,
                media: false,
            };
            let (opened, ()) = tokio::join!(
                route.open(WebSocketMode::Android(key), &group, &[0x5a; INIT_LEN]),
                peer
            );
            assert!(opened.unwrap().is_none());
            let media = WebSocketMode::Android(DataCenter { media: true, ..key });
            assert!(route.candidates(media, &group).is_empty());
            let mut cx = Context::from_waker(std::task::Waker::noop());
            assert!(second.poll_accept(&mut cx).is_pending());
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn deadline_closes_a_started_dial_and_excludes_a_queued_dial_from_cooldown() {
        timeout(Duration::from_secs(4), async {
            let stalled = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let queued = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let routes = [
                Destination::fixed(
                    "kws2.web.telegram.org",
                    "/apiws",
                    stalled.local_addr().unwrap(),
                    None,
                ),
                Destination::fixed(
                    "kws2.web.telegram.org",
                    "/apiws",
                    queued.local_addr().unwrap(),
                    None,
                ),
            ];
            let dialer = WebSocketRoute::telegram();
            let _retained = dialer.dial_slots.acquire_many(7).await.unwrap();
            let (outcome, ()) = tokio::join!(
                dialer.race(
                    WebSocketMode::Desktop,
                    &routes,
                    Instant::now() + Duration::from_millis(650),
                    dialer.generation(),
                ),
                async {
                    let (mut socket, _) = stalled.accept().await.unwrap();
                    assert_eq!(socket.read_u8().await.unwrap(), 0x16);
                    let mut rest = Vec::new();
                    if let Err(error) = socket.read_to_end(&mut rest).await {
                        assert_eq!(error.kind(), io::ErrorKind::ConnectionReset);
                    }
                }
            );
            assert!(outcome.is_none());
            assert_eq!(
                dialer.candidates(WebSocketMode::Desktop, &routes),
                vec![&routes[1]]
            );
        })
        .await
        .unwrap();
    }

    #[test]
    fn dns_prefers_distinct_ipv4_and_filters_local_destinations() {
        let all = [
            "[2606:4700::1]:443",
            "127.0.0.1:443",
            "10.0.0.10:443",
            "100.64.10.5:443",
            "[::ffff:127.0.0.1]:443",
            "149.154.167.220:443",
            "149.154.167.220:443",
            "[fe80::1]:443",
        ];
        assert_eq!(
            preferred_addresses(all.into_iter().map(|value| value.parse().unwrap())),
            [
                "149.154.167.220:443".parse().unwrap(),
                "[2606:4700::1]:443".parse().unwrap()
            ]
        );
    }

    #[tokio::test(start_paused = true)]
    async fn local_dns_saturation_never_cools_down_a_route() {
        let routes = [Destination::dns(
            "relay.example.org".into(),
            "/apiws".into(),
            WebSocketKind::Relay,
        )];
        for queue_full in [false, true] {
            let mut dialer = WebSocketRoute::telegram();
            dialer.resolver = Resolver::saturated(queue_full);
            let mode = WebSocketMode::Android(DataCenter {
                id: 2,
                test: false,
                media: true,
            });
            let before = Instant::now();
            let winner = dialer
                .race(mode, &routes, before + SETUP_TIMEOUT, dialer.generation())
                .await;
            assert!(winner.is_none());
            assert_eq!(
                before.elapsed(),
                if queue_full {
                    Duration::ZERO
                } else {
                    SETUP_TIMEOUT
                }
            );
            assert_eq!(dialer.candidates(mode, &routes), vec![&routes[0]]);
            assert_eq!(dialer.dial_slots.available_permits(), MAX_DIALS);
            assert_eq!(dialer.media_slots.available_permits(), MAX_DIALS - 1);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn dns_last_address_can_win_before_setup_expires() {
        let addresses: Vec<_> = (1..=MAX_DNS_ADDRESSES as u16)
            .map(|port| SocketAddr::from(([127, 0, 0, 1], port)))
            .collect();
        let slots = Semaphore::new(4);
        let live = Semaphore::new(2);
        let started = Instant::now();
        let last = *addresses.last().unwrap();
        let live = &live;
        let result = timeout(
            SETUP_TIMEOUT,
            connect_resolved(&addresses, &slots, None, |addr| async move {
                let _guard = live.try_acquire().expect("at most two active connects");
                if addr == last {
                    return Ok(addr);
                }
                pending().await
            }),
        )
        .await
        .unwrap()
        .unwrap();
        assert_eq!(result, *addresses.last().unwrap());
        assert!(started.elapsed() < SETUP_TIMEOUT - Duration::from_secs(2));
        assert_eq!(slots.available_permits(), 4);
        assert_eq!(live.available_permits(), 2);
    }

    #[tokio::test(start_paused = true)]
    async fn dns_slow_transport_stays_viable_after_all_other_addresses_refuse() {
        let addresses = [1, 2, 3].map(|port| SocketAddr::from(([127, 0, 0, 1], port)));
        let slots = Semaphore::new(1);
        let start = Instant::now();
        let slow_tls = ADDRESS_ATTEMPT + ADDRESS_HEDGE;
        let result = timeout(
            SETUP_TIMEOUT,
            connect_resolved(&addresses, &slots, None, |addr| async move {
                if addr.port() != 1 {
                    return Err(io::ErrorKind::ConnectionRefused.into());
                }
                tokio::time::sleep(slow_tls).await;
                Ok(addr)
            }),
        )
        .await
        .unwrap()
        .unwrap();
        assert_eq!(result, addresses[0]);
        assert_eq!(start.elapsed(), slow_tls);
        assert_eq!(slots.available_permits(), 1);
    }

    #[tokio::test(start_paused = true)]
    async fn dns_slow_first_handshake_can_win_while_last_address_stalls() {
        let addresses = [1, 2].map(|port| SocketAddr::from(([127, 0, 0, 1], port)));
        let slots = Semaphore::new(1);
        let media_slots = Semaphore::new(1);
        let started = &AtomicUsize::new(0);
        let start = Instant::now();
        let slow_tls = ADDRESS_ATTEMPT + ADDRESS_HEDGE;
        let result = timeout(
            SETUP_TIMEOUT,
            connect_resolved(&addresses, &slots, Some(&media_slots), |addr| async move {
                started.fetch_add(1, Ordering::Relaxed);
                if addr.port() == 2 {
                    assert_eq!(start.elapsed(), ADDRESS_HEDGE);
                    return pending().await;
                }
                tokio::time::sleep(slow_tls).await;
                Ok(addr)
            }),
        )
        .await
        .unwrap()
        .unwrap();
        assert_eq!(result, addresses[0]);
        assert_eq!(started.load(Ordering::Relaxed), addresses.len());
        assert_eq!(start.elapsed(), slow_tls);
        assert_eq!(slots.available_permits(), 1);
        assert_eq!(media_slots.available_permits(), 1);
    }

    #[tokio::test(start_paused = true)]
    async fn dns_hedge_respects_saturation_and_releases_on_cancellation() {
        struct SocketGuard<'a>(&'a Semaphore, &'a AtomicBool);
        impl Drop for SocketGuard<'_> {
            fn drop(&mut self) {
                if self.0.available_permits() != 0 {
                    self.1.store(true, Ordering::Relaxed);
                }
            }
        }

        let addresses = [1, 2, 3].map(|port| SocketAddr::from(([127, 0, 0, 1], port)));
        for spare in [0, 1] {
            let slots = Semaphore::new(spare);
            let started = AtomicUsize::new(0);
            let released_early = AtomicBool::new(false);
            let live = Semaphore::new(2);
            let result = timeout(
                ADDRESS_HEDGE * 2,
                connect_resolved(&addresses, &slots, None, |_| async {
                    let _guard = live.try_acquire().unwrap();
                    let _socket = SocketGuard(&slots, &released_early);
                    started.fetch_add(1, Ordering::Relaxed);
                    pending::<io::Result<()>>().await
                }),
            )
            .await;
            assert!(result.is_err());
            assert_eq!(started.load(Ordering::Relaxed), 1 + spare);
            assert!(!released_early.load(Ordering::Relaxed));
            assert_eq!(slots.available_permits(), spare);
            assert_eq!(live.available_permits(), 2);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn media_dns_hedge_requires_both_quotas_and_releases_them_on_cancel() {
        let addresses = [1, 2].map(|port| SocketAddr::from(([127, 0, 0, 1], port)));
        for (global, media, expected) in [(1, 0, 1), (0, 1, 1), (1, 1, 2)] {
            let slots = Semaphore::new(global);
            let media_slots = Semaphore::new(media);
            let started = AtomicUsize::new(0);
            let result = timeout(
                ADDRESS_HEDGE * 2,
                connect_resolved(&addresses, &slots, Some(&media_slots), |_| async {
                    started.fetch_add(1, Ordering::Relaxed);
                    pending::<io::Result<()>>().await
                }),
            )
            .await;
            assert!(result.is_err());
            assert_eq!(started.load(Ordering::Relaxed), expected);
            assert_eq!(slots.available_permits(), global);
            assert_eq!(media_slots.available_permits(), media);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn dns_saturated_pool_advances_without_waiting_for_a_second_permit() {
        let slots = Semaphore::new(8);
        let addresses = [1, 2].map(|port| SocketAddr::from(([127, 0, 0, 1], port)));
        let dials = (0..8).map(|_| async {
            let _slot = slots.acquire().await.unwrap();
            connect_resolved(&addresses, &slots, None, |addr| async move {
                if addr.port() == 1 {
                    pending::<()>().await;
                }
                Ok(addr)
            })
            .await
            .unwrap()
        });
        let before = Instant::now();
        let winners = timeout(SETUP_TIMEOUT, futures_util::future::join_all(dials))
            .await
            .unwrap();
        assert_eq!(winners, [addresses[1]; 8]);
        assert_eq!(before.elapsed(), ADDRESS_ATTEMPT);
        assert_eq!(slots.available_permits(), 8);
    }

    #[tokio::test(start_paused = true)]
    async fn dns_immediate_results_do_not_wait_or_open_unneeded_sockets() {
        let addresses = [1, 2, 3].map(|port| SocketAddr::from(([127, 0, 0, 1], port)));
        let slots = Semaphore::new(1);
        let before = Instant::now();
        let result = connect_resolved(&addresses, &slots, None, |addr| async move {
            match addr.port() {
                1 => Err(io::ErrorKind::ConnectionRefused.into()),
                2 => Ok(addr),
                _ => panic!("unnecessary connection"),
            }
        })
        .await
        .unwrap();
        assert_eq!(result, addresses[1]);
        assert_eq!(before, Instant::now());
    }

    #[test]
    fn dns_keeps_ipv6_near_the_front_of_a_long_ipv4_answer() {
        let ipv4 = (50..60).map(|last| SocketAddr::from(([149, 154, 167, last], 443)));
        let ipv6: [SocketAddr; 2] = [
            "[2606:4700::1]:443".parse().unwrap(),
            "[2606:4700::2]:443".parse().unwrap(),
        ];
        let ordered = preferred_addresses(ipv4.clone().chain(ipv6));

        assert_eq!(ordered.len(), MAX_DNS_ADDRESSES);
        assert_eq!(ordered[0], ipv4.clone().next().unwrap());
        assert_eq!(ordered[1], ipv6[0]);
        assert_eq!(ordered[3], ipv6[1]);
        assert_eq!(
            ordered
                .into_iter()
                .filter(SocketAddr::is_ipv4)
                .collect::<Vec<_>>(),
            ipv4.take(MAX_DNS_ADDRESSES - ipv6.len())
                .collect::<Vec<_>>()
        );
    }
}
