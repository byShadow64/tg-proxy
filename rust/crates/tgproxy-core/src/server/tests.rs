use super::*;
use crate::obfuscated::fixtures::{client_init, relay_peer, relay_peer_for_dc};
use tokio::time::timeout;

const SECRET: [u8; 16] = [0x5a; 16];
const TEST_LIMIT: Duration = Duration::from_secs(3);

#[tokio::test(start_paused = true)]
async fn transient_accept_errors_back_off_and_keep_the_listener_available() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let (client, accepted) = tokio::join!(
        TcpStream::connect(listener.local_addr().unwrap()),
        listener.accept(),
    );
    let mut replies = [
        Err(io::ErrorKind::ConnectionReset.into()),
        Err(io::ErrorKind::OutOfMemory.into()),
        accepted,
    ]
    .into_iter();
    let start = Instant::now();
    let (socket, peer) = accept_client(|| std::future::ready(replies.next().unwrap()))
        .await
        .unwrap();
    assert_eq!(peer, client.unwrap().local_addr().unwrap());
    assert!(start.elapsed() >= Duration::from_millis(75));
    assert!(socket.nodelay().unwrap());
}

#[tokio::test(start_paused = true)]
async fn accept_retry_is_cancellable_and_does_not_hide_permanent_errors() {
    let mut attempts = 0;
    let cancelled = timeout(
        Duration::from_millis(100),
        accept_client(|| {
            attempts += 1;
            std::future::ready(Err(io::ErrorKind::ConnectionAborted.into()))
        }),
    )
    .await;
    assert!(cancelled.is_err());
    assert_eq!(attempts, 3);
    for (kind, expected) in [
        (io::ErrorKind::InvalidInput, 1),
        (io::ErrorKind::PermissionDenied, 1),
        (io::ErrorKind::Other, 6),
    ] {
        attempts = 0;
        let err = accept_client(|| {
            attempts += 1;
            std::future::ready(Err(kind.into()))
        })
        .await
        .unwrap_err();
        assert_eq!(err.kind(), kind);
        assert_eq!(attempts, expected);
    }
}

#[tokio::test(start_paused = true)]
async fn silent_probes_and_slow_partial_headers_share_one_deadline() {
    let (mut client, mut peer) = tokio::io::duplex(INIT_LEN);
    let deadline = Instant::now() + HANDSHAKE_TIMEOUT;
    assert_eq!(read_client_init(&mut client, deadline).await.unwrap(), None);
    assert!(Instant::now() >= deadline);

    let deadline = Instant::now() + HANDSHAKE_TIMEOUT;
    let (result, ()) = tokio::join!(read_client_init(&mut client, deadline), async {
        tokio::time::sleep(HANDSHAKE_TIMEOUT - Duration::from_secs(1)).await;
        peer.write_all(&[1]).await.unwrap();
    },);
    assert_eq!(result.unwrap_err().kind(), io::ErrorKind::TimedOut);
    assert!(Instant::now() < deadline + Duration::from_millis(10));

    let (mut client, mut peer) = tokio::io::duplex(5);
    let (result, sent) = tokio::join!(
        read_client_init(&mut client, Instant::now() + HANDSHAKE_TIMEOUT),
        peer.write_all(&[7; INIT_LEN]),
    );
    sent.unwrap();
    assert_eq!(result.unwrap(), Some([7; INIT_LEN]));
}

#[tokio::test]
async fn only_partial_headers_count_as_invalid_when_a_client_closes_early() {
    timeout(TEST_LIMIT, async {
        let (upstream, listen, stats, stop, server) = fixture(|_, _| true).await;
        for (len, invalid) in [(0, 0), (1, 1), (INIT_LEN - 1, 2)] {
            let mut client = TcpStream::connect(listen).await.unwrap();
            client.write_all(&[1; INIT_LEN][..len]).await.unwrap();
            client.shutdown().await.unwrap();
            assert_eq!(client.read(&mut [0]).await.unwrap(), 0);
            assert_eq!(stats.snapshot().invalid_handshakes, invalid);
        }
        assert!(
            timeout(Duration::from_millis(100), upstream.accept())
                .await
                .is_err()
        );
        stop.send(true).unwrap();
        server.await.unwrap().unwrap();
        assert_eq!(stats.snapshot().active, 0);
    })
    .await
    .unwrap();
}

