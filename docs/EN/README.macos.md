# TG Proxy for macOS

Run TG Proxy on macOS from source using the original Flowseal menu bar
entry point or the console proxy.

Use a Python build with Tk support. CustomTkinter and PyObjC are installed from the project metadata.

```bash
git clone https://github.com/byShadow64/tg-proxy.git
cd tg-proxy
python3 -m venv .venv
.venv/bin/pip install -e .
.venv/bin/tg-ws-proxy-tray-macos
```

Use `.venv/bin/tg-ws-proxy` for the console proxy. Select **Open in Telegram**
in the menu bar, or use **Copy link** to copy the running proxy address and
secret. For manual setup, add an MTProto proxy in Telegram Desktop at
`127.0.0.1:1443` by default and enter the secret from settings.
See [building from source](BuildFromSource.md).
