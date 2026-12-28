// Settings tab: the RIG_WEB_* section editor over GET/PUT /api/settings
// (server/settings_api.py). Items arrive grouped by category; every row shows
// its source (saved/env/default) and, when editable, when the value takes
// effect (runtime/restart). Locked rows carry the server's English
// locked_reason in a tooltip. Every row also carries a muted per-key help
// line (settings.help.<ENV_NAME> in the dictionaries): what the key does,
// why it exists, its units — always visible, because the units must be
// readable at a glance and touch devices cannot hover. Each row stacks
// vertically — key + badges, value/editor, help — so a tall help text never
// leaves a short value hanging opposite it. Editing is
// click-to-edit per row with inline validation (settingsLogic mirrors the
// server rules); the save sends only the dirty keys and re-fetches the list
// afterwards — the server stays the truth for sources, defaults and the
// applied/restart split. At the top of the view sits the «Интерфейс» card:
// the client-side content-width presets — the global default plus optional
// per-tab overrides (widthPrefs.ts), applied immediately — not part of the
// server section.
// Every block of the tab — «Интерфейс», «Доступ», «Хаб (релей)», «Киоск
// (APK)» and each category card — is a collapsible spoiler (SettingsBlock
// below, sectionPrefs.ts): default collapsed, the open/closed choice
// persists in localStorage. A collapsed header keeps the changes visible: a
// category carries its unsaved-edits counter, «Интерфейс» the active global
// width preset, «Хаб (релей)» the relay state badge, «Киоск (APK)» the
// staged release version; an open header is exactly the plain card head of
// before. «Доступ» (AccessCard) sits right after «Интерфейс»: the whole
// block — header included — renders only where authorization is enabled,
// the same gate the card carries internally.

import { useCallback, useEffect, useMemo, useState, type ReactNode } from "react";
import {
  errorText,
  fetchKioskVersion,
  fetchRelayStatus,
  fetchSettings,
  saveSettings,
  type KioskRelease,
  type RelayStatus,
  type SettingsItem,
  type SettingsSaveResponse,
  type SettingsSource,
} from "../api";
import { authUiEnabled, useAuthStatus } from "../authStatus";
import { AccessCard } from "../components/AccessCard";
import { Badge } from "../components/ui";
import { useGuardedFetch } from "../components/useGuardedFetch";
import { t, tPlural, useLang } from "../i18n";
import { HubSection } from "./HubSection";
import { hubView } from "./hubStatus";
import { KioskSection } from "./KioskSection";
import { releaseView } from "./kioskRelease";
import {
  collectChanges,
  groupSettings,
  isRowDirty,
  validateSettingValue,
  type SettingError,
} from "./settingsLogic";
import {
  ACCESS_SECTION_ID,
  HUB_SECTION_ID,
  IFACE_SECTION_ID,
  isSectionOpen,
  KIOSK_SECTION_ID,
  loadSections,
  saveSection,
  type SectionState,
} from "./sectionPrefs";
import {
  applyWidthForTab,
  loadWidths,
  saveWidths,
  tabWidthInput,
  WIDTH_PRESETS,
  type WidthPref,
  type WidthsState,
} from "./widthPrefs";

// the validation codes of settingsLogic map to dictionary keys here — the
// logic module stays i18n-free (a text built there would bypass t())
const ERROR_KEYS: Record<SettingError, string> = {
  empty: "settings.errEmpty",
  notInteger: "settings.errInteger",
  belowMin: "settings.errMin",
  aboveMax: "settings.errMax",
  notNumber: "settings.errNumber",
  notPositive: "settings.errPositive",
  notInChoices: "settings.errChoice",
  unsupported: "settings.errUnsupported",
};

// the seven contract categories; an unknown one from a future backend renders
// under its raw id instead of a broken key lookup
const CATEGORY_KEYS: Record<string, string> = {
  engine: "settings.categories.engine",
  paths: "settings.categories.paths",
  timing: "settings.categories.timing",
  usage: "settings.categories.usage",
  features: "settings.categories.features",
  security: "settings.categories.security",
  meta: "settings.categories.meta",
};

