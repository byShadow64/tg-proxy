use std::{future::Future, io, net::IpAddr, sync::Arc, time::Duration};

use futures_util::{SinkExt, StreamExt};
use subtle::ConstantTimeEq;
use tokio::{
    io::{AsyncRead, AsyncWrite, AsyncWriteExt},
    net::TcpStream,
    time::timeout,
};
use tokio_rustls::TlsAcceptor;
use tokio_tungstenite::{
    WebSocketStream, client_async_with_config,
    tungstenite::{
        Message,
        client::IntoClientRequest,
        http::{
            HeaderValue,
            header::{ORIGIN, SEC_WEBSOCKET_EXTENSIONS, SEC_WEBSOCKET_PROTOCOL},
        },
        protocol::WebSocketConfig,
    },
};
use zeroize::Zeroizing;

use crate::{
    Admission, FramePhase, HelperProtocol, HelperTlsAcceptor, ROUTE_PATH, RegisteredAccess, Route,
    frame::{CHUNK_LIMIT, DATA_FRAME_LIMIT, REGISTERED_FRAME_LIMIT, TOKEN_LIMIT, read_relay_data},
    pairing_server::PairingEndpoint,
    quota::{MIN_MESSAGE_COST, RegisteredConnection, quota_denied},
    read_frame,
    registered::LeaseRejection,
    write_frame,
};

const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(15);
const REJECT_DRAIN_TIMEOUT: Duration = Duration::from_millis(500);
const FRAME_TIMEOUT: Duration = Duration::from_secs(120);
const CLOSE_TIMEOUT: Duration = Duration::from_secs(5);
const WS_FRAME_ALLOWANCE: usize = 3;
const UPLOAD_BUFFER_ALLOWANCE: usize = 3;
const BASE_UPLOAD_RESERVATION: usize = UPLOAD_BUFFER_ALLOWANCE * CHUNK_LIMIT;
const UPLOAD_HEADROOM: usize =
    UPLOAD_BUFFER_ALLOWANCE * REGISTERED_FRAME_LIMIT - BASE_UPLOAD_RESERVATION;

/// Existing Helper token. The type intentionally has no `Debug` implementation.
pub struct PrivateToken(Zeroizing<Vec<u8>>);

impl PrivateToken {
    pub fn new(token: &str) -> io::Result<Self> {
        if !(32..=TOKEN_LIMIT).contains(&token.len()) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Invalid Helper token length",
            ));
        }
        Ok(Self(Zeroizing::new(token.as_bytes().to_vec())))
    }

    pub(crate) fn from_pairing_payload(token: Zeroizing<String>) -> io::Result<Self> {
        validate_pairing_token(&token)?;
        Self::new(&token)
    }

    pub(crate) fn pairing_payload(&self) -> io::Result<&str> {
        let token = std::str::from_utf8(&self.0).map_err(|_| invalid_pairing_token())?;
        validate_pairing_token(token)?;
        Ok(token)
    }

    fn matches(&self, supplied: &[u8]) -> bool {
        self.0.ct_eq(supplied).into()
    }
}

fn validate_pairing_token(token: &str) -> io::Result<()> {
    if token.trim() != token || token.bytes().any(|b| b < 32 || b == 127) {
        return Err(invalid_pairing_token());
    }
    Ok(())
}

fn invalid_pairing_token() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, "Invalid Helper pairing token")
}

/// Accepts one private-token Helper connection. A slot is reserved before the
/// caller can spawn TLS work, and held until the socket closes or is cancelled.
///
/// The upstream connector dials an already validated route and supplies its
/// authenticated TLS transport. The relay performs one bounded WebSocket
/// handshake on that stream. Registry leases, owner-code pairing and legacy
/// v1 remain outside this adapter.
pub fn serve_private_tls<C, F, S>(
    admission: &Admission,
    socket: TcpStream,
    acceptor: TlsAcceptor,
    token: Arc<PrivateToken>,
    connect: C,
) -> io::Result<impl Future<Output = io::Result<()>> + use<C, F, S>>
where
    C: FnOnce(Route) -> F,
    F: Future<Output = io::Result<S>>,
    S: AsyncRead + AsyncWrite + Unpin,
{
    serve_tls_session(admission, socket, acceptor, token, None, None, connect)
}

