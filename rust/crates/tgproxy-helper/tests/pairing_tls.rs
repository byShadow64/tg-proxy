use std::{
    io,
    net::Ipv4Addr,
    sync::Arc,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use data_encoding::HEXLOWER;
use rcgen::generate_simple_self_signed;
use ring::digest::{SHA256, digest};
use rusqlite::{Connection, params};
use tgproxy_helper::{
    Admission, FramePhase, HelperTlsAcceptor, PairingCode, PairingStore, PrivateToken, read_frame,
    serve_configured_tls, write_frame,
};
use tokio::{
    io::DuplexStream,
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

const TOKEN: &str = "local owner pairing TLS integration token";
const WAIT: Duration = Duration::from_secs(5);

#[tokio::test]
async fn opt_in_pairing_tls_binds_active_leaf_and_port_and_denies_replay() {
    let workspace = tempfile::tempdir().unwrap();
    let path = workspace.path().join("pairing.sqlite3");
    let conn = Connection::open(&path).unwrap();
    conn.execute_batch(
        "CREATE TABLE codes (id TEXT PRIMARY KEY, key BLOB NOT NULL,
          expires REAL NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,
          used INTEGER NOT NULL DEFAULT 0);",
    )
    .unwrap();
    let fixture: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../tests/fixtures/helper_pairing_v1.json"
    ))
    .unwrap();
    let code = PairingCode::parse(fixture["code"].as_str().unwrap()).unwrap();
    let key = HEXLOWER
        .decode(fixture["key_hex"].as_str().unwrap().as_bytes())
        .unwrap();
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs_f64();
    conn.execute(
        "INSERT INTO codes(id,key,expires) VALUES (?,?,?)",
        params![code.identifier(), key, now + 60.0],
    )
    .unwrap();
    drop(conn);
    #[cfg(unix)]
    {
        use std::{fs, os::unix::fs::PermissionsExt};
        fs::set_permissions(workspace.path(), fs::Permissions::from_mode(0o700)).unwrap();
        fs::set_permissions(&path, fs::Permissions::from_mode(0o600)).unwrap();
    }

    let store = PairingStore::open(&path).unwrap();
    let certificate = generate_simple_self_signed(vec!["localhost".to_owned()]).unwrap();
    let private_key = PrivatePkcs8KeyDer::from(certificate.signing_key.serialize_der()).into();
    let leaf = certificate.cert.der().clone();
    let leaf_fingerprint: [u8; 32] = digest(&SHA256, leaf.as_ref()).as_ref().try_into().unwrap();
    let acceptor = HelperTlsAcceptor::new(vec![leaf.clone()], private_key)
        .unwrap()
        .with_pairing(store);
    let mut trusted = RootCertStore::empty();
    trusted.add(leaf).unwrap();
    let connector: TlsConnector = Arc::new(
        ClientConfig::builder()
            .with_root_certificates(trusted)
            .with_no_client_auth(),
    )
    .into();
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let endpoint = listener.local_addr().unwrap();
    let server = tokio::spawn(async move {
        let admission = Admission::default();
        let token = Arc::new(PrivateToken::new(TOKEN).unwrap());
        for _ in 0..3 {
            let (socket, _) = listener.accept().await.unwrap();
            serve_configured_tls(
                &admission,
                socket,
                acceptor.clone(),
                token.clone(),
                |_| -> std::future::Ready<io::Result<DuplexStream>> {
                    panic!("pairing must never dial an upstream route");
                },
            )
            .unwrap()
            .await
            .unwrap();
        }
    });

    let nonce = [4; 32];
    for (fingerprint, pass) in [
        ([0; 32], false),
        (leaf_fingerprint, true),
        (leaf_fingerprint, false),
    ] {
        let socket = TcpStream::connect(endpoint).await.unwrap();
        let host = ServerName::try_from("localhost").unwrap();
        let mut client = timeout(WAIT, connector.connect(host, socket))
            .await
            .unwrap()
            .unwrap();
        write_frame(&mut client, b"TGPAIR1", WAIT).await.unwrap();
        write_frame(
            &mut client,
            &code.request(&nonce, &fingerprint).unwrap(),
            WAIT,
        )
        .await
        .unwrap();
        let reply = timeout(WAIT, read_frame(&mut client, FramePhase::Data, WAIT))
            .await
            .unwrap()
            .unwrap();
        if pass {
            let accepted = code
                .verify_reply(&reply, &nonce, &leaf_fingerprint)
                .unwrap();
            assert_eq!(accepted.advertised_port, endpoint.port());
            assert_eq!(accepted.certificate, leaf_fingerprint);
        } else {
            assert!(reply == b"PAIR_NO");
        }
    }
    timeout(WAIT, server).await.unwrap().unwrap();
    let conn = Connection::open(&path).unwrap();
    let counters = conn
        .query_row("SELECT attempts, used FROM codes", [], |row| {
            Ok((row.get::<_, i64>(0)?, row.get::<_, i64>(1)?))
        })
        .unwrap();
    assert_eq!(counters, (1, 1));
}
