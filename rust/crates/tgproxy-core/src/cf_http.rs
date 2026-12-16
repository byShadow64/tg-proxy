use std::io;
use std::sync::Arc;
use std::time::Duration;

use bytes::Bytes;
use h2::client::SendRequest;
use h2::{Reason, SendStream};
use http::{
    Method, Request, Response, StatusCode, Uri,
    header::{ACCEPT_ENCODING, CONTENT_ENCODING, CONTENT_LENGTH, CONTENT_TYPE},
};
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::sync::{OwnedSemaphorePermit, Semaphore};
use tokio::task::JoinHandle;
use tokio::time::{Instant, timeout, timeout_at};
use tokio_rustls::{
    TlsConnector,
    rustls::{ClientConfig, RootCertStore, pki_types::ServerName},
};

use crate::Transport;
use crate::dns::Resolver;
use crate::routes::valid_hostname;
use crate::websocket::connect_dns;

const PACKET_LIMIT: usize = 4 * 1024 * 1024;
const MAX_PLAIN_PADDING: usize = 256;
const LANE_BYTES: usize = 32 * 1024 * 1024;
const LANE_STREAMS: usize = 64;
const STREAM_WINDOW: u32 = 256 * 1024;
const CONNECTION_WINDOW: u32 = 4 * 1024 * 1024;
const SEND_CHUNK: usize = 16 * 1024;
const SETUP_TIMEOUT: Duration = Duration::from_secs(8);
const REQUEST_TIMEOUT: Duration = Duration::from_secs(65);

/// One authenticated Cloudflare HTTP/2 lane for MTProto media requests.
/// Request ordering, replay and lane selection are owned by the caller.
pub struct CfHttp2Lane {
    endpoint: Uri,
    send_request: SendRequest<Bytes>,
    driver: JoinHandle<()>,
    streams: Semaphore,
    uploads: Semaphore,
    replies: Arc<Semaphore>,
}

/// The reply holds its share of lane capacity until the caller consumes it.
pub struct MediaReply {
    bytes: Bytes,
    _capacity: Option<OwnedSemaphorePermit>,
}

impl MediaReply {
    pub fn bytes(&self) -> &[u8] {
        &self.bytes
    }
}

pub enum MediaResponse {
    Empty,
    Packet(MediaReply),
    TransportError(i32),
}

pub struct NativeMediaRequest {
    body: Bytes,
    quick_ack: bool,
}

impl NativeMediaRequest {
    /// Decode exactly one decrypted outer MTProto record, leaving the
    /// authenticated MTProto payload intact.
    pub fn from_record(protocol: Transport, frame: Bytes) -> io::Result<Self> {
        let invalid = || protocol_error("invalid native MTProto record");
        let (header, length, quick_ack) = match protocol {
            Transport::Abridged => {
                let first = *frame.first().ok_or_else(invalid)?;
                let words = first & 0x7f;
                let (header, words) = if words == 0x7f {
                    let extra = frame.get(1..4).ok_or_else(invalid)?;
                    (4, u32::from_le_bytes([extra[0], extra[1], extra[2], 0]))
                } else {
                    (1, u32::from(words))
                };
                (header, (words as usize) * 4, first & 0x80 != 0)
            }
            Transport::Intermediate | Transport::PaddedIntermediate => {
                let head: [u8; 4] = frame
                    .get(..4)
                    .ok_or_else(invalid)?
                    .try_into()
                    .map_err(|_| invalid())?;
                let size = u32::from_le_bytes(head);
                (4, (size & 0x7fff_ffff) as usize, size & 0x8000_0000 != 0)
            }
        };
        let padded = protocol == Transport::PaddedIntermediate;
        if !(24..=PACKET_LIMIT + if padded { MAX_PLAIN_PADDING } else { 0 }).contains(&length)
            || frame.len() != header + length
        {
            return Err(invalid());
        }
        let data = &frame[header..];
        let payload = if padded && data[..8] == [0; 8] {
            let size = u32::from_le_bytes(data[16..20].try_into().expect("unenciphered length"));
            (size as usize)
                .checked_add(20)
                .filter(|&size| {
                    length
                        .checked_sub(size)
                        .is_some_and(|padding| padding <= MAX_PLAIN_PADDING)
                })
                .ok_or_else(invalid)?
        } else if padded {
            24 + ((length - 24) / 16) * 16
        } else {
            length
        };
        if !(24..=PACKET_LIMIT).contains(&payload) || !payload.is_multiple_of(4) {
            return Err(invalid());
        }
        Ok(Self {
            body: frame.slice(header..header + payload),
            quick_ack,
        })
    }

