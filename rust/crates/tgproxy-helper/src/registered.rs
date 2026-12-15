use std::{
    fs::{self, File, Metadata},
    io::{self, Read},
    path::{Component, Path, PathBuf},
    sync::Arc,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use tokio::{sync::Semaphore, time::timeout};
use tokio_rustls::rustls::pki_types::{SubjectPublicKeyInfoDer, pem::PemObject};
use zeroize::Zeroizing;

use crate::{
    LeaseBinding, RegisteredLimits, RegistryError, RegistryKey,
    pairing_store::{require_private, validate_directories},
    quota::{RegisteredBudget, RegisteredConnection, quota_denied},
};

const KEY_LIMIT: u64 = 1024;
const ENVELOPE_LIMIT: u64 = 8192;
const AUTH_WORKERS: usize = 32;
const AUTH_TIMEOUT: Duration = Duration::from_secs(2);

#[derive(Debug)]
pub(crate) enum LeaseRejection {
    Denied,
    Busy,
    Expired,
}

impl From<io::Error> for LeaseRejection {
    fn from(_: io::Error) -> Self {
        Self::Denied
    }
}

/// Signed lease authorization using the existing registry agent's file.
/// The trusted signing key is read from the owner-provisioned PEM at startup.
pub struct RegisteredAccess {
    key: RegistryKey,
    config_path: PathBuf,
    budget: Arc<RegisteredBudget>,
    workers: Arc<Semaphore>,
}

impl RegisteredAccess {
    pub fn open(
        key_path: impl AsRef<Path>,
        config_path: impl AsRef<Path>,
        limits: RegisteredLimits,
    ) -> io::Result<Self> {
        let key_path = valid_path(key_path.as_ref())?;
        let key = protected_read(&key_path, KEY_LIMIT, require_key_file)?;
        let der = SubjectPublicKeyInfoDer::from_pem_slice(&key).map_err(|_| quota_denied())?;
        let key = RegistryKey::from_der(der.as_ref()).map_err(|_| quota_denied())?;
        Ok(Self {
            key,
            config_path: valid_path(config_path.as_ref())?,
            budget: RegisteredBudget::new(limits)?,
            workers: Arc::new(Semaphore::new(AUTH_WORKERS)),
        })
    }

    pub(crate) async fn admit(
        self: &Arc<Self>,
        token: Zeroizing<Vec<u8>>,
        fingerprint: [u8; 32],
        port: u16,
    ) -> Result<RegisteredConnection, LeaseRejection> {
        let worker = Arc::clone(&self.workers)
            .try_acquire_owned()
            .map_err(|_| LeaseRejection::Denied)?;
        let access = Arc::clone(self);
        let task = tokio::task::spawn_blocking(move || {
            let _worker = worker;
            access.authorize(&token, fingerprint, port)
        });
        timeout(AUTH_TIMEOUT, task)
            .await
            .map_err(|_| LeaseRejection::Denied)?
            .map_err(|_| LeaseRejection::Denied)?
    }

    fn authorize(
        &self,
        token: &[u8],
        fingerprint: [u8; 32],
        port: u16,
    ) -> Result<RegisteredConnection, LeaseRejection> {
        let parent = self.config_path.parent().ok_or_else(quota_denied)?;
        require_private(&fs::symlink_metadata(parent)?, true)?;
        let file = protected_read(&self.config_path, ENVELOPE_LIMIT, |metadata| {
            require_private(metadata, false)
        })?;
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_err(|_| LeaseRejection::Denied)?
            .as_secs();
        let config = self
            .key
            .verify_helper_config(&file, &fingerprint, port, now)
            .map_err(|_| LeaseRejection::Denied)?;
        if !config.enabled {
            return Err(LeaseRejection::Denied);
        }
        let token = std::str::from_utf8(token).map_err(|_| LeaseRejection::Denied)?;
        let binding = LeaseBinding {
            helper_id: config.helper_id,
            fingerprint,
            device_id: None,
        };
        let claims = self
            .key
            .verify_lease(token, &binding, now)
            .map_err(|error| match error {
                RegistryError::Expired => LeaseRejection::Expired,
                _ => LeaseRejection::Denied,
            })?;
        self.budget
            .acquire(claims.device_id, config.max_device_connections)
    }
}

pub(crate) fn valid_path(path: &Path) -> io::Result<PathBuf> {
    let path = std::path::absolute(path)?;
    if path.file_name().is_none()
        || path
            .components()
            .any(|part| matches!(part, Component::ParentDir))
    {
        return Err(quota_denied());
    }
    Ok(path)
}

pub(crate) fn protected_read(
    path: &Path,
    limit: u64,
    verify_file: impl Fn(&Metadata) -> io::Result<()>,
) -> io::Result<Vec<u8>> {
    let parent = path.parent().ok_or_else(quota_denied)?;
    validate_directories(parent)?;
    verify_file(&fs::symlink_metadata(path)?)?;
    let file = open_no_follow(path)?;
    let metadata = file.metadata()?;
    verify_file(&metadata)?;
    if metadata.len() > limit {
        return Err(quota_denied());
    }
    let mut contents = Vec::new();
    file.take(limit + 1).read_to_end(&mut contents)?;
    if contents.len() as u64 > limit {
        return Err(quota_denied());
    }
    Ok(contents)
}

#[cfg(unix)]
fn open_no_follow(path: &Path) -> io::Result<File> {
    use rustix::fs::{Mode, OFlags, open};

    Ok(open(
        path,
        OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::NONBLOCK | OFlags::CLOEXEC,
        Mode::empty(),
    )?
    .into())
}

#[cfg(windows)]
fn open_no_follow(path: &Path) -> io::Result<File> {
    use std::{fs::OpenOptions, os::windows::fs::OpenOptionsExt};

    const FILE_FLAG_OPEN_REPARSE_POINT: u32 = 0x0020_0000;
    OpenOptions::new()
        .read(true)
        .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT)
        .open(path)
}

#[cfg(not(any(unix, windows)))]
fn open_no_follow(path: &Path) -> io::Result<File> {
    File::open(path)
}

pub(crate) fn require_key_file(metadata: &Metadata) -> io::Result<()> {
    if !metadata.is_file() || metadata.file_type().is_symlink() {
        return Err(quota_denied());
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if metadata.nlink() != 1
            || metadata.mode() & 0o022 != 0
            || ![0, rustix::process::geteuid().as_raw()].contains(&metadata.uid())
        {
            return Err(quota_denied());
        }
    }
    Ok(())
}
