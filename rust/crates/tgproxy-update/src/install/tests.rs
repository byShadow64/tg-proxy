use super::*;

use std::os::windows::process::CommandExt;
use std::process::Command;
use std::time::{SystemTime, UNIX_EPOCH};

use time::{Date, Duration, Month};

use crate::verify_manifest;

const OLD: &[u8] = b"isolated previously installed executable";
const NEW: &[u8] = b"payload";
const CONFIG: &[u8] = b"isolated config and opaque synthetic tokens";

fn now() -> OffsetDateTime {
    Date::from_calendar_date(2026, Month::October, 24)
        .unwrap()
        .with_hms(12, 0, 0)
        .unwrap()
        .assume_utc()
}

fn release() -> VerifiedManifest {
    verify_manifest(
        include_bytes!("../../tests/fixtures/python-signed-manifest.json"),
        &[(
            "synthetic-rust-test",
            "IIljtyZFJD2rJvY2ztmWmY0rHFzT5o2kzFlNFKq+Dm0=",
        )],
        now(),
    )
    .unwrap()
}

struct Fixture {
    root: PathBuf,
    executable: PathBuf,
}

impl Fixture {
    fn new() -> Self {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let root = std::env::temp_dir().canonicalize().unwrap().join(format!(
            "tgproxy-update-transaction-{}-{nonce}",
            std::process::id()
        ));
        fs::create_dir(&root).unwrap();
        let executable = root.join("renamed TG proxy.exe");
        fs::write(&executable, OLD).unwrap();
        fs::write(root.join("config.json"), CONFIG).unwrap();
        Self { root, executable }
    }

    fn prepare(&self) -> PreparedUpdate {
        PreparedUpdate::prepare(&self.executable, &release(), "1.15.6", NEW, now()).unwrap()
    }

    fn assert_content(&self, executable: &[u8]) {
        assert_eq!(fs::read(&self.executable).unwrap(), executable);
        assert_eq!(fs::read(self.root.join("config.json")).unwrap(), CONFIG);
    }

    fn assert_clean(&self, executable: &[u8]) {
        self.assert_content(executable);
        assert_eq!(fs::read_dir(&self.root).unwrap().count(), 2);
    }
}

impl Drop for Fixture {
    fn drop(&mut self) {
        if let Ok(entries) = fs::read_dir(&self.root) {
            for entry in entries.flatten() {
                if entry.file_type().is_ok_and(|kind| kind.is_dir()) {
                    // This test fixture owns this single stage level and these exact names.
                    for name in [PAYLOAD, ORIGINAL, PREVIOUS, RESTORE, "linked.exe"] {
                        let _ = fs::remove_file(entry.path().join(name));
                    }
                    let _ = fs::remove_dir(entry.path());
                } else {
                    let _ = fs::remove_file(entry.path());
                }
            }
        }
        let _ = fs::remove_dir(&self.root);
    }
}

#[derive(Default)]
struct Startup {
    attempted: Vec<StartupAttempt>,
    stopped: Vec<StartupAttempt>,
    fail_launch: bool,
    fail_ack: bool,
}

impl UpdateStartup for Startup {
    type Process = StartupAttempt;

    fn launch(&mut self, executable: &Path, attempt: StartupAttempt) -> io::Result<Self::Process> {
        self.attempted.push(attempt);
        if attempt == StartupAttempt::Updated && self.fail_launch {
            return Err(io::Error::other("synthetic launch failure"));
        }
        let expected = match attempt {
            StartupAttempt::Updated => NEW,
            StartupAttempt::Restored => OLD,
        };
        assert_eq!(fs::read(executable).unwrap(), expected);
        Ok(attempt)
    }

    fn wait_ack(&mut self, process: &mut Self::Process) -> io::Result<()> {
        if *process == StartupAttempt::Updated && self.fail_ack {
            return Err(io::Error::new(
                io::ErrorKind::TimedOut,
                "synthetic ACK timeout",
            ));
        }
        Ok(())
    }

    fn stop_owned(&mut self, process: Self::Process) -> io::Result<()> {
        self.stopped.push(process);
        Ok(())
    }
}

#[test]
fn installs_only_after_staging_and_keeps_profiles_unchanged() {
    let fixture = Fixture::new();
    let update = fixture.prepare();
    fixture.assert_content(OLD);
    assert_eq!(update.stage.dir.parent().unwrap(), fixture.root);
    assert!(matches!(
        PreparedUpdate::prepare(&fixture.executable, &release(), "1.15.6", NEW, now()),
        Err(error) if error.kind() == io::ErrorKind::AlreadyExists
    ));
    let mut startup = Startup::default();
    let report = update.apply(&mut startup, now()).unwrap();
    assert!(matches!(report.outcome, ApplyOutcome::Installed));
    assert!(report.cleanup_error.is_none());
    assert_eq!(startup.attempted, [StartupAttempt::Updated]);
    fixture.assert_clean(NEW);
}