    pub fn body(&self) -> &[u8] {
        &self.body
    }

    pub fn quick_ack(&self) -> bool {
        self.quick_ack
    }
}

impl MediaReply {
    pub fn native_record(&self, transport: Transport) -> io::Result<Vec<u8>> {
        let length = self.bytes.len();
        if length == 0 || length > PACKET_LIMIT || !length.is_multiple_of(4) {
            return Err(protocol_error("invalid media reply size"));
        }
        let mut frame = Vec::with_capacity(length + 7);
        match transport {
            Transport::Abridged => {
                let words = (length / 4) as u32;
                if words < 0x7f {
                    frame.push(words as u8);
                } else {
                    frame.push(0x7f);
                    frame.extend_from_slice(&words.to_le_bytes()[..3]);
                }
                frame.extend_from_slice(&self.bytes);
            }
            Transport::Intermediate => {
                frame.extend_from_slice(&(length as u32).to_le_bytes());
                frame.extend_from_slice(&self.bytes);
            }
            Transport::PaddedIntermediate => {
                let mut randomness = [0; 4];
                getrandom::fill(&mut randomness)
                    .map_err(|_| io::Error::other("secure randomness unavailable"))?;
                let padding = (randomness[0] & 3) as usize;
                frame.extend_from_slice(&((length + padding) as u32).to_le_bytes());
                frame.extend_from_slice(&self.bytes);
                frame.extend_from_slice(&randomness[1..1 + padding]);
            }
        }
        Ok(frame)
    }
}

