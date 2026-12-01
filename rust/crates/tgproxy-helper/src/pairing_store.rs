use std::{
    fs::{self, Metadata},
    io,
    path::{Component, Path, PathBuf},
    time::Duration,
};

use rusqlite::{Connection, OpenFlags, OptionalExtension, TransactionBehavior, params};
use zeroize::Zeroizing;

use crate::{PairingRequest, PrivateToken};

const BUSY_TIMEOUT: Duration = Duration::from_secs(1);
const MAX_ATTEMPTS: i64 = 5;

/// Read and redeem the current Helper's SQLite owner codes. Code issuance
/// and database creation remain the responsibility of the existing admin CLI.
pub struct PairingStore {
    path: PathBuf,
}

impl PairingStore {
    /// Validate existing private files and the Python-compatible schema.
    pub fn open(path: impl AsRef<Path>) -> io::Result<Self> {
        let path = std::path::absolute(path)?;
        if path.file_name().is_none()
            || path
                .components()
                .any(|part| matches!(part, Component::ParentDir))
        {
            return Err(unsafe_path());
        }
        let store = Self { path };
        let conn = store.connect()?;
        conn.prepare("SELECT id, key, expires, attempts, used FROM codes LIMIT 0")
            .map_err(sqlite_error)?;
        Ok(store)
    }

    fn connect(&self) -> io::Result<Connection> {
        validate_private_files(&self.path)?;
        let conn = Connection::open_with_flags(
            &self.path,
            OpenFlags::SQLITE_OPEN_READ_WRITE
                | OpenFlags::SQLITE_OPEN_NO_MUTEX
                | OpenFlags::SQLITE_OPEN_NOFOLLOW,
        )
        .map_err(sqlite_error)?;
        conn.busy_timeout(BUSY_TIMEOUT).map_err(sqlite_error)?;
        conn.pragma_update(None, "trusted_schema", false)
            .map_err(sqlite_error)?;
        Ok(conn)
    }

    /// Return a response only after the single-use state is committed, so a
    /// disconnected client or a racing legacy process cannot recover the code.
    pub(crate) fn redeem(
        &self,
        request: &PairingRequest,
        certificate: &[u8; 32],
        token: &PrivateToken,
        port: u16,
        now: f64,
    ) -> io::Result<Option<Zeroizing<Vec<u8>>>> {
        let token = token.pairing_payload()?;
        if port == 0 || !now.is_finite() || now < 0.0 {
            return Err(io::Error::from(io::ErrorKind::InvalidInput));
        }
        let mut connection = self.connect()?;
        let transaction = connection
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(sqlite_error)?;
        let code = transaction
            .query_row(
                "SELECT key, expires, attempts, used FROM codes WHERE id = ?1",
                params![request.identifier()],
                |row| {
                    Ok(StoredCode {
                        key: Zeroizing::new(row.get(0)?),
                        expires: row.get(1)?,
                        attempts: row.get(2)?,
                        used: row.get(3)?,
                    })
                },
            )
            .optional()
            .map_err(sqlite_error)?;
        let Some(code) = code else {
            return Ok(None);
        };
        if !code.expires.is_finite()
            || code.expires <= now
            || !(0..MAX_ATTEMPTS).contains(&code.attempts)
            || code.used != 0
        {
            return Ok(None);
        }
        let key = code
            .key
            .as_slice()
            .try_into()
            .map_err(|_| invalid_store())?;
        if !request.verify(key, certificate) {
            transaction
                .execute(
                    "UPDATE codes SET attempts = attempts + 1 WHERE id = ?1",
                    params![request.identifier()],
                )
                .map_err(sqlite_error)?;
            transaction.commit().map_err(sqlite_error)?;
            return Ok(None);
        }
        let response = request
            .build_reply(key, certificate, port, token)
            .map_err(|_| io::Error::other("Helper pairing response unavailable"))?;
        if transaction
            .execute(
                "UPDATE codes SET used = 1 WHERE id = ?1 AND used = 0",
                params![request.identifier()],
            )
            .map_err(sqlite_error)?
            != 1
        {
            return Err(invalid_store());
        }
        transaction.commit().map_err(sqlite_error)?;
        Ok(Some(response))
    }
}

