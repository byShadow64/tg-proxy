use std::{future::Future, io, time::Duration};

use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    time::timeout,
};

pub(crate) const DATA_FRAME_LIMIT: usize = 16 * 1024 * 1024;
pub(crate) const REGISTERED_FRAME_LIMIT: usize = 2 * 1024 * 1024;
pub(crate) const TOKEN_LIMIT: usize = 512;
const ROUTE_LIMIT: usize = 253;
const PAIR_REQUEST_LIMIT: usize = 1024;
pub(crate) const CHUNK_LIMIT: usize = 64 * 1024;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum FramePhase {
    Token,
    Route,
    PairRequest,
    Data,
    RegisteredData,
}

impl FramePhase {
    fn limits(self) -> (usize, bool) {
        match self {
            Self::Token => (TOKEN_LIMIT, false),
            Self::Route => (ROUTE_LIMIT, false),
            Self::PairRequest => (PAIR_REQUEST_LIMIT, false),
            Self::Data => (DATA_FRAME_LIMIT, true),
            Self::RegisteredData => (REGISTERED_FRAME_LIMIT, true),
        }
    }
}

/// Read a length-prefixed Helper frame and enforce the limit before reading its body.
///
/// Data streams may stay idle between frames. Once a frame starts, a stalled
/// header or stalled body read closes the stream. An authentication frame has
/// a single deadline across its header and body.
pub async fn read_frame<R: AsyncRead + Unpin>(
    reader: &mut R,
    phase: FramePhase,
    deadline: Duration,
) -> io::Result<Vec<u8>> {
    let (limit, allow_idle) = phase.limits();
    let mut header = [0; 4];
    if !allow_idle {
        return timeout(deadline, async {
            reader.read_exact(&mut header).await?;
            let size = checked_size(header, limit)?;
            let mut body = vec![0; size];
            reader.read_exact(&mut body).await?;
            Ok(body)
        })
        .await
        .map_err(timed_out)?;
    }
    read_relay_data(reader, phase, deadline, |_| async { Ok(()) })
        .await
        .map(|(body, ())| body)
}

pub(crate) async fn read_relay_data<R: AsyncRead + Unpin, T, F: Future<Output = io::Result<T>>>(
    reader: &mut R,
    phase: FramePhase,
    deadline: Duration,
    reserve: impl FnOnce(usize) -> F,
) -> io::Result<(Vec<u8>, T)> {
    let (limit, allow_idle) = phase.limits();
    debug_assert!(allow_idle);
    let mut header = [0; 4];
    reader.read_exact(&mut header[..1]).await?;
    timeout(deadline, reader.read_exact(&mut header[1..]))
        .await
        .map_err(timed_out)??;
    let size = checked_size(header, limit)?;
    let reservation = reserve(size).await?;
    let mut body = Vec::new();
    // Read directly into the message. Keep the initial allocation small,
    // then grow only as bytes arrive. Take never consumes the next header.
    body.try_reserve_exact(size.min(CHUNK_LIMIT))
        .map_err(io::Error::other)?;
    while body.len() < size {
        body.try_reserve(1).map_err(io::Error::other)?;
        let wanted = (size - body.len()).min(CHUNK_LIMIT);
        let got = timeout(deadline, reader.take(wanted as u64).read_buf(&mut body))
            .await
            .map_err(timed_out)??;
        if got == 0 {
            return Err(io::Error::from(io::ErrorKind::UnexpectedEof));
        }
    }
    Ok((body, reservation))
}

pub async fn write_frame<W: AsyncWrite + Unpin>(
    writer: &mut W,
    body: &[u8],
    deadline: Duration,
) -> io::Result<()> {
    if body.len() > DATA_FRAME_LIMIT {
        return Err(frame_too_large());
    }
    timeout(deadline, async {
        writer.write_all(&(body.len() as u32).to_be_bytes()).await?;
        writer.write_all(body).await?;
        writer.flush().await
    })
    .await
    .map_err(timed_out)?
}

fn checked_size(header: [u8; 4], limit: usize) -> io::Result<usize> {
    let size = u32::from_be_bytes(header) as usize;
    if size > limit {
        return Err(frame_too_large());
    }
    Ok(size)
}

fn frame_too_large() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidData,
        "Helper frame exceeds size limit",
    )
}

