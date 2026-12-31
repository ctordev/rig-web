# Kiosk API: контракт данных киоска

Документ-контракт для подпроекта `kiosk/`. Описывает эндпоинт, сделанный
специально для киоск-приложения (решение пользователя 2026-12-20: API
сервера можно расширять специально для киоска), и Java-модель, в которую
приложение его разбирает. Backend-реализация и Android-код обязан
опираться на этот файл, а не на форму `/api/state`.

## Эндпоинты, которые использует киоск

| Метод | Путь | Назначение |
|---|---|---|
| GET | `/api/kiosk/state` | компактный снапшот для дашборда и экрана Страта (новый, см. ниже) |
| GET | `/api/kiosk/history` | kiosk-проекция кольца графиков — seed для графиков киоска (новый; параметр `window_s` — окно выдачи, см. ниже) |
| GET | `/api/kiosk/version` | манифест самообновления `{"versionCode":N,"versionName":"…"}` (новый) |
| GET | `/api/kiosk/apk` | релизный APK из release-каталога рига; 404, пока релиз не выложен (новый) |
| GET | `/api/history` | серверное кольцо графиков `{"points":[...]}` — seed для дашборд-графиков (существующий, тот же источник, чем питаются графики веб-дашборда; параметр `window_s` — то же окно, см. ниже) |
| GET | `/api/models` | список моделей, `current`, `speeds` (существующий) |
| GET | `/api/stats` | агрегаты журнала использования для экрана «Статистика» (существующий — тот же эндпоинт, что читает веб-дашборд; параметр `window`, см. ниже) |
| POST | `/api/models/{id}/start` | старт модели → 202 (существующий) |
| POST | `/api/models/{id}/stop` | стоп модели → 200 (существующий) |
| POST | `/api/power` | `{"action": "reboot"\|"shutdown"}` (существующий) |

Все мутации — существующие эндпоинты: они уже аудированы, закрыты гейтами
(`RIG_WEB_POWER_ENABLED`, SameOriginWrites пропускает небраузерные
клиенты). Новые эндпоинты киоска — только чтение.

## GET /api/kiosk/state

Проекция снапшота hub'а (`/api/state`) под нужды киоска: сбор не
повторяется (берётся `hub.last_snapshot()`), форма стабильна и принадлежит
киоску — веб-интерфейс может эволюционировать независимо. Цена: меньше
payload для слабого Wi-Fi планшета, меньше парсинга на 1 ГБ ОЗУ, свой
контракт для тестов.

Форма ответа (числа-сенсоры могут быть `null`; целые счётчики — всегда
числа; `build` — строка или `null`):

```json
{
  "ts": 1734690000.0,
  "build": "…",
  "power_enabled": true,

  "engine": {
    "up": true, "known": true, "reason": "ok",
    "model_id": "…", "state": "loaded",
    "context": 262144, "parallel": 14,
    "loading": null
  },

  "instance": null,
  "model": null,
  "source": null,

  "live": null,
  "slots": [],
  "requests": [],
  "queue": {"queued": 0, "max_queue": 0, "admission_rejected": 0,
            "oldest_queue_s": null, "active": 0, "slots_effective": 0,
            "waiting": 0, "groups": 0, "occupied_slots": 0,
            "outside_slots": 0, "queue_timeouts": 0,
            "client_disconnect_cancels": 0},
  "rates": null,
  "totals": {},
  "recent": [],
  "topology": null,
  "devices": [],

  "cpu": {"load1": 0.5, "load5": 0.4, "load15": 0.3,
          "cores_pct": [12.0, 8.0], "temp_c": null},
  "gpus": [
    {"idx": 0, "name": "V100-SXM2-32GB", "util_pct": 55.0,
     "mem_used_mib": 16000, "mem_total_mib": 32768,
     "temp_c": 65.0, "power_w": 180.0, "power_limit": 300,
     "pcie_rx_mib_s": 211.1, "pcie_tx_mib_s": 30.7,
     "pcie_counters": true}
  ],
  "mem": {"total_gib": 125.0, "used_gib": 70.0, "avail_gib": 50.0,
          "swap_used_gib": 0.0, "hugepages_mib": 47964},
  "disk": {"read_mib_s": 10.0, "write_mib_s": 2.0, "io_pct": 3.0,
           "top": [{"pid": 1234, "cmd": "strata",
                    "read_mib_s": 1.0, "write_mib_s": 0.0}],
           "fs": [{"mount": "/", "free_gib": 40.0, "total_gib": 100.0,
                   "pct": 60}]},
  "net": {"rx_mib_s": 1.0, "tx_mib_s": 0.5},
  "procs": {"top": [{"pid": 1, "name": "a", "cmd": "a",
                     "cpu_pct": 5.0, "mem_pct": 1.0, "rss_mib": 10.0}],
            "total": 100},
  "comfy": {"state": "idle", "pct": null, "node_class": null, "link": "down"}
}
```

Живой пример блоков `live` / `slots[]` / `requests[]` / `rates` /
`topology` / `devices[]` — когда `strata.monitor` есть:

```json
{
  "live": {"state": "generating", "phase": "generating",
           "queued": 0, "running": 1,
           "prompt_tokens": 133729,
           "prompt_read": null, "prompt_total": null,
           "generated": 251, "max_tokens": 98304,
           "elapsed_s": 3.3, "tok_s": 130.2, "tok_s_mean": 130.2,
           "prefill_tok_s_mean": 2150.5, "reused": 130963},
  "instance": {"id": "…", "state": "ready", "server": "…",
               "boot_time": 1734686400.0},
  "model": {"id": "…", "loaded": true, "context": 262144,
            "vision": true},
  "source": "nvml",

  "slots": [
    {"slot": 0, "state": "busy", "request_id": "…", "held_tokens": 128,
     "prompt_tokens": 1024, "prompt_read": 1024, "generated": 123,
     "elapsed_s": 5.2, "tok_s": 42.1, "group": 0, "replica": 0}
  ],
  "requests": [
    {"id": "…", "state": "decoding", "slot": 0, "group": 0, "replica": 0,
     "prompt_tokens": 1024, "prompt_read": 1024, "generated": 123,
     "first_engine_token_s": 0.1,
     "queued_at": 1734689995.0, "admitted_at": 1734689995.2}
  ],
  "rates": {"answer_tok_s": 42.1, "answer_window_s": 5.0,
            "prefill_tok_s": 1800.0,
            "output_tokens_server_counter": 999,
            "answer_mean_30s": 40.5, "pcie_mean_30s": 220.6},
  "totals": {"since": 1734686400.0, "requests": 1234,
             "prompt_tokens": 567890, "output_tokens": 424242},
  "recent": [
    {"id": "…", "time": 1734689983.0, "finish": "stop",
     "duration_s": 2.7, "prompt_tokens": 900, "reused": 700,
     "output_tokens": 121, "prompt_ms": 520.0, "decode_ms": 1600.0,
     "first_engine_token_s": 0.2}
  ],
  "topology": {"mode": "split", "configured_split": "1:1",
               "selected_devices": [0, 1], "engine_devs": [0, 1],
               "ram": {"used": 75000000000, "total": 134000000000},
               "stages": [{"stage": 0, "layer_start": 0, "layer_end": 15,
                           "engine_ordinal": 0, "device_index": 0}],
               "source": "nvml", "resolved": true,
               "replica_devices": [], "replica_stages": []},
  "devices": [
    {"index": 0, "name": "V100-SXM2-32GB",
     "mem_used": 16000000000, "mem_total": 34300000000,
     "util": 55.0, "temp": 65, "power": 180.0, "power_limit": 300,
     "pcie_gen": 3, "pcie_gen_max": 3, "pcie_width": 16,
     "pcie_width_max": 16}
  ]
}
```

### Правила проекции (источник → цель)