async fn close_empty_probe(listen: SocketAddr, stats: &ProxyStats) {
    let mut activity = stats.subscribe_activity();
    let mut probe = TcpStream::connect(listen).await.unwrap();
    assert_eq!(activity.changed().await, Some(1));
    probe.shutdown().await.unwrap();
    assert_eq!(probe.read(&mut [0]).await.unwrap(), 0);
    assert_eq!(activity.changed().await, Some(0));
    let snapshot = stats.snapshot();
    assert_eq!(snapshot.accepted, 1);
    assert_eq!(snapshot.invalid_handshakes, 0);
    assert_eq!(snapshot.upstream_failures, 0);
    assert_eq!(snapshot.tcp_connections, 0);
}

#[tokio::test]
async fn empty_probe_returns_the_only_slot_to_the_next_authenticated_client() {
    check_single_slot_after_probe(false).await;
}

#[tokio::test]
async fn stale_link_after_empty_probe_only_rejects_the_outdated_secret() {
    check_single_slot_after_probe(true).await;
}

async fn check_single_slot_after_probe(try_stale_link: bool) {
    timeout(TEST_LIMIT, async {
        let upstream = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mut config = ProxyConfig::telegram_direct("127.0.0.1:0".parse().unwrap(), SECRET)
            .unwrap()
            .with_connection_limits(1, 1)
            .unwrap();
        config.routes.local_fixture = Some(upstream.local_addr().unwrap());
        let server = ProxyServer::bind(config).await.unwrap();
        let listen = server.local_addr().unwrap();
        let stats = server.stats();
        let (stop, signal) = watch::channel(false);
        let run = tokio::spawn(server.run(signal));
        let mut validated = stats.subscribe_validated();
        close_empty_probe(listen, &stats).await;
        assert_eq!(validated.current(), 0);

        let mut activity = stats.subscribe_activity();
        if try_stale_link {
            // Observe admission before sending the stale header so the watch
            // channel cannot coalesce its open and close into one update.
            let mut stale = TcpStream::connect(listen).await.unwrap();
            assert_eq!(activity.changed().await, Some(1));
            let (old_init, _, _) = client_init(&[0xff; 16], 2);
            stale.write_all(&old_init).await.unwrap();
            assert_eq!(stale.read(&mut [0]).await.unwrap(), 0);
            assert_eq!(activity.changed().await, Some(0));
            let snapshot = stats.snapshot();
            assert_eq!(snapshot.accepted, 2);
            assert_eq!(snapshot.denied, 0);
            assert_eq!(snapshot.invalid_handshakes, 1);
            assert_eq!(snapshot.tcp_connections, 0);
            assert_eq!(snapshot.upstream_failures, 0);
        }

        // A zero active count alone would not detect a leaked admission permit.
        assert_eq!(validated.current(), 0);
        let mut client = TcpStream::connect(listen).await.unwrap();
        assert_eq!(activity.changed().await, Some(1));
        let (init, _, mut incoming) = client_init(&SECRET, 2);
        client.write_all(&init).await.unwrap();
        assert_eq!(validated.changed().await, Some(1));
        let (mut peer, _) = upstream.accept().await.unwrap();
        let mut relay = [0; INIT_LEN];
        peer.read_exact(&mut relay).await.unwrap();
        let (_, mut outgoing) = relay_peer(&relay);
        let mut reply = *b"ready";
        outgoing.apply_keystream(&mut reply);
        peer.write_all(&reply).await.unwrap();
        client.read_exact(&mut reply).await.unwrap();
        incoming.apply_keystream(&mut reply);
        assert_eq!(&reply, b"ready");
        stop.send(true).unwrap();
        run.await.unwrap().unwrap();
        assert_eq!(activity.changed().await, Some(0));
        let snapshot = stats.snapshot();
        let rejected = u64::from(try_stale_link);
        assert_eq!(snapshot.accepted, 2 + rejected);
        assert_eq!(snapshot.denied, 0);
        assert_eq!(snapshot.invalid_handshakes, rejected);
        assert_eq!(snapshot.tcp_connections, 1);
        assert_eq!(snapshot.upstream_failures, 0);
        assert_eq!(snapshot.active, 0);
    })
    .await
    .unwrap();
}

