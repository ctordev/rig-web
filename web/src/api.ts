// Typed REST client + SSE hook for the rig-web backend.
// Contract source of truth: TASK.md («Контракт API»).
//
// The implementation lives in ./api/ (types, client, hooks, derive, format,
// storage); this barrel re-exports everything so the existing
// `from "../api"` / `from "./api"` imports keep working unchanged.
// The SSE transport itself stays in ./sse and is re-exported from here.

export * from "./api/types";
export * from "./api/client";
export * from "./api/hooks";
export * from "./api/derive";
export * from "./api/format";
export * from "./api/storage";

export { SseChannel, subscribeSse, backoffDelay } from "./sse";
export type { SseStatus, SseSubscriber } from "./sse";
