use std::fs::{self, File, Metadata, OpenOptions};
use std::io::{self, Read, Write};
use std::os::windows::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Component, Path, PathBuf, Prefix};

use ring::rand::{SecureRandom, SystemRandom};
use sha2::{Digest, Sha256};
use time::OffsetDateTime;
use windows_sys::Win32::Storage::FileSystem::{
    FILE_ATTRIBUTE_REPARSE_POINT, FILE_FLAG_OPEN_REPARSE_POINT,
};

use crate::manifest::check_interval;
use crate::{MAX_ASSET_BYTES, VerifiedManifest, version_is_newer};

const EXE: &str = "TgWsProxy_windows.exe";
const LOCK: &str = ".tgproxy-update.lock";
const PAYLOAD: &str = "payload.exe";
const ORIGINAL: &str = "original.exe";
const PREVIOUS: &str = "previous.exe";
const RESTORE: &str = "restore.exe";
const LEGACY_FILES: &[&str] = &[
    "plan.json",
    "state.json",
    "state.json.tmp",
    "ack.json",
    "ack.json.tmp",
    "cancel",
];

mod legacy_startup;
pub use legacy_startup::LegacyHandoff;
#[cfg(feature = "updater-cli")]
pub use legacy_startup::{StagedOutcome, install_staged_update};

/// Same-volume staged update. Preparation does not replace the target.
pub struct PreparedUpdate {
    target: PathBuf,
    stage: Workspace,
    original: FileState,
    payload: FileState,
    published: OffsetDateTime,
    expires: OffsetDateTime,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StartupAttempt {
    Updated,
    Restored,
}

/// Process integration for an already-stopped app. A successful ACK must identify
/// this attempt's owned, live process and confirm that the listener is ready.
pub trait UpdateStartup {
    type Process;

    /// On error, there must be no live process from this launch attempt.
    fn launch(&mut self, executable: &Path, attempt: StartupAttempt) -> io::Result<Self::Process>;
    fn wait_ack(&mut self, process: &mut Self::Process) -> io::Result<()>;
    fn stop_owned(&mut self, process: Self::Process) -> io::Result<()>;
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ApplyStep {
    Preflight,
    Replace,
    Launch,
    Ack,
    StopUnhealthy,
    Restore,
    RestoreLaunch,
    RestoreAck,
}

#[derive(Debug)]
pub struct ApplyError {
    pub step: ApplyStep,
    pub source: io::Error,
    pub recovery_workspace: Option<PathBuf>,
}

#[derive(Debug)]
pub enum ApplyOutcome {
    Installed,
    RolledBack { failed_at: ApplyStep },
}

#[derive(Debug)]
pub struct ApplyReport {
    pub outcome: ApplyOutcome,
    /// A valid target remains installed or restored. The optional error concerns only cleanup.
    pub cleanup_error: Option<io::Error>,
}

impl PreparedUpdate {
    /// Supply a freshly validated signed manifest from the existing update channel.
    pub fn prepare(
        target: &Path,
        release: &VerifiedManifest,
        installed_version: &str,
        download: impl Read,
        now: OffsetDateTime,
    ) -> io::Result<Self> {
        check_interval(release.published_at(), release.expires_at(), now).map_err(invalid_data)?;
        if !version_is_newer(release.version(), installed_version).map_err(invalid_data)? {
            return Err(invalid_data("the signed update is not newer"));
        }
        let asset = release
            .assets()
            .iter()
            .find(|asset| asset.name() == EXE)
            .ok_or_else(|| invalid_data("the signed release has no Windows executable"))?;
        let parent = executable_parent(target)?;
        let target = parent.join(target.file_name().unwrap());
        let stage = Workspace::new(&parent)?;
        let payload = FileState {
            size: asset.size(),
            digest: *asset.sha256(),
        };
        let staged_payload = stage.dir.join(PAYLOAD);
        write_new(&staged_payload, download, payload.size)?;
        asset
            .verify_content(open_file(&staged_payload)?)
            .map_err(invalid_data)?;
        let original = measure(&target)?;
        copy_verified(&target, &stage.dir.join(ORIGINAL), original)?;
        Ok(Self {
            target,
            stage,
            original,
            payload,
            published: release.published_at(),
            expires: release.expires_at(),
        })
    }

