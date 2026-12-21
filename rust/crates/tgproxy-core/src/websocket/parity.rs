use super::{tests::serve_test_socket, *};
use crate::{Transport, packets::BufferBudget};
use ctr::cipher::KeyIvInit;
use tokio::time::advance;

const KEY: DataCenter = DataCenter {
    id: 2,
    test: false,
    media: false,
};

fn cipher() -> Cipher {
    Cipher::new(&[5; 32].into(), &[6; 16].into())
}

fn encrypted_packet() -> Vec<u8> {
    let mut request = vec![4, 0, 0, 0, 1, 2, 3, 4];
    cipher().apply_keystream(&mut request);
    request
}

#[tokio::test]
async fn media_and_short_replies_keep_exact_bytes_and_counts_in_both_modes() {
    let lengths = [7, 0, COPY_BUFFER_SIZE * 3 + 13, 19, COPY_BUFFER_SIZE + 1];
    let media_key = DataCenter { media: true, ..KEY };
    let media_byte = |message: usize, offset: usize| (message + offset % 251) as u8;

    for mode in [
        WebSocketMode::Desktop,
        WebSocketMode::DesktopMedia(media_key),
        WebSocketMode::Android(media_key),
    ] {
        timeout(Duration::from_secs(5), async {
            let (destination, roots, accepted) =
                serve_test_socket(false, "kws2.web.telegram.org").await;
            let route = WebSocketRoute::with_roots(roots);
            let opened = route
                .open(mode, &[destination], &[0x5a; INIT_LEN])
                .await
                .unwrap()
                .unwrap();
            let mut upstream = accepted.await.unwrap().unwrap();
            assert_eq!(
                upstream.next().await.unwrap().unwrap().into_data(),
                [0x5a; INIT_LEN].as_slice()
            );
            let (mut client, mut relay) = tokio::io::duplex(8192);
            let stats = ProxyStats::default();
            let client_cipher = || Cipher::new(&[8; 32].into(), &[9; 16].into());
            let relay_stream = route.relay(
                opened,
                &mut relay,
                [cipher(), cipher(), cipher(), client_cipher()],
                Packets::new(Transport::Intermediate, Arc::new(BufferBudget::default())),
                &stats,
            );
            let peer =
                async {
                    let send = async {
                        let mut encryption = cipher();
                        for (message, length) in lengths.into_iter().enumerate() {
                            let mut bytes: Vec<_> = (0..length)
                                .map(|offset| media_byte(message, offset))
                                .collect();
                            encryption.apply_keystream(&mut bytes);
                            upstream.send(Message::Binary(bytes.into())).await.unwrap();
                        }
                    };
                    let receive =
                        async {
                            let mut decryption = client_cipher();
                            for (message, length) in lengths.into_iter().enumerate() {
                                let mut bytes = vec![0; length];
                                client.read_exact(&mut bytes).await.unwrap();
                                decryption.apply_keystream(&mut bytes);
                                assert!(bytes.iter().enumerate().all(|(offset, byte)| {
                                    *byte == media_byte(message, offset)
                                }));
                            }
                        };
                    tokio::join!(send, receive);
                    upstream.close(None).await.unwrap();
                };
            let (result, ()) = tokio::join!(relay_stream, peer);
            result.unwrap();
            assert_eq!(
                stats.snapshot().bytes_down,
                lengths.iter().sum::<usize>() as u64
            );
        })
        .await
        .unwrap();
    }
}

