use std::{
    future::Future,
    io,
    net::{IpAddr, SocketAddr},
    sync::Arc,
    time::Duration,
};

use socket2::{Domain, Protocol, Socket, Type};
use tokio::{
    io::{AsyncRead, AsyncWrite},
    net::{TcpListener, TcpStream},
    sync::watch,
    task::JoinSet,
    time::sleep,
};

use crate::{
    Admission, HelperTlsAcceptor, PrivateToken, Route, serve_configured_tls,
    server_files::enable_tcp_keepalive, session::serve_legacy_tcp,
};

const TCP_BACKLOG: i32 = 128;

pub struct HelperListeners(Vec<(TcpListener, ListenerKind)>, Admission);

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum ListenerKind {
    TlsV2,
    LegacyV1,
}

impl HelperListeners {
    /// Binding is transactional. A failed later address closes all earlier
    /// sockets before this method returns. Legacy requires an explicit port.
    pub fn bind(addresses: &[IpAddr], tls_port: u16, legacy_port: Option<u16>) -> io::Result<Self> {
        if addresses.is_empty() || tls_port != 0 && legacy_port == Some(tls_port) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Invalid Helper listeners",
            ));
        }
        let mut listeners = Vec::new();
        for &address in addresses {
            let listener = bind(SocketAddr::new(address, tls_port))?;
            listeners.push((listener, ListenerKind::TlsV2));
            if let Some(port) = legacy_port {
                let listener = bind(SocketAddr::new(address, port))?;
                listeners.push((listener, ListenerKind::LegacyV1));
            }
        }
        Ok(Self(listeners, Admission::default()))
    }

    pub fn with_relay_memory_mib(mut self, limit: usize) -> io::Result<Self> {
        self.1 = Admission::with_relay_memory_mib(limit)?;
        Ok(self)
    }

    pub fn addresses(&self) -> io::Result<Vec<(SocketAddr, ListenerKind)>> {
        self.0
            .iter()
            .map(|(listener, kind)| Ok((listener.local_addr()?, *kind)))
            .collect()
    }

    /// Serve with one shared admission policy. Stop closes every listener and
    /// joins the aborted client futures, releasing their sockets and permits.
    pub async fn serve<C, F, S>(
        self,
        tls: HelperTlsAcceptor,
        token: Arc<PrivateToken>,
        connect: C,
        shutdown: impl Future<Output = io::Result<()>>,
    ) -> io::Result<()>
    where
        C: Fn(Route) -> F + Clone + Send + 'static,
        F: Future<Output = io::Result<S>> + Send + 'static,
        S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
    {
        let (stop, stop_rx) = watch::channel(false);
        let mut servers = JoinSet::new();
        let admission = self.1;
        for (listener, kind) in self.0 {
            servers.spawn(serve_listener(
                listener,
                kind,
                admission.clone(),
                tls.clone(),
                token.clone(),
                connect.clone(),
                stop_rx.clone(),
            ));
        }

        let result = tokio::select! {
            result = shutdown => result,
            stopped = servers.join_next() => match stopped {
                Some(Ok(Err(error))) => Err(error),
                _ => Err(io::Error::other("Helper listener stopped unexpectedly")),
            },
        };
        stop.send_replace(true);
        while servers.join_next().await.is_some() {}
        result
    }
}

async fn serve_listener<C, F, S>(
    listener: TcpListener,
    kind: ListenerKind,
    admission: Admission,
    tls: HelperTlsAcceptor,
    token: Arc<PrivateToken>,
    connect: C,
    mut stop: watch::Receiver<bool>,
) -> io::Result<()>
where
    C: Fn(Route) -> F + Clone + Send + 'static,
    F: Future<Output = io::Result<S>> + Send + 'static,
    S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
{
    let mut clients = JoinSet::new();
    loop {
        if *stop.borrow_and_update() {
            break;
        }
        tokio::select! {
            biased;
            _ = stop.changed() => break,
            _ = clients.join_next(), if !clients.is_empty() => {}
            accepted = accept_client(|| listener.accept()) => {
                let socket = accepted?;
                match kind {
                    ListenerKind::TlsV2 => {
                        if let Ok(task) = serve_configured_tls(
                            &admission, socket, tls.clone(), token.clone(), connect.clone(),
                        ) {
                            clients.spawn(task);
                        }
                    }
                    ListenerKind::LegacyV1 => {
                        if let Ok(task) = serve_legacy_tcp(&admission, socket, connect.clone()) {
                            clients.spawn(task);
                        }
                    }
                }
            }
        }
    }
    drop(listener);
    clients.shutdown().await;
    Ok(())
}

