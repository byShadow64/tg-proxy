use std::collections::HashMap;
use std::io;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex, OnceLock, Weak};
use std::time::Duration;

use tokio::sync::{OwnedSemaphorePermit, Semaphore, watch};
use tokio::time::Instant;

const CACHE_TTL: Duration = Duration::from_secs(30);
const MAX_CACHED_NAMES: usize = 64;
const MAX_PENDING_NAMES: usize = 32;

type Addresses = Arc<[SocketAddr]>;
type LookupResult = Result<Addresses, Arc<io::Error>>;
type LookupReceiver = watch::Receiver<Option<LookupResult>>;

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
            limits,
        }))
    }

    pub(crate) fn reset(&self) {
        let mut state = self.0.state.lock().expect("DNS state");
        state.generation = state.generation.wrapping_add(1);
        state.cache.clear();
        state.pending.clear();
    }

    pub(crate) async fn resolve<F>(&self, domain: &str, lookup: F) -> io::Result<Addresses>
    where
        F: FnOnce(&str) -> io::Result<Vec<SocketAddr>> + Send + 'static,
    {
        let (generation, request) = {
            let mut state = self.0.state.lock().expect("DNS state");
            let now = Instant::now();
            if let Some(cached) = state.cache.get(domain).filter(|entry| now < entry.until) {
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
                    let (sender, receiver) = watch::channel(None);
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
            (generation, request)
        };
        let mut receiver = request.as_ref().clone();
        let result = receiver
            .wait_for(Option::is_some)
            .await
            .map_err(|_| network_changed())?
            .as_ref()
            .expect("lookup result")
            .clone();
        if !self.is_current(generation) {
            return Err(network_changed());
        }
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
        sender: watch::Sender<Option<LookupResult>>,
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
        let result = match worker {
            Some(worker) if self.is_current(generation) => {
                let name = domain.clone();
                tokio::task::spawn_blocking(move || {
                    // System DNS isn't cancellable. Keep both permits with the worker.
                    let _permits = (worker, slot);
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
        sender.send_replace(Some(result.map_err(Arc::new)));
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
        resolver.reset();

        let current = resolver
            .resolve(name, |_| Ok(vec![address(9)]))
            .await
            .unwrap();
        complete.send(()).unwrap();
        assert_eq!(old.await.unwrap_err().kind(), io::ErrorKind::Interrupted);
        let retained = resolver
            .resolve(name, |_| panic!("cache miss"))
            .await
            .unwrap();
        assert!(Arc::ptr_eq(&current, &retained));
        assert_eq!(retained.as_ref(), [address(9)]);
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