const SOURCE_KEYS: Record<SettingsSource, string> = {
  saved: "settings.sourceSaved",
  env: "settings.sourceEnv",
  default: "settings.sourceDefault",
};

const SOURCE_TONES: Record<SettingsSource, "accent" | "info" | "dim"> = {
  saved: "accent",
  env: "info",
  default: "dim",
};

/** the localized validation text of one failure (the bounds and the choices
 *  ride in the item, so the messages stay data-driven) */
function errorLabel(item: SettingsItem, err: SettingError): string {
  switch (err) {
    // belowMin/aboveMax only occur when the bound exists (validateSettingValue
    // checks null before comparing), so the assertions never hide a null
    case "belowMin":
      return t("settings.errMin", { min: item.min as number });
    case "aboveMax":
      return t("settings.errMax", { max: item.max as number });
    case "notInChoices":
      return t("settings.errChoice", { choices: (item.choices ?? []).join(" | ") });
    default:
      return t(ERROR_KEYS[err]);
  }
}

/** the inclusive bounds as a language-neutral hint under the edit input */
function boundsHint(item: SettingsItem): string | null {
  if (item.min !== null && item.max !== null) return `${item.min} … ${item.max}`;
  if (item.min !== null) return `≥ ${item.min}`;
  if (item.max !== null) return `≤ ${item.max}`;
  return null;
}

interface RowProps {
  item: SettingsItem;
  draft: string | undefined;
  editing: boolean;
  onEdit: () => void;
  /** close the editor, keep the draft (the save sends it later) */
  onDone: () => void;
  /** drop the draft back to the loaded value and close the editor */
  onReset: () => void;
  onDraft: (value: string) => void;
}

