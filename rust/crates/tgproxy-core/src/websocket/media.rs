use std::collections::HashMap;
use std::time::Duration;

use tokio::time::Instant;

use super::Destination;

const SAMPLE_LIFETIME: Duration = Duration::from_secs(180);
const MAX_SAMPLED_ROUTES: usize = 24;
const EXPLORE_EVERY: u8 = 12;
const MEDIA_ESTIMATE_BYTES: u64 = 512 * 1024;
const MICROS_PER_SECOND: u64 = 1_000_000;

const MIN_BURST_BYTES: u64 = 128 * 1024;
const MIN_BURST: Duration = Duration::from_millis(100);
const MAX_BURST: Duration = Duration::from_secs(4);
const MAX_GAP: Duration = Duration::from_millis(750);
const SAMPLE_INTERVAL: Duration = Duration::from_secs(2);
const MAX_BYTES_PER_SECOND: u64 = 256 * 1024 * 1024;

pub(super) enum Observation {
    FirstResponse(Duration),
    Goodput(u64),
}

#[derive(Clone, Copy)]
struct Sample {
    value: u64,
    at: Instant,
}

impl Sample {
    fn value_at(self, now: Instant) -> Option<u64> {
        (now.duration_since(self.at) < SAMPLE_LIFETIME).then_some(self.value)
    }

    fn update(slot: &mut Option<Self>, value: u64, now: Instant) {
        let value = match slot.and_then(|sample| sample.value_at(now)) {
            Some(prior) => (prior * 3 + value) / 4,
            None => value,
        };
        *slot = Some(Self { value, at: now });
    }
}

#[derive(Default)]
struct Measurements {
    response: Option<Sample>,
    goodput: Option<Sample>,
}

impl Measurements {
    fn values_at(&self, now: Instant) -> (Option<u64>, Option<u64>) {
        (
            self.response.and_then(|sample| sample.value_at(now)),
            self.goodput.and_then(|sample| sample.value_at(now)),
        )
    }

    fn updated_at(&self) -> Option<Instant> {
        self.response
            .into_iter()
            .chain(self.goodput)
            .map(|sample| sample.at)
            .max()
    }
}

#[derive(Default)]
pub(super) struct Routes {
    measured: HashMap<Destination, Measurements>,
    connections: u8,
    exploration: usize,
}

impl Routes {
    pub(super) fn observe(&mut self, route: &Destination, sample: Observation, now: Instant) {
        if self.measured.len() >= MAX_SAMPLED_ROUTES
            && !self.measured.contains_key(route)
            && let Some(oldest) = self
                .measured
                .iter()
                .min_by_key(|(_, value)| value.updated_at())
                .map(|(route, _)| route.clone())
        {
            self.measured.remove(&oldest);
        }
        let measured = self.measured.entry(route.clone()).or_default();
        match sample {
            Observation::FirstResponse(elapsed) => Sample::update(
                &mut measured.response,
                elapsed.as_micros().clamp(1, u128::from(u64::MAX / 4)) as u64,
                now,
            ),
            Observation::Goodput(rate) => Sample::update(
                &mut measured.goodput,
                rate.clamp(1, MAX_BYTES_PER_SECOND),
                now,
            ),
        }
    }

    pub(super) fn forget(&mut self, route: &Destination) {
        self.measured.remove(route);
    }

