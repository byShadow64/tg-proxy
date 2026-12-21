**Русский** · [English](docs/EN/README.md) · [Документация](docs/README.md)

<p align="center">
  <img src="docs/images/tg-proxy.svg" width="100%" alt="TG Proxy">
</p>

<p align="center">
  <a href="https://github.com/byShadow64/tg-proxy/actions/workflows/windows-ci.yml"><img alt="CI" src="https://github.com/byShadow64/tg-proxy/actions/workflows/windows-ci.yml/badge.svg?branch=main"></a>
  <a href="https://github.com/byShadow64/tg-proxy/actions/workflows/rust-ci.yml"><img alt="Rust" src="https://github.com/byShadow64/tg-proxy/actions/workflows/rust-ci.yml/badge.svg?branch=main"></a>
  <a href="#windows"><img alt="Windows 10 / 11 x64" src="https://img.shields.io/badge/Windows-10%20%2F%2011%20x64-096e77"></a>
  <a href="#android"><img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-08836b"></a>
  <a href="LICENSE"><img alt="MIT" src="https://img.shields.io/badge/License-MIT-47616c"></a>
</p>

<p align="center">
  <strong><a href="#быстрый-старт">Быстрый старт</a></strong>　·
  <a href="#windows">Windows</a>　·
  <a href="#android">Android</a>　·
  <a href="#helper">Helper</a>　·
  <a href="#вопросы-и-ответы">Вопросы и ответы</a>　·
  <a href="#сборка">Сборка</a>
</p>

**TG Proxy** — локальный MTProto-прокси для Telegram на Windows и Android. Ссылка для подключения создаётся на устройстве. Для запуска не требуются собственный сервер и ручной ввод ключа.

Прокси выбирает маршрут до серверов Telegram, в том числе через WebSocket. В панели видно, сколько данных передано и с какой скоростью. Настройки сети остальных приложений не меняются.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/windows-ru-dark.png">
  <img src="docs/images/windows-ru-light.png" width="100%" alt="Панель TG Proxy в Windows с кнопкой подключения Telegram, графиками скорости и проверкой соединения">
</picture>

[Что нового в Windows](CHANGELOG.md) · [Что нового в Android](android/CHANGELOG.md) · [Настройки подключения](docs/RU/TrayConfig.md)

## Быстрый старт

Выберите сборку для своего устройства в разделе **Releases**. Установите TG Proxy там же, где пользуетесь Telegram. Если он нужен и на компьютере, и на телефоне, подключите каждое устройство отдельно.

### Windows

1. На Windows 10 или 11 x64 запустите `TgWsProxy_windows.exe`. Откройте панель через значок в трее.
2. Нажмите **Подключить Telegram** и подтвердите подключение в Telegram.
3. Закройте панель. Прокси останется работать в трее.

В настройках можно включить автозапуск или разрешить подключение только выбранному `Telegram.exe`. Доступен и портативный режим.

[Руководство для Windows](docs/RU/README.windows.md) · [Linux](docs/RU/README.linux.md) · [macOS](docs/RU/README.macos.md)

На Linux и macOS клиент запускается из исходников. Доступно подключение к зарегистрированному Helper по IP. Для хранения токена частного Helper нужен Windows DPAPI. Автоматическая установка обновлений доступна в собранном EXE для Windows.

### Android

1. На Android 8.0 и новее установите APK из выпуска **TG Proxy Android**. Для повседневного использования выбирайте версию без пометки `-dev`.
2. Откройте TG Proxy и нажмите **Запустить прокси**.
3. Нажмите **Открыть в Telegram**, выберите клиент и подтвердите подключение.

Приложение можно свернуть. Чтобы переподключить или остановить прокси, разверните уведомление TG Proxy. Журнал и подсказки по работе в фоне доступны в самом приложении.

[Руководство для Android и снимки экранов](android/README.md#интерфейс)

## Helper

Если Telegram часто теряет связь в конкретной сети, можно добавить маршрут через свой VPS. Установите на нём Helper или укажите IP уже настроенного сервера. Для подключения по IP владелец сервера должен разрешить доступ зарегистрированным клиентам.

В настройках Helper можно включить автовыбор маршрута и указать IP резервного сервера. В этом режиме разрешены и прямые соединения с Telegram. Для чатов и медиа прокси выбирает маршрут отдельно.

[Настройка Helper](docs/RU/Helper.md) · [Установка по SSH](docs/SSH_SETUP.md)

## Вопросы и ответы

<details>
<summary><strong>Почему в Telegram указан адрес 127.0.0.1?</strong></summary>

Это адрес самого устройства. Ссылка ведёт к запущенному на нём прокси и содержит секретный ключ. Не пересылайте её другим людям. После смены порта или ключа откройте новую ссылку из TG Proxy.

</details>

<details>
<summary><strong>Что делать, если Telegram пишет «Соединение…»?</strong></summary>

Убедитесь, что TG Proxy запущен, и откройте актуальную ссылку из приложения. В Windows нажмите **Проверить** в разделе **Проверка соединения**. На Android после смены сети выберите **Переподключить**. Если связь пропадает при блокировке экрана, откройте **Помощь → Работа в фоне**. Перед выходом из TG Proxy отключите прокси в Telegram.

</details>

<details>
<summary><strong>Как обновиться и где поменять тему или язык?</strong></summary>

Оба приложения проверяют обновления при запуске. Windows может установить обновление автоматически. На Android загрузка по умолчанию идёт по безлимитному Wi-Fi, система может запросить подтверждение установки.

Откройте **Оформление** на боковой панели Windows или нажмите на палитру в шапке Android. Выберите светлый, тёмный или системный режим и одну из четырёх палитр. Значок приложения можно менять независимо от палитры. На Windows меняются значки окон и трея. Язык интерфейса можно выбрать в настройках.

</details>

## Сборка

[Настольная версия](docs/RU/BuildFromSource.md) · [Android](android/BUILDING.md) · [Как внести вклад](docs/CONTRIBUTING.md)

## Авторы и лицензия

Проект поддерживает [byShadow64](https://github.com/byShadow64). Основа проекта — [Flowseal/tg-ws-proxy](https://github.com/Flowseal/tg-ws-proxy). При разработке Android-клиента изучался [amurcanov/tg-ws-proxy-android](https://github.com/amurcanov/tg-ws-proxy-android).

Лицензия [MIT](LICENSE).
