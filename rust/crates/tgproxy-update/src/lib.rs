//! Verification of the signed desktop update channel and its release content.

#![deny(unsafe_code, unsafe_op_in_unsafe_fn)]

#[cfg(windows)]
mod install;
mod manifest;
mod version;

use std::{fmt, io};

#[cfg(windows)]
pub use install::{
    ApplyError, ApplyOutcome, ApplyReport, ApplyStep, LegacyHandoff, PreparedUpdate,
    StartupAttempt, UpdateStartup,
};
#[cfg(all(windows, feature = "updater-cli"))]
pub use install::{StagedOutcome, install_staged_update};
pub use manifest::{
    MAX_ASSET_BYTES, MAX_MANIFEST_BYTES, VerifiedAsset, VerifiedManifest, verify_channel_manifest,
    verify_manifest,
};
pub use version::version_is_newer;

#[derive(Debug)]
pub enum VerifyError {
    ManifestSize,
    ManifestSchema,
    SigningKey,
    Signature,
    Version,
    Timestamp,
    ValidityWindow,
    Url,
    Origin,
    Asset,
    Candidate,
    FileSize,
    FileDigest,
    Io(io::Error),
}

impl fmt::Display for VerifyError {
    fn fmt(&self, out: &mut fmt::Formatter<'_>) -> fmt::Result {
        out.write_str(match self {
            Self::ManifestSize => "invalid update manifest size",
            Self::ManifestSchema => "invalid update manifest schema",
            Self::SigningKey => "untrusted update signing key",
            Self::Signature => "invalid update signature",
            Self::Version => "invalid update version",
            Self::Timestamp => "invalid update manifest timestamp",
            Self::ValidityWindow => "expired or future update manifest",
            Self::Url => "invalid update HTTPS URL",
            Self::Origin => "unexpected update origin",
            Self::Asset => "invalid or duplicate update asset",
            Self::Candidate => "release asset is not authorized by publisher metadata",
            Self::FileSize => "release file size does not match",
            Self::FileDigest => "release file SHA-256 does not match",
            Self::Io(_) => "could not read release file",
        })
    }
}

impl std::error::Error for VerifyError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Io(error) => Some(error),
            _ => None,
        }
    }
}
