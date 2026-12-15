use std::{
    collections::{HashMap, VecDeque},
    io,
    sync::{Arc, Mutex},
    time::Duration,
};

use tokio::time::{Instant, sleep};

use crate::{frame::REGISTERED_FRAME_LIMIT, registered::LeaseRejection};

const MAX_DEVICES: usize = 256;
pub(crate) const MIN_MESSAGE_COST: usize = 4 * 1024;
const MIN_RATE: usize = 64 * 1024;
const MAX_RATE: usize = 256 * 1024 * 1024;
const MAX_WAIT: f64 = 0.1;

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
                next: 0,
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
        let ticket = Ticket::join(&self.budget)?;
        loop {
            let delay = self.delay_and_charge(ticket.id, bytes)?;
            if delay <= 0.0 {
                return Ok(());
            }
            sleep(Duration::from_secs_f64(delay.min(MAX_WAIT))).await;
        }
    }

    fn delay_and_charge(&self, ticket: u64, bytes: usize) -> io::Result<f64> {
        let mut state = self.budget.state.lock().map_err(|_| quota_denied())?;
        let BudgetState {
            devices,
            shared,
            waiters,
            ..
        } = &mut *state;
        if waiters.front() != Some(&ticket) {
            return Ok(MAX_WAIT);
        }
        let device = devices.get_mut(&self.device).ok_or_else(quota_denied)?;
        let now = Instant::now();
        let amount = bytes as f64;
        device.bytes.refill(now);
        shared.refill(now);
        let delay = device.bytes.delay_for(amount).max(shared.delay_for(amount));
        if delay <= 0.0 {
            device.bytes.tokens -= amount;
            shared.tokens -= amount;
            waiters.pop_front();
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
    waiters: VecDeque<u64>,
    next: u64,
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
    id: u64,
}

impl<'a> Ticket<'a> {
    fn join(budget: &'a RegisteredBudget) -> io::Result<Self> {
        let mut state = budget.state.lock().map_err(|_| quota_denied())?;
        if state.waiters.len() >= 2 * budget.limits.connections {
            return Err(quota_denied());
        }
        state.next = state.next.wrapping_add(1);
        let id = state.next;
        state.waiters.push_back(id);
        Ok(Self { budget, id })
    }
}

impl Drop for Ticket<'_> {
    fn drop(&mut self) {
        if let Ok(mut state) = self.budget.state.lock() {
            state.waiters.retain(|&ticket| ticket != self.id);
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
