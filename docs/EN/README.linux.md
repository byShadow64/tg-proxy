# TG Proxy for Linux

Run the Linux tray app and console proxy from source. An Ubuntu installer archive
is available for the separate Helper service on a VPS.

```bash
git clone https://github.com/byShadow64/tg-proxy.git
cd tg-proxy
python3 -m venv .venv
.venv/bin/pip install -e .
.venv/bin/tg-ws-proxy-tray-linux
```

The GUI needs Tk and AppIndicator/tray support. Use `.venv/bin/tg-ws-proxy` for the console proxy. Configure Telegram Desktop with MTProto at `127.0.0.1:1443` and the secret from settings.

See [source instructions](BuildFromSource.md) and the [Ubuntu helper guide](../RU/Helper.md). The helper is a separate TLS service on TCP/8444.
