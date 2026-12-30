// Shared esbuild loader for the node tests: bundle a TypeScript module and
// import it, so the tests exercise the real source (no ts-node, no DOM).
import { existsSync } from "node:fs";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { build } from "esbuild";

const tempBase = existsSync("/tmp/opencode") ? "/tmp/opencode" : tmpdir();

export async function loadTs(relativeEntry) {
  const dir = await mkdtemp(join(tempBase, "llm-hub-web-test-"));
  const outfile = join(dir, "mod.mjs");
  await build({
    entryPoints: [fileURLToPath(new URL(relativeEntry, import.meta.url))],
    outfile,
    bundle: true,
    format: "esm",
    platform: "node",
    target: "node18",
    logLevel: "silent",
  });
  const mod = await import(pathToFileURL(outfile).href);
  return {
    mod,
    cleanup: () => rm(dir, { recursive: true, force: true }),
  };
}
