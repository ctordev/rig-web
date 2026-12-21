# Киоск-приложение (kiosk/android)

Нативное Android-приложение-киоск: лаунчер и монитор рига (движок Strata,
скорость генерации, слоты, ЦП/ГПУ, питание, режим киоска). Чистый Java,
ноль runtime-зависимостей, `minSdk 19` / `compileSdk 34` — работает и на
эталонном планшете SM-T210 (API 19), и на свежих Android. Полные требования
и архитектура — в [../PLAN.md](../PLAN.md) и [../ARCHITECTURE.md](../ARCHITECTURE.md).

## Сборка

Сборка идёт в dev-контейнере (JDK 17 + Android SDK 34); Android SDK на хосте
не нужен, нужен только Docker (движок — только docker, без podman).

```sh
./build.sh image   # собрать образ контейнера (одноразово, ~10 минут)
./build.sh apk     # debug-сборка -> bin/kiosk-debug.apk
```

Другие подкоманды: `release`, `init-keystore`, `lint`, `gradle <args>`, `shell`.

### Релизная подпись

Ключ релиза создаётся **вне репозитория** и никогда не коммитится:

```sh
./build.sh init-keystore   # одноразово; ~/.local/share/rigweb-kiosk/keystore.jks,
                           # переопределяется через RIGWEB_KIOSK_KEYSTORE
./build.sh release         # -> bin/kiosk-release.apk
```

Пароль и алиас лежат в `keystore.properties` рядом с ключом (mode 600);
`app/build.gradle.kts` читает их из переменной окружения
`RIGWEB_KIOSK_KEYSTORE_PROPS` (в контейнере build.sh монтирует каталог ключа
read-only и выставляет эту переменную).

### Гейт совместимости

```sh
./build.sh lint   # gradle lintDebug; проверка NewApi
```

`lint` — гейт `minSdk 19`: любое использование API выше 19 роняет сборку
(на Android 4.4 такой вызов выстрелил бы `NoSuchMethodError` в рантайме).

### JVM-тесты

```sh
./build.sh test   # gradle testDebugUnitTest: net-слой (SnapshotParser и др.)
```

Чистый JVM без эмулятора; отчёт — `app/build/reports/tests/`. Зависимости
только тестовые (org.json, junit) — рантайм-APK остаётся без зависимостей.

## Установка на устройство

```sh
adb install -r bin/kiosk-debug.apk
```

При первом запуске приложение спросит URL рига (в репозитории зашитых адресов
нет). Для разработки вместо прода используйте локальный fake-backend —
см. [docs/EMULATOR.md](docs/EMULATOR.md). По сети, без USB-кабеля — см.
следующий раздел.

## Деплой по Wi-Fi (adb)

Одноразовая подготовка планшета (по USB):

```sh
adb tcpip 5555    # включить adb-tcp на планшете
```

(На планшете adb-tcp поднимает при загрузке boot-скрипт
`/system/etc/init.d/99rigweb-kiosk` — см. «Boot-скрипт планшета» ниже.)

Деплой с хоста — собрать (при необходимости) и поставить APK, затем
перезапустить приложение на планшете:

```sh
KIOSK_ADB_TARGET=<ip-планшета>:5555 ./build.sh deploy           # debug-APK
KIOSK_ADB_TARGET=<ip-планшета>:5555 ./build.sh deploy release   # релизный APK
```

Переменные окружения:

- `KIOSK_ADB_TARGET` — обязательная; адрес `host:port` adb-tcp планшета.
  IP планшета — личное значение: задаётся только через окружение, в
  трекуемых файлах зашитого адреса нет (дефолта у переменной намеренно нет);
- `KIOSK_ADB` — путь к бинарю adb (по умолчанию `adb` из PATH).

Если `bin/kiosk-debug.apk` (или `kiosk-release.apk`) ещё не собран, `deploy`
соберёт его сам через обычные подкоманды `apk`/`release`.

Замечание по безопасности: adb-tcp слушает на планшете в LAN (его держит
boot-скрипт, см. ниже); действует аутентификация adbkey (подключение с
нового хоста требует подтверждения на планшете).

## Boot-скрипт планшета (kiosk/deploy/99rigweb-kiosk)

На планшете стоит `/system/etc/init.d/99rigweb-kiosk`; трекаемая копия —
`kiosk/deploy/99rigweb-kiosk`. Это boot-glue планшета из трёх частей:
adb-tcp на :5555 (первым делом, чтобы путь деплоя выживал при любых
поломках ниже), автостарт дашборда после `sys.boot_completed=1` и демон
самообновления (`/sdcard/kiosk-update.apk` → `pm install -r` → запуск).
Root выдаётся ROM'ом shell'у init.d-скрипта; само приложение su не
использует — привилегированная часть живёт только здесь.

Обновление скрипта на планшете:

```sh
adb push kiosk/deploy/99rigweb-kiosk /data/local/tmp/
adb shell su -c 'mount -o rw,remount /system && cp /data/local/tmp/99rigweb-kiosk /system/etc/init.d/99rigweb-kiosk && chmod 755 /system/etc/init.d/99rigweb-kiosk'
adb reboot
```

Требование provisioning'а: блокировка экрана на планшете — «Нет»
(Settings > Security > Screen lock > None). При PIN/pattern lock keyguard
программно не снять и дашборд останется под ним; скрипт на всякий случай
сам снимает swipe-lock (wake + `input keyevent 82` + swipe), но это
страховка, а не замена настройке.

## Режим киоска

Киоск-режим настраивает **само приложение**: Settings → блок Kiosk mode →
`Enable kiosk mode` / `Exit kiosk mode` (нужен root; на входе отключается
стоковый default-HOME лаунчер, экран не гаснет на зарядке, опционально
init.d-watchdog; выход — точная инверсия всех изменений). Выход всегда
доступен: скрытый жест на дашборде → настройки. Никогда не отключаются
собственный пакет приложения и systemui.

### Аварийный выход через adb

Если приложение перестало отвечать и выйти штатно нельзя, лаунчер
восстанавливается одной командой:

```sh
adb shell pm enable <launcher-package>
```

Имя пакета стокового лаунчера (если не помните):

```sh
adb shell cmd package resolve-activity -c android.intent.category.HOME \
  -a android.intent.action.MAIN | grep packageName
```

Дальнейшие шаги: перезагрузка планшета; при повторяющихся проблемах —
безопасный режим (ключевая комбинация зависит от модели: на Samsung — удерживать
Volume Down при загрузке) и удаление/отключение приложения-киоска из
безопасного режима.

## Эмулятор

Итерационный цикл UI (сборка в контейнере, запуск в AVD, скриншоты,
проверка против fake-backend) — в [docs/EMULATOR.md](docs/EMULATOR.md).
