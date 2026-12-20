use std::collections::HashMap;
use std::time::Duration;

use tokio::time::Instant;

use super::Destination;

const SAMPLE_LIFETIME: Duration = Duration::from_secs(180);
const MAX_SAMPLED_ROUTES: usize = 24;
const EXPLORE_EVERY: u8 = 12;
// Match the automatic Helper planner's 15% switch margin.
const SWITCH_PERCENT: u64 = 15;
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
        // Simultaneous sessions can acquire the state lock out of order.
        // A delayed observation must not rewind the freshness timestamp.
        let mut value = value;
        if let Some(prior) = *slot {
            let Some(age) = now.checked_duration_since(prior.at) else {
                return;
            };
            if age < SAMPLE_LIFETIME {
                // Recent observations retain the usual 3:1 smoothing. Fade
                // the prior by one quarter per quarter of its lifetime so a
                // near-expired transfer cannot dominate a fresh measurement.
                let weight = 3 - age.as_secs() * 4 / SAMPLE_LIFETIME.as_secs();
                value = (prior.value * weight + value * (4 - weight)) / 4;
            }
        }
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
    preferred: Option<Destination>,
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
            self.forget(&oldest);
        }
        let measured = self.measured.entry(route.clone()).or_default();
        if self.preferred.as_ref() == Some(route) && measured.values_at(now).0.is_none() {
            // An idle period can span the whole lifetime without another
            // call to order(). A new answer must not revive the old choice.
            self.preferred = None;
        }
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
        if self.preferred.as_ref() == Some(route) {
            self.preferred = None;
        }
    }

    pub(super) fn order(&mut self, routes: &mut [&Destination], now: Instant, explore: bool) {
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
        let mut responses = 0;
        let mut transfers = 0;
        for route in routes.iter() {
            if let (Some(_), rate) = measurement(route) {
                responses += 1;
                transfers += usize::from(rate.is_some());
                if transfers == 2 {
                    break;
                }
            }
        }
        // Desktop only reorders an existing group when it has a comparison.
        // Android can already prioritize one known path and explore alternates.
        if !explore && responses < 2 {
            return;
        }
        let compare_goodput = transfers == 2;
        let rank = |route: &Destination| match measurement(route) {
            (Some(response), Some(rate)) if compare_goodput => (
                0,
                response.saturating_add(MEDIA_ESTIMATE_BYTES * MICROS_PER_SECOND / rate),
            ),
            (Some(response), _) => (u8::from(compare_goodput), response),
            _ => (2, 0),
        };
        // Only compare eligible entries in this group. A cooldown, expired
        // measurement, or unavailable preferred destination cannot veto a
        // working alternative. Exploration never becomes a sticky choice.
        if !self.measured.is_empty() {
            routes.sort_by_cached_key(|route| rank(route));
        }
        let (class, fastest) = rank(routes[0]);
        if let Some(prior) = self.preferred.as_ref()
            && let Some(index) = routes.iter().position(|route| *route == prior)
            && index != 0
            && class != 2
        {
            let (prior_class, previous) = rank(prior);
            if prior_class == class
                && u128::from(previous - fastest) * 100
                    < u128::from(previous) * u128::from(SWITCH_PERCENT)
            {
                routes[..=index].rotate_right(1);
            }
        }
        let winner = (class != 2).then_some(routes[0]);
        if winner != self.preferred.as_ref() {
            self.preferred = winner.cloned();
        }

        if !explore {
            return;
        }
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
    active_bytes: u64,
}

struct Burst {
    start: Instant,
    latest: Instant,
    bytes: u64,
}

impl MediaTransfer {
    /// Count a pause only inside a sustained download. Waiting on the local
    /// writer, the first packet after seeking, and idle sessions don't count.
    pub(super) fn stalled(&mut self, wait: Duration, requested: bool) -> bool {
        if wait <= Duration::from_millis(1500) {
            return false;
        }
        let active = self.active_bytes >= MIN_BURST_BYTES;
        self.active_bytes = 0;
        active && !requested && wait <= Duration::from_secs(10)
    }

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
        self.active_bytes = self.active_bytes.saturating_add(bytes as u64);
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
    fn a_seek_or_idle_gap_is_not_a_stall_in_a_sustained_download() {
        let mut transfer = MediaTransfer::default();
        let now = Instant::now();
        assert!(!transfer.stalled(Duration::from_secs(2), false));
        transfer.delivered(128 * 1024, now);
        assert!(!transfer.stalled(Duration::from_secs(2), true));
        transfer.delivered(128 * 1024, now);
        assert!(!transfer.stalled(Duration::from_secs(60), false));
        transfer.delivered(128 * 1024, now);
        assert!(!transfer.stalled(Duration::from_millis(1500), false));
        assert!(transfer.stalled(Duration::from_secs(2), false));
        assert!(!transfer.stalled(Duration::from_secs(2), false));
    }

