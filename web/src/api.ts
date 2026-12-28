// Typed REST client + SSE hook for the rig-web backend.
// Barrel: implementation lives in ./api/ and ./sse; re-exported here so
// `from "../api"` imports keep working.

export * from "./api/types";
export * from "./api/client";
export * from "./api/auth";
export * from "./api/authFlow";
export * from "./api/relay";
export * from "./api/kiosk";
export * from "./api/hooks";
export * from "./api/derive";
export * from "./api/format";
export * from "./api/project";
export * from "./api/range";
export * from "./api/ring";
export * from "./api/storage";

export { SseChannel, subscribeSse, backoffDelay } from "./sse";
export type { SseStatus, SseSubscriber } from "./sse";