#[cfg(feature = "websocket")]
#[test]
fn failed_websocket_init_counts_once_and_cannot_fall_back() {
    let stats = ProxyStats::default();
    assert!(matches!(stats.record_websocket_setup(Ok(None)), Ok(None)));
    assert_eq!(stats.snapshot().upstream_failures, 0);
    for (index, kind) in [io::ErrorKind::BrokenPipe, io::ErrorKind::TimedOut]
        .into_iter()
        .enumerate()
    {
        let result = stats.record_websocket_setup(Err(kind.into()));
        assert!(matches!(result, Err(error) if error.kind() == kind));
        let snapshot = stats.snapshot();
        assert_eq!(snapshot.upstream_failures, index as u64 + 1);
        assert_eq!(snapshot.websocket_connections, 0);
    }
}

#[tokio::test(start_paused = true)]
async fn background_idle_preserves_cipher_state_and_stop_cancels_a_blocked_write() {
    let (init, mut client_cipher, _) = client_init(&SECRET, 2);
    let hello = obfuscated::inspect(&init, &SECRET, false).unwrap();
    let relay = hello.relay_init().unwrap();
    let [decode, encode, _, _] = hello.ciphers(&SECRET, &relay);
    let (mut peer_cipher, _) = relay_peer(&relay);
    let (mut client, source) = tokio::io::duplex(32);
    let (destination, mut peer) = tokio::io::duplex(4);
    let count = Arc::new(AtomicU64::new(0));
    let observed = count.clone();
    let mut sessions = tokio::task::JoinSet::new();
    sessions.spawn(async move {
        forward(
            source,
            destination,
            decode,
            encode,
            &count,
            Vec::new(),
            None,
        )
        .await
    });

    for mut bytes in [*b"ping", *b"back"] {
        let expected = bytes;
        client_cipher.apply_keystream(&mut bytes);
        client.write_all(&bytes).await.unwrap();
        peer.read_exact(&mut bytes).await.unwrap();
        peer_cipher.apply_keystream(&mut bytes);
        assert_eq!(bytes, expected);
        tokio::time::advance(RELAY_WRITE_TIMEOUT * 20).await;
    }

    let mut pending = *b"12345678";
    client_cipher.apply_keystream(&mut pending);
    client.write_all(&pending).await.unwrap();
    let mut first = [peer.read_u8().await.unwrap()];
    peer_cipher.apply_keystream(&mut first);
    assert_eq!(first, *b"1");
    let started = Instant::now();
    sessions.shutdown().await;
    assert_eq!(started.elapsed(), Duration::ZERO);
    assert_eq!(observed.load(Relaxed), 8);
    assert_eq!(client.read(&mut [0]).await.unwrap(), 0);
}

#[tokio::test(start_paused = true)]
async fn relay_write_follows_partial_progress_exactly_once() {
    let (mut writer, mut peer) = tokio::io::duplex(4);
    let payload = *b"1234abcd5678efgh";
    let (result, delivered) = tokio::join!(write_relay_chunk(&mut writer, &payload), async {
        let mut bytes = [0; 16];
        for chunk in bytes.chunks_mut(4) {
            tokio::time::sleep(RELAY_WRITE_TIMEOUT / 2).await;
            timeout(RELAY_WRITE_TIMEOUT, peer.read_exact(chunk))
                .await
                .unwrap()
                .unwrap();
        }
        bytes
    });
    result.unwrap();
    assert_eq!(delivered, payload);
}

#[tokio::test(start_paused = true)]
async fn relay_timeout_covers_the_final_flush() {
    let (writer, mut peer) = tokio::io::duplex(1);
    let mut buffered = tokio::io::BufWriter::with_capacity(16, writer);
    let started = tokio::time::Instant::now();
    let error = write_relay_chunk(&mut buffered, b"data").await.unwrap_err();
    assert_eq!(error.kind(), io::ErrorKind::TimedOut);
    assert_eq!(started.elapsed(), RELAY_WRITE_TIMEOUT);
    assert_eq!(peer.read_u8().await.unwrap(), b'd');
}

#[tokio::test(start_paused = true)]
async fn relay_zero_write_stops_after_the_delivered_prefix() {
    let mut buffer = [0; 4];
    let mut output = io::Cursor::new(buffer.as_mut_slice());
    let started = tokio::time::Instant::now();
    let error = write_relay_chunk(&mut output, b"sentpending")
        .await
        .unwrap_err();
    assert_eq!(error.kind(), io::ErrorKind::WriteZero);
    assert_eq!(started.elapsed(), Duration::ZERO);
    assert_eq!(&buffer, b"sent");
}

