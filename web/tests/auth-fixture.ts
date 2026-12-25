// Bundle entry for tests/auth.test.mjs: the four authorization modules in
// ONE esbuild bundle, so they share one module state (the 401 gate in
// client.ts must see the flow installed through authFlow.ts, the pair
// bootstrap must reach the store, …). loadTs bundles per entry — loading
// the modules separately would give each test its own copies.
//
// Outside tsconfig include lists (src/ only): this file is type-checked by
// nothing, esbuild only.

export * from "../src/api/client";
export * from "../src/api/auth";
export * from "../src/api/authFlow";
export * from "../src/authStatus";