- `strata.engine` → `engine` (ключ `port` отбрасывается);
  `loading` остаётся как есть (`null` или `{model_id, since, ttl_sec}`).
- `strata.monitor == null` → `instance: null`, `model: null`,
  `source: null`, `live: null`, `slots: []`, `requests: []`,
  `queue` нулевой, `rates: null`, `totals: {}`, `recent: []`,
  `topology: null`, `devices: []`.
- `strata.monitor` есть, но ключ `topology` отсутствует → `topology`
  эмитится как `{engine_devs: null, ram: null}` (не null): Java получает
  пустой `engineDevs` и GPU-fallback показывает все карты хоста.
  `topology: null` — только случай `monitor == null`.
- `strata.monitor.live` → `live` (ключ `ts` отбрасывается, он есть сверху).
- `strata.monitor.work.slots` → `slots` (все ключи слота сохраняются,
  включая `group`/`replica` — карточка слотов рисует «G<group>»).
- `strata.monitor.work.requests` → `requests` (все ключи сохраняются,
  включая `group`, `replica` — маршрут «R<replica>/S<slot>»).
- `strata.monitor.work.{queued, max_queue, admission_rejected,
  oldest_queue_s, active, slots_effective, waiting, groups,
  occupied_slots, outside_slots, queue_timeouts,
  client_disconnect_cancels}` → `queue{…}` (счётчики — всегда числа,
  `oldest_queue_s` — nullable-сенсор).
- `strata.monitor.rates` → `rates` как есть (строка IO-реестра
  скорости читает `output_tokens_server_counter`);
- `strata.monitor.totals` → `totals` как есть (подсказка строки
  `output всего · input · cache · запросов`); `monitor.totals` нет → `{}`;
- `strata.monitor.topology` → `topology` как есть (подсказка таблицы
  устройств читает `stages` и `source`); `strata.monitor.engine_devs` →
  `topology.engine_devs`; `strata.monitor.ram` → `topology.ram`.
- `strata.monitor.devices` → `devices`: ключи линии PCIe сохраняются
  (`pcie_gen`, `pcie_gen_max`, `pcie_width`, `pcie_width_max` —
  колонка PCIe таблицы устройств); ключи пропускной способности
  `pcie_rx_mib_s`, `pcie_tx_mib_s`, `pcie_counters` отбрасываются —
  GPU-карточки дашборда берут их из блока `gpus`.
- `strata.monitor.{schema_version, sampled_at, activity}` —
  отбрасываются; `strata.monitor.instance` → `instance` (nullable),
  `strata.monitor.model` → `model` (nullable), `strata.monitor.source`
  → `source` (nullable-строка): карточка «Инстанс · модель» и подсказки
  источника экрана Strata.
- `cpu`, `gpus[]`, `mem`, `disk`, `net` — блоки как есть: дашборд
  киоска — порт веб-дашборда и рисует все серии, которые несут веб-
  карточки (pcie-графики, бейдж swap, строки fs).
- `comfy.progress` → `comfy` = `{state, pct, node_class, link}`.
- `procs` → `procs` = `{top, total}`: `top` — строки, отсортированные
  по `cpu_pct` убыв. (строки без конечного `cpu_pct` — в конец), не
  более 10; `total` — как в источнике. Это таблица процессов веб-
  карточки «Процессы».
- `strata.monitor.recent` → `recent`: строки целиком (таблица
  «Последние запросы» экрана Strata читает `time`, `id`, `finish`,
  `duration_s`, `prompt_tokens`, `reused`, `output_tokens`, `prompt_ms`,
  `decode_ms`, `first_engine_token_s`; лампа Error дашборда — `time` +
  `finish`); не-словарные строки отбрасываются; блок отсутствует → `[]`.
- Сверху добавляются `ts` (из снапшота), `build` (`config.BUILD`) и
  `power_enabled` (`config.POWER_ENABLED == "1"`).
- NaN/Inf в числах → `null` (существующий `finite_json`).

### Degraded-режим

Проекция обязана работать и на деградированном снапшоте
(`collectors.fallbacks()`): `engine.up=false`, блок `monitor` пуст →
киоск получает ту же форму с `live: null`, `slots: []` и т.д. Форма
киоск-API не должна отличаться между живым и деградированным путями
(кроме значений).

### Безопасность

Только GET, мутаций нет. Существующие middleware действуют: LocalNetOnly
(риг в LAN, планшет в той же LAN — проходит), SameOriginWrites для GET
не применим. Fake-режим (`RIG_WEB_FAKE=1`) обязан поддерживаться:
эмулятор киоска тестируется против локального fake-инстанса.

## Java-модель (`org.rigweb.kiosk.net`)

Правила маппинга JSON → Java (едины для парсера и всех потребителей):

- имена ключей → camelCase (`prompt_read` → `promptRead`,
  `tok_s` → `tokS`, `power_limit` → `powerLimit`);
- числа-сенсоры: `double`/`float`, при `null`/отсутствии — `NaN`;
- целые счётчики: `int`/`long`, при `null`/отсутствии — `0`;
- строки: `String`, при `null`/отсутствии — `null`;
- массивы: никогда `null` (пустой, если блока нет);
- опциональные вложенные объекты (`live`, `rates`, `topology`,
  `engine.loading`): `null`, если блока нет.

Все классы — иммутабельные, публичные `final`-поля, вложенные
`public static final` внутри контейнера (см. фазу «Ядро» в PLAN.md).

### Snapshot (корень)

```java
public final class Snapshot {
    public final double ts;              // epoch seconds сервера
    public final String build;           // nullable
    public final boolean powerEnabled;
    public final Engine engine;          // никогда не null
    public final Instance instance;      // nullable (monitor.instance)
    public final ModelInfo model;        // nullable (monitor.model)
    public final String source;          // nullable (monitor.source)
    public final Live live;              // nullable
    public final Slot[] slots;           // никогда не null
    public final RequestRow[] requests;  // никогда не null
    public final QueueInfo queue;        // никогда не null
    public final Rates rates;            // nullable
    public final Totals totals;          // никогда не null
    public final Topology topology;      // nullable
    public final MonitorDevice[] devices;// никогда не null
    public final Cpu cpu;                // никогда не null
    public final Gpu[] gpus;             // никогда не null
    public final Mem mem;                // никогда не null
    public final Disk disk;              // никогда не null
    public final Net net;                // никогда не null
    public final Procs procs;            // никогда не null
    public final ComfyProgress comfy;    // никогда не null
}
```

### Новые блоки для порта веб-дашборда (2026-12-20)

```java
public static final class Totals {   // monitor.totals как есть (since не читается)
    public final long promptTokens;   // 0 при null/отсутствии
    public final long requests;       // 0 при null/отсутствии
    public final long outputTokens;   // 0 при null/отсутствии
}

public static final class Procs {
    public final Proc[] top;          // никогда не null; <= 10 строк
    public final int total;
}

public static final class Proc {
    public final int pid;
    public final String name;         // nullable
    public final String cmd;          // nullable
    public final double cpuPct;       // NaN при null
    public final double memPct;       // NaN при null
    public final double rssMib;       // NaN при null
}
```

Дополнения существующих классов (те же правила NaN/0/null):

- `Gpu`: `pcieRxMibS`, `pcieTxMibS` (NaN при null),
  `pcieCounters` (boolean);
- `Mem`: `swapGib`, `hugepagesMib` (NaN при null);
- `Disk`: `DiskTopProc[] top`, `DiskFs[] fs`
  (`DiskTopProc`: pid, cmd, readMibS, writeMibS;
  `DiskFs`: mount, device, fstype, freeGib, totalGib, pct);
- `Rates`: `outputTokensServerCounter`, `answerMean30s`, `pcieMean30s`
  (NaN при null — gap; полные блоки — выше);