impl CfHttp2Lane {
    pub async fn connect(host: &str) -> io::Result<Self> {
        if !valid_hostname(host, 0) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid media relay hostname",
            ));
        }
        let endpoint = format!("https://{host}/api")
            .parse()
            .map_err(io::Error::other)?;
        let name = ServerName::try_from(host.to_owned()).map_err(io::Error::other)?;
        let provider = Arc::new(tokio_rustls::rustls::crypto::ring::default_provider());
        let roots = RootCertStore::from_iter(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
        let mut config = ClientConfig::builder_with_provider(provider)
            .with_safe_default_protocol_versions()
            .map_err(io::Error::other)?
            .with_root_certificates(roots)
            .with_no_client_auth();
        config.alpn_protocols = vec![b"h2".to_vec()];
        let connector = TlsConnector::from(Arc::new(config));
        let deadline = Instant::now() + SETUP_TIMEOUT;
        let lane = timeout_at(deadline, async {
            let socket =
                connect_dns(&Resolver::new(), host, &Semaphore::new(1), None, None).await?;
            socket.set_nodelay(true)?;
            let tls = connector.connect(name, socket).await?;
            if tls.get_ref().1.alpn_protocol() != Some(b"h2") {
                return Err(protocol_error("media relay did not negotiate HTTP/2"));
            }
            Self::with_stream(tls, endpoint).await
        })
        .await
        .map_err(timed_out)??;
        if Instant::now() >= deadline {
            return Err(io::ErrorKind::TimedOut.into());
        }
        Ok(lane)
    }

    async fn with_stream(
        socket: impl AsyncRead + AsyncWrite + Send + Unpin + 'static,
        endpoint: Uri,
    ) -> io::Result<Self> {
        let (send_request, connection) = h2::client::Builder::new()
            .enable_push(false)
            .initial_window_size(STREAM_WINDOW)
            .initial_connection_window_size(CONNECTION_WINDOW)
            .max_header_list_size(32 * 1024)
            .max_send_buffer_size(STREAM_WINDOW as usize)
            .handshake(socket)
            .await
            .map_err(h2_error)?;
        let driver = tokio::spawn(async move {
            let _ = connection.await;
        });
        let lane = Self {
            endpoint,
            send_request,
            driver,
            streams: Semaphore::new(LANE_STREAMS),
            uploads: Semaphore::new(LANE_BYTES),
            replies: Arc::new(Semaphore::new(LANE_BYTES)),
        };
        lane.preflight().await?;
        Ok(lane)
    }

    async fn preflight(&self) -> io::Result<()> {
        let request = Request::head(self.endpoint.clone())
            .body(())
            .map_err(io::Error::other)?;
        let mut handle = self.send_request.clone().ready().await.map_err(h2_error)?;
        let (response, send) = handle.send_request(request, true).map_err(h2_error)?;
        let mut send = StreamGuard::new(send);
        let response = response.await.map_err(h2_error)?;
        let status = response.status();
        if !(status.is_success()
            || status == StatusCode::METHOD_NOT_ALLOWED
            || status == StatusCode::NOT_IMPLEMENTED)
        {
            return Err(protocol_error("media relay rejected HTTP/2 preflight"));
        }
        if response.body().is_end_stream() {
            send.completed = true;
        }
        Ok(())
    }

    pub async fn post(&self, packet: Bytes) -> io::Result<MediaResponse> {
        if packet.is_empty() || packet.len() > PACKET_LIMIT || !packet.len().is_multiple_of(4) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid MTProto media packet length",
            ));
        }
        timeout(REQUEST_TIMEOUT, self.post_bounded(packet))
            .await
            .map_err(timed_out)?
    }

    pub async fn post_native(&self, packet: NativeMediaRequest) -> io::Result<MediaResponse> {
        self.post(packet.body).await
    }

    async fn post_bounded(&self, packet: Bytes) -> io::Result<MediaResponse> {
        let _slot = self.streams.acquire().await.expect("lane stream permits");
        let _upload = self
            .uploads
            .acquire_many(packet.len() as u32)
            .await
            .expect("lane byte permits");
        let request = Request::builder()
            .method(Method::POST)
            .uri(self.endpoint.clone())
            .header(CONTENT_TYPE, "application/octet-stream")
            .header(ACCEPT_ENCODING, "identity")
            .header(CONTENT_LENGTH, packet.len().to_string())
            .body(())
            .map_err(io::Error::other)?;
        let mut handle = self.send_request.clone().ready().await.map_err(h2_error)?;
        let (response, send) = handle.send_request(request, false).map_err(h2_error)?;
        let mut send = StreamGuard::new(send);
        let result = tokio::try_join!(
            async {
                let response = response.await.map_err(h2_error).map_err(PostFailure::Io)?;
                match self
                    .read_response(response)
                    .await
                    .map_err(PostFailure::Io)?
                {
                    reply @ (MediaResponse::Packet(_) | MediaResponse::Empty) => Ok(reply),
                    MediaResponse::TransportError(code) => Err(PostFailure::Transport(code)),
                }
            },
            async {
                write_body(&mut send.stream, packet)
                    .await
                    .map_err(PostFailure::Io)
            }
        );
        match result {
            Ok((reply, ())) => {
                send.completed = true;
                Ok(reply)
            }
            Err(PostFailure::Transport(code)) => Ok(MediaResponse::TransportError(code)),
            Err(PostFailure::Io(error)) => Err(error),
        }
    }

    async fn read_response(&self, response: Response<h2::RecvStream>) -> io::Result<MediaResponse> {
        let status = response.status();
        if matches!(status.as_u16(), 403 | 404 | 429 | 444) {
            return Ok(MediaResponse::TransportError(-i32::from(status.as_u16())));
        }
        if status != StatusCode::OK {
            return Err(protocol_error(
                "media relay returned an unsuccessful status",
            ));
        }
        let headers = response.headers();
        if headers.get_all(CONTENT_TYPE).iter().any(|value| {
            value
                .to_str()
                .map_or(true, |v| v.to_ascii_lowercase().contains("text/html"))
        }) || headers
            .get_all(CONTENT_ENCODING)
            .iter()
            .any(|value| value.as_bytes() != b"identity")
        {
            return Err(protocol_error(
                "media relay returned an unexpected content format",
            ));
        }
        let mut lengths = headers.get_all(CONTENT_LENGTH).iter();
        let declared = match lengths.next() {
            Some(value) => {
                let size = value
                    .to_str()
                    .ok()
                    .and_then(|v| v.parse::<usize>().ok())
                    .filter(|&value| value <= PACKET_LIMIT)
                    .ok_or_else(|| protocol_error("media relay response length is invalid"))?;
                if lengths.next().is_some() {
                    return Err(protocol_error(
                        "media relay returned multiple response lengths",
                    ));
                }
                Some(size)
            }
            None => None,
        };

        let mut body = response.into_body();
        let mut bytes = Vec::new();
        let mut held: Option<OwnedSemaphorePermit> = None;
        while let Some(data) = body.data().await {
            let chunk = data.map_err(h2_error)?;
            if bytes.len() + chunk.len() > declared.unwrap_or(PACKET_LIMIT) {
                return Err(protocol_error("media relay response is too large"));
            }
            let capacity = Arc::clone(&self.replies)
                .try_acquire_many_owned(chunk.len() as u32)
                .map_err(|_| io::Error::other("media lane reply capacity is exhausted"))?;
            if let Some(held) = &mut held {
                held.merge(capacity);
            } else {
                held = Some(capacity);
            }
            bytes.reserve_exact(chunk.len());
            bytes.extend_from_slice(&chunk);
            body.flow_control()
                .release_capacity(chunk.len())
                .map_err(h2_error)?;
        }
        if declared.is_some_and(|size| size != bytes.len()) || !bytes.len().is_multiple_of(4) {
            return Err(protocol_error(
                "media relay returned an incomplete MTProto reply",
            ));
        }
        if bytes.is_empty() {
            return Ok(MediaResponse::Empty);
        }
        if let Ok(word) = <[u8; 4]>::try_from(bytes.as_slice()) {
            let code = i32::from_le_bytes(word);
            if code < 0 {
                return Ok(MediaResponse::TransportError(code));
            }
        }
        Ok(MediaResponse::Packet(MediaReply {
            bytes: bytes.into(),
            _capacity: held,
        }))
    }
}

