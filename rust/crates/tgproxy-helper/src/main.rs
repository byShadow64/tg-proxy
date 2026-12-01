use std::{
    env,
    ffi::OsString,
    io,
    net::{IpAddr, Ipv4Addr},
    path::PathBuf,
    process::ExitCode,
    sync::Arc,
    time::Duration,
};

use tgproxy_helper::{
    DEFAULT_RELAY_MEMORY_MIB, HelperListeners, HelperTlsAcceptor, ListenerKind, PairingStore,
    PrivateToken, RegisteredAccess, RegisteredLimits, TelegramUpstream,
};

const HELP: &str = "TG Proxy Helper (Rust)
Usage: tgproxy-helper --run --tls-cert FILE --tls-key FILE --token-file FILE
  --bind IP                 Bind address (repeatable, defaults to 127.0.0.1)
  --secure-port PORT        TLS v2 port (defaults to 8444)
  --allow-legacy            Enable the unauthenticated v1 listener explicitly
  --legacy-port PORT        v1 port (defaults to 8443 when enabled)
  --relay-memory-mib N      Shared relay frame budget (96–2048 MiB, default 512)
  --pairing-store FILE      Use an existing owner-code SQLite database
  --registry-config FILE    Read the current signed Helper configuration
  --registry-public-key FILE
                            Use the existing owner-provisioned registry key
  --registry-device-rate N  Registered bytes/s per device
  --registry-shared-rate N  Registered bytes/s for the whole Helper
  --registry-max-connections N
                            Registered session pool limit
";

struct Options {
    addresses: Vec<IpAddr>,
    secure_port: u16,
    legacy_port: Option<u16>,
    certificate: PathBuf,
    key: PathBuf,
    token: PathBuf,
    pairing: Option<PathBuf>,
    registry: Option<(PathBuf, PathBuf)>,
    limits: RegisteredLimits,
    relay_memory_mib: usize,
}

impl Options {
    fn parse(args: impl IntoIterator<Item = OsString>) -> io::Result<Option<Self>> {
        let mut args = args.into_iter();
        let mut run = false;
        let mut addresses = Vec::new();
        let mut secure_port = 8444;
        let mut legacy_port = 8443;
        let mut legacy = false;
        let mut certificate = None;
        let mut key = None;
        let mut token = None;
        let mut pairing = None;
        let mut config = None;
        let mut trust = None;
        let mut limits = RegisteredLimits::default();
        let mut relay_memory_mib = DEFAULT_RELAY_MEMORY_MIB;
        while let Some(flag) = args.next() {
            match flag.to_str() {
                Some("--help" | "-h") => return Ok(None),
                Some("--run") => run = true,
                Some("--allow-legacy") => legacy = true,
                Some("--bind") => addresses.push(parse_value(&mut args)?),
                Some("--secure-port") => secure_port = parse_value(&mut args)?,
                Some("--legacy-port") => legacy_port = parse_value(&mut args)?,
                Some("--relay-memory-mib") => relay_memory_mib = parse_value(&mut args)?,
                Some("--tls-cert") => certificate = Some(path_value(&mut args)?),
                Some("--tls-key") => key = Some(path_value(&mut args)?),
                Some("--token-file") => token = Some(path_value(&mut args)?),
                Some("--pairing-store") => pairing = Some(path_value(&mut args)?),
                Some("--registry-config") => config = Some(path_value(&mut args)?),
                Some("--registry-public-key") => trust = Some(path_value(&mut args)?),
                Some("--registry-device-rate") => {
                    limits.device_bytes_per_second = parse_value(&mut args)?
                }
                Some("--registry-shared-rate") => {
                    limits.shared_bytes_per_second = parse_value(&mut args)?
                }
                Some("--registry-max-connections") => limits.connections = parse_value(&mut args)?,
                _ => return Err(invalid_arguments()),
            }
        }
        if !run || secure_port == legacy_port && legacy || config.is_some() != trust.is_some() {
            return Err(invalid_arguments());
        }
        if addresses.is_empty() {
            addresses.push(Ipv4Addr::LOCALHOST.into());
        }
        Ok(Some(Self {
            addresses,
            secure_port,
            legacy_port: legacy.then_some(legacy_port),
            certificate: certificate.ok_or_else(invalid_arguments)?,
            key: key.ok_or_else(invalid_arguments)?,
            token: token.ok_or_else(invalid_arguments)?,
            pairing,
            registry: config.zip(trust),
            limits,
            relay_memory_mib,
        }))
    }

    async fn run(self) -> io::Result<()> {
        let mut tls = HelperTlsAcceptor::from_pem_files(self.certificate, self.key)?;
        let token = Arc::new(PrivateToken::from_file(self.token)?);
        if let Some(path) = self.pairing {
            tls = tls.with_pairing(PairingStore::open(path)?);
        }
        if let Some((config, trust)) = self.registry {
            tls = tls.with_registered_devices(RegisteredAccess::open(trust, config, self.limits)?);
        }
        let upstream = TelegramUpstream::with_platform_trust()?;
        let listeners = HelperListeners::bind(&self.addresses, self.secure_port, self.legacy_port)?
            .with_relay_memory_mib(self.relay_memory_mib)?;
        for (address, kind) in listeners.addresses()? {
            match kind {
                ListenerKind::TlsV2 => println!("TLS v2 listening on {address}"),
                ListenerKind::LegacyV1 => {
                    eprintln!("Unauthenticated legacy v1 listening on {address}")
                }
            }
        }
        listeners
            .serve(
                tls,
                token,
                move |route| {
                    let upstream = upstream.clone();
                    async move { upstream.connect(route).await }
                },
                wait_shutdown(),
            )
            .await
    }
}

fn parse_value<T: std::str::FromStr>(args: &mut impl Iterator<Item = OsString>) -> io::Result<T> {
    args.next()
        .and_then(|value| value.to_str()?.parse().ok())
        .ok_or_else(invalid_arguments)
}

fn path_value(args: &mut impl Iterator<Item = OsString>) -> io::Result<PathBuf> {
    let path = args.next().ok_or_else(invalid_arguments)?;
    if path.is_empty() {
        return Err(invalid_arguments());
    }
    Ok(PathBuf::from(path))
}

fn invalid_arguments() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidInput,
        "Invalid Helper options. Use --help.",
    )
}

#[cfg(unix)]
async fn wait_shutdown() -> io::Result<()> {
    use tokio::signal::unix::{SignalKind, signal};

    let mut terminate = signal(SignalKind::terminate())?;
    let mut hangup = signal(SignalKind::hangup())?;
    let interrupt = tokio::signal::ctrl_c();
    tokio::pin!(interrupt);
    loop {
        tokio::select! {
            result = &mut interrupt => return result,
            _ = terminate.recv() => return Ok(()),
            _ = hangup.recv() => {}
        }
    }
}

#[cfg(not(unix))]
async fn wait_shutdown() -> io::Result<()> {
    tokio::signal::ctrl_c().await
}

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(error) => {
            eprintln!("Helper could not run: {error}");
            ExitCode::FAILURE
        }
    }
}

fn run() -> io::Result<()> {
    let Some(options) = Options::parse(env::args_os().skip(1))? else {
        print!("{HELP}");
        return Ok(());
    };
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?;
    let result = runtime.block_on(options.run());
    runtime.shutdown_timeout(Duration::from_secs(3));
    result
}
