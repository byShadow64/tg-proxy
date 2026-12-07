use std::{fs::Metadata, io, path::Path, sync::Arc, time::Duration};

use socket2::{SockRef, TcpKeepalive};
use tokio::net::TcpStream;
use tokio_rustls::{
    TlsConnector,
    client::TlsStream,
    rustls::{
        ClientConfig, RootCertStore,
        crypto::ring,
        pki_types::{CertificateDer, PrivateKeyDer, ServerName, pem::PemObject},
    },
};
use zeroize::Zeroizing;

use crate::{
    HelperTlsAcceptor, PrivateToken, Route,
    registered::{protected_read, require_key_file, valid_path},
};

const PEM_LIMIT: u64 = 64 * 1024;
const TOKEN_FILE_LIMIT: u64 = 4096;

impl HelperTlsAcceptor {
    /// Open an existing certificate and key. This does not provision or replace
    /// any file and accepts the legacy Helper's group-readable private mode.
    pub fn from_pem_files(
        certificate: impl AsRef<Path>,
        key: impl AsRef<Path>,
    ) -> io::Result<Self> {
        let certificate = valid_path(certificate.as_ref())?;
        let key = valid_path(key.as_ref())?;
        let pem = protected_read(&certificate, PEM_LIMIT, require_key_file)?;
        let chain = CertificateDer::pem_slice_iter(&pem)
            .collect::<Result<Vec<_>, _>>()
            .map_err(|_| invalid_credentials())?;
        let pem = Zeroizing::new(protected_read(&key, PEM_LIMIT, require_secret_file)?);
        let key = PrivateKeyDer::from_pem_slice(&pem).map_err(|_| invalid_credentials())?;
        Self::new(chain, key)
    }
}

impl PrivateToken {
    pub fn from_file(path: impl AsRef<Path>) -> io::Result<Self> {
        let path = valid_path(path.as_ref())?;
        let bytes = Zeroizing::new(protected_read(
            &path,
            TOKEN_FILE_LIMIT,
            require_secret_file,
        )?);
        let token = std::str::from_utf8(&bytes).map_err(|_| invalid_credentials())?;
        Self::new(token.trim())
    }
}

/// The real server connector accepts only a validated Helper route and uses
/// the operating system's trust with the exact expected DNS name on port 443.
#[derive(Clone)]
pub struct TelegramUpstream(TlsConnector);

impl TelegramUpstream {
    pub fn with_platform_trust() -> io::Result<Self> {
        let certificates = rustls_native_certs::load_native_certs();
        let mut roots = RootCertStore::empty();
        roots.add_parsable_certificates(certificates.certs);
        if roots.is_empty() {
            return Err(io::Error::other("Platform TLS trust unavailable"));
        }
        let client = ClientConfig::builder_with_provider(Arc::new(ring::default_provider()))
            .with_safe_default_protocol_versions()
            .map_err(|_| io::Error::other("Upstream TLS configuration unavailable"))?
            .with_root_certificates(roots)
            .with_no_client_auth();
        Ok(Self(Arc::new(client).into()))
    }

    pub async fn connect(&self, route: Route) -> io::Result<TlsStream<TcpStream>> {
        let name = ServerName::try_from(route.domain())
            .map_err(|_| io::Error::from(io::ErrorKind::InvalidInput))?;
        let socket = TcpStream::connect((route.domain(), 443)).await?;
        socket.set_nodelay(true)?;
        // Telegram can close API WebSocket connections after a client Ping.
        enable_upstream_tcp_keepalive(&socket);
        self.0.connect(name, socket).await
    }
}

fn enable_upstream_tcp_keepalive(socket: &TcpStream) {
    let keepalive = TcpKeepalive::new().with_time(Duration::from_secs(60));
    #[cfg(any(target_os = "linux", target_os = "macos", windows))]
    let keepalive = keepalive
        .with_interval(Duration::from_secs(10))
        .with_retries(3);
    let _ = SockRef::from(socket).set_tcp_keepalive(&keepalive);
}

fn require_secret_file(metadata: &Metadata) -> io::Result<()> {
    require_key_file(metadata)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if metadata.mode() & 0o037 != 0 {
            return Err(io::Error::new(
                io::ErrorKind::PermissionDenied,
                "Unsafe Helper private file",
            ));
        }
    }
    Ok(())
}

fn invalid_credentials() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, "Invalid Helper credentials")
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::TcpListener;

    #[tokio::test]
    async fn connected_upstream_socket_enables_tcp_keepalive() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let (client, peer) = tokio::join!(
            TcpStream::connect(listener.local_addr().unwrap()),
            listener.accept(),
        );
        let client = client.unwrap();
        let _peer = peer.unwrap();
        enable_upstream_tcp_keepalive(&client);
        let socket = SockRef::from(&client);
        assert!(socket.keepalive().unwrap());
        #[cfg(target_os = "linux")]
        {
            assert_eq!(
                socket.tcp_keepalive_time().unwrap(),
                Duration::from_secs(60)
            );
            assert_eq!(
                socket.tcp_keepalive_interval().unwrap(),
                Duration::from_secs(10),
            );
            assert_eq!(socket.tcp_keepalive_retries().unwrap(), 3);
        }
    }
}
