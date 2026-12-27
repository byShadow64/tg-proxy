use std::collections::HashMap;
use std::io;
use std::net::SocketAddr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock, Weak};
use std::time::Duration;

use tokio::sync::{OwnedSemaphorePermit, Semaphore, watch};
use tokio::time::Instant;

const CACHE_TTL: Duration = Duration::from_secs(30);
const MAX_CACHED_NAMES: usize = 64;
const MAX_PENDING_NAMES: usize = 32;

type Addresses = Arc<[SocketAddr]>;
type LookupResult = Result<Addresses, Arc<io::Error>>;
type LookupReceiver = watch::Receiver<LookupState>;

enum LookupState {
    Queued,
    Running,
    Complete(LookupResult),
}

struct Cached {
    addresses: Addresses,
    until: Instant,
}

#[derive(Default)]
struct State {
    generation: u64,
    cache: HashMap<String, Cached>,
    pending: HashMap<String, Weak<LookupReceiver>>,
}

struct Shared {
    state: Mutex<State>,
    invalidated: watch::Sender<()>,
    limits: Arc<Limits>,
}

struct Limits {
    submissions: Arc<Semaphore>,
    workers: Arc<Semaphore>,
}

impl Limits {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            submissions: Arc::new(Semaphore::new(MAX_PENDING_NAMES)),
            workers: Arc::new(Semaphore::new(2)),
        })
    }
}

#[derive(Clone)]
pub(crate) struct Resolver(Arc<Shared>);

impl Resolver {
    pub(crate) fn new() -> Self {
        static LIMITS: OnceLock<Arc<Limits>> = OnceLock::new();
        Self::with_limits(Arc::clone(LIMITS.get_or_init(Limits::new)))
    }

    fn with_limits(limits: Arc<Limits>) -> Self {
        Self(Arc::new(Shared {
            state: Mutex::default(),
            invalidated: watch::Sender::new(()),
            limits,
        }))
    }

    #[cfg(test)]
    pub(crate) fn saturated(queue_full: bool) -> Self {
        // Never allow a system lookup, even if a test drops all waiters.
        Self::with_limits(Arc::new(Limits {
            submissions: Arc::new(Semaphore::new(usize::from(!queue_full))),
            workers: Arc::new(Semaphore::new(0)),
        }))
    }

    pub(crate) fn reset(&self) {
        let mut state = self.0.state.lock().expect("DNS state");
        state.generation = state.generation.wrapping_add(1);
        state.cache.clear();
        state.pending.clear();
        self.0.invalidated.send_replace(());
    }

    #[cfg(test)]
    pub(crate) async fn resolve<F>(&self, domain: &str, lookup: F) -> io::Result<Addresses>
    where
        F: FnOnce(&str) -> io::Result<Vec<SocketAddr>> + Send + 'static,
    {
        self.resolve_for_attempt(domain, None, lookup).await
    }

    pub(crate) async fn resolve_for_attempt<F>(
        &self,
        domain: &str,
        started: Option<&AtomicBool>,
        lookup: F,
    ) -> io::Result<Addresses>
    where
        F: FnOnce(&str) -> io::Result<Vec<SocketAddr>> + Send + 'static,
    {
        let mark_started = || {
            if let Some(started) = started {
                started.store(true, Ordering::Relaxed);
            }
        };
        let (generation, request, mut invalidated) = {
            let mut state = self.0.state.lock().expect("DNS state");
            let now = Instant::now();
            if let Some(cached) = state.cache.get(domain).filter(|entry| now < entry.until) {
                mark_started();
                return Ok(Arc::clone(&cached.addresses));
            }
            let generation = state.generation;
            let request = match state.pending.get(domain).and_then(Weak::upgrade) {
                Some(request) => request,
                None => {
                    state.pending.retain(|_, entry| entry.strong_count() > 0);
                    let slot = Arc::clone(&self.0.limits.submissions)
                        .try_acquire_owned()
                        .map_err(|_| {
                            io::Error::new(io::ErrorKind::WouldBlock, "DNS queue is full")
                        })?;
                    let domain = domain.to_owned();
                    let (sender, receiver) = watch::channel(LookupState::Queued);
                    let request = Arc::new(receiver);
                    let key = Arc::downgrade(&request);
                    state.pending.insert(domain.clone(), key.clone());
                    let resolver = self.clone();
                    tokio::spawn(async move {
                        resolver
                            .lookup(domain, generation, key, sender, slot, lookup)
                            .await;
                    });
                    request
                }
            };
            // Subscribe under the generation lock. A reset between joining a
            // lookup and the first poll must also wake this waiter.
            (generation, request, self.0.invalidated.subscribe())
        };
        let mut receiver = request.as_ref().clone();
        // Each waiter has its own setup deadline. A full local queue or
        // waiting for a worker says nothing about the remote route's health.
        // Joining a running lookup, including one that just finished, counts.
        let result = loop {
            match &*receiver.borrow_and_update() {
                LookupState::Queued => {}
                LookupState::Running => mark_started(),
                LookupState::Complete(result) => break result.clone(),
            }
            tokio::select! {
                biased;
                _ = invalidated.changed() => return Err(network_changed()),
                progress = receiver.changed() => progress.map_err(|_| network_changed())?,
            }
        };
        if !self.is_current(generation) {
            return Err(network_changed());
        }
        mark_started();
        result.map_err(|error| match error.raw_os_error() {
            Some(code) => io::Error::from_raw_os_error(code),
            None => io::Error::new(error.kind(), error),
        })
    }

