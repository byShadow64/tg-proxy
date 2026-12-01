use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::Mutex;
use std::time::Duration;

use tokio::time::Instant;

#[derive(Default)]
pub(crate) struct Dialer(Mutex<HashMap<SocketAddr, EndpointState>>);

#[derive(Default)]
struct EndpointState {
    pending: bool,
    failed: u8,
    retry_at: Option<Instant>,
}

pub(crate) struct Attempt<'a> {
    dialer: &'a Dialer,
    address: SocketAddr,
}

impl Dialer {
    pub(crate) fn reset(&self) {
        self.0.lock().expect("dial state").clear();
    }

    pub(crate) fn begin(&self, address: SocketAddr) -> Option<Attempt<'_>> {
        let mut endpoints = self.0.lock().expect("dial state");
        let entry = endpoints.entry(address).or_default();
        if entry.pending || entry.retry_at.is_some_and(|time| Instant::now() < time) {
            return None;
        }
        entry.pending = true;
        Some(Attempt {
            dialer: self,
            address,
        })
    }
}

impl Attempt<'_> {
    pub(crate) fn record(self, success: bool) {
        let mut endpoints = self.dialer.0.lock().expect("dial state");
        let entry = endpoints
            .get_mut(&self.address)
            .expect("pending dial state");
        if success {
            entry.failed = 0;
            entry.retry_at = None;
        } else {
            entry.failed = entry.failed.saturating_add(1);
            let delay = (30 << (entry.failed - 1).min(7)).min(3600);
            entry.retry_at = Some(Instant::now() + Duration::from_secs(delay));
        }
    }
}

impl Drop for Attempt<'_> {
    fn drop(&mut self) {
        let mut endpoints = self.dialer.0.lock().expect("dial state");
        let entry = endpoints
            .get_mut(&self.address)
            .expect("pending dial state");
        entry.pending = false;
        if entry.failed == 0 {
            endpoints.remove(&self.address);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test(start_paused = true)]
    async fn serializes_dials_until_success_or_backoff_expires() {
        let dialer = Dialer::default();
        let address = "127.0.0.1:4333".parse().unwrap();
        let attempt = dialer.begin(address).unwrap();
        assert!(dialer.begin(address).is_none());
        drop(attempt);
        dialer.begin(address).unwrap().record(false);
        tokio::time::advance(Duration::from_secs(29)).await;
        assert!(dialer.begin(address).is_none());
        tokio::time::advance(Duration::from_secs(1)).await;
        dialer.begin(address).unwrap().record(false);
        tokio::time::advance(Duration::from_secs(59)).await;
        assert!(dialer.begin(address).is_none());
        tokio::time::advance(Duration::from_secs(1)).await;
        dialer.begin(address).unwrap().record(true);
        assert!(dialer.begin(address).is_some());
    }
}