#[tokio::test(start_paused = true)]
async fn relay_write_times_out_from_last_partial_write() {
    let (mut writer, mut peer) = tokio::io::duplex(4);
    let started = tokio::time::Instant::now();
    let (result, ()) = tokio::join!(write_relay_chunk(&mut writer, &[7; 16]), async {
        tokio::time::sleep(RELAY_WRITE_TIMEOUT / 2).await;
        peer.read_exact(&mut [0; 4]).await.unwrap();
    });
    assert_eq!(result.unwrap_err().kind(), io::ErrorKind::TimedOut);
    assert_eq!(
        started.elapsed(),
        RELAY_WRITE_TIMEOUT + RELAY_WRITE_TIMEOUT / 2
    );
}

#[tokio::test(start_paused = true)]
async fn relay_write_releases_when_a_peer_stops_reading() {
    let (mut writer, _slow_peer) = tokio::io::duplex(1);
    let started = tokio::time::Instant::now();
    let error = write_relay_chunk(&mut writer, b"local relay data")
        .await
        .unwrap_err();
    assert_eq!(error.kind(), io::ErrorKind::TimedOut);
    assert_eq!(started.elapsed(), RELAY_WRITE_TIMEOUT);
}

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

#[tokio::test(start_paused = true)]
async fn media_seek_cancels_pending_setup_and_releases_the_next_dial() {
    let dialer = Dialer::default();
    let address = "127.0.0.1:443".parse().unwrap();
    let (mut client, mut peer) = tokio::io::duplex(128);
    let (started, ready) = tokio::sync::oneshot::channel();
    let opening = dialer.connect(address, UPSTREAM_SETUP_TIMEOUT, async {
        started.send(()).unwrap();
        std::future::pending::<io::Result<()>>().await
    });
    let mut prefix = Vec::new();
    peer.write_all(b"old media request").await.unwrap();
    let start = Instant::now();
    let (result, ()) = timeout(TEST_LIMIT, async {
        tokio::join!(
            setup_while_connected(&mut client, &mut prefix, opening),
            async {
                ready.await.unwrap();
                tokio::time::sleep(Duration::from_millis(60)).await;
                peer.shutdown().await.unwrap();
            }
        )
    })
    .await
    .unwrap();
    assert_eq!(result.unwrap(), None);
    assert_eq!(prefix.concat(), b"old media request");
    let next = dialer.connect(address, UPSTREAM_SETUP_TIMEOUT, async { Ok(12) });
    assert_eq!(timeout(TEST_LIMIT, next).await.unwrap(), Some(12));
    // Virtual time includes the user's 60 ms before seeking. The next
    // request must get the slot immediately, without a setup retry timer.
    assert!(start.elapsed() < Duration::from_millis(65));
}

