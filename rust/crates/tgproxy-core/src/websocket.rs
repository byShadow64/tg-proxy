use std::io;
use std::net::SocketAddr;
use std::pin::Pin;
use std::sync::Arc;
use std::task::{Context, Poll};
use std::time::Duration;

use ctr::cipher::StreamCipher;
use futures_util::{SinkExt, StreamExt};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, ReadBuf};
use tokio::net::TcpStream;
use tokio::time::timeout;
use tokio_rustls::TlsConnector;
use tokio_rustls::rustls::{ClientConfig, RootCertStore, pki_types::ServerName};
use tokio_tungstenite::tungstenite::{
    Message,
    client::IntoClientRequest,
    http::{
        HeaderValue,
        header::{SEC_WEBSOCKET_EXTENSIONS, SEC_WEBSOCKET_PROTOCOL},
    },
    protocol::WebSocketConfig,
};
use tokio_tungstenite::{WebSocketStream, client_async_with_config};

use crate::dial::Dialer;
use crate::obfuscated::{Cipher, INIT_LEN};
use crate::packets::Packets;
use crate::server::{COPY_BUFFER_SIZE, ProxyStats};

const MAX_HEADERS: usize = 32 * 1024;
const MAX_MESSAGE: usize = 16 * 1024 * 1024;
const SETUP_TIMEOUT: Duration = Duration::from_secs(8);
const CLOSE_TIMEOUT: Duration = Duration::from_secs(1);

pub(crate) struct Destination {
    pub(crate) address: SocketAddr,
    pub(crate) domain: &'static str,
    pub(crate) path: &'static str,
}

pub(crate) struct WebSocketRoute {
    tls: TlsConnector,
    dialer: Dialer,
}

type Socket = WebSocketStream<HeaderBound<tokio_rustls::client::TlsStream<TcpStream>>>;

impl WebSocketRoute {
    pub(crate) fn reset(&self) {
        self.dialer.reset();
    }