    /// Replace the target after the prior process has exited. The supplied startup
    /// adapter is responsible for a bounded, process-identity-checked ACK.
    pub fn apply(
        self,
        startup: &mut impl UpdateStartup,
        now: OffsetDateTime,
    ) -> Result<ApplyReport, ApplyError> {
        self.apply_with(startup, now, windows_rename::replace_with_retry)
    }

    fn apply_with(
        mut self,
        startup: &mut impl UpdateStartup,
        now: OffsetDateTime,
        mut replace: impl FnMut(&Path, &Path, Option<&Path>) -> io::Result<()>,
    ) -> Result<ApplyReport, ApplyError> {
        self.preflight(now)
            .map_err(|error| self.error(ApplyStep::Preflight, error))?;
        let candidate = self.stage.dir.join(PAYLOAD);
        let previous = self.stage.dir.join(PREVIOUS);
        self.stage.preserve = true;
        if let Err(error) = replace(&self.target, &candidate, Some(&previous)) {
            if self.original.check(&self.target).is_ok() {
                self.stage.preserve = false;
                return Err(self.error(ApplyStep::Replace, error));
            }
            return self.rollback(startup, ApplyStep::Replace, &mut replace);
        }
        if self.payload.check(&self.target).is_err() {
            return self.rollback(startup, ApplyStep::Replace, &mut replace);
        }
        let mut process = match startup.launch(&self.target, StartupAttempt::Updated) {
            Ok(process) => process,
            Err(_) => return self.rollback(startup, ApplyStep::Launch, &mut replace),
        };
        if startup
            .wait_ack(&mut process)
            .and_then(|()| self.payload.check(&self.target))
            .is_err()
        {
            startup
                .stop_owned(process)
                .map_err(|error| self.error(ApplyStep::StopUnhealthy, error))?;
            return self.rollback(startup, ApplyStep::Ack, &mut replace);
        }
        Ok(self.finish(ApplyOutcome::Installed))
    }

    fn preflight(&self, now: OffsetDateTime) -> io::Result<()> {
        check_interval(self.published, self.expires, now).map_err(invalid_data)?;
        checked_directory(&self.stage.dir)?;
        self.original.check(&self.target)?;
        self.original.check(&self.stage.dir.join(ORIGINAL))?;
        self.payload.check(&self.stage.dir.join(PAYLOAD))?;
        for name in [PREVIOUS, RESTORE] {
            match fs::symlink_metadata(self.stage.dir.join(name)) {
                Err(error) if error.kind() == io::ErrorKind::NotFound => {}
                Err(error) => return Err(error),
                Ok(_) => return Err(invalid_data("unexpected files in update workspace")),
            }
        }
        Ok(())
    }

    fn rollback(
        mut self,
        startup: &mut impl UpdateStartup,
        failed_at: ApplyStep,
        replace: &mut impl FnMut(&Path, &Path, Option<&Path>) -> io::Result<()>,
    ) -> Result<ApplyReport, ApplyError> {
        self.restore(replace)
            .map_err(|error| self.error(ApplyStep::Restore, error))?;
        let mut process = startup
            .launch(&self.target, StartupAttempt::Restored)
            .map_err(|error| self.error(ApplyStep::RestoreLaunch, error))?;
        if let Err(error) = startup
            .wait_ack(&mut process)
            .and_then(|()| self.original.check(&self.target))
        {
            startup
                .stop_owned(process)
                .map_err(|error| self.error(ApplyStep::StopUnhealthy, error))?;
            return Err(self.error(ApplyStep::RestoreAck, error));
        }
        Ok(self.finish(ApplyOutcome::RolledBack { failed_at }))
    }

    fn restore(
        &self,
        replace: &mut impl FnMut(&Path, &Path, Option<&Path>) -> io::Result<()>,
    ) -> io::Result<()> {
        checked_directory(&self.stage.dir)?;
        let previous = self.stage.dir.join(PREVIOUS);
        let restore = if self.original.check(&previous).is_ok() {
            previous
        } else {
            let restore = self.stage.dir.join(RESTORE);
            copy_verified(&self.stage.dir.join(ORIGINAL), &restore, self.original)?;
            restore
        };
        match fs::symlink_metadata(&self.target) {
            Ok(info) => {
                ordinary(&info, false)?;
                replace(&self.target, &restore, None)?;
            }
            Err(error) if error.kind() == io::ErrorKind::NotFound => {
                fs::rename(&restore, &self.target)?
            }
            Err(error) => return Err(error),
        }
        self.original.check(&self.target)
    }

