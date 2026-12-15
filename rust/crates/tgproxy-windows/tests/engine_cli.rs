#![cfg(all(windows, feature = "engine-cli"))]

use std::io::{BufRead, BufReader, Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::os::windows::process::CommandExt;
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::mpsc::{self, Receiver};
use std::thread;
use std::time::{Duration, Instant};

use serde_json::{Value, json};
use windows_sys::Win32::System::Threading::CREATE_NO_WINDOW;

const SECRET: &str = "0102030405060708090a0b0c0d0e0f10";
const WAIT: Duration = Duration::from_secs(8);

struct Probe {
    child: Child,
    input: Option<ChildStdin>,
    replies: Receiver<String>,
}

impl Probe {
    fn new() -> Self {
        let mut child = Command::new(env!("CARGO_BIN_EXE_tgproxy-engine"))
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .creation_flags(CREATE_NO_WINDOW)
            .spawn()
            .unwrap();
        let input = child.stdin.take();
        let output = child.stdout.take().unwrap();
        let (sender, replies) = mpsc::channel();
        thread::spawn(move || {
            for line in BufReader::new(output).lines().map_while(Result::ok) {
                if sender.send(line).is_err() {
                    break;
                }
            }
        });
        Self {
            child,
            input,
            replies,
        }
    }

    fn send(&mut self, value: Value) {
        let input = self.input.as_mut().unwrap();
        serde_json::to_writer(&mut *input, &value).unwrap();
        input.write_all(b"\n").unwrap();
        input.flush().unwrap();
    }

    fn receive(&self, event: &str) -> Value {
        let line = self.replies.recv_timeout(WAIT).unwrap();
        assert!(!line.contains(SECRET), "engine printed the input secret");
        let value: Value = serde_json::from_str(&line).unwrap();
        assert_eq!(value["schema"], 1);
        assert_eq!(value["event"], event);
        value
    }

    fn wait_exit(&mut self, success: bool) {
        let deadline = Instant::now() + WAIT;
        loop {
            if let Some(result) = self.child.try_wait().unwrap() {
                assert_eq!(result.success(), success);
                return;
            }
            assert!(Instant::now() < deadline, "engine subprocess did not exit");
            thread::sleep(Duration::from_millis(10));
        }
    }
}

impl Drop for Probe {
    fn drop(&mut self) {
        self.input.take();
        if matches!(self.child.try_wait(), Ok(None)) {
            let _ = self.child.kill();
        }
        let _ = self.child.wait();
    }
}

#[test]
fn starts_loopback_reports_stats_and_releases_port_after_stop_or_eof() {
    for stop_command in [true, false] {
        let mut engine = Probe::new();
        engine.send(
            json!({"schema":1,"bind":"127.0.0.1:0","secret":SECRET,"telegram_websocket":true,
            "fake_tls_domain":"example.invalid","worker_domains":["relay.example.invalid"]}),
        );
        let ready = engine.receive("ready");
        let address: SocketAddr = ready["address"].as_str().unwrap().parse().unwrap();
        assert!(address.ip().is_loopback());
        assert_ne!(address.port(), 0);
        let mut client = TcpStream::connect_timeout(&address, WAIT).unwrap();
        client.set_read_timeout(Some(WAIT)).unwrap();
        let deadline = Instant::now() + WAIT;
        loop {
            engine.send(json!({"schema":1,"command":"stats"}));
            let stats = engine.receive("stats");
            assert_eq!(stats["ready"], true);
            assert_eq!(stats["websocket_connections"], 0);
            assert_eq!(stats["worker_connections"], 0);
            assert_eq!(stats["relay_connections"], 0);
            assert_eq!(stats["helper_connections"], 0);
            if stats["active"] == 1 {
                assert_eq!(stats["accepted"], 1);
                break;
            }
            assert!(
                Instant::now() < deadline,
                "engine did not accept loopback client"
            );
            thread::sleep(Duration::from_millis(10));
        }
        if stop_command {
            engine.send(json!({"schema":1,"command":"stop"}));
        } else {
            engine.input.take();
        }
        engine.receive("stopped");
        engine.wait_exit(true);
        assert_eq!(client.read(&mut [0]).unwrap(), 0);
        drop(client);
        TcpListener::bind(address).unwrap();
    }
}

#[test]
fn rejects_non_loopback_wrong_schema_and_oversized_input() {
    for config in [
        json!({"schema":1,"bind":"0.0.0.0:0","secret":SECRET}),
        json!({"schema":2,"bind":"127.0.0.1:0","secret":SECRET}),
        json!({"schema":1,"bind":"127.0.0.1:0","secret":SECRET,"fake_tls_domain":"bad domain"}),
    ] {
        let mut engine = Probe::new();
        engine.send(config);
        assert_eq!(engine.receive("error")["code"], "invalid_configuration");
        engine.wait_exit(false);
    }
    let mut engine = Probe::new();
    engine
        .input
        .as_mut()
        .unwrap()
        .write_all(&vec![b'x'; 16 * 1024 + 1])
        .unwrap();
    assert_eq!(engine.receive("error")["code"], "invalid_configuration");
    engine.wait_exit(false);
}