#[tokio::test]
async fn streams_data_before_a_whole_frame_arrives_and_confirms_only_application_bytes() {
    timeout(Duration::from_secs(5), async {
        let (active, roots, accepted) = serve_test_socket(false, "kws2.web.telegram.org").await;
        let routes = [
            Destination::dns(
                "kws2.example.org".into(),
                "/apiws".into(),
                WebSocketKind::Relay,
            ),
            active.clone(),
        ];
        let route = WebSocketRoute::with_roots(roots);
        let opened = route
            .open(WebSocketMode::Android(KEY), &[active], &[0x5a; INIT_LEN])
            .await
            .unwrap()
            .unwrap();
        let mut upstream = accepted.await.unwrap().unwrap();
        assert_eq!(
            upstream.next().await.unwrap().unwrap().into_data(),
            [0x5a; INIT_LEN].as_slice()
        );
        let (mut client, mut relay) = tokio::io::duplex(128);
        let stats = ProxyStats::default();
        let transfer = route.relay(
            opened,
            &mut relay,
            [cipher(), cipher(), cipher(), cipher()],
            Packets::new(Transport::Intermediate, Arc::new(BufferBudget::default())),
            &stats,
        );
        let peer = async {
            upstream.send(Message::Ping(vec![7].into())).await.unwrap();
            assert_eq!(
                upstream.next().await.unwrap().unwrap(),
                Message::Pong(vec![7].into())
            );
            upstream
                .send(Message::Binary(Vec::new().into()))
                .await
                .unwrap();
            assert_eq!(
                route.candidates(WebSocketMode::Android(KEY), &routes),
                vec![&routes[0], &routes[1]]
            );

            let request = encrypted_packet();
            client.write_all(&request).await.unwrap();
            assert_eq!(upstream.next().await.unwrap().unwrap().into_data(), request);
            // A standalone transport acknowledgement is forwarded without
            // establishing the route as a working path for payloads.
            upstream
                .send(Message::Binary(vec![9; 4].into()))
                .await
                .unwrap();
            let mut ack = [0; 4];
            client.read_exact(&mut ack).await.unwrap();
            assert_eq!(ack, [9; 4]);
            assert_eq!(stats.snapshot().reply_bytes, 0);
            assert_eq!(
                route.candidates(WebSocketMode::Android(KEY), &routes),
                vec![&routes[0], &routes[1]]
            );

            // Forward a real reply incrementally, qualifying it only once
            // more than an acknowledgement's worth of data has arrived.
            upstream
                .get_mut()
                .write_all(&[0x82, 126, 0, 126, 42])
                .await
                .unwrap();
            upstream.get_mut().flush().await.unwrap();
            assert_eq!(client.read_u8().await.unwrap(), 42);
            assert_eq!(
                route.candidates(WebSocketMode::Android(KEY), &routes),
                vec![&routes[0], &routes[1]]
            );
            upstream.get_mut().write_all(&[43; 125]).await.unwrap();
            upstream.get_mut().flush().await.unwrap();
            let mut remainder = [0; 125];
            client.read_exact(&mut remainder).await.unwrap();
            assert_eq!(remainder, [43; 125]);
            assert_eq!(
                route.candidates(WebSocketMode::Android(KEY), &routes),
                vec![&routes[1], &routes[0]]
            );
            upstream.close(None).await.unwrap();
            assert!(matches!(upstream.next().await, Some(Ok(Message::Close(_)))));
        };
        let (result, ()) = tokio::join!(transfer, peer);
        result.unwrap();
        assert_eq!(stats.snapshot().bytes_up, 8);
        assert_eq!(stats.snapshot().bytes_down, 130);
        assert!(stats.snapshot().reply_bytes > 0);
        assert!(stats.snapshot().reply_bytes <= 126);
        assert_eq!(stats.snapshot().upstream_failures, 0);
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn relay_does_not_time_out_a_peer_while_delivering_to_a_slow_client() {
    let (mut active, roots, accepted) = serve_test_socket(false, "kws2.web.telegram.org").await;
    active.kind = WebSocketKind::Relay;
    let route = WebSocketRoute::with_roots(roots);
    let opened = route
        .open(WebSocketMode::Android(KEY), &[active], &[0x5a; INIT_LEN])
        .await
        .unwrap()
        .unwrap();
    let mut upstream = accepted.await.unwrap().unwrap();
    assert_eq!(
        upstream.next().await.unwrap().unwrap().into_data(),
        [0x5a; INIT_LEN].as_slice()
    );
    let (mut client, mut relay) = tokio::io::duplex(1);
    let stats = ProxyStats::default();
    let transfer = route.relay(
        opened,
        &mut relay,
        [cipher(), cipher(), cipher(), cipher()],
        Packets::new(Transport::Intermediate, Arc::new(BufferBudget::default())),
        &stats,
    );
    tokio::pin!(transfer);
    // Both fragments are already on the wire. The local client takes
    // longer than a continuation timeout to consume the first one.
    let mut frames = vec![0x02, 14];
    frames.extend_from_slice(&[9; 14]);
    frames.extend_from_slice(&[0x80, 1, 10]);
    upstream.get_mut().write_all(&frames).await.unwrap();
    upstream.get_mut().flush().await.unwrap();
    tokio::select! {
        result = &mut transfer => panic!("relay ended before delivery: {result:?}"),
        first = timeout(Duration::from_secs(3), client.read_u8()) => {
            assert_eq!(first.unwrap().unwrap(), 9);
        }
    }

    // The local reader makes progress, but forwarding one chunk takes
    // longer than an entire Ping/Pong cycle. The relay cannot read a Pong yet.
    tokio::time::pause();
    let mut cx = Context::from_waker(std::task::Waker::noop());
    for _ in 1..14 {
        advance(WRITE_TIMEOUT / 3).await;
        assert!(transfer.as_mut().poll(&mut cx).is_pending());
        assert_eq!(client.read_u8().await.unwrap(), 9);
    }
    assert!(transfer.as_mut().poll(&mut cx).is_pending());
    assert_eq!(
        timeout(Duration::from_secs(1), client.read_u8())
            .await
            .unwrap()
            .unwrap(),
        10
    );
    assert_eq!(stats.snapshot().bytes_down, 15);
    // After delivery the idle watchdog must still detect a dead upstream.
    let error = timeout(
        KEEPALIVE_INTERVAL + KEEPALIVE_REPLY_TIMEOUT + Duration::from_secs(1),
        transfer,
    )
    .await
    .unwrap()
    .unwrap_err();
    assert_eq!(error.kind(), io::ErrorKind::TimedOut);
}

#[tokio::test]
async fn stalled_media_client_releases_the_websocket_in_both_modes() {
    let media = DataCenter { media: true, ..KEY };
    for mode in [
        WebSocketMode::Desktop,
        WebSocketMode::DesktopMedia(media),
        WebSocketMode::Android(media),
    ] {
        let (active, roots, accepted) = serve_test_socket(false, "kws2.web.telegram.org").await;
        let route = WebSocketRoute::with_roots(roots);
        let routes = [active];
        let opened = route
            .open(mode, &routes, &[0x5a; INIT_LEN])
            .await
            .unwrap()
            .unwrap();
        let mut upstream = accepted.await.unwrap().unwrap();
        assert_eq!(
            upstream.next().await.unwrap().unwrap().into_data(),
            [0x5a; INIT_LEN].as_slice()
        );
        let (mut client, mut relay) = tokio::io::duplex(1);
        let stats = ProxyStats::default();
        let transfer = route.relay(
            opened,
            &mut relay,
            [cipher(), cipher(), cipher(), cipher()],
            Packets::new(Transport::Intermediate, Arc::new(BufferBudget::default())),
            &stats,
        );
        tokio::pin!(transfer);
        upstream
            .send(Message::Binary(vec![9; 32].into()))
            .await
            .unwrap();
        // Keep the client connected but stop consuming data after one byte.
        tokio::select! {
            result = &mut transfer => panic!("relay ended before delivery: {result:?}"),
            first = timeout(Duration::from_secs(3), client.read_u8()) => {
                assert_eq!(first.unwrap().unwrap(), 9);
            }
        }
        tokio::time::pause();
        let error = timeout(
            WRITE_TIMEOUT + CLOSE_TIMEOUT + Duration::from_secs(1),
            transfer,
        )
        .await
        .expect("stalled client retained the WebSocket")
        .unwrap_err();
        tokio::time::resume();
        assert_eq!(error.kind(), io::ErrorKind::TimedOut);
        assert_eq!(route.candidates(mode, &routes), vec![&routes[0]]);
        assert_eq!(stats.snapshot().upstream_failures, 0);
    }
}

#[tokio::test]
async fn client_eof_after_request_preserves_route_and_failure_counter() {
    timeout(Duration::from_secs(5), async {
        let (active, roots, accepted) = serve_test_socket(false, "kws2.web.telegram.org").await;
        let route = WebSocketRoute::with_roots(roots);
        let routes = [active];
        let opened = route
            .open(WebSocketMode::Android(KEY), &routes, &[0x5a; INIT_LEN])
            .await
            .unwrap()
            .unwrap();
        let mut upstream = accepted.await.unwrap().unwrap();
        assert_eq!(
            upstream.next().await.unwrap().unwrap().into_data(),
            [0x5a; INIT_LEN].as_slice()
        );
        let (mut client, mut relay) = tokio::io::duplex(128);
        let stats = ProxyStats::default();
        let transfer = route.relay(
            opened,
            &mut relay,
            [cipher(), cipher(), cipher(), cipher()],
            Packets::new(Transport::Intermediate, Arc::new(BufferBudget::default())),
            &stats,
        );
        let peer = async {
            let request = encrypted_packet();
            client.write_all(&request).await.unwrap();
            assert_eq!(upstream.next().await.unwrap().unwrap().into_data(), request);
            client.shutdown().await.unwrap();
        };
        let (result, ()) = tokio::join!(transfer, peer);
        result.unwrap();
        assert_eq!(
            route.candidates(WebSocketMode::Android(KEY), &routes),
            vec![&routes[0]]
        );
        assert_eq!(stats.snapshot().upstream_failures, 0);
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn closed_upstream_cools_down_for_the_next_client_without_replaying() {
    timeout(Duration::from_secs(5), async {
        let (active, roots, accepted) = serve_test_socket(false, "kws2.web.telegram.org").await;
        let unused = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let fallback = Destination::fixed(
            &active.domain,
            &active.path,
            unused.local_addr().unwrap(),
            None,
        );
        let route = WebSocketRoute::with_roots(roots);
        let routes = [active, fallback];
        let opened = route
            .open(WebSocketMode::Android(KEY), &routes, &[0x5a; INIT_LEN])
            .await
            .unwrap()
            .unwrap();
        let mut upstream = accepted.await.unwrap().unwrap();
        assert_eq!(
            upstream.next().await.unwrap().unwrap().into_data(),
            [0x5a; INIT_LEN].as_slice()
        );
        let (mut client, mut relay) = tokio::io::duplex(128);
        let stats = ProxyStats::default();
        let transfer = route.relay(
            opened,
            &mut relay,
            [cipher(), cipher(), cipher(), cipher()],
            Packets::new(Transport::Intermediate, Arc::new(BufferBudget::default())),
            &stats,
        );
        let peer = async {
            let request = encrypted_packet();
            client.write_all(&request).await.unwrap();
            assert_eq!(upstream.next().await.unwrap().unwrap().into_data(), request);
            upstream.close(None).await.unwrap();
        };
        let (result, ()) = tokio::join!(transfer, peer);
        result.unwrap();
        assert_eq!(
            route.candidates(WebSocketMode::Android(KEY), &routes),
            vec![&routes[1]]
        );
        assert_eq!(stats.snapshot().upstream_failures, 1);
        assert!(
            timeout(Duration::from_millis(100), unused.accept())
                .await
                .is_err()
        );
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn media_route_learns_from_a_forwarded_response_after_its_first_request() {
    let key = DataCenter { media: true, ..KEY };
    for mode in [
        WebSocketMode::DesktopMedia(key),
        WebSocketMode::Android(key),
    ] {
        timeout(Duration::from_secs(5), async {
            let (active, roots, accepted) = serve_test_socket(false, "kws2.web.telegram.org").await;
            let previously_measured = Destination::dns(
                "kws2.example.org".into(),
                "/apiws".into(),
                WebSocketKind::Relay,
            );
            let route = WebSocketRoute::with_roots(roots);
            let routes = [previously_measured, active.clone()];
            RouteFeedback {
                streaming: mode.streaming(),
                route: &route,
                key,
                destination: &routes[0],
                generation: route.generation(),
                first_reply_window: INITIAL_RESPONSE_BUDGET,
            }
            .observe_media(
                media::Observation::FirstResponse(Duration::from_secs(2)),
                Instant::now(),
            );
            let opened = route
                .open(mode, &[active], &[0x5a; INIT_LEN])
                .await
                .unwrap()
                .unwrap();
            let mut upstream = accepted.await.unwrap().unwrap();
            assert_eq!(
                upstream.next().await.unwrap().unwrap().into_data(),
                [0x5a; INIT_LEN].as_slice()
            );
            let (mut client, mut relay) = tokio::io::duplex(128);
            let stats = ProxyStats::default();
            let transfer = route.relay(
                opened,
                &mut relay,
                [cipher(), cipher(), cipher(), cipher()],
                Packets::new(Transport::Intermediate, Arc::new(BufferBudget::default())),
                &stats,
            );
            let peer = async {
                let request = encrypted_packet();
                client.write_all(&request).await.unwrap();
                assert_eq!(upstream.next().await.unwrap().unwrap().into_data(), request);
                tokio::time::sleep(Duration::from_millis(20)).await;
                upstream
                    .send(Message::Binary(vec![4; 4].into()))
                    .await
                    .unwrap();
                let mut short = [0; 4];
                client.read_exact(&mut short).await.unwrap();
                assert_eq!(short, [4; 4]);
                assert_eq!(
                    route.candidates(mode, &routes),
                    vec![&routes[0], &routes[1]]
                );

                upstream
                    .send(Message::Binary(vec![5; 64].into()))
                    .await
                    .unwrap();
                let mut body = [0; 64];
                client.read_exact(&mut body).await.unwrap();
                assert_eq!(body, [5; 64]);
                upstream.close(None).await.unwrap();
                assert!(matches!(upstream.next().await, Some(Ok(Message::Close(_)))));
            };
            let (result, ()) = tokio::join!(transfer, peer);
            result.unwrap();
            assert_eq!(
                route.candidates(mode, &routes),
                vec![&routes[1], &routes[0]]
            );
            assert_eq!(stats.snapshot().bytes_up, 8);
            assert_eq!(stats.snapshot().bytes_down, 68);
            route.network_changed();
            assert_eq!(
                route.candidates(mode, &routes),
                vec![&routes[0], &routes[1]]
            );
        })
        .await
        .unwrap();
    }
}

#[tokio::test]
async fn streaming_parser_defers_coalesced_bytes_until_after_upgrade() {
    let response = b"HTTP/1.1 101 WebSocket\r\n\r\n";
    let raw = [response.as_slice(), &[0x82, 2, 17, 18]].concat();
    let mut bounded = HeaderBound::new(raw.as_slice(), true);
    let mut buffer = [0; 128];
    let len = bounded.read(&mut buffer).await.unwrap();
    assert_eq!(&buffer[..len], response);
    let mut frames = android::Frames::new(bounded, 16);
    assert!(matches!(
        frames.next(&mut buffer).await.unwrap(),
        android::Frame::Data(2)
    ));
    assert_eq!(&buffer[..2], &[17, 18]);
}

#[tokio::test(start_paused = true)]
async fn slow_request_does_not_spend_its_reply_budget_during_upload() {
    let (reply, replies) = watch::channel(FirstReply::WaitingForRequest);
    let remaining = INITIAL_RESPONSE_BUDGET - SETUP_TIMEOUT;
    let (client, mut peer) = tokio::io::duplex(4);
    let mut wire = HeaderBound::new(client, false);
    let progress = Arc::clone(&wire.write_progress);
    let deadline = first_reply_deadline(true, replies);
    tokio::pin!(deadline);
    let send = send_frame(&progress, wire.write_all(&[1; 8]));
    let transfer = send_request(send, &reply, remaining);
    let read = async {
        tokio::time::sleep(remaining + Duration::from_secs(1)).await;
        peer.read_exact(&mut [0; 8]).await.unwrap();
    };
    tokio::select! {
        biased;
        result = &mut deadline => panic!("reply timeout while still sending: {result:?}"),
        result = async { tokio::join!(transfer, read) } => result.0.unwrap(),
    }
    let sent = Instant::now();
    advance(remaining / 2).await;
    send_request(async { Ok(()) }, &reply, remaining)
        .await
        .unwrap();
    assert_eq!(deadline.await.unwrap_err().kind(), io::ErrorKind::TimedOut);
    assert_eq!(sent.elapsed(), remaining);
}

#[tokio::test(start_paused = true)]
async fn control_frame_queued_behind_a_slow_upload_keeps_the_wire_order() {
    let (client, mut peer) = tokio::io::duplex(4);
    let wire = HeaderBound::new(client, false);
    let progress = Arc::clone(&wire.write_progress);
    let writer = tokio::sync::Mutex::new(wire);
    let upload = send_frame(&progress, async {
        writer.lock().await.write_all(&[1; 16]).await
    });
    let control = send_frame(&progress, async {
        writer.lock().await.write_all(&[2; 4]).await
    });
    let drain = async {
        for expected in [1, 1, 1, 1, 2] {
            tokio::time::sleep(WRITE_TIMEOUT / 2).await;
            let mut chunk = [0; 4];
            timeout(WRITE_TIMEOUT, peer.read_exact(&mut chunk))
                .await
                .unwrap()
                .unwrap();
            assert_eq!(chunk, [expected; 4]);
        }
    };
    let (sent, ping, ()) = tokio::join!(biased; upload, control, drain);
    sent.unwrap();
    ping.unwrap();
}

#[tokio::test(start_paused = true)]
async fn failed_or_already_answered_upload_does_not_arm_a_new_deadline() {
    let (reply, _) = watch::channel(FirstReply::WaitingForRequest);
    let failed = send_request(
        async { Err(io::ErrorKind::BrokenPipe.into()) },
        &reply,
        INITIAL_RESPONSE_BUDGET,
    )
    .await;
    assert_eq!(failed.unwrap_err().kind(), io::ErrorKind::BrokenPipe);
    assert!(*reply.borrow() == FirstReply::WaitingForRequest);
    send_request(
        async {
            reply.send_replace(FirstReply::Confirmed);
            Ok(())
        },
        &reply,
        INITIAL_RESPONSE_BUDGET,
    )
    .await
    .unwrap();
    assert!(*reply.borrow() == FirstReply::Confirmed);
}

#[tokio::test(start_paused = true)]
async fn first_reply_starts_on_payload_and_confirmation_cancels_the_timeout() {
    let mut context = Context::from_waker(std::task::Waker::noop());
    let (reply, replies) = watch::channel(FirstReply::WaitingForRequest);
    let wait = first_reply_deadline(true, replies);
    tokio::pin!(wait);
    assert!(wait.as_mut().poll(&mut context).is_pending());
    advance(Duration::from_secs(120)).await;
    assert!(wait.as_mut().poll(&mut context).is_pending());
    let remaining = INITIAL_RESPONSE_BUDGET - SETUP_TIMEOUT;
    reply.send_replace(FirstReply::WaitingForReply(Instant::now() + remaining));
    assert!(wait.as_mut().poll(&mut context).is_pending());
    advance(remaining - Duration::from_secs(1)).await;
    assert!(wait.as_mut().poll(&mut context).is_pending());
    reply.send_replace(FirstReply::Confirmed);
    assert!(wait.as_mut().poll(&mut context).is_pending());
    advance(Duration::from_secs(120)).await;
    assert!(wait.as_mut().poll(&mut context).is_pending());

    let (reply, replies) = watch::channel(FirstReply::WaitingForRequest);
    let wait = first_reply_deadline(true, replies);
    tokio::pin!(wait);
    reply.send_replace(FirstReply::WaitingForReply(
        Instant::now() + INITIAL_RESPONSE_BUDGET,
    ));
    assert!(wait.as_mut().poll(&mut context).is_pending());
    advance(INITIAL_RESPONSE_BUDGET).await;
    assert_eq!(wait.await.unwrap_err().kind(), io::ErrorKind::TimedOut);
}

#[tokio::test]
async fn direct_uses_tcp_keepalive_and_only_android_relays_send_idle_pings() {
    let media = DataCenter { media: true, ..KEY };
    for (mode, kind) in [
        (WebSocketMode::Android(KEY), WebSocketKind::Direct),
        (WebSocketMode::Android(KEY), WebSocketKind::Relay),
        (WebSocketMode::DesktopMedia(media), WebSocketKind::Relay),
    ] {
        let (mut destination, roots, accepted) =
            serve_test_socket(false, "kws2.web.telegram.org").await;
        destination.kind = kind;
        let route = WebSocketRoute::with_roots(roots);
        let opened = route
            .open(mode, &[destination], &[0x5a; INIT_LEN])
            .await
            .unwrap()
            .unwrap();
        if kind == WebSocketKind::Direct {
            let socket = SockRef::from(opened.socket.get_ref().stream.get_ref().0);
            assert!(socket.keepalive().unwrap());
        }
        let mut upstream = accepted.await.unwrap().unwrap();
        assert_eq!(
            upstream.next().await.unwrap().unwrap().into_data(),
            [0x5a; INIT_LEN].as_slice()
        );
        let (mut client, mut relay) = tokio::io::duplex(128);
        let stats = ProxyStats::default();
        let transfer = route.relay(
            opened,
            &mut relay,
            [cipher(), cipher(), cipher(), cipher()],
            Packets::new(Transport::Intermediate, Arc::new(BufferBudget::default())),
            &stats,
        );
        tokio::pin!(transfer);
        if !mode.streaming() {
            // Passive desktop measurements do not impose the Android
            // initial-response deadline on a slow working session.
            let request = encrypted_packet();
            client.write_all(&request).await.unwrap();
            tokio::select! {
                result = &mut transfer => panic!("relay ended before request: {result:?}"),
                message = timeout(Duration::from_secs(3), upstream.next()) => {
                    assert_eq!(message.unwrap().unwrap().unwrap().into_data(), request);
                }
            }
        }
        tokio::time::pause();
        let mut cx = Context::from_waker(std::task::Waker::noop());
        assert!(transfer.as_mut().poll(&mut cx).is_pending());
        advance(KEEPALIVE_INTERVAL + Duration::from_secs(1)).await;
        assert!(transfer.as_mut().poll(&mut cx).is_pending());
        tokio::time::resume();
        timeout(Duration::from_secs(5), async {
            let peer = async {
                if mode.streaming() && kind == WebSocketKind::Relay {
                    assert!(matches!(upstream.next().await, Some(Ok(Message::Ping(_)))));
                }
                upstream.send(Message::Ping(vec![7].into())).await.unwrap();
                assert_eq!(
                    upstream.next().await.unwrap().unwrap(),
                    Message::Pong(vec![7].into())
                );
                client.shutdown().await.unwrap();
            };
            let (result, ()) = tokio::join!(transfer, peer);
            result.unwrap();
        })
        .await
        .unwrap();
    }
}

#[tokio::test(start_paused = true)]
async fn idle_websocket_needs_peer_progress_after_each_probe() {
    use std::cell::Cell;
    use std::future::ready;

    let mut context = Context::from_waker(std::task::Waker::noop());
    let (inbound, received) = watch::channel(Inbound::Reading(Instant::now()));
    let probes = Cell::new(0);
    let keepalive = peer_liveness(received, || {
        probes.set(probes.get() + 1);
        ready(Ok(()))
    });
    tokio::pin!(keepalive);

    assert!(keepalive.as_mut().poll(&mut context).is_pending());
    advance(KEEPALIVE_INTERVAL).await;
    assert!(keepalive.as_mut().poll(&mut context).is_pending());
    assert_eq!(probes.get(), 1);

    // A healthy idle peer keeps the session open by responding to the probe.
    advance(KEEPALIVE_REPLY_TIMEOUT / 2).await;
    inbound.send_replace(Inbound::Reading(Instant::now()));
    assert!(keepalive.as_mut().poll(&mut context).is_pending());
    advance(KEEPALIVE_INTERVAL).await;
    assert!(keepalive.as_mut().poll(&mut context).is_pending());
    assert_eq!(probes.get(), 2);

    // The local send succeeded again, but the peer stopped answering.
    advance(KEEPALIVE_REPLY_TIMEOUT).await;
    assert_eq!(keepalive.await.unwrap_err().kind(), io::ErrorKind::TimedOut);
}

#[tokio::test(start_paused = true)]
async fn late_parallel_failure_cannot_hide_a_confirmed_destination_or_cancel_a_429() {
    let route = WebSocketRoute::telegram();
    let routes = [
        Destination::dns(
            "a.example.org".into(),
            "/apiws".into(),
            WebSocketKind::Relay,
        ),
        Destination::dns(
            "b.example.org".into(),
            "/apiws".into(),
            WebSocketKind::Relay,
        ),
    ];
    let media = DataCenter { media: true, ..KEY };
    for mode in [
        WebSocketMode::Desktop,
        WebSocketMode::Android(KEY),
        WebSocketMode::DesktopMedia(media),
    ] {
        let earlier = route.generation();
        route.confirm(mode.key(), &routes[0], earlier);
        route.cool_down(mode.key(), &routes[0], earlier, false);
        assert_eq!(
            route.candidates(mode, &routes),
            vec![&routes[0], &routes[1]]
        );
        route.cool_down(mode.key(), &routes[1], earlier, false);
        assert_eq!(route.candidates(mode, &routes), vec![&routes[0]]);
        route.cool_down(mode.key(), &routes[0], earlier, true);
        assert!(route.candidates(mode, &routes).is_empty());
        route.network_changed();
    }
}

#[tokio::test(start_paused = true)]
async fn two_media_interruptions_change_priority_only_until_recovery() {
    let route = WebSocketRoute::telegram();
    let key = DataCenter { media: true, ..KEY };
    let mode = WebSocketMode::DesktopMedia(key);
    let routes = [
        Destination::dns(
            "a.example.org".into(),
            "/apiws".into(),
            WebSocketKind::Relay,
        ),
        Destination::dns(
            "b.example.org".into(),
            "/apiws".into(),
            WebSocketKind::Relay,
        ),
    ];
    let feedback = RouteFeedback {
        streaming: false,
        route: &route,
        key,
        destination: &routes[0],
        generation: route.generation(),
        first_reply_window: INITIAL_RESPONSE_BUDGET,
    };
    let old = route.confirm(key, &routes[0], feedback.generation);
    let current = route.confirm(key, &routes[0], feedback.generation);
    feedback.interrupted(current, Instant::now());
    feedback.interrupted(old, Instant::now());
    assert_eq!(
        route.candidates(mode, &routes),
        vec![&routes[0], &routes[1]]
    );
    feedback.interrupted(current, Instant::now());
    assert_eq!(
        route.candidates(mode, &routes),
        vec![&routes[1], &routes[0]]
    );
    assert_eq!(route.candidates(mode, &routes[..1]), vec![&routes[0]]);
    assert_eq!(
        route.candidates(WebSocketMode::Desktop, &routes)[0],
        &routes[0]
    );
    advance(COOLDOWN).await;
    assert_eq!(
        route.candidates(mode, &routes),
        vec![&routes[0], &routes[1]]
    );
}

#[tokio::test(start_paused = true)]
async fn preference_and_cooldown_are_per_dc_and_media_and_reset_on_network_change() {
    let routes = [
        Destination::dns(
            "kws2.web.telegram.org".into(),
            "/apiws".into(),
            WebSocketKind::Direct,
        ),
        Destination::dns(
            "kws2.example.org".into(),
            "/apiws".into(),
            WebSocketKind::Relay,
        ),
    ];
    let media = DataCenter { media: true, ..KEY };
    let other = DataCenter { id: 3, ..KEY };
    let planner = WebSocketRoute::telegram();
    let generation = planner.generation();
    planner.confirm(KEY, &routes[1], generation);
    assert_eq!(
        planner.candidates(WebSocketMode::Android(KEY), &routes),
        vec![&routes[1], &routes[0]]
    );
    for key in [media, other] {
        assert_eq!(
            planner.candidates(WebSocketMode::Android(key), &routes),
            vec![&routes[0], &routes[1]]
        );
    }

    planner.cool_down(Some(KEY), &routes[1], planner.generation(), false);
    assert_eq!(
        planner.candidates(WebSocketMode::Android(KEY), &routes),
        vec![&routes[0]]
    );
    advance(COOLDOWN).await;
    assert_eq!(
        planner.candidates(WebSocketMode::Android(KEY), &routes),
        vec![&routes[0], &routes[1]]
    );
    planner.confirm(KEY, &routes[1], generation);
    planner.cool_down(Some(KEY), &routes[0], generation, false);
    planner.reset();
    // Both earlier dials and sessions lose authority to update route health.
    planner.cool_down(Some(KEY), &routes[0], generation, false);
    planner.confirm(KEY, &routes[1], generation);
    assert_eq!(
        planner.candidates(WebSocketMode::Android(KEY), &routes),
        vec![&routes[0], &routes[1]]
    );
}

#[test]
fn android_cold_chat_reaches_remaining_relays_on_retry_within_route_cap() {
    let mut routes = crate::routes::DirectRoutes::telegram();
    routes.enable_android();
    for id in [2, 4] {
        let route = WebSocketRoute::telegram();
        let key = DataCenter { id, ..KEY };
        let mode = WebSocketMode::Android(key);
        let groups = routes.websocket_groups(key, route.rotation());
        let first = route.candidates(mode, &groups[0]);
        assert_eq!(first.len(), MAX_ROUTE_ATTEMPTS);
        assert_eq!(
            first
                .iter()
                .filter(|target| target.kind == WebSocketKind::Relay)
                .count(),
            1
        );
        for target in &first {
            route.cool_down(Some(key), target, route.generation(), false);
        }
        let rotated = routes.websocket_groups(key, route.rotation());
        let retry = route.candidates(mode, &rotated[0]);
        assert!(retry.len() <= MAX_ROUTE_ATTEMPTS);
        assert_eq!(retry.len(), groups[0].len() - first.len());
        assert!(
            retry
                .iter()
                .all(|target| target.kind == WebSocketKind::Relay && !first.contains(target))
        );
    }
}

#[tokio::test(start_paused = true)]
async fn queued_relay_rechecks_host_limit_without_extending_it() {
    let route = WebSocketRoute::telegram();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let mut relay = Destination::fixed(
        "kws2.example.org",
        "/apiws",
        listener.local_addr().unwrap(),
        None,
    );
    relay.kind = WebSocketKind::Relay;
    let routes = [relay];
    let media = WebSocketMode::Android(DataCenter { media: true, ..KEY });
    let held = route.dial_slots.acquire_many(8).await.unwrap();
    let race = route.race(
        media,
        &routes,
        Instant::now() + SETUP_TIMEOUT,
        route.generation(),
    );
    tokio::pin!(race);
    let mut cx = Context::from_waker(std::task::Waker::noop());
    assert!(race.as_mut().poll(&mut cx).is_pending());
    route.cool_down(Some(KEY), &routes[0], route.generation(), true);
    advance(Duration::from_secs(1)).await;
    drop(held);
    assert!(race.await.is_none());
    assert!(
        timeout(Duration::from_millis(100), listener.accept())
            .await
            .is_err()
    );
    advance(COOLDOWN - Duration::from_secs(1)).await;
    assert_eq!(route.candidates(media, &routes), vec![&routes[0]]);
}

#[tokio::test]
async fn waiting_for_dns_leaves_the_last_dial_slot_for_a_fixed_address() {
    let media = DataCenter { media: true, ..KEY };
    for mode in [WebSocketMode::Desktop, WebSocketMode::Android(media)] {
        let (ready, roots, accepted) = serve_test_socket(false, "kws2.web.telegram.org").await;
        let dns = Destination {
            address: None,
            ..ready.clone()
        };
        let routes = [dns, ready];
        let mut route = WebSocketRoute::with_roots(roots);
        route.resolver = Resolver::saturated(false);
        let held = route
            .dial_slots
            .acquire_many((MAX_DIALS - 1) as u32)
            .await
            .unwrap();
        let started = Instant::now();
        timeout(Duration::from_secs(3), async {
            let opened = route
                .open(mode, &routes, &[0x5a; INIT_LEN])
                .await
                .unwrap()
                .unwrap();
            assert_eq!(opened.destination, routes[1]);
            assert!(started.elapsed() >= CONNECT_HEDGE);
            let mut upstream = accepted.await.unwrap().unwrap();
            assert_eq!(
                upstream.next().await.unwrap().unwrap().into_data(),
                [0x5a; INIT_LEN].as_slice()
            );
        })
        .await
        .unwrap();
        drop(held);
        assert_eq!(route.candidates(mode, &routes).len(), routes.len());
        assert_eq!(route.dial_slots.available_permits(), MAX_DIALS);
        assert_eq!(route.media_slots.available_permits(), MAX_DIALS - 1);
    }
}

#[tokio::test(start_paused = true)]
async fn last_moment_slot_after_long_queue_does_not_cool_down_the_route() {
    let route = WebSocketRoute::telegram();
    let stalled = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let target = Destination::fixed(
        "kws2.web.telegram.org",
        "/apiws",
        stalled.local_addr().unwrap(),
        None,
    );
    let routes = [target];
    let mode = WebSocketMode::Android(DataCenter { media: true, ..KEY });
    for (pool, count) in [
        (&route.dial_slots, MAX_DIALS),
        (&route.media_slots, MAX_DIALS - 1),
    ] {
        let held = pool.acquire_many(count as u32).await.unwrap();
        let start = Instant::now();
        let race = route.race(mode, &routes, start + SETUP_TIMEOUT, route.generation());
        tokio::pin!(race);
        let mut cx = Context::from_waker(std::task::Waker::noop());
        assert!(race.as_mut().poll(&mut cx).is_pending());
        advance(SETUP_TIMEOUT - Duration::from_millis(50)).await;
        drop(held);
        assert!(race.as_mut().poll(&mut cx).is_pending());
        assert_eq!(route.dial_slots.available_permits(), MAX_DIALS - 1);
        assert!(race.await.is_none());
        assert_eq!(start.elapsed(), SETUP_TIMEOUT);
        assert_eq!(route.candidates(mode, &routes), vec![&routes[0]]);
        assert_eq!(route.dial_slots.available_permits(), MAX_DIALS);
        assert_eq!(route.media_slots.available_permits(), MAX_DIALS - 1);
    }
}

#[tokio::test(start_paused = true)]
async fn cached_dns_waiting_for_a_dial_slot_does_not_cool_down_the_route() {
    let route = WebSocketRoute::telegram();
    let host = "kws2.example.org";
    let routes = [Destination::dns(
        host.into(),
        "/apiws".into(),
        WebSocketKind::Direct,
    )];
    route
        .resolver
        .resolve(host, |_| Ok(vec![([127, 0, 0, 1], 443).into()]))
        .await
        .unwrap();
    let _held = route
        .dial_slots
        .acquire_many(MAX_DIALS as u32)
        .await
        .unwrap();
    let mode = WebSocketMode::Android(KEY);
    let started = Instant::now();
    assert!(
        route
            .race(mode, &routes, started + SETUP_TIMEOUT, route.generation())
            .await
            .is_none()
    );
    assert_eq!(started.elapsed(), SETUP_TIMEOUT);
    assert_eq!(route.candidates(mode, &routes), vec![&routes[0]]);
}

#[tokio::test]
async fn resetting_dns_discards_resolved_addresses_while_waiting_for_a_slot() {
    let route = WebSocketRoute::telegram();
    let host = "kws2.example.org";
    let stale = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = stale.local_addr().unwrap();
    route
        .resolver
        .resolve(host, move |_| Ok(vec![address]))
        .await
        .unwrap();
    let target = Destination::dns(host.into(), "/apiws".into(), WebSocketKind::Direct);
    let held = route
        .dial_slots
        .acquire_many(MAX_DIALS as u32)
        .await
        .unwrap();
    let connecting = Arc::new(AtomicBool::new(false));
    let attempt = route.attempt(
        &target,
        Arc::clone(&connecting),
        WebSocketMode::Android(KEY),
        route.generation(),
        Instant::now() + SETUP_TIMEOUT,
    );
    tokio::pin!(attempt);
    let mut cx = Context::from_waker(std::task::Waker::noop());
    assert!(attempt.as_mut().poll(&mut cx).is_pending());
    assert!(!connecting.load(Ordering::Relaxed));
    route.reset();
    drop(held);
    assert!(matches!(attempt.as_mut().poll(&mut cx), Poll::Ready(None)));
    assert_eq!(route.dial_slots.available_permits(), MAX_DIALS);
    assert!(stale.poll_accept(&mut cx).is_pending());
}

#[tokio::test]
async fn stalled_media_dials_leave_a_chat_slot_and_cancellation_returns_capacity() {
    let media = DataCenter { media: true, ..KEY };
    for (chat_mode, media_mode) in [
        (WebSocketMode::Desktop, WebSocketMode::DesktopMedia(media)),
        (WebSocketMode::Android(KEY), WebSocketMode::Android(media)),
    ] {
        let stalled = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let target = Destination::fixed(
            "kws2.web.telegram.org",
            "/apiws",
            stalled.local_addr().unwrap(),
            None,
        );
        let (ready, roots, accepted) = serve_test_socket(false, "kws2.web.telegram.org").await;
        let route = WebSocketRoute::with_roots(roots);
        let connecting: Vec<_> = (0..MAX_DIALS)
            .map(|_| Arc::new(AtomicBool::new(false)))
            .collect();
        let mut backlog = Box::pin(futures_util::future::join_all(connecting.iter().map(
            |started| {
                route.attempt(
                    &target,
                    Arc::clone(started),
                    media_mode,
                    route.generation(),
                    Instant::now() + SETUP_TIMEOUT,
                )
            },
        )));
        let mut cx = Context::from_waker(std::task::Waker::noop());
        assert!(backlog.as_mut().poll(&mut cx).is_pending());
        assert_eq!(
            connecting
                .iter()
                .filter(|started| started.load(Ordering::Relaxed))
                .count(),
            MAX_DIALS - 1
        );
        assert_eq!(route.media_slots.available_permits(), 0);
        assert_eq!(route.dial_slots.available_permits(), 1);
        // A real authenticated chat setup must finish while all media dials
        // are still pending. No existing session has to be interrupted.
        timeout(Duration::from_secs(3), async {
            let _chat = route
                .open(chat_mode, &[ready], &[0x5a; INIT_LEN])
                .await
                .unwrap()
                .unwrap();
            let mut upstream = accepted.await.unwrap().unwrap();
            assert_eq!(
                upstream.next().await.unwrap().unwrap().into_data(),
                [0x5a; INIT_LEN].as_slice()
            );
        })
        .await
        .unwrap();
        assert_eq!(route.dial_slots.available_permits(), 1);
        drop(backlog);
        assert_eq!(route.dial_slots.available_permits(), MAX_DIALS);
        assert_eq!(route.media_slots.available_permits(), MAX_DIALS - 1);
    }
}

#[tokio::test]
async fn same_network_refresh_invalidates_dns_but_keeps_host_limit() {
    let route = WebSocketRoute::telegram();
    let host = "kws2.example.org";
    let relay = Destination::dns(host.into(), "/apiws".into(), WebSocketKind::Relay);
    let old = ([192, 0, 2, 1], 443).into();
    let new = ([192, 0, 2, 2], 443).into();
    route
        .resolver
        .resolve(host, move |_| Ok(vec![old]))
        .await
        .unwrap();
    route.cool_down(Some(KEY), &relay, route.generation(), true);
    route.reset();
    assert!(
        route
            .candidates(WebSocketMode::Android(KEY), &[relay])
            .is_empty()
    );
    let current = route
        .resolver
        .resolve(host, move |_| Ok(vec![new]))
        .await
        .unwrap();
    assert_eq!(current.as_ref(), [new]);
}

#[tokio::test(start_paused = true)]
async fn relay_rate_limit_is_shared_by_hostname_and_expires() {
    let relay = Destination::dns(
        "kws2.example.org".into(),
        "/apiws".into(),
        WebSocketKind::Relay,
    );
    let other = Destination::dns(
        "kws3.example.org".into(),
        "/apiws".into(),
        WebSocketKind::Relay,
    );
    let planner = WebSocketRoute::telegram();
    let generation = planner.generation();
    let media = DataCenter { media: true, ..KEY };
    let routes = [relay, other];

    let response = tokio_tungstenite::tungstenite::http::Response::builder()
        .status(StatusCode::TOO_MANY_REQUESTS)
        .body(None)
        .unwrap();
    let error = handshake_error(tokio_tungstenite::tungstenite::Error::Http(Box::new(
        response,
    )));
    let limited = error
        .get_ref()
        .is_some_and(|cause| cause.is::<RateLimitedHandshake>());
    assert!(limited);
    planner.cool_down(Some(KEY), &routes[0], generation, limited);
    // An older successful session must not clear the host's HTTP limit.
    planner.confirm(media, &routes[0], generation);
    assert_eq!(
        planner.candidates(WebSocketMode::Android(media), &routes),
        vec![&routes[1]]
    );
    advance(COOLDOWN).await;
    assert_eq!(
        planner.candidates(WebSocketMode::Android(media), &routes),
        vec![&routes[0], &routes[1]]
    );

    planner.cool_down(Some(KEY), &routes[0], generation, true);
    planner.network_changed();
    planner.cool_down(Some(KEY), &routes[0], generation, true);
    assert_eq!(
        planner.candidates(WebSocketMode::Android(media), &routes),
        vec![&routes[0], &routes[1]]
    );
}

#[tokio::test(start_paused = true)]
async fn media_feedback_respects_group_scope_cooldown_and_network_generation() {
    let routes = [
        Destination::dns(
            "route-a.example.org".into(),
            "/apiws".into(),
            WebSocketKind::Direct,
        ),
        Destination::dns(
            "route-b.example.org".into(),
            "/apiws".into(),
            WebSocketKind::Relay,
        ),
    ];
    let worker = [Destination::dns(
        "worker.example.org".into(),
        "/apiws".into(),
        WebSocketKind::Worker,
    )];
    let key = DataCenter { media: true, ..KEY };
    let route = WebSocketRoute::telegram();
    let feedback = RouteFeedback {
        streaming: true,
        route: &route,
        key,
        destination: &routes[1],
        generation: route.generation(),
        first_reply_window: INITIAL_RESPONSE_BUDGET,
    };
    let measure = || {
        feedback.observe_media(
            media::Observation::FirstResponse(Duration::from_millis(40)),
            Instant::now(),
        );
    };

    measure();
    assert_eq!(
        route.candidates(WebSocketMode::Android(key), &routes),
        vec![&routes[1], &routes[0]]
    );
    for other in [
        KEY,
        DataCenter { id: 4, ..key },
        DataCenter { test: true, ..key },
    ] {
        assert_eq!(
            route.candidates(WebSocketMode::Android(other), &routes),
            vec![&routes[0], &routes[1]]
        );
    }
    assert_eq!(
        route.candidates(WebSocketMode::Android(key), &worker),
        vec![&worker[0]]
    );

    route.cool_down(Some(key), &routes[1], feedback.generation, false);
    measure(); // A transfer from before this cooldown cannot repopulate its samples.
    assert_eq!(
        route.candidates(WebSocketMode::Android(key), &routes),
        vec![&routes[0]]
    );
    advance(COOLDOWN).await;
    assert_eq!(
        route.candidates(WebSocketMode::Android(key), &routes),
        vec![&routes[0], &routes[1]]
    );
    measure();
    assert_eq!(
        route.candidates(WebSocketMode::Android(key), &routes),
        vec![&routes[1], &routes[0]]
    );
    route.network_changed();
    measure();
    assert_eq!(
        route.candidates(WebSocketMode::Android(key), &routes),
        vec![&routes[0], &routes[1]]
    );
}

#[tokio::test(start_paused = true)]
async fn idle_is_unlimited_but_incomplete_frames_and_writes_have_deadlines() {
    let (mut wire, read) = tokio::io::duplex(16);
    let mut reader = android::Frames::new(read, 128);
    let mut data = [0; 8];
    assert!(
        timeout(Duration::from_secs(300), reader.next(&mut data))
            .await
            .is_err()
    );

    wire.write_all(&[0x82, 4, 17]).await.unwrap();
    assert!(matches!(
        reader.next(&mut data).await.unwrap(),
        android::Frame::Data(1)
    ));
    assert_eq!(data[0], 17);
    let started = Instant::now();
    let Err(error) = reader.next(&mut data).await else {
        panic!("incomplete frame was read");
    };
    assert_eq!(error.kind(), io::ErrorKind::TimedOut);
    assert_eq!(started.elapsed(), Duration::from_secs(120));

    let (mut wire, read) = tokio::io::duplex(16);
    let mut reader = android::Frames::new(read, 128);
    wire.write_u8(0x82).await.unwrap();
    let started = Instant::now();
    let Err(error) = reader.next(&mut data).await else {
        panic!("incomplete header was read");
    };
    assert_eq!(error.kind(), io::ErrorKind::TimedOut);
    assert_eq!(started.elapsed(), Duration::from_secs(120));

    let (mut wire, _stalled) = tokio::io::duplex(16);
    let started = Instant::now();
    assert_eq!(
        write_relay_chunk(&mut wire, &[0; 32])
            .await
            .unwrap_err()
            .kind(),
        io::ErrorKind::TimedOut
    );
    assert_eq!(started.elapsed(), WRITE_TIMEOUT);
}

#[tokio::test(start_paused = true)]
async fn slow_receiver_keeps_partial_writes_alive_without_replaying_data() {
    let data: Vec<u8> = (0..20).collect();
    for uplink in [true, false] {
        let (mut client, mut peer) = tokio::io::duplex(4);
        let consume = async {
            let mut received = [0; 20];
            for block in received.chunks_mut(4) {
                tokio::time::sleep(WRITE_TIMEOUT / 2).await;
                peer.read_exact(block).await.unwrap();
            }
            assert_eq!(received.as_slice(), data);
        };
        let write = async {
            if uplink {
                let mut wire = HeaderBound::new(client, false);
                let progress = Arc::clone(&wire.write_progress);
                send_frame(&progress, wire.write_all(&data)).await
            } else {
                write_relay_chunk(&mut client, &data).await
            }
        };
        let (result, ()) = tokio::join!(write, consume);
        result.unwrap();
    }
}

#[tokio::test(start_paused = true)]
async fn stalled_upload_expires_from_the_last_successful_write() {
    let (client, mut peer) = tokio::io::duplex(4);
    let mut wire = HeaderBound::new(client, false);
    let progress = Arc::clone(&wire.write_progress);
    let start = Instant::now();
    let (result, _) = tokio::join!(send_frame(&progress, wire.write_all(&[1; 16])), async {
        tokio::time::sleep(WRITE_TIMEOUT / 2).await;
        peer.read_exact(&mut [0; 4]).await.unwrap();
    });
    assert_eq!(result.unwrap_err().kind(), io::ErrorKind::TimedOut);
    assert_eq!(start.elapsed(), WRITE_TIMEOUT + WRITE_TIMEOUT / 2);
}

#[tokio::test(start_paused = true)]
async fn continuation_header_does_not_buy_another_payload_timeout() {
    let (mut wire, read) = tokio::io::duplex(16);
    let mut reader = android::Frames::new(read, 128);
    let mut data = [0; 8];
    wire.write_all(&[0x02, 1, 42]).await.unwrap();
    assert!(matches!(
        reader.next(&mut data).await.unwrap(),
        android::Frame::Data(1)
    ));
    let start = Instant::now();
    advance(Duration::from_secs(119)).await;
    wire.write_all(&[0x80, 1]).await.unwrap();
    let Err(error) = reader.next(&mut data).await else {
        panic!("missing continuation payload was accepted");
    };
    assert_eq!(error.kind(), io::ErrorKind::TimedOut);
    assert_eq!(start.elapsed(), Duration::from_secs(120));
}

#[tokio::test(start_paused = true)]
async fn stalled_fragmented_message_cannot_be_kept_open_by_control_frames() {
    let (mut wire, read) = tokio::io::duplex(16);
    let mut reader = android::Frames::new(read, 128);
    let mut data = [0; 8];
    wire.write_all(&[0x02, 5, 1, 2, 3, 4, 5]).await.unwrap();
    assert!(matches!(
        reader.next(&mut data).await.unwrap(),
        android::Frame::Data(5)
    ));
    let started = Instant::now();
    advance(Duration::from_secs(90)).await;
    wire.write_all(&[0x89, 0, 0x00, 0]).await.unwrap();
    assert!(matches!(
        reader.next(&mut data).await.unwrap(),
        android::Frame::Ping(_)
    ));
    assert!(matches!(
        reader.next(&mut data).await.unwrap(),
        android::Frame::Data(0)
    ));
    let Err(error) = timeout(Duration::from_secs(121), reader.next(&mut data))
        .await
        .expect("missing continuation held the session open")
    else {
        panic!("received an unexpected continuation");
    };
    assert_eq!(error.kind(), io::ErrorKind::TimedOut);
    assert_eq!(started.elapsed(), Duration::from_secs(120));
}

#[tokio::test(start_paused = true)]
async fn payload_progress_renews_continuation_deadline_and_completion_clears_it() {
    let (mut wire, read) = tokio::io::duplex(16);
    let mut reader = android::Frames::new(read, 3);
    for (seconds, first, byte) in [(0, 0x02, 1), (100, 0, 2), (100, 0x80, 3), (300, 0x82, 4)] {
        advance(Duration::from_secs(seconds)).await;
        wire.write_all(&[first, 1, byte]).await.unwrap();
        let mut data = [0];
        assert!(matches!(
            reader.next(&mut data).await.unwrap(),
            android::Frame::Data(1)
        ));
        assert_eq!(data, [byte]);
    }
}

#[tokio::test]
async fn streams_fragments_and_handles_control_between_them() {
    let raw: &[u8] = &[
        0x02, 4, 1, 2, 3, 4, 0x89, 1, 9, 0x80, 2, 5, 6, 0x88, 2, 3, 232,
    ];
    let mut reader = android::Frames::new(raw, 6);
    let mut data = [0; 2];
    for expected in [[1, 2], [3, 4]] {
        assert!(matches!(
            reader.next(&mut data).await.unwrap(),
            android::Frame::Data(2)
        ));
        assert_eq!(data, expected);
    }
    assert!(
        matches!(reader.next(&mut data).await.unwrap(), android::Frame::Ping(payload) if payload == [9])
    );
    assert!(matches!(
        reader.next(&mut data).await.unwrap(),
        android::Frame::Data(2)
    ));
    assert_eq!(data, [5, 6]);
    assert!(
        matches!(reader.next(&mut data).await.unwrap(), android::Frame::Close(payload) if payload == [3, 232])
    );
}

#[tokio::test]
async fn rejects_masking_noncanonical_length_and_oversized_fragment_sum() {
    let malformed: [&[u8]; 6] = [
        &[0x82, 0x80],
        &[0x82, 126, 0, 0],
        &[0x8a, 126],
        &[0x01, 0],
        &[0x80, 0],
        &[0x88, 2, 0, 0],
    ];
    let mut data = [0; 2];
    for raw in malformed {
        let Err(error) = android::Frames::new(raw, 4).next(&mut data).await else {
            panic!("invalid header accepted");
        };
        assert_eq!(error.kind(), io::ErrorKind::InvalidData);
    }
    let oversized: &[u8] = &[0x02, 2, 1, 2, 0x80, 3];
    let mut reader = android::Frames::new(oversized, 4);
    assert!(matches!(
        reader.next(&mut data).await.unwrap(),
        android::Frame::Data(2)
    ));
    let Err(error) = reader.next(&mut data).await else {
        panic!("oversized frame accepted");
    };
    assert_eq!(error.kind(), io::ErrorKind::InvalidData);
}
