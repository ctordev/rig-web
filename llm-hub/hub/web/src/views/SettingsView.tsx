// The settings view (vanilla settings.html + the pageSettings controller):
// the admin-gated sections — gateways (the list; the create/edit forms open
// in a modal popup, owner decision 2026-12-30), aliases and chains (the same
// modal pattern; the chain is a graphical builder: checkbox inventory +
// priority order), health and resource limits, prices, sessions, agent
// routing with class tokens, policy, toolcall rules, remote access (relay
// status + QR + rotation notes) and the LAN provisioning QR. Every mutation
// carries the CSRF header through the API client; deletes confirm first (the
// vanilla confirm() flow); results toast, modal save errors stay inside the
// modal. Contextual hints are popup windows (the Hint component), never
// inline helper text.
//
// The client-side «Интерфейс» width presets are NOT a settings section any
// more (owner directive 2026-12-31: interface options are visible to
// everyone — «все что касается интерфейса веб»): the control lives in the
// public header (components/TopBar.tsx) and reuses widthPrefs.ts as-is.
//
// Session handling (SETTINGS-PUBLIC batch, owner directive 2026-12-31,
// verbatim fragment «все что скрыто без токена должно просто скрываться»):
// this page never walls a visitor off with a login redirect. It owns ONE
// instance of the session-state machine (the useSessionState hook exported
// from TopBar, passed back down as a prop): an ALIVE session renders the
// admin sections; ANONYMOUS and DEAD render the «Конфигурация скрыта» card
// instead — the sections never mount, so their admin reads never fire (no
// skeletons, no error toasts, no redirect). Every request the page does
// send opts out of the central gate (NO_GATE below): a read that lost its
// session fails silently, and a save answering 401 reports through the
// existing humanError toast path — the server answer stays the only gate.
// Keep it that way: the page never calls the router redirect on its own,
// and a polling section must stop on the first 401 instead of retrying.
// (This view carries NO polling loops — every section loads its admin
// reads once on mount; the refresh buttons are user-driven.)

import { useCallback, useEffect, useMemo, useState, type FormEvent } from "react";
import {
  ApiError,
  createAlias,
  createGateway,
  createRoutingToken,
  deleteAlias,
  deleteGateway,
  deleteRoutingToken,
  dropSession,
  errorText,
  getAliases,
  getGateways,
  getPolicy,
  getPrices,
  getQrLan,
  getQrRelay,
  getRelayStatus,
  getRouting,
  getSettings,
  getSessions,
  getStatus,
  getToolPolicy,
  isUnauthorizedError,
  listRoutingTokens,
  putPolicy,
  putPrices,
  putRouting,
  putSettings,
  putToolPolicy,
  type RequestOptions,
  revokeOtherSessions,
  testGateway,
  updateAlias,
  updateGateway,
} from "../api/client";
import {
  adminSectionsVisible,
  forgetLogin,
  HIDDEN_CONFIG_HINT,
  HIDDEN_CONFIG_TITLE,
  hiddenConfigLoginLabel,
  type SessionState,
} from "../api/sessionState";
import type {
  AliasConfig,
  GatewayConfig,
  ModelStatus,
  PolicyResponse,
  PricesMap,
  QrLanPayload,
  QrRelayPayload,
  RelayStatusInfo,
  RoutingResponse,
  RoutingToken,
  SessionInfo,
  SettingsResponse,
  ToolPolicy,
} from "../api/types";
import { fmtInt, fmtTime } from "../format";
import {
  aliasToForm,
  buildAliasBody,
  buildChainGroups,
  buildGatewayBody,
  csvToList,
  gatewayTestText,
  hiddenModelRows,
  joinPriceKey,
  normalizeHidden,
  numOrNull,
  qualifyHidden,
  qrErrorText,
  relayStatusLine,
  splitPriceKey,
  type AliasFormValues,
  type GatewayFormValues,
} from "../logic";
import { ChainBuilder } from "../components/ChainBuilder";
import { Hint } from "../components/Hint";
import { Modal } from "../components/Modal";
import { QrImage } from "../components/QrImage";
import { TopBar, useSessionState } from "../components/TopBar";
import { toast, toastErr } from "../components/Toasts";
import { linkProps } from "../router";

/** the shared request opts of this page (SETTINGS-PUBLIC): EVERY read and
 *  mutation opts out of the central auth gate, so no request from this page
 *  can trigger the /login redirect on its own. An anonymous or dead visitor
 *  gets the «Конфигурация скрыта» card instead of the sections (their reads
 *  never fire), and a save that lost its session in between reports through
 *  the existing humanError toast path — the server answer stays the gate. */
const NO_GATE: RequestOptions = { skipAuthGate: true };

function Section({ title, hint, children }: { title: string; hint?: string; children: React.ReactNode }) {
  return (
    <section className="card">
      <h2>
        {title}
        {hint && <Hint text={hint} />}
      </h2>
      {children}
    </section>
  );
}

/** a form-field label with a popup hint: the text and the hint trigger
 *  share one row above the control (checkbox labels keep the input-first
 *  layout and wrap their text in the same .field-head span manually) */
function FieldLabel({
  text,
  hint,
  wide,
  children,
}: {
  text: string;
  hint: string;
  wide?: boolean;
  children?: React.ReactNode;
}) {
  return (
    <label className={wide ? "wide" : undefined}>
      <span className="field-head">
        {text}
        <Hint text={hint} />
      </span>
      {children}
    </label>
  );
}

export function SettingsView() {
  // the page owns ONE instance of the session-state machine (the hook
  // lives in TopBar and comes back down as a prop): the same verdict
  // drives the bar and what renders below the heading
  const session = useSessionState();
  return (
    <>
      <TopBar page="/settings" sessionState={session} />
      <main className="main">
        <h1>Настройки</h1>
        {adminSectionsVisible(session) ? (
          <>
            <GatewaysSection />
            <AliasesSection />
            <HealthSection />
            <PricesSection />
            <HiddenModelsSection />
            <SessionsSection />
            <RoutingSection />
            <PolicySection />
            <ToolPolicySection />
            <RemoteSection />
            <LanQrSection />
          </>
        ) : (
          <HiddenConfigCard state={session} />
        )}
      </main>
    </>
  );
}

/** the «Конфигурация скрыта» card (SETTINGS-PUBLIC batch, owner directive
 *  2026-12-31: «все что скрыто без токена должно просто скрываться»): the
 *  anonymous and dead visitors get ONE inline card instead of the admin
 *  sections — nothing hides behind a login wall, and the interface stays
 *  configurable without any token (the theme toggle and the width presets
 *  ride the public TopBar on every page). The login action reuses the
 *  TopBar pill wording for a dead session («Сессия истекла — войти»). */
function HiddenConfigCard({ state }: { state: SessionState }) {
  return (
    <Section title={HIDDEN_CONFIG_TITLE} hint={HIDDEN_CONFIG_HINT}>
      <div className="form-actions">
        <a className="btn btn-primary" {...linkProps("/login")}>
          {hiddenConfigLoginLabel(state) ?? "Войти"}
        </a>
      </div>
    </Section>
  );
}

// --------------------------------------------------------------- gateways

const EMPTY_GW: GatewayFormValues = {
  id: "",
  name: "",
  kind: "openai",
  baseUrl: "",
  keyFile: "",
  paid: false,
  external: false,
  enabled: true,
  allowModelStart: false,
  timeout: "",
  connectTimeout: "",
  maxInflight: "",
  weight: "",
  allowClasses: "",
  hiddenModels: [],
  // the state pair has no modal editor: a created gateway starts without
  // a rig state endpoint (startEdit carries the stored one)
  stateUrl: "",
  stateCaFile: "",
};