    pub(crate) fn telegram() -> Self {
        let roots = RootCertStore::from_iter(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
        Self::with_roots(roots)
    }

    fn with_roots(roots: RootCertStore) -> Self {
        let tls = ClientConfig::builder_with_provider(Arc::new(
            tokio_rustls::rustls::crypto::ring::default_provider(),
        ))
        .with_safe_default_protocol_versions()
        .expect("ring supports the default TLS versions")
        .with_root_certificates(roots)
        .with_no_client_auth();
        Self {
            tls: TlsConnector::from(Arc::new(tls)),
            dialer: Dialer::default(),
        }
    }

    pub(crate) async fn open(
        &self,
        destinations: &[Destination],
        relay_init: &[u8; INIT_LEN],
    ) -> Option<Socket> {
        let first = destinations.first()?;
        let attempt = self.dialer.begin(first.address)?;
        let result = timeout(SETUP_TIMEOUT, async {
            for target in destinations {
                if let Ok(mut ws) = self.connect(target).await
                    && ws
                        .send(Message::Binary(relay_init.to_vec().into()))
                        .await
                        .is_ok()
                {
                    return Some(ws);
                }
            }
            None
        })
        .await
        .ok()
        .flatten();
        attempt.record(result.is_some());
        result
    }

    async fn connect(&self, destination: &Destination) -> io::Result<Socket> {
        let peer = TcpStream::connect(destination.address).await?;
        let server_name = ServerName::try_from(destination.domain)
            .map_err(|_| io::Error::other("invalid Telegram TLS domain"))?;
        let secured = self.tls.connect(server_name, peer).await?;
        let mut request = format!("wss://{}{}", destination.domain, destination.path)
            .into_client_request()
            .map_err(ws_error)?;
        request
            .headers_mut()
            .insert(SEC_WEBSOCKET_PROTOCOL, HeaderValue::from_static("binary"));
        let limits = WebSocketConfig::default()
            .read_buffer_size(COPY_BUFFER_SIZE)
            .write_buffer_size(COPY_BUFFER_SIZE)
            .max_write_buffer_size(MAX_MESSAGE + 2 * COPY_BUFFER_SIZE)
            .max_frame_size(Some(MAX_MESSAGE))
            .max_message_size(Some(MAX_MESSAGE));
        let (socket, response) =
            client_async_with_config(request, HeaderBound::new(secured), Some(limits))
                .await
                .map_err(ws_error)?;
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

pub(crate) async fn relay(
    client: &mut (impl AsyncRead + AsyncWrite + Unpin),
    socket: &mut Socket,
    [
        mut client_read,
        mut relay_write,
        mut relay_read,
        mut client_write,
    ]: [Cipher; 4],
    mut packets: Packets,
    stats: &ProxyStats,
) -> io::Result<()> {
    let (mut client_source, mut client_destination) = tokio::io::split(client);
    let result = {
        let (mut to_relay, mut from_relay) = socket.split();
        let uplink = async {
            let mut buffer = vec![0; COPY_BUFFER_SIZE];
            loop {
                let received = client_source.read(&mut buffer).await?;
                if received == 0 {
                    let mut tail = packets.take();
                    if !tail.is_empty() {
                        relay_write.apply_keystream(&mut tail);
                        let written = tail.len();
                        to_relay
                            .send(Message::Binary(tail.into()))
                            .await
                            .map_err(ws_error)?;
                        stats.add_upload(written);
                    }
                    return Ok(());
                }
                let payload = &mut buffer[..received];
                client_read.apply_keystream(payload);
                for mut packet in packets.push(payload) {
                    relay_write.apply_keystream(&mut packet);
                    let written = packet.len();
                    to_relay
                        .send(Message::Binary(packet.into()))
                        .await
                        .map_err(ws_error)?;
                    stats.add_upload(written);
                }
            }
        };
        let downlink = async {
            while let Some(message) = from_relay.next().await {
                match message.map_err(ws_error)? {
                    Message::Binary(bytes) => {
                        for segment in bytes.chunks(COPY_BUFFER_SIZE) {
                            let mut payload = segment.to_vec();
                            relay_read.apply_keystream(&mut payload);
                            client_write.apply_keystream(&mut payload);
                            client_destination.write_all(&payload).await?;
                            client_destination.flush().await?;
                            stats.add_download(payload.len());
                        }
                    }
                    Message::Close(_) => return Ok(()),
                    Message::Text(_) => {
                        return Err(io::Error::new(
                            io::ErrorKind::InvalidData,
                            "unexpected WebSocket text",
                        ));
                    }
                    _ => {}
                }
            }
            Ok(())
        };
        tokio::select! {
            result = uplink => result,
            result = downlink => result,
        }
    };
    let _ = timeout(CLOSE_TIMEOUT, socket.close(None)).await;
    result
}

fn ws_error(_: tokio_tungstenite::tungstenite::Error) -> io::Error {
    io::Error::new(
        io::ErrorKind::ConnectionAborted,
        "upstream WebSocket failed",
    )
}

/// Retains the existing HTTP upgrade header limit while streaming arbitrary
/// WebSocket data normally once CRLF-CRLF has been read.
pub(crate) struct HeaderBound<S> {
    stream: S,
    remaining: Option<usize>,
    marker: u32,
}

impl<S> HeaderBound<S> {
    fn new(stream: S) -> Self {
        Self {
            stream,
            remaining: Some(MAX_HEADERS),
            marker: 0,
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
                for &byte in bytes {
                    self.marker = (self.marker << 8) | u32::from(byte);
                    if self.marker == 0x0d0a0d0a {
                        self.remaining = None;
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
        Pin::new(&mut self.stream).poll_write(cx, bytes)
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

    #[tokio::test]
    async fn caps_upgrade_headers_and_removes_cap_after_the_delimiter() {
        let (mut output, input) = tokio::io::duplex(MAX_HEADERS + 32);
        output
            .write_all(&vec![b'a'; MAX_HEADERS + 1])
            .await
            .unwrap();
        let err = HeaderBound::new(input)
            .read_to_end(&mut Vec::new())
            .await
            .unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::InvalidData);

        let (mut output, input) = tokio::io::duplex(MAX_HEADERS + 32);
        let mut bounded = HeaderBound::new(input);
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

    // Tungstenite's handshake callback fixes the error type to a full HTTP response.
    #[allow(clippy::result_large_err)]
    async fn serve_binary_upgrade(
        extension: bool,
    ) -> (
        Destination,
        RootCertStore,
        tokio::task::JoinHandle<io::Result<Vec<u8>>>,
    ) {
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
        let relay = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = relay.local_addr().unwrap();
        let serving = tokio::spawn(async move {
            let (socket, _) = relay.accept().await.unwrap();
            let tls = TlsAcceptor::from(Arc::new(config)).accept(socket).await?;
            let mut session =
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
            let message = session
                .next()
                .await
                .ok_or_else(|| io::Error::from(io::ErrorKind::UnexpectedEof))?
                .map_err(ws_error)?;
            Ok(message.into_data().to_vec())
        });
        (
            Destination {
                address,
                domain: "kws2.web.telegram.org",
                path: "/apiws",
            },
            roots,
            serving,
        )
    }

    #[tokio::test]
    async fn sends_init_only_after_authenticated_binary_upgrade() {
        timeout(Duration::from_secs(3), async {
            let (destination, roots, serving) = serve_binary_upgrade(false).await;
            let transport = WebSocketRoute::with_roots(roots);
            let init = [0x5a; INIT_LEN];
            let session = transport.open(&[destination], &init).await.unwrap();
            assert_eq!(serving.await.unwrap().unwrap(), init);
            drop(session);
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn refuses_a_trusted_certificate_for_the_wrong_host() {
        timeout(Duration::from_secs(3), async {
            let (mut destination, roots, serving) = serve_binary_upgrade(false).await;
            destination.domain = "kws4.web.telegram.org";
            let transport = WebSocketRoute::with_roots(roots);
            assert!(
                transport
                    .open(&[destination], &[0x5a; INIT_LEN])
                    .await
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
            let (destination, roots, serving) = serve_binary_upgrade(true).await;
            let route = WebSocketRoute::with_roots(roots);
            assert!(
                route
                    .open(&[destination], &[0x5a; INIT_LEN])
                    .await
                    .is_none()
            );
            assert!(serving.await.unwrap().is_err());
        })
        .await
        .unwrap();
    }
}
