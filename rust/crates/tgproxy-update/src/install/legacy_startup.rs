use std::io;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use ring::rand::{SecureRandom, SystemRandom};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use time::OffsetDateTime;

use super::{
    ApplyError, ApplyReport, ApplyStep, PreparedUpdate, StartupAttempt, UpdateStartup,
    checked_directory, invalid_data, open_file, ordinary,
};

#[allow(unsafe_code)]
mod native;
#[cfg(feature = "updater-cli")]
mod staged;
#[cfg(feature = "updater-cli")]
pub use staged::{StagedOutcome, install_staged_update};
#[cfg(test)]
mod tests;

const OLD_EXIT_TIMEOUT: Duration = Duration::from_secs(60);
const ACK_TIMEOUT: Duration = Duration::from_secs(90);
const POLL: Duration = Duration::from_millis(50);
const RECORD_BYTES: u64 = 65_536;

#[derive(Clone, Copy, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Identity {
    pid: u32,
    created: f64,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Ack {
    token: String,
    attempt: String,
    process: Identity,
}

/// A cap on this update's exact old process, whose Windows handle is captured before exit.
/// This implements the existing Python launch/ACK records without changing legacy dispatch.
pub struct LegacyHandoff {
    target: PathBuf,
    stage: PathBuf,
    previous: native::Process,
    arguments: Vec<String>,
    old_exit_timeout: Duration,
    ack_timeout: Duration,
    #[cfg(test)]
    environment: Vec<(std::ffi::OsString, std::ffi::OsString)>,
}

impl PreparedUpdate {
    /// Capture the previous process while it is still running the prepared executable.
    pub fn capture_legacy_handoff(
        &self,
        pid: u32,
        arguments: &[String],
    ) -> io::Result<LegacyHandoff> {
        if arguments.len() > 128
            || arguments.iter().any(|arg| {
                arg.chars().count() > 32_768
                    || arg.contains('\0')
                    || ["--apply-update", "--cleanup-update", "--update-ack"]
                        .into_iter()
                        .any(|prefix| arg.starts_with(prefix))
            })
        {
            return Err(invalid_data("invalid update relaunch arguments"));
        }
        let previous = native::Process::open(pid)?;
        if !previous.alive()? || previous.image()? != self.target {
            return Err(invalid_data(
                "the prior process does not own the prepared executable",
            ));
        }
        Ok(LegacyHandoff {
            target: self.target.clone(),
            stage: self.stage.dir.clone(),
            previous,
            arguments: arguments.into(),
            old_exit_timeout: OLD_EXIT_TIMEOUT,
            ack_timeout: ACK_TIMEOUT,
            #[cfg(test)]
            environment: Vec::new(),
        })
    }

    /// Wait for that exact original process to exit, install, and require the existing ACK.
    /// The caller must be an independent process, outside the target executable being replaced.
    pub fn apply_legacy(
        self,
        handoff: LegacyHandoff,
        now: OffsetDateTime,
    ) -> Result<ApplyReport, ApplyError> {
        if handoff.target != self.target || handoff.stage != self.stage.dir {
            return Err(self.error(
                ApplyStep::Preflight,
                invalid_data("handoff belongs to a different update"),
            ));
        }
        if handoff.previous.identity.pid == std::process::id() {
            return Err(self.error(
                ApplyStep::Preflight,
                invalid_data("the updater must be a separate process"),
            ));
        }
        let mut startup = handoff
            .prepare(&self)
            .map_err(|error| self.error(ApplyStep::Preflight, error))?;
        // A caller-controlled verification instant also advances by the elapsed handoff time.
        let began = Instant::now();
        startup
            .handoff
            .wait_for_exit()
            .map_err(|error| self.error(ApplyStep::Preflight, error))?;
        let elapsed = time::Duration::try_from(began.elapsed())
            .map_err(|error| self.error(ApplyStep::Preflight, invalid_data(error)))?;
        let current = now.checked_add(elapsed).ok_or_else(|| {
            self.error(ApplyStep::Preflight, invalid_data("invalid update clock"))
        })?;
        self.apply(&mut startup, current)
    }
}