function GatewaysSection() {
  const [list, setList] = useState<GatewayConfig[]>([]);
  const [loaded, setLoaded] = useState(false);
  const [editing, setEditing] = useState<string | null>(null);
  const [form, setForm] = useState<GatewayFormValues>(EMPTY_GW);
  // the modal popup (owner decision 2026-12-30): both actions open it —
  // «Изменить» prefilled, «Добавить шлюз» empty; save errors stay inside
  const [modalOpen, setModalOpen] = useState(false);
  const [modalError, setModalError] = useState<string | null>(null);

  const reload = useCallback(() => {
    getGateways(NO_GATE)
      .then((l) => {
        setList(l ?? []);
        setLoaded(true);
      })
      .catch((err) => {
        if (!isUnauthorizedError(err)) toastErr(err);
      });
  }, []);

  useEffect(() => {
    reload();
  }, [reload]);

  function set<K extends keyof GatewayFormValues>(key: K, value: GatewayFormValues[K]) {
    setForm((f) => ({ ...f, [key]: value }));
  }

  function startEdit(g: GatewayConfig) {
    setForm({
      id: g.id || "",
      name: g.name || "",
      kind: g.kind || "openai",
      baseUrl: g.base_url || "",
      keyFile: g.api_key_file || "",
      paid: !!g.paid,
      external: !!g.external,
      enabled: g.enabled !== false,
      allowModelStart: !!g.allow_model_start,
      timeout: g.timeout_s !== undefined && g.timeout_s !== null ? String(g.timeout_s) : "",
      connectTimeout:
        g.connect_timeout_s !== undefined && g.connect_timeout_s !== null
          ? String(g.connect_timeout_s)
          : "",
      maxInflight:
        g.max_inflight !== undefined && g.max_inflight !== null ? String(g.max_inflight) : "",
      weight: g.weight !== undefined && g.weight !== null ? String(g.weight) : "",
      allowClasses: (g.allow_classes || []).join(", "),
      // the hidden_models list rides through a modal edit verbatim (the
      // PUT replaces the whole object): the «Скрытые модели» section is
      // its only visible editor
      hiddenModels: [...(g.hidden_models || [])],
      // the state_url/state_ca_file pair rides through the same way (the
      // PUT replaces the whole object): config-file-only fields with no
      // modal editor — dropping them here would wipe the stored rig
      // state endpoint on any gateway save (owner decision 2026-12-30)
      stateUrl: g.state_url || "",
      stateCaFile: g.state_ca_file || "",
    });
    setEditing(g.id);
    setModalError(null);
    setModalOpen(true);
  }

  function startCreate() {
    setForm(EMPTY_GW);
    setEditing(null);
    setModalError(null);
    setModalOpen(true);
  }

  function closeModal() {
    setModalOpen(false);
    setModalError(null);
    setForm(EMPTY_GW);
    setEditing(null);
  }

  function onSubmit(ev: FormEvent) {
    ev.preventDefault();
    const body = buildGatewayBody(form, editing);
    const promise = editing
      ? updateGateway(editing, body as unknown as Omit<GatewayConfig, "id">, NO_GATE)
      : createGateway(body as unknown as GatewayConfig, NO_GATE);
    promise
      .then(() => {
        toast(editing ? "Шлюз обновлён" : "Шлюз создан", "ok");
        closeModal();
        reload();
      })
      .catch((err) => setModalError(errorText(err)));
  }

  function test(id: string) {
    testGateway(id, NO_GATE)
      .then((r) => {
        if (r && r.ok) toast(gatewayTestText(id, r), "ok");
        else toast(gatewayTestText(id, r), "err");
      })
      .catch(toastErr);
  }

  function remove(g: GatewayConfig) {
    if (!window.confirm("Удалить шлюз «" + g.id + "»?")) return;
    deleteGateway(g.id, NO_GATE)
      .then(() => {
        toast("Шлюз удалён", "ok");
        if (editing === g.id) {
          setModalOpen(false);
          setModalError(null);
          setForm(EMPTY_GW);
          setEditing(null);
        }
        reload();
      })
      .catch(toastErr);
  }

  return (
    <Section
      title="Шлюзы"
      hint="Шлюзы — источники моделей: внешние OpenAI-совместимые и локальный стенд. Хаб выбирает шлюзы по цепочкам псевдонимов; выключенный шлюз из выбора исключается."
    >
      <div className="editor-list">
        {list.map((g) => {
          const flags: string[] = [];
          if (!g.enabled) flags.push("выключен");
          if (g.paid) flags.push("платный");
          if (g.external) flags.push("внешний");
          return (
            <div className="row-editor" key={g.id}>
              <span className="block-title">{g.id}</span>
              <span className="block-sub">
                {(g.name || "") +
                  " · " +
                  (g.kind || "") +
                  (g.api_key_masked ? " · ключ " + g.api_key_masked : "") +
                  (flags.length ? " · " + flags.join(", ") : "")}
              </span>
              <div className="row-actions">
                <button type="button" className="btn" onClick={() => startEdit(g)}>
                  Изменить
                </button>
                <button type="button" className="btn" onClick={() => test(g.id)}>
                  Проверить
                </button>
                <button type="button" className="btn btn-danger" onClick={() => remove(g)}>
                  Удалить
                </button>
              </div>
            </div>
          );
        })}
      </div>
      {loaded && list.length === 0 && <p className="empty">Нет данных</p>}
      <div className="form-actions">
        <button type="button" className="btn btn-primary" onClick={startCreate}>
          Добавить шлюз
        </button>
      </div>
      {modalOpen && (
        <Modal
          title={editing ? "Изменить шлюз" : "Новый шлюз"}
          sub={editing ?? undefined}
          onClose={closeModal}
        >
          {modalError && <p className="error">{modalError}</p>}
          <form className="form-grid" onSubmit={onSubmit}>
            <FieldLabel
              text="Идентификатор"
              hint="Уникальный идентификатор шлюза (строчные латинские буквы, цифры, дефис). Используется в цепочках как «шлюз/модель»; после создания не изменяется."
            >
              <input
                required
                pattern="[a-z0-9-]+"
                value={form.id}
                disabled={!!editing}
                onChange={(ev) => set("id", ev.target.value)}
              />
            </FieldLabel>
            <FieldLabel text="Название" hint="Понятное имя шлюза — отображается в карточках дашборда и в таблице состояния.">
              <input required data-autofocus value={form.name} onChange={(ev) => set("name", ev.target.value)} />
            </FieldLabel>
            <label>
              <span className="field-head">
                Тип
                <Hint text="openai — внешний OpenAI-совместимый шлюз; rig — локальный стенд Strata (список Models — активные модели рига)." />
              </span>
              <select value={form.kind} onChange={(ev) => set("kind", ev.target.value)}>
                <option value="openai">openai</option>
                <option value="rig">rig</option>
              </select>
            </label>
            <FieldLabel
              text="Базовый URL"
              hint="Адрес шлюза с версией API, например https://gateway-a.example.invalid/v1. Хаб отправляет запросы по этому адресу."
            >
              <input
                type="url"
                placeholder="https://gateway-a.example.invalid/v1"
                required
                value={form.baseUrl}
                onChange={(ev) => set("baseUrl", ev.target.value)}
              />
            </FieldLabel>
            <FieldLabel
              text="Файл ключа"
              hint="Путь к 0600-файлу с API-ключом шлюза. Ключ не хранится в конфигурации — только путь к файлу."
            >
              <input
                placeholder="/etc/llm-hub/keys/gateway-a.key"
                value={form.keyFile}
                onChange={(ev) => set("keyFile", ev.target.value)}
              />
            </FieldLabel>
            <FieldLabel
              text="Макс. запросов в работе"
              hint="Сколько запросов может выполняться параллельно; при достижении лимита шлюз исключается из выбора, пока не освободится."
            >
              <input
                type="number"
                min="1"
                placeholder="8"
                value={form.maxInflight}
                onChange={(ev) => set("maxInflight", ev.target.value)}
              />
            </FieldLabel>
            <FieldLabel
              text="Вес"
              hint="Вес шлюза для стратегии weighted: больше вес — чаще выбирается; 0 или пусто считается единицей."
            >
              <input
                type="number"
                min="0"
                placeholder="100"
                value={form.weight}
                onChange={(ev) => set("weight", ev.target.value)}
              />
            </FieldLabel>
            <FieldLabel
              text="Таймаут, с"
              hint="Сколько секунд хаб ждёт ответ шлюза (дробные значения допустимы); по истечении запрос считается ошибкой и уходит следующий по цепочке."
            >
              <input
                type="number"
                min="1"
                step="0.1"
                placeholder="120"
                value={form.timeout}
                onChange={(ev) => set("timeout", ev.target.value)}
              />
            </FieldLabel>
            <FieldLabel
              text="Таймаут подключения, с"
              hint="Сколько секунд хаб ждёт установки соединения со шлюзом."
            >
              <input
                type="number"
                min="0.1"
                step="0.1"
                placeholder="5"
                value={form.connectTimeout}
                onChange={(ev) => set("connectTimeout", ev.target.value)}
              />
            </FieldLabel>
            <FieldLabel
              text="Допустимые классы (через запятую)"
              hint="Классы агентов, которым разрешён этот шлюз; пусто — шлюз доступен всем классам. Список шлюза переопределяет общий список в «Политике»."
            >
              <input
                placeholder="scout, verify"
                value={form.allowClasses}
                onChange={(ev) => set("allowClasses", ev.target.value)}
              />
            </FieldLabel>
            <label className="check">
              <input
                type="checkbox"
                checked={form.paid}
                onChange={(ev) => set("paid", ev.target.checked)}
              />{" "}
              <span className="field-head">
                Платный
                <Hint text="Шлюз платный: его токены учитываются в стоимости запросов и могут исчерпать бюджет." />
              </span>
            </label>
            <label className="check">
              <input
                type="checkbox"
                checked={form.external}
                onChange={(ev) => set("external", ev.target.checked)}
              />{" "}
              <span className="field-head">
                Внешний
                <Hint text="Внешний шлюз: запросы к нему попадают во внешнюю статистику (доля внешних, %)." />
              </span>
            </label>
            <label className="check">
              <input
                type="checkbox"
                checked={form.enabled}
                onChange={(ev) => set("enabled", ev.target.checked)}
              />{" "}
              <span className="field-head">
                Включён
                <Hint text="Выключенный шлюз не участвует в выборе: хаб не отправляет туда запросы, но сохранённые цепочки его не теряют." />
              </span>
            </label>
            <label className="check">
              <input
                type="checkbox"
                checked={form.allowModelStart}
                onChange={(ev) => set("allowModelStart", ev.target.checked)}
              />{" "}
              <span className="field-head">
                Разрешить запуск моделей
                <Hint text="Зарезервированный флаг: хаб никогда не запускает модели на риге сам, поэтому в текущей версии флаг ни на что не влияет." />
              </span>
            </label>
            <div className="form-actions">
              <button className="btn btn-primary" type="submit">
                {editing ? "Сохранить шлюз" : "Создать шлюз"}
              </button>
              <button className="btn" type="button" onClick={closeModal}>
                Отмена
              </button>
            </div>
          </form>
        </Modal>
      )}
    </Section>
  );
}

// ---------------------------------------------------------------- aliases

const EMPTY_ALIAS: AliasFormValues = {
  id: "",
  strategy: "priority",
  chain: [],
  affinity: "auto",
  ttlIdle: "",
  ttlMax: "",
  primary: "",
};

