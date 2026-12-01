use super::*;

use std::ffi::OsString;
use std::fs;
use std::net::TcpStream;
use std::process::Child;

use base64::{Engine as _, engine::general_purpose::STANDARD};
use ring::signature::{Ed25519KeyPair, KeyPair};
use sha2::{Digest, Sha256};
use time::{Date, Month};

use crate::{VerifiedManifest, verify_manifest};

const TEST_WAIT: Duration = Duration::from_secs(8);
const STARTUP: &str = r#"
import os, pathlib, sys, time, socket, traceback

root = pathlib.Path(__file__).parent
try:
    sys.path[:0] = [os.environ['TGPROXY_TEST_UPDATE_SOURCE'], os.environ['TGPROXY_TEST_PYTHON_SITE']]
    from utils.update_installer import acknowledge_update, bootstrap_dispatch
    if '--update-ack' not in sys.argv:
        (root / 'old.ready').touch()
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline and not (root / 'old.exit').exists():
            time.sleep(.025)
    else:
        import json
        plan = pathlib.Path(sys.argv[-2])
        with open(plan.parent / 'state.json', encoding='utf-8') as stream:
            state = json.load(stream)
        rollback = state['stage'].startswith('rollback_')
        result = bootstrap_dispatch()
        if result is not None:
            raise RuntimeError(f'Legacy bootstrap rejected the plan: {result}')
        if os.environ.get('TGPROXY_TEST_REFUSE_NEW_ACK') == '1' and not rollback:
            (root / 'new.no-ack').touch()
            time.sleep(8)
        with socket.socket() as listener:
            listener.bind(('127.0.0.1', 0))
            listener.listen()
            if not acknowledge_update():
                raise RuntimeError('Legacy ACK was not generated')
            (root / 'ready.endpoint').write_text(str(listener.getsockname()[1]), encoding='ascii')
            (root / 'ready.pid').write_text(str(os.getpid()), encoding='ascii')
            deadline = time.monotonic() + 8
            while time.monotonic() < deadline and not (root / 'ready.exit').exists():
                time.sleep(.025)
except BaseException:
    (root / 'probe.error').write_text(traceback.format_exc(), encoding='utf-8')
    raise
"#;

fn now() -> OffsetDateTime {
    Date::from_calendar_date(2026, Month::October, 24)
        .unwrap()
        .with_hms(12, 0, 0)
        .unwrap()
        .assume_utc()
}

fn synthetic_release(executable: &[u8]) -> VerifiedManifest {
    let material = Ed25519KeyPair::generate_pkcs8(&SystemRandom::new()).unwrap();
    let key = Ed25519KeyPair::from_pkcs8(material.as_ref()).unwrap();
    let public = STANDARD.encode(key.public_key().as_ref());
    let mut envelope = json!({"schema":1,"key_id":"test-native-updater","payload":{
        "version":"1.15.7","published_at":"2026-10-24T11:00:00Z","expires_at":"2026-10-25T11:00:00Z",
        "notes":"isolated compatibility probe","page_url":"https://example.invalid/",
        "assets":[{"name":"TgWsProxy_windows.exe","url":"https://example.invalid/test-fixture.exe",
            "size":executable.len(),"sha256":hex(&Sha256::digest(executable))}]
    }});
    envelope.sort_all_objects();
    envelope["signature"] =
        json!(STANDARD.encode(key.sign(&serde_json::to_vec(&envelope).unwrap()).as_ref()));
    verify_manifest(
        &serde_json::to_vec(&envelope).unwrap(),
        &[("test-native-updater", &public)],
        now(),
    )
    .unwrap()
}

struct Sandbox(PathBuf);

impl Sandbox {
    fn new() -> Self {
        let parent = std::env::temp_dir().canonicalize().unwrap();
        let path = parent.join(format!(
            "tgproxy-legacy-ack-{}-{}",
            std::process::id(),
            nonce::<16>().unwrap()
        ));
        fs::create_dir(&path).unwrap();
        Self(path)
    }

    fn wait(&self, name: &str) {
        let target = self.0.join(name);
        let deadline = Instant::now() + TEST_WAIT;
        while !target.is_file() {
            assert!(
                Instant::now() < deadline,
                "{name} missing: {}",
                self.error()
            );
            thread::sleep(POLL);
        }
    }

    fn error(&self) -> String {
        fs::read_to_string(self.0.join("probe.error")).unwrap_or_default()
    }
}

impl Drop for Sandbox {
    fn drop(&mut self) {
        for name in [
            "renamed update probe.exe",
            "probe.py",
            "config.json",
            "old.ready",
            "old.exit",
            "ready.endpoint",
            "ready.pid",
            "ready.exit",
            "new.no-ack",
            "probe.error",
        ] {
            let _ = fs::remove_file(self.0.join(name));
        }
        let _ = fs::remove_dir(&self.0);
    }
}

struct Previous(Child);

impl Drop for Previous {
    fn drop(&mut self) {
        if matches!(self.0.try_wait(), Ok(None)) {
            let _ = self.0.kill();
        }
        let _ = self.0.wait();
    }
}

