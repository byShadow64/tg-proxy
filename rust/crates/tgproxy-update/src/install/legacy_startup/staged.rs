use std::io::{self, Read};
use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, de::DeserializeOwned};
use time::OffsetDateTime;

use super::{
    Identity, LegacyStartup, RECORD_BYTES, StartupAttempt, UpdateStartup, checked_directory, hex,
    invalid_data, native, open_file,
};
use crate::install::{
    ApplyOutcome, EXE, FileState, LOCK, ORIGINAL, PAYLOAD, PreparedUpdate, Workspace,
    copy_verified, executable_parent, measure,
};
use crate::{MAX_MANIFEST_BYTES, verify_manifest, version_is_newer};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Plan {
    schema: u32,
    token: String,
    target: String,
    created: f64,
    old_digest: String,
    new_digest: String,
    size: u64,
    old_process: Identity,
    arguments: Vec<String>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Lock {
    token: String,
    stage: String,
    owner: Identity,
}

#[derive(Debug, Eq, PartialEq)]
pub enum StagedOutcome {
    Installed,
    RolledBack,
    RecoveryRequired,
}

/// Apply the existing Windows helper's private plan after independently checking the signed asset.
/// The frozen helper owns the stage and lock. It handles cleanup after this child exits.
pub fn install_staged_update(
    plan_path: &Path,
    token: &str,
    trusted_keys: &[(&str, &str)],
    installed_version: &str,
) -> io::Result<StagedOutcome> {
    let stage = plan_path.parent().ok_or_else(invalid_stage)?;
    let name = stage
        .file_name()
        .and_then(|name| name.to_str())
        .ok_or_else(invalid_stage)?;
    if plan_path.file_name().and_then(|name| name.to_str()) != Some("plan.json")
        || !name
            .strip_prefix(".tgproxy-update-")
            .is_some_and(|suffix| valid_hex(suffix, 32))
        || !valid_hex(token, 64)
    {
        return Err(invalid_stage());
    }
    checked_directory(stage)?;
    let plan: Plan = read_record(plan_path)?;
    let unix_now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(invalid_data)?
        .as_secs_f64();
    if plan.schema != 1
        || plan.token != token
        || (unix_now - plan.created).abs() > 3600.
        || !plan.target.to_ascii_lowercase().ends_with(".exe")
        || plan.target.contains(['/', '\\', ':', '\0'])
        || plan.target.trim_end_matches([' ', '.']) != plan.target
    {
        return Err(invalid_stage());
    }
    let parent = stage.parent().ok_or_else(invalid_stage)?;
    let target = parent.join(&plan.target);
    let parent = executable_parent(&target)?;
    let stage = stage.canonicalize()?;
    if stage.parent() != Some(parent.as_path()) {
        return Err(invalid_stage());
    }
    checked_directory(&stage)?;
    let target = parent.join(&plan.target);
    let lock: Lock = read_record(&parent.join(LOCK))?;
    if lock.token != token || lock.stage != name {
        return Err(invalid_stage());
    }
    let helper = native::Process::open(lock.owner.pid)?;
    if !helper.alive()?
        || (helper.identity.created - lock.owner.created).abs() >= 0.001
        || helper.image()? != stage.join("helper.exe")
    {
        return Err(invalid_stage());
    }
    let now = OffsetDateTime::now_utc();
    let raw = read_bounded(&stage.join("release.json"), MAX_MANIFEST_BYTES as u64)?;
    let manifest = verify_manifest(&raw, trusted_keys, now).map_err(invalid_data)?;
    if !version_is_newer(manifest.version(), installed_version).map_err(invalid_data)? {
        return Err(invalid_data("the signed update is not newer"));
    }
    let asset = manifest
        .assets()
        .iter()
        .find(|asset| asset.name() == EXE)
        .ok_or_else(|| invalid_data("the signed release has no Windows executable"))?;
    let payload = FileState {
        size: asset.size(),
        digest: *asset.sha256(),
    };
    if plan.size != payload.size || plan.new_digest != hex(&payload.digest) {
        return Err(invalid_data(
            "the signed release differs from the update plan",
        ));
    }
    payload.check(&stage.join(PAYLOAD))?;
    let original = measure(&target)?;
    if plan.old_digest != hex(&original.digest) {
        return Err(invalid_data(
            "the installed executable differs from the update plan",
        ));
    }
    copy_verified(&stage.join("helper.exe"), &stage.join(ORIGINAL), original)?;
    let update = PreparedUpdate {
        target,
        stage: Workspace {
            dir: stage.clone(),
            lock: None,
            created: false,
            preserve: false,
        },
        original,
        payload,
        published: manifest.published_at(),
        expires: manifest.expires_at(),
    };
    let handoff = update.capture_legacy_handoff(plan.old_process.pid, &plan.arguments)?;
    if (handoff.previous.identity.created - plan.old_process.created).abs() >= 0.001 {
        return Err(invalid_stage());
    }
    update.preflight(OffsetDateTime::now_utc())?;
    let mut startup = LegacyStartup {
        handoff,
        plan: stage.join("plan.json"),
        helper: helper.identity,
        token: token.to_owned(),
    };
    startup.state("ready", None, None)?;
    startup.handoff.wait_for_exit()?;
    if !matches!(helper.alive(), Ok(true)) {
        return Ok(StagedOutcome::RecoveryRequired);
    }
    if startup.state("replacing", None, None).is_err() {
        return Ok(restart_original(&mut startup, original));
    }
    match update.apply(&mut startup, OffsetDateTime::now_utc()) {
        Ok(report) => Ok(match report.outcome {
            ApplyOutcome::Installed => StagedOutcome::Installed,
            ApplyOutcome::RolledBack { .. } => StagedOutcome::RolledBack,
        }),
        Err(error) if error.recovery_workspace.is_some() => Ok(StagedOutcome::RecoveryRequired),
        Err(_) => Ok(restart_original(&mut startup, original)),
    }
}

fn restart_original(startup: &mut LegacyStartup, original: FileState) -> StagedOutcome {
    // The old application already exited. A clean replacement error still needs to reopen it.
    let target = startup.handoff.target.clone();
    if original.check(&target).is_err() {
        return StagedOutcome::RecoveryRequired;
    }
    let Ok(mut process) = startup.launch(&target, StartupAttempt::Restored) else {
        return StagedOutcome::RecoveryRequired;
    };
    if startup.wait_ack(&mut process).is_err() || original.check(&target).is_err() {
        let _ = startup.stop_owned(process);
        return StagedOutcome::RecoveryRequired;
    }
    StagedOutcome::RolledBack
}

fn valid_hex(value: &str, len: usize) -> bool {
    value.len() == len
        && value
            .bytes()
            .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
}

fn read_bounded(path: &Path, maximum: u64) -> io::Result<Vec<u8>> {
    let mut raw = Vec::new();
    open_file(path)?.take(maximum + 1).read_to_end(&mut raw)?;
    if raw.len() as u64 > maximum {
        return Err(invalid_stage());
    }
    Ok(raw)
}

fn read_record<T: DeserializeOwned>(path: &Path) -> io::Result<T> {
    serde_json::from_slice(&read_bounded(path, RECORD_BYTES)?).map_err(invalid_data)
}

fn invalid_stage() -> io::Error {
    invalid_data("invalid frozen update workspace")
}
