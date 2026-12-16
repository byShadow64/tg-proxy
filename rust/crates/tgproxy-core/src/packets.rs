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

    // Grow from bytes actually received, never the length in a packet header.
    // Charge spare space too, but don't force a switch to streaming if only
    // the exact amount (without spare capacity) fits the shared budget.
    fn reserve_fragment(&mut self, len: usize) -> bool {
        let capacity = self.buffered.capacity();
        let required = self.buffered.len() + len;
        if required <= capacity {
            return true;
        }
        let exact = required - capacity;
        // A known boundary can only reduce spare space. Until a complete
        // header arrives, request just the bytes in the current read.
        let boundary = packet_len(self.transport, &self.buffered).unwrap_or_default();
        let step = capacity.min(COPY_BUFFER_SIZE);
        let preferred = step.min(boundary.saturating_sub(capacity)).max(exact);
        let growth = if self.budget.reserve(preferred) {
            preferred
        } else if preferred > exact && self.budget.reserve(exact) {
            exact
        } else {
            return false;
        };
        let additional = capacity + growth - self.buffered.len();
        if self.buffered.try_reserve_exact(additional).is_err() {
            self.budget.release(growth);
            return false;
        }
        true
    }

    pub(crate) fn push(&mut self, data: &[u8]) -> Vec<Vec<u8>> {
        if self.stream || data.len() > COPY_BUFFER_SIZE || !self.reserve_fragment(data.len()) {
            self.stream = true;
            let previous = self.take();
            return chunks(&previous).chain(chunks(data)).collect();
        }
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
                    #[cfg(feature = "websocket")]
                    {
                        self.completed = true;
                    }
                    if consumed == 0 && packet_len == tail.len() {
                        return vec![self.take()];
                    }
                    output.push(tail[..packet_len].to_vec());
                    consumed += packet_len;
                }
                _ => break,
            }
        }
        if consumed != 0 {
            let capacity = self.buffered.capacity();
            self.buffered = self.buffered.split_off(consumed);
            self.budget.release(capacity - self.buffered.capacity());
        }
        output
    }

    #[cfg(feature = "websocket")]
    pub(crate) fn started_forwarding(&self) -> bool {
        self.completed || self.stream
    }

    pub(crate) fn take(&mut self) -> Vec<u8> {
        let data = mem::take(&mut self.buffered);
        self.budget.release(data.capacity());
        data
    }
}

impl Drop for Packets {
    fn drop(&mut self) {
        self.budget.release(self.buffered.capacity());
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
    fn fragmented_upload_grows_in_steps_and_hands_off_the_original_buffer() {
        let budget = Arc::new(BufferBudget::default());
        let mut splitter = Packets::new(Transport::Intermediate, budget.clone());
        let mut packet = vec![7; 128 * 1024];
        let size = (packet.len() - 4) as u32;
        packet[..4].copy_from_slice(&size.to_le_bytes());
        let (prefix, last) = packet.split_at(packet.len() - 1);
        let mut growths = 0;
        for data in prefix.chunks(256) {
            let before = splitter.buffered.capacity();
            assert!(splitter.push(data).is_empty());
            let capacity = splitter.buffered.capacity();
            growths += usize::from(capacity > before);
            assert_eq!(budget.0.load(Relaxed), capacity);
            assert!(capacity - splitter.buffered.len() <= COPY_BUFFER_SIZE);
        }
        assert!(growths <= 16, "{growths} buffer expansions");
        let allocation = splitter.buffered.as_ptr();
        let output = splitter.push(last);
        assert_eq!(output, [packet]);
        assert_eq!(output[0].as_ptr(), allocation);
        assert_eq!(budget.0.load(Relaxed), 0);
    }

    #[test]
    fn tight_budget_allows_exact_growth_then_streams_without_losing_bytes() {
        let budget = Arc::new(BufferBudget(AtomicUsize::default(), 15));
        let mut first = Packets::new(Transport::Intermediate, budget.clone());
        let mut second = Packets::new(Transport::Intermediate, budget.clone());
        assert!(first.push(&[8, 0, 0, 0, 1]).is_empty());
        assert!(first.push(&[2]).is_empty());
        assert_eq!(budget.0.load(Relaxed), 10);
        assert!(second.push(&[8, 0, 0, 0]).is_empty());
        assert!(second.push(&[3]).is_empty());
        assert_eq!(budget.0.load(Relaxed), 15);
        assert_eq!(second.push(&[4]).concat(), [8, 0, 0, 0, 3, 4]);
        assert_eq!(budget.0.load(Relaxed), 10);
        drop(first);
        assert_eq!(budget.0.load(Relaxed), 0);
    }

    #[test]
    fn declared_size_caps_growth_but_cannot_trigger_an_allocation() {
        let budget = Arc::new(BufferBudget::default());
        let mut splitter = Packets::new(Transport::Intermediate, budget.clone());
        assert!(splitter.push(&[7, 0, 0, 0]).is_empty());
        assert_eq!(budget.0.load(Relaxed), 4);
        assert!(splitter.push(&[1, 2, 3, 4]).is_empty());
        assert!(splitter.push(&[5]).is_empty());
        assert_eq!(budget.0.load(Relaxed), 11);
        let packet = splitter.push(&[6, 7]);
        assert_eq!(packet[0].capacity(), packet[0].len());
        assert_eq!(budget.0.load(Relaxed), 0);
    }

    #[test]
    fn coalesced_tail_charges_only_the_remaining_bytes() {
        let budget = Arc::new(BufferBudget::default());
        let mut splitter = Packets::new(Transport::Intermediate, budget.clone());
        assert!(splitter.push(&[1, 0, 0, 0]).is_empty());
        assert_eq!(splitter.push(&[9, 8, 0]), [vec![1, 0, 0, 0, 9]]);
        assert_eq!(budget.0.load(Relaxed), 2);
        assert_eq!(splitter.take(), [8, 0]);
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
