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
            let (delay, shared) = self.delay_and_charge(&mut state, bytes, None)?;
            if delay == Some(0.0) {
                return Ok(());
            }
            (Ticket::join(self, &mut state, shared)?, delay)
        };
        loop {
            // A device's first waiter may wait for its own refill independently.
            // notify_one retains a permit if its predecessor has already left.
            match delay {
                Some(seconds) => sleep(Duration::from_secs_f64(seconds)).await,
                None => ticket.ready.notified().await,
            }
            let mut state = self.budget.state.lock().map_err(|_| quota_denied())?;
            let (next, shared) = self.delay_and_charge(&mut state, bytes, Some(&ticket))?;
            if next == Some(0.0) {
                return Ok(());
            }
            if shared {
                state
                    .waiters
                    .iter_mut()
                    .find(|entry| Arc::ptr_eq(&entry.ready, &ticket.ready))
                    .ok_or_else(quota_denied)?
                    .shared = true;
            }
            delay = next;
        }
    }

    fn delay_and_charge(
        &self,
        state: &mut BudgetState,
        bytes: usize,
        ticket: Option<&Ticket<'_>>,
    ) -> io::Result<(Option<f64>, bool)> {
        for older in &state.waiters {
            if ticket.is_some_and(|own| Arc::ptr_eq(&own.ready, &older.ready)) {
                break;
            }
            if older.device == self.device || older.shared {
                return Ok((None, false));
            }
        }
        let device = state
            .devices
            .get_mut(&self.device)
            .ok_or_else(quota_denied)?;
        let shared = &mut state.shared;
        let now = Instant::now();
        let amount = bytes as f64;
        device.bytes.refill(now);
        shared.refill(now);
        let personal_delay = device.bytes.delay_for(amount);
        let shared_delay = shared.delay_for(amount);
        let delay = personal_delay.max(shared_delay);
        if delay <= 0.0 {
            device.bytes.tokens -= amount;
            shared.tokens -= amount;
        }
        // Once the shared budget is the bottleneck, preserve this waiter's
        // place across devices so smaller packets cannot starve the upload.
        Ok((Some(delay), delay > 0.0 && shared_delay >= personal_delay))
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
    waiters: VecDeque<Waiter>,
}

struct Waiter {
    device: [u8; 32],
    shared: bool,
    ready: Arc<Notify>,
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
    fn join(
        connection: &'a RegisteredConnection,
        state: &mut BudgetState,
        shared: bool,
    ) -> io::Result<Self> {
        let budget = &connection.budget;
        if state.waiters.len() >= 2 * budget.limits.connections {
            return Err(quota_denied());
        }
        let ready = Arc::new(Notify::new());
        state.waiters.push_back(Waiter {
            device: connection.device,
            shared,
            ready: Arc::clone(&ready),
        });
        Ok(Self { budget, ready })
    }
}

impl Drop for Ticket<'_> {
    fn drop(&mut self) {
        // Success and cancellation both leave through here, including when
        // the next task is cancelled between notification and resumption.
        let successors = {
            let Ok(mut state) = self.budget.state.lock() else {
                return;
            };
            let Some(index) = state
                .waiters
                .iter()
                .position(|item| Arc::ptr_eq(&item.ready, &self.ready))
            else {
                return;
            };
            let removed = state.waiters.remove(index).expect("matched waiter");
            let mut eligible = Vec::new();
            let mut devices = std::collections::HashSet::new();
            for entry in &state.waiters {
                if (removed.shared || entry.device == removed.device)
                    && devices.insert(entry.device)
                {
                    eligible.push(Arc::clone(&entry.ready));
                }
                if entry.shared {
                    break;
                }
            }
            eligible
        };
        for ready in successors {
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
    async fn personal_refill_does_not_block_another_devices_chat() {
        let budget = RegisteredBudget::new(RegisteredLimits::default()).unwrap();
        let first = budget.acquire([1; 32], 32).unwrap();
        let second = budget.acquire([2; 32], 32).unwrap();
        first.charge(REGISTERED_FRAME_LIMIT).await.unwrap();
        let start = Instant::now();
        // The first device needs a refill, but the shared bucket and second
        // device have enough credit already. The second can proceed now.
        let (head, next) = tokio::join!(
            biased;
            async {
                first.charge(REGISTERED_FRAME_LIMIT).await.unwrap();
                Instant::now()
            },
            async {
                second.charge_message(1).await.unwrap();
                Instant::now()
            },
        );
        assert!(head > start);
        assert_eq!(next, start);
        assert!(budget.state.lock().unwrap().waiters.is_empty());
    }

    #[tokio::test(start_paused = true)]
    async fn cancelling_a_notified_head_passes_its_turn_without_spending_credit() {
        let budget = RegisteredBudget::new(RegisteredLimits::default()).unwrap();
        let first = budget.acquire([1; 32], 32).unwrap();
        let second = budget.acquire([2; 32], 32).unwrap();
        first.charge(REGISTERED_FRAME_LIMIT).await.unwrap();
        budget.state.lock().unwrap().shared = Bucket::new(MIN_RATE, Instant::now());
        budget.state.lock().unwrap().shared.tokens = MIN_MESSAGE_COST as f64;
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
        assert_eq!(state.shared.tokens, 0.0);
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