function SettingRow({ item, draft, editing, onEdit, onDone, onReset, onDraft }: RowProps) {
  const dirty = isRowDirty(item, draft);
  const error = item.editable && draft !== undefined ? validateSettingValue(item, draft) : null;
  // the pending draft replaces the loaded value in the cell once changed, so
  // an unsaved edit stays visible before the save button is pressed
  const shown = dirty && draft !== undefined ? draft : item.value;
  const bounds = boundsHint(item);
  // the per-key help line (what/why/units); t() reads an unknown key as the
  // key itself, so a backend key missing from the dictionaries renders no
  // line instead of a raw key path
  const helpKey = `settings.help.${item.key}`;
  const help = t(helpKey);

  return (
    <div className={`settings-row${dirty ? " settings-row-dirty" : ""}`}>
      {/* line 1: the key and its badges share one inline row */}
      <div className="settings-keyrow">
        <div className="settings-key mono">{item.key}</div>
        <div className="settings-badges">
          <Badge tone={SOURCE_TONES[item.source] ?? "dim"}>
            {t(SOURCE_KEYS[item.source] ?? "settings.sourceDefault")}
          </Badge>
          {item.editable && (item.apply === "runtime" || item.apply === "restart") && (
            <Badge tone={item.apply === "runtime" ? "ok" : "warn"}>
              {t(item.apply === "runtime" ? "settings.applyRuntime" : "settings.applyRestart")}
            </Badge>
          )}
          {!item.editable && (
            <span
              className="settings-lock"
              data-tip={t("settings.lockTip", { reason: item.locked_reason ?? "" })}
              aria-label={t("settings.lockTip", { reason: item.locked_reason ?? "" })}
            >
              <svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                <rect x="5" y="11" width="14" height="9" rx="2" />
                <path d="M8 11V7a4 4 0 0 1 8 0v4" />
              </svg>
            </span>
          )}
        </div>
      </div>
      {/* line 2: the value (display mode) or the editor */}
      <div className="settings-valcell">
        {editing ? (
          <div className="settings-edit">
            {item.type === "enum" && item.choices !== null ? (
              <select
                className="field settings-input"
                value={draft ?? item.value}
                onChange={(e) => onDraft(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === "Enter" || e.key === "Escape") onDone();
                }}
                aria-label={t("settings.valueAria", { key: item.key })}
                autoFocus
              >
                {item.choices.map((c) => (
                  <option key={c} value={c}>
                    {c}
                  </option>
                ))}
              </select>
            ) : (
              <input
                className={`field settings-input mono${error !== null ? " settings-input-err" : ""}`}
                type="text"
                inputMode={item.type === "float" ? "decimal" : item.type === "int" ? "numeric" : "text"}
                value={draft ?? item.value}
                onChange={(e) => onDraft(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === "Enter" || e.key === "Escape") onDone();
                }}
                aria-label={t("settings.valueAria", { key: item.key })}
                aria-invalid={error !== null}
                autoFocus
              />
            )}
            <div className="settings-editbtns">
              <button type="button" className="btn btn-sm" onClick={onDone}>
                {t("settings.done")}
              </button>
              {dirty && (
                <button type="button" className="btn btn-sm" onClick={onReset}>
                  {t("settings.resetRow")}
                </button>
              )}
            </div>
            {error !== null ? (
              <div className="settings-rowerr">{errorLabel(item, error)}</div>
            ) : bounds !== null ? (
              <div className="hint settings-bounds">{bounds}</div>
            ) : null}
          </div>
        ) : (
          <div className="settings-val">
            {item.editable ? (
              <button
                type="button"
                className={`settings-value mono${dirty ? " settings-value-dirty" : ""}`}
                onClick={onEdit}
                data-tip={t("settings.editTip")}
                aria-label={t("settings.editAria", { key: item.key })}
              >
                {/* an empty value still needs a visible, clickable target */}
                {shown === "" ? "—" : shown}
              </button>
            ) : (
              <span className="settings-value settings-value-locked mono">
                {item.value === "" ? "—" : item.value}
              </span>
            )}
            {item.default !== "" && item.value !== item.default && (
              <span className="settings-default mono">{t("settings.defaultHint", { value: item.default })}</span>
            )}
            {/* a closed-but-invalid draft keeps its error visible: the save
                button is blocked while this row is dirty, so the user must
                see which row is wrong and why without reopening the editor */}
            {error !== null && <div className="settings-rowerr">{errorLabel(item, error)}</div>}
          </div>
        )}
      </div>
      {/* line 3: the help hint — full row width under the value */}
      {help !== helpKey && <div className="settings-help">{help}</div>}
    </div>
  );
}

interface BlockProps {
  /** the stable block id: the storage key in sectionPrefs, also a data hook */
  id: string;
  title: string;
  /** the collapsed-header note (a dirty-edits counter, a width summary);
   *  hidden while the block is open — an open header is exactly today's */
  note?: ReactNode;
  open: boolean;
  onToggle: (open: boolean) => void;
  children: ReactNode;
}

/** one collapsible settings block: a card whose header toggles the body.
 *  Native <details>/<summary>: keyboard operable (Enter/Space) and labelled
 *  for screen readers without extra wiring — the title is the summary's
 *  accessible name and the expanded state rides the native semantics (the
 *  same pattern as the Disclosure component in ui.tsx). Expanded, the card
 *  renders exactly like a plain one (the summary takes the place of the old
 *  card head, the body div wraps the rows, same classes); collapsed, only
 *  the header plus its note remain. */