enum PostFailure {
    Io(io::Error),
    Transport(i32),
}

impl Drop for CfHttp2Lane {
    fn drop(&mut self) {
        self.driver.abort();
    }
}

struct StreamGuard {
    stream: SendStream<Bytes>,
    completed: bool,
}

impl StreamGuard {
    fn new(stream: SendStream<Bytes>) -> Self {
        Self {
            stream,
            completed: false,
        }
    }
}

impl Drop for StreamGuard {
    fn drop(&mut self) {
        if !self.completed {
            self.stream.send_reset(Reason::CANCEL);
        }
    }
}

async fn write_body(stream: &mut SendStream<Bytes>, mut data: Bytes) -> io::Result<()> {
    while !data.is_empty() {
        stream.reserve_capacity(SEND_CHUNK.min(data.len()));
        let mut capacity = stream.capacity();
        while capacity == 0 {
            capacity = std::future::poll_fn(|cx| stream.poll_capacity(cx))
                .await
                .transpose()
                .map_err(h2_error)?
                .ok_or_else(|| protocol_error("media relay closed upload"))?;
        }
        let bytes = data.split_to(capacity.min(SEND_CHUNK).min(data.len()));
        stream.send_data(bytes, data.is_empty()).map_err(h2_error)?;
    }
    Ok(())
}

fn protocol_error(message: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

fn h2_error(_: h2::Error) -> io::Error {
    io::Error::new(
        io::ErrorKind::ConnectionAborted,
        "media HTTP/2 connection failed",
    )
}

fn timed_out(_: tokio::time::error::Elapsed) -> io::Error {
    io::Error::from(io::ErrorKind::TimedOut)
}

#[cfg(test)]
mod tests;
