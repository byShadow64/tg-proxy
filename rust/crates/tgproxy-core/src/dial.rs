use std::collections::HashMap;
use std::io;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use tokio::sync::{OwnedSemaphorePermit, Semaphore};
use tokio::time::{Instant, timeout_at};

// Only catalog addresses reach this map. Probe an unknown address once, then
// allow a bounded burst of independent handshakes for concurrent downloads.
const READY_SLOTS: usize = 4;

#[derive(Default)]
pub(crate) struct Dialer(Mutex<HashMap<SocketAddr, Arc<Mutex<EndpointState>>>>);

struct EndpointState {
    slots: Arc<Semaphore>,
    successes: u64,
    failed: u8,
    retry_at: Option<Instant>,
}

impl Default for EndpointState {
    fn default() -> Self {
        Self {
            slots: Arc::new(Semaphore::new(1)),
            successes: 0,
            failed: 0,
            retry_at: None,
        }
    }
}

struct Attempt {
    endpoint: Arc<Mutex<EndpointState>>,
    permit: OwnedSemaphorePermit,
    successes: u64,
}

impl Dialer {
    pub(crate) async fn connect<T>(
        &self,
        address: SocketAddr,
        budget: Duration,
        open: impl Future<Output = io::Result<T>>,
    ) -> Option<T> {
        let deadline = Instant::now() + budget;
        let attempt = timeout_at(deadline, self.begin(address)).await.ok()??;
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return None;
        }
        // A slow first probe can consume most of a queued client's budget.
        // Keep the shared deadline, but don't penalize the endpoint for a
        // timeout dominated by local waiting. Explicit dial errors still count.
        match timeout_at(deadline, open).await {
            Ok(result) => {
                attempt.record(result.is_ok());
                result.ok()
            }
            Err(_) => {
                if remaining >= budget / 2 {
                    attempt.record(false);
                }
                None
            }
        }
    }

    pub(crate) fn reset(&self) {
        for (_, endpoint) in self.0.lock().expect("dial state").drain() {
            endpoint.lock().expect("endpoint state").slots.close();
        }
    }

    async fn begin(&self, address: SocketAddr) -> Option<Attempt> {
        let endpoint = self
            .0
            .lock()
            .expect("dial state")
            .entry(address)
            .or_default()
            .clone();
        let slots = {
            let mut state = endpoint.lock().expect("endpoint state");
            if state.slots.is_closed() {
                return None;
            }
            if let Some(retry_at) = state.retry_at {
                if Instant::now() < retry_at {
                    return None;
                }
                // Queue a single recovery probe. Earlier attempts cannot
                // update this generation, even if they finish unusually late.
                state.slots.close();
                *state = EndpointState {
                    failed: state.failed,
                    ..Default::default()
                };
            }
            Arc::clone(&state.slots)
        };
        let permit = slots.acquire_owned().await.ok()?;
        let successes = {
            let state = endpoint.lock().expect("endpoint state");
            if state.retry_at.is_some() || permit.semaphore().is_closed() {
                return None;
            }
            state.successes
        };
        Some(Attempt {
            endpoint,
            permit,
            successes,
        })
    }
}

