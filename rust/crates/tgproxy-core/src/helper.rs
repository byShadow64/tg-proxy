use std::io;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;

use ctr::cipher::StreamCipher;
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::time::timeout;
use tokio_rustls::rustls::{
    ClientConfig, DigitallySignedStruct, Error, SignatureScheme,
    client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier},
    crypto::{WebPkiSupportedAlgorithms, verify_tls12_signature, verify_tls13_signature},
    pki_types::{CertificateDer, ServerName, UnixTime},
};
use tokio_rustls::{TlsConnector, client::TlsStream};
use zeroize::Zeroizing;

use crate::obfuscated::{Cipher, INIT_LEN};
use crate::packets::Packets;
use crate::server::{COPY_BUFFER_SIZE, ProxyStats};

const AUTH_TIMEOUT: Duration = Duration::from_secs(15);
const FRAME_TIMEOUT: Duration = Duration::from_secs(120);
const CLOSE_TIMEOUT: Duration = Duration::from_secs(5);
const FRAME_LIMIT: usize = 16 * 1024 * 1024;
const TOKEN_LIMIT: usize = 512;

#[derive(Debug)]
struct CertificatePin {
    hash: [u8; 32],
    signatures: WebPkiSupportedAlgorithms,
}

impl ServerCertVerifier for CertificatePin {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _: &[CertificateDer<'_>],
        _: &ServerName<'_>,
        _: &[u8],
        _: UnixTime,
    ) -> Result<ServerCertVerified, Error> {
        let measured = Sha256::digest(end_entity.as_ref());
        if measured[..].ct_eq(&self.hash).into() {
            Ok(ServerCertVerified::assertion())
        } else {
            Err(Error::General(
                "Helper certificate fingerprint mismatch".into(),
            ))
        }
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        certificate: &CertificateDer<'_>,
        signature: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        verify_tls12_signature(message, certificate, signature, &self.signatures)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        certificate: &CertificateDer<'_>,
        signature: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        verify_tls13_signature(message, certificate, signature, &self.signatures)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.signatures.supported_schemes()
    }
}

pub(crate) struct HelperRoute {
    address: SocketAddr,
    connector: TlsConnector,
    token: Zeroizing<String>,
}

impl HelperRoute {
    pub(crate) fn new(
        address: SocketAddr,
        fingerprint: [u8; 32],
        token: String,
    ) -> io::Result<Self> {
        let token = Zeroizing::new(token);
        if address.port() == 0
            || address.ip().is_unspecified()
            || address.ip().is_multicast()
            || !(32..=TOKEN_LIMIT).contains(&token.len())
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid Helper configuration",
            ));
        }
        let provider = tokio_rustls::rustls::crypto::ring::default_provider();
        let verifier = CertificatePin {
            hash: fingerprint,
            signatures: provider.signature_verification_algorithms,
        };
        let mut config = ClientConfig::builder_with_provider(Arc::new(provider))
            .with_safe_default_protocol_versions()
            .expect("ring supports the default TLS versions")
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(verifier))
            .with_no_client_auth();
        config.enable_sni = false;
        // Verify the exact certificate again on every new Helper connection.
        config.resumption = tokio_rustls::rustls::client::Resumption::disabled();
        Ok(Self {
            address,
            connector: TlsConnector::from(Arc::new(config)),
            token,
        })
    }

    pub(crate) async fn open(
        &self,
        domain: &str,
        relay_init: &[u8; INIT_LEN],
    ) -> io::Result<TlsStream<TcpStream>> {
        timeout(AUTH_TIMEOUT, async {
            let socket = TcpStream::connect(self.address).await?;
            let address = ServerName::IpAddress(self.address.ip().into());
            let mut socket = self.connector.connect(address, socket).await?;
            write_frame(&mut socket, self.token.as_bytes()).await?;
            write_frame(&mut socket, domain.as_bytes()).await?;
            let size = socket.read_u32().await?;
            let mut ack = [0; 2];
            if size != ack.len() as u32
                || socket.read_exact(&mut ack).await.is_err()
                || &ack != b"OK"
            {
                return Err(io::Error::from(io::ErrorKind::PermissionDenied));
            }
            write_frame(&mut socket, relay_init).await?;
            Ok(socket)
        })
        .await
        .map_err(timed_out)?
    }
}

async fn write_frame<W: AsyncWrite + Unpin>(writer: &mut W, payload: &[u8]) -> io::Result<()> {
    if payload.len() > FRAME_LIMIT {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Helper frame too large",
        ));
    }
    timeout(FRAME_TIMEOUT, async {
        writer.write_u32(payload.len() as u32).await?;
        writer.write_all(payload).await?;
        writer.flush().await
    })
    .await
    .map_err(timed_out)?
}

async fn read_length<R: AsyncRead + Unpin>(reader: &mut R) -> io::Result<Option<usize>> {
    let mut prefix = [0; 4];
    if reader.read(&mut prefix[..1]).await? == 0 {
        return Ok(None);
    }
    timeout(FRAME_TIMEOUT, reader.read_exact(&mut prefix[1..]))
        .await
        .map_err(timed_out)??;
    let size = u32::from_be_bytes(prefix) as usize;
    if size > FRAME_LIMIT {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Helper frame too large",
        ));
    }
    Ok(Some(size))
}

