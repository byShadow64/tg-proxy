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
    let (manifest, public) =
        signed_test_manifest(executable, "2026-10-24T11:00:00Z", "2026-10-25T11:00:00Z");
    verify_manifest(&manifest, &[("test-native-updater", &public)], now()).unwrap()
}

fn signed_test_manifest(executable: &[u8], published: &str, expires: &str) -> (Vec<u8>, String) {
    let material = Ed25519KeyPair::generate_pkcs8(&SystemRandom::new()).unwrap();
    let key = Ed25519KeyPair::from_pkcs8(material.as_ref()).unwrap();
    let public = STANDARD.encode(key.public_key().as_ref());
    let mut envelope = json!({"schema":1,"key_id":"test-native-updater","payload":{
        "version":"1.15.7","published_at":published,"expires_at":expires,
        "notes":"isolated compatibility probe","page_url":"https://example.invalid/",
        "assets":[{"name":"TgWsProxy_windows.exe","url":"https://example.invalid/test-fixture.exe",
            "size":executable.len(),"sha256":hex(&Sha256::digest(executable))}]
    }});
    envelope.sort_all_objects();
    envelope["signature"] =
        json!(STANDARD.encode(key.sign(&serde_json::to_vec(&envelope).unwrap()).as_ref()));
    (serde_json::to_vec(&envelope).unwrap(), public)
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
fn failed_state_replace_clears_its_temporary_record_for_recovery() {
    use std::os::windows::fs::OpenOptionsExt as _;
    use windows_sys::Win32::Storage::FileSystem::{FILE_SHARE_READ, FILE_SHARE_WRITE};

    let sandbox = Sandbox::new();
    let path = sandbox.0.join("state.json");
    let previous = native::Process::open(std::process::id()).unwrap();
    let starter = LegacyStartup {
        plan: sandbox.0.join("plan.json"),
        helper: previous.identity,
        token: nonce::<32>().unwrap(),
        handoff: LegacyHandoff {
            target: std::env::current_exe().unwrap(),
            stage: sandbox.0.clone(),
            previous,
            arguments: Vec::new(),
            old_exit_timeout: TEST_WAIT,
            ack_timeout: TEST_WAIT,
            environment: Vec::new(),
        },
    };
    starter.state("ready", None, None).unwrap();
    let reader = fs::OpenOptions::new()
        .read(true)
        .share_mode(FILE_SHARE_READ | FILE_SHARE_WRITE)
        .open(&path)
        .unwrap();
    assert!(starter.state("replacing", None, None).is_err());
    assert!(!sandbox.0.join("state.json.tmp").exists());
    drop(reader);
    starter.state("rollback_launching", None, None).unwrap();
    let record: Value = serde_json::from_slice(&fs::read(&path).unwrap()).unwrap();
    assert_eq!(record["stage"], "rollback_launching");
    fs::remove_file(path).unwrap();
}

#[cfg(feature = "updater-cli")]
#[test]
#[ignore = "requires TGPROXY_TEST_PYTHON_BASE for genuine frozen-handoff process identities"]
fn staged_native_helper_validates_the_signature_and_cancels_before_replacement() {
    let python = PathBuf::from(std::env::var_os("TGPROXY_TEST_PYTHON_BASE").unwrap());
    let sandbox = Sandbox::new();
    let target = sandbox.0.join("renamed update probe.exe");
    let stage = sandbox
        .0
        .join(".tgproxy-update-0123456789abcdef0123456789abcdef");
    fs::create_dir(&stage).unwrap();
    let helper = stage.join("helper.exe");
    fs::copy(&python, &target).unwrap();
    fs::copy(&python, &helper).unwrap();
    let mut path = OsString::from(python.parent().unwrap());
    path.push(";");
    path.push(std::env::var_os("PATH").unwrap_or_default());
    let spawn = |executable: &Path| {
        Previous(
            Command::new(executable)
                .args(["-c", "import time; time.sleep(20)"])
                .env("PYTHONHOME", python.parent().unwrap())
                .env("PATH", &path)
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .spawn()
                .unwrap(),
        )
    };
    let old_child = spawn(&target);
    let helper_child = spawn(&helper);
    let payload = b"synthetic verified candidate";
    let lock = sandbox.0.join(".tgproxy-update.lock");
    let original = fs::read(&target).unwrap();
    let token = nonce::<32>().unwrap();
    let current = OffsetDateTime::now_utc();
    let stamp = |date: OffsetDateTime| {
        format!(
            "{:04}-{:02}-{:02}T{:02}:{:02}:{:02}Z",
            date.year(),
            date.month() as u8,
            date.day(),
            date.hour(),
            date.minute(),
            date.second()
        )
    };
    let (manifest, public) = signed_test_manifest(
        payload,
        &stamp(current - time::Duration::minutes(1)),
        &stamp(current + time::Duration::hours(1)),
    );
    let plan = stage.join("plan.json");
    let release = stage.join("release.json");
    let write = |path: &Path, record: serde_json::Value| {
        fs::write(path, serde_json::to_vec(&record).unwrap()).unwrap()
    };
    write(
        &plan,
        json!({"schema":1,"token":token,"target":target.file_name().unwrap().to_str().unwrap(),
        "created":current.unix_timestamp(),"old_digest":hex(&Sha256::digest(&original)),
        "new_digest":hex(&Sha256::digest(payload)),"size":payload.len(),
        "old_process":native::Process::open(old_child.0.id()).unwrap().identity,"arguments":[]}),
    );
    write(
        &lock,
        json!({"token":token,"stage":stage.file_name().unwrap().to_str().unwrap(),
        "owner":native::Process::open(helper_child.0.id()).unwrap().identity}),
    );
    fs::write(stage.join("payload.exe"), payload).unwrap();
    fs::write(&release, b"invalid").unwrap();
    let keys = [("test-native-updater", public.as_str())];
    assert!(install_staged_update(&plan, &token, &keys, "1.15.6").is_err());
    assert!(!stage.join("state.json").exists());
    fs::write(&release, manifest).unwrap();
    let cancel_stage = stage.clone();
    let cancel = thread::spawn(move || {
        let deadline = Instant::now() + TEST_WAIT;
        let state = cancel_stage.join("state.json");
        while !state.is_file() {
            assert!(
                Instant::now() < deadline,
                "native installer did not become ready"
            );
            thread::sleep(POLL);
        }
        let state: serde_json::Value = serde_json::from_slice(&fs::read(state).unwrap()).unwrap();
        assert_eq!(state["stage"], "ready");
        fs::write(cancel_stage.join("cancel"), []).unwrap();
    });
    let result = install_staged_update(&plan, &token, &keys, "1.15.6");
    cancel.join().unwrap();
    assert_eq!(result.unwrap_err().kind(), io::ErrorKind::Interrupted);
    assert_eq!(fs::read(&target).unwrap(), original);
    assert_eq!(fs::read(stage.join("original.exe")).unwrap(), original);
    assert!(!stage.join("previous.exe").exists());
    drop((old_child, helper_child));
    for name in [
        "helper.exe",
        "payload.exe",
        "original.exe",
        "release.json",
        "plan.json",
        "state.json",
        "cancel",
    ] {
        fs::remove_file(stage.join(name)).unwrap();
    }
    fs::remove_dir(stage).unwrap();
    fs::remove_file(lock).unwrap();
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