- `HistoryPoint`: `memAvailGiB`, `diskReadMibS`, `diskWriteMibS`,
  `diskIoPct`, `double[] gpuPcie` (rx+tx по точке, NaN — разрыв) и —
  волна 2026-12-20 (приёмка A-2/A-12/A-13) —
  `memHugepagesMib` (wire `mem.hugepages_mib`, NaN — разрыв),
  `float[] coresPct` (wire `cpu.cores_pct`, никогда не null: сетка
  ядер переживает перезапуск киоска), `int[] engineDevs` (wire
  `strata.monitor.engine_devs`, никогда не null: PCIe-сумма seed-
  точек считается по набору движка, как веб);
- `Snapshot.recent`: `RecentEntry[]` (никогда не null) — строки
  `monitor.recent` целиком (волна 2026-12-20: таблица «Последние
  запросы» экрана Strata). Лампа Error дашборда по-прежнему читает
  только `finish == "error"` и `snapshot.ts - time < 120` — та же
  формула, что `errors120` в `web/src/components/engineActivity.ts`.

### Вложенные классы

```java
Engine {
    boolean up, known;
    String reason, modelId, state;       // nullable
    int context, parallel;
    Loading loading;                     // nullable
}
Loading { String modelId; double since; int ttlSec; }

Live {
    String state, phase;                 // nullable
    int queued, running;
    long promptRead, promptTotal, generated, maxTokens, reused;
    long promptTokens;                   // 0 при null
    boolean promptTokensKnown;           // presence-флаги для ??-цепочки
    boolean promptReadKnown;             // ctx-бара (web: prompt_tokens ??
                                         // prompt_read ?? null): wire несёт
                                         // prompt_tokens, а prompt_read/
                                         // prompt_total в генерации — null
    double elapsedS, tokS, tokSMean, prefillTokS;
}

Slot {
    int slot;
    String state, requestId;             // nullable
    long heldTokens, promptTokens, promptRead, generated;
    double elapsedS, tokS;
    int group, replica;                  // 0 если ключа нет
    boolean groupKnown, replicaKnown;    // presence-флаги (как prompt*)
}

RequestRow {
    String id, state;                    // nullable
    int slot;
    long promptTokens, promptRead, generated;
    double firstEngineTokenS, queuedAt, admittedAt;
    int group, replica;                  // 0 если ключа нет
    boolean groupKnown, replicaKnown;    // presence-флаги
}

QueueInfo {
    int queued, maxQueue, admissionRejected;
    double oldestQueueS;                 // NaN если null
    int active, slotsEffective;
    int waiting, groups, occupiedSlots;
    int outsideSlots, queueTimeouts, clientDisconnectCancels;
}

Instance {                               // monitor.instance как есть
    String id, state, server;            // nullable
    double bootTime;                     // epoch-секунды, NaN если null
    double uptimeS;                      // на wire отсутствует → всегда
                                         // NaN; время аптайма UI считает
                                         // как ts − bootTime
}

ModelInfo {                              // monitor.model как есть
    String id;                           // nullable
    boolean loaded;                      // false если ключа нет
    boolean loadedKnown;                 // presence-флаг
    int context;
    int parallel;                        // на wire отсутствует (у модели
                                         // есть vision) → 0; карточки
                                         // используют engine.parallel
}

Rates {
    double answerTokS, answerWindowS, prefillTokS;
    double outputTokensServerCounter;    // счётчик IO-реестра (NaN при null)
    double answerMean30s, pcieMean30s;   // скользящее среднее 30 с,
                                         // gap → NaN (волна offload
                                         // 2026-12-20; секция /api/kiosk/history)
}

Topology {
    String mode, configuredSplit;        // nullable
    int[] selectedDevices;               // никогда не null
    int[] engineDevs;                    // никогда не null
    double ramUsed, ramTotal;            // bytes, NaN если null
    Stage[] stages;                      // никогда не null; подсказка
                                         // «stage N: слои X–Y → GPU D»
    String source;                       // nullable; источник разрешения
    boolean resolved;                    // топология вообще разрешена
}

Stage {
    int stage, layerStart, layerEnd;
    int engineOrdinal, deviceIndex;
}

MonitorDevice {
    int index;
    String name;                         // nullable
    long memUsed, memTotal;              // bytes
    double util, temp, power;
    int powerLimit;
    int pcieGen, pcieGenMax;             // 0 если ключа нет — UI печатает «?»
    int pcieWidth, pcieWidthMax;
}

RecentEntry {                            // monitor.recent строка целиком
    String id, finish;                   // nullable
    double time, durationS;              // NaN если null
    long promptTokens, reused, outputTokens;
    boolean promptTokensKnown, reusedKnown, outputTokensKnown;
    double promptMs, decodeMs, firstEngineTokenS; // NaN если null
}

Cpu {
    double load1, load5, load15;
    float[] coresPct;                    // никогда не null
    double tempC;                        // NaN если null
}

Gpu {
    int idx;
    String name;                         // nullable
    double utilPct;
    long memUsedMib, memTotalMib;
    double tempC, powerW;
    int powerLimit;
}

Mem   { double totalGib, usedGib, availGib; }
Disk  { double readMibS, writeMibS, ioPct; }
Net   { double rxMibS, txMibS; }

ComfyProgress {
    String state, nodeClass, link;       // state/link никогда не null
    double pct;                          // NaN если null
}
```

### ModelsSnapshot (GET /api/models)

```java
public final class ModelsSnapshot {
    public final String current;         // nullable
    public final Item[] items;           // никогда не null
    public final Speed[] speeds;         // никогда не null

    Item    { String id, name, family;   // nullable
              int context, parallel;
              boolean running; }
    Speed   { String model;              // nullable
              int requests;
              double tpsStream, tps;
              boolean active; }
}
```

### RigClient (публичный API — контракт для UI и оболочки)

```java
public final class RigClient {
    public static RigClient get(Context ctx);          // синглтон, app context

    public interface Callback {                        // вызовы в main thread
        void onSnapshot(Snapshot s);
        void onConnectionError(int consecutiveErrors, String detail);
    }
    public void addCallback(Callback cb);
    public void removeCallback(Callback cb);

    public void start();                               // запустить полл
    public void stop();                                // остановить (join потока)
    public void pollNow();                             // немедленный полл (после смены Wi-Fi)

    public void setBaseUrl(String url);                // сохраняет в Prefs
    public void setIntervalMs(long ms);                // сохраняет в Prefs

    public interface ActionListener {                  // main thread
        void onResult(boolean ok, int httpCode, String serverError);
    }
    public void power(String action, ActionListener l);        // "reboot"|"shutdown"
    public void startModel(String id, ActionListener l);
    public void stopModel(String id, ActionListener l);
    public void clearAuthSession();                  // сбросить мутационную
                                                    // куку (после смены
                                                    // секрета устройства)

    public interface ModelsListener {                  // main thread
        void onModels(ModelsSnapshot m);
        void onError(String detail);
    }
    public void fetchModels(ModelsListener l);
}
```

Поведение: полл `GET {base}/api/kiosk/state` раз в `Prefs.pollMs()`
(по умолчанию 1000, `Prefs.DEFAULT_POLL_MS`); таймауты connect 3 s / read 5 s;
при ошибках — экспоненциальный backoff 2→4→…→15 с, успех сбрасывает; `onConnectionError`
вызывается на КАЖДУЮ ошибку (порог баннера — в UI); коллбэки действий
 маппят HTTP-коды: 2xx и `{ok: true}` (в т.ч. `{ok: true, fake: true}`)
 → `ok=true`; 400/403/404/409/502/503 и сетевые ошибки → `ok=false` с
 телом ошибки как `serverError` (или null-безопасным текстом).
 MUTATIONS идут под мутационной auth-сессией (`net/AuthSession`): провал
 логина отвечает `ok=false` с `httpCode=401` (`"secret rejected"`) или
 `httpCode=429` (`"login rate limited"`) — подробнее в разделе
 «Мутации под авторизацией» ниже.