impl LegacyHandoff {
    fn prepare(self, update: &PreparedUpdate) -> io::Result<LegacyStartup> {
        checked_directory(&self.stage)?;
        let token = nonce::<32>()?;
        let plan = self.stage.join("plan.json");
        let helper = native::Process::open(std::process::id())?.identity;
        let unix_now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_err(invalid_data)?
            .as_secs_f64();
        let target_name = self
            .target
            .file_name()
            .and_then(|name| name.to_str())
            .ok_or_else(|| invalid_data("invalid executable name"))?;
        write_new_record(
            &plan,
            &json!({"schema":1,"token":token,"target":target_name,"created":unix_now,
            "old_digest":hex(&update.original.digest), "new_digest":hex(&update.payload.digest), "size":update.payload.size,
            "old_process":self.previous.identity,"arguments":self.arguments}),
        )?;
        let starter = LegacyStartup {
            handoff: self,
            plan,
            helper,
            token,
        };
        starter.state("ready", None, None)?;
        Ok(starter)
    }

    fn wait_for_exit(&self) -> io::Result<()> {
        let deadline = Instant::now() + self.old_exit_timeout;
        loop {
            match std::fs::symlink_metadata(self.stage.join("cancel")) {
                Ok(info) => {
                    ordinary(&info, false)?;
                    return Err(io::Error::new(
                        io::ErrorKind::Interrupted,
                        "update cancelled before replacement",
                    ));
                }
                Err(error) if error.kind() == io::ErrorKind::NotFound => {}
                Err(error) => return Err(error),
            }
            if !self.previous.alive()? {
                return Ok(());
            }
            if Instant::now() >= deadline {
                return Err(timed_out("the previous application did not exit"));
            }
            thread::sleep(POLL);
        }
    }
}

struct LegacyStartup {
    handoff: LegacyHandoff,
    plan: PathBuf,
    helper: Identity,
    token: String,
}

struct Launch {
    process: native::JobProcess,
    attempt: String,
    state_failure: Option<io::Error>,
}

impl LegacyStartup {
    fn state(
        &self,
        state: &str,
        attempt: Option<&str>,
        launched: Option<Identity>,
    ) -> io::Result<()> {
        let mut record = json!({"stage":state,"helper":self.helper});
        if let Some(attempt) = attempt {
            record["attempt"] = json!(attempt);
        }
        if let Some(launched) = launched {
            record["launched"] = json!(launched);
        }
        let temporary = self.handoff.stage.join("state.json.tmp");
        let destination = self.handoff.stage.join("state.json");
        match std::fs::symlink_metadata(&destination) {
            Ok(info) => ordinary(&info, false)?,
            Err(error) if error.kind() == io::ErrorKind::NotFound => {}
            Err(error) => return Err(error),
        }
        write_new_record(&temporary, &record)?;
        let deadline = Instant::now() + Duration::from_secs(2);
        loop {
            match std::fs::rename(&temporary, &destination) {
                Ok(()) => return Ok(()),
                Err(error)
                    if Instant::now() < deadline
                        && matches!(error.raw_os_error(), Some(5 | 32 | 33)) =>
                {
                    thread::sleep(POLL)
                }
                Err(error) => {
                    let _ = std::fs::remove_file(&temporary);
                    return Err(error);
                }
            }
        }
    }

    fn valid_ack(&self, launch: &Launch) -> io::Result<bool> {
        use std::io::Read as _;
        let ack = self.handoff.stage.join("ack.json");
        let file = match open_file(&ack) {
            Ok(file) => file,
            Err(error)
                if matches!(
                    error.kind(),
                    io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied
                ) =>
            {
                return Ok(false);
            }
            Err(error) => return Err(error),
        };
        let mut raw = Vec::new();
        file.take(RECORD_BYTES + 1).read_to_end(&mut raw)?;
        if raw.len() > RECORD_BYTES as usize {
            return Ok(false);
        }
        let Ok(value) = serde_json::from_slice::<Ack>(&raw) else {
            return Ok(false);
        };
        if value.token != self.token || value.attempt != launch.attempt {
            return Ok(false);
        }
        let Ok(process) = native::Process::open(value.process.pid) else {
            return Ok(false);
        };
        Ok(
            (process.identity.created - value.process.created).abs() < 0.001
                && process.alive()?
                && launch.process.contains(&process)?
                && process.image()? == self.handoff.target
                && process.alive()?,
        )
    }
}

