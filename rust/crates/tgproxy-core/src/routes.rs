use std::net::{Ipv4Addr, SocketAddr};

use crate::DataCenter;
#[cfg(feature = "websocket")]
use crate::websocket::{Destination, WebSocketKind, WebSocketMode};

#[cfg(feature = "websocket")]
const WEB_ENDPOINT: SocketAddr = SocketAddr::V4(std::net::SocketAddrV4::new(
    Ipv4Addr::new(149, 154, 167, 220),
    443,
));
#[cfg(feature = "websocket")]
const ANDROID_RELAY_DOMAINS: [&str; 4] = [
    "cakeisalie.co.uk",
    "offshor.co.uk",
    "pclead.co.uk",
    "sorokdva.co.uk",
];

#[cfg(feature = "websocket")]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum RouteProfile {
    Disabled,
    Desktop,
    Android,
}

pub(crate) struct DirectRoutes {
    #[cfg(test)]
    pub(crate) local_fixture: Option<SocketAddr>,
    #[cfg(feature = "websocket")]
    profile: RouteProfile,
    #[cfg(feature = "websocket")]
    relay_domains: Vec<String>,
    #[cfg(feature = "websocket")]
    worker_domains: Vec<String>,
}

impl DirectRoutes {
    #[cfg(feature = "helper")]
    pub(crate) fn helper_domain(&self, dc: DataCenter) -> Option<&'static str> {
        if dc.test {
            return None;
        }
        official_domains(dc.id, dc.media).first().copied()
    }

    pub(crate) fn telegram() -> Self {
        Self {
            #[cfg(test)]
            local_fixture: None,
            #[cfg(feature = "websocket")]
            profile: RouteProfile::Disabled,
            #[cfg(feature = "websocket")]
            relay_domains: Vec::new(),
            #[cfg(feature = "websocket")]
            worker_domains: Vec::new(),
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
    pub(crate) fn enable_desktop(&mut self) {
        self.profile = RouteProfile::Desktop;
    }

    #[cfg(feature = "websocket")]
    pub(crate) fn enable_android(&mut self) {
        self.profile = RouteProfile::Android;
        self.relay_domains = ANDROID_RELAY_DOMAINS.map(str::to_owned).into();
    }

    #[cfg(feature = "websocket")]
    pub(crate) fn allows_direct_tcp(&self) -> bool {
        self.profile != RouteProfile::Android
    }

    #[cfg(feature = "websocket")]
    pub(crate) fn websocket_mode(&self, dc: DataCenter) -> WebSocketMode {
        match self.profile {
            RouteProfile::Android => WebSocketMode::Android(dc),
            _ if dc.media => WebSocketMode::DesktopMedia(dc),
            _ => WebSocketMode::Desktop,
        }
    }

    #[cfg(feature = "websocket")]
    pub(crate) fn set_workers(&mut self, domains: &[String]) -> std::io::Result<()> {
        self.worker_domains = checked_hostnames(domains, 0)?;
        Ok(())
    }

    #[cfg(feature = "websocket")]
    pub(crate) fn set_relays(&mut self, domains: &[String]) -> std::io::Result<()> {
        self.relay_domains = checked_hostnames(domains, 7)?;
        Ok(())
    }

    #[cfg(feature = "websocket")]
    pub(crate) fn websocket_groups(
        &self,
        dc: DataCenter,
        rotation: usize,
    ) -> Vec<Vec<Destination>> {
        let path = if dc.test { "/apiws_test" } else { "/apiws" };
        let domains = official_domains(dc.id, dc.media);
        let mut direct = Vec::new();
        match self.profile {
            RouteProfile::Disabled => {}
            RouteProfile::Desktop if matches!(dc.id, 2 | 4) => {
                for &domain in domains {
                    direct.push(Destination::fixed(domain, path, WEB_ENDPOINT, None));
                    direct.push(Destination::fixed(
                        domain,
                        path,
                        WEB_ENDPOINT,
                        Some("sprinthost.ru"),
                    ));
                }
            }
            RouteProfile::Desktop => {}
            RouteProfile::Android => {
                if let Some(&domain) = domains.first() {
                    if !dc.media && matches!(dc.id, 2 | 4) {
                        direct.push(Destination::fixed(domain, path, WEB_ENDPOINT, None));
                    }
                    direct.push(Destination::dns(
                        domain.to_owned(),
                        path.to_owned(),
                        WebSocketKind::Direct,
                    ));
                    direct.push(Destination::fixed(
                        domain,
                        path,
                        WEB_ENDPOINT,
                        if dc.media {
                            None
                        } else {
                            Some("sprinthost.ru")
                        },
                    ));
                }
            }
        }

        let mut relays = Vec::new();
        if !dc.test && !domains.is_empty() {
            relays = rotated(&self.relay_domains, rotation)
                .map(|host| {
                    Destination::dns(
                        format!("kws{}.{host}", dc.id),
                        "/apiws".to_owned(),
                        WebSocketKind::Relay,
                    )
                })
                .collect();
        }
        let workers = self.endpoint(dc).map_or_else(Vec::new, |target| {
            let path = format!("/apiws?dst={}&dc={}", target.ip(), dc.id);
            rotated(&self.worker_domains, rotation)
                .map(|host| Destination::dns(host.to_owned(), path.clone(), WebSocketKind::Worker))
                .collect()
        });

        if self.profile == RouteProfile::Android {
            direct.extend(relays);
            [direct, workers]
                .into_iter()
                .filter(|group| !group.is_empty())
                .collect()
        } else {
            [direct, workers, relays]
                .into_iter()
                .filter(|group| !group.is_empty())
                .collect()
        }
    }
}

#[cfg(feature = "websocket")]
pub(crate) fn valid_hostname(host: &str, added_prefix: usize) -> bool {
    fn valid_label(label: &str) -> bool {
        !label.is_empty()
            && label.len() <= 63
            && !label.starts_with('-')
            && !label.ends_with('-')
            && label
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-')
    }
    host.len() <= 253 - added_prefix
        && host.contains('.')
        && host.split('.').all(valid_label)
        && host.rsplit_once('.').is_some_and(|(_, label)| {
            label.len() >= 2 && label.bytes().any(|byte| byte.is_ascii_alphabetic())
        })
}

#[cfg(feature = "websocket")]
fn checked_hostnames(domains: &[String], added_prefix: usize) -> std::io::Result<Vec<String>> {
    let invalid = || {
        std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "invalid WebSocket relay hostname",
        )
    };
    if domains.len() > 256 {
        return Err(invalid());
    }
    let mut result = Vec::new();
    for host in domains {
        if !valid_hostname(host, added_prefix) {
            return Err(invalid());
        }
        let host = host.to_ascii_lowercase();
        if !result.contains(&host) {
            result.push(host);
        }
    }
    Ok(result)
}

