use std::collections::HashMap;
use std::net::IpAddr;
use std::sync::{Arc, Mutex};

pub(crate) struct Admission {
    limits: (usize, usize),
    state: Mutex<Counts>,
}

#[derive(Default)]
struct Counts {
    total: usize,
    per_ip: HashMap<IpAddr, usize>,
}

pub(crate) struct Permit {
    admission: Arc<Admission>,
    address: IpAddr,
}

impl Admission {
    pub(crate) fn new(total: usize, per_ip: usize) -> Arc<Self> {
        Arc::new(Self {
            limits: (total, per_ip),
            state: Mutex::new(Counts::default()),
        })
    }

    pub(crate) fn try_acquire(self: &Arc<Self>, address: IpAddr) -> Option<Permit> {
        let mut counts = self.state.lock().expect("admission state");
        if counts.total >= self.limits.0
            || counts.per_ip.get(&address).copied().unwrap_or(0) >= self.limits.1
        {
            return None;
        }
        *counts.per_ip.entry(address).or_default() += 1;
        counts.total += 1;
        Some(Permit {
            admission: Arc::clone(self),
            address,
        })
    }
}

impl Drop for Permit {
    fn drop(&mut self) {
        let mut counts = self.admission.state.lock().expect("admission state");
        let entry = counts
            .per_ip
            .get_mut(&self.address)
            .expect("live connection has an admission permit");
        *entry -= 1;
        if *entry == 0 {
            counts.per_ip.remove(&self.address);
        }
        counts.total -= 1;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn enforces_both_limits_and_releases_capacity() {
        let admission = Admission::new(2, 1);
        let local = "127.0.0.1".parse().unwrap();
        let second = "127.0.0.2".parse().unwrap();
        let third = "127.0.0.3".parse().unwrap();
        let permit = admission.try_acquire(local).unwrap();
        assert!(admission.try_acquire(local).is_none());
        let next = admission.try_acquire(second).unwrap();
        assert!(admission.try_acquire(third).is_none());
        drop(permit);
        assert!(admission.try_acquire(third).is_some());
        drop(next);
        assert!(admission.state.lock().unwrap().per_ip.is_empty());
    }
}
