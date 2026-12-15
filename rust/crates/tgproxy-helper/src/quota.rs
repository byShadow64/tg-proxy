use std::{
    collections::{HashMap, VecDeque},
    io,
    sync::{Arc, Mutex},
    time::Duration,
};

use tokio::{
    sync::Notify,
    time::{Instant, sleep},
};

use crate::{frame::REGISTERED_FRAME_LIMIT, registered::LeaseRejection};

const MAX_DEVICES: usize = 256;
pub(crate) const MIN_MESSAGE_COST: usize = 4 * 1024;
const MIN_RATE: usize = 64 * 1024;
const MAX_RATE: usize = 256 * 1024 * 1024;

#[derive(Clone, Copy)]
pub struct RegisteredLimits {
    pub device_bytes_per_second: usize,
    pub shared_bytes_per_second: usize,
    pub connections: usize,
}

impl Default for RegisteredLimits {
    fn default() -> Self {
        Self {
            device_bytes_per_second: 4 * 1024 * 1024,
            shared_bytes_per_second: 16 * 1024 * 1024,
            connections: 32,
        }
    }
}

pub(crate) struct RegisteredBudget {
    limits: RegisteredLimits,
    state: Mutex<BudgetState>,
}

impl RegisteredBudget {
    pub(crate) fn new(limits: RegisteredLimits) -> io::Result<Arc<Self>> {
        if !(MIN_RATE..=MAX_RATE).contains(&limits.device_bytes_per_second)
            || !(limits.device_bytes_per_second..=MAX_RATE)
                .contains(&limits.shared_bytes_per_second)
            || !(1..=MAX_DEVICES).contains(&limits.connections)
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Invalid Helper lease quotas",
            ));
        }
        Ok(Arc::new(Self {
            limits,
            state: Mutex::new(BudgetState {
                total: 0,
                devices: HashMap::new(),
                shared: Bucket::new(limits.shared_bytes_per_second, Instant::now()),
                waiters: VecDeque::new(),
            }),
        }))
    }

    pub(crate) fn acquire(
        self: &Arc<Self>,
        device: [u8; 32],
        signed_per_device: u8,
    ) -> Result<RegisteredConnection, LeaseRejection> {
        let mut state = self.state.lock().map_err(|_| LeaseRejection::Denied)?;
        let now = Instant::now();
        state
            .devices
            .retain(|_, entry| entry.closed_until.is_none_or(|expires| expires > now));
        let count = state.devices.get(&device).map_or(0, |entry| entry.active);
        let per_device = usize::from(signed_per_device).min((self.limits.connections / 2).max(1));
        if state.total >= self.limits.connections
            || count >= per_device
            || !state.devices.contains_key(&device) && state.devices.len() >= MAX_DEVICES
        {
            return Err(LeaseRejection::Busy);
        }
        let entry = state.devices.entry(device).or_insert_with(|| DeviceBudget {
            active: 0,
            closed_until: None,
            bytes: Bucket::new(self.limits.device_bytes_per_second, now),
        });
        entry.active += 1;
        entry.closed_until = None;
        state.total += 1;
        Ok(RegisteredConnection {
            budget: Arc::clone(self),
            device,
        })
    }
}

pub(crate) struct RegisteredConnection {
    budget: Arc<RegisteredBudget>,
    device: [u8; 32],
}

impl RegisteredConnection {
    /// Upload is charged as a single WebSocket message. Even tiny messages
    /// consume the minimum budget, to account for framing work.
    pub(crate) async fn charge_message(&self, bytes: usize) -> io::Result<()> {
        self.charge(bytes.max(MIN_MESSAGE_COST)).await
    }

    pub(crate) async fn charge(&self, bytes: usize) -> io::Result<()> {
        if bytes > REGISTERED_FRAME_LIMIT {
            return Err(quota_denied());
        }
        if bytes == 0 {
            return Ok(());
        }
        let (ticket, mut delay) = {
            let mut state = self.budget.state.lock().map_err(|_| quota_denied())?;
            // Only an empty queue permits the allocation-free fast path.
            let delay = if state.waiters.is_empty() {
                let seconds = self.delay_and_charge(&mut state, bytes)?;
                if seconds <= 0.0 {
                    return Ok(());
                }
                Some(seconds)
            } else {
                None
            };
            (Ticket::join(&self.budget, &mut state)?, delay)
        };
        loop {
            // Only the head runs a refill timer. notify_one stores a permit
            // even if the previous head left before we reached this await.
            match delay {
                Some(seconds) => sleep(Duration::from_secs_f64(seconds)).await,
                None => ticket.ready.notified().await,
            }
            let mut state = self.budget.state.lock().map_err(|_| quota_denied())?;
            debug_assert!(
                state
                    .waiters
                    .front()
                    .is_some_and(|head| Arc::ptr_eq(head, &ticket.ready))
            );
            let seconds = self.delay_and_charge(&mut state, bytes)?;
            if seconds <= 0.0 {
                return Ok(());
            }
            delay = Some(seconds);
        }
    }

