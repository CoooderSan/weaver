/* global setTimeout, URL, fetch */
/**
 * S3：双副本经平台 PG 投影 hydrate 得到同一 lineage；平台以首次登记为权威
 */
import { spawn } from "node:child_process";
import { existsSync, mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import http from "node:http";

const TOKEN = "lineage-shared-token";
const runtimeId = randomUUID();
/** @type {string|null} */
let platformLineage = null;
const proposals = [];
let outage = false;
let failedLookups = 0;

const platform = http.createServer(async (req, res) => {
  const url = new URL(req.url ?? "/", "http://127.0.0.1");
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const raw = Buffer.concat(chunks).toString("utf8");
  const body = raw ? JSON.parse(raw) : null;

  if (url.pathname.endsWith("/host-lineage")) {
    if (outage) {
      failedLookups++;
      if (failedLookups === 1) return res.writeHead(503).end();
      return res.writeHead(200, { "content-type": "application/json" }).end("{}");
    }
    if (req.method === "GET") {
      if (!platformLineage) {
        res.writeHead(404, { "content-type": "application/json" }).end(JSON.stringify({ code: "missing" }));
        return;
      }
      res.writeHead(200, { "content-type": "application/json" })
        .end(JSON.stringify({ hostStateLineageId: platformLineage }));
      return;
    }
    if (req.method === "POST") {
      proposals.push(body.hostStateLineageId);
      // 全局唯一：首次钉死，后续提议忽略（对齐平台 ON CONFLICT DO NOTHING）
      platformLineage = platformLineage ?? body.hostStateLineageId;
      res.writeHead(200, { "content-type": "application/json" })
        .end(JSON.stringify({ hostStateLineageId: platformLineage }));
      return;
    }
  }
  res.writeHead(204).end();
});
await new Promise((resolve) => platform.listen(0, "127.0.0.1", resolve));
const platformUrl = `http://127.0.0.1:${platform.address().port}`;

const children = [];
const dataDirs = [];
function startHost(port, seed) {
  const dataDir = mkdtempSync(join(tmpdir(), `pi-lineage-${port}-`));
  dataDirs.push(dataDir);
  if (seed) writeFileSync(join(dataDir, "host-lineage.json"), JSON.stringify({ hostStateLineageId: seed }));
  const child = spawn(process.execPath, ["src/host.mjs"], {
    env: {
      ...process.env,
      PORT: String(port),
      WEAVER_PLATFORM_TOKEN: TOKEN,
      WEAVER_PLATFORM_URL: platformUrl,
      WEAVER_RUNTIME_ID: runtimeId,
      WEAVER_DATA_DIR: dataDir,
      WEAVER_MODEL_MODE: "faux",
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

let exitCode = 0;
try {
  // 先后冷启：A 先钉死，B 无本地文件只能 hydrate 平台权威值
  const a = startHost(29821);
  await waitFor(async () => { try { return (await fetch(`${a}/health`)).ok; } catch { return false; } }, "host A");
  const catalogA = await (await fetch(`${a}/runtime/v1/catalog`, {
    headers: { authorization: `Bearer ${TOKEN}` },
  })).json();

  outage = true;
  const b = startHost(29822);
  await waitFor(() => failedLookups >= 2, "retry after platform 503");
  if (existsSync(join(dataDirs[1], "host-lineage.json"))) throw new Error("persisted unconfirmed lineage");
  if (await fetch(`${b}/health`).then(r => r.ok, () => false)) throw new Error("ready without canonical lineage");
  outage = false;
  await waitFor(async () => { try { return (await fetch(`${b}/health`)).ok; } catch { return false; } }, "host B");
  const catalogB = await (await fetch(`${b}/runtime/v1/catalog`, {
    headers: { authorization: `Bearer ${TOKEN}` },
  })).json();

  const c = startHost(29823, randomUUID());
  await waitFor(() => fetch(`${c}/health`).then(r => r.ok, () => false), "host C");
  const corrected = JSON.parse(readFileSync(join(dataDirs[2], "host-lineage.json"), "utf8")).hostStateLineageId;
  if (corrected !== platformLineage || proposals.length !== 1) throw new Error("stale local lineage or duplicate proposal");

  if (!platformLineage) throw new Error("platform lineage was never registered");
  if (catalogA.hostStateLineageId !== platformLineage) throw new Error("host A lineage != platform");
  if (catalogB.hostStateLineageId !== platformLineage) throw new Error("host B lineage != platform");
  if (catalogA.hostStateLineageId !== catalogB.hostStateLineageId) throw new Error("dual-replica lineage mismatch");

  const fileA = JSON.parse(readFileSync(join(dataDirs[0], "host-lineage.json"), "utf8")).hostStateLineageId;
  const fileB = JSON.parse(readFileSync(join(dataDirs[1], "host-lineage.json"), "utf8")).hostStateLineageId;
  if (fileA !== fileB || fileA !== platformLineage) throw new Error("local lineage files diverged");

  console.log(JSON.stringify({
    ok: true,
    s3DualReplicaLineage: true,
    platformAuthoritative: true,
    failedLookups,
    staleLocalCorrected: true,
    uniquePlatformRow: true,
    hostStateLineageId: platformLineage,
    proposals: proposals.length,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 600) }, null, 2));
} finally {
  for (const child of children) child.kill("SIGKILL");
  platform.close();
  setTimeout(() => process.exit(exitCode), 100);
}
