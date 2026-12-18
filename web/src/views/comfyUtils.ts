// Pure helpers for the ComfyUI tab: run de-duplication and the model the
// stage window focuses on.

import type { ComfyRun, ComfyStatus } from "../api/types";

/**
 * Drop repeated run ids while preserving order. The backend merges queue
 * rows with /history and a race can briefly list the same prompt twice; the
 * first row wins (queue rows are inserted before history). Rows without an
 * id are kept as-is (they cannot be de-duplicated safely).
 */
export function dedupeRuns(runs: readonly ComfyRun[]): ComfyRun[] {
  const seen = new Set<string>();
  const out: ComfyRun[] = [];
  for (let i = 0; i < runs.length; i++) {
    const run = runs[i];
    const id = typeof run.id === "string" && run.id !== "" ? run.id : `\u0000row-${i}`;
    if (seen.has(id)) continue;
    seen.add(id);
    out.push(run);
  }
  return out;
}

/** The model the stage window follows: the run in flight, else the daemon's
 *  current model, else the most recent run. Empty strings fall through. */
export function focusModelOf(
  st: Pick<ComfyStatus, "running" | "current_model" | "runs"> | null | undefined,
): string | null {
  return st?.running?.[0]?.primary || st?.current_model || st?.runs?.[0]?.model || null;
}