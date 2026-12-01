use std::{
    fs,
    io::{BufRead, BufReader},
    net::SocketAddr,
    process::{Child, Command, Stdio},
    sync::Arc,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use data_encoding::{BASE64, HEXLOWER};
use rcgen::generate_simple_self_signed;
use ring::digest::{SHA256, digest};
use rusqlite::{Connection, params};
use tgproxy_helper::{FramePhase, PairingCode, read_frame, write_frame};
use tokio::{net::TcpStream, time::timeout};
use tokio_rustls::{
    TlsConnector,
    rustls::{ClientConfig, RootCertStore, pki_types::ServerName},
};

const TOKEN: &str = "local executable test private helper token";
const WAIT: Duration = Duration::from_secs(5);

struct TestProcess(Child);

impl Drop for TestProcess {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

fn pem(label: &str, data: &[u8]) -> String {
    let b64 = BASE64.encode(data);
    let mut result = format!("-----BEGIN {label}-----\n");
    for line in b64.as_bytes().chunks(64) {
        result.push_str(std::str::from_utf8(line).unwrap());
        result.push('\n');
    }
    result.push_str(&format!("-----END {label}-----\n"));
    result
}

#[test]
fn command_help_does_not_activate_listener() {
    let output = Command::new(env!("CARGO_BIN_EXE_tgproxy-helper"))
        .arg("--help")
        .output()
        .unwrap();
    assert!(output.status.success());
    assert!(
        String::from_utf8(output.stdout)
            .unwrap()
            .contains("Usage: tgproxy-helper --run")
    );
    let output = Command::new(env!("CARGO_BIN_EXE_tgproxy-helper"))
        .output()
        .unwrap();
    assert!(!output.status.success());
}

#[tokio::test]
async fn actual_helper_executable_reads_legacy_files_and_performs_owner_pairing() {
    let workspace = tempfile::tempdir().unwrap();
    let cert_path = workspace.path().join("server.crt");
    let key_path = workspace.path().join("server.key");
    let token_path = workspace.path().join("token");
    let database = workspace.path().join("pairing.sqlite3");
    let certificate = generate_simple_self_signed(vec!["localhost".to_owned()]).unwrap();
    let leaf = certificate.cert.der().clone();
    fs::write(&cert_path, pem("CERTIFICATE", leaf.as_ref())).unwrap();
    fs::write(
        &key_path,
        pem("PRIVATE KEY", &certificate.signing_key.serialize_der()),
    )
    .unwrap();
    fs::write(&token_path, format!("{TOKEN}\n")).unwrap();
    let code_config: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../tests/fixtures/helper_pairing_v1.json"
    ))
    .unwrap();
    let code = PairingCode::parse(code_config["code"].as_str().unwrap()).unwrap();
    let key = HEXLOWER
        .decode(code_config["key_hex"].as_str().unwrap().as_bytes())
        .unwrap();
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs_f64();
    let conn = Connection::open(&database).unwrap();
    conn.execute_batch(
        "CREATE TABLE codes (id TEXT PRIMARY KEY, key BLOB NOT NULL,
          expires REAL NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,
          used INTEGER NOT NULL DEFAULT 0);",
    )
    .unwrap();
    conn.execute(
        "INSERT INTO codes(id,key,expires) VALUES (?,?,?)",
        params![code.identifier(), key, now + 60.0],
    )
    .unwrap();
    drop(conn);
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(workspace.path(), fs::Permissions::from_mode(0o700)).unwrap();
        fs::set_permissions(&database, fs::Permissions::from_mode(0o600)).unwrap();
        fs::set_permissions(&key_path, fs::Permissions::from_mode(0o640)).unwrap();
        fs::set_permissions(&token_path, fs::Permissions::from_mode(0o640)).unwrap();
    }

    let mut command = Command::new(env!("CARGO_BIN_EXE_tgproxy-helper"));
    command
        .args(["--run", "--bind", "127.0.0.1", "--secure-port", "0"])
        .arg("--tls-cert")
        .arg(&cert_path)
        .arg("--tls-key")
        .arg(&key_path)
        .arg("--token-file")
        .arg(&token_path)
        .arg("--pairing-store")
        .arg(&database)
        .env("SSL_CERT_FILE", &cert_path)
        .env_remove("SSL_CERT_DIR")
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    let mut child = TestProcess(command.spawn().unwrap());
    let stdout = child.0.stdout.take().unwrap();
    let ready = tokio::task::spawn_blocking(move || {
        let mut line = String::new();
        BufReader::new(stdout).read_line(&mut line).unwrap();
        line
    });
    let ready = timeout(WAIT, ready).await.unwrap().unwrap();
    let endpoint: SocketAddr = ready
        .trim()
        .strip_prefix("TLS v2 listening on ")
        .unwrap()
        .parse()
        .unwrap();
    assert!(endpoint.ip().is_loopback());

    let fingerprint: [u8; 32] = digest(&SHA256, leaf.as_ref()).as_ref().try_into().unwrap();
    let mut trusted = RootCertStore::empty();
    trusted.add(leaf).unwrap();
    let connector: TlsConnector = Arc::new(
        ClientConfig::builder()
            .with_root_certificates(trusted)
            .with_no_client_auth(),
    )
    .into();
    let nonce = [4; 32];
    for pass in [true, false] {
        let socket = TcpStream::connect(endpoint).await.unwrap();
        let host = ServerName::try_from("localhost").unwrap();
        let mut client = timeout(WAIT, connector.connect(host, socket))
            .await
            .unwrap()
            .unwrap();
        write_frame(&mut client, b"TGPAIR1", WAIT).await.unwrap();
        let request = code.request(&nonce, &fingerprint).unwrap();
        write_frame(&mut client, &request, WAIT).await.unwrap();
        let response = timeout(WAIT, read_frame(&mut client, FramePhase::Data, WAIT))
            .await
            .unwrap()
            .unwrap();
        if pass {
            assert_eq!(
                code.verify_reply(&response, &nonce, &fingerprint)
                    .unwrap()
                    .advertised_port,
                endpoint.port()
            );
        } else {
            assert!(response == b"PAIR_NO");
        }
    }

    #[cfg(unix)]
    {
        use rustix::process::{Pid, Signal, kill_process};
        let _pending = TcpStream::connect(endpoint).await.unwrap();
        let id = Pid::from_raw(i32::try_from(child.0.id()).unwrap()).unwrap();
        kill_process(id, Signal::TERM).unwrap();
        let status = timeout(WAIT, async {
            loop {
                if let Some(status) = child.0.try_wait().unwrap() {
                    break status;
                }
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .unwrap();
        assert!(status.success());
    }
}