    pub(super) fn order(&mut self, routes: &mut [&Destination], now: Instant) {
        if routes.len() < 2 {
            return;
        }
        self.measured.retain(|_, sample| {
            let (response, goodput) = sample.values_at(now);
            response.is_some() || goodput.is_some()
        });
        let measurement = |route: &Destination| {
            self.measured
                .get(route)
                .map_or((None, None), |sample| sample.values_at(now))
        };
        // Compare estimated transfer time only when there are two measured
        // routes to compare. Otherwise keep ranking by first response.
        let compare_goodput = routes
            .iter()
            .filter(|route| matches!(measurement(route), (Some(_), Some(_))))
            .take(2)
            .count()
            == 2;
        routes.sort_by_key(|route| match measurement(route) {
            (Some(response), Some(rate)) if compare_goodput => (
                0,
                response.saturating_add(MEDIA_ESTIMATE_BYTES * MICROS_PER_SECOND / rate),
            ),
            (Some(response), _) => (u8::from(compare_goodput), response),
            _ => (2, 0),
        });

        self.connections = (self.connections + 1) % EXPLORE_EVERY;
        if self.connections != 0 {
            return;
        }
        // Occasionally give a different route the first existing dial slot.
        // The usual authenticated race still owns the other slots and deadlines.
        let missing = |route: &Destination| !matches!(measurement(route), (Some(_), Some(_)));
        let unexplored = routes[1..].iter().filter(|route| missing(route));
        let count = unexplored.clone().count();
        let alternate = if count == 0 {
            1 + self.exploration % (routes.len() - 1)
        } else {
            routes
                .iter()
                .enumerate()
                .skip(1)
                .filter(|(_, route)| missing(route))
                .nth(self.exploration % count)
                .expect("counted unmeasured routes")
                .0
        };
        self.exploration = self.exploration.wrapping_add(1);
        routes[..=alternate].rotate_right(1);
    }
}

#[derive(Default)]
pub(super) struct MediaTransfer {
    burst: Option<Burst>,
    sampled_at: Option<Instant>,
}

struct Burst {
    start: Instant,
    latest: Instant,
    bytes: u64,
}

impl MediaTransfer {
    fn start(&mut self, now: Instant) {
        self.burst = Some(Burst {
            start: now,
            latest: now,
            bytes: 0,
        });
    }

