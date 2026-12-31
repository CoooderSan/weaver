import assert from "node:assert/strict";
/**
 * S2：副本 A 写入准入回执后，副本 B（不同 DATA_DIR）必须经平台投影读到同一 policy/回执
 */
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import http from "node:http";
import { canonicalJson, digestOf } from "./src/agent.mjs";

const TOKEN = "admission-shared-token";
const RELEASE = "sha256:" + "b".repeat(64);
const COMPOSITION = "smoke-composition";
const runtimeId = randomUUID();
const revision = randomUUID();
/** @type {Map<string, { receiptCanonical: string, admittedAt: string }>} */
const platformReceipts = new Map();
/** @type {string|null} */
let platformLineage = null;

const platform = http.createServer(async (req, res) => {
  const url = new URL(req.url ?? "/", "http://127.0.0.1");
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const raw = Buffer.concat(chunks).toString("utf8");
  const body = raw ? JSON.parse(raw) : null;

  if (req.method === "GET" && url.pathname.endsWith("/host-lineage")) {
    if (!platformLineage) {
      res.writeHead(404, { "content-type": "application/json" }).end(JSON.stringify({ code: "missing" }));
      return;
    }
    res.writeHead(200, { "content-type": "application/json" })
      .end(JSON.stringify({ hostStateLineageId: platformLineage }));
    return;
  }
  if (req.method === "POST" && url.pathname.endsWith("/host-lineage")) {
    platformLineage = platformLineage ?? body.hostStateLineageId;
    res.writeHead(200, { "content-type": "application/json" })
      .end(JSON.stringify({ hostStateLineageId: platformLineage }));
    return;
  }

  const receiptMatch = url.pathname.match(/\/admission-receipts\/([0-9a-f-]{36})$/u);
  if (receiptMatch) {
    const key = `${runtimeId}:${receiptMatch[1]}`;
    if (req.method === "GET") {
      const stored = platformReceipts.get(key);
      if (!stored) {
        res.writeHead(404, { "content-type": "application/json" }).end(JSON.stringify({ code: "missing" }));
        return;
      }
      res.writeHead(200, { "content-type": "application/json" })
        .end(JSON.stringify({ receiptCanonical: stored.receiptCanonical }));
      return;
    }
    if (req.method === "POST") {
      if (!platformReceipts.has(key)) {
        platformReceipts.set(key, {
          receiptCanonical: body.receiptCanonical,
          admittedAt: body.admittedAt,
        });
      }
      res.writeHead(200, { "content-type": "application/json" })
        .end(JSON.stringify({ receiptCanonical: platformReceipts.get(key).receiptCanonical }));
      return;
    }
  }

  // heartbeat / other callbacks
  res.writeHead(204).end();
});
await new Promise((resolve) => platform.listen(0, "127.0.0.1", resolve));
const platformUrl = `http://127.0.0.1:${platform.address().port}`;

const children = [];
function startHost(port) {
  const child = spawn(process.execPath, ["src/host.mjs"], {
    env: {
      ...process.env,
      PORT: String(port),
      WEAVER_PLATFORM_TOKEN: TOKEN,
      WEAVER_PLATFORM_URL: platformUrl,
      WEAVER_RUNTIME_ID: runtimeId,
      WEAVER_DATA_DIR: mkdtempSync(join(tmpdir(), `pi-admit-${port}-`)),
      WEAVER_MODEL_MODE: "faux",
      WEAVER_RUNTIME_RELEASE_DIGEST: RELEASE,
      WEAVER_COMPOSITION_ID: COMPOSITION, WEAVER_POLICY_ID: "smoke", WEAVER_POLICY_MAX_OUTPUT_TOKENS: "1024",
    },
    stdio: ["ignore", "pipe", "pipe"],
  });
  children.push(child);
  return `http://127.0.0.1:${port}`;
}

async function waitFor(predicate, label, timeoutMs = 20000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise((resolve) => setTimeout(resolve, 60));
  }
  throw new Error(`timeout waiting for ${label}`);
}

const auth = { "content-type": "application/json", authorization: `Bearer ${TOKEN}` };
let exitCode = 0;
try {
  // 先启 A 钉死 lineage，再启 B hydrate，避免双冷启竞态写出两个 lineage 提议
  const a = startHost(29811);
  await waitFor(async () => { try { return (await fetch(`${a}/health`)).ok; } catch { return false; } }, "host A");
  const catalog = await (await fetch(`${a}/runtime/v1/catalog`, { headers: { authorization: `Bearer ${TOKEN}` } })).json();
  const b = startHost(29812);
  await waitFor(async () => { try { return (await fetch(`${b}/health`)).ok; } catch { return false; } }, "host B");
  const document = {
    schemaVersion: 1, kind: "agent-data", runtimeReleaseDigest: RELEASE, compositionId: COMPOSITION,
    prompt: "answer", tools: [], inputSchema: { type: "object" }, outputSchema: { type: "object" },
  };
  const documentDigest = digestOf(document);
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
    policy: { policyId: "smoke", policyVersion: 1, timeoutMs: 1234, maxOutputTokens: 128 },
    expectedHostStateLineageId: catalog.hostStateLineageId,
    requestDigest: "sha256:" + "d".repeat(64),
  };

  const oversized = { ...bundle, policy: { ...bundle.policy, maxOutputTokens: 4096 } };
  assert.equal((await fetch(`${a}/runtime/v1/admission`, { method: "POST", headers: auth,
    body: JSON.stringify(oversized) })).status, 422);
  const admitted = await fetch(`${a}/runtime/v1/admission`, { method: "POST", headers: auth, body: JSON.stringify(bundle) });
  const receiptA = await admitted.json();
  if (admitted.status !== 200) throw new Error(`admission A failed: ${admitted.status}`);
  if (!platformReceipts.has(`${runtimeId}:${revision}`)) throw new Error("platform did not persist receipt from A");

  // B 无本地文件，只能靠平台投影 hydrate
  const readB = await fetch(`${b}/runtime/v1/admission/${revision}`, { headers: { authorization: `Bearer ${TOKEN}` } });
  const receiptB = await readB.json();
  if (readB.status !== 200) throw new Error(`replica B could not read receipt: ${readB.status}`);
  if (receiptB.admittedAt !== receiptA.admittedAt) throw new Error("receipt admittedAt mismatch across replicas");
  if (receiptB.policy?.timeoutMs !== 1234) throw new Error("policy not shared to replica B");

  console.log(JSON.stringify({
    ok: true,
    s2CrossReplicaReceipt: true,
    platformAuthoritative: true,
    policyTimeoutMs: receiptB.policy.timeoutMs,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 600) }, null, 2));
} finally {
  for (const child of children) child.kill("SIGKILL");
  platform.close();
  setTimeout(() => process.exit(exitCode), 100);
}