/// Accept a TLS v2 connection with the explicitly configured authentication.
/// Clones of the acceptor share quotas and pairing request limits.
pub fn serve_configured_tls<C, F, S>(
    admission: &Admission,
    socket: TcpStream,
    acceptor: HelperTlsAcceptor,
    token: Arc<PrivateToken>,
    connect: C,
) -> io::Result<impl Future<Output = io::Result<()>> + use<C, F, S>>
where
    C: FnOnce(Route) -> F,
    F: Future<Output = io::Result<S>>,
    S: AsyncRead + AsyncWrite + Unpin,
{
    serve_tls_session(
        admission,
        socket,
        acceptor.tls,
        token,
        acceptor.pairing,
        acceptor
            .registered
            .map(|access| (access, acceptor.fingerprint)),
        connect,
    )
}

fn serve_tls_session<C, F, S>(
    admission: &Admission,
    socket: TcpStream,
    acceptor: TlsAcceptor,
    token: Arc<PrivateToken>,
    pairing: Option<Arc<PairingEndpoint>>,
    registered: Option<(Arc<RegisteredAccess>, [u8; 32])>,
    connect: C,
) -> io::Result<impl Future<Output = io::Result<()>> + use<C, F, S>>
where
    C: FnOnce(Route) -> F,
    F: Future<Output = io::Result<S>>,
    S: AsyncRead + AsyncWrite + Unpin,
{
    let peer = socket.peer_addr()?;
    let port = socket.local_addr()?.port();
    let permit = admission.try_acquire(peer.ip()).ok_or_else(|| {
        io::Error::new(io::ErrorKind::ConnectionRefused, "Helper admission limit")
    })?;
    let admission = admission.clone();
    Ok(async move {
        let _permit = permit;
        let mut stream = timeout(HANDSHAKE_TIMEOUT, acceptor.accept(socket))
            .await
            .map_err(timed_out)??;
        let pairing = pairing.as_ref().map(|endpoint| (endpoint, peer.ip(), port));
        let registered = registered
            .as_ref()
            .map(|(access, fingerprint)| (access, *fingerprint, port));
        let mut lease = None;
        let result = authenticate_and_relay(
            &mut stream,
            &token,
            pairing,
            registered,
            &mut lease,
            &admission,
            connect,
        )
        .await;
        let _ = timeout(CLOSE_TIMEOUT, stream.shutdown()).await;
        drop(lease);
        result
    })
}

async fn reject_auth<T: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut T,
    reason: LeaseRejection,
) -> io::Result<()> {
    let reply = match reason {
        LeaseRejection::Busy => b"BZ",
        LeaseRejection::Expired => b"EX",
        LeaseRejection::Denied => b"NO",
    };
    write_frame(stream, reply, HANDSHAKE_TIMEOUT).await?;
    // Flush before waiting for a possible pipelined route. Closing the socket
    // with an unread TLS record can otherwise reset the reply.
    let _ = read_frame(stream, FramePhase::Route, REJECT_DRAIN_TIMEOUT).await;
    Ok(())
}