    fn is_current(&self, generation: u64) -> bool {
        self.0.state.lock().expect("DNS state").generation == generation
    }

    async fn lookup<F>(
        &self,
        domain: String,
        generation: u64,
        key: Weak<LookupReceiver>,
        sender: watch::Sender<LookupState>,
        slot: OwnedSemaphorePermit,
        lookup: F,
    ) where
        F: FnOnce(&str) -> io::Result<Vec<SocketAddr>> + Send + 'static,
    {
        let worker = tokio::select! {
            biased;
            _ = sender.closed() => None,
            worker = Arc::clone(&self.0.limits.workers).acquire_owned() => Some(worker.expect("DNS pool")),
        };
        // While queued the last waiter may cancel this work. Once a worker
        // starts, keep the same entry joinable through result publication,
        // even when a faster route temporarily won every waiting session.
        let running = key.upgrade();
        let result = match worker {
            Some(worker) if running.is_some() && self.is_current(generation) => {
                let name = domain.clone();
                let progress = sender.clone();
                tokio::task::spawn_blocking(move || {
                    // System DNS isn't cancellable. Keep both permits with the worker.
                    let _permits = (worker, slot);
                    progress.send_replace(LookupState::Running);
                    lookup(&name).map(Addresses::from)
                })
                .await
                .map_err(io::Error::other)
                .and_then(|result| result)
            }
            _ => Err(network_changed()),
        };
        let mut state = self.0.state.lock().expect("DNS state");
        if state.generation == generation
            && state
                .pending
                .get(&domain)
                .is_some_and(|entry| entry.ptr_eq(&key))
        {
            state.pending.remove(&domain);
            if let Ok(addresses) = &result
                && !addresses.is_empty()
            {
                let now = Instant::now();
                state.cache.retain(|_, entry| now < entry.until);
                if state.cache.len() == MAX_CACHED_NAMES
                    && let Some(oldest) = state
                        .cache
                        .iter()
                        .min_by_key(|(_, entry)| entry.until)
                        .map(|(name, _)| name.clone())
                {
                    state.cache.remove(&oldest);
                }
                state.cache.insert(
                    domain,
                    Cached {
                        addresses: Arc::clone(addresses),
                        until: now + CACHE_TTL,
                    },
                );
            }
        }
        drop(state);
        sender.send_replace(LookupState::Complete(result.map_err(Arc::new)));
        drop(running);
    }
}

fn network_changed() -> io::Error {
    io::Error::new(
        io::ErrorKind::Interrupted,
        "upstream DNS lookup was interrupted",
    )
}

#[cfg(test)]
mod tests {
    use std::future::{Future, poll_fn};
    use std::pin::Pin;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::mpsc;
    use std::task::Poll;

    use tokio::sync::oneshot;

    use super::*;

    fn address(last: u8) -> SocketAddr {
        ([8, 8, 8, last], 443).into()
    }

    async fn assert_pending<F: Future>(mut future: Pin<&mut F>) {
        poll_fn(|context| {
            assert!(future.as_mut().poll(context).is_pending());
            Poll::Ready(())
        })
        .await;
    }

