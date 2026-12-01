#![cfg(windows)]

use std::fs;
use std::io::{self, Read, Write};
use std::net::{Ipv4Addr, Ipv6Addr, SocketAddr, TcpListener, TcpStream};
use std::os::windows::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use tgproxy_core::ProxyConfig;
use tgproxy_windows::{ClientAdmission, with_client_executable};
use windows_sys::Win32::System::Threading::CREATE_NO_WINDOW;

const CHILD_ADDRESS: &str = "TGPROXY_WINDOWS_ADMISSION_TEST_ADDRESS";
const WAIT: Duration = Duration::from_secs(8);

#[test]
fn identifies_initiator_across_real_loopback_connections() {
    if let Some(address) = std::env::var_os(CHILD_ADDRESS) {
        let address: SocketAddr = address.to_str().unwrap().parse().unwrap();
        assert!(matches!(address, SocketAddr::V4(v4) if *v4.ip() == Ipv4Addr::LOCALHOST));
        let mut stream = TcpStream::connect_timeout(&address, WAIT).unwrap();
        stream.set_read_timeout(Some(WAIT)).unwrap();
        let mut ack = [0];
        stream.read_exact(&mut ack).unwrap();
        assert_eq!(ack, [1]);
        return;
    }

    let exe = std::env::current_exe().unwrap();
    let selected = ClientAdmission::new(&exe).unwrap();
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    let address = listener.local_addr().unwrap();
    let client = TcpStream::connect_timeout(&address, WAIT).unwrap();
    let (accepted, peer) = listener.accept().unwrap();
    assert_eq!(peer, client.local_addr().unwrap());
    assert!(selected.allows(accepted.local_addr().unwrap(), peer));

    let mut foreign = ForeignClient::new(&exe, address);
    let other_path = ClientAdmission::new(&foreign.executable).unwrap();
    listener.set_nonblocking(true).unwrap();
    let (mut foreign_socket, foreign_peer) = accept_before_deadline(&listener);
    let local = foreign_socket.local_addr().unwrap();
    assert!(!selected.allows(local, foreign_peer));
    assert!(other_path.allows(local, foreign_peer));
    foreign_socket.write_all(&[1]).unwrap();
    foreign.wait_success();
}

#[test]
fn rejects_invalid_profiles_and_non_ipv4_loopback_endpoints() {
    assert!(ClientAdmission::new(Path::new("telegram.exe")).is_err());
    assert!(ClientAdmission::new(std::env::current_exe().unwrap().parent().unwrap()).is_err());
    let selected = ClientAdmission::new(&std::env::current_exe().unwrap()).unwrap();
    let loopback = SocketAddr::from((Ipv4Addr::LOCALHOST, 1_443));
    let config = ProxyConfig::telegram_direct(loopback, [0; 16]).unwrap();
    assert!(with_client_executable(config, Path::new("telegram.exe")).is_err());
    let other_host = SocketAddr::from((Ipv4Addr::new(192, 0, 2, 1), 1_443));
    assert!(!selected.allows(loopback, other_host));
    assert!(!selected.allows(other_host, loopback));
    assert!(!selected.allows(loopback, SocketAddr::from((Ipv6Addr::LOCALHOST, 1_443))));
    assert!(!selected.allows(loopback, SocketAddr::from((Ipv4Addr::LOCALHOST, 0))));
}

fn accept_before_deadline(listener: &TcpListener) -> (TcpStream, SocketAddr) {
    let deadline = Instant::now() + WAIT;
    loop {
        match listener.accept() {
            Ok(client) => return client,
            Err(error)
                if error.kind() == io::ErrorKind::WouldBlock && Instant::now() < deadline =>
            {
                thread::sleep(Duration::from_millis(10));
            }
            Err(error) => panic!("expected a local connection from the test process: {error}"),
        }
    }
}

struct ForeignClient {
    directory: PathBuf,
    executable: PathBuf,
    child: Option<Child>,
}

impl ForeignClient {
    fn new(executable: &Path, listener_address: SocketAddr) -> Self {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let directory =
            std::env::temp_dir().join(format!("tgproxy-admission-{}-{nonce}", std::process::id()));
        fs::create_dir(&directory).unwrap();
        let mut client = Self {
            executable: directory.join(executable.file_name().unwrap()),
            directory,
            child: None,
        };
        fs::copy(executable, &client.executable).unwrap();
        client.child = Some(
            Command::new(&client.executable)
                .args([
                    "--exact",
                    "identifies_initiator_across_real_loopback_connections",
                ])
                .env(CHILD_ADDRESS, listener_address.to_string())
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .creation_flags(CREATE_NO_WINDOW)
                .spawn()
                .unwrap(),
        );
        client
    }

    fn wait_success(&mut self) {
        let deadline = Instant::now() + WAIT;
        let child = self.child.as_mut().unwrap();
        loop {
            if let Some(status) = child.try_wait().unwrap() {
                assert!(status.success(), "local test process failed: {status}");
                return;
            }
            assert!(
                Instant::now() < deadline,
                "local test process did not finish"
            );
            thread::sleep(Duration::from_millis(10));
        }
    }
}

impl Drop for ForeignClient {
    fn drop(&mut self) {
        if let Some(child) = self.child.as_mut() {
            if matches!(child.try_wait(), Ok(None)) {
                let _ = child.kill();
            }
            let _ = child.wait();
        }
        let _ = fs::remove_file(&self.executable);
        let _ = fs::remove_dir(&self.directory);
    }
}