function AliasesSection() {
  const [list, setList] = useState<AliasConfig[]>([]);
  const [loaded, setLoaded] = useState(false);
  const [gatewayList, setGatewayList] = useState<GatewayConfig[]>([]);
  const [models, setModels] = useState<ModelStatus[]>([]);
  const [form, setForm] = useState<AliasFormValues>(EMPTY_ALIAS);
  // the modal popup (owner decision 2026-12-30): «Новый псевдоним» и
  // «Изменить» открывают одно и то же окно — пустое или предзаполненное
  const [editing, setEditing] = useState<string | null>(null);
  const [modalOpen, setModalOpen] = useState(false);
  const [modalError, setModalError] = useState<string | null>(null);

  // the chain builder's selectable inventory: the models of the enabled
  // gateways (the /api/status rows the SPA already loads) + the gateway
  // list for the enabled filter
  const inventory = useMemo(() => buildChainGroups(gatewayList, models), [gatewayList, models]);

  const reload = useCallback(() => {
    getAliases(NO_GATE)
      .then((l) => {
        setList(l ?? []);
        setLoaded(true);
      })
      .catch((err) => {
        if (!isUnauthorizedError(err)) toastErr(err);
      });
    // the primary-gateway select of the form and the chain builder's
    // enabled-gateway filter: the gateway list (vanilla)
    getGateways(NO_GATE)
      .then((gws) => setGatewayList(gws ?? []))
      .catch(() => {});
    // the chain builder's inventory: the model rows of the live status
    getStatus(NO_GATE)
      .then((st) => setModels(st?.models ?? []))
      .catch(() => {});
  }, []);

  useEffect(() => {
    reload();
  }, [reload]);

  function startCreate() {
    setForm(EMPTY_ALIAS);
    setEditing(null);
    setModalError(null);
    setModalOpen(true);
  }

  function startEdit(a: AliasConfig) {
    setForm(aliasToForm(a));
    setEditing(a.id);
    setModalError(null);
    setModalOpen(true);
  }

  function closeModal() {
    setModalOpen(false);
    setModalError(null);
    setForm(EMPTY_ALIAS);
    setEditing(null);
  }

  function onSubmit(ev: FormEvent) {
    ev.preventDefault();
    const body = buildAliasBody(form, editing);
    if (!body) {
      // the client-side validation: the error stays inside the modal
      setModalError("Цепочка пуста: укажите хотя бы одну модель «шлюз/модель»");
      return;
    }
    setModalError(null);
    const promise = editing ? updateAlias(editing, body, NO_GATE) : createAlias(body, NO_GATE);
    promise
      .then(() => {
        toast(editing ? "Псевдоним обновлён" : "Псевдоним создан", "ok");
        closeModal();
        reload();
      })
      .catch((err) => setModalError(errorText(err)));
  }

  function remove(a: AliasConfig) {
    if (!window.confirm("Удалить псевдоним «" + a.id + "»?")) return;
    deleteAlias(a.id, NO_GATE)
      .then(() => {
        toast("Псевдоним удалён", "ok");
        if (editing === a.id) closeModal();
        reload();
      })
      .catch(toastErr);
  }

  return (
    <Section
      title="Псевдонимы и цепочки"
      hint="Псевдоним — имя, которым агенты запрашивают модели: цепочка «шлюз/модель» задаёт приоритет и резерв, стратегия — способ выбора внутри цепочки."
    >
      <div className="editor-list">
        {list.map((a) => (
          <div className="row-editor" key={a.id}>
            <span className="block-title">{a.id}</span>
            <span className="block-sub">
              {a.strategy +
                " · " +
                (a.chain || []).join(" → ") +
                (a.primary_gateway ? " · основной: " + a.primary_gateway : "")}
            </span>
            <div className="row-actions">
              <button type="button" className="btn" onClick={() => startEdit(a)}>
                Изменить
              </button>
              <button type="button" className="btn btn-danger" onClick={() => remove(a)}>
                Удалить
              </button>
            </div>
          </div>
        ))}
      </div>
      {loaded && list.length === 0 && <p className="empty">Нет данных</p>}
      <div className="form-actions">
        <button type="button" className="btn btn-primary" onClick={startCreate}>
          Добавить псевдоним
        </button>
      </div>
      {modalOpen && (
        <Modal
          title={editing ? "Изменить псевдоним" : "Новый псевдоним"}
          sub={editing ?? undefined}
          onClose={closeModal}
        >
          {modalError && <p className="error">{modalError}</p>}
          <form className="form-grid" onSubmit={onSubmit}>
            <FieldLabel
              text="Идентификатор"
              hint="Уникальный идентификатор псевдонима (строчные латинские буквы, цифры, дефис). Классы агентов и правила ссылаются на псевдонимы, а не на шлюзы напрямую."
            >
              <input
                required
                pattern="[a-z0-9-]+"
                value={form.id}
                disabled={!!editing}
                onChange={(ev) => setForm({ ...form, id: ev.target.value })}
              />
            </FieldLabel>
            <label>
              <span className="field-head">
                Стратегия
                <Hint text="Способ выбора внутри цепочки: priority — первая доступная модель; weighted — с учётом весов шлюзов; fastest — по текущей скорости (EWMA ток/с)." />
              </span>
              <select
                value={form.strategy}
                onChange={(ev) => setForm({ ...form, strategy: ev.target.value })}
              >
                <option value="priority">priority</option>
                <option value="weighted">weighted</option>
                <option value="fastest">fastest</option>
              </select>
            </label>
            <div className="wide chain-field">
              <span className="field-head">
                Цепочка
                <Hint text="Модели в порядке приоритета: верхняя пробзуется первой, остальные — резерв при отказе или недоступности. Порядок сохраняется в конфигурации как список «шлюз/модель»." />
              </span>
              <ChainBuilder
                chain={form.chain}
                onChange={(chain) => setForm((f) => ({ ...f, chain }))}
                inventory={inventory}
              />
            </div>
            <label>
              <span className="field-head">
                Основной шлюз
                <Hint text="Шлюз, который хаб старается выбрать первым, пока он доступен; должен присутствовать в цепочке." />
              </span>
              <select
                value={form.primary}
                onChange={(ev) => setForm({ ...form, primary: ev.target.value })}
              >
                <option value="">— не задан —</option>
                {gatewayList.map((g) => (
                  <option key={g.id} value={g.id}>
                    {g.id}
                  </option>
                ))}
              </select>
            </label>
            <label>
              <span className="field-head">
                Сессии
                <Hint text="Привязка сессий: auto — сессия закрепляется за выбранной моделью цепочки; off — следующий запрос балансируется заново." />
              </span>
              <select
                value={form.affinity}
                onChange={(ev) => setForm({ ...form, affinity: ev.target.value })}
              >
                <option value="auto">auto</option>
                <option value="off">off</option>
              </select>
            </label>
            <FieldLabel
              text="TTL простоя, с"
              hint="Сколько секунд сессия хранится без запросов, прежде чем закрепление сбрасывается; 0 — значение по умолчанию (1800 с)."
            >
              <input
                type="number"
                min="0"
                placeholder="1800"
                value={form.ttlIdle}
                onChange={(ev) => setForm({ ...form, ttlIdle: ev.target.value })}
              />
            </FieldLabel>
            <FieldLabel
              text="Макс. TTL, с"
              hint="Максимальный срок жизни закрепления сессии, даже при активности; 0 — значение по умолчанию (86400 с)."
            >
              <input
                type="number"
                min="0"
                placeholder="86400"
                value={form.ttlMax}
                onChange={(ev) => setForm({ ...form, ttlMax: ev.target.value })}
              />
            </FieldLabel>
            <div className="form-actions">
              <button className="btn btn-primary" type="submit">
                {editing ? "Сохранить псевдоним" : "Создать псевдоним"}
              </button>
              <button className="btn" type="button" onClick={closeModal}>
                Отмена
              </button>
            </div>
          </form>
        </Modal>
      )}
    </Section>
  );
}

// ------------------------------------------------- health + resource limits

type SettingsForm = Record<string, string>;

const SETTINGS_FIELDS: Array<[key: string, path: string]> = [
  ["st-probe-interval", "health.probe_interval_s"],
  ["st-probe-max-tokens", "health.probe_max_tokens"],
  ["st-probe-daily-cap", "health.probe_daily_token_cap"],
  ["st-fail-threshold", "health.fail_threshold"],
  ["st-recover-threshold", "health.recover_threshold"],
  ["st-retry-statuses", "health.retry_statuses"],
  ["st-models-refresh", "health.models_refresh_s"],
  ["st-degraded-rate", "health.degraded_error_rate_pct"],
  ["st-degraded-window", "health.degraded_window_s"],
  ["lm-max-body", "limits.max_body_bytes"],
  ["lm-read-header", "limits.read_header_timeout_s"],
  ["lm-idle", "limits.idle_timeout_s"],
  ["lm-stream-idle", "limits.stream_idle_timeout_s"],
  ["lm-stream-duration", "limits.stream_max_duration_s"],
  ["lm-stream-bytes", "limits.stream_max_bytes"],
  ["lm-sse-max", "limits.sse_clients_max"],
  ["lm-throttle-attempts", "limits.auth_throttle.attempts_per_minute"],
  ["lm-throttle-retry", "limits.auth_throttle.retry_after_s"],
];

function getPath(obj: unknown, path: string): unknown {
  let cur: unknown = obj;
  for (const part of path.split(".")) {
    if (cur === null || typeof cur !== "object") return undefined;
    cur = (cur as Record<string, unknown>)[part];
  }
  return cur;
}

/** the settings form contract, exported for the settings-form tests
 *  (web/tests/settings-form.test.mjs): the form state mirrors GET
 *  /api/settings field by field, and the save body carries EVERY field
 *  back — the server replaces the whole limits block, so a field missing
 *  from the PUT body resets to zero. That is the T-N gap (report-idle.md):
 *  a save used to drop limits.stream_idle_timeout_s and silently disable
 *  the stream idle cut. */