#[test]
fn rejects_invalid_offer_and_late_install_before_any_swap() {
    let fixture = Fixture::new();
    let release = release();
    for (installed, offered) in [("1.15.7", NEW), ("1.15.6", &b"payloae"[..])] {
        assert!(
            PreparedUpdate::prepare(&fixture.executable, &release, installed, offered, now())
                .is_err()
        );
        fixture.assert_clean(OLD);
    }
    let mut startup = Startup::default();
    let error = fixture
        .prepare()
        .apply(&mut startup, now() + Duration::days(100))
        .unwrap_err();
    assert_eq!(error.step, ApplyStep::Preflight);
    assert!(startup.attempted.is_empty());
    fixture.assert_clean(OLD);
}

#[test]
fn rolls_back_launch_or_ack_failures_using_real_replacement() {
    for (step, launch, ack) in [
        (ApplyStep::Launch, true, false),
        (ApplyStep::Ack, false, true),
    ] {
        let fixture = Fixture::new();
        let mut startup = Startup {
            fail_launch: launch,
            fail_ack: ack,
            ..Startup::default()
        };
        let report = fixture.prepare().apply(&mut startup, now()).unwrap();
        assert!(
            matches!(report.outcome, ApplyOutcome::RolledBack { failed_at } if failed_at == step)
        );
        assert!(report.cleanup_error.is_none());
        assert_eq!(
            startup.attempted,
            [StartupAttempt::Updated, StartupAttempt::Restored]
        );
        assert_eq!(startup.stopped.len(), usize::from(ack));
        fixture.assert_clean(OLD);
    }
}

#[test]
fn handles_replacement_error_before_and_after_the_original_was_moved() {
    let fixture = Fixture::new();
    let mut startup = Startup::default();
    let updater = fixture.prepare();
    let error = updater
        .apply_with(&mut startup, now(), |_target, _replacement, _backup| {
            Err(io::Error::other("synthetic untouched rename failure"))
        })
        .unwrap_err();
    assert_eq!(error.step, ApplyStep::Replace);
    assert!(error.recovery_workspace.is_none());
    assert!(startup.attempted.is_empty());
    fixture.assert_clean(OLD);

    let report = fixture
        .prepare()
        .apply_with(&mut startup, now(), |target, _replacement, backup| {
            fs::rename(target, backup.unwrap())?;
            Err(io::Error::other("synthetic partial ReplaceFile failure"))
        })
        .unwrap();
    assert!(matches!(
        report.outcome,
        ApplyOutcome::RolledBack {
            failed_at: ApplyStep::Replace
        }
    ));
    assert!(report.cleanup_error.is_none());
    assert_eq!(startup.attempted, [StartupAttempt::Restored]);
    fixture.assert_clean(OLD);
}

#[test]
fn preserves_verified_recovery_files_when_rollback_itself_fails() {
    let fixture = Fixture::new();
    let mut startup = Startup {
        fail_ack: true,
        ..Startup::default()
    };
    let error = fixture
        .prepare()
        .apply_with(&mut startup, now(), |target, replacement, backup| {
            if backup.is_none() {
                return Err(io::Error::other("synthetic rollback rename failure"));
            }
            windows_rename::replace(target, replacement, backup)
        })
        .unwrap_err();
    assert_eq!(error.step, ApplyStep::Restore);
    let workspace = error.recovery_workspace.unwrap();
    assert_eq!(fs::read(workspace.join(ORIGINAL)).unwrap(), OLD);
    assert_eq!(fs::read(workspace.join(PREVIOUS)).unwrap(), OLD);
    assert!(fixture.root.join(LOCK).is_file());
    fixture.assert_content(NEW);
}

#[test]
fn rejects_nonregular_targets_and_junction_ancestors() {
    let fixture = Fixture::new();
    let directory = fixture.root.join("directory.exe");
    fs::create_dir(&directory).unwrap();
    assert!(PreparedUpdate::prepare(&directory, &release(), "1.15.6", NEW, now()).is_err());
    fs::remove_dir(directory).unwrap();

    let real = fixture.root.join("real");
    let junction = fixture.root.join("junction");
    fs::create_dir(&real).unwrap();
    fs::write(real.join("linked.exe"), OLD).unwrap();
    let status = Command::new("powershell.exe")
        .args(["-NoProfile", "-NonInteractive", "-Command", "$ErrorActionPreference='Stop'; New-Item -ItemType Junction -Path $env:TGPROXY_TEST_JUNCTION -Target $env:TGPROXY_TEST_REAL | Out-Null"])
        .env("TGPROXY_TEST_JUNCTION", &junction)
        .env("TGPROXY_TEST_REAL", &real)
        .creation_flags(0x0800_0000)
        .status().unwrap();
    assert!(status.success());
    assert!(
        PreparedUpdate::prepare(
            &junction.join("linked.exe"),
            &release(),
            "1.15.6",
            NEW,
            now()
        )
        .is_err()
    );
    fs::remove_dir(junction).unwrap();
    fs::remove_file(real.join("linked.exe")).unwrap();
    fs::remove_dir(real).unwrap();
    fixture.assert_clean(OLD);
}