## GET /api/kiosk/history — seed графиков киоска (волна offload 2026-12-20)

То же кольцо, что `/api/history`, но kiosk-проекция (решение пользователя
2026-12-20 по offload-анализу):

- `cpu.cores_pct` ВЫРЕЗАН из каждой точки — мёртвый для киоска (сетка
  ядер удалена с дашборда), это 30-40% seed-пэйлоада; веб-`/api/history`
  остаётся с ним (веб-карточка ядер его рисует);
- в `strata.monitor.rates` каждой точки добавлены `answer_mean_30s` и
  `pcie_mean_30s` — скользящее среднее за 30 с по кольцу (сервер владеет
  кольцом, значит владеет и средним; клиент больше не пересчитывает
  O(n) на rebuild). Семантика: окно `(ts-30, ts]`, пропуски не усредняются,
  если текущая точка — gap, среднее тоже gap (линия рвётся вместе с
  сырой серией). `pcie_mean_30s` — сумма rx+tx по `engine_devs` точки
  (веб-приоритет engineDeviceIndices: сетка точки, иначе все карты);
- форма прочих полей не меняется (киоск-парсер `HistoryPoint` читает как
  раньше плюс два новых поля).

Живой эквивалент: `GET /api/kiosk/state` → `rates.answer_mean_30s` /
`rates.pcie_mean_30s` (среднее по последнему кольцу; при `rates: null`
полей нет).

### Параметр `window_s` — окно выдачи (E-5, фаза 3)

Эндпоинт принимает необязательный query-параметр `window_s` — ширину
хвостового окна кольца в секундах:

- **Семантика.** В ответе остаются точки с `ts` в диапазоне
  `[якорь − window_s, якорь]` (включительно). Якорь — `ts` последней точки
  кольца с конечным значением, а не настенные часы: если hub стоит, сервер
  отдаёт свои самые свежие данные, а не пустое окно. Точки без пригодного
  `ts` в окно не попадают.
- **Дефолт** (параметра нет) — текущее поведение: полное кольцо
  (`HISTORY_SEC`, по умолчанию 1200 с ≈ 2400 точек при тике 0,5 с). Форма
  ответа не меняется: `{"points": [...]}`.
- **Граничные значения.** `0`, отрицательное, нечисловое, `NaN`/`Inf` →
  дефолт (полное кольцо); положительное конечное дробное больше ширины
  кольца → полное кольцо. 422 не возвращается: битый параметр — это откат
  к дефолту, а не ошибка запроса.
- **Средние.** `answer_mean_30s` / `pcie_mean_30s` считаются по ПОЛНОМУ
  кольцу до среза, поэтому среднее каждой точки окна идентично среднему из
  полного ответа — окно никогда не обрезает 30-секундный взгляд назад.
- **Старый сервер.** Сервер до фазы 3 параметр не знает: FastAPI игнорирует
  неизвестный query-параметр и отдаёт полный RING — новый клиент против
  старого сервера работает без изменений (парсер принимает любое число
  точек).
- **Значение клиента.** Киоск запрашивает `window_s=960`: максимальное окно
  графиков — 900 с (`MonitorView.WINDOW_SEC` = {60, 300, 900}), плюс запас
  60 с — `LEAD_SEC` 6 с (левый свес), задержка края до 1,5 с (EMA возраста
  данных, киоск 0.6.12+), 5 с поля отрисовки (`Smooth`), свежесть сида и
  один полл-интервал (строго ≈15 с), округлено вверх. Путь запроса строит `RigClient.historyPath()`.

Пример:

```text
GET /api/kiosk/history?window_s=960

→ {"points": [ {"ts": 1734690000.0, "cpu": {...}, ...}, ... ]}
```

Форма точки не меняется (см. выше). При тике 0,5 с окно 960 с — это ≈1920
точек против 2400-точечного кольца; при росте `HISTORY_SEC` пэйлоад сида
остаётся ограниченным потребностью графиков, а не размером кольца.

## GET /api/history — seed графиков веб-дашборда (существующий)

Тело: `{"points": [ ... , ... ]}` — точки, старые первые (серверное кольцо
`events._HISTORY`, форма — компактная проекция снапшота: `ts`,
`cpu{load1,load5,load15,temp_c}`, `gpus[]{idx,util_pct,temp_c,...}`,
`mem{used_gib,total_gib}`, `net{rx_mib_s,tx_mib_s}`,
`strata.monitor.rates{answer_tok_s,prefill_tok_s}`).

Необязательный параметр `window_s` (E-5, фаза 3) — хвостовое окно в
секундах, якорем служит последняя точка кольца; дефолт/0/отрицательное/мусор
→ полное кольцо. Семантика та же, что у `window_s` эндпоинта
`/api/kiosk/history` (см. выше — единый механизм среза в `events.py`).
Веб-дашборд параметр не передаёт: поведение по умолчанию не меняется;
параметр делает контракт обоих эндпоинтов кольца одинаковым.

Эндпоинт веб-дашборда; киоск с волны offload 2026-12-20 читает
`/api/kiosk/history` (см. выше). Киоск использует историю только как
seed (REQUIREMENTS 2.5): `fetchHistory` при старте и после восстановления
связи → `MonitorView.seedHistory(...)`; экран Страта запрашивает историю
при входе → `StrataMonitorView.seedHistory(...)` (миничарты скорости);
далее буфер дополняется точками из живых polled-снапшотов (≤ 1 точка в
секунду). Пропущенные сенсоры — `null` → в Java-модели `HistoryPoint`
превращаются в `NaN` (разрыв линии, не ноль).

## GET /api/stats — экран «Статистика» (волна kiosk-stats 2026-12-27)

Агрегаты журнала использования (`server/collectors/usage_stats.py
get_stats`) — тот же эндпоинт, что читает вкладка Stats веб-дашборда;
киоск добавляет ему только четвёртую кнопку нав-панели. **Только
чтение**: ценами на киоске не торгуют, журнал не чистят (решение
пользователя), вручную диапазон не задают.

### Параметры запроса

- `window` = `day` | `week` | `month` | `all` | `custom`. Пресеты:
  сутки / 7 дней / 30 дней / всё время (от первой строки журнала).
- `window=custom` + `from`/`to` — границы `[from, to)` в epoch-секундах:
  сервер прижимает оба конца к `now`, ограничивает диапазон 366 сутками и
  при мусоре (не-число, `from >= to`) молча откатывается на `week`.
  Киоск шлёт custom только для drill-down'а: тап по дневной колонке
  открывает этот день почасово (`StatsMath.dayRange` — локальные полночи
  календаря РИГА, не планшета), «← Назад» возвращает пресет.
- Ширина корзины `bucket_sec` приходит в ответе: 3600 — для `day` и
  custom-спана ≤ 48 ч, иначе 86400.

### Форма ответа

```json
{
  "window": "week",
  "bucket_sec": 86400,
  "from": 1734000000.0, "to": 1734600000.0,
  "first_ts": 1730000000.0,          // null — журнал пуст (маркер)
  "server_tz_offset_sec": 10800,     // календарь РИГА для подписей
  "totals": {
    "requests": 42, "prompt_tokens": 123456, "fresh": 100000,
    "reused": 23456, "output_tokens": 7890,
    "prompt_ms": 12000, "decode_ms": 340000,
    "api_cost_usd": 0.123456, "api_cost_rub": 11.1,
    "energy_wh": {"gpu": 12.3, "cpu": 1.1},
    "measured_sec": 3600.0,          // делитель «средней мощности»
    "energy_rub": 0.5
  },
  "buckets": [                        // старые первые, ≤ 400 (хвост)
    {"t": 1734000000, "requests": 3, "prompt": 9000, "fresh": 7000,
     "reused": 2000, "output": 500, "gpu_wh": 1.2, "cpu_wh": 0.1,
     "measured_sec": 900.0, "api_cost_usd": 0.01}
  ],
  "by_model": [                       // top-12 по prompt+output
    {"model": "qwen…", "model_raw": "qwen…", "requests": 40,
     "prompt": 120000, "fresh": 98000, "reused": 22000, "output": 7000,
     "decode_ms": 330000, "last_ts": 1734599000.0,
     "api_cost_usd": 0.12, "active": true}
  ],
  "speeds": [                         // скользящие окна, от окна не зависят
    {"model": "…", "model_raw": "…", "requests": 40, "solo_requests": 10,
     "tps_stream": 21.5, "multi_requests": 30, "tps": 34.0,
     "active": true}
  ],
  "prices": {"label": "…", "price_in_usd": 0.6, "price_cached_usd": 0.15,
             "price_out_usd": 1.2, "usd_rub": 90.0, "tariff_rub_kwh": 6.0}
}
```

