//! Wire compatibility with TG Proxy's authenticated Fake TLS transport.

use std::{
    io,
    pin::Pin,
    task::{Context, Poll, ready},
};

use ring::hmac;
use subtle::ConstantTimeEq;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, ReadBuf};

const HANDSHAKE: u8 = 0x16;
const CCS: u8 = 0x14;
const APPDATA: u8 = 0x17;
const HEADER_LEN: usize = 5;
const RANDOM_START: usize = 11;
const RANDOM_END: usize = 43;
const SESSION_START: usize = 44;
const SESSION_END: usize = 76;
const MIN_HELLO_BODY: usize = RANDOM_END - HEADER_LEN;
const TIMESTAMP_TOLERANCE: u64 = 120;
const MAX_APPDATA: usize = 16 * 1024;
const DISCARD_BYTES: usize = 512;
const READ_STEPS_PER_POLL: usize = 32;

pub(crate) struct ClientHello {
    random: [u8; 32],
    session_id: [u8; 32],
}

/// Read exactly one bounded TLS record. The caller provides the handshake deadline.
pub(crate) async fn read_client_hello(
    stream: &mut (impl AsyncRead + Unpin),
) -> io::Result<Vec<u8>> {
    let mut header = [0; HEADER_LEN];
    stream.read_exact(&mut header[..1]).await?;
    if header[0] != HANDSHAKE {
        return Err(invalid_record());
    }
    stream.read_exact(&mut header[1..]).await?;
    let length = record_length(&header);
    if length < MIN_HELLO_BODY {
        return Err(invalid_record());
    }
    let mut raw = vec![0; HEADER_LEN + length];
    raw[..HEADER_LEN].copy_from_slice(&header);
    stream.read_exact(&mut raw[HEADER_LEN..]).await?;
    Ok(raw)
}

pub(crate) fn verify_client_hello(
    raw: &[u8],
    secret: &[u8; 16],
    now_secs: u64,
) -> Option<ClientHello> {
    if raw.len() < RANDOM_END || raw[0] != HANDSHAKE || raw[HEADER_LEN] != 1 {
        return None;
    }
    let header = raw[..HEADER_LEN].try_into().expect("fixed TLS header");
    if raw.len() != HEADER_LEN + record_length(&header) {
        return None;
    }
    let client_random: [u8; 32] = raw[RANDOM_START..RANDOM_END]
        .try_into()
        .expect("fixed TLS random");
    let tag = authenticate(
        secret,
        &[&raw[..RANDOM_START], &[0; 32], &raw[RANDOM_END..]],
    );
    if !bool::from(client_random[..28].ct_eq(&tag.as_ref()[..28])) {
        return None;
    }
    let mut timestamp = [0; 4];
    for (index, byte) in timestamp.iter_mut().enumerate() {
        *byte = client_random[28 + index] ^ tag.as_ref()[28 + index];
    }
    if now_secs.abs_diff(u64::from(u32::from_le_bytes(timestamp))) > TIMESTAMP_TOLERANCE {
        return None;
    }
    let mut session_id = [0; 32];
    if raw.len() >= SESSION_END && raw[RANDOM_END] == 32 {
        session_id.copy_from_slice(&raw[SESSION_START..SESSION_END]);
    }
    Some(ClientHello {
        random: client_random,
        session_id,
    })
}

pub(crate) fn server_hello(secret: &[u8; 16], client: &ClientHello) -> io::Result<Vec<u8>> {
    let mut key_share = [0; 32];
    random(&mut key_share)?;
    let padding_len = 1900 + uniform_padding_offset()?;
    let mut padding = vec![0; padding_len];
    random(&mut padding)?;
    Ok(build_server_hello(secret, client, &key_share, &padding))
}

fn build_server_hello(
    secret: &[u8; 16],
    client: &ClientHello,
    key_share: &[u8; 32],
    padding: &[u8],
) -> Vec<u8> {
    let mut response = Vec::with_capacity(138 + padding.len());
    response.extend_from_slice(&[HANDSHAKE, 3, 3, 0, 0x7a, 2, 0, 0, 0x76, 3, 3]);
    response.extend_from_slice(&[0; 32]);
    response.push(32);
    response.extend_from_slice(&client.session_id);
    response.extend_from_slice(&[0x13, 1, 0, 0, 0x2e, 0, 0x33, 0, 0x24, 0, 0x1d, 0, 0x20]);
    response.extend_from_slice(key_share);
    response.extend_from_slice(&[0, 0x2b, 0, 2, 3, 4]);
    response.extend_from_slice(&[CCS, 3, 3, 0, 1, 1]);
    response.extend_from_slice(&record_header(APPDATA, padding.len()));
    response.extend_from_slice(padding);
    let tag = authenticate(secret, &[&client.random, &response]);
    response[RANDOM_START..RANDOM_END].copy_from_slice(tag.as_ref());
    response
}

