[Русский](../../README.md) · **English** · [Documentation (RU)](../README.md)

<p align="center">
  <img src="../images/tg-proxy.svg" width="100%" alt="TG Proxy">
</p>

<p align="center">
  <a href="https://github.com/byShadow64/tg-proxy/actions/workflows/windows-ci.yml"><img alt="CI" src="https://github.com/byShadow64/tg-proxy/actions/workflows/windows-ci.yml/badge.svg?branch=main"></a>
  <a href="https://github.com/byShadow64/tg-proxy/actions/workflows/rust-ci.yml"><img alt="Rust" src="https://github.com/byShadow64/tg-proxy/actions/workflows/rust-ci.yml/badge.svg?branch=main"></a>
  <a href="#windows"><img alt="Windows 10 / 11 x64" src="https://img.shields.io/badge/Windows-10%20%2F%2011%20x64-096e77"></a>
  <a href="#android"><img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-08836b"></a>
  <a href="../../LICENSE"><img alt="MIT" src="https://img.shields.io/badge/License-MIT-47616c"></a>
</p>

<p align="center">
  <strong><a href="#quick-start">Quick start</a></strong>　·
  <a href="#windows">Windows</a>　·
  <a href="#android">Android</a>　·
  <a href="#helper">Helper</a>　·
  <a href="#troubleshooting">Troubleshooting</a>　·
  <a href="#building">Building</a>
</p>

**TG Proxy** is a local MTProto proxy for Telegram on Windows and Android. The app creates a connection link on your device. No separate server or manual key entry is required.

TG Proxy selects a route to Telegram’s servers, including WebSocket routes. The dashboard shows transfer speeds and session totals. Other apps keep their network settings.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="../images/windows-en-dark.png">
  <img src="../images/windows-en-light.png" width="100%" alt="The Windows dashboard with the Telegram connection button, upload and download graphs and connection test">
</picture>

[Windows changes](../../CHANGELOG.md) · [Android changes](../../android/CHANGELOG.md) · [Connection settings](TrayConfig.md)

## Quick start

Choose a build in **Releases**. Install TG Proxy on the same device as Telegram. To use it on both a computer and a phone, set up each device separately.

### Windows

1. On Windows 10 or 11 x64, run `TgWsProxy_windows.exe`. Open the dashboard from the system tray.
2. Select **Connect Telegram** and confirm the connection in Telegram.
3. Close the dashboard. The proxy keeps running in the tray.

You can start TG Proxy at login and restrict connections to a specific `Telegram.exe`. Portable mode is also available.

[Windows guide](README.windows.md) · [Linux](README.linux.md) · [macOS](README.macos.md)

### Android

1. On Android 8.0 or later, install the APK from a **TG Proxy Android** release. For everyday use, choose a version without the `-dev` suffix.
2. Open TG Proxy and tap **Start proxy**.
3. Tap **Open in Telegram**, choose your client and confirm the connection.

You can leave the app in the background. Expand the TG Proxy notification to reconnect or stop the proxy. The app includes a connection log and help with background operation.

[Android guide and screenshots (RU)](../../android/README.md#интерфейс)

## Helper

If Telegram keeps disconnecting on a particular network, you can add a route through your own VPS. Install Helper on the server or enter the IP address of an existing Helper. To connect by IP, the server owner must allow access for registered clients.

With a TLS Helper configured, you can enable automatic routing for new connections and enter the IP address of a backup Helper. This mode allows direct connections to Telegram and evaluates chat and media routes separately.

On Android, **Overview** shows **No connection through Helper** after repeated failures in Helper-only mode. Select **Open Routes** to review the settings. If direct connections are acceptable, turn off Helper or enable automatic routing and apply the changes. The Telegram proxy entry stays the same.

[Helper guide (RU)](../RU/Helper.md) · [SSH setup (RU)](../SSH_SETUP.md)

## Troubleshooting

<details>
<summary><strong>Why does Telegram show 127.0.0.1?</strong></summary>

This address points to your own device. The connection link contains a secret key. Keep it private. After changing the port or key, open a fresh link from TG Proxy.

</details>

<details>
<summary><strong>What if Telegram stays on “Connecting…”?</strong></summary>

Check that TG Proxy is running and open its current link. On Windows, run the connection check in the dashboard. On Android, tap **Reconnect** after switching networks. If the connection drops when the screen locks, open **Help → Running in the background**. Disable the proxy in Telegram before quitting TG Proxy.

</details>

<details>
<summary><strong>How do I update the app or change the theme and language?</strong></summary>

Both apps check for updates at startup. Windows can install updates automatically. Android downloads over unmetered Wi-Fi by default and may ask you to confirm installation. Settings include light and dark themes and a choice of English or Russian.

</details>

## Building

[Desktop](BuildFromSource.md) · [Android](../../android/BUILDING.md) · [Contributing](CONTRIBUTING.md)

## Credits and license

Maintained by [byShadow64](https://github.com/byShadow64). Based on [Flowseal/tg-ws-proxy](https://github.com/Flowseal/tg-ws-proxy). The Android client also draws on [amurcanov/tg-ws-proxy-android](https://github.com/amurcanov/tg-ws-proxy-android).

[MIT license](../../LICENSE).