export function settingsFormFrom(s: SettingsResponse): SettingsForm {
  const next: SettingsForm = {};
  for (const [key, path] of SETTINGS_FIELDS) {
    const v = getPath(s, path);
    next[key] =
      v === undefined || v === null
        ? ""
        : Array.isArray(v)
          ? v.join(", ")
          : String(v);
  }
  return next;
}

/** serialize the settings form into the PUT /api/settings body; an empty
 *  input becomes 0 — for stream_idle_timeout_s 0 is the documented
 *  "disabled" value, matching the field hint. */
export function settingsPutBody(form: SettingsForm, probesEnabled: boolean) {
  return {
    health: {
      probes_enabled: probesEnabled,
      probe_interval_s: numOrNull(form["st-probe-interval"]) || 0,
      probe_max_tokens: numOrNull(form["st-probe-max-tokens"]) || 0,
      probe_daily_token_cap: numOrNull(form["st-probe-daily-cap"]) || 0,
      fail_threshold: numOrNull(form["st-fail-threshold"]) || 0,
      recover_threshold: numOrNull(form["st-recover-threshold"]) || 0,
      retry_statuses: csvToList(form["st-retry-statuses"])
        .map(Number)
        .filter((n) => Number.isFinite(n)),
      models_refresh_s: numOrNull(form["st-models-refresh"]) || 0,
      degraded_error_rate_pct: numOrNull(form["st-degraded-rate"]) || 0,
      degraded_window_s: numOrNull(form["st-degraded-window"]) || 0,
    },
    limits: {
      max_body_bytes: numOrNull(form["lm-max-body"]) || 0,
      read_header_timeout_s: numOrNull(form["lm-read-header"]) || 0,
      idle_timeout_s: numOrNull(form["lm-idle"]) || 0,
      stream_idle_timeout_s: numOrNull(form["lm-stream-idle"]) || 0,
      stream_max_duration_s: numOrNull(form["lm-stream-duration"]) || 0,
      stream_max_bytes: numOrNull(form["lm-stream-bytes"]) || 0,
      sse_clients_max: numOrNull(form["lm-sse-max"]) || 0,
      auth_throttle: {
        attempts_per_minute: numOrNull(form["lm-throttle-attempts"]) || 0,
        retry_after_s: numOrNull(form["lm-throttle-retry"]) || 0,
      },
    },
  };
}

function HealthSection() {
  const [form, setForm] = useState<SettingsForm>({});
  const [probesEnabled, setProbesEnabled] = useState(false);

  useEffect(() => {
    getSettings(NO_GATE)
      .then((s: SettingsResponse) => {
        setForm(settingsFormFrom(s));
        setProbesEnabled(!!s.health?.probes_enabled);
      })
      .catch((err) => {
        if (!isUnauthorizedError(err)) toastErr(err);
      });
  }, []);

  function onSubmit(ev: FormEvent) {
    ev.preventDefault();
    putSettings(settingsPutBody(form, probesEnabled), NO_GATE)
      .then(() => {
        toast("Настройки сохранены", "ok");
      })
      .catch(toastErr);
  }

  const field = (key: string, props: React.InputHTMLAttributes<HTMLInputElement> = {}) => (
    <input
      {...props}
      value={form[key] ?? ""}
      onChange={(ev) => setForm((f) => ({ ...f, [key]: ev.target.value }))}
    />
  );

  return (
    <Section
      title="Здоровье и ресурсы"
      hint="Зонды — периодические пробные запросы, показывающие живость шлюзов; лимиты — ограничения тела запроса, таймаутов, потока и числа SSE-клиентов."
    >
      <form className="form-grid" onSubmit={onSubmit}>
        <h3>
          Зонды
          <Hint text="Зонд — короткий пробный запрос к шлюзу: его результат показывает живость (статусы «работает/деградировал/недоступен») и обновляет список моделей." />
        </h3>
        <label className="check">
          <input
            type="checkbox"
            checked={probesEnabled}
            onChange={(ev) => setProbesEnabled(ev.target.checked)}
          />{" "}
          <span className="field-head">
            Зонды включены
            <Hint text="Выключите, чтобы не отправлять пробные запросы: статусы шлюзов будут обновляться только по реальным запросам агентов." />
          </span>
        </label>
        <FieldLabel text="Интервал зонда, с" hint="Период цикла зондов; 0 — значение по умолчанию (60 с).">
          {field("st-probe-interval", { type: "number", min: "1", step: "0.1" })}
        </FieldLabel>
        <FieldLabel text="Макс. токенов зонда" hint="Сколько токенов генерации разрешено зонду на запрос (ограничивает расход); 0 — значение по умолчанию (16).">
          {field("st-probe-max-tokens", { type: "number", min: "1" })}
        </FieldLabel>
        <FieldLabel text="Дневной лимит токенов зондов" hint="Суточная квота токенов на пробные запросы: после исчерпания зонды не отправляются до следующего дня.">
          {field("st-probe-daily-cap", { type: "number", min: "0" })}
        </FieldLabel>
        <FieldLabel text="Порог отказа" hint="Сколько подряд неудачных проверок делают шлюз «недоступен»; меньше 1 — значение по умолчанию.">
          {field("st-fail-threshold", { type: "number", min: "1" })}
        </FieldLabel>
        <FieldLabel text="Порог восстановления" hint="Сколько подряд успешных проверок возвращают шлюз в строй; меньше 1 — значение по умолчанию.">
          {field("st-recover-threshold", { type: "number", min: "1" })}
        </FieldLabel>
        <FieldLabel
          wide
          text="Статусы повтора (через запятую)"
          hint="HTTP-коды ответа, которые хаб считает временными отказами и повторяет запрос (по умолчанию 429, 500, 502, 503, 504)."
        >
          {field("st-retry-statuses", { placeholder: "429, 500, 502, 503, 504" })}
        </FieldLabel>
        <FieldLabel text="Обновление моделей, с" hint="Период обновления списка моделей шлюзов (обнаружение); 0 — значение по умолчанию.">
          {field("st-models-refresh", { type: "number", min: "0", step: "0.1" })}
        </FieldLabel>
        <FieldLabel text="Порог деградации, %" hint="Доля ошибок за окно, при которой шлюз помечается «деградировал» (жёлтый статус).">
          {field("st-degraded-rate", { type: "number", min: "0", step: "0.1" })}
        </FieldLabel>
        <FieldLabel text="Окно деградации, с" hint="Длительность окна, в котором считается доля ошибок деградации.">
          {field("st-degraded-window", { type: "number", min: "1", step: "0.1" })}
        </FieldLabel>
        <h3>
          Лимиты
          <Hint text="Ограничения приёма запросов: размер тела, таймауты, длительность и объём потока, число SSE-клиентов и троттлинг входов." />
        </h3>
        <FieldLabel text="Макс. размер тела, байт" hint="Максимальный размер тела запроса в байтах; большие запросы отклоняются.">
          {field("lm-max-body", { type: "number", min: "1" })}
        </FieldLabel>
        <FieldLabel text="Таймаут заголовков, с" hint="Сколько секунд хаб ждёт заголовки запроса от клиента.">
          {field("lm-read-header", { type: "number", min: "1", step: "0.1" })}
        </FieldLabel>
        <FieldLabel text="Таймаут простоя, с" hint="Сколько секунд соединение может простаивать без данных, прежде чем хаб его закрывает.">
          {field("lm-idle", { type: "number", min: "1", step: "0.1" })}
        </FieldLabel>
        <FieldLabel
          text="Таймаут бездействия потока, с"
          hint="Обрывает стрим при тишении апстрима; 0 — отключено; таймер сбрасывается каждым чанком."
        >
          {field("lm-stream-idle", { type: "number", min: "0", step: "0.1" })}
        </FieldLabel>
        <FieldLabel text="Макс. длительность потока, с" hint="Максимальная длительность SSE-стрима в секундах; после — поток закрывается.">
          {field("lm-stream-duration", { type: "number", min: "1" })}
        </FieldLabel>
        <FieldLabel text="Макс. размер потока, байт" hint="Максимальный объём SSE-стрима в байтах; после — поток закрывается.">
          {field("lm-stream-bytes", { type: "number", min: "1" })}
        </FieldLabel>
        <FieldLabel text="Макс. SSE-клиентов" hint="Сколько одновременно подключённых SSE-клиентов (мониторы, дашборды) допускает хаб.">
          {field("lm-sse-max", { type: "number", min: "1" })}
        </FieldLabel>
        <FieldLabel text="Попыток входа в минуту" hint="Сколько попыток входа с одного адреса в минуту допускает троттлинг авторизации.">
          {field("lm-throttle-attempts", { type: "number", min: "1" })}
        </FieldLabel>
        <FieldLabel text="Пауза после отказов, с" hint="На сколько секунд блокируется адрес после серии неудачных попыток входа.">
          {field("lm-throttle-retry", { type: "number", min: "1" })}
        </FieldLabel>
        <div className="form-actions">
          <button className="btn btn-primary" type="submit">
            Сохранить
          </button>
        </div>
      </form>
    </Section>
  );
}

// ------------------------------------------------------------------ prices

interface PriceRow {
  /** the gateway the price belongs to; "" = the default that applies to
   *  every gateway without a price of its own (owner decision
   *  2026-12-30: prices are set per model of each gateway) */
  gateway: string;
  model: string;
  inPerM: string;
  outPerM: string;
  cachePerM: string;
}