Ошибка журнала — `{"error": "stats unavailable: …"}` (клиент бросает
JSONException, как на другие ошибки сервера; «пустой журнал» — это НЕ
ошибка, а `first_ts: null`).

### Маппинг на киоск

- Java-модель — `net/StatsSnapshot` (+ вложенные `Totals`/`Bucket`/
  `ModelRow`/`SpeedRow`/`Prices`), парсер — `SnapshotParser.parseStats`
  (толстый маппинг: отсутствующие ключи → 0/null/[]/false; `first_ts`
  держит `null`).
- Запрос — `RigClient.fetchStats(window, from, to, listener)`; путь
  пинит `RigClient.statsPath` (`?window=…` либо `?window=custom&from=…
  &to=…`). Не часть poll-цикла: выборка по событию (вход на экран,
  смена периода, drill-down).
- Деньги киоск пересчитывает сам из `fresh`/`reused`/`output` с ценами
  из `prices` (`StatsMath.costUsd` — зеркало серверного `_usd_for`):
  тумблер «учитывать reused» обнуляет кэшированное слагаемое, поэтому
  цифры совпадают с дашбордом в обоих режимах, а журнал не трогается.
  «Накопительно» — префиксные суммы колонок (`StatsMath.cumulative`).
- Подписи корзин (`5 дек` / `14:05`) и колонка «последний» считаются в
  календаре РИГА (`server_tz_offset_sec`), месяцами из словаря
  (`stats_mon_1..12`) — не в календаре планшета.
- Через хаб эндпоинт разрешён (белый список выше); заголовок
  `X-Rigweb-Relay` едет автоматически (полный origin совпадает с
  привязкой — правило из «Режим через хаб»).

## GET /api/kiosk/version и /api/kiosk/apk — самообновление киоска

Пара эндпоинтов релизного каталога рига (`config.KIOSK_RELEASE_DIR`,
`server/app.py`); клиент — `net/UpdateClient`:

- `GET /api/kiosk/version` → `{"versionCode": N, "versionName": "…"}` —
  самый новый versionCode, который держит риг. Каталог или манифест
  отсутствуют → `{"versionCode": 0, "versionName": ""}` («нет
  обновления»), а не 500.
- `GET /api/kiosk/apk` → релизный APK
  (`application/vnd.android.package-archive`); пока релиз не выложен —
  404 `{"error": "no release staged"}`. Ответ несёт
  `Content-Disposition: attachment; filename="rig-web-kiosk-<версия>.apk"`
  (версия из манифеста релиза, решение пользователя 2026-12-28) — хаб
  ретранслирует этот заголовок, имя файла доезжает до клиента и по
  LAN, и через хаб.

Цикл клиента (только в активном киоск-режиме, не чаще раза в
`CHECK_INTERVAL_MS` = 10 мин): versionCode рига больше локального →
APK скачивается в cache и стейджится в приватном каталоге приложения
(`/data/data/org.rigweb.kiosk/files` — единый каталог протокола
управления демоном, C3-SEC1: пишет только приложение, root-демон
читает; общее хранилище не доверяется) как `kiosk-update.apk` (сначала
запись под временным именем, потом `rename` — демон видит только
полный файл; sidecar `kiosk-update.ver` с versionCode и URL рига
защищает от повторной загрузки, пока стейдж не выбран). Root-демон
(watcher boot-скрипта, job `kiosk-update.apk`) ставит APK молча
(`pm install -r`) и поднимает `KioskActivity` обратно; при ошибке
установки файл уезжает в `kiosk-update.apk.bad`. Привилегия установки
живёт в boot-скрипте, приложение само ничего не устанавливает.

Выбор пути хендофа (фикс C3-K4, 2026-12-28): не по доступности
каталога — приватный каталог пишется на любом устройстве, — а по
наличию root-демона. Демон считается установленным, когда на месте
легаси-скрипт `/system/etc/init.d/99rigweb-kiosk` (приложение видит
его напрямую) либо есть локальная запись об установке через Magisk
(`files/kiosk-installed/` — зеркало лаунчера
`/data/adb/service.d/99rigweb-kiosk.sh`, каталог root-only и
приложению не виден, K30). Демон есть → стейдж в приватный каталог,
как описано выше; демона нет (телефон без рута) → APK остаётся в
`cache`, и его предлагает системному установщику `UpdateApkProvider`:
экран установщика открывается при первой проверке после запуска или
по кнопке в настройках — периодический тик его не поднимает.
Прежняя проверка «каталог доступен для записи» отправляла APK
телефонов в приватный каталог, где его некому было установить, —
вместо экрана установщика получалась тишина.

## Деплой по сети (adb over Wi-Fi)

Путь доставки APK с хоста на планшет без USB (решение пользователя
2026-12-20):

1. Единоразово (USB): `adb tcpip 5555` — планшет слушает adb на :5555.
2. Путь поддерживает boot-скрипт `99rigweb-kiosk` (init.d):
   на каждом старте системы он поднимает adb-tcp (`service.adb.tcp.port
   5555`), включает Wi-Fi, ждёт `sys.boot_completed=1`, запускает киоск и
   держит демон (обновления, управление экраном, выход из киоск-режима).
   Скрипт поставляется внутри APK — трекаемая копия
   `android/rig-web-kiosk/app/src/main/assets/kiosk/99rigweb-kiosk`: при входе
   планшета в режим киоска (и при старте приложения в активном
   киоск-режиме, если установленный файл отличается от ассета) приложение
   само разворачивает скрипты в `/system/etc/init.d` через `su`
   (`sys/ScriptDeployer`) и перезапускает watcher-демон. Остальные
   привилегированные операции по-прежнему идут через файловые запросы
   демона: `su` запускается приложением только для установки скриптов.
3. Хост: `KIOSK_ADB_TARGET=<tablet-ip>:5555 ./build.sh deploy [debug|release]`
   — `adb connect`, установка `install -r`, рестарт приложения на
   планшете. Адрес планшета — личное значение, живёт только в окружении
   хоста; в трекуемых файлах его нет (правило репозитория).
4. Бинарник adb: `KIOSK_ADB` env (по умолчанию `adb` из PATH).

Безопасность: adb-tcp слушает в LAN с adbkey-аутентификацией (тот же
уровень доверия, что USB adb); для изолированного домашнего киоска
приемлемо; выключение при выходе из режима киоска сужает окно
доступности. Задокументировать в `android/rig-web-kiosk/README.md`.
## HTTPS, CA и каталог `android/rig-web-kiosk/tools/` (батч A3, 2026-12-26)

Риг может перейти на https (план 2026-12-25, шаг 4 раздела 9). Киоск
поддерживает это через зашитый в APK CA-сертификат — механизм
зафиксирован решением пользователя (план §2.3, не пересматривать).

### Сетевой конфиг (`res/xml/network_security_config.xml`)