// A rejected peer or temporary resource shortage must not tear down other
// sessions. Keep retries inside the select branch so Stop cancels the sleep.
async fn accept_client<F>(mut accept: impl FnMut() -> F) -> io::Result<TcpStream>
where
    F: Future<Output = io::Result<(TcpStream, SocketAddr)>>,
{
    let mut delay = Duration::from_millis(25);
    loop {
        match accept().await {
            Ok((socket, _)) => {
                // Detect a lost client path even when Telegram is still reachable.
                enable_tcp_keepalive(&socket);
                return Ok(socket);
            }
            Err(error) => match error.kind() {
                io::ErrorKind::InvalidInput
                | io::ErrorKind::NotConnected
                | io::ErrorKind::Unsupported => return Err(error),
                _ => {
                    sleep(delay).await;
                    delay = (delay * 2).min(Duration::from_secs(1));
                }
            },
        }
    }
}

fn bind(address: SocketAddr) -> io::Result<TcpListener> {
    let socket = Socket::new(
        Domain::for_address(address),
        Type::STREAM,
        Some(Protocol::TCP),
    )?;
    #[cfg(unix)]
    socket.set_reuse_address(true)?;
    if address.is_ipv6() {
        socket.set_only_v6(true)?;
    }
    socket.set_nonblocking(true)?;
    socket.bind(&address.into())?;
    socket.listen(TCP_BACKLOG)?;
    TcpListener::from_std(socket.into())
}

#[cfg(test)]
mod tests {
    use std::net::Ipv4Addr;

    use futures_util::{SinkExt, StreamExt};
    use rcgen::generate_simple_self_signed;
    use tokio::{
        io::{AsyncReadExt, duplex},
        sync::oneshot,
        time::{Instant, timeout},
    };
    use tokio_rustls::{
        TlsConnector,
        rustls::{
            ClientConfig, RootCertStore,
            pki_types::{PrivatePkcs8KeyDer, ServerName},
        },
    };
    use tokio_tungstenite::{
        accept_hdr_async,
        tungstenite::{
            Message,
            handshake::server::{ErrorResponse, Request, Response},
            http::{HeaderValue, header::SEC_WEBSOCKET_PROTOCOL},
        },
    };

    use super::*;
    use crate::{FramePhase, read_frame, write_frame};

    const WAIT: Duration = Duration::from_secs(3);
    const TOKEN: &str = "local listener test private helper token";

    fn tls() -> (HelperTlsAcceptor, TlsConnector) {
        let certificate = generate_simple_self_signed(vec!["localhost".to_owned()]).unwrap();
        let leaf = certificate.cert.der().clone();
        let private_key = PrivatePkcs8KeyDer::from(certificate.signing_key.serialize_der()).into();
        let acceptor = HelperTlsAcceptor::new(vec![leaf.clone()], private_key).unwrap();
        let mut trust = RootCertStore::empty();
        trust.add(leaf).unwrap();
        let connector = Arc::new(
            ClientConfig::builder()
                .with_root_certificates(trust)
                .with_no_client_auth(),
        )
        .into();
        (acceptor, connector)
    }

