<div align="center">

<img src="../../ui/assets/byshadow64.png" width="96" height="96" alt="TG Proxy logo">

# TG Proxy

**A local MTProto proxy for Telegram on Windows and Android.**

[Windows](README.windows.md) · [Android (Russian)](../../android/README.md) · [Documentation (Russian)](../README.md) · [Русский](../../README.md)

</div>

## Quick start

1. Open **Releases** in this repository and choose your platform. Run the EXE on
   Windows. On Android, install the APK and tap **Start proxy**.
2. Select **Connect Telegram** on Windows or **Open in Telegram** on Android.
   Confirm the connection in Telegram.
3. Keep TG Proxy running while Telegram uses the proxy.

The proxy runs on the same device as Telegram. The address `127.0.0.1` refers
to that computer or phone. Open the new connection link after changing the port.
Disable the proxy in Telegram before exiting TG Proxy.

## Platforms

- **Windows 10/11 x64.** A tray dashboard with speed graphs, a connection log,
  startup at login and portable mode. You can restrict local proxy connections
  to a selected `Telegram.exe`.
- **Android 8.0+ · dev.** Speed graphs, tap and swipe navigation, background
  operation, a Stop action in the notification, a log and in-app help.
  [Guide and screenshots (Russian)](../../android/README.md#интерфейс).
- **Linux and macOS.** Tray and console operation from source.
  [Linux](README.linux.md) · [macOS](README.macos.md).

Both clients support Russian and English, light and dark themes.

## Routes and Helper

TG Proxy accepts a local MTProto connection from Telegram and finds a route
to its servers, including WebSocket routes. Configure the proxy in Telegram
to use it for that connection.

A VPS is optional. Run a Helper on your own server to add another route.
Connecting to an existing Helper by IP requires its owner to allow registered
clients to connect.

[Helper guide (Russian)](../RU/Helper.md) · [SSH setup (Russian)](../SSH_SETUP.md)

## Development

[Build the desktop app](BuildFromSource.md) · [Build Android](../../android/BUILDING.md) ·
[Contributing](CONTRIBUTING.md)

[Desktop changelog](../../CHANGELOG.md) · [Android changelog](../../android/CHANGELOG.md)

## Credits and license

Maintained by [byShadow64](https://github.com/byShadow64).
Based on [Flowseal/tg-ws-proxy](https://github.com/Flowseal/tg-ws-proxy).
Development of the Android client also took [amurcanov/tg-ws-proxy-android](https://github.com/amurcanov/tg-ws-proxy-android) as a reference.
[MIT license](../../LICENSE).