fn authenticate(secret: &[u8; 16], parts: &[&[u8]]) -> hmac::Tag {
    let key = hmac::Key::new(hmac::HMAC_SHA256, secret);
    let mut context = hmac::Context::with_key(&key);
    for part in parts {
        context.update(part);
    }
    context.sign()
}

fn uniform_padding_offset() -> io::Result<usize> {
    const VALUES: u16 = 201;
    const LIMIT: u16 = u16::MAX - u16::MAX % VALUES;
    let mut bytes = [0; 2];
    loop {
        random(&mut bytes)?;
        let value = u16::from_be_bytes(bytes);
        if value < LIMIT {
            return Ok(usize::from(value % VALUES));
        }
    }
}

fn random(bytes: &mut [u8]) -> io::Result<()> {
    getrandom::fill(bytes).map_err(|_| io::Error::other("secure randomness unavailable"))
}

fn record_length(header: &[u8; HEADER_LEN]) -> usize {
    usize::from(u16::from_be_bytes([header[3], header[4]]))
}

fn record_header(kind: u8, size: usize) -> [u8; HEADER_LEN] {
    let size = u16::try_from(size).expect("bounded TLS record size");
    let [high, low] = size.to_be_bytes();
    [kind, 3, 3, high, low]
}

#[derive(Clone, Copy)]
enum Reading {
    Header,
    AppData(usize),
    Skip(usize),
    Closed,
}

/// Stream of MTProto bytes carried in authenticated Fake TLS records.
///
/// The writing side stages no more than one 16 KiB record. Callers must flush
/// before waiting for a peer reply, like any buffered `AsyncWrite`.
pub(crate) struct FakeTlsIo<T> {
    inner: T,
    incoming: Reading,
    header: [u8; HEADER_LEN],
    header_filled: usize,
    outgoing: Vec<u8>,
    outgoing_sent: usize,
}

impl<T> FakeTlsIo<T> {
    pub(crate) fn new(inner: T) -> Self {
        Self {
            inner,
            incoming: Reading::Header,
            header: [0; HEADER_LEN],
            header_filled: 0,
            outgoing: Vec::new(),
            outgoing_sent: 0,
        }
    }
}

impl<T: AsyncRead + Unpin> AsyncRead for FakeTlsIo<T> {
    fn poll_read(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        output: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        if output.remaining() == 0 {
            return Poll::Ready(Ok(()));
        }
        let this = self.get_mut();
        for _ in 0..READ_STEPS_PER_POLL {
            match this.incoming {
                Reading::Header => {
                    let mut chunk = ReadBuf::new(&mut this.header[this.header_filled..]);
                    ready!(Pin::new(&mut this.inner).poll_read(cx, &mut chunk))?;
                    let count = chunk.filled().len();
                    if count == 0 {
                        this.incoming = Reading::Closed;
                        if this.header_filled == 0 {
                            return Poll::Ready(Ok(()));
                        }
                        return Poll::Ready(Err(io::ErrorKind::UnexpectedEof.into()));
                    }
                    this.header_filled += count;
                    if this.header_filled < HEADER_LEN {
                        continue;
                    }
                    this.header_filled = 0;
                    let size = record_length(&this.header);
                    this.incoming = match (this.header[0], size) {
                        (CCS, 0) => Reading::Header,
                        (CCS, _) => Reading::Skip(size),
                        (APPDATA, 0) => Reading::Closed,
                        (APPDATA, _) => Reading::AppData(size),
                        _ => {
                            this.incoming = Reading::Closed;
                            return Poll::Ready(Err(invalid_record()));
                        }
                    };
                }
                Reading::Skip(size) => {
                    let mut discarded = [0; DISCARD_BYTES];
                    let mut chunk = ReadBuf::new(&mut discarded[..size.min(DISCARD_BYTES)]);
                    ready!(Pin::new(&mut this.inner).poll_read(cx, &mut chunk))?;
                    let count = chunk.filled().len();
                    if count == 0 {
                        this.incoming = Reading::Closed;
                        return Poll::Ready(Err(io::ErrorKind::UnexpectedEof.into()));
                    }
                    this.incoming = advance_record(size - count, Reading::Skip);
                }
                Reading::AppData(size) => {
                    let max = size.min(output.remaining());
                    let mut chunk = ReadBuf::new(output.initialize_unfilled_to(max));
                    ready!(Pin::new(&mut this.inner).poll_read(cx, &mut chunk))?;
                    let count = chunk.filled().len();
                    if count == 0 {
                        this.incoming = Reading::Closed;
                        return Poll::Ready(Err(io::ErrorKind::UnexpectedEof.into()));
                    }
                    output.advance(count);
                    this.incoming = advance_record(size - count, Reading::AppData);
                    return Poll::Ready(Ok(()));
                }
                Reading::Closed => return Poll::Ready(Ok(())),
            }
        }
        cx.waker().wake_by_ref();
        Poll::Pending
    }
}