#[cfg(feature = "websocket")]
fn rotated(domains: &[String], rotation: usize) -> impl Iterator<Item = &str> {
    let count = domains.len();
    (0..count).map(move |index| domains[(index + rotation % count) % count].as_str())
}

#[cfg(any(feature = "helper", feature = "websocket"))]
fn official_domains(dc: u16, media: bool) -> &'static [&'static str] {
    match (dc, media) {
        (1, false) => &["kws1.web.telegram.org"],
        (1, true) => &["kws1-1.web.telegram.org", "kws1.web.telegram.org"],
        (2 | 203, false) => &["kws2.web.telegram.org"],
        (2 | 203, true) => &["kws2-1.web.telegram.org", "kws2.web.telegram.org"],
        (3, false) => &["kws3.web.telegram.org"],
        (3, true) => &["kws3-1.web.telegram.org", "kws3.web.telegram.org"],
        (4, false) => &["kws4.web.telegram.org"],
        (4, true) => &["kws4-1.web.telegram.org", "kws4.web.telegram.org"],
        (5, false) => &["kws5.web.telegram.org"],
        (5, true) => &["kws5-1.web.telegram.org", "kws5.web.telegram.org"],
        _ => &[],
    }
}

#[cfg(all(test, feature = "websocket"))]
mod tests {
    use super::*;

    #[test]
    fn desktop_media_keeps_desktop_framing_and_fallback_order() {
        let chat = DataCenter {
            id: 2,
            test: false,
            media: false,
        };
        let media = DataCenter {
            media: true,
            ..chat
        };
        let mut config = DirectRoutes::telegram();
        config.enable_desktop();
        config.set_workers(&["worker.example.org".into()]).unwrap();
        config.set_relays(&["relay.example.org".into()]).unwrap();
        assert_eq!(config.websocket_mode(chat), WebSocketMode::Desktop);
        assert_eq!(
            config.websocket_mode(media),
            WebSocketMode::DesktopMedia(media)
        );
        assert!(!config.websocket_mode(media).streaming());
        assert!(config.allows_direct_tcp());
        let groups = config.websocket_groups(media, 0);
        assert_eq!(groups.len(), 3);
        assert!(
            groups[0]
                .iter()
                .all(|route| route.kind == WebSocketKind::Direct)
        );
        assert_eq!(groups[1][0].kind, WebSocketKind::Worker);
        assert_eq!(groups[2][0].kind, WebSocketKind::Relay);
        config.enable_android();
        assert!(config.websocket_mode(media).streaming());
        assert_eq!(config.websocket_mode(chat), WebSocketMode::Android(chat));
        assert!(!config.allows_direct_tcp());
    }

