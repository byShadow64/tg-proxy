pub const ROUTE_PATH: &str = "/apiws";

const ACTIVE: [&str; 10] = [
    "kws1.web.telegram.org",
    "kws1-1.web.telegram.org",
    "kws2.web.telegram.org",
    "kws2-1.web.telegram.org",
    "kws3.web.telegram.org",
    "kws3-1.web.telegram.org",
    "kws4.web.telegram.org",
    "kws4-1.web.telegram.org",
    "kws5.web.telegram.org",
    "kws5-1.web.telegram.org",
];
const LEGACY_ONLY: [&str; 4] = [
    "zws2.web.telegram.org",
    "zws2-1.web.telegram.org",
    "zws4.web.telegram.org",
    "zws4-1.web.telegram.org",
];

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum HelperProtocol {
    TlsV2,
    LegacyV1,
}

/// The upstream destination is an exact catalog entry, never a client URL.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Route(&'static str);

impl Route {
    pub fn parse(bytes: &[u8], protocol: HelperProtocol) -> Option<Self> {
        let active = ACTIVE.iter();
        let legacy = LEGACY_ONLY
            .iter()
            .filter(|_| protocol == HelperProtocol::LegacyV1);
        active
            .chain(legacy)
            .copied()
            .find(|domain| bytes.eq_ignore_ascii_case(domain.as_bytes()))
            .map(Self)
    }

    pub fn domain(self) -> &'static str {
        self.0
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tls_only_accepts_current_routes_and_no_client_urls() {
        for active in ACTIVE {
            assert_eq!(
                Route::parse(
                    active.to_ascii_uppercase().as_bytes(),
                    HelperProtocol::TlsV2
                ),
                Some(Route(active))
            );
        }
        for legacy in LEGACY_ONLY {
            assert_eq!(Route::parse(legacy.as_bytes(), HelperProtocol::TlsV2), None);
            assert_eq!(
                Route::parse(legacy.as_bytes(), HelperProtocol::LegacyV1),
                Some(Route(legacy))
            );
        }
        for rejected in [
            "wss://kws1.web.telegram.org",
            "kws1.web.telegram.org.",
            "kws1.web.telegram.org:443",
            "kws1.web.telegram.org@other",
            "kws1.web.telegram.org/apiws",
            "kws203.web.telegram.org",
            "kws1.web.telegram.org\n",
            "kwѕ1.web.telegram.org",
        ] {
            assert_eq!(
                Route::parse(rejected.as_bytes(), HelperProtocol::TlsV2),
                None
            );
        }
    }
}
