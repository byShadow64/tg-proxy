# Building from Source

Python 3.11+ is required. The prebuilt Windows EXE does not require a Python installation.
## Console Proxy

To run only the proxy without the system tray interface, basic installation is sufficient:

```bash
pip install -e .
tg-ws-proxy --show-connection-info
```

The last command displays the connection link in the current terminal. For
unattended use, set `--secret-file` and connect with the key from that file.

## Tray Application by OS

### Windows 10/11 x64

```bash
pip install -e .
tg-ws-proxy-tray-win
```

Building the Windows x64 executable requires Rustup and the MSVC C++ build tools.

```powershell
rustup toolchain install 1.100.1 --profile minimal --target x86_64-pc-windows-msvc
python -m pip install --only-binary=:all: --require-hashes -r packaging/python-build-backend.lock
python -m pip install --no-build-isolation --constraint packaging/python-build-constraints.txt ".[build]"
python -m PyInstaller packaging/windows.spec
python packaging/verify_windows_exe.py --exe dist/TgWsProxy.exe --engine both
```

The build embeds the Rust components in `dist/TgWsProxy.exe`. The verification
opens the dashboard and checks the local listener with two isolated profiles.

### macOS

Requires a Python build with Tk support. You can verify it with the command `python3 -m tkinter`.

```bash
pip install -e .
tg-ws-proxy-tray-macos
```

### Linux

```bash
pip install -e .
tg-ws-proxy-tray-linux
```

## Console Mode from Source

```bash
tg-ws-proxy [--port PORT] [--host HOST] [--dc-ip DC:IP ...] [-v]
```

**Arguments:**

| Argument | Default | Description |
|---|---|---|
| `--port` | `1443` | Proxy port |
| `--host` | `127.0.0.1` | Proxy host |
| `--secret-file` | random key | File containing 32 hex characters. On Linux and macOS, it must be owned and readable only by the user running the proxy |
| `--show-connection-info` | disabled | Show the secret and connection link in the current console. Use only in a private terminal |
| `--dc-ip` | `2:149.154.167.220`, `4:149.154.167.220` | Target IP for DC (can be specified multiple times) |
| `--no-cfproxy` | `false` | Disable [Cloudflare proxying](./CfProxy.md) attempts |
| `--no-h2` | `false` | Disable HTTP/2 media multiplexing through CF proxy |
| `--cfproxy-domain` | | Specify your own domain for Cloudflare proxying [Learn more](./CfProxy.md). Can be specified multiple times. |
| `--cfproxy-worker-domain` | | Cloudflare Worker domain [Learn more](./CfWorker.md). Can be specified multiple times. |
| `--no-secure` | `false` | Use 80 port for CF-proxy and CF-worker connections |
| `--fake-tls-domain` | | Enable Fake TLS masquerading (ee-secret) with specified SNI domain |
| `--proxy-protocol` | disabled | Accept HAProxy PROXY protocol v1 (for use behind nginx/haproxy with `proxy_protocol on`) |
| `--force-test-dc` | `false` | Route all traffic to Telegram test DCs [Learn more](./TestDc.md) |
| `--buf-kb` | `256` | Buffer size in KB |
| `--pool-size` | `4` | Number of ready WS connections per DC. `0` disables the direct DC→IP WS route |
| `--log-file` | disabled | Path to file for saving logs |
| `--log-max-mb` | `5` | Maximum log file size in MB (afterwards overwrites) |
| `--log-backups` | `1` | Number of rotated log files to keep (minimum 1) |
| `-v`, `--verbose` | disabled | Verbose logging (DEBUG) |

**Examples:**

```bash
# Standard startup
tg-ws-proxy --secret-file ./tg-proxy.secret

# Different port and additional DCs
tg-ws-proxy --port 9050 --dc-ip 1:149.154.175.205 --dc-ip 2:149.154.167.220

# With verbose logging, without direct connections to DCs
tg-ws-proxy -v --dc-ip

# Fake TLS masquerading (ee-secret)
tg-ws-proxy --fake-tls-domain example.com
```
