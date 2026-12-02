# TG Proxy для macOS

TG Proxy на macOS запускается из исходников через оригинальный интерфейс
Flowseal в строке меню или через консоль.
Окна настроек и первого запуска используют общее стеклянное оформление
в светлой и тёмной темах.

## Запуск из исходников

Для интерфейса нужна сборка Python с поддержкой Tk. CustomTkinter и PyObjC устанавливаются из метаданных проекта.

```bash
git clone https://github.com/byShadow64/tg-proxy.git
cd tg-proxy
python3 -m venv .venv
.venv/bin/pip install -e .
.venv/bin/tg-ws-proxy-tray-macos
```

Консольный прокси запускается командой `.venv/bin/tg-ws-proxy`.
В Telegram Desktop добавьте MTProto-прокси `127.0.0.1:1443` с secret из настроек.
[Подробности сборки](BuildFromSource.md).