impl<T: AsyncWrite + Unpin> FakeTlsIo<T> {
    fn poll_pending(&mut self, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        while self.outgoing_sent < self.outgoing.len() {
            let count = ready!(
                Pin::new(&mut self.inner).poll_write(cx, &self.outgoing[self.outgoing_sent..])
            )?;
            if count == 0 {
                return Poll::Ready(Err(io::ErrorKind::WriteZero.into()));
            }
            self.outgoing_sent += count;
        }
        self.outgoing.clear();
        self.outgoing_sent = 0;
        Poll::Ready(Ok(()))
    }
}

impl<T: AsyncWrite + Unpin> AsyncWrite for FakeTlsIo<T> {
    fn poll_write(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        data: &[u8],
    ) -> Poll<io::Result<usize>> {
        if data.is_empty() {
            return Poll::Ready(Ok(0));
        }
        let this = self.get_mut();
        ready!(this.poll_pending(cx))?;
        let size = data.len().min(MAX_APPDATA);
        this.outgoing
            .extend_from_slice(&record_header(APPDATA, size));
        this.outgoing.extend_from_slice(&data[..size]);
        Poll::Ready(Ok(size))
    }

    fn poll_flush(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        let this = self.get_mut();
        ready!(this.poll_pending(cx))?;
        Pin::new(&mut this.inner).poll_flush(cx)
    }

    fn poll_shutdown(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        let this = self.get_mut();
        ready!(this.poll_pending(cx))?;
        Pin::new(&mut this.inner).poll_shutdown(cx)
    }
}

fn advance_record(remaining: usize, with_size: impl FnOnce(usize) -> Reading) -> Reading {
    match remaining {
        0 => Reading::Header,
        _ => with_size(remaining),
    }
}

fn invalid_record() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, "invalid Fake TLS record")
}

#[cfg(test)]
mod tests {
    use super::*;
    use sha2::{Digest, Sha256};
    use tokio::io::{AsyncWriteExt, duplex};
    use tokio::time::{Duration, timeout};

    const SECRET: [u8; 16] = [
        0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0x99, 0xaa, 0xbb, 0xcc, 0xdd, 0xee,
        0xff,
    ];
    const NOW: u32 = 1_760_000_000;
    const WAIT: Duration = Duration::from_secs(2);

    fn client_hello(timestamp: u32) -> Vec<u8> {
        let body = 512;
        let mut bytes = vec![0; HEADER_LEN + body];
        bytes[..HEADER_LEN].copy_from_slice(&record_header(HANDSHAKE, body));
        bytes[2] = 1;
        bytes[5] = 1;
        bytes[RANDOM_END] = 32;
        bytes[SESSION_START..SESSION_END]
            .copy_from_slice(&std::array::from_fn::<_, 32, _>(|index| index as u8));
        let tag = authenticate(&SECRET, &[&bytes]);
        bytes[RANDOM_START..RANDOM_END].copy_from_slice(tag.as_ref());
        for (byte, offset) in bytes[RANDOM_END - 4..RANDOM_END]
            .iter_mut()
            .zip(timestamp.to_le_bytes())
        {
            *byte ^= offset;
        }
        bytes
    }

    #[test]
    fn exact_authenticated_wire_matches_python_when_entropy_is_fixed() {
        let hello = verify_client_hello(&client_hello(NOW), &SECRET, u64::from(NOW)).unwrap();
        let session_id = std::array::from_fn::<_, 32, _>(|index| index as u8);
        assert_eq!(hello.session_id, session_id);
        assert_eq!(
            format!(
                "{:x}",
                Sha256::digest(build_server_hello(
                    &SECRET,
                    &hello,
                    &session_id,
                    &[0xab; 2000]
                ))
            ),
            "e5920597f38894d357cdac0631cfdba5bd5d11bff6000dcc6d18c38293415be7"
        );
        let mut response = server_hello(&SECRET, &hello).unwrap();
        assert!((2038..=2238).contains(&response.len()));
        assert_eq!(&response[SESSION_START..SESSION_END], &session_id);
        let signature = response[RANDOM_START..RANDOM_END].to_vec();
        response[RANDOM_START..RANDOM_END].fill(0);
        assert_eq!(
            authenticate(&SECRET, &[&hello.random, &response]).as_ref(),
            signature
        );
    }