    #[tokio::test]
    async fn thirty_two_overlapping_queries_share_one_system_lookup() {
        let resolver = Resolver::with_limits(Limits::new());
        let invocations = Arc::new(AtomicUsize::new(0));
        let counter = Arc::clone(&invocations);
        let (ready, waiting) = oneshot::channel();
        let (complete, blocked) = mpsc::channel();
        let mut first = Box::pin(resolver.resolve("relay.example.org", move |_| {
            counter.fetch_add(1, Ordering::Relaxed);
            ready.send(()).unwrap();
            blocked.recv_timeout(Duration::from_secs(3)).unwrap();
            Ok(vec![address(8)])
        }));
        assert_pending(first.as_mut()).await;
        waiting.await.unwrap();

        let mut later: Vec<_> = (1..32)
            .map(|_| {
                let counter = Arc::clone(&invocations);
                Box::pin(resolver.resolve("relay.example.org", move |_| {
                    counter.fetch_add(1, Ordering::Relaxed);
                    Ok(vec![address(9)])
                }))
            })
            .collect();
        for request in &mut later {
            assert_pending(request.as_mut()).await;
        }
        drop(first);
        complete.send(()).unwrap();

        let mut replies = Vec::new();
        for request in later {
            let addresses = request.await.unwrap();
            assert_eq!(addresses.as_ref(), [address(8)]);
            replies.push(addresses);
        }
        assert!(replies.iter().all(|reply| Arc::ptr_eq(reply, &replies[0])));
        assert_eq!(invocations.load(Ordering::Relaxed), 1);
    }

    #[tokio::test(start_paused = true)]
    async fn cache_expires_by_name_and_never_keeps_errors_or_empty_answers() {
        let resolver = Resolver::with_limits(Limits::new());
        let relay = "relay.example.org";
        assert!(
            resolver
                .resolve(relay, |_| Ok(Vec::new()))
                .await
                .unwrap()
                .is_empty()
        );
        assert_eq!(
            resolver
                .resolve(relay, |_| Err(io::Error::from(io::ErrorKind::NotFound)))
                .await
                .unwrap_err()
                .kind(),
            io::ErrorKind::NotFound
        );
        let first = resolver
            .resolve(relay, |_| Ok(vec![address(8)]))
            .await
            .unwrap();
        let other = resolver
            .resolve("worker.example.org", |_| Ok(vec![address(9)]))
            .await
            .unwrap();
        assert_eq!(other.as_ref(), [address(9)]);
        let shared = resolver
            .resolve(relay, |_| panic!("cache miss"))
            .await
            .unwrap();
        assert!(Arc::ptr_eq(&first, &shared));

        tokio::time::advance(CACHE_TTL).await;
        let refreshed = resolver
            .resolve(relay, |_| Ok(vec![address(10)]))
            .await
            .unwrap();
        assert_eq!(refreshed.as_ref(), [address(10)]);
    }

    #[tokio::test]
    async fn a_running_lookup_survives_a_gap_between_waiters() {
        let resolver = Resolver::with_limits(Limits::new());
        let name = "media.example.org";
        let (ready, waiting) = oneshot::channel();
        let (complete, blocked) = mpsc::channel();
        let mut first = Box::pin(resolver.resolve(name, move |_| {
            ready.send(()).unwrap();
            blocked.recv_timeout(Duration::from_secs(3)).unwrap();
            Ok(vec![address(8)])
        }));
        assert_pending(first.as_mut()).await;
        waiting.await.unwrap();
        drop(first); // Another route won, leaving no interested sessions.

        let mut later = Box::pin(resolver.resolve(name, |_| Ok(vec![address(9)])));
        assert_pending(later.as_mut()).await;
        let available = resolver.0.limits.submissions.available_permits();
        let other = resolver
            .resolve("chat.example.org", |_| Ok(vec![address(7)]))
            .await;
        complete.send(()).unwrap();
        assert_eq!(available, MAX_PENDING_NAMES - 1);
        assert_eq!(other.unwrap().as_ref(), [address(7)]);
        assert_eq!(later.await.unwrap().as_ref(), [address(8)]);
        let started = AtomicBool::new(false);
        let cached = resolver
            .resolve_for_attempt(name, Some(&started), |_| panic!("cache miss"))
            .await
            .unwrap();
        assert_eq!(cached.as_ref(), [address(8)]);
        assert!(started.load(Ordering::Relaxed));
    }