impl UpdateStartup for LegacyStartup {
    type Process = Launch;

    fn launch(&mut self, executable: &Path, update: StartupAttempt) -> io::Result<Self::Process> {
        let attempt = nonce::<16>()?;
        let (launching, launched) = match update {
            StartupAttempt::Updated => ("launching", "launched"),
            StartupAttempt::Restored => ("rollback_launching", "rollback_launched"),
        };
        self.state(launching, Some(&attempt), None)?;
        let mut command = Command::new(legacy_path(executable)?);
        command
            .args(&self.handoff.arguments)
            .arg("--update-ack")
            .arg(legacy_path(&self.plan)?)
            .arg(&self.token)
            .current_dir(executable.parent().unwrap())
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        for (name, value) in std::env::vars_os() {
            if let Some(name) = name.to_str() {
                if name.starts_with("_PYI_") || matches!(name, "_MEIPASS2" | "_MEIPASS") {
                    command.env_remove(name);
                } else if let Some(original) = name
                    .strip_suffix("_ORIG")
                    .filter(|key| matches!(*key, "PATH" | "LD_LIBRARY_PATH" | "LIBPATH"))
                {
                    command.env(original, value).env_remove(name);
                }
            }
        }
        command.env("PYINSTALLER_RESET_ENVIRONMENT", "1");
        #[cfg(test)]
        command.envs(
            self.handoff
                .environment
                .iter()
                .map(|(key, value)| (key, value)),
        );
        let process = native::JobProcess::spawn(command)?;
        let state_failure = self
            .state(launched, Some(&attempt), process.identity().ok())
            .err();
        Ok(Launch {
            process,
            attempt,
            state_failure,
        })
    }

    fn wait_ack(&mut self, launch: &mut Self::Process) -> io::Result<()> {
        if let Some(error) = launch
            .process
            .take_start_error()
            .or_else(|| launch.state_failure.take())
        {
            return Err(error);
        }
        let deadline = Instant::now() + self.handoff.ack_timeout;
        loop {
            if self.valid_ack(launch)? {
                return Ok(());
            }
            if !launch.process.active()? {
                return Err(io::Error::other(
                    "the started application exited before ACK",
                ));
            }
            if Instant::now() >= deadline {
                return Err(timed_out(
                    "the started application did not acknowledge a ready listener",
                ));
            }
            thread::sleep(POLL);
        }
    }

    fn stop_owned(&mut self, launch: Self::Process) -> io::Result<()> {
        launch.process.terminate()
    }
}

fn write_new_record(path: &Path, record: &Value) -> io::Result<()> {
    let file = std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(path)?;
    let result = serde_json::to_writer(&file, record)
        .map_err(invalid_data)
        .and_then(|()| file.sync_all());
    if result.is_err() {
        drop(file);
        let _ = std::fs::remove_file(path);
    }
    result
}

fn legacy_path(path: &Path) -> io::Result<PathBuf> {
    let path = path
        .to_str()
        .ok_or_else(|| invalid_data("the legacy update path is not representable"))?;
    // Python pathlib resolves ordinary paths before comparing the target to sys.executable.
    if let Some(unc) = path.strip_prefix(r"\\?\UNC\") {
        return Ok(PathBuf::from(format!(r"\\{unc}")));
    }
    Ok(PathBuf::from(path.strip_prefix(r"\\?\").unwrap_or(path)))
}

fn nonce<const N: usize>() -> io::Result<String> {
    let mut bytes = [0; N];
    SystemRandom::new()
        .fill(&mut bytes)
        .map_err(|_| io::Error::other("update random source is unavailable"))?;
    Ok(hex(&bytes))
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|byte| format!("{byte:02x}")).collect()
}

fn timed_out(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::TimedOut, message)
}
