#![cfg_attr(windows, windows_subsystem = "windows")]

#[cfg(windows)]
fn main() -> std::process::ExitCode {
    use std::io::{self, Read};
    use std::path::PathBuf;
    use std::process::ExitCode;

    use serde::Deserialize;
    use tgproxy_update::{StagedOutcome, install_staged_update};

    #[derive(Deserialize)]
    #[serde(deny_unknown_fields)]
    struct Request {
        plan: PathBuf,
        token: String,
    }

    fn run() -> Option<StagedOutcome> {
        const LIMIT: u64 = 256 * 1024;
        if std::env::args_os().count() != 1 {
            return None;
        }
        let mut bytes = Vec::new();
        io::stdin().take(LIMIT + 1).read_to_end(&mut bytes).ok()?;
        if bytes.len() as u64 > LIMIT {
            return None;
        }
        let request: Request = serde_json::from_slice(&bytes).ok()?;
        // These are the same checked-in trust anchors and version compiled into the GUI.
        let anchors = include_str!("../../../../../proxy/update_channel.py")
            .lines()
            .filter_map(|line| {
                let pair = line.trim().strip_prefix('"')?.strip_suffix("\",")?;
                pair.split_once("\": \"")
            })
            .collect::<Vec<_>>();
        let version = include_str!("../../../../../proxy/__init__.py")
            .lines()
            .find_map(|line| line.strip_prefix("__version__ = \"")?.strip_suffix('"'))?;
        if anchors.is_empty() {
            return None;
        }
        install_staged_update(&request.plan, &request.token, &anchors, version).ok()
    }

    ExitCode::from(match run() {
        Some(StagedOutcome::Installed) => 0,
        Some(StagedOutcome::RolledBack) => 1,
        None => 2,
        Some(StagedOutcome::RecoveryRequired) => 3,
    })
}

#[cfg(not(windows))]
fn main() -> std::process::ExitCode {
    std::process::ExitCode::FAILURE
}
