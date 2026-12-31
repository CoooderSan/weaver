/* global setTimeout */
/**
 * A runtime the platform can see.
 *
 * The host served `/health` for its own probes but never reported to the control plane, so the
 * console listed every pi-durable runtime as `unknown` and counted none as online. This asserts
 * the heartbeat the platform's contract asks for: identity, health, capabilities and the
 * configuration digest, sent with the runtime identity header the local filter requires.
 */
import { spawn } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import http from "node:http";

const TOKEN = "heartbeat-token";
const runtimeId = randomUUID();
const received = [];

const platform = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  // The host may also probe other endpoints (for example a restart claim) with no body at all.
  const raw = Buffer.concat(chunks).toString("utf8").trim();
  received.push({ url: req.url, method: req.method, authorization: req.headers.authorization,
    runtimeHeader: req.headers["x-weaver-runtime-id"], body: raw.length === 0 ? null : JSON.parse(raw) });
  if (req.url.endsWith("/host-lineage")) {
    return res.writeHead(200, { "content-type": "application/json" })
      .end(JSON.stringify({ hostStateLineageId: randomUUID() }));
  }
  res.writeHead(204).end();
});
await new Promise((resolve) => platform.listen(0, "127.0.0.1", resolve));

const host = spawn(process.execPath, ["src/host.mjs"], {
  env: { ...process.env, PORT: "29511", WEAVER_PLATFORM_TOKEN: TOKEN, WEAVER_RUNTIME_ID: runtimeId,
    WEAVER_PLATFORM_URL: `http://127.0.0.1:${platform.address().port}`,
    WEAVER_DATA_DIR: mkdtempSync(join(tmpdir(), "pi-heartbeat-")), WEAVER_MODEL_MODE: "loopback" },
  stdio: ["ignore", "pipe", "pipe"],
});
host.stderr.on("data", (chunk) => process.stderr.write(`[host] ${chunk}`));

let exitCode = 0;
try {
  // The host also reports host lineage on start; wait for the heartbeat specifically.
  const isHeartbeat = (entry) => entry.url.endsWith(`/internal/v1/runtimes/${runtimeId}/heartbeat`);
  const deadline = Date.now() + 20_000;
  while (Date.now() < deadline && !received.some(isHeartbeat)) await new Promise((resolve) => setTimeout(resolve, 100));
  const beat = received.find(isHeartbeat);
  if (beat === undefined) throw new Error("no heartbeat arrived");
  if (!beat.url.endsWith(`/internal/v1/runtimes/${runtimeId}/heartbeat`)) throw new Error(`wrong path ${beat.url}`);
  if (beat.authorization !== `Bearer ${TOKEN}`) throw new Error("heartbeat lacks the platform bearer");
  if (beat.runtimeHeader !== runtimeId) throw new Error("heartbeat lacks the runtime identity header");
  const body = beat.body;
  if (body.health !== "healthy") throw new Error(`health ${body.health}`);
  if (!/^sha256:[0-9a-f]{64}$/u.test(body.configDigest)) throw new Error("config digest malformed");
  if (!Array.isArray(body.capabilities) || !body.capabilities.includes("pi-runtime")) throw new Error("capabilities missing");
  if (typeof body.adapterVersion !== "string" || body.adapterVersion.length === 0) throw new Error("adapter version missing");
  if (!/^[A-Za-z0-9][A-Za-z0-9_.-]{0,159}$/u.test(body.runtimeInstanceId)) throw new Error("instance id malformed");
  if (typeof body.incarnationId !== "string" || body.incarnationId.length < 32) throw new Error("incarnation missing");

  console.log(JSON.stringify({ ok: true, heartbeats: received.length, adapterVersion: body.adapterVersion,
    capabilities: body.capabilities, health: body.health }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 300) }, null, 2));
} finally {
  host.kill("SIGKILL");
  platform.close();
  setTimeout(() => process.exit(exitCode), 100);
}
