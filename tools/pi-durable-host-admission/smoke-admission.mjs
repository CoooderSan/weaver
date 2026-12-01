/**
 * A revision is admitted by the host that will run it, and the receipt is what the platform
 * checks before the revision becomes runnable. The receipt must be the bundle's identity plus
 * this host's lineage and time — nothing dropped, nothing invented.
 */
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import { canonicalJson, digestOf } from "./src/agent.mjs";

const TOKEN = "admission-token";
const RELEASE = "sha256:" + "b".repeat(64);
const COMPOSITION = "smoke-composition";
const port = 29700 + Math.floor(Math.random() * 200);
const base = `http://127.0.0.1:${port}`;
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-admission-"));
const runtimeId = randomUUID();
let log = "";

const host = spawn(process.execPath, ["src/host.mjs"], {
  env: {
    ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN, WEAVER_RUNTIME_ID: runtimeId,
    WEAVER_DATA_DIR: dataDir, WEAVER_MODEL_MODE: "faux", WEAVER_RUNTIME_RELEASE_DIGEST: RELEASE,
    WEAVER_COMPOSITION_ID: COMPOSITION,
  },
  stdio: ["ignore", "pipe", "pipe"],
});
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
const auth = { "content-type": "application/json", authorization: `Bearer ${TOKEN}` };

let exitCode = 0;
try {
  await waitFor(async () => { try { return (await fetch(`${base}/health`)).ok; } catch { return false; } }, "ready");
  const catalog = await (await fetch(`${base}/runtime/v1/catalog`, { headers: { authorization: `Bearer ${TOKEN}` } })).json();

  const document = {
    schemaVersion: 1, kind: "agent-data", runtimeReleaseDigest: RELEASE, compositionId: COMPOSITION,
    prompt: "answer", tools: [], inputSchema: { type: "object" }, outputSchema: { type: "object" },
  };
  const documentDigest = digestOf(document);
  const revision = randomUUID();
  const bundle = {
    schemaVersion: 1,
    runtimeId,
    deploymentRevisionId: revision,
    agentVersionId: randomUUID(),
    artifact: { uri: "weaver-agent-data:" + documentDigest, digest: documentDigest,
      manifest: { schemaVersion: 1, kind: "agent-data", runtimeReleaseDigest: RELEASE, compositionId: COMPOSITION } },
    artifactDocumentCanonical: canonicalJson(document),
    runtimeReleaseDigest: RELEASE,
    compositionId: COMPOSITION,
    policy: { policyId: "smoke", policyVersion: 1, timeoutMs: 1000, maxOutputTokens: 128 },
    expectedHostStateLineageId: catalog.hostStateLineageId,
    requestDigest: "sha256:" + "d".repeat(64),
  };

  const anonymous = await fetch(`${base}/runtime/v1/admission`, { method: "POST", body: JSON.stringify(bundle) });
  if (anonymous.status !== 401) throw new Error(`admission must require the platform bearer, got ${anonymous.status}`);

  const admitted = await fetch(`${base}/runtime/v1/admission`,
    { method: "POST", headers: auth, body: JSON.stringify(bundle) });
  const receipt = await admitted.json();
  if (admitted.status !== 200) throw new Error(`admission rejected: ${admitted.status} ${JSON.stringify(receipt)}`);
  if (receipt.hostStateLineageId !== catalog.hostStateLineageId) throw new Error("receipt lineage mismatch");
  if ("artifactDocumentCanonical" in receipt) throw new Error("receipt leaked the agent document");
  if ("expectedHostStateLineageId" in receipt) throw new Error("receipt kept the expected-lineage field");
  if (!/^[0-9]{4}-[0-9]{2}-[0-9]{2}T.*\.[0-9]{3}Z$/.test(receipt.admittedAt)) throw new Error("receipt time is not millisecond ISO");

  const readBack = await fetch(`${base}/runtime/v1/admission/${revision}`, { headers: { authorization: `Bearer ${TOKEN}` } });
  if (readBack.status !== 200) throw new Error(`receipt not readable: ${readBack.status}`);
  if ((await readBack.json()).admittedAt !== receipt.admittedAt) throw new Error("receipt changed on read-back");

  const missing = await fetch(`${base}/runtime/v1/admission/${randomUUID()}`, { headers: { authorization: `Bearer ${TOKEN}` } });
  if (missing.status !== 404) throw new Error(`unknown revision must 404, got ${missing.status}`);

  const wrongLineage = await fetch(`${base}/runtime/v1/admission`, {
    method: "POST", headers: auth,
    body: JSON.stringify({ ...bundle, expectedHostStateLineageId: randomUUID() }),
  });
  if (wrongLineage.status !== 422) throw new Error(`foreign lineage must be refused, got ${wrongLineage.status}`);

  console.log(JSON.stringify({
    ok: true,
    requiresBearer: true,
    receiptMatchesIdentity: true,
    documentNotEchoed: true,
    foreignLineageRefused: true,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 600) }, null, 2));
} finally {
  host.kill("SIGKILL");
  setTimeout(() => process.exit(exitCode), 100);
}