async fn authenticate_and_relay<C, F, S, T>(
    stream: &mut T,
    token: &Arc<PrivateToken>,
    pairing: Option<(&Arc<PairingEndpoint>, IpAddr, u16)>,
    registered: Option<(&Arc<RegisteredAccess>, [u8; 32], u16)>,
    lease: &mut Option<RegisteredConnection>,
    admission: &Admission,
    connect: C,
) -> io::Result<()>
where
    C: FnOnce(Route) -> F,
    F: Future<Output = io::Result<S>>,
    S: AsyncRead + AsyncWrite + Unpin,
    T: AsyncRead + AsyncWrite + Unpin,
{
    let supplied = Zeroizing::new(read_frame(stream, FramePhase::Token, HANDSHAKE_TIMEOUT).await?);
    if supplied.as_slice() == b"TGPAIR1" {
        if let Some((endpoint, peer, port)) = pairing {
            return endpoint.serve(stream, token, peer, port).await;
        }
        return write_frame(stream, b"PAIR_NO", HANDSHAKE_TIMEOUT).await;
    }
    if !token.matches(&supplied) {
        if let Some((access, fingerprint, port)) = registered
            && supplied.starts_with(b"TGL1.")
        {
            match access.admit(supplied, fingerprint, port).await {
                Ok(connection) => *lease = Some(connection),
                Err(reason) => return reject_auth(stream, reason).await,
            }
        } else {
            return reject_auth(stream, LeaseRejection::Denied).await;
        }
    }
    let supplied = read_frame(stream, FramePhase::Route, HANDSHAKE_TIMEOUT).await?;
    let Some(route) = Route::parse(&supplied, HelperProtocol::TlsV2) else {
        return write_frame(stream, b"RT", HANDSHAKE_TIMEOUT).await;
    };
    relay_to_upstream(stream, route, lease.as_ref(), true, admission, connect).await
}

#[cfg(feature = "server")]
pub(crate) fn serve_legacy_tcp<C, F, S>(
    admission: &Admission,
    mut socket: TcpStream,
    connect: C,
) -> io::Result<impl Future<Output = io::Result<()>> + use<C, F, S>>
where
    C: FnOnce(Route) -> F,
    F: Future<Output = io::Result<S>>,
    S: AsyncRead + AsyncWrite + Unpin,
{
    let peer = socket.peer_addr()?;
    let permit = admission
        .try_acquire(peer.ip().to_canonical())
        .ok_or_else(|| {
            io::Error::new(io::ErrorKind::ConnectionRefused, "Helper admission limit")
        })?;
    let admission = admission.clone();
    Ok(async move {
        let _permit = permit;
        let supplied = read_frame(&mut socket, FramePhase::Route, HANDSHAKE_TIMEOUT).await?;
        let Some(route) = Route::parse(&supplied, HelperProtocol::LegacyV1) else {
            return Ok(());
        };
        relay_to_upstream(&mut socket, route, None, false, &admission, connect).await
    })
}

async fn relay_to_upstream<C, F, S, T>(
    stream: &mut T,
    route: Route,
    lease: Option<&RegisteredConnection>,
    require_ack: bool,
    admission: &Admission,
    connect: C,
) -> io::Result<()>
where
    C: FnOnce(Route) -> F,
    F: Future<Output = io::Result<S>>,
    S: AsyncRead + AsyncWrite + Unpin,
    T: AsyncRead + AsyncWrite + Unpin,
{
    let frame_limit = if lease.is_some() {
        REGISTERED_FRAME_LIMIT
    } else {
        DATA_FRAME_LIMIT
    };
    // Reserve capacity for WebSocket receive / assembly before it can read.
    let _websocket = match admission.reserve_websocket(
        WS_FRAME_ALLOWANCE * frame_limit + BASE_UPLOAD_RESERVATION,
        UPLOAD_HEADROOM,
    ) {
        Ok(grant) => grant,
        Err(_) if require_ack => return write_frame(stream, b"BZ", HANDSHAKE_TIMEOUT).await,
        Err(error) => return Err(error),
    };
    let (mut upstream, response) = timeout(HANDSHAKE_TIMEOUT, async {
        let transport = connect(route).await?;
        let mut request = format!("wss://{}{ROUTE_PATH}", route.domain())
            .into_client_request()
            .map_err(websocket_failed)?;
        request
            .headers_mut()
            .insert(ORIGIN, HeaderValue::from_static("https://web.telegram.org"));
        request
            .headers_mut()
            .insert(SEC_WEBSOCKET_PROTOCOL, HeaderValue::from_static("binary"));
        let limits = WebSocketConfig::default()
            .read_buffer_size(CHUNK_LIMIT)
            .write_buffer_size(CHUNK_LIMIT)
            .max_write_buffer_size(frame_limit + 2 * CHUNK_LIMIT)
            .max_message_size(Some(frame_limit))
            .max_frame_size(Some(frame_limit));
        client_async_with_config(request, transport, Some(limits))
            .await
            .map_err(websocket_failed)
    })
    .await
    .map_err(timed_out)??;
    let mut selected = response.headers().get_all(SEC_WEBSOCKET_PROTOCOL).iter();
    if selected.next().map(|value| value.as_bytes()) != Some(b"binary")
        || selected.next().is_some()
        || response.headers().contains_key(SEC_WEBSOCKET_EXTENSIONS)
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Upstream did not select the binary WebSocket protocol",
        ));
    }
    if require_ack {
        write_frame(stream, b"OK", HANDSHAKE_TIMEOUT).await?;
    }
    let result = relay(stream, &mut upstream, lease, admission).await;
    let _ = timeout(CLOSE_TIMEOUT, upstream.close(None)).await;
    result
}

