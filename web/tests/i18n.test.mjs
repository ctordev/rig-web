// i18n infrastructure tests in node:test: the kiosk completeness rule
// (ru/en key-set equality, both directions) machine-checked, dictionary
// value sanity, interpolation, plural resolution per language, and the
// LANGS registry integrity. The formatting side (format.ts locale wiring)
// is exercised on its own bundle below — each loadTs bundle has independent
// module state, so the store tests and the format tests never interfere.
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const store = await loadTs("../src/i18n/index.ts");
const fmt = await loadTs("../src/api/format.ts");
after(() => {
  store.cleanup();
  fmt.cleanup();
});

const { DICTIONARIES, LANGS, cycleLang, getLang, setLang, t, tPlural } = store.mod;

// ---------------------------------------------------------------------------
// completeness rule + registry integrity
// ---------------------------------------------------------------------------

test("ru and en dictionaries have the same key set, both directions", () => {
  const ruKeys = Object.keys(DICTIONARIES.ru);
  const enKeys = Object.keys(DICTIONARIES.en);
  assert.ok(ruKeys.length > 0, "the Russian dictionary is empty");
  // every ru key present in en, and vice versa (the kiosk rule)
  assert.deepEqual(ruKeys.filter((k) => !(k in DICTIONARIES.en)), []);
  assert.deepEqual(enKeys.filter((k) => !(k in DICTIONARIES.ru)), []);
  assert.equal(ruKeys.length, enKeys.length);
});

test("every dictionary value is non-empty in every language", () => {
  for (const [lang, dict] of Object.entries(DICTIONARIES)) {
    for (const [key, value] of Object.entries(dict)) {
      if (typeof value === "string") {
        assert.ok(value.trim().length > 0, `${lang}:${key} is empty`);
      } else {
        // plural-form entry: every category present must carry text
        assert.ok(value.other && value.other.trim().length > 0, `${lang}:${key} lacks "other"`);
        for (const [cat, form] of Object.entries(value)) {
          assert.ok(form !== undefined && String(form).trim().length > 0,
            `${lang}:${key}.${cat} is empty`);
        }
      }
    }
  }
});

test("LANGS registry is intact: unique ids, every id has a dictionary", () => {
  const ids = LANGS.map((l) => l.id);
  assert.equal(new Set(ids).size, ids.length, "duplicate language ids");
  for (const l of LANGS) {
    assert.ok(l.label && l.label.trim().length > 0, `${l.id} lacks an autonym`);
    assert.ok(l.short && l.short.trim().length > 0, `${l.id} lacks a short form`);
    assert.ok(l.locale && l.locale.trim().length > 0, `${l.id} lacks a BCP47 locale`);
    assert.ok(DICTIONARIES[l.id], `no dictionary registered for "${l.id}"`);
  }
  // and the other way round: no dictionary without a registry entry
  for (const id of Object.keys(DICTIONARIES)) {
    assert.ok(ids.includes(id), `dictionary "${id}" is missing from LANGS`);
  }
});

// ---------------------------------------------------------------------------
// store behaviour (node: nothing stored, so the default language is ru)
// ---------------------------------------------------------------------------

test("the store defaults to ru, validates ids and cycles the registry", () => {
  assert.equal(getLang(), "ru");
  setLang("de"); // unknown id: ignored, never thrown
  assert.equal(getLang(), "ru");
  setLang("en");
  assert.equal(getLang(), "en");
  assert.equal(t("errors.unknown"), "unknown error");
  cycleLang(); // en is last in LANGS: wraps around to ru
  assert.equal(getLang(), "ru");
  assert.equal(t("errors.unknown"), "неизвестная ошибка");
});

// ---------------------------------------------------------------------------
// t(): unknown keys, interpolation, placeholders
// ---------------------------------------------------------------------------

test("t() returns the key itself for an unknown key", () => {
  assert.equal(t("no.such.key"), "no.such.key");
  assert.equal(t(""), "");
});

test("t() substitutes {name} placeholders and keeps missing ones", () => {
  setLang("ru");
  assert.equal(t("errors.timeout", { seconds: 8 }), "нет ответа за 8 с");
  // a missing variable leaves the placeholder visible (debuggable)
  assert.equal(t("errors.timeout"), "нет ответа за {seconds} с");
  assert.equal(t("errors.timeout", { other: 1 }), "нет ответа за {seconds} с");
  assert.equal(t("status.engineModel", { model: "ling-3.0" }), "движок: ling-3.0");
  setLang("en");
  assert.equal(t("errors.timeout", { seconds: 8 }), "no response within 8 s");
  assert.equal(t("status.engineModel", { model: "ling-3.0" }), "engine: ling-3.0");
  setLang("ru");
});

// ---------------------------------------------------------------------------
// plurals: the CLDR category comes from the registry locale
// ---------------------------------------------------------------------------