- Подключён в `AndroidManifest.xml` (`android:networkSecurityConfig`).
  На API 24+ конфиг управляет cleartext и доверием, а атрибут
  `android:usesCleartextTraffic="true"` в манифесте игнорируется; атрибут
  оставлен для API < 24 (планшет SM-T210, Android 4.4), где система
  конфиг-файл игнорирует.
- `base-config cleartextTrafficPermitted="true"` — сохранённое поведение:
  dev-эмулятор ходит на `http://10.0.2.2:8090`, и до переключения рига на
  https киоск работает по http.
- Якоря доверия: `@raw/rigweb_ca` (CA, зашитый в APK) + `system`. Тот же
  набор в `domain-config` для домена рига. `src="user"` и любые более
  слабые модели доверия запрещены (гейт-тест `NetworkSecurityConfigTest`
  обходит все `<certificates>` в конфиге).
- Почему домен `rig.local`, а не IP рига: IP рига — персональная
  инфраструктура и в трекуемых файлах не появляется (REQUIREMENTS 6.6);
  `rig.local` входит в SAN листа (план §5). Якоря продублированы и в
  `base-config`, поэтому https валидируется для ЛЮБОГО хоста из URL
  киоска (включая IP), а не только для `rig.local`.

### Валидатор URL

Оба входа принимают `http://` и `https://` с `host[:port]`:
настройки (`SettingsActivity.normalizeUrl`) и диалог первого запуска
(`KioskActivity.normalizeBaseUrl`). Хранится и используется URL как есть
(`java.net.URL`), порт нигде не разбирается отдельно. Строки ошибок и
подсказки (`settings_url_invalid`, `settings_url_hint`,
`settings_url_dialog_hint`) в обоих словарях (EN+RU) называют обе
схемы. Тесты: `UrlValidatorTest`, `KioskUrlValidatorTest`.

### Получение CA: `android/rig-web-kiosk/tools/fetch-ca.sh`

```sh
./android/rig-web-kiosk/tools/fetch-ca.sh [rig-host]
```

- Источник хоста (первое непустое): аргумент → `$RIG_HOST` →
  `RIG_HOST=` из `deploy/deploy.conf` (только чтение). Порт:
  `$RIG_WEB_PORT` → `deploy.conf` → 8090.
- Забирает `GET /api/tls/ca` (сначала http; если порт уже говорит https —
  повтор с `-k`: забираемый сертификат и есть якорь доверия, проверка
  ещё неприменима). 404 — внятная ошибка «TLS is not configured on the
  rig — activate plan §9 step 4 first».
- Пишет PEM в `android/rig-web-kiosk/app/src/main/res/raw/rigweb_ca.pem` — файл в
  `.gitignore` (личная инфраструктура, в git не кладём).

### Плейсхолдер вместо реального CA (R1–R5)

Реальный CA-сертификат в репозиторий никогда не попадает. Но NSC
ссылается на `@raw/rigweb_ca`, поэтому APK должен собираться и без него:

- `build.sh` (сабкоманды `apk|release|lint|test|gradle`) перед сборкой
  вызывает `ensure_rigweb_ca`: если `rigweb_ca.pem` отсутствует, на его
  место копируется `android/tools/rigweb-ca-placeholder.pem` —
  self-signed заглушка (подпись «BUILD PLACEHOLDER»,
  `CN=rig-web build placeholder`, ключ утилизирован при генерации) — и
  печатается крупное предупреждение: такой APK не может доверять
  настоящему CA рига.
- Свежий клон собирается без единого шага подготовки (R1); реальный CA
  не коммитится (R2); после `fetch-ca.sh` в APK попадает настоящий CA
  (R3); сборка с плейсхолдером всегда громко предупреждает (R4);
  механизм `res/raw` + NSC-пиннинг не подменяется (R5).
- `NetworkSecurityConfigTest` (гейт в духе deploy-гардов) пинит всю
  схему: манифест ↔ NSC ↔ `.gitignore` ↔ `build.sh` ↔ плейсхолдер ↔
  `fetch-ca.sh`.

### Порядок включения (последовательность активации 2026-12-26)

Последовательность — та, что выполнена при прод-активации (решение
«минимальное окно»: до переключения риг остаётся на http, устройства
ничего не замечают):

1. **CA + лист на риге.** `RIG_WEB_TLS=1` у деплоя генерирует в
   `<RIG_DIR>/data/tls/` локальную CA (один раз, никогда не
   перегенерируется) и лист рига (SAN: hostname, его IP, `rig.local`,
   `127.0.0.1`, `localhost`; срок 10 лет). До переключения TLS-строки
   в `/etc/rig-web.env` не пишутся и сервис не рестартуется — риг
   остаётся на http (активация выполняла этот шаг отдельно; штатный
   `make deploy` с `RIG_WEB_TLS=1` делает шаги 1 и 4 за один проход —
   окно открывается сразу после рестарта деплоя, оператор должен быть
   на месте).
2. **Настоящий CA в APK.** `GET /api/tls/ca` до переключения отвечает
   404, поэтому PEM для сборки забирается по ssh (эндпоинт отдаёт тот
   же файл байт-в-байт); `android/rig-web-kiosk/tools/fetch-ca.sh` — инструмент уже
   после переключения. Файл — в gitignore-слот
   `app/src/main/res/raw/rigweb_ca.pem`, пересборка `./build.sh apk`
   (предупреждения о плейсхолдере быть не должно).
3. **Установка на все устройства.** Новый APK говорит и по http, и по
   https (NSC намеренно сохраняет cleartext), поэтому установка
   выполняется ДО переключения; устройства продолжают опрашивать риг по
   http.
4. **Запись env + рестарт (окно).** Строки
   `RIG_WEB_TLS_CERT`/`RIG_WEB_TLS_KEY` (и `RIG_WEB_AUTH_ADMIN_TOKEN`,
   если включается авторизация) — в `/etc/rig-web.env`, рестарт
   сервиса: порт переключается на https. Это окно: киоски со старыми
   http-адресами недоступны, пока им не переключат base URL.
5. **Аккаунты + секреты.** Учётки устройств создаются только ПОСЛЕ
   включения авторизации (до неё `POST /api/auth/tokens` → 404):
   веб-UI («Доступ») показывает каждый секрет один раз.
6. **Переключение base URL.** На каждом устройстве «Настройки →
   Подключение» → `https://<риг>:8090` (+ секрет устройства, либо
   сканирование QR «Доступ» — см. «QR-провижининг» ниже). На SM-T210
   (API 19) CA должен быть установлен заранее (следующий раздел),
   иначе https не пройдёт.

Откат ортогонален авторизации: закомментировать/удалить TLS-строки в
`/etc/rig-web.env` и рестартнуть — снова http; CA и лист остаются на
диске (`RIG_WEB_TLS` убрать из `deploy/deploy.conf`, чтобы следующий
деплой не вернул HTTPS).

### Планшет SM-T210 (API 19): CA ставится один раз

До Android 7 система игнорирует `network_security_config` и по умолчанию
доверяет CA, установленным пользователем. Поэтому на планшет CA ставится
ОДИН раз вручную (руты не нужны):

- штатный установщик 4.4 ждёт DER-формат: подготовьте `.cer`-копию CA
  (`openssl x509 -inform PEM -in rigweb_ca.pem -outform DER -out
  rigweb_ca.cer`) и ставьте её через «Настройки → Безопасность →
  Установить сертификат» (установить из хранилища) — диалог принимает
  DER (`.cer`), PEM он распознаёт не всегда. Окно установщика можно
  открыть и интентом (при активации окно установки открывали именно
  интентом: имя файла, «VPN and apps», кнопка OK).
- альтернатива с рут-доступом — положить CA в системный стор:
  `/system/etc/security/cacerts/<subject_hash_old>.0`, где
  `<subject_hash_old>` — хэш из `openssl x509 -subject_hash_old
  -noout` по сертификату, владелец `root:root`, права 644. Для
  домашнего киоска достаточно пользовательского стора.