    #[test]
    fn desktop_worker_query_can_only_target_bundled_telegram_addresses() {
        let mut config = DirectRoutes::telegram();
        config.enable_desktop();
        config.set_workers(&["relay.example.org".into()]).unwrap();
        config.set_relays(&["wss.example.org".into()]).unwrap();
        let routes = config.websocket_groups(
            DataCenter {
                id: 2,
                test: false,
                media: false,
            },
            0,
        );
        assert!(
            routes[0]
                .iter()
                .all(|route| route.kind == WebSocketKind::Direct)
        );
        assert_eq!(routes[1][0].kind, WebSocketKind::Worker);
        assert_eq!(routes[1][0].path, "/apiws?dst=149.154.167.51&dc=2");
        assert_eq!(routes[2][0].domain, "kws2.wss.example.org");
        let routes = config.websocket_groups(
            DataCenter {
                id: 1,
                test: true,
                media: false,
            },
            0,
        );
        assert_eq!(routes.len(), 1);
        assert_eq!(routes[0][0].path, "/apiws?dst=149.154.175.10&dc=1");
    }

    #[test]
    fn android_uses_official_fronted_and_rotating_relay_catalogue() {
        let mut config = DirectRoutes::telegram();
        config.enable_android();
        let routes = config.websocket_groups(
            DataCenter {
                id: 3,
                test: false,
                media: false,
            },
            1,
        );
        assert_eq!(routes[0][0].domain, "kws3.web.telegram.org");
        assert!(routes[0][0].address.is_none());
        assert_eq!(routes[0][1].alternate_sni, Some("sprinthost.ru"));
        assert_eq!(routes[0][2].domain, "kws3.offshor.co.uk");
    }

    #[test]
    fn android_chat_and_media_routes_stay_in_the_telegram_catalog() {
        let mut routes = DirectRoutes::telegram();
        routes.enable_android();
        assert!(!routes.allows_direct_tcp());
        for test in [false, true] {
            for id in [1, 2, 3, 4, 5, 203] {
                for media in [false, true] {
                    let dc = DataCenter { id, test, media };
                    if test && id > 3 {
                        assert!(routes.endpoint(dc).is_none());
                        continue;
                    }
                    let official_id = if id == 203 { 2 } else { id };
                    let suffix = if media { "-1" } else { "" };
                    let official = format!("kws{official_id}{suffix}.web.telegram.org");
                    let groups = routes.websocket_groups(dc, 0);
                    assert_eq!(groups.len(), 1);
                    let group = &groups[0];
                    assert!(group.iter().any(|d| d.kind == WebSocketKind::Direct));
                    for target in group {
                        assert_eq!(target.path, if test { "/apiws_test" } else { "/apiws" });
                        match target.kind {
                            WebSocketKind::Direct => {
                                assert_eq!(target.domain, official);
                                assert!(matches!(target.address, None | Some(WEB_ENDPOINT)));
                            }
                            WebSocketKind::Relay => {
                                assert!(!test);
                                assert!(target.address.is_none());
                                assert!(ANDROID_RELAY_DOMAINS.iter().any(|suffix| {
                                    target.domain == format!("kws{id}.{suffix}")
                                }));
                            }
                            WebSocketKind::Worker => panic!("unexpected Android worker"),
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn android_dc_two_and_four_include_official_dns_before_fronted_ipv4() {
        let mut config = DirectRoutes::telegram();
        config.enable_android();
        for id in [2, 4] {
            let groups = config.websocket_groups(
                DataCenter {
                    id,
                    test: false,
                    media: false,
                },
                0,
            );
            assert_eq!(groups.len(), 1);
            let (direct, relays) = groups[0].split_at(3);
            let domain = format!("kws{id}.web.telegram.org");
            assert!(
                direct
                    .iter()
                    .all(|route| route.kind == WebSocketKind::Direct
                        && route.domain == domain
                        && route.path == "/apiws")
            );
            assert_eq!(
                direct
                    .iter()
                    .map(|route| (route.address, route.alternate_sni))
                    .collect::<Vec<_>>(),
                [
                    (Some(WEB_ENDPOINT), None),
                    (None, None),
                    (Some(WEB_ENDPOINT), Some("sprinthost.ru")),
                ]
            );
            assert_eq!(relays.len(), ANDROID_RELAY_DOMAINS.len());
            assert!(
                relays
                    .iter()
                    .all(|route| route.kind == WebSocketKind::Relay)
            );
        }
    }

    #[test]
    fn accepts_only_plain_dns_names_for_user_configured_relays() {
        for s in [
            "https://relay.example",
            "relay.example/a",
            "relay.example:443",
            "127.0.0.1",
            "relay.example@evil.example",
            "-relay.example",
            "relay.example\r\nInjected:yes",
        ] {
            assert!(checked_hostnames(&[s.to_owned()], 7).is_err());
        }
        assert_eq!(
            checked_hostnames(&["One.Example".into(), "one.example".into()], 7).unwrap(),
            ["one.example"]
        );
    }
}
