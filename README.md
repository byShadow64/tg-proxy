<div align="center">

<img src="ui/assets/byshadow64.png" width="96" height="96" alt="Логотип TG Proxy">

# TG Proxy

**Локальный MTProto-прокси для Telegram на Windows и Android.**

[Windows](docs/RU/README.windows.md) · [Android](android/README.md) · [Документация](docs/README.md) · [English](docs/EN/README.md)

</div>

## Быстрый старт

1. Откройте раздел **Releases** и выберите сборку для своей платформы. На Windows
   запустите EXE, на Android установите APK и нажмите **Запустить прокси**.
2. В Windows нажмите **Подключить Telegram**, на Android — **Открыть в Telegram**.
   Подтвердите подключение в Telegram.
3. Оставьте TG Proxy запущенным, пока Telegram использует прокси.

Прокси работает на том же устройстве, что и Telegram. Адрес `127.0.0.1` относится
к этому компьютеру или телефону. После смены порта откройте новую ссылку.
Перед выходом из TG Proxy отключите его прокси в Telegram.

## Платформы

- **Windows 10/11 x64.** Панель в трее с графиками скорости, журнал, автозапуск
  и портативный режим.
  Доступ к локальному прокси можно ограничить выбранным `Telegram.exe`.
- **Android 8.0+ · dev.** Графики скорости, переключение вкладок нажатием или
  смахиванием, работа в фоне, остановка из уведомления, журнал и справка.
  [Руководство и скриншоты](android/README.md#интерфейс).
- **Linux и macOS.** Запуск из исходников с панелью в трее или из консоли.
  [Linux](docs/RU/README.linux.md) · [macOS](docs/RU/README.macos.md).

В обоих клиентах есть русский и английский языки, светлая и тёмная темы.

## Маршруты и Helper

TG Proxy принимает MTProto-подключение от Telegram и подбирает маршрут до его
серверов, в том числе через WebSocket. Прокси настраивается в самом Telegram
и действует на это подключение.

Для обычного запуска VPS не нужен. Если нужен отдельный маршрут через свой
сервер, настройте [Helper](docs/RU/Helper.md). Подключение готового Helper по IP
доступно, если его владелец разрешил подключение зарегистрированным клиентам.

[Установка Helper через SSH](docs/SSH_SETUP.md)

## Разработка

[Сборка настольной версии](docs/RU/BuildFromSource.md) · [Сборка Android](android/BUILDING.md) ·
[Как внести вклад](docs/CONTRIBUTING.md)

[История настольной версии](CHANGELOG.md) · [История Android](android/CHANGELOG.md)

## Авторы и лицензия

Проект поддерживает [byShadow64](https://github.com/byShadow64).
Основа — [Flowseal/tg-ws-proxy](https://github.com/Flowseal/tg-ws-proxy).
При работе над Android изучался [amurcanov/tg-ws-proxy-android](https://github.com/amurcanov/tg-ws-proxy-android).
Лицензия [MIT](LICENSE).