pub(crate) async fn relay(
    client: &mut (impl AsyncRead + AsyncWrite + Unpin),
    socket: &mut TlsStream<TcpStream>,
    [
        mut client_read,
        mut relay_write,
        mut relay_read,
        mut client_write,
    ]: [Cipher; 4],
    mut packets: Packets,
    stats: &ProxyStats,
) -> io::Result<()> {
    let (mut client_source, mut client_destination) = tokio::io::split(client);
    let result = {
        let (mut from_helper, mut to_helper) = tokio::io::split(&mut *socket);
        let upload = async {
            let mut buffer = vec![0; COPY_BUFFER_SIZE];
            loop {
                let received = client_source.read(&mut buffer).await?;
                if received == 0 {
                    let mut tail = packets.take();
                    if !tail.is_empty() {
                        relay_write.apply_keystream(&mut tail);
                        write_frame(&mut to_helper, &tail).await?;
                        stats.add_upload(tail.len());
                    }
                    return Ok(());
                }
                let payload = &mut buffer[..received];
                client_read.apply_keystream(payload);
                for mut packet in packets.push(payload) {
                    relay_write.apply_keystream(&mut packet);
                    write_frame(&mut to_helper, &packet).await?;
                    stats.add_upload(packet.len());
                }
            }
        };
        let download = async {
            let mut buffer = vec![0; COPY_BUFFER_SIZE];
            while let Some(mut remaining) = read_length(&mut from_helper).await? {
                while remaining > 0 {
                    let limit = remaining.min(buffer.len());
                    let read = timeout(FRAME_TIMEOUT, from_helper.read(&mut buffer[..limit]))
                        .await
                        .map_err(timed_out)??;
                    if read == 0 {
                        return Err(io::Error::from(io::ErrorKind::UnexpectedEof));
                    }
                    remaining -= read;
                    let payload = &mut buffer[..read];
                    relay_read.apply_keystream(payload);
                    client_write.apply_keystream(payload);
                    client_destination.write_all(payload).await?;
                    client_destination.flush().await?;
                    stats.add_download(read);
                }
            }
            Ok(())
        };
        tokio::select! {
            result = upload => result,
            result = download => result,
        }
    };
    let _ = timeout(CLOSE_TIMEOUT, socket.shutdown()).await;
    result
}

fn timed_out(_: tokio::time::error::Elapsed) -> io::Error {
    io::Error::from(io::ErrorKind::TimedOut)
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio_rustls::{
        TlsAcceptor,
        rustls::{
            ServerConfig,
            pki_types::{PrivateKeyDer, PrivatePkcs8KeyDer},
        },
    };

    const TOKEN: &str = "0123456789abcdef0123456789abcdef";
    const LIMIT: Duration = Duration::from_secs(3);

    fn fixture_certificate() -> (TlsAcceptor, [u8; 32]) {
        let cert = rcgen::generate_simple_self_signed(vec!["localhost".to_owned()]).unwrap();
        let fingerprint = Sha256::digest(cert.cert.der()).into();
        let config = ServerConfig::builder_with_provider(Arc::new(
            tokio_rustls::rustls::crypto::ring::default_provider(),
        ))
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(
            vec![cert.cert.der().clone()],
            PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(cert.signing_key.serialize_der())),
        )
        .unwrap();
        (TlsAcceptor::from(Arc::new(config)), fingerprint)
    }

    async fn assert_frame(stream: &mut (impl AsyncRead + Unpin), expected: &[u8]) {
        assert_eq!(stream.read_u32().await.unwrap(), expected.len() as u32);
        let mut buffer = vec![0; expected.len()];
        stream.read_exact(&mut buffer).await.unwrap();
        assert_eq!(buffer, expected);
    }

    #[tokio::test]
    async fn authenticates_and_sends_relay_init_over_pinned_tls() {
        timeout(LIMIT, async {
            let (acceptor, fingerprint) = fixture_certificate();
            let tcp = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let address = tcp.local_addr().unwrap();
            let server = tokio::spawn(async move {
                let (socket, _) = tcp.accept().await.unwrap();
                let mut stream = acceptor.accept(socket).await.unwrap();
                assert_frame(&mut stream, TOKEN.as_bytes()).await;
                assert_frame(&mut stream, b"kws2.web.telegram.org").await;
                write_frame(&mut stream, b"OK").await.unwrap();
                assert_frame(&mut stream, &[0x5a; INIT_LEN]).await;
            });
            let helper = HelperRoute::new(address, fingerprint, TOKEN.to_owned()).unwrap();
            let socket = helper
                .open("kws2.web.telegram.org", &[0x5a; INIT_LEN])
                .await
                .unwrap();
            server.await.unwrap();
            drop(socket);
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn rejects_certificate_pin_before_sending_credentials() {
        timeout(LIMIT, async {
            let (acceptor, mut fingerprint) = fixture_certificate();
            fingerprint[0] ^= 0x80;
            let tcp = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let address = tcp.local_addr().unwrap();
            let server = tokio::spawn(async move {
                let (socket, _) = tcp.accept().await.unwrap();
                assert!(acceptor.accept(socket).await.is_err());
            });
            let helper = HelperRoute::new(address, fingerprint, TOKEN.to_owned()).unwrap();
            assert!(
                helper
                    .open("kws2.web.telegram.org", &[0x5a; INIT_LEN])
                    .await
                    .is_err()
            );
            server.await.unwrap();
        })
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn rejects_oversized_helper_frame_before_reading_any_payload() {
        let (mut output, mut input) = tokio::io::duplex(4);
        output.write_u32(FRAME_LIMIT as u32 + 1).await.unwrap();
        let error = read_length(&mut input).await.unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::InvalidData);
    }
}