async fn relay<S, T>(
    client: &mut T,
    upstream: &mut WebSocketStream<S>,
    lease: Option<&RegisteredConnection>,
    admission: &Admission,
) -> io::Result<()>
where
    S: AsyncRead + AsyncWrite + Unpin,
    T: AsyncRead + AsyncWrite + Unpin,
{
    let (mut client_read, mut client_write) = tokio::io::split(client);
    let (mut ws_write, mut ws_read) = upstream.split();
    let phase = if lease.is_some() {
        FramePhase::RegisteredData
    } else {
        FramePhase::Data
    };
    let upload = async {
        loop {
            let (payload, _buffered) =
                read_relay_data(&mut client_read, phase, FRAME_TIMEOUT, |size| {
                    admission.reserve_upload(
                        (UPLOAD_BUFFER_ALLOWANCE * size).saturating_sub(BASE_UPLOAD_RESERVATION),
                    )
                })
                .await?;
            if let Some(lease) = lease {
                if payload.is_empty() {
                    return Err(quota_denied());
                }
                lease.charge_message(payload.len()).await?;
            }
            timeout(
                FRAME_TIMEOUT,
                ws_write.send(Message::Binary(payload.into())),
            )
            .await
            .map_err(timed_out)?
            .map_err(websocket_failed)?;
        }
    };
    let download = async {
        while let Some(message) = ws_read.next().await {
            match message.map_err(websocket_failed)? {
                Message::Binary(bytes) => {
                    relay_downstream_frame(&mut client_write, &bytes, lease).await?
                }
                Message::Close(_) => return Ok(()),
                Message::Text(_) => {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "Unexpected WebSocket text",
                    ));
                }
                // Tungstenite queues and flushes Pong for peer-initiated Ping.
                _ => {}
            }
        }
        Ok(())
    };
    tokio::select! {
        result = upload => result,
        result = download => result,
    }
}

async fn relay_downstream_frame(
    client: &mut (impl AsyncWrite + Unpin),
    bytes: &[u8],
    lease: Option<&RegisteredConnection>,
) -> io::Result<()> {
    if let Some(lease) = lease {
        if bytes.len() < MIN_MESSAGE_COST {
            lease.charge_message(bytes.len()).await?;
        } else {
            for chunk in bytes.chunks(CHUNK_LIMIT) {
                lease.charge(chunk.len()).await?;
                write_frame(client, chunk, FRAME_TIMEOUT).await?;
            }
            return Ok(());
        }
    }
    write_frame(client, bytes, FRAME_TIMEOUT).await
}

fn timed_out(_: tokio::time::error::Elapsed) -> io::Error {
    io::Error::from(io::ErrorKind::TimedOut)
}