    #[tokio::test]
    async fn a_real_dns_failure_counts_for_each_waiter_including_late_joiners() {
        let resolver = Resolver::with_limits(Limits::new());
        let name = "relay.example.org";
        let (ready, waiting) = oneshot::channel();
        let (complete, blocked) = mpsc::channel();
        let primary = AtomicBool::new(false);
        let joined = AtomicBool::new(false);
        let mut first = Box::pin(
            resolver.resolve_for_attempt(name, Some(&primary), move |_| {
                ready.send(()).unwrap();
                blocked.recv_timeout(Duration::from_secs(3)).unwrap();
                // Same error kind as a full queue, but returned by the real lookup.
                Err(io::ErrorKind::WouldBlock.into())
            }),
        );
        assert_pending(first.as_mut()).await;
        assert!(!primary.load(Ordering::Relaxed));
        waiting.await.unwrap();
        assert_pending(first.as_mut()).await;
        let mut later = Box::pin(
            resolver.resolve_for_attempt(name, Some(&joined), |_| panic!("duplicate lookup")),
        );
        assert_pending(later.as_mut()).await;
        assert!(primary.load(Ordering::Relaxed));
        assert!(joined.load(Ordering::Relaxed));
        complete.send(()).unwrap();
        assert_eq!(first.await.unwrap_err().kind(), io::ErrorKind::WouldBlock);
        assert_eq!(later.await.unwrap_err().kind(), io::ErrorKind::WouldBlock);
    }

    #[tokio::test]
    async fn old_network_reply_cannot_repopulate_the_cache() {
        let resolver = Resolver::with_limits(Limits::new());
        let name = "relay.example.org";
        let (started, waiting) = oneshot::channel();
        let (complete, blocked) = mpsc::channel();
        let mut old = Box::pin(resolver.resolve(name, move |_| {
            started.send(()).unwrap();
            blocked.recv_timeout(Duration::from_secs(3)).unwrap();
            Ok(vec![address(8)])
        }));
        assert_pending(old.as_mut()).await;
        waiting.await.unwrap();
        let mut joined = Box::pin(resolver.resolve(name, |_| panic!("duplicate lookup")));
        assert_pending(joined.as_mut()).await;
        let mut worker = resolver.0.state.lock().unwrap().pending[name]
            .upgrade()
            .unwrap()
            .as_ref()
            .clone();
        resolver.reset();
        // Both waiters leave before the OS call, which must still count
        // against the worker and queue limits.
        assert_eq!(old.await.unwrap_err().kind(), io::ErrorKind::Interrupted);
        assert_eq!(joined.await.unwrap_err().kind(), io::ErrorKind::Interrupted);
        assert_eq!(resolver.0.limits.workers.available_permits(), 1);
        assert_eq!(
            resolver.0.limits.submissions.available_permits(),
            MAX_PENDING_NAMES - 1
        );
        let current = resolver
            .resolve(name, |_| Ok(vec![address(9)]))
            .await
            .unwrap();
        complete.send(()).unwrap();
        worker
            .wait_for(|state| matches!(state, LookupState::Complete(_)))
            .await
            .unwrap();
        let retained = resolver
            .resolve(name, |_| panic!("cache miss"))
            .await
            .unwrap();
        assert!(Arc::ptr_eq(&current, &retained));
        assert_eq!(retained.as_ref(), [address(9)]);
    }

