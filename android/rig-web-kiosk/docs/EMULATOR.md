# Киоск-приложение в Android-эмуляторе

Эмулятор — основной итерационный стенд для UI (фаза 7 `android/rig-web-kiosk/docs/PLAN.md`);
реальный планшет — только финальная приёмка. Всё устанавливается в
`~/.local/rigweb-kiosk-emulator/` (переопределяется через
`RIGWEB_KIOSK_EMULATOR_DIR`); репозиторий не изменяется. Для приемлемой
скорости нужен KVM (на хосте есть).

Эмулятор — это только **runtime**: сборка по-прежнему идёт в dev-контейнере
(`./build.sh apk` / `./build.sh release`).

## Одноразовая установка

```sh
./tools/setup-emulator.sh
```

Скрипт скачивает Android command-line tools, ставит emulator, platform-tools
и x86_64-образ системы `android-34` (~1–2 ГБ), затем создаёт AVD с именем
`kiosk` в табличном профиле устройства. Переопределения: `AVD_NAME`,
`API_LEVEL`, `AVD_DEVICE`. Повторный запуск безопасен (всё уже установленное
пропускается).

Ручной эквивалент, если нужно вручную:

```sh
export SDK="$HOME/.local/rigweb-kiosk-emulator/android-sdk"
mkdir -p "$SDK/cmdline-tools"
curl -fsSL -o /tmp/cmdline-tools.zip \
  "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip"
unzip -q /tmp/cmdline-tools.zip -d "$SDK/cmdline-tools"
mv "$SDK/cmdline-tools/cmdline-tools" "$SDK/cmdline-tools/latest"

yes | "$SDK/cmdline-tools/latest/bin/sdkmanager" --licenses
"$SDK/cmdline-tools/latest/bin/sdkmanager" \
  "emulator" "platform-tools" "system-images;android-34;default;x86_64"

"$SDK/cmdline-tools/latest/bin/avdmanager" create avd \
  -n kiosk -k "system-images;android-34;default;x86_64" -d "7in WSVGA (Tablet)"
```

## Запуск и установка APK

```sh
export SDK="$HOME/.local/rigweb-kiosk-emulator/android-sdk"

# GUI-окно (первая загрузка занимает несколько минут)
"$SDK/emulator/emulator" -avd kiosk -no-audio &

# дождаться устройства и поставить приложение из android
"$SDK/platform-tools/adb wait-for-device"
"$SDK/platform-tools/adb install -r bin/kiosk-debug.apk"
```

При первом запуске приложение спросит URL рига. Для тестов указывайте
**локальный fake-backend** на хосте (прод не трогаем — правило AGENTS.md):

```sh
# из корня репозитория: fake-метрики, данные в .dev-data/, порт 8090
make dev
```

Из эмулятора хост виден по адресу `10.0.2.2`, то есть URL —
`http://10.0.2.2:8090`.

## Цикл правок UI: скриншоты

Быстрый способ посмотреть результат без взгляда в окно эмулятора:

```sh
"$SDK/platform-tools/adb exec-out screencap -p" > /tmp/kiosk.png
```

Открыть `/tmp/kiosk.png` и повторять после каждой пересборки
(`./build.sh apk` + `adb install -r`). Для визуальной проверки читаемости
нужны скриншоты **обеих тем** (переключение — в настройках приложения).

Холодный старт эмулятора (`adb reboot` или удаление AVD-данных) — проверка
автозапуска после ребута: `BOOT_COMPLETED` должен сам поднять дашборд.

## Замечания

- Перед первым запуском проверьте ускорение: `"$SDK/emulator/emulator"
  -accel-check`. Без KVM x86_64-образ не запустится.
- Сброс AVD к чистому состоянию: `"$SDK/cmdline-tools/latest/bin/avdmanager"
  delete avd -n kiosk` и повторный `./tools/setup-emulator.sh`; либо быстрая
  очистка данных: `"$SDK/emulator/emulator" -avd kiosk -wipe-data`.
- AVD хранится в `~/.android/avd` — вне репозитория.
- Кнопки питания приложения в эмуляторе безопасно бьют о fake-backend
  (`{ok, fake: true}` — реального ребута рига нет).