fn websocket_failed(_: tokio_tungstenite::tungstenite::Error) -> io::Error {
    io::Error::new(io::ErrorKind::ConnectionAborted, "Helper WebSocket closed")
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::duplex;
    use tokio_tungstenite::tungstenite::protocol::Role;

    #[tokio::test]
    async fn busy_reply_is_only_sent_on_authenticated_v2_before_upstream_dial() {
        let memory = Admission::with_relay_memory_mib(96).unwrap();
        let live = memory.reserve_relay(45 * 1024 * 1024).unwrap();
        let route = Route::parse(b"kws2.web.telegram.org", HelperProtocol::TlsV2).unwrap();
        let (mut client, mut relay_io) = duplex(16);
        let no_dial = |_| -> std::future::Ready<io::Result<tokio::io::DuplexStream>> {
            panic!("busy relay must not dial upstream")
        };
        relay_to_upstream(&mut relay_io, route, None, true, &memory, no_dial)
            .await
            .unwrap();
        let response = read_frame(&mut client, FramePhase::Data, HANDSHAKE_TIMEOUT)
            .await
            .unwrap();
        assert_eq!(response, b"BZ");
        let error = relay_to_upstream(&mut relay_io, route, None, false, &memory, no_dial)
            .await
            .unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::ConnectionRefused);
        drop(relay_io);
        let mut extra = Vec::new();
        tokio::io::AsyncReadExt::read_to_end(&mut client, &mut extra)
            .await
            .unwrap();
        assert!(extra.is_empty());
        assert!(memory.reserve_relay(51 * 1024 * 1024).is_ok());
        drop(live);
        assert!(memory.reserve_relay(96 * 1024 * 1024).is_ok());
    }

    #[tokio::test(start_paused = true)]
    async fn quiet_relay_preserves_partial_frames_and_answers_peer_ping() {
        const WAIT: Duration = Duration::from_secs(2);
        let (mut client, mut relay_io) = duplex(128);
        let (ws_side, server_side) = duplex(128);
        let mut ws = WebSocketStream::from_raw_socket(ws_side, Role::Client, None).await;
        let mut server = WebSocketStream::from_raw_socket(server_side, Role::Server, None).await;

        let admission = Admission::default();
        let (result, ()) = tokio::join!(relay(&mut relay_io, &mut ws, None, &admission), async {
            client.write_all(&[0, 0]).await.unwrap();
            assert!(
                timeout(Duration::from_secs(45), server.next())
                    .await
                    .is_err()
            );
            client.write_all(&[0, 1, 0xff]).await.unwrap();
            assert_eq!(
                timeout(WAIT, server.next())
                    .await
                    .unwrap()
                    .unwrap()
                    .unwrap(),
                Message::Binary(vec![0xff].into())
            );
            let ping = vec![1, 2, 3];
            server
                .send(Message::Ping(ping.clone().into()))
                .await
                .unwrap();
            assert_eq!(
                timeout(WAIT, server.next())
                    .await
                    .unwrap()
                    .unwrap()
                    .unwrap(),
                Message::Pong(ping.into())
            );
            server
                .send(Message::Binary(vec![0x11].into()))
                .await
                .unwrap();
            assert_eq!(
                timeout(WAIT, read_frame(&mut client, FramePhase::Data, WAIT))
                    .await
                    .unwrap()
                    .unwrap(),
                [0x11],
            );
            timeout(WAIT, server.close(None)).await.unwrap().unwrap();
        });
        result.unwrap();
    }

    #[tokio::test(start_paused = true)]
    async fn idle_relay_stays_open_until_upstream_closes() {
        let (_client, mut relay_io) = duplex(128);
        let (ws_side, server_side) = duplex(128);
        let mut ws = WebSocketStream::from_raw_socket(ws_side, Role::Client, None).await;
        let mut server = WebSocketStream::from_raw_socket(server_side, Role::Server, None).await;

        let admission = Admission::default();
        let (result, ()) = tokio::join!(relay(&mut relay_io, &mut ws, None, &admission), async {
            assert!(timeout(FRAME_TIMEOUT * 2, server.next()).await.is_err());
            timeout(Duration::from_secs(2), server.close(None))
                .await
                .unwrap()
                .unwrap();
        });
        result.unwrap();
    }
}
