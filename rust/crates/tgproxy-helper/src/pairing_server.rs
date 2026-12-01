use std::{
    collections::VecDeque,
    io,
    net::IpAddr,
    sync::{Arc, Mutex},
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use ring::digest::{SHA256, digest};
use tokio::{
    io::{AsyncRead, AsyncWrite},
    sync::Semaphore,
    time::{Instant, timeout},
};
use tokio_rustls::{
    TlsAcceptor,
    rustls::{
        ServerConfig,
        crypto::ring as rustls_ring,
        pki_types::{CertificateDer, PrivateKeyDer},
    },
};
use zeroize::Zeroizing;

use crate::{
    FramePhase, PairingRequest, PairingStore, PrivateToken, RegisteredAccess, read_frame,
    write_frame,
};

const PAIR_REQUEST_TIMEOUT: Duration = Duration::from_secs(5);
const PAIR_REDEEM_TIMEOUT: Duration = Duration::from_secs(2);
const PAIR_WINDOW: Duration = Duration::from_secs(60);
const MAX_GLOBAL_REQUESTS: usize = 120;
const MAX_IP_REQUESTS: usize = 10;
const MAX_PARALLEL_REDEMPTIONS: usize = 32;

/// TLS v2 with optional owner pairing and registered devices. The pin is
/// derived from the exact first certificate this acceptor presents.
#[derive(Clone)]
pub struct HelperTlsAcceptor {
    pub(crate) tls: TlsAcceptor,
    pub(crate) fingerprint: [u8; 32],
    pub(crate) pairing: Option<Arc<PairingEndpoint>>,
    pub(crate) registered: Option<Arc<RegisteredAccess>>,
}

impl HelperTlsAcceptor {
    pub fn new(
        certificates: Vec<CertificateDer<'static>>,
        key: PrivateKeyDer<'static>,
    ) -> io::Result<Self> {
        let leaf = certificates.first().ok_or_else(invalid_certificate)?;
        let hash = digest(&SHA256, leaf.as_ref());
        let fingerprint = hash.as_ref().try_into().expect("SHA-256 is 32 bytes");
        let config = ServerConfig::builder_with_provider(Arc::new(rustls_ring::default_provider()))
            .with_safe_default_protocol_versions()
            .map_err(|_| invalid_certificate())?
            .with_no_client_auth()
            .with_single_cert(certificates, key)
            .map_err(|_| invalid_certificate())?;
        Ok(Self {
            tls: Arc::new(config).into(),
            fingerprint,
            pairing: None,
            registered: None,
        })
    }

    pub fn with_pairing(mut self, store: PairingStore) -> Self {
        self.pairing = Some(Arc::new(PairingEndpoint {
            store,
            fingerprint: self.fingerprint,
            attempts: Mutex::new(PairingLimits::default()),
            workers: Arc::new(Semaphore::new(MAX_PARALLEL_REDEMPTIONS)),
        }));
        self
    }

    pub fn with_registered_devices(mut self, access: RegisteredAccess) -> Self {
        self.registered = Some(Arc::new(access));
        self
    }
}

pub(crate) struct PairingEndpoint {
    store: PairingStore,
    fingerprint: [u8; 32],
    attempts: Mutex<PairingLimits>,
    workers: Arc<Semaphore>,
}

impl PairingEndpoint {
    pub(crate) async fn serve(
        self: &Arc<Self>,
        stream: &mut (impl AsyncRead + AsyncWrite + Unpin),
        token: &Arc<PrivateToken>,
        peer: IpAddr,
        port: u16,
    ) -> io::Result<()> {
        let reply = self.redeem(stream, token, peer, port).await;
        let reply = reply
            .as_ref()
            .map_or(b"PAIR_NO".as_slice(), |data| data.as_slice());
        write_frame(stream, reply, PAIR_REQUEST_TIMEOUT).await
    }

    async fn redeem(
        self: &Arc<Self>,
        stream: &mut (impl AsyncRead + Unpin),
        token: &Arc<PrivateToken>,
        peer: IpAddr,
        port: u16,
    ) -> Option<Zeroizing<Vec<u8>>> {
        if !self
            .attempts
            .lock()
            .ok()?
            .admit(peer.to_canonical(), Instant::now())
        {
            return None;
        }
        let request = read_frame(stream, FramePhase::PairRequest, PAIR_REQUEST_TIMEOUT)
            .await
            .ok()?;
        let request = PairingRequest::parse(&request).ok()?;
        let worker = Arc::clone(&self.workers).try_acquire_owned().ok()?;
        let endpoint = Arc::clone(self);
        let token = Arc::clone(token);
        let work = tokio::task::spawn_blocking(move || {
            // A client can disconnect or time out during the transaction.
            // Keep the worker slot until SQLite commits or rolls it back.
            let _worker = worker;
            let now = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .ok()?
                .as_secs_f64();
            endpoint
                .store
                .redeem(&request, &endpoint.fingerprint, &token, port, now)
                .ok()?
        });
        timeout(PAIR_REDEEM_TIMEOUT, work).await.ok()?.ok()?
    }
}

#[derive(Default)]
struct PairingLimits {
    attempts: VecDeque<(Instant, IpAddr)>,
}

impl PairingLimits {
    fn admit(&mut self, peer: IpAddr, now: Instant) -> bool {
        while self
            .attempts
            .front()
            .is_some_and(|(at, _)| now.duration_since(*at) >= PAIR_WINDOW)
        {
            self.attempts.pop_front();
        }
        if self.attempts.len() >= MAX_GLOBAL_REQUESTS
            || self.attempts.iter().filter(|(_, ip)| *ip == peer).count() >= MAX_IP_REQUESTS
        {
            return false;
        }
        self.attempts.push_back((now, peer));
        true
    }
}

fn invalid_certificate() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidInput,
        "Invalid Helper TLS certificate or key",
    )
}

#[cfg(test)]
mod tests {
    use std::net::Ipv4Addr;

    use super::*;

    #[test]
    fn pairing_requests_are_bounded_by_ip_and_across_all_peers() {
        let mut limiter = PairingLimits::default();
        let now = Instant::now();
        let repeat = Ipv4Addr::LOCALHOST.into();
        for _ in 0..MAX_IP_REQUESTS {
            assert!(limiter.admit(repeat, now));
        }
        assert!(!limiter.admit(repeat, now));
        for suffix in 0..(MAX_GLOBAL_REQUESTS - MAX_IP_REQUESTS) as u8 {
            assert!(limiter.admit(Ipv4Addr::new(192, 0, 2, suffix).into(), now));
        }
        let extra = Ipv4Addr::new(198, 51, 100, 1).into();
        assert!(!limiter.admit(extra, now));
        assert!(limiter.admit(extra, now + PAIR_WINDOW));
        assert_eq!(limiter.attempts.len(), 1);
    }
}
