# android/ — the unified Android tree (owner decision Q35)

ONE Gradle build for both Android apps of this repository. Before
2026-12-29 they were two separate builds (`kiosk/android/` and
`llm-hub/android/`); owner decision Q35 merged them here together with
a shared library module.

## Layout

```
android/
├── build.gradle.kts          root: pins AGP 8.5.2 (application + library)
├── settings.gradle.kts       :common, :rig-web-kiosk:app, :llm-hub-kiosk:app
├── gradle.properties         useAndroidX=false + jvmargs + sdkDownload=false
├── gradlew, gradle/          the single Gradle 8.7 wrapper
├── build.sh                  Docker-only build entry (image: android-builder)
├── .devcontainer/            the build image (JDK 17 + Android SDK 34)
├── common/                   shared library (org.rigweb.android.common)
│   └── src/main/java/        Draw, ScreenFonts, UiCompat, ChartEngine
│   └── src/main/assets/fonts/  Noto Sans Regular/Bold + OFL license — ONE copy
│   └── src/test/java/        ChartEngineTest, FormattersTest, HeatRampTest
├── rig-web-kiosk/            the rig-web kiosk app (was kiosk/)
│   ├── app/                  the application module (org.rigweb.kiosk)
│   ├── docs/                 ARCHITECTURE.md, API.md, PLAN.md,
│   │                         REQUIREMENTS.md, EMULATOR.md
│   ├── tools/                fetch-ca.sh, fetch-hub-ca.sh, CA placeholders,
│   │                         setup-emulator.sh
│   └── README.md             kiosk operating notes
└── llm-hub-kiosk/            the llm-hub monitor app (was llm-hub/android/)
    └── app/                  the application module (io.llmhub.monitor)
```

## Decision Q35 (2026-12-29)

- One wrapper, one dependency cache, one root build. AGP is pinned once
  at the root (8.5.2 — the rig-web kiosk's previous pin; llm-hub was on
  8.4.2). Never two AGP versions in one build.
- `android/common` is the shared library. Both apps depend on it one-way
  (`implementation(project(":common"))`); common imports nothing from
  either app. It hosts: canvas drawing (`Draw`), the screen typefaces
  (`ScreenFonts` + the single Noto Sans copy, identical files the two
  apps used to carry), the API-level forks (`UiCompat`, which also owns
  the orientation/side constants the kiosk `Prefs` re-exports) and the
  chart engine (`ChartEngine` + its tests).
- Landed in common and consumed by both apps: the formatter engine
  (`Formatters` — the rig-web kiosk consumes it through the `Draw`
  facade, the monitor directly) and the locale mechanics
  (`LocaleSupport` — each app keeps a thin adapter: `Lang.apply`,
  `Strings.wrapLocale`). Still per-app: the theme objects/XML (they
  build on the common ramp mechanics of `HeatRamp`).
- The llm-hub monitor stays self-contained w.r.t. hub Go code (plan
  §1.3); extraction now carries `common/` along with it.

## Where things moved

| Old path | New path |
|---|---|
| `kiosk/android/app` | `android/rig-web-kiosk/app` |
| `kiosk/{ARCHITECTURE,API,PLAN,REQUIREMENTS}.md` | `android/rig-web-kiosk/docs/` |
| `kiosk/android/{README.md,docs/,tools/,bin/}` | `android/rig-web-kiosk/…` |
| `kiosk/tools/fetch*.sh` | `android/rig-web-kiosk/tools/` |
| `kiosk/android/{build.sh,.dockerignore,.gitignore,.devcontainer/}` | `android/` |
| `llm-hub/android/app` | `android/llm-hub-kiosk/app` |
| `llm-hub/android/build.gradle` (AGP pin) | `android/build.gradle.kts` (root) |

The kiosk APK identity is unchanged (applicationId `org.rigweb.kiosk`
— self-update safe); the current versionCode/versionName live in
`rig-web-kiosk/app/build.gradle.kts`.

## How to build

Docker only — no host Android SDK required (the engine decision is
recorded in `rig-web-kiosk/docs/PLAN.md`, phase 6 — historical). From
this directory:

```sh
./build.sh image          # build the android-builder image
./build.sh test           # :rig-web-kiosk:app:testDebugUnitTest
./build.sh lint           # :rig-web-kiosk:app:lintDebug (NewApi gate)
./build.sh gates          # the full gate set, one gradle invocation
./build.sh apk            # debug APK -> rig-web-kiosk/bin/kiosk-debug.apk
./build.sh gradle <task>  # any task of the unified build
```

The llm-hub monitor is built from `llm-hub/` through the delegating
Makefile targets — `make dev/android-test|dev/android-lint|dev/apk` call
`../android/build.sh gradle :llm-hub-kiosk:app:*` — or directly from
here:

```sh
./build.sh gradle :llm-hub-kiosk:app:testDebugUnitTest
./build.sh gradle :llm-hub-kiosk:app:lintDebug
./build.sh gradle :llm-hub-kiosk:app:assembleDebug
```

Gates (all must pass): `./build.sh gates` — ONE gradle invocation
running `:common:testDebugUnitTest`, `:rig-web-kiosk:app:testDebugUnitTest`,
`:llm-hub-kiosk:app:testDebugUnitTest`, lint on all three modules
(`:common:lintDebug` included — app-lint does not fully analyze library
sources) and `assembleDebug` on both apps. The llm-hub monitor gate is
the historically load-bearing one: the jdkImage workaround of the
monitor must survive the AGP bump.

## llm-hub plan amendment note

`llm-hub/docs/PLAN.md` is a frozen copy and is deliberately NOT edited.
Its §13.1 («separate Gradle monitor project: own root, own wrapper») and
§1.3 («no shared modules») were amended by owner decision Q35: the
monitor is `:llm-hub-kiosk:app` of this unified build and depends
one-way on `:common`. The live rules live in `llm-hub/AGENTS.md` and in
this file; if the owner later wants the plan itself self-documenting,
the amendment block must be appended to BOTH plan copies so the
frozen-copy diff stays empty.
