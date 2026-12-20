use std::io;
use std::time::Duration;

use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::time::{Instant, timeout_at};
use tokio_tungstenite::tungstenite::protocol::frame::coding::CloseCode;

const FRAME_PROGRESS_TIMEOUT: Duration = Duration::from_secs(120);

pub(super) enum Frame {
    Data(usize),
    Ping(Vec<u8>),
    Pong,
    Close(Vec<u8>),
}

pub(super) struct Frames<R> {
    source: R,
    limit: usize,
    remaining: u32,
    continuation_deadline: Option<Instant>,
    message_bytes: usize,
}

impl<R: AsyncRead + Unpin> Frames<R> {
    pub(super) fn new(source: R, limit: usize) -> Self {
        Self {
            source,
            limit,
            remaining: 0,
            continuation_deadline: None,
            message_bytes: 0,
        }
    }

    pub(super) fn message_received(&self) -> usize {
        self.message_bytes - self.remaining as usize
    }

    // Local backpressure while forwarding real payload is covered by the
    // client's write deadline. Resume timing the peer after delivery.
    pub(super) fn payload_progress(&mut self) {
        if self.remaining == 0 && self.continuation_deadline.is_some() {
            self.continuation_deadline = Some(Instant::now() + FRAME_PROGRESS_TIMEOUT);
        }
    }

    /// Only the first byte of a new message can wait indefinitely. Interleaved
    /// control frames and empty fragments cannot extend a pending continuation.
    pub(super) async fn next(&mut self, data: &mut [u8]) -> io::Result<Frame> {
        let deadline = if self.remaining == 0 {
            let (first, deadline) = match self.continuation_deadline {
                Some(deadline) => (
                    timeout_at(deadline, self.source.read_u8())
                        .await
                        .map_err(super::timed_out)??,
                    deadline,
                ),
                None => (
                    self.source.read_u8().await?,
                    Instant::now() + FRAME_PROGRESS_TIMEOUT,
                ),
            };
            let frame = timeout_at(deadline, self.header(first))
                .await
                .map_err(super::timed_out)??;
            if Instant::now() >= deadline {
                return Err(io::ErrorKind::TimedOut.into());
            }
            if let Some(frame) = frame {
                return Ok(frame);
            }
            if self.remaining == 0 {
                return Ok(Frame::Data(0));
            }
            // A continuation header is not payload progress.
            deadline
        } else {
            Instant::now() + FRAME_PROGRESS_TIMEOUT
        };

        let chunk = data.len().min(self.remaining as usize);
        let count = timeout_at(deadline, self.source.read(&mut data[..chunk]))
            .await
            .map_err(super::timed_out)??;
        if Instant::now() >= deadline {
            return Err(io::ErrorKind::TimedOut.into());
        }
        if count == 0 {
            return Err(io::ErrorKind::UnexpectedEof.into());
        }
        self.remaining -= count as u32;
        self.payload_progress();
        Ok(Frame::Data(count))
    }

    async fn header(&mut self, first: u8) -> io::Result<Option<Frame>> {
        let second = self.source.read_u8().await?;
        let opcode = first & 0x0f;
        let final_frame = first & 0x80 != 0;
        let size_tag = second & 0x7f;
        if first & 0x70 != 0 || second & 0x80 != 0 || !matches!(opcode, 0 | 2 | 8 | 9 | 10) {
            return Err(invalid_frame());
        }
        if opcode >= 8 {
            if !final_frame || size_tag > 125 {
                return Err(invalid_frame());
            }
            let mut payload = vec![0; usize::from(size_tag)];
            self.source.read_exact(&mut payload).await?;
            return Ok(Some(match opcode {
                8 => Frame::Close(close_payload(payload)?),
                9 => Frame::Ping(payload),
                _ => Frame::Pong,
            }));
        }

        let size = match size_tag {
            126 => u64::from(self.source.read_u16().await?),
            127 => self.source.read_u64().await?,
            size => u64::from(size),
        };
        if (size_tag == 126 && size < 126)
            || (size_tag == 127 && size <= u64::from(u16::MAX))
            || size > self.limit as u64
            || (opcode == 0) != self.continuation_deadline.is_some()
        {
            return Err(invalid_frame());
        }
        if opcode == 2 {
            self.message_bytes = 0;
        }
        self.message_bytes += size as usize;
        if self.message_bytes > self.limit {
            return Err(invalid_frame());
        }
        if final_frame {
            self.continuation_deadline = None;
        } else {
            self.continuation_deadline
                .get_or_insert_with(|| Instant::now() + FRAME_PROGRESS_TIMEOUT);
        }
        self.remaining = size as u32;
        Ok(None)
    }
}

fn close_payload(mut payload: Vec<u8>) -> io::Result<Vec<u8>> {
    if payload.is_empty() {
        return Ok(payload);
    }
    let Some(status) = payload.get(..2) else {
        return Err(invalid_frame());
    };
    let code = CloseCode::from(u16::from_be_bytes([status[0], status[1]]));
    if !code.is_allowed() || std::str::from_utf8(&payload[2..]).is_err() {
        return Err(invalid_frame());
    }
    payload.truncate(2);
    Ok(payload)
}

pub(super) async fn send(
    destination: &mut (impl AsyncWrite + Unpin),
    opcode: u8,
    mut payload: Vec<u8>,
) -> io::Result<()> {
    let mut header = [0; 14];
    header[0] = 0x80 | opcode;
    let length = payload.len();
    let extra = match length {
        0..=125 => {
            header[1] = length as u8;
            0
        }
        126..=65535 => {
            header[1] = 126;
            header[2..4].copy_from_slice(&(length as u16).to_be_bytes());
            2
        }
        _ => {
            header[1] = 127;
            header[2..10].copy_from_slice(&(length as u64).to_be_bytes());
            8
        }
    };
    header[1] |= 0x80;
    let mut mask = [0; 4];
    getrandom::fill(&mut mask).map_err(|_| io::Error::other("secure randomness unavailable"))?;
    header[2 + extra..6 + extra].copy_from_slice(&mask);
    for (index, byte) in payload.iter_mut().enumerate() {
        *byte ^= mask[index % mask.len()];
    }
    destination.write_all(&header[..6 + extra]).await?;
    destination.write_all(&payload).await?;
    destination.flush().await
}

fn invalid_frame() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidData,
        "invalid upstream WebSocket frame",
    )
}
