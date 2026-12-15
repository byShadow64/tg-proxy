#[cfg(not(windows))]
fn main() -> std::process::ExitCode {
    std::process::ExitCode::FAILURE
}

#[cfg(windows)]
fn main() -> std::process::ExitCode {
    control::main()
}

#[cfg(windows)]
mod control {
    use std::io::{self, BufRead, Read, Write};
    use std::net::SocketAddr;
    use std::path::PathBuf;
    use std::process::ExitCode;

    use serde::{Deserialize, Deserializer, de::DeserializeOwned};
    use serde_json::{Value, json};
    use tgproxy_core::ProxyConfig;
    use tgproxy_windows::{WindowsProxy, with_client_executable};
    use zeroize::Zeroizing;

    const SCHEMA: u32 = 1;
    const MAX_LINE_BYTES: usize = 16 * 1024;

    #[derive(Deserialize)]
    #[serde(deny_unknown_fields)]
    struct Launch {
        schema: u32,
        bind: SocketAddr,
        #[serde(deserialize_with = "decode_secret")]
        secret: Zeroizing<[u8; 16]>,
        #[serde(default)]
        telegram_websocket: bool,
        #[serde(default)]
        worker_domains: Vec<String>,
        #[serde(default)]
        test_data_centers: bool,
        fake_tls_domain: Option<String>,
        client_executable: Option<PathBuf>,
    }

    #[derive(Deserialize)]
    #[serde(deny_unknown_fields)]
    struct Control {
        schema: u32,
        command: Operation,
    }

    #[derive(Deserialize)]
    #[serde(rename_all = "snake_case")]
    enum Operation {
        Stats,
        NetworkChanged,
        Stop,
    }

    pub fn main() -> ExitCode {
        let mut output = io::stdout().lock();
        // All input belongs on the private pipe. There is no argv configuration.
        if std::env::args_os().count() != 1 {
            let _ = emit(
                &mut output,
                json!({"schema":SCHEMA,"event":"error","code":"unexpected_arguments"}),
            );
            return ExitCode::FAILURE;
        }
        let result = run(&mut io::stdin().lock(), &mut output);
        if let Err(code) = result {
            let _ = emit(
                &mut output,
                json!({"schema":SCHEMA,"event":"error","code":code}),
            );
            return ExitCode::FAILURE;
        }
        ExitCode::SUCCESS
    }

    fn run(input: &mut impl BufRead, output: &mut impl Write) -> Result<(), &'static str> {
        let config: Launch = read_frame(input)
            .and_then(|frame| frame.ok_or(()))
            .map_err(|()| "invalid_configuration")?;
        let config = build(config).map_err(|()| "invalid_configuration")?;
        let worker = WindowsProxy::start(config).map_err(|error| {
            if error.kind() == io::ErrorKind::AddrInUse {
                "address_in_use"
            } else {
                "start_failed"
            }
        })?;
        let result = control(&worker, input, output);
        let stopped = worker.stop();
        result?;
        stopped.map_err(|_| "stop_failed")?;
        emit(output, json!({"schema":SCHEMA,"event":"stopped"})).map_err(|_| "output_failed")
    }

    fn control(
        worker: &WindowsProxy,
        input: &mut impl BufRead,
        output: &mut impl Write,
    ) -> Result<(), &'static str> {
        emit(
            output,
            json!({"schema":SCHEMA,"event":"ready","address":worker.local_addr().to_string()}),
        )
        .map_err(|_| "output_failed")?;
        loop {
            let Some(frame) = read_frame::<Control>(input).map_err(|()| "invalid_command")? else {
                return Ok(());
            };
            if frame.schema != SCHEMA {
                return Err("invalid_command");
            }
            let answer = match frame.command {
                Operation::Stop => return Ok(()),
                Operation::NetworkChanged => {
                    if !worker.network_changed() {
                        return Err("not_running");
                    }
                    json!({"schema":SCHEMA,"event":"network_changed"})
                }
                Operation::Stats => {
                    let stats = worker.snapshot();
                    json!({"schema":SCHEMA,"event":"stats","ready":worker.is_ready(),
                           "accepted":stats.accepted,"active":stats.active,"denied":stats.denied,
                           "invalid_handshakes":stats.invalid_handshakes,
                           "upstream_failures":stats.upstream_failures,
                           "bytes_up":stats.bytes_up,"bytes_down":stats.bytes_down,
                           "tcp_connections":stats.tcp_connections,
                           "websocket_connections":stats.websocket_connections,
                           "relay_connections":stats.relay_connections,
                           "worker_connections":stats.worker_connections,
                           "helper_connections":stats.helper_connections})
                }
            };
            emit(output, answer).map_err(|_| "output_failed")?;
        }
    }

    fn build(value: Launch) -> Result<ProxyConfig, ()> {
        if value.schema != SCHEMA {
            return Err(());
        }
        let mut config = ProxyConfig::telegram_direct(value.bind, *value.secret)
            .map_err(|_| ())?
            .with_test_data_centers(value.test_data_centers);
        if value.telegram_websocket {
            config = config.with_telegram_websocket();
        }
        if !value.worker_domains.is_empty() {
            config = config
                .with_worker_domains(&value.worker_domains)
                .map_err(|_| ())?;
        }
        if let Some(domain) = value.fake_tls_domain {
            config = config.with_fake_tls_domain(domain).map_err(|_| ())?;
        }
        if let Some(path) = value.client_executable {
            config = with_client_executable(config, &path).map_err(|_| ())?;
        }
        Ok(config)
    }

    fn decode_secret<'de, D: Deserializer<'de>>(input: D) -> Result<Zeroizing<[u8; 16]>, D::Error> {
        let wire = Zeroizing::new(String::deserialize(input)?);
        if wire.len() != 32 || !wire.bytes().all(|byte| byte.is_ascii_hexdigit()) {
            return Err(serde::de::Error::custom("invalid MTProto secret"));
        }
        let (pairs, _) = wire.as_bytes().as_chunks::<2>();
        let mut secret = Zeroizing::new([0; 16]);
        for (byte, hex) in secret.iter_mut().zip(pairs) {
            let high = (hex[0] as char).to_digit(16).unwrap();
            let low = (hex[1] as char).to_digit(16).unwrap();
            *byte = ((high << 4) | low) as u8;
        }
        Ok(secret)
    }

    fn read_frame<T: DeserializeOwned>(input: &mut impl BufRead) -> Result<Option<T>, ()> {
        let mut line = Zeroizing::new(Vec::new());
        let size = input
            .take(MAX_LINE_BYTES as u64 + 1)
            .read_until(b'\n', &mut line)
            .map_err(|_| ())?;
        if size == 0 {
            return Ok(None);
        }
        if size > MAX_LINE_BYTES
            || line.last() != Some(&b'\n')
            || line
                .iter()
                .copied()
                .find(|byte| !byte.is_ascii_whitespace())
                != Some(b'{')
        {
            return Err(());
        }
        serde_json::from_slice(&line).map(Some).map_err(|_| ())
    }

    fn emit(output: &mut impl Write, value: Value) -> io::Result<()> {
        serde_json::to_writer(&mut *output, &value)?;
        output.write_all(b"\n")?;
        output.flush()
    }
}