    #[test]
    fn rejects_modified_wrong_secret_and_outside_timestamp_window() {
        let timestamp = u64::from(NOW);
        assert!(verify_client_hello(&client_hello(NOW - 120), &SECRET, timestamp).is_some());
        assert!(verify_client_hello(&client_hello(NOW + 120), &SECRET, timestamp).is_some());
        assert!(verify_client_hello(&client_hello(NOW - 121), &SECRET, timestamp).is_none());
        assert!(verify_client_hello(&client_hello(NOW + 121), &SECRET, timestamp).is_none());
        let raw = client_hello(NOW);
        assert!(verify_client_hello(&raw, &[1; 16], timestamp).is_none());
        assert!(verify_client_hello(&raw[..raw.len() - 1], &SECRET, timestamp).is_none());
        assert!(verify_client_hello(&raw[..4], &SECRET, timestamp).is_none());
        for index in [0, 5, 11, 300] {
            let mut modified = raw.clone();
            modified[index] ^= 0xff;
            assert!(verify_client_hello(&modified, &SECRET, timestamp).is_none());
        }
    }

    #[tokio::test]
    async fn read_hello_consumes_exactly_one_record_and_rejects_non_tls_prefix() {
        let (mut client, mut server) = duplex(19);
        let expected = client_hello(NOW);
        timeout(WAIT, async {
            tokio::join!(
                async {
                    for chunk in expected.chunks(7) {
                        client.write_all(chunk).await.unwrap();
                    }
                    client.write_all(b"extra").await.unwrap();
                },
                async {
                    assert_eq!(read_client_hello(&mut server).await.unwrap(), expected);
                    let mut extra = [0; 5];
                    server.read_exact(&mut extra).await.unwrap();
                    assert_eq!(&extra, b"extra");
                }
            );
        })
        .await
        .unwrap();

        let (mut client, mut server) = duplex(8);
        client.write_all(b"!").await.unwrap();
        let error = timeout(WAIT, read_client_hello(&mut server))
            .await
            .unwrap()
            .unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::InvalidData);
    }

    #[tokio::test]
    async fn skipped_ccs_large_legacy_record_and_short_read_stay_in_sync() {
        let (mut client, server) = duplex(13);
        let mut tls = FakeTlsIo::new(server);
        let large_record = vec![0x55; 32 * 1024];
        timeout(WAIT, async {
            tokio::join!(
                async {
                    // This includes more than one poll's budget of empty CCS.
                    for _ in 0..40 {
                        client.write_all(&record_header(CCS, 0)).await.unwrap();
                    }
                    client.write_all(&[CCS, 3, 3, 0, 2, 1, 1]).await.unwrap();
                    client
                        .write_all(&record_header(APPDATA, large_record.len()))
                        .await
                        .unwrap();
                    client.write_all(&large_record).await.unwrap();
                    client
                        .write_all(&[APPDATA, 3, 3, 0, 2, 3, 4])
                        .await
                        .unwrap();
                    client.shutdown().await.unwrap();
                },
                async {
                    let mut collected = Vec::new();
                    tls.read_to_end(&mut collected).await.unwrap();
                    assert_eq!(&collected[..large_record.len()], large_record);
                    assert_eq!(&collected[large_record.len()..], [3, 4]);
                }
            );
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn partial_outbound_writes_use_one_record_at_a_time_and_flush() {
        let (mut client, server) = duplex(13);
        let mut tls = FakeTlsIo::new(server);
        let payload = vec![7; MAX_APPDATA + 76];
        timeout(WAIT, async {
            tokio::join!(
                async {
                    tls.write_all(&[]).await.unwrap();
                    tls.write_all(&payload).await.unwrap();
                    tls.flush().await.unwrap();
                },
                async {
                    let mut head = [0; HEADER_LEN];
                    let mut collected = Vec::new();
                    for length in [MAX_APPDATA, 76] {
                        client.read_exact(&mut head).await.unwrap();
                        assert_eq!(head, record_header(APPDATA, length));
                        let start = collected.len();
                        collected.resize(start + length, 0);
                        client.read_exact(&mut collected[start..]).await.unwrap();
                    }
                    assert_eq!(collected, payload);
                }
            );
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn invalid_record_does_not_expose_payload_even_if_read_again() {
        let (mut client, server) = duplex(16);
        client
            .write_all(&[HANDSHAKE, 3, 3, 0, 2, 1, 1])
            .await
            .unwrap();
        let mut tls = FakeTlsIo::new(server);
        let mut data = [0; 2];
        let error = tls.read(&mut data).await.unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::InvalidData);
        assert_eq!(tls.read(&mut data).await.unwrap(), 0);
        assert_eq!(data, [0; 2]);
    }
}