#[test]
#[ignore = "requires TGPROXY_TEST_PYTHON_BASE and TGPROXY_TEST_PYTHON_SITE for the existing Python ACK module"]
fn relocated_python_application_acknowledges_startup_and_rollback_over_the_existing_protocol() {
    let python = PathBuf::from(std::env::var_os("TGPROXY_TEST_PYTHON_BASE").unwrap());
    let site = std::env::var_os("TGPROXY_TEST_PYTHON_SITE").unwrap();
    let project = Path::new(env!("CARGO_MANIFEST_DIR"))
        .ancestors()
        .nth(3)
        .unwrap();
    let original = fs::read(&python).unwrap();
    let mut candidate = original.clone();
    // A PE overlay distinguishes the two synthetic payloads without changing executed code.
    candidate.extend_from_slice(b"synthetic update transaction fixture");
    let release = synthetic_release(&candidate);

    for refuse_update in [false, true] {
        let sandbox = Sandbox::new();
        let executable = sandbox.0.join("renamed update probe.exe");
        let script = sandbox.0.join("probe.py");
        fs::write(&executable, &original).unwrap();
        fs::write(&script, STARTUP).unwrap();
        fs::write(sandbox.0.join("config.json"), b"isolated and unchanged").unwrap();
        let mut path = OsString::from(python.parent().unwrap());
        path.push(";");
        path.push(std::env::var_os("PATH").unwrap_or_default());
        let environment = [
            ("PATH", path),
            (
                "PYTHONHOME",
                python.parent().unwrap().as_os_str().to_owned(),
            ),
            ("PYTHONDONTWRITEBYTECODE", OsString::from("1")),
            ("TGPROXY_TEST_PYTHON_SITE", site.clone()),
            ("TGPROXY_TEST_UPDATE_SOURCE", project.as_os_str().to_owned()),
            (
                "TGPROXY_TEST_REFUSE_NEW_ACK",
                OsString::from(if refuse_update { "1" } else { "0" }),
            ),
            ("APPDATA", sandbox.0.as_os_str().to_owned()),
            ("LOCALAPPDATA", sandbox.0.as_os_str().to_owned()),
            ("USERPROFILE", sandbox.0.as_os_str().to_owned()),
            ("TEMP", sandbox.0.as_os_str().to_owned()),
            ("TMP", sandbox.0.as_os_str().to_owned()),
        ];
        let script = legacy_path(&script).unwrap();
        let mut previous = Previous(
            Command::new(&executable)
                .arg(&script)
                .envs(environment.iter().cloned())
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .spawn()
                .unwrap(),
        );
        sandbox.wait("old.ready");
        let update =
            PreparedUpdate::prepare(&executable, &release, "1.15.6", candidate.as_slice(), now())
                .unwrap();
        let mut handoff = update
            .capture_legacy_handoff(previous.0.id(), &[script.to_str().unwrap().to_owned()])
            .unwrap();
        handoff.old_exit_timeout = TEST_WAIT;
        handoff.ack_timeout = if refuse_update {
            Duration::from_secs(3)
        } else {
            TEST_WAIT
        };
        handoff.environment = environment
            .into_iter()
            .map(|(name, value)| (name.into(), value))
            .collect();
        let old_exit = sandbox.0.join("old.exit");
        let release_previous = thread::spawn(move || {
            thread::sleep(Duration::from_millis(100));
            fs::write(old_exit, []).unwrap();
        });
        let report = update
            .apply_legacy(handoff, now())
            .unwrap_or_else(|error| panic!("{error:?} {}", sandbox.error()));
        release_previous.join().unwrap();
        assert!(previous.0.wait().unwrap().success());
        assert!(report.cleanup_error.is_none(), "{report:?}");
        if refuse_update {
            assert!(matches!(
                report.outcome,
                super::super::ApplyOutcome::RolledBack {
                    failed_at: ApplyStep::Ack
                }
            ));
            assert!(sandbox.0.join("new.no-ack").is_file());
            assert!(fs::read(&executable).unwrap() == original);
        } else {
            assert!(matches!(
                report.outcome,
                super::super::ApplyOutcome::Installed
            ));
            assert!(fs::read(&executable).unwrap() == candidate);
        }
        sandbox.wait("ready.endpoint");
        sandbox.wait("ready.pid");
        let port = fs::read_to_string(sandbox.0.join("ready.endpoint"))
            .unwrap()
            .parse::<u16>()
            .unwrap();
        let pid = fs::read_to_string(sandbox.0.join("ready.pid"))
            .unwrap()
            .parse()
            .unwrap();
        let process = native::Process::open(pid).unwrap();
        assert_eq!(process.image().unwrap(), executable);
        TcpStream::connect_timeout(&([127, 0, 0, 1], port).into(), TEST_WAIT).unwrap();
        fs::write(sandbox.0.join("ready.exit"), []).unwrap();
        let deadline = Instant::now() + TEST_WAIT;
        while process.alive().unwrap() {
            assert!(
                Instant::now() < deadline,
                "owned probe process did not exit"
            );
            thread::sleep(POLL);
        }
        assert_eq!(
            fs::read(sandbox.0.join("config.json")).unwrap(),
            b"isolated and unchanged"
        );
        assert!(!sandbox.0.join(super::super::LOCK).exists());
        assert!(
            !fs::read_dir(&sandbox.0)
                .unwrap()
                .filter_map(Result::ok)
                .any(|entry| entry
                    .file_name()
                    .to_string_lossy()
                    .starts_with(".tgproxy-update-"))
        );
    }
}