fn timed_out(_: tokio::time::error::Elapsed) -> io::Error {
    io::Error::from(io::ErrorKind::TimedOut)
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::{io::duplex, time::advance};

    const WAIT: Duration = Duration::from_secs(2);

    #[tokio::test]
    async fn uses_big_endian_wire_format_and_preserves_binary_data() {
        let (mut client, mut server) = duplex(32);
        write_frame(&mut client, &[0, 0xff, 5], WAIT).await.unwrap();
        let mut wire = [0; 7];
        server.read_exact(&mut wire).await.unwrap();
        assert_eq!(wire, [0, 0, 0, 3, 0, 0xff, 5]);
        server.write_all(&wire).await.unwrap();
        assert_eq!(
            read_frame(&mut client, FramePhase::Data, WAIT)
                .await
                .unwrap(),
            [0, 0xff, 5]
        );
    }

    #[tokio::test]
    async fn oversized_phase_headers_rejected_without_a_body() {
        for (phase, size) in [
            (FramePhase::Token, 513_u32),
            (FramePhase::Route, 254),
            (FramePhase::PairRequest, 1025),
            (FramePhase::Data, 16 * 1024 * 1024 + 1),
            (FramePhase::RegisteredData, 2 * 1024 * 1024 + 1),
        ] {
            let (mut writer, mut reader) = duplex(4);
            writer.write_all(&size.to_be_bytes()).await.unwrap();
            let error = read_frame(&mut reader, phase, WAIT).await.unwrap_err();
            assert_eq!(error.kind(), io::ErrorKind::InvalidData);
        }
    }

    #[tokio::test]
    async fn relay_body_does_not_consume_a_pipelined_header_after_a_partial_chunk() {
        let mut wire = Vec::new();
        let sizes = [CHUNK_LIMIT + 1, 0, 3];
        for size in sizes {
            write_frame(&mut wire, &vec![0xab; size], WAIT)
                .await
                .unwrap();
        }
        let mut stream = &wire[..];
        for size in sizes {
            let frame = read_frame(&mut stream, FramePhase::Data, WAIT)
                .await
                .unwrap();
            assert_eq!(frame, vec![0xab; size]);
        }
        assert!(stream.is_empty());
    }

    #[tokio::test(start_paused = true)]
    async fn traffic_idle_and_progress_are_distinct_from_stalls() {
        let (mut writer, mut reader) = duplex(4);
        let read =
            tokio::spawn(async move { read_frame(&mut reader, FramePhase::Data, WAIT).await });
        advance(WAIT * 3).await;
        assert!(!read.is_finished());
        writer.write_all(&[0, 0, 0, 2]).await.unwrap();
        advance(WAIT / 2).await;
        writer.write_all(&[4]).await.unwrap();
        advance(WAIT / 2).await;
        assert!(!read.is_finished());
        writer.write_all(&[8]).await.unwrap();
        assert_eq!(read.await.unwrap().unwrap(), [4, 8]);

        for incomplete in [&[0][..], &[0, 0, 0, 1][..]] {
            let (mut writer, mut reader) = duplex(4);
            writer.write_all(incomplete).await.unwrap();
            let error = read_frame(&mut reader, FramePhase::Data, WAIT)
                .await
                .unwrap_err();
            assert_eq!(error.kind(), io::ErrorKind::TimedOut);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn auth_deadline_applies_to_the_entire_frame() {
        let (mut writer, mut reader) = duplex(4);
        let read =
            tokio::spawn(async move { read_frame(&mut reader, FramePhase::Token, WAIT).await });
        tokio::task::yield_now().await;
        advance(WAIT / 2).await;
        writer.write_all(&0x20_u32.to_be_bytes()).await.unwrap();
        advance(WAIT / 2 + Duration::from_millis(1)).await;
        assert_eq!(
            read.await.unwrap().unwrap_err().kind(),
            io::ErrorKind::TimedOut
        );
    }

    #[tokio::test(start_paused = true)]
    async fn blocked_writes_time_out_without_a_consumer() {
        let (mut writer, _reader) = duplex(4);
        let error = write_frame(&mut writer, &[1, 2], WAIT).await.unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::TimedOut);
    }

    #[tokio::test(start_paused = true)]
    async fn relay_memory_is_reserved_before_body_and_released_on_stall() {
        use crate::Admission;

        let admission = Admission::with_relay_memory_mib(96).unwrap();
        let (mut client, mut relay) = duplex(16);
        client.write_all(&16_u32.to_be_bytes()).await.unwrap();
        let error = read_relay_data(&mut relay, FramePhase::Data, WAIT, |size| async move {
            assert_eq!(size, 16);
            Err::<(), _>(io::ErrorKind::ConnectionRefused.into())
        })
        .await
        .unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::ConnectionRefused);

        let (mut client, mut relay) = duplex(16);
        client.write_all(&16_u32.to_be_bytes()).await.unwrap();
        let started = tokio::time::Instant::now();
        let error = read_relay_data(&mut relay, FramePhase::Data, WAIT, |_| async {
            admission.reserve_relay(96 * 1024 * 1024)
        })
        .await
        .unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::TimedOut);
        assert_eq!(started.elapsed(), WAIT);
        assert!(admission.reserve_relay(96 * 1024 * 1024).is_ok());
    }
}
