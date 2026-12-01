use std::net::{Ipv4Addr, SocketAddr};

use crate::DataCenter;
#[cfg(feature = "websocket")]
use crate::websocket::Destination;

pub(crate) struct DirectRoutes {
    #[cfg(test)]
    pub(crate) local_fixture: Option<SocketAddr>,
}

impl DirectRoutes {
    #[cfg(feature = "helper")]
    pub(crate) fn helper_domain(&self, dc: DataCenter) -> Option<&'static str> {
        if dc.test {
            return None;
        }
        match (dc.id, dc.media) {
            (1, false) => Some("kws1.web.telegram.org"),
            (1, true) => Some("kws1-1.web.telegram.org"),
            (2 | 203, false) => Some("kws2.web.telegram.org"),
            (2 | 203, true) => Some("kws2-1.web.telegram.org"),
            (3, false) => Some("kws3.web.telegram.org"),
            (3, true) => Some("kws3-1.web.telegram.org"),
            (4, false) => Some("kws4.web.telegram.org"),
            (4, true) => Some("kws4-1.web.telegram.org"),
            (5, false) => Some("kws5.web.telegram.org"),
            (5, true) => Some("kws5-1.web.telegram.org"),
            _ => None,
        }
    }

    pub(crate) fn telegram() -> Self {
        Self {
            #[cfg(test)]
            local_fixture: None,
        }
    }

    pub(crate) fn endpoint(&self, dc: DataCenter) -> Option<SocketAddr> {
        #[cfg(test)]
        if let Some(address) = self.local_fixture {
            return Some(address);
        }

        // Match the existing Python fallback catalog. Destinations are literals
        // and cannot be selected by the local client outside this catalog.
        let address = match (dc.test, dc.id) {
            (false, 1) => [149, 154, 175, 50],
            (false, 2) => [149, 154, 167, 51],
            (false, 3) => [149, 154, 175, 100],
            (false, 4) => [149, 154, 167, 91],
            (false, 5) => [149, 154, 171, 5],
            (false, 203) => [91, 105, 192, 100],
            (true, 1) => [149, 154, 175, 10],
            (true, 2) => [149, 154, 167, 40],
            (true, 3) => [149, 154, 175, 117],
            _ => return None,
        };
        Some((Ipv4Addr::from(address), 443).into())
    }

    #[cfg(feature = "websocket")]
    pub(crate) fn websocket_destinations(&self, dc: DataCenter) -> Vec<Destination> {
        let domains: &[&str] = match (dc.id, dc.media) {
            (2, false) => &["kws2.web.telegram.org"],
            (2, true) => &["kws2-1.web.telegram.org", "kws2.web.telegram.org"],
            (4, false) => &["kws4.web.telegram.org"],
            (4, true) => &["kws4-1.web.telegram.org", "kws4.web.telegram.org"],
            _ => return Vec::new(),
        };
        let path = if dc.test { "/apiws_test" } else { "/apiws" };
        domains
            .iter()
            .map(|domain| Destination {
                address: (Ipv4Addr::new(149, 154, 167, 220), 443).into(),
                domain,
                path,
            })
            .collect()
    }
}
