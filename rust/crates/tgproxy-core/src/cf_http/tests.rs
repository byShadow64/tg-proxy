use super::*;
use tokio::net::TcpListener;
use tokio::sync::Notify;
use tokio::task::JoinSet;
use tokio_rustls::{
    TlsAcceptor,
    rustls::{
        ServerConfig,
        pki_types::{PrivateKeyDer, PrivatePkcs8KeyDer},
    },
};

const HOST: &str = "relay.example.org";
const TEST_TIMEOUT: Duration = Duration::from_secs(5);

struct Fixture {
    lane: CfHttp2Lane,
    receive_wait: Arc<Notify>,
    reset: Arc<Notify>,
    server: JoinHandle<()>,
}

impl Drop for Fixture {
    fn drop(&mut self) {
        self.server.abort();
    }
}

async fn fixture() -> Fixture {
    let certificate = rcgen::generate_simple_self_signed(vec![HOST.into()]).unwrap();
    let mut roots = RootCertStore::empty();
    roots.add(certificate.cert.der().clone()).unwrap();
    let provider = Arc::new(tokio_rustls::rustls::crypto::ring::default_provider());
    let mut server_config = ServerConfig::builder_with_provider(provider.clone())
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(
            vec![certificate.cert.der().clone()],
            PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(
                certificate.signing_key.serialize_der(),
            )),
        )
        .unwrap();
    server_config.alpn_protocols = vec![b"h2".to_vec()];
    let mut client_config = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_root_certificates(roots)
        .with_no_client_auth();
    client_config.alpn_protocols = vec![b"h2".to_vec()];

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let receive_wait = Arc::new(Notify::new());
    let reset = Arc::new(Notify::new());
    let server = {
        let receive_wait = receive_wait.clone();
        let reset = reset.clone();
        tokio::spawn(async move {
            let (socket, _) = listener.accept().await.unwrap();
            let tls = TlsAcceptor::from(Arc::new(server_config))
                .accept(socket)
                .await
                .unwrap();
            assert_eq!(tls.get_ref().1.alpn_protocol(), Some(b"h2".as_slice()));
            let mut connection = h2::server::handshake(tls).await.unwrap();
            let mut requests = JoinSet::new();
            loop {
                tokio::select! {
                    accepted = connection.accept() => match accepted {
                        Some(Ok((request, respond))) => {
                            requests.spawn(serve(request, respond, receive_wait.clone(), reset.clone()));
                        }
                        _ => break,
                    },
                    Some(result) = requests.join_next(), if !requests.is_empty() => {
                        result.unwrap();
                    }
                }
            }
        })
    };
    let stream = tokio::net::TcpStream::connect(addr).await.unwrap();
    let stream = TlsConnector::from(Arc::new(client_config))
        .connect(ServerName::try_from(HOST).unwrap(), stream)
        .await
        .unwrap();
    assert_eq!(stream.get_ref().1.alpn_protocol(), Some(b"h2".as_slice()));
    let lane = CfHttp2Lane::with_stream(stream, format!("https://{HOST}/api").parse().unwrap())
        .await
        .unwrap();
    Fixture {
        lane,
        receive_wait,
        reset,
        server,
    }
}

async fn serve(
    request: Request<h2::RecvStream>,
    mut respond: h2::server::SendResponse<Bytes>,
    waiting: Arc<Notify>,
    cancelled: Arc<Notify>,
) {
    assert_eq!(request.uri().path(), "/api");
    assert_eq!(request.uri().authority().unwrap().host(), HOST);
    if request.method() == Method::HEAD {
        respond
            .send_response(Response::builder().status(405).body(()).unwrap(), true)
            .unwrap();
        return;
    }
    assert_eq!(request.method(), Method::POST);
    assert_eq!(request.headers()[CONTENT_TYPE], "application/octet-stream");
    assert_eq!(request.headers()[ACCEPT_ENCODING], "identity");
    let declared: usize = request.headers()[CONTENT_LENGTH]
        .to_str()
        .unwrap()
        .parse()
        .unwrap();
    let mut body = request.into_body();
    let mut sent = Vec::new();
    while let Some(Ok(chunk)) = body.data().await {
        sent.extend_from_slice(&chunk);
        body.flow_control().release_capacity(chunk.len()).unwrap();
    }
    assert_eq!(declared, sent.len());
    let response = Response::builder();
    match sent.as_slice() {
        b"WAIT" => {
            let mut stream = respond
                .send_response(response.status(200).body(()).unwrap(), false)
                .unwrap();
            waiting.notify_one();
            let reason = std::future::poll_fn(|cx| stream.poll_reset(cx))
                .await
                .unwrap();
            assert_eq!(reason, Reason::CANCEL);
            cancelled.notify_one();
        }
        b"DENY" => {
            respond
                .send_response(response.status(429).body(()).unwrap(), true)
                .unwrap();
        }
        b"NONE" => {
            respond
                .send_response(response.header(CONTENT_LENGTH, "0").body(()).unwrap(), true)
                .unwrap();
        }
        b"SIZE" => {
            let mut stream = respond
                .send_response(
                    response
                        .header(CONTENT_LENGTH, (PACKET_LIMIT + 1).to_string())
                        .body(())
                        .unwrap(),
                    false,
                )
                .unwrap();
            let reason = std::future::poll_fn(|cx| stream.poll_reset(cx))
                .await
                .unwrap();
            assert_eq!(reason, Reason::CANCEL);
        }
        _ => {
            let length = sent.len();
            let mut stream = respond
                .send_response(
                    response
                        .header(CONTENT_LENGTH, length.to_string())
                        .body(())
                        .unwrap(),
                    false,
                )
                .unwrap();
            write_body(&mut stream, Bytes::from(sent)).await.unwrap();
        }
    }
}