test("tPlural picks the right ru form per sample number", () => {
  setLang("ru");
  assert.equal(tPlural("common.requestCount", 1, { n: 1 }), "1 запрос");
  assert.equal(tPlural("common.requestCount", 2, { n: 2 }), "2 запроса");
  assert.equal(tPlural("common.requestCount", 5, { n: 5 }), "5 запросов");
  assert.equal(tPlural("common.requestCount", 0, { n: 0 }), "0 запросов");
  // the tricky ru cases: 21 declines as one, 11 as many
  assert.equal(tPlural("common.requestCount", 21, { n: 21 }), "21 запрос");
  assert.equal(tPlural("common.requestCount", 11, { n: 11 }), "11 запросов");
});

test("tPlural picks the right en form per sample number", () => {
  setLang("en");
  assert.equal(tPlural("common.requestCount", 1, { n: 1 }), "1 request");
  assert.equal(tPlural("common.requestCount", 2, { n: 2 }), "2 requests");
  assert.equal(tPlural("common.requestCount", 0, { n: 0 }), "0 requests");
  setLang("ru");
});

test("a plain-string entry falls back regardless of n; t() uses the other form", () => {
  setLang("ru");
  // plain-string entries are valid plural targets (no forms to pick)
  assert.equal(tPlural("errors.unknown", 3), "неизвестная ошибка");
  assert.equal(tPlural("errors.unknown", 1), "неизвестная ошибка");
  // t() without a count resolves a plural entry to its "other" form
  assert.ok(t("common.requestCount").includes("запросов"));
  // unknown keys stay unknown keys through the plural path
  assert.equal(tPlural("no.such.key", 2, { n: 2 }), "no.such.key");
});

// ---------------------------------------------------------------------------
// format.ts: the locale wiring behind compact/plain/units
// ---------------------------------------------------------------------------

test("setLocale rebinds the number formats (export-let live bindings)", () => {
  assert.equal(fmt.mod.getLocale(), "ru");
  fmt.mod.setLocale("en");
  assert.equal(fmt.mod.getLocale(), "en");
  assert.equal(fmt.mod.plain.format(1234), "1,234");
  assert.equal(fmt.mod.compact.format(1500), "1.5K");
  // ₽ stays for both locales
  assert.equal(fmt.mod.fmtRub(1500), "1,500 ₽");
  fmt.mod.setLocale("ru");
  assert.match(fmt.mod.plain.format(1234), /^1[^\d]{1,2}234$/);
  assert.equal(fmt.mod.fmtRub(1500).endsWith(" ₽"), true);
});

test("unit tokens follow the locale", () => {
  fmt.mod.setLocale("en");
  assert.equal(fmt.mod.fmtWh(1500), "1.50 kWh");
  assert.equal(fmt.mod.fmtWh(500), "500 Wh");
  assert.equal(fmt.mod.fmtWh(5), "5.0 Wh");
  assert.equal(fmt.mod.fmtHours(3_660_000), "1.0 h");
  assert.equal(fmt.mod.fmtHours(120_000), "2 min");
  assert.equal(fmt.mod.fmtHours(30_000), "30 s");
  assert.equal(fmt.mod.fmtDuration(90_061), "1 d 1 h");
  assert.equal(fmt.mod.fmtDuration(3661), "1 h 1 min");
  assert.equal(fmt.mod.fmtDuration(125), "2 min 5 s");
  assert.equal(fmt.mod.fmtDuration(45), "45 s");
  fmt.mod.setLocale("ru");
  assert.equal(fmt.mod.fmtWh(1500), "1.50 кВт·ч");
  assert.equal(fmt.mod.fmtWh(500), "500 Вт·ч");
  assert.equal(fmt.mod.fmtHours(3_660_000), "1.0 ч");
  assert.equal(fmt.mod.fmtDuration(90_061), "1 д 1 ч");
  assert.equal(fmt.mod.fmtDuration(125), "2 мин 5 с");
  assert.equal(fmt.mod.fmtDuration(45), "45 с");
});

test("date/time renderings follow the locale (rig zone pinned for determinism)", () => {
  fmt.mod.setRigTzOffset(0); // pin the zone: the outputs become UTC-deterministic
  fmt.mod.setLocale("en");
  // ICU inserts a locale-specific space variant (U+00A0/U+202F) between the
  // time and AM/PM, and between day and month — match loosely
  assert.match(fmt.mod.bucketLabel(0, 86400), /^Jan[\s\u00a0\u202f]1$/);
  assert.match(fmt.mod.bucketLabel(0, 3600), /^12:00[\s\u00a0\u202f]AM$/);
  fmt.mod.setLocale("ru");
  assert.match(fmt.mod.bucketLabel(0, 86400), /^1[\s\u00a0\u202f]янв\.$/);
  fmt.mod.setRigTzOffset(null); // restore the fallback for any later use
});