- Блок Kiosk mode: если образ эмулятора даёт root (`adb root`) — можно
  проверить последовательность disable/enable лаунчера; иначе ожидается
  деградация (статус и сообщение о необходимости root). Полная проверка
  входа/выхода — на планшете (фаза 8).

## Грабли, проверенные 2026-12-20

- **Нет default-маршрута.** У AVD `kiosk` после загрузки есть только
  on-link маршруты (10.0.2.2 пингуется, LAN — нет). До первого запроса
  к ригу: `adb root && adb shell ip route add default via 10.0.2.2 dev
  eth0`. Без этого дашборд показывает NO CONNECTION даже при живом риге.
- **Cleartext HTTP.** targetSdk 34 блокирует plain-HTTP по умолчанию
  (Android 9+); в манифесте стоит `android:usesCleartextTraffic="true"`
  (риг живёт по http в LAN). Не убирать.
- **Debug-keystore.** `build.sh` монтирует `$HOME/.android` в контейнер —
  иначе каждый запуск контейнера генерирует новый debug-ключ и
  `adb install -r` падает с INSTALL_FAILED_UPDATE_INCOMPATIBLE.
- **URL первого запуска без диалога.** Для автоматизации base_url можно
  засеять до первого запуска: `adb shell run-as org.rigweb.kiosk sh -c
  'printf "...<string name='"'"'base_url'"'"'>http://10.0.2.2:8090</string>..."
  > shared_prefs/kiosk.xml'` (пакет debuggable).
- **Живой риг в эмуляторе**: `adb shell run-as ...` с URL рига из
  `deploy/deploy.conf` (untracked; в репозитории адресов нет —
  REQUIREMENTS 6.6); прод-эндпоинты read-only, мутации — только явными
  действиями пользователя, функциональные проверки — на локальном
  fake-инстансе.

## HTTPS, NSC и плейсхолдер CA (батч A3, 2026-12-26)

- Эмулятор остаётся на **http** (`http://10.0.2.2:8090`): fake-режим
  бэкенда не знает TLS, и `base-config
  cleartextTrafficPermitted="true"` в
  `app/src/main/res/xml/network_security_config.xml` (подключён в
  манифесте, батч A3) сохраняет прежнее поведение — cleartext разрешён.
  Раздел «Грабли» выше про `android:usesCleartextTraffic`: на API 24+
  (наш AVD — API 34) решение принимает NSC-файл, а атрибут манифеста
  игнорируется; атрибут оставлен для API < 24 (планшет SM-T210), где
  NSC платформой не читается.
- CA рига шлётся в APK через `@raw/rigweb_ca`. Реальный сертификат
  появляется только после включения TLS на риге (план §9 шаг 4) и
  забирается `android/rig-web-kiosk/tools/fetch-ca.sh`; до этого `build.sh` подставляет
  `tools/rigweb-ca-placeholder.pem` (self-signed заглушка с подписью
  «BUILD PLACEHOLDER») и печатает крупное предупреждение — его видно в
  выводе любой gradle-сабкоманды (`apk|release|lint|test|gradle`), пока
  в слоте `app/src/main/res/raw/rigweb_ca.pem` нет настоящего CA
  (отсутствует файл или в нём остаётся плейсхолдер — предупреждение
  печатается каждый раз, R4):

  ```text
  ############################################################
  # WARNING: the APK trust anchor is the BUILD PLACEHOLDER
  # (rigweb_ca.pem). This APK CANNOT trust the rig's real CA: ...
  ############################################################
  ```

  Для эмуляторного цикла по http предупреждение косметически (данные
  ходят по http), но APK с плейсхолдером не доверяет настоящему CA рига —
  перед любым https-деплоем запусти `fetch-ca.sh` и пересобери.
- Файл `rigweb_ca.pem` в `.gitignore` — личный CA не коммитится;
  подробности и порядок включения: `android/rig-web-kiosk/docs/API.md`, «HTTPS, CA и
  каталог `android/rig-web-kiosk/tools/`».
