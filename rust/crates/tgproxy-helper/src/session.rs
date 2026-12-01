use std::{
    future::Future,
    io,
    sync::{
        Arc,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};

use futures_util::{SinkExt, StreamExt};
use subtle::ConstantTimeEq;
use tokio::{
    io::{AsyncRead, AsyncWrite, AsyncWriteExt},
    net::TcpStream,
    time::{Instant, sleep_until, timeout},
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
    Admission, FramePhase, HelperProtocol, ROUTE_PATH, Route,
    frame::{DATA_FRAME_LIMIT, TOKEN_LIMIT},
    read_frame, write_frame,
};

const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(15);
const FRAME_TIMEOUT: Duration = Duration::from_secs(120);
const CLOSE_TIMEOUT: Duration = Duration::from_secs(5);
const PING_INTERVAL: Duration = Duration::from_secs(20);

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
        if token.trim() != token.as_str() || token.bytes().any(|b| b < 32 || b == 127) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Invalid Helper pairing token",
            ));
        }
        Self::new(&token)
    }

    fn matches(&self, supplied: &[u8]) -> bool {
        self.0.ct_eq(supplied).into()
    }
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
    let peer = socket.peer_addr()?;
    let permit = admission.try_acquire(peer.ip()).ok_or_else(|| {
        io::Error::new(io::ErrorKind::ConnectionRefused, "Helper admission limit")
    })?;
    Ok(async move {
        let _permit = permit;
        let mut stream = timeout(HANDSHAKE_TIMEOUT, acceptor.accept(socket))
            .await
            .map_err(timed_out)??;
        let result = authenticate_and_relay(&mut stream, &token, connect).await;
        let _ = timeout(CLOSE_TIMEOUT, stream.shutdown()).await;
        result
    })
}

async fn authenticate_and_relay<C, F, S, T>(
    stream: &mut T,
    token: &PrivateToken,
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
        return write_frame(stream, b"PAIR_NO", HANDSHAKE_TIMEOUT).await;
    }
    if !token.matches(&supplied) {
        return write_frame(stream, b"NO", HANDSHAKE_TIMEOUT).await;
    }
    let supplied = read_frame(stream, FramePhase::Route, HANDSHAKE_TIMEOUT).await?;
    let Some(route) = Route::parse(&supplied, HelperProtocol::TlsV2) else {
        return write_frame(stream, b"NO", HANDSHAKE_TIMEOUT).await;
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
            .read_buffer_size(64 * 1024)
            .write_buffer_size(64 * 1024)
            .max_write_buffer_size(DATA_FRAME_LIMIT + 128 * 1024)
            .max_message_size(Some(DATA_FRAME_LIMIT))
            .max_frame_size(Some(DATA_FRAME_LIMIT));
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
    write_frame(stream, b"OK", HANDSHAKE_TIMEOUT).await?;
    let result = relay(stream, &mut upstream).await;
    let _ = timeout(CLOSE_TIMEOUT, upstream.close(None)).await;
    result
}

async fn relay<S, T>(client: &mut T, upstream: &mut WebSocketStream<S>) -> io::Result<()>
where
    S: AsyncRead + AsyncWrite + Unpin,
    T: AsyncRead + AsyncWrite + Unpin,
{
    let (mut client_read, mut client_write) = tokio::io::split(client);
    let (mut ws_write, mut ws_read) = upstream.split();
    let active_ping = AtomicU64::new(0);
    let upload = async {
        let mut ping_number = 0_u64;
        let mut next_ping = Instant::now() + PING_INTERVAL;
        loop {
            let frame = read_frame(&mut client_read, FramePhase::Data, FRAME_TIMEOUT);
            tokio::pin!(frame);
            // Ping may become due mid-frame. Keep the read future in place so
            // its already consumed header or body bytes remain accounted for.
            let payload = loop {
                tokio::select! {
                    payload = &mut frame => break payload?,
                    _ = sleep_until(next_ping) => {
                        if active_ping.load(Ordering::Acquire) != 0 {
                            return Err(io::Error::from(io::ErrorKind::TimedOut));
                        }
                        ping_number = ping_number.wrapping_add(1).max(1);
                        active_ping.store(ping_number, Ordering::Release);
                        let ping = Message::Ping(ping_number.to_be_bytes().to_vec().into());
                        timeout(PING_INTERVAL, ws_write.send(ping))
                            .await
                            .map_err(timed_out)?
                            .map_err(websocket_failed)?;
                        next_ping = Instant::now() + PING_INTERVAL;
                    }
                }
            };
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
                    write_frame(&mut client_write, &bytes, FRAME_TIMEOUT).await?
                }
                Message::Close(_) => return Ok(()),
                Message::Text(_) => {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "Unexpected WebSocket text",
                    ));
                }
                Message::Pong(bytes) => {
                    if let Ok(number) = <[u8; 8]>::try_from(bytes.as_ref()).map(u64::from_be_bytes)
                    {
                        let _ = active_ping.compare_exchange(
                            number,
                            0,
                            Ordering::AcqRel,
                            Ordering::Acquire,
                        );
                    }
                }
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

    #[tokio::test(start_paused = true)]
    async fn keepalive_does_not_discard_a_partial_client_frame() {
        let (mut client, mut relay_io) = duplex(128);
        let (ws_side, server_side) = duplex(128);
        let mut ws = WebSocketStream::from_raw_socket(ws_side, Role::Client, None).await;
        let mut server = WebSocketStream::from_raw_socket(server_side, Role::Server, None).await;

        let (result, ()) = tokio::join!(relay(&mut relay_io, &mut ws), async {
            client.write_all(&[0, 0]).await.unwrap();
            let Some(Ok(Message::Ping(ping))) = server.next().await else {
                panic!("expected periodic ping");
            };
            server.send(Message::Pong(ping)).await.unwrap();
            client.write_all(&[0, 1, 0xff]).await.unwrap();
            assert_eq!(
                server.next().await.unwrap().unwrap(),
                Message::Binary(vec![0xff].into())
            );
            server.close(None).await.unwrap();
        });
        result.unwrap();
    }

    #[tokio::test(start_paused = true)]
    async fn idle_upstream_without_pong_is_closed() {
        let (_client, mut relay_io) = duplex(128);
        let (ws_side, server_side) = duplex(128);
        let mut ws = WebSocketStream::from_raw_socket(ws_side, Role::Client, None).await;
        let mut server = WebSocketStream::from_raw_socket(server_side, Role::Server, None).await;

        let started = Instant::now();
        let (result, ()) = tokio::join!(relay(&mut relay_io, &mut ws), async {
            assert!(matches!(server.next().await, Some(Ok(Message::Ping(_)))));
            // Return a different payload and stop polling the WS stream. Its
            // automatically queued Pong is replaced by this explicit Pong.
            server.send(Message::Pong(vec![0; 8].into())).await.unwrap();
        });
        assert_eq!(result.unwrap_err().kind(), io::ErrorKind::TimedOut);
        assert_eq!(started.elapsed(), PING_INTERVAL * 2);
    }
}