function SettingsBlock({ id, title, note, open, onToggle, children }: BlockProps) {
  return (
    <section className="card settings-block" data-section={id}>
      <details open={open} onToggle={(e) => onToggle(e.currentTarget.open)}>
        <summary className="card-head settings-block-head">
          <h2 className="card-title settings-block-title">
            {/* the caret: points right when collapsed, down when open (CSS) */}
            <svg
              className="settings-block-caret"
              viewBox="0 0 24 24"
              width="14"
              height="14"
              fill="none"
              stroke="currentColor"
              strokeWidth="2"
              strokeLinecap="round"
              strokeLinejoin="round"
              aria-hidden
            >
              <polyline points="6 9 12 15 18 9" />
            </svg>
            {title}
          </h2>
          {!open && note !== undefined && (
            /* the same badge slot a plain Card head would render */
            <div className="card-badge">{note}</div>
          )}
        </summary>
        <div className="settings-block-body">{children}</div>
      </details>
    </section>
  );
}

export interface SettingsProps {
  /** the active tab id: a width change re-applies the effective preset for it */
  activeTab: string;
  /** the nav tabs in display order (App owns the list, comfy included — the
   *  same list the navigation renders); the settings tab itself is excluded
   *  from the width rows here */
  widthTabs: { id: string; labelKey: string }[];
}