struct StoredCode {
    key: Zeroizing<Vec<u8>>,
    expires: f64,
    attempts: i64,
    used: i64,
}

fn validate_private_files(path: &Path) -> io::Result<()> {
    let parent = path.parent().ok_or_else(unsafe_path)?;
    validate_directories(parent)?;
    require_private(&fs::symlink_metadata(parent)?, true)?;
    require_private(&fs::symlink_metadata(path)?, false)?;
    for suffix in ["-wal", "-shm", "-journal"] {
        let mut sidecar = path.as_os_str().to_owned();
        sidecar.push(suffix);
        match fs::symlink_metadata(sidecar) {
            Ok(metadata) => require_private(&metadata, false)?,
            Err(error) if error.kind() == io::ErrorKind::NotFound => {}
            Err(error) => return Err(error),
        }
    }
    Ok(())
}

pub(crate) fn validate_directories(parent: &Path) -> io::Result<()> {
    for ancestor in parent.ancestors() {
        let metadata = fs::symlink_metadata(ancestor)?;
        if !metadata.is_dir() || metadata.file_type().is_symlink() {
            return Err(unsafe_path());
        }
    }
    Ok(())
}

pub(crate) fn require_private(metadata: &Metadata, directory: bool) -> io::Result<()> {
    if metadata.file_type().is_symlink()
        || directory && !metadata.is_dir()
        || !directory && !metadata.is_file()
    {
        return Err(unsafe_path());
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if metadata.uid() != rustix::process::geteuid().as_raw()
            || metadata.mode() & 0o7777 != if directory { 0o700 } else { 0o600 }
            || !directory && metadata.nlink() != 1
        {
            return Err(unsafe_path());
        }
    }
    Ok(())
}

fn unsafe_path() -> io::Error {
    io::Error::new(
        io::ErrorKind::PermissionDenied,
        "Unsafe Helper pairing store path",
    )
}

fn invalid_store() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, "Invalid Helper pairing store")
}

fn sqlite_error(_: rusqlite::Error) -> io::Error {
    io::Error::other("Helper pairing store unavailable")
}

#[cfg(test)]
mod tests {
    use std::{sync::Barrier, thread};

    use data_encoding::HEXLOWER;
    use tempfile::TempDir;

    use crate::PairingCode;

    use super::*;

    const NOW: f64 = 1_800_000_000.0;
    const CERT: [u8; 32] = [9; 32];
    const TOKEN: &str = "local owner pairing test credential";

