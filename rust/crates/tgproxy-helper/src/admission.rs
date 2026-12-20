use std::{
    collections::HashMap,
    io,
    net::IpAddr,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::sync::{OwnedSemaphorePermit, Semaphore};
use tokio::time::timeout;

const GLOBAL_LIMIT: usize = 256;
const IP_LIMIT: usize = 32;
pub const DEFAULT_RELAY_MEMORY_MIB: usize = 512;

/// Counts TCP sockets before TLS, through authentication, relay and shutdown.
#[derive(Clone)]
pub struct Admission {
    state: Arc<Mutex<Connections>>,
    relay_memory: Arc<Semaphore>,
}

#[derive(Default)]
struct Connections {
    total: usize,
    by_ip: HashMap<IpAddr, usize>,
}

#[must_use]
pub struct ConnectionPermit {
    state: Arc<Mutex<Connections>>,
    ip: IpAddr,
}

impl Default for Admission {
    fn default() -> Self {
        Self::with_relay_memory_mib(DEFAULT_RELAY_MEMORY_MIB).expect("default Helper memory limit")
    }
}

impl Admission {
    pub fn with_relay_memory_mib(limit: usize) -> io::Result<Self> {
        if !(96..=2048).contains(&limit) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Helper relay memory budget must be between 96 and 2048 MiB",
            ));
        }
        Ok(Self {
            state: Arc::default(),
            // Count KiB in the semaphore, including on 32-bit hosts.
            relay_memory: Arc::new(Semaphore::new(limit * 1024)),
        })
    }

    pub(crate) fn reserve_relay(&self, bytes: usize) -> io::Result<OwnedSemaphorePermit> {
        let kib = u32::try_from(bytes.div_ceil(1024)).map_err(|_| relay_memory_limit())?;
        Arc::clone(&self.relay_memory)
            .try_acquire_many_owned(kib)
            .map_err(|_| relay_memory_limit())
    }

    pub(crate) fn reserve_websocket(
        &self,
        bytes: usize,
        headroom: usize,
    ) -> io::Result<OwnedSemaphorePermit> {
        // Check headroom atomically across listeners. Only the WebSocket's
        // share stays reserved, leaving the rest available to live uploads.
        let mut grant = self.reserve_relay(bytes + headroom)?;
        grant
            .split(bytes.div_ceil(1024))
            .ok_or_else(relay_memory_limit)
    }

    pub(crate) async fn reserve_upload(
        &self,
        bytes: usize,
    ) -> io::Result<Option<OwnedSemaphorePermit>> {
        if bytes == 0 {
            return Ok(None); // small frames use the session's pre-reserved space
        }
        let kib = u32::try_from(bytes.div_ceil(1024)).map_err(|_| relay_memory_limit())?;
        // Tokio's FIFO semaphore removes cancelled waiters automatically.
        // At most one upload per admitted relay can be waiting here.
        timeout(
            Duration::from_secs(2),
            Arc::clone(&self.relay_memory).acquire_many_owned(kib),
        )
        .await
        .map_err(|_| relay_memory_limit())?
        .map(Some)
        .map_err(|_| relay_memory_limit())
    }

    /// Returns a permit immediately, or refuses the connection without queuing.
    pub fn try_acquire(&self, ip: IpAddr) -> Option<ConnectionPermit> {
        let mut state = self.state.lock().expect("Helper admission state poisoned");
        let count = state.by_ip.get(&ip).copied().unwrap_or_default();
        if state.total == GLOBAL_LIMIT || count == IP_LIMIT {
            return None;
        }
        state.total += 1;
        state.by_ip.insert(ip, count + 1);
        Some(ConnectionPermit {
            state: Arc::clone(&self.state),
            ip,
        })
    }
}

fn relay_memory_limit() -> io::Error {
    io::Error::new(
        io::ErrorKind::ConnectionRefused,
        "Helper relay memory limit",
    )
}

impl Drop for ConnectionPermit {
    fn drop(&mut self) {
        let mut state = self.state.lock().expect("Helper admission state poisoned");
        if let Some(count) = state.by_ip.get_mut(&self.ip) {
            *count -= 1;
            if *count == 0 {
                state.by_ip.remove(&self.ip);
            }
        }
        state.total -= 1;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::Ipv4Addr;

    #[test]
    fn relay_memory_is_shared_and_released_across_listener_clones() {
        let admission = Admission::with_relay_memory_mib(96).unwrap();
        let listener = admission.clone();
        let retained = admission.reserve_relay(48 * 1024 * 1024).unwrap();
        let other = listener.reserve_relay(48 * 1024 * 1024).unwrap();
        assert!(admission.reserve_relay(1).is_err());
        drop(retained);
        assert!(listener.reserve_relay(48 * 1024 * 1024).is_ok());
        drop(other);
        assert!(admission.reserve_relay(96 * 1024 * 1024).is_ok());
    }

    #[tokio::test(start_paused = true)]
    async fn relay_pressure_keeps_headroom_and_returns_cancelled_and_timed_out_grants() {
        const MIB: usize = 1024 * 1024;
        let admission = Admission::with_relay_memory_mib(96).unwrap();
        let first = admission.reserve_websocket(90 * MIB, 6 * MIB).unwrap();
        assert!(admission.reserve_websocket(1, 6 * MIB).is_err());
        let upload = admission.reserve_upload(6 * MIB).await.unwrap();
        let listener = admission.clone();
        let pending = tokio::spawn(async move { listener.reserve_upload(3 * MIB).await });
        tokio::task::yield_now().await;
        assert!(!pending.is_finished());
        assert!(admission.reserve_upload(0).await.unwrap().is_none());
        pending.abort();
        assert!(pending.await.unwrap_err().is_cancelled());
        let started = tokio::time::Instant::now();
        assert!(admission.reserve_upload(1).await.is_err());
        assert_eq!(started.elapsed(), Duration::from_secs(2));
        drop(upload);
        assert!(admission.reserve_upload(6 * MIB).await.is_ok());
        drop(first);
        assert!(admission.reserve_relay(96 * MIB).is_ok());
    }

    #[test]
    fn shared_global_and_address_limits_survive_multiple_listeners() {
        let admission = Admission::default();
        let other_listener = admission.clone();
        let main_ip = Ipv4Addr::LOCALHOST.into();
        let mut permits: Vec<_> = (0..IP_LIMIT)
            .map(|_| admission.try_acquire(main_ip).unwrap())
            .collect();
        assert!(other_listener.try_acquire(main_ip).is_none());
        for suffix in 0..(GLOBAL_LIMIT - IP_LIMIT) as u8 {
            let ip = Ipv4Addr::new(192, 0, 2, suffix).into();
            permits.push(other_listener.try_acquire(ip).unwrap());
        }
        let free_ip = Ipv4Addr::new(198, 51, 100, 1).into();
        assert!(other_listener.try_acquire(free_ip).is_none());
        drop(permits.pop());
        assert!(other_listener.try_acquire(free_ip).is_some());
        drop(permits);
        let state = admission.state.lock().unwrap();
        assert!(state.by_ip.is_empty());
        assert_eq!(state.total, 0);
    }
}