#[tokio::test]
async fn multiplexes_bounded_binary_replies_over_authenticated_h2() {
    timeout(TEST_TIMEOUT, async {
        let server = fixture().await;
        let first = Bytes::from(vec![0x1; 96 * 1024]);
        let second = Bytes::from(vec![0x2; 128 * 1024]);
        let (one, two) = tokio::try_join!(
            server.lane.post(first.clone()),
            server.lane.post(second.clone())
        )
        .unwrap();
        let MediaResponse::Packet(one) = one else {
            panic!("first reply missing")
        };
        let MediaResponse::Packet(two) = two else {
            panic!("second reply missing")
        };
        assert_eq!(one.bytes(), first.as_ref());
        assert_eq!(two.bytes(), second.as_ref());
        assert_eq!(
            server.lane.replies.available_permits(),
            LANE_BYTES - first.len() - second.len()
        );
        drop((one, two));
        assert_eq!(server.lane.replies.available_permits(), LANE_BYTES);
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn cancelling_one_request_writes_a_reset_and_keeps_other_streams_usable() {
    timeout(TEST_TIMEOUT, async {
        let server = fixture().await;
        let mut hanging = Box::pin(server.lane.post(Bytes::from_static(b"WAIT")));
        tokio::select! {
            _ = &mut hanging => panic!("the long request ended before cancellation"),
            _ = server.receive_wait.notified() => {}
        }
        drop(hanging);
        server.reset.notified().await;
        assert!(matches!(
            server.lane.post(Bytes::from_static(b"DENY")).await.unwrap(),
            MediaResponse::TransportError(-429)
        ));
        assert!(server.lane.post(Bytes::from_static(b"SIZE")).await.is_err());
        assert!(matches!(
            server.lane.post(Bytes::from_static(b"NONE")).await.unwrap(),
            MediaResponse::Empty
        ));
        assert!(
            matches!(server.lane.post(Bytes::from_static(b"GOOD")).await.unwrap(),
                         MediaResponse::Packet(packet) if packet.bytes() == b"GOOD")
        );
        assert_eq!(server.lane.streams.available_permits(), LANE_STREAMS);
        assert_eq!(server.lane.uploads.available_permits(), LANE_BYTES);
    })
    .await
    .unwrap();
}

#[test]
fn abridged_quick_ack_and_padding_follow_the_existing_native_format() {
    let payload = vec![0x31; 127 * 4];
    let mut abridged = vec![0xff, 127, 0, 0];
    abridged.extend_from_slice(&payload);
    let request = NativeMediaRequest::from_record(Transport::Abridged, abridged.into()).unwrap();
    assert!(request.quick_ack());
    assert_eq!(request.body(), payload);

    let mut unencrypted = vec![0; 24];
    unencrypted[16..20].copy_from_slice(&4u32.to_le_bytes());
    let make = |padding: usize| {
        let length = unencrypted.len() + padding;
        let mut frame = (length as u32).to_le_bytes().to_vec();
        frame.extend_from_slice(&unencrypted);
        frame.resize(4 + length, 0x3f);
        frame.into()
    };
    let request =
        NativeMediaRequest::from_record(Transport::PaddedIntermediate, make(256)).unwrap();
    assert!(!request.quick_ack());
    assert_eq!(request.body(), unencrypted);
    assert!(NativeMediaRequest::from_record(Transport::PaddedIntermediate, make(257)).is_err());
}

#[tokio::test]
async fn padded_native_record_round_trips_via_cf_http2_without_forwarding_padding() {
    timeout(TEST_TIMEOUT, async {
        let server = fixture().await;
        let payload = [0x33; 40];
        let mut framed = (0x8000_0000u32 | 47).to_le_bytes().to_vec();
        framed.extend_from_slice(&payload);
        framed.extend_from_slice(&[0x5a; 7]);
        let request =
            NativeMediaRequest::from_record(Transport::PaddedIntermediate, framed.into()).unwrap();
        assert!(request.quick_ack());
        let MediaResponse::Packet(reply) = server.lane.post_native(request).await.unwrap() else {
            panic!("expected relayed media data");
        };
        assert_eq!(reply.bytes(), payload);
        let padded = reply.native_record(Transport::PaddedIntermediate).unwrap();
        let length = u32::from_le_bytes(padded[..4].try_into().unwrap()) as usize;
        assert!((40..=43).contains(&length));
        assert_eq!(padded.len(), length + 4);
        assert_eq!(&padded[4..44], &payload);
    })
    .await
    .unwrap();
}