#[tokio::test]
async fn media_tcp_fallback_forwards_early_bytes_and_later_input_once() {
    timeout(TEST_LIMIT, async {
        let (upstream, listen, stats, stop, server) = fixture(|_, _| true).await;
        let mut client = TcpStream::connect(listen).await.unwrap();
        let (init, mut outgoing, _) = client_init(&SECRET, -2);
        let mut early = *b"two earlier chunks";
        outgoing.apply_keystream(&mut early);
        client
            .write_all(&[&init[..], &early].concat())
            .await
            .unwrap();
        let (mut connection, _) = upstream.accept().await.unwrap();
        let mut relay = [0; INIT_LEN];
        connection.read_exact(&mut relay).await.unwrap();
        let (mut incoming, _) = relay_peer_for_dc(&relay, -2);
        connection.read_exact(&mut early).await.unwrap();
        incoming.apply_keystream(&mut early);
        assert_eq!(&early, b"two earlier chunks");
        let mut later = *b"the next request";
        outgoing.apply_keystream(&mut later);
        client.write_all(&later).await.unwrap();
        connection.read_exact(&mut later).await.unwrap();
        incoming.apply_keystream(&mut later);
        assert_eq!(&later, b"the next request");
        stop.send(true).unwrap();
        server.await.unwrap().unwrap();
        assert_eq!(
            stats.snapshot().bytes_up,
            (early.len() + later.len()) as u64
        );
    })
    .await
    .unwrap();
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
                reply_bytes: response.len() as u64,
                tcp_connections: 1,
                websocket_connections: 0,
                relay_connections: 0,
                worker_connections: 0,
                helper_connections: 0,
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

#[cfg(feature = "websocket")]
#[tokio::test]
async fn android_rejects_foreign_protocols_before_websocket_setup() {
    use std::sync::atomic::AtomicUsize;

    let mut config = ProxyConfig::telegram_direct("127.0.0.1:0".parse().unwrap(), SECRET)
        .unwrap()
        .with_android_websocket();
    assert!(!config.routes.allows_direct_tcp());
    let opens = Arc::new(AtomicUsize::default());
    config.websocket.as_mut().unwrap().offline_opens = Some(Arc::clone(&opens));
    let stats = ProxyStats::default();
    let dialer = Dialer::default();
    let mut invalid = Vec::new();
    for prefix in [
        b"GET / HTTP/1.1\r\nHost: example.org\r\n\r\n".as_slice(),
        b"CONNECT example.org:443 HTTP/1.1\r\n\r\n",
        b"\x05\x01\x00",
        b"\x16\x03\x01\x02",
        b"\x13BitTorrent protocol",
    ] {
        let mut frame = [0; INIT_LEN];
        frame[..prefix.len()].copy_from_slice(prefix);
        invalid.push(frame);
    }
    invalid.push(client_init(&[0xff; 16], 2).0);
    for dc in [0, 6, -6, 204, -10_000, 10_004, i16::MIN, i16::MAX] {
        invalid.push(client_init(&SECRET, dc).0);
    }
    for capacity in [INIT_LEN, 7] {
        for frame in &invalid {
            let (mut client, mut peer) = tokio::io::duplex(capacity);
            let (init, sent) = tokio::join!(
                read_client_init(&mut client, Instant::now() + HANDSHAKE_TIMEOUT),
                peer.write_all(frame),
            );
            sent.unwrap();
            relay_client(client, init.unwrap().unwrap(), &config, &dialer, &stats)
                .await
                .unwrap();
        }
    }
    assert_eq!(opens.load(Relaxed), 0);
    assert_eq!(
        stats.snapshot().invalid_handshakes,
        2 * invalid.len() as u64
    );
    assert_eq!(stats.snapshot().upstream_failures, 0);

    // Both positive controls must reach the same interception point.
    for dc in [2, -2] {
        let (client, _peer) = tokio::io::duplex(INIT_LEN);
        let init = client_init(&SECRET, dc).0;
        relay_client(client, init, &config, &dialer, &stats)
            .await
            .unwrap();
    }
    assert_eq!(opens.load(Relaxed), 2);
    assert_eq!(stats.snapshot().upstream_failures, 2);
    assert_eq!(stats.snapshot().tcp_connections, 0);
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
        let mut activity = stats.subscribe_activity();
        let (stop, signal) = watch::channel(false);
        let (network, generation) = watch::channel(0);
        let run = tokio::spawn(server.run_with_network_changes(signal, generation));

        let mut old = TcpStream::connect(listen).await.unwrap();
        assert_eq!(activity.changed().await, Some(1));
        network.send(1).unwrap();
        assert_eq!(old.read(&mut [0]).await.unwrap(), 0);
        assert_eq!(activity.changed().await, Some(0));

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

#[cfg(feature = "websocket")]
#[tokio::test]
async fn route_refresh_keeps_sessions_and_cannot_replace_a_network_change() {
    timeout(TEST_LIMIT, async {
        let config = ProxyConfig::telegram_direct("127.0.0.1:0".parse().unwrap(), SECRET)
            .unwrap()
            .with_android_websocket();
        let server = ProxyServer::bind(config).await.unwrap();
        let listen = server.local_addr().unwrap();
        let stats = server.stats();
        let mut activity = stats.subscribe_activity();
        let (stop, signal) = watch::channel(false);
        let (network, network_changes) = watch::channel(0);
        let (routes, route_changes) = watch::channel(0);
        let run =
            tokio::spawn(server.run_with_route_changes(signal, network_changes, route_changes));

        let mut first = TcpStream::connect(listen).await.unwrap();
        assert_eq!(activity.changed().await, Some(1));
        routes.send(1).unwrap();
        // The loop services available network changes before accepting another client.
        let mut second = TcpStream::connect(listen).await.unwrap();
        assert_eq!(activity.changed().await, Some(2));

        // Queue a hard change followed by a newer refresh before the loop resumes.
        network.send(1).unwrap();
        routes.send(2).unwrap();
        assert_eq!(first.read(&mut [0]).await.unwrap(), 0);
        assert_eq!(second.read(&mut [0]).await.unwrap(), 0);

        let mut current = TcpStream::connect(listen).await.unwrap();
        while stats.snapshot().accepted != 3 {
            tokio::task::yield_now().await;
        }
        assert_eq!(stats.snapshot().active, 1);
        stop.send(true).unwrap();
        run.await.unwrap().unwrap();
        assert_eq!(current.read(&mut [0]).await.unwrap(), 0);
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

#[cfg(feature = "fake-tls")]
mod masking {
    use super::*;
    use ring::hmac;

    fn signed_hello(secret: &[u8; 16]) -> [u8; 76] {
        let mut hello = [0; 76];
        hello[..11].copy_from_slice(&[0x16, 3, 1, 0, 71, 1, 0, 0, 67, 3, 3]);
        hello[43] = 32;
        hello[44..].fill(0x33);
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_secs() as u32;
        let digest = hmac::sign(&hmac::Key::new(hmac::HMAC_SHA256, secret), &hello);
        hello[11..43].copy_from_slice(digest.as_ref());
        for (byte, timestamp) in hello[39..43].iter_mut().zip(now.to_le_bytes()) {
            *byte ^= timestamp;
        }
        hello
    }

    #[tokio::test]
    async fn authenticates_the_outer_and_inner_handshakes_before_forwarding() {
        timeout(TEST_LIMIT, async {
            let upstream = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let mut config = ProxyConfig::telegram_direct("127.0.0.1:0".parse().unwrap(), SECRET)
                .unwrap()
                .with_fake_tls_domain("example.org".to_owned())
                .unwrap()
                .with_connection_limits(1, 1)
                .unwrap();
            config.routes.local_fixture = Some(upstream.local_addr().unwrap());
            let server = ProxyServer::bind(config).await.unwrap();
            let listen = server.local_addr().unwrap();
            let stats = server.stats();
            let (stop, signal) = watch::channel(false);
            let run = tokio::spawn(server.run(signal));

            close_empty_probe(listen, &stats).await;
            let mut invalid = TcpStream::connect(listen).await.unwrap();
            invalid.write_all(&signed_hello(&[0; 16])).await.unwrap();
            assert_eq!(invalid.read(&mut [0]).await.unwrap(), 0);
            assert!(
                timeout(Duration::from_millis(100), upstream.accept())
                    .await
                    .is_err()
            );

            let mut tcp = TcpStream::connect(listen).await.unwrap();
            tcp.write_all(&signed_hello(&SECRET)).await.unwrap();
            for kind in [0x16, 0x14, 0x17] {
                let mut header = [0; 5];
                tcp.read_exact(&mut header).await.unwrap();
                assert_eq!(header[0], kind);
                let mut body = vec![0; u16::from_be_bytes([header[3], header[4]]) as usize];
                tcp.read_exact(&mut body).await.unwrap();
            }
            let mut client = FakeTlsIo::new(tcp);
            let (init, mut to_proxy, mut from_proxy) = client_init(&SECRET, 2);
            client.write_all(&init).await.unwrap();
            client.flush().await.unwrap();
            let (mut relay, _) = upstream.accept().await.unwrap();
            let mut init = [0; INIT_LEN];
            relay.read_exact(&mut init).await.unwrap();
            let (mut from_relay, mut to_relay) = relay_peer(&init);
            let mut send = *b"synthetic upload";
            to_proxy.apply_keystream(&mut send);
            client.write_all(&send).await.unwrap();
            client.flush().await.unwrap();
            let mut read = [0; 16];
            relay.read_exact(&mut read).await.unwrap();
            from_relay.apply_keystream(&mut read);
            assert_eq!(&read, b"synthetic upload");

            let mut send = *b"synthetic reply";
            to_relay.apply_keystream(&mut send);
            relay.write_all(&send).await.unwrap();
            let mut read = [0; 15];
            client.read_exact(&mut read).await.unwrap();
            from_proxy.apply_keystream(&mut read);
            assert_eq!(&read, b"synthetic reply");
            stop.send(true).unwrap();
            run.await.unwrap().unwrap();
            assert_eq!(stats.snapshot().invalid_handshakes, 1);
        })
        .await
        .unwrap();
    }
}