    fn setup(expires: f64) -> (TempDir, PathBuf, PairingCode, PairingRequest) {
        let workspace = tempfile::tempdir().unwrap();
        let path = workspace.path().join("pairing.sqlite3");
        let conn = Connection::open(&path).unwrap();
        conn.execute_batch(
            "CREATE TABLE codes (id TEXT PRIMARY KEY, key BLOB NOT NULL,
              expires REAL NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,
              used INTEGER NOT NULL DEFAULT 0);",
        )
        .unwrap();
        let fixture: serde_json::Value = serde_json::from_str(include_str!(
            "../../../../tests/fixtures/helper_pairing_v1.json"
        ))
        .unwrap();
        let code = PairingCode::parse(fixture["code"].as_str().unwrap()).unwrap();
        let key = HEXLOWER
            .decode(fixture["key_hex"].as_str().unwrap().as_bytes())
            .unwrap();
        conn.execute(
            "INSERT INTO codes(id,key,expires) VALUES (?,?,?)",
            params![code.identifier(), key, expires],
        )
        .unwrap();
        drop(conn);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(workspace.path(), fs::Permissions::from_mode(0o700)).unwrap();
            fs::set_permissions(&path, fs::Permissions::from_mode(0o600)).unwrap();
        }
        let request = PairingRequest::parse(&code.request(&[3; 32], &CERT).unwrap()).unwrap();
        (workspace, path, code, request)
    }

    #[test]
    fn paired_code_has_one_winner_with_separate_sqlite_connections() {
        let (_workspace, path, code, request) = setup(NOW + 1.0);
        let store = PairingStore::open(&path).unwrap();
        let token = PrivateToken::new(TOKEN).unwrap();
        let start = Barrier::new(8);
        let winners = thread::scope(|scope| {
            let workers: Vec<_> = (0..8)
                .map(|_| {
                    scope.spawn(|| {
                        start.wait();
                        store.redeem(&request, &CERT, &token, 8444, NOW).unwrap()
                    })
                })
                .collect();
            workers
                .into_iter()
                .filter_map(|worker| worker.join().unwrap())
                .collect::<Vec<_>>()
        });
        assert_eq!(winners.len(), 1);
        let response = code.verify_reply(&winners[0], &[3; 32], &CERT).unwrap();
        assert_eq!(response.advertised_port, 8444);
        assert_eq!(response.token.pairing_payload().unwrap(), TOKEN);
        let reopened = PairingStore::open(path).unwrap();
        assert!(
            reopened
                .redeem(&request, &CERT, &token, 8444, NOW)
                .unwrap()
                .is_none()
        );
    }

    #[test]
    fn expiration_and_failed_proof_attempts_persist_atomically() {
        let (_workspace, path, _code, request) = setup(NOW + 10.0);
        let token = PrivateToken::new(TOKEN).unwrap();
        let store = PairingStore::open(&path).unwrap();
        assert!(
            store
                .redeem(&request, &CERT, &token, 8444, NOW + 10.0)
                .unwrap()
                .is_none()
        );
        for _ in 0..MAX_ATTEMPTS {
            assert!(
                store
                    .redeem(&request, &[0; 32], &token, 8444, NOW)
                    .unwrap()
                    .is_none()
            );
        }
        let state = store
            .connect()
            .unwrap()
            .query_row("SELECT attempts, used FROM codes", [], |row| {
                Ok((row.get::<_, i64>(0)?, row.get::<_, i64>(1)?))
            })
            .unwrap();
        assert_eq!(state, (MAX_ATTEMPTS, 0));
        let reopened = PairingStore::open(path).unwrap();
        assert!(
            reopened
                .redeem(&request, &CERT, &token, 8444, NOW)
                .unwrap()
                .is_none()
        );
    }

    #[test]
    #[ignore = "set TGPROXY_TEST_PYTHON to the existing project interpreter"]
    fn existing_python_process_and_rust_redeem_same_database() {
        use std::{
            io::{BufRead, BufReader, Write},
            process::{Command, Stdio},
        };

        let python_path = std::env::var_os("TGPROXY_TEST_PYTHON").expect("TGPROXY_TEST_PYTHON");
        let project = Path::new(env!("CARGO_MANIFEST_DIR"))
            .ancestors()
            .nth(3)
            .unwrap();
        let python = |script: &str| {
            let mut command = Command::new(&python_path);
            command.current_dir(project).args(["-B", "-c", script]);
            command
        };
        let workspace = tempfile::tempdir().unwrap();
        let path = workspace.path().join("pairing.sqlite3");
        let issue = || {
            let result = python(
                "import sys; from helper_pairing import PairingStore; \
                sys.stdout.write(PairingStore(sys.argv[1]).issue(ttl=60, now=1800000000.0))",
            )
            .arg(&path)
            .output()
            .unwrap();
            assert!(result.status.success());
            Zeroizing::new(String::from_utf8(result.stdout).unwrap())
        };
        let credentials = issue();
        let code = PairingCode::parse(&credentials).unwrap();
        let nonce = [3; 32];
        let wire = code.request(&nonce, &CERT).unwrap();
        let request = PairingRequest::parse(&wire).unwrap();
        let store = PairingStore::open(&path).unwrap();
        let token = PrivateToken::new(TOKEN).unwrap();

        let mut other = python(
            "import sys; from helper_pairing import PairingStore; \
            store=PairingStore(sys.argv[1]); print('ready', file=sys.stderr, flush=True); \
            reply=store.redeem(sys.stdin.buffer.read(), bytes([9])*32, 'local owner pairing test credential', \
            8444, now=1800000000.0); sys.stdout.buffer.write(reply)",
        ).arg(&path).stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped()).spawn().unwrap();
        let mut stderr = BufReader::new(other.stderr.take().unwrap());
        let mut ready = String::new();
        stderr.read_line(&mut ready).unwrap();
        assert!(ready.trim_end() == "ready");
        let (race, output) = thread::scope(|scope| {
            let rust = scope.spawn(|| store.redeem(&request, &CERT, &token, 8444, NOW).unwrap());
            other.stdin.take().unwrap().write_all(&wire).unwrap();
            let output = other.wait_with_output().unwrap();
            (rust.join().unwrap(), output)
        });
        assert!(output.status.success());
        let python_won = output.stdout != b"PAIR_NO";
        assert_ne!(python_won, race.is_some());
        if python_won {
            assert!(code.verify_reply(&output.stdout, &nonce, &CERT).is_ok());
        }
        assert!(
            store
                .redeem(&request, &CERT, &token, 8444, NOW)
                .unwrap()
                .is_none()
        );

        // Independently check the Python client accepts a Rust-produced reply.
        let second_code = issue();
        let code = PairingCode::parse(&second_code).unwrap();
        let request = PairingRequest::parse(&code.request(&nonce, &CERT).unwrap()).unwrap();
        let response = store
            .redeem(&request, &CERT, &token, 8444, NOW)
            .unwrap()
            .unwrap();
        let mut verifier = python(
            "import sys; from helper_pairing import parse_code; from utils.helper_pairing import verify_response; \
            identifier,key=parse_code(sys.stdin.buffer.readline().rstrip(bytes([10])).decode('ascii')); \
            result=verify_response(sys.stdin.buffer.read(),identifier=identifier,key=key,nonce=bytes([3])*32, \
            certificate=bytes([9])*32, host='127.0.0.1', port=24444); \
            assert result.port==24444 and result.token=='local owner pairing test credential'",
        ).stdin(Stdio::piped()).stdout(Stdio::null()).stderr(Stdio::piped()).spawn().unwrap();
        let mut input = verifier.stdin.take().unwrap();
        input.write_all(second_code.as_bytes()).unwrap();
        input.write_all(b"\n").unwrap();
        input.write_all(&response).unwrap();
        drop(input);
        assert!(verifier.wait_with_output().unwrap().status.success());
    }

    #[cfg(unix)]
    #[test]
    fn rejects_public_permissions_symlinks_and_hardlinks() {
        use std::os::unix::fs::{PermissionsExt, symlink};

        let (workspace, path, _code, _request) = setup(NOW + 10.0);
        let denied = |candidate: &Path| {
            assert!(
                matches!(PairingStore::open(candidate), Err(error) if error.kind() == io::ErrorKind::PermissionDenied)
            );
        };
        fs::set_permissions(&path, fs::Permissions::from_mode(0o644)).unwrap();
        denied(&path);
        fs::set_permissions(&path, fs::Permissions::from_mode(0o600)).unwrap();
        fs::set_permissions(workspace.path(), fs::Permissions::from_mode(0o755)).unwrap();
        denied(&path);
        fs::set_permissions(workspace.path(), fs::Permissions::from_mode(0o700)).unwrap();

        let link = workspace.path().join("linked.db");
        symlink(&path, &link).unwrap();
        denied(&link);
        fs::remove_file(&link).unwrap();
        let sidecar = workspace.path().join("pairing.sqlite3-wal");
        symlink(workspace.path().join("missing"), &sidecar).unwrap();
        denied(&path);
        fs::remove_file(&sidecar).unwrap();
        fs::hard_link(&path, link).unwrap();
        denied(&path);
    }
}