    #[tokio::test]
    async fn reset_releases_queued_queries_before_workers_are_available() {
        let resolver = Resolver::with_limits(Limits::new());
        let _workers = resolver.0.limits.workers.acquire_many(2).await.unwrap();
        let started = AtomicBool::new(false);
        let mut query = Box::pin(resolver.resolve_for_attempt(
            "relay.example.org",
            Some(&started),
            |_| panic!("stale lookup started"),
        ));
        assert_pending(query.as_mut()).await;
        tokio::task::yield_now().await;
        resolver.reset();
        let error = tokio::time::timeout(Duration::from_secs(2), query)
            .await
            .unwrap()
            .unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::Interrupted);
        assert!(!started.load(Ordering::Relaxed));
        let _slots = tokio::time::timeout(
            Duration::from_secs(2),
            resolver
                .0
                .limits
                .submissions
                .acquire_many(MAX_PENDING_NAMES as u32),
        )
        .await
        .unwrap()
        .unwrap();
    }

    #[tokio::test]
    async fn abandoned_queued_lookup_never_starts_the_system_resolver() {
        let resolver = Resolver::with_limits(Limits::new());
        let workers = Arc::clone(&resolver.0.limits.workers)
            .acquire_many_owned(2)
            .await
            .unwrap();
        let queried = Arc::new(AtomicUsize::new(0));
        let counter = Arc::clone(&queried);
        let mut cancelled = Box::pin(resolver.resolve("relay.example.org", move |_| {
            counter.fetch_add(1, Ordering::Relaxed);
            Ok(vec![address(8)])
        }));
        assert_pending(cancelled.as_mut()).await;
        drop(cancelled);
        drop(workers);

        let response = resolver
            .resolve("relay.example.org", |_| Ok(vec![address(9)]))
            .await
            .unwrap();
        assert_eq!(response.as_ref(), [address(9)]);
        assert_eq!(queried.load(Ordering::Relaxed), 0);
    }

    #[tokio::test]
    async fn concurrent_waiters_release_the_full_queue_on_cancellation() {
        let resolver = Resolver::with_limits(Limits::new());
        let _workers = resolver.0.limits.workers.acquire_many(2).await.unwrap();
        let names: Vec<_> = (0..MAX_PENDING_NAMES)
            .map(|index| format!("relay-{index}.example.org"))
            .collect();
        let mut waiters = Vec::new();
        // A second session for each hostname joins an already full queue.
        for name in names.iter().chain(&names) {
            let mut query = Box::pin(resolver.resolve(name, |_| panic!("no worker available")));
            assert_pending(query.as_mut()).await;
            waiters.push(query);
        }
        let submissions = &resolver.0.limits.submissions;
        assert_eq!(submissions.available_permits(), 0);
        let full = resolver
            .resolve("other.example.org", |_| panic!("queue full"))
            .await;
        assert_eq!(full.unwrap_err().kind(), io::ErrorKind::WouldBlock);
        drop(waiters);
        let _released = tokio::time::timeout(
            Duration::from_secs(2),
            submissions.acquire_many(MAX_PENDING_NAMES as u32),
        )
        .await
        .unwrap()
        .unwrap();
        assert!(resolver.0.state.lock().unwrap().pending.is_empty());
    }

    #[tokio::test]
    async fn cache_and_pending_jobs_are_bounded() {
        let resolver = Resolver::with_limits(Limits::new());
        for number in 0..=MAX_CACHED_NAMES {
            resolver
                .resolve(&format!("relay-{number}.example.org"), |_| {
                    Ok(vec![address(8)])
                })
                .await
                .unwrap();
        }
        assert_eq!(
            resolver.0.state.lock().unwrap().cache.len(),
            MAX_CACHED_NAMES
        );
        let _pending = Arc::clone(&resolver.0.limits.submissions)
            .acquire_many_owned(u32::try_from(MAX_PENDING_NAMES).unwrap())
            .await
            .unwrap();
        let saturated = resolver
            .resolve("new.example.org", |_| panic!("overfull queue"))
            .await;
        assert_eq!(saturated.unwrap_err().kind(), io::ErrorKind::WouldBlock);
        let newest = format!("relay-{MAX_CACHED_NAMES}.example.org");
        let cached = resolver.resolve(&newest, |_| panic!("cache miss")).await;
        assert_eq!(cached.unwrap().as_ref(), [address(8)]);
    }

    #[tokio::test]
    async fn proxy_runs_share_worker_limits_without_sharing_cached_addresses() {
        let first = Resolver::new();
        let relay = "relay.example.org";
        first
            .resolve(relay, |_| Ok(vec![address(8)]))
            .await
            .unwrap();
        let restarted = Resolver::new();
        assert!(Arc::ptr_eq(&first.0.limits, &restarted.0.limits));
        let current = restarted
            .resolve(relay, |_| Ok(vec![address(9)]))
            .await
            .unwrap();
        first.reset();
        let cached = restarted
            .resolve(relay, |_| panic!("cache miss"))
            .await
            .unwrap();
        assert!(Arc::ptr_eq(&current, &cached));
        assert_eq!(cached.as_ref(), [address(9)]);
    }
}
