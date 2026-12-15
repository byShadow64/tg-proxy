# Сборка Android

Проект использует Kotlin и Jetpack Compose, поддерживает Android 8.0/API26
и новее. Версии 0.1.39-dev и 1.0.0 используют коды 41 и 42 соответственно.

## Требования

- JDK 17.
- Android SDK Platform 36, Build Tools 36.0.0 и Platform Tools.
- Python 3 для подготовки и проверки исходников Helper.
- Gradle 9.5.0 через включённый wrapper, Android Gradle Plugin 9.3.1, Kotlin 2.4.21.

Версии Gradle, Android Gradle Plugin, Kotlin и библиотек закреплены в проекте.
Wrapper проверяет SHA-256 дистрибутива; SSH-библиотеки проверяются задачей
`:core:verifySshArtifacts`. Не отключайте эти проверки для устранения ошибки сборки.

## Обычная сборка

Укажите SDK через Android Studio или локальный `android/local.properties`:

```properties
sdk.dir=/absolute/path/to/android-sdk
```

Из каталога `android/`:

```sh
./gradlew :core:verifySshArtifacts :app:verifyHelperPayload :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

На Windows используйте `gradlew.bat`. Результат находится в
`app/build/outputs/apk/debug/app-debug.apk`. Первая сборка загружает зависимости.

Debug APK подходит для самостоятельной разработки. Он может иметь другую подпись,
чем установленное приложение, поэтому не следует использовать его для замены
своего основного профиля. Для обновления существующей установки нужна та же
подпись. Не удаляйте приложение и не очищайте его данные ради обхода ошибки подписи.
Ключи подписи и профили не входят в репозиторий.

## Windows: изолированный набор инструментов

Скрипт `scripts/build-local.ps1` использует существующий каталог
`TGProxyAndroidBuild` со структурой `sdk/` и `tools/jdk-*/`. По умолчанию он ищет
его в LocalAppData; произвольный путь задаётся явно:

```powershell
.\scripts\build-local.ps1 -ToolRoot "D:\AndroidBuild"
.\scripts\build-local.ps1 -ToolRoot "D:\AndroidBuild" -VerifyToolchainOnly
```

Скрипт не устанавливает системный JDK/SDK, не запускает эмулятор и не публикует APK.
Локальные настройки и отчёты сборки остаются вне исходников. Режим `-Delivery`
проверяет исходный сертификат dev-приложения и предназначен для владельца этого
ключа; для самостоятельной сборки используйте обычный debug-режим.

Для подготовки APK с прежней dev-подписью установите Android NDK
`30.0.16248370` в `sdk/ndk/`. Нужны Cargo и Rust с целями
`aarch64-linux-android` и `x86_64-linux-android`. Если Cargo находится
вне PATH, укажите его путь параметром `-RustCargoPath`.

```powershell
.\scripts\build-local.ps1 -ToolRoot "D:\AndroidBuild" -Delivery
```

Если все зависимости уже загружены, добавьте `-Offline`: Gradle использует
локальный кэш, а Cargo собирает с `--locked --offline`. Сборка проверяет
архитектуры, выравнивание на 16 КиБ, встроенные библиотеки Rust, сертификат
APK, файлы Helper и хеши зависимостей. Тесты и lint также выполняются.

Для стабильного APK добавьте к `-Delivery` параметр `-Stable`. Без него
собирается Dev. Перед второй сборкой сохраните результат первой за пределами
каталога сборки. Обе команды создают файл `app-release.apk`.
У пакетов общий идентификатор и сертификат. Коды версий возрастают сквозным
порядком, а метаданные проверяются отдельно для каждого канала.

В обоих APK прямое соединение с Telegram на ARM64 и x86-64 обслуживает Rust.
Настроенный Helper и устройства без поддерживаемой нативной библиотеки
используют Kotlin. Пакет приложения, настройки и канал обновлений сохраняются.

Gradle проверяет контрольные суммы зависимостей и их метаданных по
`gradle/verification-metadata.xml`. При обновлении зависимости сверяйте новые
SHA-256 с доверенным источником перед изменением этого файла.

## Тестовое приложение с ядром Rust

Подготовьте Rust с Android-целями `aarch64-linux-android` и
`x86_64-linux-android`, а также установите Android NDK r30. Из каталога `android/`:

```powershell
.\scripts\build-rust-probe.ps1 -NdkRoot "D:\AndroidBuild\sdk\ndk\30.0.16248370"
$jni = (Resolve-Path .\app\build\rust-probe\jniLibs).Path
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest "-Ptgproxy.rustRuntimeJniDir=$jni"
```

Эта сборка устанавливается как `io.github.byshadow64.tgproxy.rust` в отдельный
профиль. Установите её и тестовый APK на выделенный эмулятор. Тесты
`RustRuntimeInstrumentedTest` и `ProxyServiceInstrumentedTest` проверяют запуск,
лимит соединений, смену сети и остановку из уведомления. Чтобы проверить Rust,
запустите прокси без Helper. Публичный канал обновлений предназначен для
основного идентификатора `io.github.byshadow64.tgproxy`.

## Helper

В APK включён ограниченный набор исходников Helper с manifest размеров и хешей.
Gradle отклоняет отсутствующие, лишние и изменённые файлы. После изменения общего
Helper подготовьте assets из корня проекта:

```sh
python android/tools/prepare_helper_assets.py --source-root .
```

Проверка также сравнивает все 27 файлов с актуальными исходниками в корне
проекта и их основным allowlist; допускается только нормализация CRLF → LF.
Старый, внутренне согласованный manifest не позволяет собрать APK с устаревшим
Helper. Корень проекта должен присутствовать рядом с каталогом `android`,
как в полном архиве исходников. Изменение версии общего модуля тоже требует
повторной подготовки assets.

Не включайте в assets настройки сервера, пароли, ключи или локальные окружения.
Проверки инструментов подготовки:

```sh
python -m unittest discover -s android/tools -p "test_*.py"
```

Тесты редиректов встроенного Helper требуют Python-зависимости Helper.

## Тесты на Android

Запустите отдельный эмулятор API26 или новее и используйте его явный serial:

```sh
./gradlew :app:connectedDebugAndroidTest
```

Инструментальные тесты устанавливают приложение и тестовый APK. Используйте
выделенный эмулятор без личных данных. Отдельные проверки живой сети и обновления
требуют явного opt-in; обычный прогон их пропускает. Для проверки обновления
сохраняйте исходную подпись, профиль и защиту от отката версии.

Прохождение локальных тестов не заменяет проверку на реальном телефоне,
в Telegram и в используемой сети.