Современные Android (телефоны) доверяют CA через сам APK — ничего
ставать не нужно.

### TLS 1.2+ на каждом соединении (батч K12, 2026-12-26)

Риг отдаёт https через OpenSSL 3.5 и принимает только TLS 1.2+;
платформенные `SSLSocket` на Android 4.4 (API 19) стартуют со старыми
протоколами, и рукопожатие обрывалось («Connection closed by peer» в
логкате устройства). `net/TlsSocketFactory`: каждый созданный через
фабрику сокет включает ПЕРЕСЕЧЕНИЕ платформенно поддерживаемых
протоколов с {TLSv1.3, TLSv1.2} (предпочтение 1.3); доверие не меняется
— фабрика делегирует платформенному `SSLContext.getDefault()` (системный
+ пользовательский стор + якоря NSC APK). Фабрика подключена в
единственные две точки соединения приложения (`RigClient.open`,
`UpdateClient.open`) через `HttpsURLConnection.setSSLSocketFactory`;
сломанный платформенный стек даёт `null`-фабрику — поведение
откатывается на платформенные значения по умолчанию. На современных API
пересечение равно умолчанию, их поведение не меняется.

## Мутации под авторизацией (батч V1, 2026-12-26)

Когда на риге включена авторизация (посредник `RequireAuth` из плана
2026-12-25: задан `RIG_WEB_AUTH_ADMIN_TOKEN` или существует `auth.json`),
каждая мутация (POST/PUT/PATCH/DELETE) требует валидной куки
`rigweb_session`. Мутации киоска (`POST /api/power`,
`POST /api/models/{id}/start|stop`) аутентифицируются как
**аккаунт устройства** — решение пользователя 2026-12-26, не
пересматривать.

### Аккаунт устройства: секрет, выданный один раз

- Веб-UI рига показывает секрет устройства **один раз** при создании
  аккаунта устройства; на сервере он хранится в виде sha256-хэша (по
  нему проверяется вход) и AES-256-GCM-шифротекста — ключ в отдельном
  файле `<DATA_DIR>/auth.key` (батч K15; восстановление — в разделе
  «Восстановление секрета» ниже).
- Секрет вводится один раз в новое поле настроек киоска («Подключение»,
  парольное поле: значение никогда не читается с экрана и не
  предзаполняется — только подсказка). Кнопка «Сохранить» сохраняет
  секрет вместе с URL; пустое значение стирает секрет; внутренние
  пробелы отвергаются (токен не может содержать пробелов).
- Хранение: app-private SharedPreferences (`Prefs.KEY_AUTH_SECRET`).
  Plaintext-хранение — принятая модель угроз для физического домашнего
  киоска (решение пользователя 2026-12-26). На стороне сервера права уже
  несёт токен (аккаунт устройства) — концепции per-route прав нет.

### Логин + куки (`net/AuthSession`)

1. Перед мутацией, если в памяти нет куки:
   `POST /api/auth/login {"token": "<секрет>"}`. Тело запроса никогда не
   логируется.
2. 200 → значение куки берётся из заголовка
   `Set-Cookie: rigweb_session=<...>` (разбор до `;`); если заголовка
   нет — фолбэк на сам секрет (замороженный контракт: значение куки —
   это и есть секрет аккаунта, stateless-модель).
3. Кука хранится **только в памяти** (`net/AuthSession`: никогда не
   персистится, никогда не логируется) и прикладывается к мутационным
   POST-запросам. GET-пути (`/api/kiosk/state`, `/api/kiosk/history`,
   `/api/models`) остаются без куки, как и раньше.
4. Тихий повторный логин на 401: если мутация ответила 401, кука
   сбрасывается, логин выполняется один раз, мутация повторяется
   **ровно один раз**; второй 401 — сдача (защита серверного
   рейт-лимита). Весь прогон мутации синхронизирован: две
   одновременные мутации не логируются дважды и не гонятся за кукой.
5. Смена секрета в настройках сбрасывает сессию в памяти
   (`RigClient.clearAuthSession()`), следующая мутация логинится уже
   новым секретом.

### Маппинг ошибок (UI)

| Ситуация | RigClient | Тост (общие ключи `auth_*`, EN+RU) |
|---|---|---|
| Логин 401 (неверный/отозванный секрет) | `ok=false, httpCode=401, "secret rejected"` | «Доступ отклонён — секрет отозван или неверен»; если `Prefs.authSecret` пуст — «Введите секрет устройства в настройках» |
| Логин 429 (>10 попыток в минуту) | `ok=false, httpCode=429, "login rate limited"` | «Слишком много попыток входа — подождите минуту» |
| Логин 404 | Авторизация на сервере выключена → мутация идёт **без куки** (устаревший секрет не ломает мутации против auth-off сервера) | — |
| IOException на логине | `ok=false, httpCode=0` — как любая сетевая ошибка | — |
| Мутация 401 после повтора | `ok=false, httpCode=401` | Тот же маппинг 401 |

Обе поверхности мутаций (питание в настройках, старт/стоп в
«Моделях») используют одни и те же общие ключи строк `auth_*` — дублей
по экранам нет. Сигнатура `onResult(ok, httpCode, serverError)` не
менялась — UI сам маппит 401/429 из `httpCode`. Различение «секрет не
задан» / «секрет отклонён» UI читает напрямую из `Prefs.authSecret(ctx)`
— задокументированный контракт `RigClient`.

### Запрещённые альтернативы (решение пользователя, не делать)

- Не добавлять мутации киоска в `AUTH_EXEMPT_PATHS` на сервере.
- Не делать LAN-open зеркал мутаций.

### QR-провижининг киоска (батчи K13a/K13b, 2026-12-26)

QR карточки «Доступ» кодирует `<origin>/#prov=<одноразовый код>` —
базовый URL рига плюс одноразовый код; **сам секрет в QR не
попадает**. Код выдаётся в память процесса (144 бита энтропии,
`secrets.token_urlsafe`) с TTL 10 минут — запаса достаточно, чтобы
успеть дойти до киоска (парный код для телефона живёт 60 с); свежий
код выдаётся при создании аккаунта и при каждом `reveal`.

Обмен (клиент: `net/ProvisionPayload` + `ui/ScanActivity` +
`RigClient.provision`; сервер: `POST /api/auth/provision`, TASK.md):

1. Киоск сканирует QR («Настройки» → «Подключение» → «Сканировать
   QR»). Парсер строг: принимается только origin в нижнем регистре
   `https://` (ответ обмена несёт секрет — по clear-соединению он утёк
   бы на проводе; `http://`-payload отвергается с отдельным
   сообщением), путь/query выбрасываются, код обязан быть в алфавите
   `token_urlsafe` (A-Z a-z 0-9 - _) — посторонний QR не проходит.
2. `POST {base}/api/auth/provision {"code": "<код>"}` — БЕЗ сессионной
   куки: одноразовый код и есть креденшал (роут в `AUTH_EXEMPT_PATHS`
   с комментарием). Ответ несёт секрет **один раз**:
   `200 {"secret": "<секрет>", "name": "<имя>"}` — тот самый секрет,
   что нёс ответ создания (в хранилище — его хэш и шифрованная копия).
3. Неверный, истёкший, уже использованный или отозванный код →
   `404 {"ok": false, "error": "invalid or expired provision code"}`;
   неудача считается в пер-IP лимит (более 10 в минуту → `429`).
4. При успехе базовый URL и секрет персистятся теми же сеттерами, что
   и ручное сохранение «Подключения» (та же семантика переподключения);
   при ошибке частичное состояние не персистится и сожжённый код
   автоматически не пересканируется.

Камера работает только пока открыт экран сканирования (в `onPause`
освобождается); кадры декодируются в памяти (~4 кадра/с, троттлинг
250 мс) и никогда не записываются и не сохраняются (`ui/ScanActivity`).
Обмен идёт через общий путь соединения `RigClient`, поэтому
K12-протокольная фабрика применяется и на планшете API 19.