    fn finish(&mut self, outcome: ApplyOutcome) -> ApplyReport {
        ApplyReport {
            outcome,
            cleanup_error: self.stage.cleanup().err(),
        }
    }

    fn error(&self, step: ApplyStep, source: io::Error) -> ApplyError {
        ApplyError {
            step,
            source,
            recovery_workspace: self.stage.preserve.then(|| self.stage.dir.clone()),
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
struct FileState {
    size: u64,
    digest: [u8; 32],
}

impl FileState {
    fn check(&self, path: &Path) -> io::Result<()> {
        if measure(path)? != *self {
            return Err(invalid_data("update file did not match its verified bytes"));
        }
        Ok(())
    }
}

fn measure(path: &Path) -> io::Result<FileState> {
    let mut source = open_file(path)?.take(MAX_ASSET_BYTES + 1);
    let mut digest = Sha256::new();
    let mut buffer = [0; 64 * 1024];
    let mut size = 0;
    loop {
        let bytes = match source.read(&mut buffer) {
            Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
            other => other?,
        };
        if bytes == 0 {
            break;
        }
        size += bytes as u64;
        digest.update(&buffer[..bytes]);
    }
    if !(1..=MAX_ASSET_BYTES).contains(&size) {
        return Err(invalid_data("invalid update file size"));
    }
    Ok(FileState {
        size,
        digest: digest.finalize().into(),
    })
}

fn copy_verified(source: &Path, destination: &Path, expected: FileState) -> io::Result<()> {
    write_new(destination, open_file(source)?, expected.size)?;
    expected.check(destination)
}

fn write_new(path: &Path, source: impl Read, expected_size: u64) -> io::Result<()> {
    let mut file = OpenOptions::new().write(true).create_new(true).open(path)?;
    if io::copy(&mut source.take(expected_size + 1), &mut file)? != expected_size {
        return Err(invalid_data("update file size did not match"));
    }
    file.sync_all()
}

fn open_file(path: &Path) -> io::Result<File> {
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT)
        .open(path)?;
    ordinary(&file.metadata()?, false)?;
    Ok(file)
}

fn executable_parent(target: &Path) -> io::Result<PathBuf> {
    if !local_path(target)
        || target
            .components()
            .any(|part| matches!(part, Component::ParentDir))
        || !target
            .extension()
            .is_some_and(|ext| ext.eq_ignore_ascii_case("exe"))
        || !target
            .file_name()
            .and_then(|name| name.to_str())
            .is_some_and(|name| !name.contains([':', '\0']))
    {
        return Err(invalid_data(
            "expected an ordinary local Windows executable",
        ));
    }
    let parent = target
        .parent()
        .ok_or_else(|| invalid_data("missing executable directory"))?;
    checked_directory(parent)?;
    ordinary(&fs::symlink_metadata(target)?, false)?;
    let canonical = parent.canonicalize()?;
    if !local_path(&canonical) {
        return Err(invalid_data("update directories must be on a local drive"));
    }
    checked_directory(&canonical)?;
    Ok(canonical)
}

fn local_path(path: &Path) -> bool {
    path.is_absolute()
        && matches!(path.components().next(), Some(Component::Prefix(prefix))
            if matches!(prefix.kind(), Prefix::Disk(_) | Prefix::VerbatimDisk(_)))
}

fn checked_directory(path: &Path) -> io::Result<()> {
    for ancestor in path.ancestors().collect::<Vec<_>>().into_iter().rev() {
        ordinary(&fs::symlink_metadata(ancestor)?, true)?;
    }
    Ok(())
}

fn ordinary(info: &Metadata, directory: bool) -> io::Result<()> {
    let proper_type = if directory {
        info.is_dir()
    } else {
        info.is_file()
    };
    if !proper_type || info.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0 {
        return Err(invalid_data(
            "update paths must be ordinary files and directories",
        ));
    }
    Ok(())
}

struct Workspace {
    dir: PathBuf,
    lock: Option<File>,
    created: bool,
    preserve: bool,
}

impl Workspace {
    fn new(parent: &Path) -> io::Result<Self> {
        let mut nonce = [0; 16];
        SystemRandom::new()
            .fill(&mut nonce)
            .map_err(|_| io::Error::other("could not generate update workspace name"))?;
        let suffix: String = nonce.iter().map(|value| format!("{value:02x}")).collect();
        let dir = parent.join(format!(".tgproxy-update-{suffix}"));
        let lock_path = parent.join(LOCK);
        let mut handle = OpenOptions::new()
            .write(true)
            .create_new(true)
            .share_mode(0)
            .open(&lock_path)?;
        if let Err(error) = handle
            .write_all(suffix.as_bytes())
            .and_then(|()| handle.sync_all())
        {
            drop(handle);
            let _ = fs::remove_file(lock_path);
            return Err(error);
        }
        let mut workspace = Self {
            dir,
            lock: Some(handle),
            created: false,
            preserve: false,
        };
        fs::create_dir(&workspace.dir)?;
        workspace.created = true;
        Ok(workspace)
    }

    fn cleanup(&mut self) -> io::Result<()> {
        if self.created {
            checked_directory(&self.dir)?;
            for name in [PAYLOAD, ORIGINAL, PREVIOUS, RESTORE]
                .into_iter()
                .chain(LEGACY_FILES.iter().copied())
            {
                let path = self.dir.join(name);
                match fs::symlink_metadata(&path) {
                    Ok(info) => {
                        ordinary(&info, false)?;
                        fs::remove_file(path)?;
                    }
                    Err(error) if error.kind() == io::ErrorKind::NotFound => {}
                    Err(error) => return Err(error),
                }
            }
            fs::remove_dir(&self.dir)?;
            self.created = false;
        }
        if let Some(lock) = self.lock.take() {
            drop(lock);
            let lock = self.dir.parent().unwrap().join(LOCK);
            ordinary(&fs::symlink_metadata(&lock)?, false)?;
            let expected = self
                .dir
                .file_name()
                .and_then(|name| name.to_str())
                .and_then(|name| name.strip_prefix(".tgproxy-update-"))
                .unwrap();
            let mut actual = Vec::new();
            open_file(&lock)?.take(33).read_to_end(&mut actual)?;
            if actual != expected.as_bytes() {
                return Err(invalid_data("update lock is no longer owned"));
            }
            fs::remove_file(lock)?;
        }
        Ok(())
    }
}

impl Drop for Workspace {
    fn drop(&mut self) {
        if !self.preserve {
            let _ = self.cleanup();
        }
    }
}

fn invalid_data(error: impl Into<Box<dyn std::error::Error + Send + Sync>>) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, error)
}

#[allow(unsafe_code)]
mod windows_rename {
    use std::{
        fs, io,
        os::windows::ffi::OsStrExt,
        path::Path,
        ptr::{null, null_mut},
        thread,
        time::{Duration, Instant},
    };

