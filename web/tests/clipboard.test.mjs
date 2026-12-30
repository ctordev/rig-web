// clipboard copy tests: the legacy textarea + execCommand fallback must not
// leak a helper textarea in the DOM, even when execCommand throws (audit N70).
// No real DOM in node — a minimal document stub tracks appended/removed
// nodes; esbuild bundles the real source through loadTs.
import test, { after } from "node:test";
import assert from "node:assert/strict";
import { loadTs } from "./helpers.mjs";

const { mod, cleanup } = await loadTs("../src/components/clipboard.ts");
after(() => {
  cleanup();
  delete globalThis.document;
});

const { copyText } = mod;

// minimal DOM stub: body tracks its live children, createElement returns a
// textarea-like node that records every select() call
function stubDom(execCommand) {
  const children = new Set();
  const selects = [];
  let created = 0;
  const ta = {
    value: "",
    style: {},
    setAttribute() {},
    select() {
      selects.push(this);
    },
  };
  globalThis.document = {
    createElement: (tag) => {
      assert.equal(tag, "textarea");
      created += 1;
      return ta;
    },
    body: {
      appendChild: (el) => {
        children.add(el);
        return el;
      },
      removeChild: (el) => {
        children.delete(el);
        return el;
      },
    },
    execCommand,
  };
  return { children, selects, ta, createdCount: () => created };
}

test("a throwing execCommand returns false and removes the textarea", async () => {
  const dom = stubDom(() => {
    throw new Error("copy failed");
  });
  const result = await copyText("payload");
  assert.equal(result, false);
  assert.equal(dom.createdCount(), 1, "should try the legacy path once");
  assert.equal(dom.selects.length, 1, "textarea must be selected before copy");
  assert.equal(dom.ta.value, "payload");
  assert.equal(dom.children.size, 0, "no textarea may remain in the DOM");
});

test("a successful execCommand returns true and removes the textarea", async () => {
  const dom = stubDom(() => true);
  const result = await copyText("payload");
  assert.equal(result, true);
  assert.equal(dom.children.size, 0, "no textarea may remain in the DOM");
});

test("execCommand reporting false returns false and still cleans up", async () => {
  const dom = stubDom(() => false);
  const result = await copyText("payload");
  assert.equal(result, false);
  assert.ok(dom.selects.length === 1);
  assert.equal(dom.children.size, 0, "no textarea may remain in the DOM");
});
