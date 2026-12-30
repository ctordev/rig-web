// Gateway-config parity (audit N143): the Go config.Gateway json tags and
// the TS GatewayConfig wire type must model the same fields. PUT
// /api/gateways/{id} replaces the whole record (internal/api/gateways.go
// appends the decoded body object, no merge), so any Go field missing
// from the TS type — and therefore from the editor form body — is
// silently wiped on every modal save. The test pins the contract from
// both sources: every Go tag must appear in the TS interface (plus the
// explicit response-only allowlist, and nothing beyond it).
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const GO_TYPES = new URL("../../internal/config/types.go", import.meta.url);
const TS_TYPES = new URL("../src/api/types.ts", import.meta.url);

/** the json tags of the Go Gateway struct, in declaration order */
function goGatewayTags() {
  const src = readFileSync(GO_TYPES, "utf8");
  const body = src.match(/type Gateway struct \{([\s\S]*?)^\}/m);
  assert.ok(body, "type Gateway struct not found in internal/config/types.go");
  return [...body[1].matchAll(/json:"([^"]+)"/g)].map((m) => m[1]);
}

/** the field names of the TS GatewayConfig interface, in declaration order */
function tsGatewayConfigFields() {
  const src = readFileSync(TS_TYPES, "utf8");
  const body = src.match(/export interface GatewayConfig \{([\s\S]*?)^\}/m);
  assert.ok(body, "export interface GatewayConfig not found in src/api/types.ts");
  return [...body[1].matchAll(/^  ([A-Za-z_][A-Za-z0-9_]*)\??:/gm)].map((m) => m[1]);
}

// the explicit allowlist: fields the API serves but never accepts in a
// write (the masked key is computed server-side, §10.4). Everything
// else must exist on both sides.
const RESPONSE_ONLY = new Set(["api_key_masked"]);

test("every Go Gateway json tag is modeled in the TS GatewayConfig", () => {
  const tags = goGatewayTags();
  // the struct grew the state_url/state_ca_file pair (owner decision
  // 2026-12-30): a dropped tag here is exactly the N143 wipe
  assert.ok(tags.length >= 17, `expected the full 17-field Gateway struct, got ${tags.length}`);
  const fields = new Set(tsGatewayConfigFields());
  for (const tag of tags) {
    assert.ok(
      fields.has(tag),
      `TS GatewayConfig is missing the Go field "${tag}" — a modal save would wipe it (N143)`,
    );
  }
});

test("the TS GatewayConfig models exactly the Go tags plus the response-only allowlist", () => {
  const tags = goGatewayTags();
  const goSet = new Set(tags);
  for (const field of tsGatewayConfigFields()) {
    assert.ok(
      goSet.has(field) || RESPONSE_ONLY.has(field),
      `TS GatewayConfig field "${field}" has no Go counterpart and is not allowlisted`,
    );
  }
  // the pin: identical field sets up to the allowlist (order-insensitive —
  // the TS type groups the wire fields its own way)
  assert.deepEqual(
    tsGatewayConfigFields()
      .filter((f) => !RESPONSE_ONLY.has(f))
      .slice()
      .sort(),
    tags.slice().sort(),
  );
});

test("the state_url/state_ca_file pair is modeled on both sides", () => {
  // the N143 regression pin: the rig state endpoint pair feeding the
  // active-only inventory (owner decision 2026-12-30) must survive in
  // the Go struct, the TS wire type AND the buildGatewayBody carry
  const goTags = goGatewayTags();
  const tsFields = tsGatewayConfigFields();
  assert.ok(goTags.includes("state_url"));
  assert.ok(goTags.includes("state_ca_file"));
  assert.ok(tsFields.includes("state_url"));
  assert.ok(tsFields.includes("state_ca_file"));
  const logicSrc = readFileSync(new URL("../src/logic.ts", import.meta.url), "utf8");
  assert.match(logicSrc, /body\.state_url = f\.stateUrl/, "buildGatewayBody must carry state_url");
  assert.match(logicSrc, /body\.state_ca_file = f\.stateCaFile/, "buildGatewayBody must carry state_ca_file");
});
