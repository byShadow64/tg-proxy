use std::{
    fs, io,
    net::Ipv4Addr,
    sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    },
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use data_encoding::{BASE64, BASE64URL_NOPAD, HEXLOWER};
use futures_util::{SinkExt, StreamExt};
use rcgen::{KeyPair, PublicKeyData, generate_simple_self_signed};
use ring::{
    digest::{SHA256, digest},
    rand::SystemRandom,
    signature::{ECDSA_P256_SHA256_ASN1_SIGNING, EcdsaKeyPair},
};
use tgproxy_helper::{
    Admission, FramePhase, HelperTlsAcceptor, PrivateToken, RegisteredAccess, RegisteredLimits,
    read_frame, serve_configured_tls, write_frame,
};
use tokio::{
    io::{AsyncReadExt, duplex},
    net::{TcpListener, TcpStream},
    time::timeout,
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

const TOKEN: &str = "local private registry interoperability token";
const WAIT: Duration = Duration::from_secs(5);

// Tungstenite fixes the callback's error response type in its public API.
#[expect(clippy::result_large_err)]
fn select_binary(_request: &Request, mut response: Response) -> Result<Response, ErrorResponse> {
    response
        .headers_mut()
        .insert(SEC_WEBSOCKET_PROTOCOL, HeaderValue::from_static("binary"));
    Ok(response)
}

#[tokio::test]
async fn registered_listener_checks_signed_files_and_preserves_wire_shaping_and_private_auth() {
    let workspace = tempfile::tempdir().unwrap();
    let trust = workspace.path().join("registry-public.pem");
    let config_file = workspace.path().join("registry-config.json");
    let registry_key = KeyPair::generate().unwrap();
    let random = SystemRandom::new();
    let signer = EcdsaKeyPair::from_pkcs8(
        &ECDSA_P256_SHA256_ASN1_SIGNING,
        &registry_key.serialize_der(),
        &random,
    )
    .unwrap();
    fs::write(
        &trust,
        format!(
            "-----BEGIN PUBLIC KEY-----\n{}\n-----END PUBLIC KEY-----\n",
            BASE64.encode(&registry_key.subject_public_key_info()),
        ),
    )
    .unwrap();
    let certificate = generate_simple_self_signed(vec!["localhost".to_owned()]).unwrap();
    let private_key = PrivatePkcs8KeyDer::from(certificate.signing_key.serialize_der()).into();
    let leaf = certificate.cert.der().clone();
    let fingerprint: [u8; 32] = digest(&SHA256, leaf.as_ref()).as_ref().try_into().unwrap();
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let endpoint = listener.local_addr().unwrap();
    let port = endpoint.port();
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs();
    let helper_id = [1; 16];
    let device_id = [2; 32];
    let issue_config = |enabled, supplied_port, issued: u64| {
        let payload = serde_json::to_vec(&std::collections::BTreeMap::from([
            ("access", serde_json::json!("registered-device-public")),
            ("enabled", serde_json::json!(enabled)),
            ("exp", serde_json::json!(issued + 120)),
            (
                "fingerprint",
                serde_json::json!(HEXLOWER.encode(&fingerprint)),
            ),
            (
                "helper_id",
                serde_json::json!(BASE64URL_NOPAD.encode(&helper_id)),
            ),
            ("iat", serde_json::json!(issued)),
            ("ip", serde_json::json!("127.0.0.1")),
            ("max_device_connections", serde_json::json!(16)),
            ("port", serde_json::json!(supplied_port)),
            ("v", serde_json::json!(1)),
        ]))
        .unwrap();
        let signature = signer
            .sign(
                &random,
                &[b"TGPROXY_REGISTRY_CONFIG_V1\0".as_slice(), &payload].concat(),
            )
            .unwrap();
        serde_json::to_vec(&serde_json::json!({
            "v": 1, "payload": BASE64URL_NOPAD.encode(&payload),
            "signature": BASE64URL_NOPAD.encode(signature.as_ref())
        }))
        .unwrap()
    };
    fs::write(&config_file, issue_config(true, port, now)).unwrap();
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(workspace.path(), fs::Permissions::from_mode(0o700)).unwrap();
        fs::set_permissions(&trust, fs::Permissions::from_mode(0o644)).unwrap();
        fs::set_permissions(&config_file, fs::Permissions::from_mode(0o600)).unwrap();
    }
    let issue_lease = |helper: &[u8; 16], issued: u64, expires: u64| {
        let mut lease = vec![1];
        lease.extend_from_slice(helper);
        lease.extend_from_slice(&device_id);
        lease.extend_from_slice(&fingerprint);
        lease.extend_from_slice(&issued.to_be_bytes());
        lease.extend_from_slice(&expires.to_be_bytes());
        lease.extend_from_slice(&[4; 16]);
        let signature = signer
            .sign(
                &random,
                &[b"TGPROXY_REGISTRY_LEASE_V1\0".as_slice(), &lease].concat(),
            )
            .unwrap();
        format!(
            "TGL1.{}.{}",
            BASE64URL_NOPAD.encode(&lease),
            BASE64URL_NOPAD.encode(signature.as_ref())
        )
    };
    let approved = issue_lease(&helper_id, now, now + 120);
    let renewed = issue_lease(&helper_id, now, now + 240);
    let expired = issue_lease(&helper_id, now - 120, now);
    let unapproved = format!("{approved}x");
    let limits = RegisteredLimits {
        connections: 1,
        ..RegisteredLimits::default()
    };
    let access = RegisteredAccess::open(trust, &config_file, limits).unwrap();
    let acceptor = HelperTlsAcceptor::new(vec![leaf.clone()], private_key)
        .unwrap()
        .with_registered_devices(access);
    let mut roots = RootCertStore::empty();
    roots.add(leaf).unwrap();
    let client_tls: TlsConnector = Arc::new(
        ClientConfig::builder()
            .with_root_certificates(roots)
            .with_no_client_auth(),
    )
    .into();

    let routes = Arc::new(AtomicUsize::new(0));
    let admission = Admission::default();
    let private = Arc::new(PrivateToken::new(TOKEN).unwrap());
    let open = async |token: &str, route: &[u8]| {
        let (socket, accepted) = tokio::join!(TcpStream::connect(endpoint), listener.accept());
        let calls = Arc::clone(&routes);
        let downstream = if token == TOKEN { 6 } else { 70 * 1024 };
        let serve = serve_configured_tls(
            &admission,
            accepted.unwrap().0,
            acceptor.clone(),
            private.clone(),
            move |_| async move {
                calls.fetch_add(1, Ordering::Relaxed);
                let (client, upstream) = duplex(4096);
                tokio::spawn(async move {
                    let mut ws = accept_hdr_async(upstream, select_binary).await.unwrap();
                    let message = ws.next().await.unwrap().unwrap();
                    assert_eq!(message, Message::Binary(vec![1, 0, 0xff].into()));
                    ws.send(Message::Binary(vec![0xa0; downstream].into()))
                        .await
                        .unwrap();
                    ws.close(None).await.unwrap();
                });
                Ok::<_, io::Error>(client)
            },
        )
        .unwrap();
        let server = tokio::spawn(serve);
        let host = ServerName::try_from("localhost").unwrap();
        let mut client = timeout(WAIT, client_tls.connect(host, socket.unwrap()))
            .await
            .unwrap()
            .unwrap();
        write_frame(&mut client, token.as_bytes(), WAIT)
            .await
            .unwrap();
        write_frame(&mut client, route, WAIT).await.unwrap();
        let reply = read_frame(&mut client, FramePhase::Token, WAIT)
            .await
            .unwrap();
        (client, server, reply)
    };
    let refuse = async |token: &str, expected: &[u8]| {
        let (mut client, server, reply) = open(token, b"invalid.route").await;
        assert_eq!(reply, expected);
        assert_eq!(
            timeout(WAIT, client.read(&mut [0])).await.unwrap().unwrap(),
            0
        );
        timeout(WAIT, server).await.unwrap().unwrap().unwrap();
    };

    refuse(&expired, b"EX").await;
    refuse(&format!("{expired}x"), b"NO").await;
    refuse(&issue_lease(&[9; 16], now - 120, now), b"NO").await;
    refuse(&issue_lease(&helper_id, now - 900, now), b"NO").await;
    refuse(&issue_lease(&helper_id, now + 120, now + 180), b"NO").await;
    refuse(&approved, b"RT").await;
    for token in [approved.as_str(), TOKEN] {
        let (mut client, server, ready) = open(token, b"kws1.web.telegram.org").await;
        assert_eq!(ready, b"OK");
        if token != TOKEN {
            // Same device and a different signed lease still share the one slot.
            refuse(&renewed, b"BZ").await;
            refuse(&unapproved, b"NO").await;
        }
        write_frame(&mut client, &[1, 0, 0xff], WAIT).await.unwrap();
        let first = timeout(WAIT, read_frame(&mut client, FramePhase::Data, WAIT))
            .await
            .unwrap()
            .unwrap();
        let expected = if token == TOKEN { 6 } else { 64 * 1024 };
        assert_eq!(first, vec![0xa0; expected]);
        if token != TOKEN {
            let remainder = timeout(WAIT, read_frame(&mut client, FramePhase::Data, WAIT))
                .await
                .unwrap()
                .unwrap();
            assert_eq!(remainder, vec![0xa0; 6 * 1024]);
        }
        let mut trailing = [0];
        assert_eq!(
            timeout(WAIT, client.read(&mut trailing))
                .await
                .unwrap()
                .unwrap(),
            0
        );
        timeout(WAIT, server).await.unwrap().unwrap().unwrap();
        if token != TOKEN {
            // Both the completed relay and the prior RT must release the slot.
            refuse(&renewed, b"RT").await;
            fs::write(&config_file, issue_config(true, port, now - 120)).unwrap();
            refuse(&approved, b"NO").await;
            refuse(&expired, b"NO").await;
            fs::write(
                &config_file,
                issue_config(true, port.wrapping_add(1).max(1), now),
            )
            .unwrap();
            refuse(&approved, b"NO").await;
            fs::write(&config_file, issue_config(false, port, now)).unwrap();
            refuse(&approved, b"NO").await;
        }
    }
    assert_eq!(routes.load(Ordering::Relaxed), 2);
}