export function Settings({ activeTab, widthTabs }: SettingsProps) {
  // the subscription re-renders the whole view on a language switch; every
  // label below resolves through t() at render time
  useLang();
  const [items, setItems] = useState<SettingsItem[] | null>(null);
  const [loadErr, setLoadErr] = useState<string | null>(null);
  const [drafts, setDrafts] = useState<Record<string, string>>({});
  const [editing, setEditing] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const [saveErr, setSaveErr] = useState<string | null>(null);
  const [toast, setToast] = useState<SettingsSaveResponse | null>(null);
  // the «Интерфейс» section is client-side only: the global preset and the
  // per-tab overrides apply to <html> immediately and survive reloads
  // through localStorage (widthPrefs.ts), independently of the settings API
  const [widths, setWidths] = useState<WidthsState>(() => loadWidths());
  // the spoiler state of every block (which ones the user left open) from
  // localStorage (sectionPrefs.ts); a missing entry reads as collapsed, so a
  // never-seen block — including a new server category — starts closed
  const [sections, setSections] = useState<SectionState>(() => loadSections());
  // the «Хаб (релей)» block: the relay status is its own fetch — a separate
  // endpoint with its own failure mode. A failed refresh keeps the last known
  // status (the AccessCard degradation: a flaky poll never blanks the block);
  // the error surfaces only when nothing arrived yet (hubStatus.ts decides)
  const [relay, setRelay] = useState<RelayStatus | null>(null);
  const [relayErr, setRelayErr] = useState<string | null>(null);
  const [relayBusy, setRelayBusy] = useState(false);
  // the «Киоск (APK)» block: the staged release manifest is its own fetch,
  // same degradation as the relay status above (a failed refresh keeps the
  // last known manifest; kioskRelease.ts decides what the block shows)
  const [kioskRelease, setKioskRelease] = useState<KioskRelease | null>(null);
  const [kioskErr, setKioskErr] = useState<string | null>(null);
  const [kioskBusy, setKioskBusy] = useState(false);
  // the «Доступ» block follows «Интерфейс» and renders only where
  // authorization is enabled. The gate reads the same shared status store
  // AccessCard itself watches (authStatus.ts), so both see one answer; the
  // block-level gate exists so the collapsed header hides too, not just the
  // card body (the internal gate in AccessCard keeps the component safe for
  // standalone use)
  const accessEnabled = authUiEnabled(useAuthStatus());

  /** one write path for every block toggle: persist the choice, then render
   *  from the stored state (the merge-write pattern of widthPrefs) */
  const toggleSection = useCallback((id: string, open: boolean) => {
    setSections(saveSection(id, open));
  }, []);

  /** one write path for every width control: persist the partial, then keep
   *  the data-width attribute in sync with the effective preset of the
   *  active tab (a per-tab override becomes visible when that tab is opened —
   *  App re-applies it on every switch) */
  const changeWidth = useCallback(
    (partial: Record<string, WidthPref | null>) => {
      const next = saveWidths(partial);
      setWidths(next);
      applyWidthForTab(next, activeTab);
    },
    [activeTab],
  );

  const { load } = useGuardedFetch(async (signal, isCurrent) => {
    try {
      const res = await fetchSettings({ signal });
      if (!isCurrent()) return;
      setItems(Array.isArray(res.items) ? res.items : []);
      setLoadErr(null);
    } catch (e) {
      if (isCurrent()) setLoadErr(errorText(e));
    }
  });

  useEffect(() => {
    void load();
  }, [load]);

  // skipIfBusy: the refresh button may be pressed while a fetch is in
  // flight — the second press is dropped instead of overlapping two runs
  const { load: loadRelay } = useGuardedFetch(
    async (signal, isCurrent) => {
      setRelayBusy(true);
      try {
        const s = await fetchRelayStatus({ signal });
        if (!isCurrent()) return;
        setRelay(s);
        setRelayErr(null);
      } catch (e) {
        if (isCurrent()) setRelayErr(errorText(e));
      } finally {
        setRelayBusy(false);
      }
    },
    { skipIfBusy: true },
  );

  useEffect(() => {
    void loadRelay();
  }, [loadRelay]);

  // skipIfBusy: the refresh button may be pressed while a fetch is in
  // flight — the second press is dropped instead of overlapping two runs
  const { load: loadKiosk } = useGuardedFetch(
    async (signal, isCurrent) => {
      setKioskBusy(true);
      try {
        const r = await fetchKioskVersion({ signal });
        if (!isCurrent()) return;
        setKioskRelease(r);
        setKioskErr(null);
      } catch (e) {
        if (isCurrent()) setKioskErr(errorText(e));
      } finally {
        setKioskBusy(false);
      }
    },
    { skipIfBusy: true },
  );

  useEffect(() => {
    void loadKiosk();
  }, [loadKiosk]);

  const groups = useMemo(() => (items === null ? [] : groupSettings(items)), [items]);

  const changes = useMemo(() => (items === null ? {} : collectChanges(items, drafts)), [items, drafts]);
  const dirtyCount = Object.keys(changes).length;

  // unsaved edits per category: a collapsed header carries its count, so the
  // changes stay visible while the block is closed (the toolbar badge keeps
  // the global total)
  const dirtyByCategory = useMemo(() => {
    const counts: Record<string, number> = {};
    if (items === null) return counts;
    for (const item of items) {
      if (isRowDirty(item, drafts[item.key])) {
        counts[item.category] = (counts[item.category] ?? 0) + 1;
      }
    }
    return counts;
  }, [items, drafts]);

  // a dirty row with an invalid draft blocks the save: the server would
  // answer 400 for the whole batch (it is all-or-nothing)
  const invalidDirtyCount = useMemo(() => {
    if (items === null) return 0;
    let n = 0;
    for (const item of items) {
      const d = drafts[item.key];
      if (d !== undefined && isRowDirty(item, d) && validateSettingValue(item, d) !== null) n += 1;
    }
    return n;
  }, [items, drafts]);

  const canSave = items !== null && dirtyCount > 0 && invalidDirtyCount === 0 && !saving;

  // the «Хаб» state chip: computed once so the collapsed header note and
  // the body never disagree (both render the same Badge from hubView)
  const hub = hubView(relay, relayErr);

  // the «Киоск» badge: same one-computation rule as the «Хаб» one — the
  // collapsed header note and the body render the same releaseView result
  const kiosk = releaseView(kioskRelease, kioskErr);

  const setDraft = useCallback((key: string, value: string) => {
    setToast(null);
    setDrafts((prev) => ({ ...prev, [key]: value }));
  }, []);

  const resetRow = useCallback((key: string) => {
    setDrafts((prev) => {
      const next = { ...prev };
      delete next[key];
      return next;
    });
    setEditing(null);
  }, []);

  const doSave = useCallback(async () => {
    if (items === null || saving) return;
    const body = collectChanges(items, drafts);
    if (Object.keys(body).length === 0) return;
    setSaving(true);
    setSaveErr(null);
    try {
      const res = await saveSettings(body);
      setToast(res);
      setDrafts({});
      setEditing(null);
      // the re-fetch is the source of truth afterwards: the saved rows flip
      // to source=saved, the values come back coerced by the server
      await load();
    } catch (e) {
      setSaveErr(errorText(e));
    } finally {
      setSaving(false);
    }
  }, [items, drafts, saving, load]);

  return (
    <div className="settings-view">
      {/* the interface section is independent of the settings API: it renders
          while the list loads and even when the load failed */}
      <SettingsBlock
        id={IFACE_SECTION_ID}
        title={t("settings.ifaceSection")}
        open={isSectionOpen(sections, IFACE_SECTION_ID)}
        onToggle={(open) => toggleSection(IFACE_SECTION_ID, open)}
        note={
          /* the collapsed header summarises the active global preset */
          <Badge tone="dim">
            {widths.global === "full" ? t("settings.widthFull") : `${widths.global} px`}
          </Badge>
        }
      >
        <div className="settings-iface">
          <div className="settings-iface-row">
            <span className="settings-iface-label">{t("settings.widthLabel")}</span>
            <div
              className="segmented settings-iface-seg"
              role="group"
              aria-label={t("settings.widthAria")}
            >
              {WIDTH_PRESETS.map((p) => (
                <button
                  key={p}
                  type="button"
                  className={`seg-btn${widths.global === p ? " seg-btn-active" : ""}`}
                  aria-pressed={widths.global === p}
                  onClick={() => changeWidth({ global: p })}
                >
                  {p === "full" ? t("settings.widthFull") : `${p} px`}
                </button>
              ))}
            </div>
          </div>
          {/* one row per nav tab except Settings (fixed reading width, no
              override): each tab optionally overrides the global preset,
              the default option inherits it. The comfy row appears exactly
              where the daemon is installed — App passes the same list the
              navigation renders. */}
          {widthTabs
            .filter((item) => item.id !== "settings")
            .map((item) => (
              <div className="settings-iface-row settings-iface-tab" key={item.id}>
                <span className="settings-iface-label">{t(item.labelKey)}</span>
                <select
                  className="field settings-iface-select"
                  value={widths.overrides[item.id] ?? ""}
                  onChange={(e) => changeWidth({ [item.id]: tabWidthInput(e.target.value) })}
                  aria-label={t("settings.widthTabAria", { tab: t(item.labelKey) })}
                >
                  <option value="">{t("settings.widthInherit")}</option>
                  {WIDTH_PRESETS.map((p) => (
                    <option key={p} value={p}>
                      {p === "full" ? t("settings.widthFull") : `${p} px`}
                    </option>
                  ))}
                </select>
              </div>
            ))}
          <div className="settings-help">{t("settings.widthHint")}</div>
        </div>
      </SettingsBlock>
      {/* «Доступ»: right after «Интерфейс», the same spoiler mechanics and the
          same persisted collapse state (id "access" in sectionPrefs). The
          whole block — header included — stays hidden while authorization is
          disabled, so a rig without auth never flashes an empty header */}
      {accessEnabled && (
        <SettingsBlock
          id={ACCESS_SECTION_ID}
          title={t("access.title")}
          open={isSectionOpen(sections, ACCESS_SECTION_ID)}
          onToggle={(open) => toggleSection(ACCESS_SECTION_ID, open)}
        >
          <AccessCard />
        </SettingsBlock>
      )}
      {/* «Хаб (релей)»: the relay status + the setup recipe while the relay
          is off. Always rendered — the relay is a deployment-level feature,
          not an auth one — and its collapsed header carries the state badge,
          so the hub leg of the product is visible without opening the block */}
      <SettingsBlock
        id={HUB_SECTION_ID}
        title={t("settings.hubSection")}
        open={isSectionOpen(sections, HUB_SECTION_ID)}
        onToggle={(open) => toggleSection(HUB_SECTION_ID, open)}
        note={<Badge tone={hub.tone}>{t(hub.labelKey)}</Badge>}
      >
        <HubSection
          status={relay}
          loadErr={relayErr}
          busy={relayBusy}
          onRefresh={() => void loadRelay()}
        />
      </SettingsBlock>
      {/* «Киоск (APK)»: the staged release, its download link and QR — the
          no-adb install path for a new device. Always rendered (the release
          state is not an auth feature); the collapsed header carries the
          staged version, so the install path stays visible while closed */}
      <SettingsBlock
        id={KIOSK_SECTION_ID}
        title={t("settings.kioskSection")}
        open={isSectionOpen(sections, KIOSK_SECTION_ID)}
        onToggle={(open) => toggleSection(KIOSK_SECTION_ID, open)}
        note={
          <Badge tone={kiosk.tone}>
            {kiosk.text ?? t(kiosk.labelKey ?? "common.loading")}
          </Badge>
        }
      >
        <KioskSection
          release={kioskRelease}
          loadErr={kioskErr}
          busy={kioskBusy}
          onRefresh={() => void loadKiosk()}
          hubPublicUrl={relay?.public_url ?? null}
        />
      </SettingsBlock>
      {loadErr !== null && (
        <div className="alert alert-err settings-loaderr">
          <span>{t("settings.loadFailed", { error: loadErr })}</span>
          <button type="button" className="btn btn-sm" onClick={() => void load()}>
            {t("settings.retry")}
          </button>
        </div>
      )}
      {items === null && loadErr === null && (
        <div className="hint">{t("common.loading")}</div>
      )}
      {items !== null && (
        <>
          <div className="settings-toolbar">
            <Badge tone={dirtyCount > 0 ? "accent" : "dim"}>
              {tPlural("settings.dirtyCount", dirtyCount, { n: dirtyCount })}
            </Badge>
            <button
              type="button"
              className="btn btn-sm"
              disabled={!canSave}
              onClick={() => void doSave()}
              data-tip={
                invalidDirtyCount > 0
                  ? t("settings.saveBlockedTip")
                  : undefined
              }
            >
              {saving ? t("settings.saving") : t("settings.save")}
            </button>
          </div>
          {saveErr !== null && (
            <div className="alert alert-err">{t("settings.saveFailed", { error: saveErr })}</div>
          )}
          {toast !== null && (
            <div className="alert alert-ok">
              {t("settings.savedToast", {
                applied: toast.applied.length,
                restart: toast.restart_required.length,
              })}
            </div>
          )}
          {items.length === 0 ? (
            <div className="hint">{t("settings.empty")}</div>
          ) : (
            groups.map((g) => {
              // the collapsed header carries the block's own unsaved count
              const edits = dirtyByCategory[g.category] ?? 0;
              return (
                <SettingsBlock
                  key={g.category}
                  id={g.category}
                  title={CATEGORY_KEYS[g.category] !== undefined ? t(CATEGORY_KEYS[g.category]) : g.category}
                  open={isSectionOpen(sections, g.category)}
                  onToggle={(open) => toggleSection(g.category, open)}
                  note={
                    edits > 0 ? (
                      <Badge tone="accent">
                        {tPlural("settings.dirtyShort", edits, { n: edits })}
                      </Badge>
                    ) : undefined
                  }
                >
                  <div className="settings-rows">
                    {g.items.map((item) => (
                      <SettingRow
                        key={item.key}
                        item={item}
                        draft={drafts[item.key]}
                        editing={editing === item.key}
                        onEdit={() => {
                          setToast(null);
                          setEditing(item.key);
                        }}
                        onDone={() => setEditing(null)}
                        onReset={() => resetRow(item.key)}
                        onDraft={(value) => setDraft(item.key, value)}
                      />
                    ))}
                  </div>
                </SettingsBlock>
              );
            })
          )}
        </>
      )}
    </div>
  );
}
