use std::mem;
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering::Relaxed};

use crate::Transport;
use crate::server::COPY_BUFFER_SIZE;

const MAX_PACKET: usize = 1024 * 1024 + 19;
const TOTAL_RETAINED_LIMIT: usize = 64 * 1024 * 1024;

pub(crate) struct BufferBudget(AtomicUsize, usize);

impl Default for BufferBudget {
    fn default() -> Self {
        Self(AtomicUsize::default(), TOTAL_RETAINED_LIMIT)
    }
}

impl BufferBudget {
    #[cfg(feature = "websocket")]
    pub(crate) fn android() -> Self {
        Self(AtomicUsize::default(), 8 * 1024 * 1024)
    }

    fn reserve(&self, len: usize) -> bool {
        self.0
            .try_update(Relaxed, Relaxed, |used| {
                used.checked_add(len).filter(|&next| next <= self.1)
            })
            .is_ok()
    }

    fn release(&self, len: usize) {
        self.0.fetch_sub(len, Relaxed);
    }
}

/// Coalesces known MTProto packets without allowing packet headers to dictate
/// memory allocation. Unknown and oversized packets continue as a byte stream.
pub(crate) struct Packets {
    buffered: Vec<u8>,
    transport: Transport,
    budget: Arc<BufferBudget>,
    stream: bool,
    #[cfg(feature = "websocket")]
    completed: bool,
}

impl Packets {
    pub(crate) fn new(transport: Transport, budget: Arc<BufferBudget>) -> Self {
        Self {
            buffered: Vec::new(),
            transport,
            budget,
            stream: false,
            #[cfg(feature = "websocket")]
            completed: false,
        }
    }

    pub(crate) fn push(&mut self, data: &[u8]) -> Vec<Vec<u8>> {
        if self.stream || data.len() > COPY_BUFFER_SIZE || !self.budget.reserve(data.len()) {
            self.stream = true;
            let previous = self.take();
            return chunks(&previous).chain(chunks(data)).collect();
        }
        self.buffered.reserve_exact(data.len());
        self.buffered.extend_from_slice(data);

        let mut consumed = 0;
        let mut output = Vec::new();
        while consumed < self.buffered.len() {
            let tail = &self.buffered[consumed..];
            match packet_len(self.transport, tail) {
                Some(0) => {
                    output.extend(chunks(tail));
                    consumed += tail.len();
                    self.stream = true;
                }
                Some(packet_len) if packet_len <= tail.len() => {
                    output.push(tail[..packet_len].to_vec());
                    consumed += packet_len;
                    #[cfg(feature = "websocket")]
                    {
                        self.completed = true;
                    }
                }
                _ => break,
            }
        }
        if consumed != 0 {
            self.buffered = self.buffered.split_off(consumed);
            self.budget.release(consumed);
        }
        output
    }

    #[cfg(feature = "websocket")]
    pub(crate) fn started_forwarding(&self) -> bool {
        self.completed || self.stream
    }

    pub(crate) fn take(&mut self) -> Vec<u8> {
        let data = mem::take(&mut self.buffered);
        self.budget.release(data.len());
        data
    }
}

impl Drop for Packets {
    fn drop(&mut self) {
        self.budget.release(self.buffered.len());
    }
}

fn chunks(data: &[u8]) -> impl Iterator<Item = Vec<u8>> {
    data.chunks(COPY_BUFFER_SIZE).map(<[u8]>::to_vec)
}

fn packet_len(transport: Transport, bytes: &[u8]) -> Option<usize> {
    let (header, payload) = match transport {
        Transport::Abridged => {
            let first = *bytes.first()?;
            if first & 0x7f == 0x7f {
                let header: [u8; 4] = bytes.get(..4)?.try_into().ok()?;
                let words = u32::from_le_bytes([header[1], header[2], header[3], 0]);
                (4, words as usize * 4)
            } else {
                (1, (first & 0x7f) as usize * 4)
            }
        }
        Transport::Intermediate | Transport::PaddedIntermediate => {
            let header: [u8; 4] = bytes.get(..4)?.try_into().ok()?;
            (4, (u32::from_le_bytes(header) & 0x7fff_ffff) as usize)
        }
    };
    let total = header + payload;
    Some(if payload != 0 && total <= MAX_PACKET {
        total
    } else {
        0
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn splits_fragmented_and_coalesced_intermediate_with_quick_ack() {
        let budget = Arc::new(BufferBudget::default());
        let mut splitter = Packets::new(Transport::PaddedIntermediate, budget.clone());
        assert!(splitter.push(&[3, 0]).is_empty());
        assert_eq!(budget.0.load(Relaxed), 2);
        let chunks = splitter.push(&[0, 0x80, 1, 2, 3, 2, 0, 0, 0, 4, 5]);
        assert_eq!(
            chunks,
            [vec![3, 0, 0, 0x80, 1, 2, 3], vec![2, 0, 0, 0, 4, 5]]
        );
        assert_eq!(budget.0.load(Relaxed), 0);
    }

    #[test]
    fn abridged_oversized_input_streams_and_never_reserves_the_declared_length() {
        let budget = Arc::new(BufferBudget::default());
        let mut splitter = Packets::new(Transport::Abridged, budget.clone());
        assert!(splitter.push(&[0xff]).is_empty());
        assert_eq!(splitter.push(&[0, 0, 255, 7]), [vec![0xff, 0, 0, 255, 7]]);
        assert_eq!(splitter.push(&[3, 4]), [vec![3, 4]]);
        assert_eq!(budget.0.load(Relaxed), 0);
    }

    #[test]
    fn cancelled_session_releases_retained_data() {
        let budget = Arc::new(BufferBudget::default());
        let mut splitter = Packets::new(Transport::Intermediate, budget.clone());
        assert!(splitter.push(&[8, 0, 0, 0, 1]).is_empty());
        assert_eq!(budget.0.load(Relaxed), 5);
        drop(splitter);
        assert_eq!(budget.0.load(Relaxed), 0);
    }
}
