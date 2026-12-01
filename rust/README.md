# TG Proxy — Rust

Здесь находятся компоненты Rust-версии TG Proxy. Общий прокси-клиент реализует локальное MTProto-подключение, перенос байтов через TCP, опциональный защищённый WebSocket и соединение с Helper по закреплённому отпечатку сертификата. Порты и секреты для тестов изолированы от настроек установленных клиентов.

- `tgproxy-core` — сетевое ядро, ограничения соединений и сброс сеансов при смене сети.
- `tgproxy-windows` — проверка процесса, открывшего локальное TCP-соединение, и совместимое с Windows-клиентом хранение секретов через DPAPI.
- `tgproxy-android` — JNI-модуль для инструментального теста Android.
- `tgproxy-helper` — серверный TLS-релей с приватным токеном и проверка сообщений pairing и реестра.

## Проверки

Из каталога `rust` с Rust 1.100.1 и установленными Rustfmt и Clippy:

```sh
cargo fmt --all --check
cargo test --workspace --all-features --locked
cargo clippy --workspace --all-targets --all-features --locked -- -D warnings
```

Android JNI проверяется отдельным инструментальным APK. Сборка требует NDK r30, Rust-целей `aarch64-linux-android` и `x86_64-linux-android` и общего Android SDK для приложения и теста.

```powershell
android/scripts/build-rust-probe.ps1 -NdkRoot "<NDK>" -CargoPath "<cargo.exe>"
```

В тестовом APK задайте Gradle-свойство `tgproxy.rustProbeJniDir` с полученным каталогом JNI. Штатный APK использует Kotlin-ядро.

Релизное переключение требует проверки остальных маршрутов, настоящих обновлений и миграции профилей. Для нового Helper также нужна проверка авторизации регистраций, серверных квот, установки и отката службы.
