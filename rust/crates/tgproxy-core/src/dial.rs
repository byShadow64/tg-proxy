use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use tokio::sync::{Mutex as AsyncMutex, OwnedMutexGuard};
use tokio::time::Instant;

// Only catalog addresses reach this map. Serialize setup per destination,
// never the established sessions or the other data centers.
#[derive(Default)]
pub(crate) struct Dialer(Mutex<HashMap<SocketAddr, Arc<AsyncMutex<EndpointState>>>>);

#[derive(Default)]
struct EndpointState {
    failed: u8,
    retry_at: Option<Instant>,
}

pub(crate) struct Attempt(OwnedMutexGuard<EndpointState>);

impl Dialer {
    pub(crate) fn reset(&self) {
        self.0.lock().expect("dial state").clear();
    }

    pub(crate) async fn begin(&self, address: SocketAddr) -> Option<Attempt> {
        let endpoint = self
            .0
            .lock()
            .expect("dial state")
            .entry(address)
            .or_default()
            .clone();
        let entry = endpoint.lock_owned().await;
        if entry.retry_at.is_some_and(|time| Instant::now() < time) {
            return None;
        }
        Some(Attempt(entry))
    }
}

impl Attempt {
    pub(crate) fn record(mut self, success: bool) {
        let entry = &mut self.0;
        if success {
            **entry = EndpointState::default();
        } else {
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
    async fn queued_client_uses_its_own_dial_only_after_success() {
        let dialer = Dialer::default();
        let address = "127.0.0.1:4333".parse().unwrap();
        for success in [true, false] {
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
}