    pub(super) fn delivered(&mut self, bytes: usize, now: Instant) -> Option<Observation> {
        if bytes == 0 {
            return None;
        }
        let Some(burst) = self.burst.as_mut() else {
            self.start(now);
            return None;
        };
        let elapsed = now.duration_since(burst.start);
        if elapsed > MAX_BURST || now.duration_since(burst.latest) > MAX_GAP {
            self.start(now);
            return None;
        }
        // The initial chunk was delivered before the timing window began.
        // Count only later chunks successfully forwarded to the local client.
        burst.latest = now;
        burst.bytes = burst.bytes.saturating_add(bytes as u64);
        if burst.bytes < MIN_BURST_BYTES
            || elapsed < MIN_BURST
            || self
                .sampled_at
                .is_some_and(|last| now.duration_since(last) < SAMPLE_INTERVAL)
        {
            return None;
        }
        let rate = burst.bytes.saturating_mul(MICROS_PER_SECOND) / elapsed.as_micros() as u64;
        self.sampled_at = Some(now);
        self.start(now);
        Some(Observation::Goodput(rate))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::websocket::WebSocketKind;

    fn route(index: usize) -> Destination {
        Destination::dns(
            format!("route-{index}.example.org"),
            "/apiws".to_owned(),
            WebSocketKind::Relay,
        )
    }

    fn response(millis: u64) -> Observation {
        Observation::FirstResponse(Duration::from_millis(millis))
    }

    #[test]
    fn prefers_a_faster_media_transfer_despite_slower_first_response() {
        let low_latency = route(0);
        let high_rate = route(1);
        let now = Instant::now();
        let mut routes = Routes::default();
        routes.observe(&low_latency, response(25), now);
        routes.observe(&high_rate, response(100), now);
        routes.observe(&high_rate, Observation::Goodput(2_000_000), now);

        let mut ordered = [&high_rate, &low_latency];
        routes.order(&mut ordered, now);
        assert_eq!(ordered, [&low_latency, &high_rate]);

        routes.observe(&low_latency, Observation::Goodput(128_000), now);
        routes.order(&mut ordered, now);
        assert_eq!(ordered, [&high_rate, &low_latency]);
    }

    #[test]
    fn fresh_small_responses_do_not_keep_an_old_goodput_sample_alive() {
        let low_latency = route(0);
        let high_rate = route(1);
        let start = Instant::now();
        let mut routes = Routes::default();
        routes.observe(&low_latency, response(25), start);
        routes.observe(&low_latency, Observation::Goodput(128_000), start);
        routes.observe(&high_rate, response(100), start);
        routes.observe(&high_rate, Observation::Goodput(2_000_000), start);

        let refreshed = start + Duration::from_secs(60);
        routes.observe(&low_latency, response(25), refreshed);
        routes.observe(&high_rate, response(100), refreshed);
        let mut ordered = [&high_rate, &low_latency];
        routes.order(&mut ordered, start + SAMPLE_LIFETIME);
        assert_eq!(ordered, [&low_latency, &high_rate]);

        let mut ordered = [&high_rate, &low_latency];
        routes.order(&mut ordered, refreshed + SAMPLE_LIFETIME);
        assert_eq!(ordered, [&high_rate, &low_latency]);
        assert!(routes.measured.is_empty());
    }

    #[test]
    fn explores_one_eligible_alternative_on_each_periodic_open() {
        let primary = route(0);
        let alternatives = [route(1), route(2)];
        let now = Instant::now();
        let mut routes = Routes::default();
        routes.observe(&primary, response(50), now);
        routes.observe(&primary, Observation::Goodput(500_000), now);

        for alternate in &alternatives {
            let mut list = [&primary, &alternatives[0], &alternatives[1]];
            for _ in 1..EXPLORE_EVERY {
                routes.order(&mut list, now);
                assert_eq!(list, [&primary, &alternatives[0], &alternatives[1]]);
            }
            routes.order(&mut list, now);
            assert_eq!(list[0], alternate);
            assert_eq!(list[1], &primary);
        }
    }

    #[test]
    fn measurement_memory_is_bounded_to_recent_routes() {
        let now = Instant::now();
        let mut routes = Routes::default();
        for index in 0..=MAX_SAMPLED_ROUTES {
            routes.observe(
                &route(index),
                response(30),
                now + Duration::from_secs(index as u64),
            );
        }
        assert_eq!(routes.measured.len(), MAX_SAMPLED_ROUTES);
        assert!(!routes.measured.contains_key(&route(0)));
        assert!(routes.measured.contains_key(&route(MAX_SAMPLED_ROUTES)));
    }

    #[test]
    fn goodput_times_cumulative_delivery_and_excludes_the_initial_chunk() {
        let now = Instant::now();
        let mut transfer = MediaTransfer::default();
        let bytes = 16 * 1024;
        assert!(transfer.delivered(bytes, now).is_none());
        for index in 1..8 {
            assert!(
                transfer
                    .delivered(bytes, now + Duration::from_millis(index * 25))
                    .is_none()
            );
        }
        assert!(matches!(
            transfer.delivered(bytes, now + Duration::from_millis(200)),
            Some(Observation::Goodput(655_360))
        ));
        // A subsequent active window cannot publish more often than the sample interval.
        assert!(
            transfer
                .delivered(MIN_BURST_BYTES as usize, now + Duration::from_millis(400))
                .is_none()
        );
        for index in 2..10 {
            assert!(
                transfer
                    .delivered(bytes, now + Duration::from_millis(index * 200))
                    .is_none()
            );
        }
        assert!(
            transfer
                .delivered(bytes, now + Duration::from_millis(2200))
                .is_some()
        );
    }

    #[test]
    fn ignores_short_or_idle_downloads_and_restarts_the_window_after_a_gap() {
        let mut transfer = MediaTransfer::default();
        let start = Instant::now();
        for index in 0..10 {
            assert!(
                transfer
                    .delivered(100, start + Duration::from_millis(index * 25))
                    .is_none()
            );
        }
        let resumed = start + Duration::from_secs(1);
        assert!(
            transfer
                .delivered(MIN_BURST_BYTES as usize, resumed)
                .is_none()
        );
        assert!(
            transfer
                .delivered(
                    MIN_BURST_BYTES as usize,
                    resumed + Duration::from_millis(50)
                )
                .is_none()
        );
        assert!(
            transfer
                .delivered(0, resumed + Duration::from_millis(80))
                .is_none()
        );
        assert!(matches!(
            transfer.delivered(1024, resumed + Duration::from_millis(100)),
            Some(Observation::Goodput(1_320_960))
        ));
    }
}