    use windows_sys::Win32::Storage::FileSystem::ReplaceFileW;

    pub(super) fn replace_with_retry(
        target: &Path,
        replacement: &Path,
        previous: Option<&Path>,
    ) -> io::Result<()> {
        let deadline = Instant::now() + Duration::from_secs(10);
        loop {
            match replace(target, replacement, previous) {
                Err(error)
                    if matches!(error.raw_os_error(), Some(5 | 32 | 33))
                        && Instant::now() < deadline
                        && fs::symlink_metadata(target)
                            .is_ok_and(|info| super::ordinary(&info, false).is_ok())
                        && fs::symlink_metadata(replacement)
                            .is_ok_and(|info| super::ordinary(&info, false).is_ok())
                        && previous.is_none_or(|path| {
                            fs::symlink_metadata(path)
                                .is_err_and(|e| e.kind() == io::ErrorKind::NotFound)
                        }) =>
                {
                    thread::sleep(Duration::from_millis(100));
                }
                result => return result,
            }
        }
    }

    pub(super) fn replace(
        target: &Path,
        replacement: &Path,
        previous: Option<&Path>,
    ) -> io::Result<()> {
        let wide = |path: &Path| {
            path.as_os_str()
                .encode_wide()
                .chain([0])
                .collect::<Vec<_>>()
        };
        let target = wide(target);
        let replacement = wide(replacement);
        let previous = previous.map(wide);
        // SAFETY: all non-null arguments are live, nul-terminated WCHAR buffers.
        // Flags are zero so Windows preserves ACLs and reports preservation errors.
        if unsafe {
            ReplaceFileW(
                target.as_ptr(),
                replacement.as_ptr(),
                previous.as_ref().map_or(null(), |value| value.as_ptr()),
                0,
                null_mut(),
                null_mut(),
            )
        } == 0
        {
            return Err(io::Error::last_os_error());
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests;