function PricesSection() {
  const [rows, setRows] = useState<PriceRow[]>([]);
  const [gwIds, setGwIds] = useState<string[]>([]);
  const [loaded, setLoaded] = useState(false);

  const reload = useCallback(() => {
    getPrices(NO_GATE)
      .then((map: PricesMap) => {
        // the stored keys split into (gateway, model): a qualified
        // «шлюз/модель» key fills the gateway selector, a bare key stays
        // the default row (the empty selector)
        const next = Object.keys(map ?? {}).map((key) => {
          const pair = splitPriceKey(key);
          return {
            gateway: pair.gateway,
            model: pair.model,
            inPerM: map[key]?.in_per_m !== undefined ? String(map[key].in_per_m) : "",
            outPerM: map[key]?.out_per_m !== undefined ? String(map[key].out_per_m) : "",
            cachePerM: map[key]?.cache_per_m !== undefined ? String(map[key].cache_per_m) : "",
          };
        });
        setRows(next);
        setLoaded(true);
      })
      .catch((err) => {
        if (!isUnauthorizedError(err)) toastErr(err);
      });
    // the gateway selector options: the configured gateways
    getGateways(NO_GATE)
      .then((gws) => setGwIds((gws ?? []).map((g) => g.id).filter((id) => id)))
      .catch(() => {});
  }, []);

  useEffect(() => {
    reload();
  }, [reload]);

  // the selector options: the configured gateways plus a gateway a row
  // references but the list no longer carries (its option stays visible)
  const gwOptions = useMemo(() => {
    const seen = new Set(gwIds);
    for (const r of rows) if (r.gateway) seen.add(r.gateway);
    return [...seen].sort();
  }, [gwIds, rows]);

  function setRow(i: number, patch: Partial<PriceRow>) {
    setRows((rs) => rs.map((r, j) => (j === i ? { ...r, ...patch } : r)));
  }

  function save() {
    const map: PricesMap = {};
    for (const r of rows) {
      const model = r.model.trim();
      if (!model) continue;
      // the qualified «шлюз/модель» key wins on the server; the empty
      // selector serializes the bare model key (the default)
      map[joinPriceKey(r.gateway, model)] = {
        in_per_m: Number(r.inPerM) || 0,
        out_per_m: Number(r.outPerM) || 0,
        cache_per_m: Number(r.cachePerM) || 0,
      };
    }
    putPrices(map, NO_GATE)
      .then(() => {
        toast("Цены сохранены", "ok");
        reload();
      })
      .catch(toastErr);
  }

  return (
    <Section
      title="Цены (USD за миллион токенов)"
      hint="Цены, по которым хаб считает стоимость запросов и бюджет: отдельно входные (prompt), выходные (completion) и кэш-токены. Строка задаёт цену для пары «шлюз/модель» — под каждую модель каждого шлюза своя; шлюз «все шлюзы» — цена по умолчанию для шлюзов без собственной цены."
    >
      <div className="editor-list">
        {rows.map((r, i) => (
          <div className="row-editor" key={i}>
            <label>
              <span className="field-head">
                Шлюз
                <Hint text="Шлюз, для которого задаётся цена. Пусто — цена по умолчанию: действует для всех шлюзов, у которых нет собственной цены; своя цена «шлюз/модель» всегда приоритетнее." />
              </span>
              <select
                value={r.gateway}
                onChange={(ev) => setRow(i, { gateway: ev.target.value })}
              >
                <option value="">все шлюзы (умолчание)</option>
                {gwOptions.map((id) => (
                  <option key={id} value={id}>
                    {id}
                  </option>
                ))}
              </select>
            </label>
            <label>
              <span className="field-head">
                Модель
                <Hint text="Идентификатор модели на выбранном шлюзе. Цена пары «шлюз/модель» приоритетнее цены по умолчанию." />
              </span>
              <input
                placeholder="модель"
                value={r.model}
                onChange={(ev) => setRow(i, { model: ev.target.value })}
              />
            </label>
            <label>
              <span className="field-head">
                $/млн вх.
                <Hint text="Цена входных (prompt) токенов в USD за миллион." />
              </span>
              <input
                type="number"
                step="0.01"
                min="0"
                value={r.inPerM}
                onChange={(ev) => setRow(i, { inPerM: ev.target.value })}
              />
            </label>
            <label>
              <span className="field-head">
                $/млн исх.
                <Hint text="Цена выходных (completion) токенов в USD за миллион." />
              </span>
              <input
                type="number"
                step="0.01"
                min="0"
                value={r.outPerM}
                onChange={(ev) => setRow(i, { outPerM: ev.target.value })}
              />
            </label>
            <label>
              <span className="field-head">
                $/млн кэш
                <Hint text="Цена кэш-чтения токенов в USD за миллион." />
              </span>
              <input
                type="number"
                step="0.01"
                min="0"
                value={r.cachePerM}
                onChange={(ev) => setRow(i, { cachePerM: ev.target.value })}
              />
            </label>
            <div className="row-actions">
              <button
                type="button"
                className="btn btn-danger"
                onClick={() => setRows((rs) => rs.filter((_, j) => j !== i))}
              >
                Убрать
              </button>
            </div>
          </div>
        ))}
      </div>
      {loaded && rows.length === 0 && <p className="empty">Нет данных</p>}
      <div className="form-actions">
        <button
          type="button"
          className="btn"
          onClick={() =>
            setRows((rs) => [...rs, { gateway: "", model: "", inPerM: "", outPerM: "", cachePerM: "" }])
          }
        >
          Добавить строку
        </button>
        <button type="button" className="btn btn-primary" onClick={save}>
          Сохранить цены
        </button>
      </div>
    </Section>
  );
}

// ------------------------------------------------------- hidden models

/** the «Скрытые модели» control (owner decision 2026-12-30): a gateway
 *  may carry several aliases of the same physical model — the checked
 *  models disappear from GET /v1/models and from the dashboard model
 *  cards, while a direct request by the exact id keeps routing. The
 *  list saves through the existing gateway write path: every changed
 *  gateway is PUT as the full object from GET /api/gateways with the
 *  hidden_models list replaced — no dedicated endpoint. */
function HiddenModelsSection() {
  const [gatewayList, setGatewayList] = useState<GatewayConfig[]>([]);
  const [models, setModels] = useState<ModelStatus[]>([]);
  // gateway id -> the checked hidden entries, qualified «шлюз/модель»
  const [hidden, setHidden] = useState<Record<string, string[]>>({});
  const [loaded, setLoaded] = useState(false);

  const reload = useCallback(() => {
    getGateways(NO_GATE)
      .then((gws) => {
        const list = gws ?? [];
        setGatewayList(list);
        // the checked state initializes from the stored lists: bare
        // entries qualify to «шлюз/модель» so every checkbox edits one
        // stable identity
        const next: Record<string, string[]> = {};
        for (const g of list) next[g.id] = qualifyHidden(g.id, g.hidden_models);
        setHidden(next);
        setLoaded(true);
      })
      .catch((err) => {
        if (!isUnauthorizedError(err)) toastErr(err);
      });
    // the current inventory: the model rows of the live status
    getStatus(NO_GATE)
      .then((st) => setModels(st?.models ?? []))
      .catch(() => {});
  }, []);

  useEffect(() => {
    reload();
  }, [reload]);

  const groups = useMemo(
    () =>
      hiddenModelRows(
        gatewayList.filter((g) => g.enabled !== false),
        buildChainGroups(gatewayList, models),
      ),
    [gatewayList, models],
  );

  function toggle(gwId: string, entry: string, checked: boolean) {
    setHidden((h) => {
      const cur = h[gwId] ?? [];
      return { ...h, [gwId]: checked ? [...cur, entry] : cur.filter((e) => e !== entry) };
    });
  }

  function save() {
    // PUT only the gateways whose checked set actually changed; the
    // comparison runs on the normalized form, so an untouched gateway
    // never rewrites its config object.
    const changed = gatewayList.filter((g) => {
      const next = normalizeHidden(hidden[g.id] ?? []);
      const prev = normalizeHidden(qualifyHidden(g.id, g.hidden_models));
      return next.length !== prev.length || next.some((v, i) => v !== prev[i]);
    });
    let chain: Promise<unknown> = Promise.resolve();
    for (const g of changed) {
      const body = { ...g, hidden_models: normalizeHidden(hidden[g.id] ?? []) };
      chain = chain.then(() => updateGateway(g.id, body, NO_GATE));
    }
    chain
      .then(() => {
        toast("Скрытые модели сохранены", "ok");
        reload();
      })
      .catch(toastErr);
  }

  return (
    <Section
      title="Скрытые модели"
      hint="Отмеченные модели исчезают из списка /v1/models и из карточек моделей на дашборде — удобно, когда шлюз предлагает несколько алиасов одной и той же физической модели. Скрытие убирает модель только из списков: запрос по точному имени продолжает работать."
    >
      {groups.map((g) => (
        <div className="chain-group" key={g.gateway}>
          <div className="block-title chain-group-title">{g.gateway}</div>
          {g.entries.map((e) => (
            <label className="check chain-entry" key={e.entry}>
              <input
                type="checkbox"
                checked={(hidden[g.gateway] ?? []).includes(e.entry)}
                onChange={(ev) => toggle(g.gateway, e.entry, ev.target.checked)}
              />{" "}
              {e.entry.startsWith(g.gateway + "/") ? e.entry.slice(g.gateway.length + 1) : e.entry}
              {!e.inCatalog && (
                <Hint text="Запись в конфигурации: модели нет в текущем списке шлюза. Снятие галочки удалит запись при сохранении." />
              )}
            </label>
          ))}
        </div>
      ))}
      {loaded && groups.length === 0 && (
        <p className="empty">Нет данных: включённые шлюзы ещё не показали список моделей.</p>
      )}
      <div className="form-actions">
        <button type="button" className="btn btn-primary" onClick={save}>
          Сохранить
        </button>
      </div>
    </Section>
  );
}

// ---------------------------------------------------------------- sessions