    fn delay_and_charge(&self, state: &mut BudgetState, bytes: usize) -> io::Result<f64> {
        let device = state
            .devices
            .get_mut(&self.device)
            .ok_or_else(quota_denied)?;
        let shared = &mut state.shared;
        let now = Instant::now();
        let amount = bytes as f64;
        device.bytes.refill(now);
        shared.refill(now);
        let delay = device.bytes.delay_for(amount).max(shared.delay_for(amount));
        if delay <= 0.0 {
            device.bytes.tokens -= amount;
            shared.tokens -= amount;
        }
        Ok(delay)
    }
}

impl Drop for RegisteredConnection {
    fn drop(&mut self) {
        if let Ok(mut state) = self.budget.state.lock()
            && let Some(device) = state.devices.get_mut(&self.device)
        {
            device.active -= 1;
            if device.active == 0 {
                // Reconnecting with another lease must not reset this key's budget.
                device.closed_until = Some(
                    Instant::now()
                        + Duration::from_secs_f64(device.bytes.burst / device.bytes.rate),
                );
            }
            state.total -= 1;
        }
    }
}

struct BudgetState {
    total: usize,
    devices: HashMap<[u8; 32], DeviceBudget>,
    shared: Bucket,
    waiters: VecDeque<Arc<Notify>>,
}

struct DeviceBudget {
    active: usize,
    closed_until: Option<Instant>,
    bytes: Bucket,
}

struct Bucket {
    rate: f64,
    burst: f64,
    tokens: f64,
    updated: Instant,
}

impl Bucket {
    fn new(rate: usize, now: Instant) -> Self {
        let rate = rate as f64;
        let burst = (REGISTERED_FRAME_LIMIT as f64).max(rate / 4.0);
        Self {
            rate,
            burst,
            tokens: burst,
            updated: now,
        }
    }

    fn refill(&mut self, now: Instant) {
        self.tokens =
            (self.tokens + (now - self.updated).as_secs_f64() * self.rate).min(self.burst);
        self.updated = now;
    }

    fn delay_for(&self, bytes: f64) -> f64 {
        (bytes - self.tokens).max(0.0) / self.rate
    }
}

struct Ticket<'a> {
    budget: &'a RegisteredBudget,
    ready: Arc<Notify>,
}

impl<'a> Ticket<'a> {
    fn join(budget: &'a RegisteredBudget, state: &mut BudgetState) -> io::Result<Self> {
        if state.waiters.len() >= 2 * budget.limits.connections {
            return Err(quota_denied());
        }
        let ready = Arc::new(Notify::new());
        state.waiters.push_back(Arc::clone(&ready));
        Ok(Self { budget, ready })
    }
}

impl Drop for Ticket<'_> {
    fn drop(&mut self) {
        // Success and cancellation both leave through here, including when
        // the next task is cancelled between notification and resumption.
        let successor = {
            let Ok(mut state) = self.budget.state.lock() else {
                return;
            };
            let Some(index) = state
                .waiters
                .iter()
                .position(|item| Arc::ptr_eq(item, &self.ready))
            else {
                return;
            };
            state.waiters.remove(index);
            if index != 0 {
                return;
            }
            state.waiters.front().cloned()
        };
        if let Some(ready) = successor {
            ready.notify_one();
        }
    }
}