impl Attempt {
    fn record(self, success: bool) {
        let mut entry = self.endpoint.lock().expect("endpoint state");
        if self.permit.semaphore().is_closed() {
            return;
        }
        if success {
            if entry.successes == 0 {
                entry.slots.add_permits(READY_SLOTS - 1);
            }
            entry.successes = entry.successes.saturating_add(1);
            entry.failed = 0;
            entry.retry_at = None;
        } else if entry.successes == self.successes && entry.retry_at.is_none() {
            // Count a burst of concurrent failures once. A successful
            // overlapping handshake is stronger evidence than a late error.
            entry.failed = entry.failed.saturating_add(1);
            let delay = 30 << (entry.failed - 1).min(2);
            entry.retry_at = Some(Instant::now() + Duration::from_secs(delay));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::time::{advance, timeout};

    #[tokio::test(start_paused = true)]
    async fn a_long_local_queue_cannot_turn_a_short_timeout_into_host_backoff() {
        let address = "127.0.0.1:4333".parse().unwrap();
        let budget = Duration::from_secs(10);
        for refused in [false, true] {
            let dialer = Dialer::default();
            let first = dialer.begin(address).await.unwrap();
            let start = Instant::now();
            let second = dialer.connect(address, budget, async {
                if refused {
                    return Err(io::ErrorKind::ConnectionRefused.into());
                }
                std::future::pending::<io::Result<()>>().await
            });
            let release = async {
                tokio::time::sleep(budget - Duration::from_millis(50)).await;
                first.record(true);
            };
            let (result, ()) = tokio::join!(second, release);
            assert!(result.is_none());
            assert!(start.elapsed() <= budget);
            assert_eq!(dialer.begin(address).await.is_some(), !refused);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn a_stalled_tcp_dial_with_the_full_budget_still_backs_off() {
        let dialer = Dialer::default();
        let address = "127.0.0.1:4333".parse().unwrap();
        let budget = Duration::from_secs(10);
        let start = Instant::now();
        let stalled = std::future::pending::<io::Result<()>>();
        assert!(dialer.connect(address, budget, stalled).await.is_none());
        assert_eq!(start.elapsed(), budget);
        assert!(dialer.begin(address).await.is_none());
        advance(Duration::from_secs(30)).await;
        assert!(dialer.begin(address).await.is_some());
    }

    #[tokio::test(start_paused = true)]
    async fn serializes_dials_until_success_or_backoff_expires() {
        let dialer = Dialer::default();
        let address = "127.0.0.1:4333".parse().unwrap();
        let attempt = dialer.begin(address).await.unwrap();
        assert!(
            timeout(Duration::from_secs(1), dialer.begin(address))
                .await
                .is_err()
        );
        drop(attempt);
        for delay in [30, 60, 120, 120] {
            dialer.begin(address).await.unwrap().record(false);
            advance(Duration::from_secs(delay - 1)).await;
            assert!(dialer.begin(address).await.is_none());
            advance(Duration::from_secs(1)).await;
        }
        dialer.begin(address).await.unwrap().record(true);
        assert!(dialer.begin(address).await.is_some());
    }

    #[tokio::test(start_paused = true)]
    async fn network_reset_cancels_waiters_and_forgets_the_old_probe() {
        let address = "127.0.0.1:4333".parse().unwrap();
        let dialer = Dialer::default();
        let first = dialer.begin(address).await.unwrap();
        let mut queued = std::pin::pin!(dialer.begin(address));
        assert!(timeout(Duration::from_secs(1), &mut queued).await.is_err());
        dialer.reset();
        assert!(
            timeout(Duration::from_secs(1), queued)
                .await
                .unwrap()
                .is_none()
        );
        let probe = dialer.begin(address).await.unwrap();
        first.record(true);
        assert!(
            timeout(Duration::from_secs(1), dialer.begin(address))
                .await
                .is_err()
        );
        probe.record(true);
        assert!(dialer.begin(address).await.is_some());
    }

    #[tokio::test(start_paused = true)]
    async fn queued_client_uses_its_own_dial_only_after_success() {
        let address = "127.0.0.1:4333".parse().unwrap();
        for success in [true, false] {
            let dialer = Dialer::default();
            let first = dialer.begin(address).await.unwrap();
            let next = dialer.begin(address);
            let release = async {
                tokio::task::yield_now().await;
                first.record(success);
            };
            let (second, ()) = tokio::join!(next, release);
            assert_eq!(second.is_some(), success);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn concurrent_downloads_are_bounded_and_cancelled_slots_are_returned() {
        let address = "127.0.0.1:4333".parse().unwrap();
        let dialer = Dialer::default();
        let mut jobs = tokio::task::JoinSet::new();
        let start = Instant::now();
        let dialer = Arc::new(dialer);
        for _ in 0..=READY_SLOTS * 2 {
            let dialer = Arc::clone(&dialer);
            jobs.spawn(async move {
                let attempt = dialer.begin(address).await.unwrap();
                tokio::time::sleep(Duration::from_millis(100)).await;
                attempt.record(true);
            });
        }
        while let Some(done) = jobs.join_next().await {
            done.unwrap();
        }
        assert_eq!(start.elapsed(), Duration::from_millis(300));

        let mut active = Vec::new();
        for _ in 0..READY_SLOTS {
            active.push(dialer.begin(address).await.unwrap());
        }
        assert!(
            timeout(Duration::from_secs(1), dialer.begin(address))
                .await
                .is_err()
        );
        drop(active.pop());
        assert!(dialer.begin(address).await.is_some());
    }

    #[tokio::test(start_paused = true)]
    async fn concurrent_results_do_not_multiply_backoff_or_hide_success() {
        let address = "127.0.0.1:4333".parse().unwrap();
        let dialer = Dialer::default();
        dialer.begin(address).await.unwrap().record(true);
        for first_succeeds in [true, false] {
            let first = dialer.begin(address).await.unwrap();
            let second = dialer.begin(address).await.unwrap();
            first.record(first_succeeds);
            second.record(!first_succeeds);
            assert!(dialer.begin(address).await.is_some());
        }
        let late = dialer.begin(address).await.unwrap();
        let first = dialer.begin(address).await.unwrap();
        let second = dialer.begin(address).await.unwrap();
        first.record(false);
        second.record(false);
        advance(Duration::from_secs(29)).await;
        assert!(dialer.begin(address).await.is_none());
        advance(Duration::from_secs(1)).await;
        let probe = dialer.begin(address).await.unwrap();
        late.record(true);
        assert!(
            timeout(Duration::from_secs(1), dialer.begin(address))
                .await
                .is_err()
        );
        probe.record(false);
        advance(Duration::from_secs(59)).await;
        assert!(dialer.begin(address).await.is_none());
        dialer.reset();
        dialer.begin(address).await.unwrap().record(true);
    }
}