function SessionsSection() {
  const [list, setList] = useState<SessionInfo[]>([]);
  const [loaded, setLoaded] = useState(false);

  const reload = useCallback(() => {
    getSessions(600, NO_GATE)
      .then((l) => {
        setList(l ?? []);
        setLoaded(true);
      })
      .catch((err) => {
        if (!isUnauthorizedError(err)) toastErr(err);
      });
  }, []);

  useEffect(() => {
    reload();
  }, [reload]);

  function drop(s: SessionInfo) {
    dropSession(s.key, NO_GATE)
      .then(() => {
        toast("Сессия сброшена", "ok");
        reload();
      })
      .catch(toastErr);
  }

  // The revocation kill switch (§10.2, owner directive: «токен я задаю,
  // надо поменять - поменяю сам!»): with session_ttl_s = 0 no web
  // session expires on its own, so this button is the only admin-side
  // way to end a stolen cookie — rotating the admin token does NOT kill
  // live sessions. Every web session except the caller's own goes; the
  // listing reloads afterwards.
  function revokeOthers() {
    if (!window.confirm("Отозвать все остальные веб-сессии?")) return;
    revokeOtherSessions(NO_GATE)
      .then(() => {
        // the remembered-login flag goes through the session-state
        // module — it owns the localStorage key (never fork the
        // string); the caller's own session survives server-side
        forgetLogin();
        toast("Остальные сессии отозваны", "ok");
        reload();
      })
      .catch(toastErr);
  }

  return (
    <Section
      title="Сессии"
      hint="Активные сессии за последние 10 минут: закреплённая модель, шлюз, класс агента, счётчики запросов и токенов."
    >
      <div className="table-wrap">
        <table className="table">
          <thead>
            <tr>
              <th>Ключ</th>
              <th>Псевдоним</th>
              <th>Шлюз</th>
              <th>Модель</th>
              <th>Класс</th>
              <th className="num">Запросы</th>
              <th className="num">Токены</th>
              <th>Последняя</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {list.map((s) => (
              <tr key={s.key}>
                <td>{s.key}</td>
                <td>{s.alias || "—"}</td>
                <td>{s.gateway || "—"}</td>
                <td>{s.model || "—"}</td>
                <td>{s.agent_class || "—"}</td>
                <td className="num">{fmtInt(s.requests)}</td>
                <td className="num">{fmtInt(s.tokens)}</td>
                <td>{fmtTime(s.last_ts)}</td>
                <td>
                  <button type="button" className="btn btn-danger" onClick={() => drop(s)}>
                    Сбросить
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {loaded && list.length === 0 && <p className="empty">Нет данных</p>}
      <div className="form-actions">
        <button type="button" className="btn" onClick={reload}>
          Обновить
        </button>
        <button type="button" className="btn btn-danger" onClick={revokeOthers}>
          Отозвать остальные сессии
        </button>
        <Hint text="Отзыв убивает все веб-сессии, кроме текущей: другие устройства и угнанные cookie теряют доступ. При TTL=0 это единственный админский kill switch — смена админ-токена живые сессии не завершает." />
      </div>
    </Section>
  );
}

// ---------------------------------------------------------------- routing

interface PairRow {
  key: string;
  val: string;
}

function RoutingSection() {
  const [resolvers, setResolvers] = useState<Array<{ name: string; enabled: boolean }>>([]);
  const [aliasOptions, setAliasOptions] = useState<string[]>([]);
  const [classDefaults, setClassDefaults] = useState<PairRow[]>([]);
  const [agents, setAgents] = useState<PairRow[]>([]);
  const [tokens, setTokens] = useState<RoutingToken[]>([]);
  const [tokensLoaded, setTokensLoaded] = useState(false);
  const [tokForm, setTokForm] = useState({ id: "", class: "", file: "" });

  const reload = useCallback(() => {
    getAliases(NO_GATE)
      .then((list) => {
        setAliasOptions((list ?? []).map((a) => a.id));
        return getRouting(NO_GATE);
      })
      .then((routing: RoutingResponse) => {
        setResolvers((routing.resolvers ?? []).map((name) => ({ name, enabled: true })));
        const cd = routing.class_default_alias ?? {};
        setClassDefaults(Object.keys(cd).map((key) => ({ key, val: cd[key] })));
        const ar = routing.agent_registry ?? {};
        setAgents(Object.keys(ar).map((key) => ({ key, val: ar[key] })));
      })
      .catch((err) => {
        if (!isUnauthorizedError(err)) toastErr(err);
      });
  }, []);

  const reloadTokens = useCallback(() => {
    listRoutingTokens(NO_GATE)
      .then((l) => {
        setTokens(l ?? []);
        setTokensLoaded(true);
      })
      .catch((err) => {
        if (!isUnauthorizedError(err)) toastErr(err);
      });
  }, []);

  useEffect(() => {
    reload();
    reloadTokens();
  }, [reload, reloadTokens]);

  function move(i: number, dir: -1 | 1) {
    setResolvers((rs) => {
      const j = i + dir;
      if (j < 0 || j >= rs.length) return rs;
      const next = [...rs];
      [next[i], next[j]] = [next[j], next[i]];
      return next;
    });
  }

  function save() {
    const enabledResolvers = resolvers.filter((r) => r.enabled).map((r) => r.name);
    const classDefault: Record<string, string> = {};
    for (const r of classDefaults) {
      const k = r.key.trim();
      if (k && r.val) classDefault[k] = r.val;
    }
    const agentRegistry: Record<string, string> = {};
    for (const r of agents) {
      const k = r.key.trim();
      if (k && r.val) agentRegistry[k] = r.val;
    }
    putRouting(
      { resolvers: enabledResolvers, class_default_alias: classDefault, agent_registry: agentRegistry },
      NO_GATE,
    )
      .then(() => {
        toast("Маршрутизация сохранена", "ok");
      })
      .catch(toastErr);
  }

  function createToken(ev: FormEvent) {
    ev.preventDefault();
    createRoutingToken({
      id: tokForm.id.trim(),
      class: tokForm.class.trim(),
      token_file: tokForm.file.trim(),
    }, NO_GATE)
      .then(() => {
        toast("Токен создан", "ok");
        setTokForm({ id: "", class: "", file: "" });
        reloadTokens();
      })
      .catch(toastErr);
  }

  function removeToken(t: RoutingToken) {
    if (!window.confirm("Удалить токен «" + t.id + "»?")) return;
    deleteRoutingToken(t.id, NO_GATE)
      .then(() => {
        toast("Токен удалён", "ok");
        reloadTokens();
      })
      .catch(toastErr);
  }

  const aliasSelect = (value: string, onChange: (v: string) => void) => (
    <select value={value} onChange={(ev) => onChange(ev.target.value)} className="rt-val">
      <option value="">— не задан —</option>
      {aliasOptions.map((a) => (
        <option key={a} value={a}>
          {a}
        </option>
      ))}
    </select>
  );

  const pairRows = (
    rows: PairRow[],
    setRows: (rs: PairRow[]) => void,
  ) =>
    rows.map((r, i) => (
      <div className="row-editor" key={i}>
        <input
          className="rt-key"
          value={r.key}
          onChange={(ev) => setRows(rows.map((x, j) => (j === i ? { ...x, key: ev.target.value } : x)))}
        />
        {aliasSelect(r.val, (v) =>
          setRows(rows.map((x, j) => (j === i ? { ...x, val: v } : x))),
        )}
        <div className="row-actions">
          <button
            type="button"
            className="btn btn-danger"
            onClick={() => setRows(rows.filter((_, j) => j !== i))}
          >
            Убрать
          </button>
        </div>
      </div>
    ));

  return (
    <Section
      title="Маршрутизация агентов"
      hint="Разрешители определяют, какому псевдониму соответствует запрос агента; токены классов — файлы доступа, по которым агент получает свой класс."
    >
      <h3>
        Разрешители (порядок и включённость)
        <Hint text="Резолверы — способы сопоставить запрос с псевдонимом-уровнем: заголовок класса, заголовок уровня, класс прокси-токена, имя агента (поле user). Список применяется по порядку; пустой список отключает маршрутизацию." />
      </h3>
      <div className="editor-list">
        {resolvers.map((r, i) => (
          <div className="row-editor" key={r.name}>
            <span className="block-title">{r.name}</span>
            <label className="check">
              <input
                type="checkbox"
                checked={r.enabled}
                onChange={(ev) =>
                  setResolvers((rs) =>
                    rs.map((x, j) => (j === i ? { ...x, enabled: ev.target.checked } : x)),
                  )
                }
              />{" "}
              включён
            </label>
            <div className="row-actions">
              <button
                type="button"
                className="btn"
                disabled={i === 0}
                onClick={() => move(i, -1)}
                aria-label="выше"
              >
                ↑
              </button>
              <button
                type="button"
                className="btn"
                disabled={i === resolvers.length - 1}
                onClick={() => move(i, 1)}
                aria-label="ниже"
              >
                ↓
              </button>
            </div>
          </div>
        ))}
      </div>
      <h3>
        Класс → псевдоним
        <Hint text="Классу агента (заголовок X-Hub-Agent-Class или класс прокси-токена) сопоставлен псевдоним-уровень: запросы этого класса идут через его цепочку." />
      </h3>
      <div className="editor-list">{pairRows(classDefaults, setClassDefaults)}</div>
      <h3>
        Агент → псевдоним
        <Hint text="Имени агента (поле user в теле запроса) сопоставлен псевдоним-уровень — срабатывает резолвер user_agent." />
      </h3>
      <div className="editor-list">{pairRows(agents, setAgents)}</div>
      <div className="form-actions">
        <button
          type="button"
          className="btn"
          onClick={() => setClassDefaults((rs) => [...rs, { key: "", val: "" }])}
        >
          Добавить класс
        </button>
        <button
          type="button"
          className="btn"
          onClick={() => setAgents((rs) => [...rs, { key: "", val: "" }])}
        >
          Добавить агента
        </button>
        <button type="button" className="btn btn-primary" onClick={save}>
          Сохранить маршрутизацию
        </button>
      </div>
      <h3>
        Токены классов
        <Hint text="Прокси-токены: агент предъявляет файл токена, хаб узнаёт его класс, и дальше работает карта «Класс → псевдоним»." />
      </h3>
      <div className="table-wrap">
        <table className="table">
          <thead>
            <tr>
              <th>Идентификатор</th>
              <th>Класс</th>
              <th>Токен</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {tokens.map((t) => (
              <tr key={t.id}>
                <td>{t.id}</td>
                <td>{t.class}</td>
                <td>{t.token_masked || "…"}</td>
                <td>
                  <button type="button" className="btn btn-danger" onClick={() => removeToken(t)}>
                    Удалить
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {tokensLoaded && tokens.length === 0 && <p className="empty">Нет данных</p>}
      <form className="form-grid" onSubmit={createToken}>
        <FieldLabel text="Идентификатор" hint="Имя токена (строчные латинские буквы, цифры, дефис); по нему токен видно в списке.">
          <input
            required
            pattern="[a-z0-9-]+"
            value={tokForm.id}
            onChange={(ev) => setTokForm({ ...tokForm, id: ev.target.value })}
          />
        </FieldLabel>
        <FieldLabel text="Класс" hint="Класс агента, который получает этот токен; должен быть ключом карты «Класс → псевдоним».">
          <input
            required
            value={tokForm.class}
            onChange={(ev) => setTokForm({ ...tokForm, class: ev.target.value })}
          />
        </FieldLabel>
        <FieldLabel text="Файл токена" hint="Путь 0600-файла, который агент предъявляет при входе; хаб хранит только путь, не сам токен.">
          <input
            required
            placeholder="/etc/llm-hub/keys/verify.token"
            value={tokForm.file}
            onChange={(ev) => setTokForm({ ...tokForm, file: ev.target.value })}
          />
        </FieldLabel>
        <div className="form-actions">
          <button className="btn btn-primary" type="submit">
            Создать токен
          </button>
        </div>
      </form>
    </Section>
  );
}

// ------------------------------------------------------------------ policy

interface BudgetRow {
  scope: string;
  daily: string;
  monthly: string;
}

interface AllowRow {
  gw: string;
  classes: string;
}

function PolicySection() {
  const [gatewayIds, setGatewayIds] = useState<string[]>([]);
  const [external, setExternal] = useState(false);
  const [onExhausted, setOnExhausted] = useState("fallback");
  const [budgets, setBudgets] = useState<BudgetRow[]>([]);
  const [allowRows, setAllowRows] = useState<AllowRow[]>([]);

  useEffect(() => {
    getGateways(NO_GATE)
      .then((gws) => {
        setGatewayIds((gws ?? []).map((g) => g.id));
        return getPolicy(NO_GATE);
      })
      .then((policy: PolicyResponse) => {
        setExternal(!!policy.external_enabled);
        setOnExhausted(policy.on_exhausted || "fallback");
        setBudgets(
          (policy.budgets ?? []).map((b) => ({
            scope: b.scope,
            daily: b.daily_tokens !== undefined ? String(b.daily_tokens) : "",
            monthly: b.monthly_cost_usd !== undefined ? String(b.monthly_cost_usd) : "",
          })),
        );
        const ac = policy.allow_classes ?? {};
        setAllowRows(Object.keys(ac).map((gw) => ({ gw, classes: (ac[gw] || []).join(", ") })));
      })
      .catch((err) => {
        if (!isUnauthorizedError(err)) toastErr(err);
      });
  }, []);

  function save() {
    const budgetList = budgets
      .filter((b) => b.scope)
      .map((b) => {
        const daily = Number(b.daily);
        const monthly = Number(b.monthly);
        return {
          scope: b.scope,
          daily_tokens: Number.isFinite(daily) ? daily : 0,
          monthly_cost_usd: Number.isFinite(monthly) ? monthly : 0,
        };
      });
    const allowClasses: Record<string, string[]> = {};
    for (const r of allowRows) {
      if (!r.gw) continue;
      allowClasses[r.gw] = csvToList(r.classes);
    }
    putPolicy({
      external_enabled: external,
      on_exhausted: onExhausted,
      budgets: budgetList,
      allow_classes: allowClasses,
    }, NO_GATE)
      .then(() => {
        toast("Политика сохранена", "ok");
      })
      .catch(toastErr);
  }

  const gatewaySelect = (value: string, onChange: (v: string) => void) => (
    <select value={value} onChange={(ev) => onChange(ev.target.value)}>
      {gatewayIds.map((id) => (
        <option key={id} value={id}>
          {id}
        </option>
      ))}
    </select>
  );

  return (
    <Section
      title="Политика"
      hint="Бюджеты (токены в день, доллары в месяц) и допустимые классы: какие шлюзы доступны какому классу агентов и что делать при исчерпании бюджета."
    >
      <form className="form-grid" onSubmit={(ev) => ev.preventDefault()}>
        <label className="check">
          <input type="checkbox" checked={external} onChange={(ev) => setExternal(ev.target.checked)} />{" "}
          <span className="field-head">
            Внешние шлюзы разрешены
            <Hint text="Общий выключатель внешних шлюзов (kill-switch): выключено — запросы к внешним шлюзам не уходят." />
          </span>
        </label>
        <label>
          <span className="field-head">
            При исчерпании бюджета
            <Hint text="fallback — при исчерпании бюджета хаб продолжает пробовать остальные модели цепочки; reject — запрос отклоняется с ошибкой бюджета." />
          </span>
          <select value={onExhausted} onChange={(ev) => setOnExhausted(ev.target.value)}>
            <option value="fallback">fallback</option>
            <option value="reject">reject</option>
          </select>
        </label>
      </form>
      <h3>
        Бюджеты
        <Hint text="Лимиты на шлюз: токенов в день и долларов в месяц; при исчерпании срабатывает «При исчерпании бюджета»." />
      </h3>
      <div className="editor-list">
        {budgets.map((b, i) => (
          <div className="row-editor" key={i}>
            {gatewaySelect(b.scope, (v) =>
              setBudgets((rs) => rs.map((x, j) => (j === i ? { ...x, scope: v } : x))),
            )}
            <label>
              токенов/день
              <input
                type="number"
                min="0"
                value={b.daily}
                onChange={(ev) =>
                  setBudgets((rs) => rs.map((x, j) => (j === i ? { ...x, daily: ev.target.value } : x)))
                }
              />
            </label>
            <label>
              $/месяц
              <input
                type="number"
                step="0.01"
                min="0"
                value={b.monthly}
                onChange={(ev) =>
                  setBudgets((rs) => rs.map((x, j) => (j === i ? { ...x, monthly: ev.target.value } : x)))
                }
              />
            </label>
            <div className="row-actions">
              <button
                type="button"
                className="btn btn-danger"
                onClick={() => setBudgets((rs) => rs.filter((_, j) => j !== i))}
              >
                Убрать
              </button>
            </div>
          </div>
        ))}
      </div>
      <h3>
        Допустимые классы по шлюзам
        <Hint text="Какие классы агентов доступны этому шлюзу; список, заданный у самого шлюза в «Шлюзах», переопределяет этот." />
      </h3>
      <div className="editor-list">
        {allowRows.map((r, i) => (
          <div className="row-editor" key={i}>
            {gatewaySelect(r.gw, (v) =>
              setAllowRows((rs) => rs.map((x, j) => (j === i ? { ...x, gw: v } : x))),
            )}
            <label>
              классы (через запятую)
              <input
                value={r.classes}
                onChange={(ev) =>
                  setAllowRows((rs) => rs.map((x, j) => (j === i ? { ...x, classes: ev.target.value } : x)))
                }
              />
            </label>
            <div className="row-actions">
              <button
                type="button"
                className="btn btn-danger"
                onClick={() => setAllowRows((rs) => rs.filter((_, j) => j !== i))}
              >
                Убрать
              </button>
            </div>
          </div>
        ))}
      </div>
      <div className="form-actions">
        <button
          type="button"
          className="btn"
          onClick={() =>
            setBudgets((rs) => [...rs, { scope: gatewayIds[0] || "", daily: "", monthly: "" }])
          }
        >
          Добавить бюджет
        </button>
        <button
          type="button"
          className="btn"
          onClick={() => setAllowRows((rs) => [...rs, { gw: gatewayIds[0] || "", classes: "" }])}
        >
          Добавить шлюз
        </button>
        <button type="button" className="btn btn-primary" onClick={save}>
          Сохранить политику
        </button>
      </div>
    </Section>
  );
}

// -------------------------------------------------------------- toolpolicy

interface RuleRow {
  scope: string;
  tools: string;
  action: string;
}

function ToolPolicySection() {
  const [mode, setMode] = useState("off");
  const [onBlocked, setOnBlocked] = useState("abort");
  const [unknownTool, setUnknownTool] = useState("deny");
  const [limits, setLimits] = useState({ perRequest: "", perSessionHour: "", repeatStreak: "" });
  const [rules, setRules] = useState<RuleRow[]>([]);
  const [rulesLoaded, setRulesLoaded] = useState(false);

  useEffect(() => {
    getToolPolicy(NO_GATE)
      .then((tp: ToolPolicy) => {
        tp = tp ?? ({} as ToolPolicy);
        setMode(tp.mode || "off");
        setOnBlocked(tp.on_blocked || "abort");
        setUnknownTool(tp.unknown_tool || "deny");
        setLimits({
          perRequest: tp.limits?.per_request !== undefined ? String(tp.limits.per_request) : "",
          perSessionHour: tp.limits?.per_session_hour !== undefined ? String(tp.limits.per_session_hour) : "",
          repeatStreak: tp.limits?.repeat_streak !== undefined ? String(tp.limits.repeat_streak) : "",
        });
        setRules((tp.rules ?? []).map((r) => ({ scope: r.scope, tools: (r.tools || []).join(", "), action: r.action })));
        setRulesLoaded(true);
      })
      .catch((err) => {
        if (!isUnauthorizedError(err)) toastErr(err);
      });
  }, []);

  function save() {
    const ruleList = rules
      .map((r) => ({ scope: r.scope.trim(), tools: csvToList(r.tools), action: r.action }))
      .filter((r) => r.scope && r.tools.length > 0);
    putToolPolicy({
      mode,
      on_blocked: onBlocked,
      unknown_tool: unknownTool,
      limits: {
        per_request: numOrNull(limits.perRequest) || 0,
        per_session_hour: numOrNull(limits.perSessionHour) || 0,
        repeat_streak: numOrNull(limits.repeatStreak) || 0,
      },
      rules: ruleList,
    }, NO_GATE)
      .then(() => {
        toast("Правила сохранены", "ok");
      })
      .catch(toastErr);
  }

  return (
    <Section
      title="Правила вызова инструментов"
      hint="Контроль вызовов инструментов из потока модели: правила по областям, режимы и лимиты. observe — только журнал, enforce — применять правила."
    >
      <form className="form-grid" onSubmit={(ev) => ev.preventDefault()}>
        <label>
          <span className="field-head">
            Режим
            <Hint text="off — сквозной проход без анализа; observe — только писать журнал вызовов; enforce — применять правила и лимиты." />
          </span>
          <select value={mode} onChange={(ev) => setMode(ev.target.value)}>
            <option value="off">off</option>
            <option value="observe">observe</option>
            <option value="enforce">enforce</option>
          </select>
        </label>
        <label>
          <span className="field-head">
            При блокировке
            <Hint text="Действие при срабатывании правила deny: abort — прервать поток с ошибкой; finish — завершить поток с пометкой; strip — убрать вызов инструмента из потока." />
          </span>
          <select value={onBlocked} onChange={(ev) => setOnBlocked(ev.target.value)}>
            <option value="abort">abort</option>
            <option value="finish">finish</option>
            <option value="strip">strip</option>
          </select>
        </label>
        <label>
          <span className="field-head">
            Неизвестный инструмент
            <Hint text="Что делать, если модель вызвала инструмент, которого нет в списке запроса (галлюцинация): deny — блокировать, allow — пропустить." />
          </span>
          <select value={unknownTool} onChange={(ev) => setUnknownTool(ev.target.value)}>
            <option value="deny">deny</option>
            <option value="allow">allow</option>
          </select>
        </label>
        <FieldLabel text="Лимит на запрос" hint="Сколько вызовов инструментов разрешено на один запрос; 0 блокирует все вызовы.">
          <input
            type="number"
            min="0"
            placeholder="50"
            value={limits.perRequest}
            onChange={(ev) => setLimits({ ...limits, perRequest: ev.target.value })}
          />
        </FieldLabel>
        <FieldLabel text="Лимит на сессию, в час" hint="Сколько вызовов инструментов разрешено сессии в час; 0 — без ограничения.">
          <input
            type="number"
            min="0"
            placeholder="500"
            value={limits.perSessionHour}
            onChange={(ev) => setLimits({ ...limits, perSessionHour: ev.target.value })}
          />
        </FieldLabel>
        <FieldLabel text="Повтор подряд" hint="Сколько одинаковых вызовов подряд допускаются, прежде чем правило их остановит; 0 — без ограничения.">
          <input
            type="number"
            min="0"
            placeholder="5"
            value={limits.repeatStreak}
            onChange={(ev) => setLimits({ ...limits, repeatStreak: ev.target.value })}
          />
        </FieldLabel>
      </form>
      <h3>
        Правила
        <Hint text="Строка правила: область («*» — все, или «класс:», «шлюз:», «модель:», «псевдоним:»), инструменты (шаблоны через запятую: точное имя, префикс* или *суффикс) и действие." />
      </h3>
      <div className="editor-list">
        {rules.map((r, i) => (
          <div className="row-editor" key={i}>
            <label>
              область
              <input
                placeholder="* или класс:scout"
                value={r.scope}
                onChange={(ev) => setRules((rs) => rs.map((x, j) => (j === i ? { ...x, scope: ev.target.value } : x)))}
              />
            </label>
            <label className="wide">
              инструменты (через запятую, шаблоны *)
              <input
                value={r.tools}
                onChange={(ev) => setRules((rs) => rs.map((x, j) => (j === i ? { ...x, tools: ev.target.value } : x)))}
              />
            </label>
            <label>
              действие
              <select
                value={r.action}
                onChange={(ev) => setRules((rs) => rs.map((x, j) => (j === i ? { ...x, action: ev.target.value } : x)))}
              >
                {["allow", "deny", "filter_request"].map((a) => (
                  <option key={a} value={a}>
                    {a}
                  </option>
                ))}
              </select>
            </label>
            <div className="row-actions">
              <button
                type="button"
                className="btn btn-danger"
                onClick={() => setRules((rs) => rs.filter((_, j) => j !== i))}
              >
                Убрать
              </button>
            </div>
          </div>
        ))}
      </div>
      {rulesLoaded && rules.length === 0 && <p className="empty">Нет данных</p>}
      <div className="form-actions">
        <button
          type="button"
          className="btn"
          onClick={() => setRules((rs) => [...rs, { scope: "", tools: "", action: "deny" }])}
        >
          Добавить правило
        </button>
        <button type="button" className="btn btn-primary" onClick={save}>
          Сохранить правила
        </button>
      </div>
    </Section>
  );
}

// ------------------------------------------------------------------ remote

function RemoteSection() {
  const [relay, setRelay] = useState<string | null>(null);
  const [relayPayload, setRelayPayload] = useState<QrRelayPayload | null>(null);
  const [qrError, setQrError] = useState<string | null>(null);
  // GET /api/qr/relay answered 404 not_found: the relay is not configured —
  // a normal disabled state, NOT an error (the status line above already
  // reports «ретранслятор: …»): the QR block hides behind a neutral muted
  // hint instead of a red message (owner request: no red styling for the
  // disabled-relay state)
  const [relayMissing, setRelayMissing] = useState(false);

  const loadStatus = useCallback(() => {
    getRelayStatus(NO_GATE)
      .then((r: RelayStatusInfo) => setRelay(relayStatusLine(r)))
      .catch((err) => {
        setRelay(
          "ретранслятор: " +
            (err instanceof ApiError && err.code === "not_found" ? "не настроен" : "нет данных"),
        );
      });
  }, []);

  const loadQr = useCallback(() => {
    setQrError(null);
    getQrRelay(NO_GATE)
      .then((p: QrRelayPayload) => {
        setRelayPayload(p);
        setRelayMissing(false);
      })
      .catch((err) => {
        if (err instanceof ApiError && err.code === "not_found") {
          setRelayPayload(null);
          setRelayMissing(true);
          return;
        }
        setRelayMissing(false);
        setQrError(qrErrorText(err));
      });
  }, []);

  useEffect(() => {
    loadStatus();
    loadQr();
  }, [loadStatus, loadQr]);

  return (
    <Section
      title="Удалённый доступ"
      hint="QR-код для подключения монитора через внешний ретранслятор: приложение сканирует код и получает адрес туннеля и токен."
    >
      <div className="status-line">{relay ?? "…"}</div>
      <div className="qr-row">
        {relayMissing ? (
          <p className="muted">QR-код недоступен, пока ретранслятор не настроен.</p>
        ) : (
          <div className="qr-box">
            {qrError ? (
              <p className="error">{qrError}</p>
            ) : (
              <QrImage payload={relayPayload} alt="QR-код удалённого доступа" />
            )}
          </div>
        )}
        <div className="rotate-notes">
          <h3>
            Смена общего токена
            <Hint text="Токен ретранслятора и токен монитора — одно значение: замена в двух местах меняет оба плеча сразу." />
          </h3>
          <ol>
            <li>
              Сгенерируйте новый токен и запишите его в файл монитора хаба
              (<code>monitor_token_file</code>) — это хранилище общего токена.
            </li>
            <li>
              Замените тот же токен в конфигурации ретранслятора (внешняя
              инфраструктура, вне этого репозитория) и перезапустите
              ретранслятор по его процедуре.
            </li>
            <li>
              Перезапустите хаб (<code>systemctl restart llm-hub</code>).
            </li>
            <li>
              Проверьте состояние туннеля: статус ниже должен показать
              «подключено»; переподключите приложение-монитор по новому QR.
            </li>
          </ol>
        </div>
      </div>
      <div className="form-actions">
        <button
          type="button"
          className="btn"
          onClick={() => {
            loadStatus();
            loadQr();
          }}
        >
          Обновить
        </button>
      </div>
    </Section>
  );
}

function LanQrSection() {
  const [payload, setPayload] = useState<QrLanPayload | null>(null);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(() => {
    setError(null);
    getQrLan(NO_GATE)
      .then((p: QrLanPayload) => setPayload(p))
      .catch((err) => setError(qrErrorText(err)));
  }, []);

  useEffect(() => {
    load();
  }, [load]);

  return (
    <Section
      title="QR для локальной сети"
      hint="QR-код для приложения-монитора в локальной сети: прямой профиль, адрес берётся из заголовка браузера."
    >
      <div className="qr-row">
        <div className="qr-box">
          {error ? (
            <p className="error">{error}</p>
          ) : (
            <QrImage payload={payload} alt="QR-код локального подключения" />
          )}
        </div>
      </div>
      <div className="form-actions">
        <button type="button" className="btn" onClick={load}>
          Обновить
        </button>
      </div>
    </Section>
  );
}