pub(crate) fn quota_denied() -> io::Error {
    io::Error::new(
        io::ErrorKind::PermissionDenied,
        "Helper lease quota unavailable",
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::time::timeout;

    #[test]
    fn preserves_room_for_other_devices_and_recovers_on_drop() {
        let budget = RegisteredBudget::new(RegisteredLimits {
            connections: 4,
            ..RegisteredLimits::default()
        })
        .unwrap();
        let first = budget.acquire([1; 32], 32).unwrap();
        let second = budget.acquire([1; 32], 32).unwrap();
        assert!(budget.acquire([1; 32], 32).is_err());
        let third = budget.acquire([2; 32], 1).unwrap();
        assert!(budget.acquire([2; 32], 1).is_err());
        let fourth = budget.acquire([3; 32], 32).unwrap();
        assert!(budget.acquire([4; 32], 32).is_err());
        drop(first);
        assert!(budget.acquire([4; 32], 1).is_ok());
        drop((second, third, fourth));
        assert_eq!(budget.state.lock().unwrap().total, 0);
    }

    #[tokio::test(start_paused = true)]
    async fn cancellation_releases_fifo_waiter_and_reconnect_cannot_reset_global_budget() {
        let budget = RegisteredBudget::new(RegisteredLimits {
            device_bytes_per_second: MIN_RATE,
            shared_bytes_per_second: MIN_RATE,
            connections: 4,
        })
        .unwrap();
        let first = budget.acquire([1; 32], 32).unwrap();
        first.charge(REGISTERED_FRAME_LIMIT).await.unwrap();
        let different = budget.acquire([2; 32], 32).unwrap();
        let result = timeout(Duration::from_millis(10), different.charge_message(1)).await;
        assert!(result.is_err());
        assert!(budget.state.lock().unwrap().waiters.is_empty());
        drop(first);
        let reconnected = budget.acquire([1; 32], 32).unwrap();
        let result = timeout(Duration::from_millis(10), reconnected.charge_message(1)).await;
        assert!(result.is_err());
        timeout(Duration::from_secs(1), reconnected.charge_message(1))
            .await
            .unwrap()
            .unwrap();
        let state = budget.state.lock().unwrap();
        assert!(state.waiters.is_empty());
        assert!(state.devices[&[1; 32]].bytes.tokens < REGISTERED_FRAME_LIMIT as f64 / 2.0);
    }

    #[tokio::test(start_paused = true)]
    async fn successful_head_hands_off_without_an_extra_timer_tick() {
        let budget = RegisteredBudget::new(RegisteredLimits::default()).unwrap();
        let first = budget.acquire([1; 32], 32).unwrap();
        let second = budget.acquire([2; 32], 32).unwrap();
        first.charge(REGISTERED_FRAME_LIMIT).await.unwrap();
        let start = Instant::now();
        // The first device needs a refill, but the shared bucket and second
        // device have enough credit already. The second must still wait.
        let (head, next) = tokio::join!(
            biased;
            async {
                first.charge(64 * 1024).await.unwrap();
                Instant::now()
            },
            async {
                second.charge_message(1).await.unwrap();
                Instant::now()
            },
        );
        assert!(head > start);
        assert_eq!(next, head);
        assert!(budget.state.lock().unwrap().waiters.is_empty());
    }

    #[tokio::test(start_paused = true)]
    async fn cancelling_a_notified_head_passes_its_turn_without_spending_credit() {
        let budget = RegisteredBudget::new(RegisteredLimits::default()).unwrap();
        let first = budget.acquire([1; 32], 32).unwrap();
        let second = budget.acquire([2; 32], 32).unwrap();
        first.charge(REGISTERED_FRAME_LIMIT).await.unwrap();
        let start = Instant::now();
        let mut head = Box::pin(first.charge(REGISTERED_FRAME_LIMIT));
        let mut middle = Box::pin(second.charge_message(1));
        let mut next = Box::pin(second.charge_message(1));
        // Poll in FIFO order without advancing virtual time.
        tokio::select! {
            biased;
            _ = &mut head => panic!("empty device budget"),
            _ = &mut middle => panic!("skipped the head"),
            _ = &mut next => panic!("skipped two waiters"),
            () = std::future::ready(()) => {}
        }
        assert_eq!(budget.state.lock().unwrap().waiters.len(), 3);
        drop(head);
        drop(middle);
        timeout(Duration::from_millis(1), next)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(start, Instant::now());
        let state = budget.state.lock().unwrap();
        assert!(state.waiters.is_empty());
        assert_eq!(state.devices[&[1; 32]].bytes.tokens, 0.0);
        assert_eq!(
            state.devices[&[2; 32]].bytes.tokens,
            (REGISTERED_FRAME_LIMIT - MIN_MESSAGE_COST) as f64
        );
        assert_eq!(
            state.shared.tokens,
            state.shared.burst - (REGISTERED_FRAME_LIMIT + MIN_MESSAGE_COST) as f64
        );
    }

    #[tokio::test(start_paused = true)]
    async fn a_bounded_large_upload_is_not_starved_by_later_small_messages() {
        let budget = RegisteredBudget::new(RegisteredLimits {
            device_bytes_per_second: MIN_RATE,
            shared_bytes_per_second: MIN_RATE,
            connections: 4,
        })
        .unwrap();
        let upload = budget.acquire([1; 32], 32).unwrap();
        let download = budget.acquire([2; 32], 32).unwrap();
        upload.charge(REGISTERED_FRAME_LIMIT).await.unwrap();
        let (whole, small) = tokio::join!(
            async {
                upload.charge(16 * 1024).await.unwrap();
                Instant::now()
            },
            async {
                sleep(Duration::from_millis(5)).await;
                download.charge_message(1).await.unwrap();
                Instant::now()
            },
        );
        assert!(whole < small);
    }
}
