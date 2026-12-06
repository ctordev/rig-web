// Strata: engine instance state, slot grid, queue — a read-only mirror of
// what monitor.sh shows, built on the `strata.monitor` snapshot (null when
// the engine does not answer).

import {
  fmtClock,
  fmtContext,
  fmtNum,
  fmtUptime,
  type MonitorSlot,
  type MonitorWork,
  type StateSnapshot,
} from "../api";
import { Badge, Card, EmptyState, Stats, type BadgeTone } from "../components/ui";

function slotStateClass(state: string | null | undefined): string {
  switch (state) {
    case "idle":
      return "slot-idle";
    case "reading":
      return "slot-reading";
    case "decoding":
      return "slot-decoding";
    default:
      return state ? "slot-other" : "slot-idle";
  }
}

function stateTone(state: string | null | undefined): BadgeTone {
  if (state === "ready") return "ok";
  if (state === "draining") return "warn";
  return "dim";
}

function num(v: number | null | undefined, digits = 0): string {
  return fmtNum(v ?? null, digits);
}

export function Strata({ snapshot }: { snapshot: StateSnapshot | null }) {
  if (!snapshot) {
    return (
      <Card title="Strata">
        <div className="muted">ожидание данных…</div>
      </Card>
    );
  }

  const engine = snapshot.strata?.engine;
  const monitor = snapshot.strata?.monitor ?? null;

  if (!engine?.up) {
    return (
      <div className="strata">
        <Card title="Состояние инстанса">
          <EmptyState
            title="Движок остановлен"
            hint="Strata не отвечает — запустите модель на вкладке «Модели». Метрики системы на вкладке «Дашборд» продолжают собираться."
          />
          <Stats
            items={[
              { label: "state", value: engine?.state ?? "stopped" },
              { label: "модель", value: engine?.model_id ?? "—" },
            ]}
          />
        </Card>
      </div>
    );
  }

  if (!monitor) {
    return (
      <div className="strata">
        <Card
          title="Состояние инстанса"
          badge={
            <Badge tone="warn">
              движок: {engine.model_id ?? "—"}
            </Badge>
          }
        >
          <EmptyState
            title="Монитор недоступен, движок не отвечает"
            hint="monitor.sh не смог получить телеметрию (движок загружается или не отвечает на запросы). Данные обновятся, как только монитор восстановится."
          />
          <Stats
            items={[
              { label: "model_id", value: engine.model_id ?? "—" },
              { label: "state", value: engine.state },
              { label: "контекст", value: fmtContext(engine.context) },
              { label: "слоты", value: num(engine.parallel) },
            ]}
          />
        </Card>
      </div>
    );
  }

  const inst = monitor.instance ?? {};
  const model = monitor.model ?? {};
  const work: MonitorWork = monitor.work ?? {};
  const rates = monitor.rates ?? {};
  const slots: MonitorSlot[] = work.slots ?? [];

  const slotCount = work.slots_effective ?? engine.parallel ?? 16;
  const byIndex = new Map<number, MonitorSlot>();
  slots.forEach((s, i) => {
    const key = typeof s.slot === "number" ? s.slot : i;
    byIndex.set(key, s);
  });
  const cells: MonitorSlot[] = [];
  for (let i = 0; i < slotCount; i++) cells.push(byIndex.get(i) ?? { slot: i, state: "idle" });

  const activeCount = cells.filter((c) => c.state && c.state !== "idle").length;
  const uptime = fmtUptime(inst.boot_time ?? null, snapshot.ts);

  return (
    <div className="strata">
      <div className="strata-grid">
        <Card
          title="Инстанс"
          badge={<Badge tone={stateTone(inst.state)}>{inst.state ?? "—"}</Badge>}
        >
          <Stats
            items={[
              { label: "server", value: inst.server ?? "—" },
              { label: "boot time", value: fmtClock(inst.boot_time ?? null) },
              { label: "аптайм", value: uptime },
              { label: "id", value: inst.id ?? "—" },
            ]}
          />
        </Card>

        <Card title="Модель" badge={model.loaded === false ? <Badge tone="warn">не загружена</Badge> : <Badge tone="ok">загружена</Badge>}>
          <Stats
            items={[
              { label: "id", value: model.id ?? engine.model_id ?? "—" },
              { label: "контекст", value: fmtContext(model.context ?? engine.context) },
              { label: "слоты", value: `${num(work.slots_effective ?? engine.parallel)} / ${num(work.slots_requested ?? engine.parallel)}` },
            ]}
          />
        </Card>

        <Card title="Очередь" badge={<Badge tone={(work.queued ?? 0) > 0 ? "warn" : "dim"}>{num(work.queued ?? 0)} в очереди</Badge>}>
          <Stats
            items={[
              { label: "queued", value: num(work.queued) },
              { label: "waiting", value: num(work.waiting) },
              { label: "admission_rejected", value: num(work.admission_rejected) },
              { label: "active", value: num(work.active ?? activeCount) },
              { label: "занятых слотов", value: num(work.occupied_slots ?? activeCount) },
              { label: "groups", value: num(work.groups) },
              { label: "старейшее в очереди", value: work.oldest_queue_s != null ? `${num(work.oldest_queue_s, 1)} с` : "—" },
              { label: "admission limit", value: num(work.admission_limit) },
            ]}
          />
        </Card>

        <Card title="Скорость">
          <Stats
            items={[
              { label: "answer, tok/s", value: num(rates.answer_tok_s, 1) },
              { label: "prefill, tok/s", value: num(rates.prefill_tok_s, 1) },
              { label: "output всего", value: num(rates.output_tokens_server_counter) },
            ]}
          />
          <div className="hint">токены/с на слот — в сетке слотов ниже</div>
        </Card>

        <Card
          wide
          title={`Слоты (${activeCount} активных из ${slotCount})`}
          badge={
            <>
              <span className="legend-chip">
                <i style={{ background: "#7c8698" }} />idle
              </span>
              <span className="legend-chip">
                <i style={{ background: "#5b9dff" }} />reading
              </span>
              <span className="legend-chip">
                <i style={{ background: "#34d399" }} />decoding
              </span>
            </>
          }
        >
          <div className="slots-grid">
            {cells.map((c, i) => {
              const state = c.state ?? "idle";
              const active = state !== "idle";
              return (
                <div key={typeof c.slot === "number" ? c.slot : i} className={`slot-cell ${slotStateClass(state)}`}>
                  <div className="slot-head">
                    <span className="slot-num">#{typeof c.slot === "number" ? c.slot : i}</span>
                    <span className="slot-state">{state}</span>
                  </div>
                  {active ? (
                    <div className="slot-body">
                      <div className="slot-line">
                        <span className="slot-k">held</span>
                        <span className="slot-v mono">{num(c.held_tokens)} tok</span>
                      </div>
                      <div className="slot-line">
                        <span className="slot-k">tok/s</span>
                        <span className="slot-v mono">{c.tok_s != null ? num(c.tok_s, 1) : "—"}</span>
                      </div>
                      {c.request_id && (
                        <div className="slot-line">
                          <span className="slot-k">req</span>
                          <span className="slot-v mono slot-req" title={c.request_id}>{c.request_id}</span>
                        </div>
                      )}
                    </div>
                  ) : (
                    <div className="slot-body slot-body-idle">ожидание</div>
                  )}
                </div>
              );
            })}
          </div>
        </Card>
      </div>
      <div className="hint">
        источник: monitor.sh --once --json (снимок кэшируется backend-ом не чаще раза в 5 с); снимок от {fmtClock(monitor.sampled_at ?? null)}
      </div>
    </div>
  );
}
