use std::{
    collections::HashMap,
    net::IpAddr,
    sync::{Arc, Mutex},
};

const GLOBAL_LIMIT: usize = 256;
const IP_LIMIT: usize = 32;

/// Counts TCP sockets before TLS, through authentication, relay and shutdown.
#[derive(Clone, Default)]
pub struct Admission {
    state: Arc<Mutex<Connections>>,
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

impl Admission {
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