    #[tokio::test(start_paused = true)]
    async fn transient_accept_errors_retry_and_the_next_client_has_tcp_keepalive() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let (client, accepted) = tokio::join!(
            TcpStream::connect(listener.local_addr().unwrap()),
            listener.accept(),
        );
        let _client = client.unwrap();
        let mut results = [
            Err(io::ErrorKind::ConnectionAborted.into()),
            Err(io::ErrorKind::Interrupted.into()),
            accepted,
        ]
        .into_iter();
        let start = Instant::now();
        let socket = accept_client(|| std::future::ready(results.next().unwrap()))
            .await
            .unwrap();
        assert!(start.elapsed() >= Duration::from_millis(75));
        assert!(socket2::SockRef::from(&socket).keepalive().unwrap());
    }

    #[tokio::test(start_paused = true)]
    async fn accept_backoff_is_cancellable_and_invalid_listener_errors_propagate() {
        let mut attempts = 0;
        let result = timeout(
            Duration::from_millis(100),
            accept_client(|| {
                attempts += 1;
                std::future::ready(Err(io::ErrorKind::OutOfMemory.into()))
            }),
        )
        .await;
        assert!(result.is_err());
        assert_eq!(attempts, 3);
        let error = accept_client(|| std::future::ready(Err(io::ErrorKind::InvalidInput.into())))
            .await
            .unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::InvalidInput);
    }

    #[tokio::test]
    async fn stop_closes_pending_tls_session_and_all_listeners() {
        let listeners = HelperListeners::bind(&[Ipv4Addr::LOCALHOST.into()], 0, None).unwrap();
        let addresses = listeners.addresses().unwrap();
        assert_eq!(addresses.len(), 1);
        assert_eq!(addresses[0].1, ListenerKind::TlsV2);
        let address = addresses[0].0;
        let (tls, client) = tls();
        let token = Arc::new(PrivateToken::new(TOKEN).unwrap());
        let (stop, closed) = oneshot::channel::<()>();
        let runner = tokio::spawn(listeners.serve(
            tls,
            token,
            |_| async {
                Err::<tokio::io::DuplexStream, _>(io::ErrorKind::ConnectionAborted.into())
            },
            async { closed.await.map_err(io::Error::other) },
        ));
        let socket = TcpStream::connect(address).await.unwrap();
        let host = ServerName::try_from("localhost").unwrap();
        let mut client = timeout(WAIT, client.connect(host, socket))
            .await
            .unwrap()
            .unwrap();
        stop.send(()).unwrap();
        timeout(WAIT, runner).await.unwrap().unwrap().unwrap();
        assert!(TcpStream::connect(address).await.is_err());
        let mut incoming = [0];
        let disconnected = timeout(WAIT, client.read(&mut incoming)).await.unwrap();
        assert!(disconnected.is_err() || matches!(disconnected, Ok(0)));
    }

    // Tungstenite fixes the callback's error response type in its public API.
    #[expect(clippy::result_large_err)]
    fn require_binary(
        _request: &Request,
        mut response: Response,
    ) -> Result<Response, ErrorResponse> {
        response
            .headers_mut()
            .insert(SEC_WEBSOCKET_PROTOCOL, HeaderValue::from_static("binary"));
        Ok(response)
    }

    #[tokio::test]
    async fn legacy_is_explicit_and_uses_the_old_wire_without_auth_ack() {
        let listeners = HelperListeners::bind(&[Ipv4Addr::LOCALHOST.into()], 0, Some(0)).unwrap();
        let addresses = listeners.addresses().unwrap();
        assert_eq!(addresses.len(), 2);
        let address = addresses
            .into_iter()
            .find(|(_, protocol)| *protocol == ListenerKind::LegacyV1)
            .unwrap()
            .0;
        let (tls, _) = tls();
        let token = Arc::new(PrivateToken::new(TOKEN).unwrap());
        let (stop, closed) = oneshot::channel::<()>();
        let runner = tokio::spawn(listeners.serve(
            tls,
            token,
            |route| async move {
                assert_eq!(route.domain(), "zws2.web.telegram.org");
                let (dialer, backend) = duplex(128);
                tokio::spawn(async move {
                    let mut ws = accept_hdr_async(backend, require_binary).await.unwrap();
                    let message = ws.next().await.unwrap().unwrap();
                    assert_eq!(message, Message::Binary(vec![1, 0xfd].into()));
                    ws.send(Message::Binary(vec![0xa0; 8].into()))
                        .await
                        .unwrap();
                    ws.close(None).await.unwrap();
                });
                Ok(dialer)
            },
            async { closed.await.map_err(io::Error::other) },
        ));
        let mut rejected = TcpStream::connect(address).await.unwrap();
        write_frame(&mut rejected, b"example.invalid", WAIT)
            .await
            .unwrap();
        let mut none = [0];
        assert_eq!(
            timeout(WAIT, rejected.read(&mut none))
                .await
                .unwrap()
                .unwrap(),
            0
        );

        let mut active = TcpStream::connect(address).await.unwrap();
        write_frame(&mut active, b"zws2.web.telegram.org", WAIT)
            .await
            .unwrap();
        write_frame(&mut active, &[1, 0xfd], WAIT).await.unwrap();
        assert_eq!(
            timeout(WAIT, read_frame(&mut active, FramePhase::Data, WAIT))
                .await
                .unwrap()
                .unwrap(),
            [0xa0; 8]
        );
        stop.send(()).unwrap();
        timeout(WAIT, runner).await.unwrap().unwrap().unwrap();
    }
}
