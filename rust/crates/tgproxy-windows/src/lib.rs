//! Windows-specific integration for the TG Proxy engine.

#![cfg(windows)]
#![deny(unsafe_op_in_unsafe_fn)]

use std::{io, path::Path};

use tgproxy_core::ProxyConfig;

mod admission;
mod lifecycle;
mod secure_storage;

pub use admission::ClientAdmission;
pub use lifecycle::WindowsProxy;
pub use secure_storage::{UnprotectedToken, protect_token, unprotect_token};

/// Apply the user's executable selection before starting the local Rust listener.
pub fn with_client_executable(config: ProxyConfig, executable: &Path) -> io::Result<ProxyConfig> {
    let admission = ClientAdmission::new(executable)?;
    Ok(config.with_client_policy(move |local, peer| admission.allows(local, peer)))
}
