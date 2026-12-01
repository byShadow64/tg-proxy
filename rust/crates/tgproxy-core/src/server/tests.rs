use super::*;
use crate::obfuscated::fixtures::{client_init, relay_peer};

const SECRET: [u8; 16] = [0x5a; 16];
const TEST_LIMIT: Duration = Duration::from_secs(3);

async fn fixture(
    policy: impl Fn(SocketAddr, SocketAddr) -> bool + Send + Sync + 'static,
) -> (
    TcpListener,
    SocketAddr,
    Arc<ProxyStats>,
    watch::Sender<bool>,
    tokio::task::JoinHandle<io::Result<()>>,
) {
    let upstream = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let mut config = ProxyConfig::telegram_direct("127.0.0.1:0".parse().unwrap(), SECRET)
        .unwrap()
        .with_client_policy(policy);
    config.routes.local_fixture = Some(upstream.local_addr().unwrap());
    let server = ProxyServer::bind(config).await.unwrap();
    let listen = server.local_addr().unwrap();
    let stats = server.stats();
    let (stop, signal) = watch::channel(false);
    (
        upstream,
        listen,
        stats,
        stop,
        tokio::spawn(server.run(signal)),
    )
}

#[tokio::test]
async fn relays_encrypted_traffic_both_ways_and_closes_on_stop() {
    timeout(TEST_LIMIT, async {
        let (upstream, listen, stats, stop, server) = fixture(|_, _| true).await;
        let peer = tokio::spawn(async move {
            let (mut connection, _) = upstream.accept().await.unwrap();
            let mut init = [0; INIT_LEN];
            connection.read_exact(&mut init).await.unwrap();
            let (mut incoming, mut outgoing) = relay_peer(&init);
            let mut request = [0; 79];
            connection.read_exact(&mut request).await.unwrap();
            incoming.apply_keystream(&mut request);
            assert_eq!(request, std::array::from_fn(|i| (i * 3) as u8));
            let mut response = *b"local synthetic server response";
            outgoing.apply_keystream(&mut response);
            connection.write_all(&response).await.unwrap();
            assert_eq!(connection.read(&mut [0]).await.unwrap(), 0);
        });

        let mut client = TcpStream::connect(listen).await.unwrap();
        let (init, mut outgoing, mut incoming) = client_init(&SECRET, 2);
        client.write_all(&init[..7]).await.unwrap();
        client.write_all(&init[7..]).await.unwrap();
        let mut request: [u8; 79] = std::array::from_fn(|i| (i * 3) as u8);
        outgoing.apply_keystream(&mut request);
        client.write_all(&request[..17]).await.unwrap();
        client.write_all(&request[17..]).await.unwrap();
        let mut response = [0; b"local synthetic server response".len()];
        client.read_exact(&mut response).await.unwrap();
        incoming.apply_keystream(&mut response);
        assert_eq!(&response, b"local synthetic server response");
        stop.send(true).unwrap();
        server.await.unwrap().unwrap();
        peer.await.unwrap();
        assert_eq!(client.read(&mut [0]).await.unwrap(), 0);
        assert_eq!(
            stats.snapshot(),
            Statistics {
                accepted: 1,
                active: 0,
                denied: 0,
                invalid_handshakes: 0,
                upstream_failures: 0,
                bytes_up: 79,
                bytes_down: response.len() as u64,
            }
        );
        assert!(TcpStream::connect(listen).await.is_err());
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn rejects_non_loopback_listener() {
    assert!(ProxyConfig::telegram_direct("0.0.0.0:0".parse().unwrap(), SECRET).is_err());
    assert!(ProxyConfig::telegram_direct("[::]:0".parse().unwrap(), SECRET).is_err());
}

#[tokio::test]
async fn rejects_client_before_reading_any_protocol_data() {
    timeout(TEST_LIMIT, async {
        let (upstream, listen, stats, stop, server) =
            fixture(move |local, peer| !(local.ip().is_loopback() && peer.ip().is_loopback()))
                .await;
        let mut client = TcpStream::connect(listen).await.unwrap();
        assert_eq!(client.read(&mut [0]).await.unwrap(), 0);
        assert!(
            timeout(Duration::from_millis(100), upstream.accept())
                .await
                .is_err()
        );
        assert_eq!(stats.snapshot().denied, 1);
        assert_eq!(stats.snapshot().invalid_handshakes, 0);
        stop.send(true).unwrap();
        server.await.unwrap().unwrap();
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn rejects_wrong_secret_and_unsupported_dc_without_upstream() {
    timeout(TEST_LIMIT, async {
        let (upstream, listen, stats, stop, server) = fixture(|_, _| true).await;
        for (secret, dc) in [([0xff; 16], 2), (SECRET, 124)] {
            let mut client = TcpStream::connect(listen).await.unwrap();
            let (init, _, _) = client_init(&secret, dc);
            client.write_all(&init).await.unwrap();
            assert_eq!(client.read(&mut [0]).await.unwrap(), 0);
        }
        assert!(
            timeout(Duration::from_millis(100), upstream.accept())
                .await
                .is_err()
        );
        assert_eq!(stats.snapshot().invalid_handshakes, 2);
        stop.send(true).unwrap();
        server.await.unwrap().unwrap();
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn closes_unfinished_handshake_when_controller_is_dropped() {
    timeout(TEST_LIMIT, async {
        let (_, listen, stats, stop, server) = fixture(|_, _| true).await;
        let mut client = TcpStream::connect(listen).await.unwrap();
        while stats.snapshot().active == 0 {
            tokio::task::yield_now().await;
        }
        drop(stop);
        server.await.unwrap().unwrap();
        assert_eq!(client.read(&mut [0]).await.unwrap(), 0);
        assert_eq!(stats.snapshot().active, 0);
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn network_change_disconnects_old_clients_and_keeps_the_same_port() {
    timeout(TEST_LIMIT, async {
        let config = ProxyConfig::telegram_direct("127.0.0.1:0".parse().unwrap(), SECRET).unwrap();
        let server = ProxyServer::bind(config).await.unwrap();
        let listen = server.local_addr().unwrap();
        let stats = server.stats();
        let (stop, signal) = watch::channel(false);
        let (network, generation) = watch::channel(0);
        let run = tokio::spawn(server.run_with_network_changes(signal, generation));

        let mut old = TcpStream::connect(listen).await.unwrap();
        while stats.snapshot().active != 1 {
            tokio::task::yield_now().await;
        }
        network.send(1).unwrap();
        assert_eq!(old.read(&mut [0]).await.unwrap(), 0);

        let mut new = TcpStream::connect(listen).await.unwrap();
        while stats.snapshot().accepted != 2 {
            tokio::task::yield_now().await;
        }
        assert_eq!(stats.snapshot().active, 1);
        stop.send(true).unwrap();
        run.await.unwrap().unwrap();
        assert_eq!(new.read(&mut [0]).await.unwrap(), 0);
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn respects_a_stricter_configured_client_limit() {
    timeout(TEST_LIMIT, async {
        let config = ProxyConfig::telegram_direct("127.0.0.1:0".parse().unwrap(), SECRET)
            .unwrap()
            .with_connection_limits(2, 1)
            .unwrap();
        let server = ProxyServer::bind(config).await.unwrap();
        let listen = server.local_addr().unwrap();
        let stats = server.stats();
        let (stop, signal) = watch::channel(false);
        let run = tokio::spawn(server.run(signal));
        let first = TcpStream::connect(listen).await.unwrap();
        while stats.snapshot().active != 1 {
            tokio::task::yield_now().await;
        }
        let mut second = TcpStream::connect(listen).await.unwrap();
        assert_eq!(second.read(&mut [0]).await.unwrap(), 0);
        assert_eq!(stats.snapshot().denied, 1);
        assert_eq!(stats.snapshot().active, 1);
        drop(first);
        stop.send(true).unwrap();
        run.await.unwrap().unwrap();
    })
    .await
    .unwrap();
}