    #[test]
    fn jitter_does_not_change_the_winner_but_a_clear_gain_does() {
        let incumbent = route(0);
        let challenger = route(1);
        let now = Instant::now();
        let mut routes = Routes::default();
        routes.observe(&incumbent, response(100), now);
        routes.observe(&challenger, response(101), now);
        let mut ordered = [&challenger, &incumbent];
        routes.order(&mut ordered, now, true);
        assert_eq!(ordered[0], &incumbent);

        // The unadjusted moving average crosses 100 ms on all eight opens.
        // Neither path has a reliable advantage until the final 20 ms reply.
        for millis in [85, 110, 93, 110, 85, 109, 89, 110] {
            routes.observe(&challenger, response(millis), now);
            ordered = [&challenger, &incumbent];
            routes.order(&mut ordered, now, true);
            assert_eq!(ordered[0], &incumbent);
        }
        routes.observe(&challenger, response(20), now);
        routes.order(&mut ordered, now, true);
        assert_eq!(ordered[0], &challenger);
        routes.forget(&challenger);
        routes.order(&mut ordered, now, true);
        assert_eq!(ordered[0], &incumbent);
    }

    #[test]
    fn near_expiry_rates_cannot_dominate_a_fresh_transfer() {
        let a = route(0);
        let b = route(1);
        let start = Instant::now();
        let mut routes = Routes::default();
        let mut ordered = [&b, &a];
        for (elapsed, rates, expected) in [
            (Duration::ZERO, [4_000_000, 1_000_000], &a),
            (
                SAMPLE_LIFETIME - Duration::from_secs(1),
                [500_000, 1_000_000],
                &b,
            ),
        ] {
            let now = start + elapsed;
            for (route, rate) in [&a, &b].into_iter().zip(rates) {
                routes.observe(route, response(50), now);
                routes.observe(route, Observation::Goodput(rate), now);
            }
            routes.order(&mut ordered, now, true);
            assert_eq!(ordered[0], expected);
        }
    }

    #[test]
    fn delayed_updates_cannot_rewind_or_refresh_measurements() {
        let start = Instant::now();
        let latest = start + Duration::from_secs(30);
        let mut sample = None;
        Sample::update(&mut sample, 100, latest);
        Sample::update(&mut sample, 1000, start);
        let sample = sample.unwrap();
        assert_eq!(sample.value_at(start + SAMPLE_LIFETIME), Some(100));
        assert_eq!(sample.value_at(latest + SAMPLE_LIFETIME), None);
    }

    #[test]
    fn desktop_needs_a_comparison_and_never_explores_periodically() {
        let alternate = route(0);
        let known = route(1);
        let now = Instant::now();
        let mut routes = Routes::default();
        routes.observe(&known, response(30), now);
        let mut list = [&alternate, &known];
        routes.order(&mut list, now, false);
        assert_eq!(list, [&alternate, &known]);
        routes.observe(&alternate, response(50), now);
        for _ in 0..EXPLORE_EVERY * 2 {
            let mut list = [&alternate, &known];
            routes.order(&mut list, now, false);
            assert_eq!(list, [&known, &alternate]);
        }
    }

    #[test]
    fn a_new_comparison_after_idle_does_not_restore_an_expired_preference() {
        let a = route(0);
        let b = route(1);
        let start = Instant::now();
        let mut routes = Routes::default();
        let mut ordered = [&b, &a];
        for (now, latency, expected) in [(start, 80, &a), (start + SAMPLE_LIFETIME, 102, &b)] {
            routes.observe(&a, response(latency), now);
            routes.observe(&b, response(100), now);
            routes.order(&mut ordered, now, false);
            assert_eq!(ordered[0], expected);
        }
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
        routes.order(&mut ordered, now, true);
        assert_eq!(ordered, [&low_latency, &high_rate]);

        routes.observe(&low_latency, Observation::Goodput(128_000), now);
        routes.order(&mut ordered, now, true);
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
        routes.order(&mut ordered, start + SAMPLE_LIFETIME, true);
        assert_eq!(ordered, [&low_latency, &high_rate]);

        let mut ordered = [&high_rate, &low_latency];
        routes.order(&mut ordered, refreshed + SAMPLE_LIFETIME, true);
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
                routes.order(&mut list, now, true);
                assert_eq!(list, [&primary, &alternatives[0], &alternatives[1]]);
            }
            routes.order(&mut list, now, true);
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
