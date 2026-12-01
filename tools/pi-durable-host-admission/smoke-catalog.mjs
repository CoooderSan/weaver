/**
 * The runtime must be able to tell the platform what it can run.
 *
 * Publication admits an agent against the runtime's catalog, so without this endpoint no agent
 * can be published for this runtime at all. The catalog also needs a lineage that survives a
 * restart, otherwise every publication pins to a host that no longer exists.
 */
import { spawn } from "node:child_process";
import { mkdtempSync, readFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";

const TOKEN = "catalog-token";
const RELEASE = "sha256:" + "b".repeat(64);
const port = 29500 + Math.floor(Math.random() * 300);
const base = `http://127.0.0.1:${port}`;
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-catalog-"));
let log = "";

const start = () => spawn(process.execPath, ["src/host.mjs"], {
  env: {
    ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN, WEAVER_RUNTIME_ID: randomUUID(),
    WEAVER_DATA_DIR: dataDir, WEAVER_MODEL_MODE: "faux", WEAVER_RUNTIME_RELEASE_DIGEST: RELEASE,
    WEAVER_COMPOSITION_ID: "smoke-composition",
  },
  stdio: ["ignore", "pipe", "pipe"],
});
let host = start();
host.stdout.on("data", (chunk) => (log += chunk));
host.stderr.on("data", (chunk) => (log += chunk));

async function waitFor(predicate, label, timeoutMs = 20000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise((resolve) => setTimeout(resolve, 60));
  }
  throw new Error(`timeout waiting for ${label}\n${log}`);
}

let exitCode = 0;
try {
  await waitFor(async () => { try { return (await fetch(`${base}/health`)).ok; } catch { return false; } }, "ready");

  const anonymous = await fetch(`${base}/runtime/v1/catalog`);
  if (anonymous.status !== 401) throw new Error(`catalog must require the platform bearer, got ${anonymous.status}`);

  const response = await fetch(`${base}/runtime/v1/catalog`, { headers: { authorization: `Bearer ${TOKEN}` } });
  const catalog = await response.json();
  if (catalog.schemaVersion !== 1) throw new Error(`unexpected catalog version: ${catalog.schemaVersion}`);
  if (!catalog.hostStateLineageId) throw new Error("catalog has no host lineage");
  if (!catalog.catalogDigest || !catalog.catalogDigest.startsWith("sha256:")) throw new Error("catalog has no digest");
  if (catalog.compositions.length !== 1) throw new Error("expected one composition");
  const composition = catalog.compositions[0];
  if (composition.runtimeReleaseDigest !== RELEASE) throw new Error("composition release digest mismatch");
  if (composition.compositionId !== "smoke-composition") throw new Error("composition id mismatch");
  if (!Array.isArray(composition.policies) || composition.policies.length !== 1) throw new Error("composition has no policy");

  const lineage = catalog.hostStateLineageId;

  // Restart: the lineage must be the same one publication pinned.
  host.kill("SIGKILL");
  await new Promise((resolve) => setTimeout(resolve, 200));
  host = start();
  await waitFor(async () => { try { return (await fetch(`${base}/health`)).ok; } catch { return false; } }, "ready after restart");
  const again = await (await fetch(`${base}/runtime/v1/catalog`, { headers: { authorization: `Bearer ${TOKEN}` } })).json();
  if (again.hostStateLineageId !== lineage) throw new Error("host lineage changed across restart");

  console.log(JSON.stringify({
    ok: true,
    requiresBearer: true,
    compositionId: composition.compositionId,
    lineageStableAcrossRestart: true,
    persistedLineageFile: JSON.parse(readFileSync(join(dataDir, "host-lineage.json"), "utf8")).hostStateLineageId === lineage,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 600) }, null, 2));
} finally {
  host.kill("SIGKILL");
  setTimeout(() => process.exit(exitCode), 100);
}