### Восстановление секрета существующего устройства (батч K15)

`POST /api/auth/tokens/<id>/reveal` (требует сессию — мутационный роут,
защищён мидлварью по умолчанию, список исключений не меняется)
восстанавливает секрет из шифрованного хранилища и выдаёт **свежий**
одноразовый provision-код (TTL 10 мин), чтобы QR «Доступ» в диалоге
«Показать» сканировался сразу: `200 {"secret", "name",
"provision_code"}`. Расшифровка всегда сверяется с хэшем из
хранилища — чужой/битый секрет наружу не выходит; ни секрет, ни код в
журнал сервера не попадают. Учётка, созданная до введения
шифрованного хранилища (только хэш) → `409`; неизвестный или
отозванный id → `404`; потерянный `auth.key` или повреждённое
хранилище → `500` с чистой ошибкой. Сторона киоска изменений не
требует: он получает секрет тем же прогоном `/api/auth/provision`.

### Правило доставки секрета

Секрет устройства приходит на киоск только двумя путями: через камеру
(QR «Доступ», K13) или ручным вводом в поле настроек (V1). Никаких
других каналов нет и не будет: секрет никогда не передаётся
shell/adb-командами, не появляется в журналах, логах, logcat,
скриншотах и аудит-строках. Серверная сторона держит то же правило:
`server/auth.py` никогда не пишет секрет в логи (аудит-строки несут
имя/IP), киоск-сторона не логирует тело логина и значение куки
(`net/AuthSession`, `RigClient`).

### Порядок включения

1. Включить авторизацию на риге (см. «Порядок включения» в разделе
   HTTPS выше): учётки устройств создаются только ПОСЛЕ этого — до
   включения `POST /api/auth/tokens` отвечает 404.
2. Создать аккаунт устройства в веб-UI рига («Доступ») — скопировать
   секрет (показывается один раз) либо отсканировать QR «Доступ»
   прямо с киоска (K13: базовый URL + секрет без ввода).
3. Киоск → «Настройки» → «Подключение» → поле секрета устройства →
   «Сохранить» (или сканирование QR — сохранение происходит само).
4. После этого мутации работают и при включённой, и при выключенной
   авторизации на риге: с заданным секретом логин на auth-off сервере
   отвечает 404, и киоск продолжает анонимно.

TLS (раздел выше) и авторизация ортогональны: по https сервер
дополнительно помечает куку флагом `Secure` — киоску это ничего не
меняет. Сам порядок включения TLS — в «Порядок включения» выше; он от
авторизации не зависит.

## Режим через хаб (план 2026-12-27)

Киоск может опрашивать не только риг напрямую в LAN, но и публичный хаб
(релей, подпроект `vps-hub/`): риг за NAT держит исходящий туннель к VPS, а
киоск ходит к хабу как к ригу — тот же HTTP + куки-сессия. Различия —
заголовок `X-Rigweb-Relay` и белый список на стороне хаба. Серверная
часть — `server/relay.py` (нога рига) и `vps-hub/src/whitelist.rs` (хаб);
полный протокол (hello/req/res) и таблица — TASK.md («Релей через
публичный хаб»), развёртывание — [../vps-hub/README.md](../vps-hub/README.md).

### X-Rigweb-Relay: когда заголовок едет

Киоск хранит релейный токен и его привязку (`relay_token` /
`relay_origin` в `Prefs`; их устанавливает провижининг).
Заголовок `X-Rigweb-Relay: <токен>` добавляется **только** запросам, чей
нормализованный origin совпадает с привязанным `relay_origin`: сверяется
полный origin (схема + хост + явный нетиповой порт), схема и хост — без
учёта регистра. После ручной смены базового URL (поле настроек принимает
и `http://`) или сброса привязки токен никуда не утекает: на чужой
origin он не едет. Реализация — чистая статика `RigClient.relayHeader
(baseUrl, token, origin)`: JVM-тесты проверяют её без устройства.

### Белый список: что проходит через хаб

Хаб диспатчит только пути и методы белого списка (таблица D3, продублирована
на риге — `vps-hub/src/whitelist.rs` + `server/relay.py`, паритет пинит
фикстура `vps-hub/whitelist.json`):

| Метод | Путь | Примечание |
|---|---|---|
| GET | `/api/kiosk/state` | дашборд |
| GET | `/api/kiosk/history` | seed графиков |
| GET | `/api/stats` | экран «Статистика» |
| GET | `/api/models` | список стартеров |
| POST | `/api/models/<id>/start` | мутация: плюс куки-сессия |
| POST | `/api/models/<id>/stop` | мутация: плюс куки-сессия |
| POST | `/api/power` | мутация: плюс куки-сессия |
| POST | `/api/auth/login` | вход: обмен секрета на куку |
| POST | `/api/auth/provision` | провижининг (токен не нужен) |
| GET | `/api/kiosk/apk` | релизный APK (токен не нужен) |
| GET | `/api/kiosk/version` | манифест самообновления (токен не нужен) |

Всё остальное — 404, отвечает сам хаб. `/api/kiosk/apk` и
`/api/kiosk/version`, напротив, в белом списке и без токена (решение
пользователя 2026-12-28): телефон из любой сети скачивает релизный APK
через хаб (блок «Киоск (APK)» в настройках рига), а киоск в хаб-режиме
проверяет самообновление по адресу хаба — обе ноги обновлений
ретранслируются. SSE/WS-каналы через релей тоже не ходят — туннель несёт
только req/res.

Заметка (C3-SEC2 ч.2, цикл 3): зонд `GET /api/auth/status` (чип
авторизации в «Режиме») — direct-LAN-only: маршрут намеренно не вводится
в белый список, в хаб-режиме он отвечает 404 и чип держит последнее
известное состояние — осознанная деградация.

Локальные эндпоинты хаба: `/healthz` (жив ли) и `/ca` (PEM-файл CA —
ставится на киоск вручную, как CA рига).

### `relay_token` в ответе провижининга

`POST /api/auth/provision` (через хаб или напрямую ригу) может нести
необязательное поле `relay_token`. Семантика трёх состояний
(`RigClient.ProvisionAnswer`; состояния `RELAY_TOKEN_SET/CLEAR/UNCHANGED`):

- **строка** — токен сохранён вместе с привязкой: origin'ом служит адрес,
  на который отправлен обмен; с этого момента токен едет только на
  запросы к этому origin;
- **null** (или, защитно, пустая строка) — сохранённая пара стирается:
  ответ рига с выключенным релеем гасит режим через хаб;
- **поля нет** — без изменений: ответ старого рига (до плана 2026-12-27)
  обрабатывается как прежде.

Неудачный обмен (нет секрета, не-2xx) не персистит ничего — в том числе
`relay_token`: частичного состояния не бывает.

### Второй QR

Карточка «Доступ» при включённом на риге релее выдаёт **два QR**: LAN
(origin рига + одноразовый код, как прежде) и через хаб (origin хаба +
тот же код; ответ провижининга уже несёт `relay_token`). Сканирование
хаб-QR персистит базовый URL = адрес хаба, секрет и релейный токен с
привязкой к origin хаба. Откат: LAN-QR отвечает без `relay_token`
(риг с выключенным релеем отвечает `relay_token: null`) — сканирование
стирает сохранённый токен и возвращает киоск в LAN-режим.

### TLS

Хаб отдаёт только https со своим CA (`vps-hub/certs/`, раздаётся `GET /ca`):
киоск доверяет CA рига, зашитому в `network_security_config` (`res/raw`),
а CA хаба ставится на устройство отдельно — на API 19 (SM-T210) вручную
(«Настройки → Безопасность → Установить из хранилища»), как CA рига.
Парсер провижининга принимает только origin `https://` — QR хаба не
бывает clear.

