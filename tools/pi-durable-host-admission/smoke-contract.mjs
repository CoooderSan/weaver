/**
 * Contract smoke: validate the adapter's real request/response bodies against
 * the repository's source-of-truth JSON Schema (runtime-adapter.schema.json),
 * not a hand-copied field list.
 */
import http from "node:http";
import { spawn } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import { validate } from "./src/schema-lite.mjs";

const SCHEMA = JSON.parse(readFileSync("../../contracts/platform/schemas/runtime-adapter.schema.json", "utf8"));
const TOKEN = "contract-platform-token";
const RUNTIME_ID = randomUUID();
const RUN_ID = randomUUID();
const dataDir = mkdtempSync(join(tmpdir(), "pi-durable-contract-"));
const captured = { accepted: null, batches: [], result: null };

const mcp = http.createServer(async (req, res) => {
  if (req.method === "DELETE") {
    res.writeHead(200).end();
    return;
  }
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  const result = body.method === "initialize"
    ? { protocolVersion: "2026-07-28", capabilities: { tools: {} }, serverInfo: { name: "fake", version: "0" } }
    : body.method === "tools/list"
      ? { tools: [{ name: "get_summary", description: "fake", inputSchema: { type: "object" } }] }
      : body.method === "tools/call"
        ? { content: [{ type: "text", text: "contract payload" }] }
        : {};
  res.writeHead(200, { "content-type": "application/json" })
    .end(JSON.stringify({ jsonrpc: "2.0", id: body.id, result }));
});
await new Promise((resolve) => mcp.listen(0, "127.0.0.1", resolve));
const mcpUrl = `http://127.0.0.1:${mcp.address().port}`;

const callback = http.createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  if (req.url.endsWith("/events")) captured.batches.push(body);
  if (req.url.endsWith("/result")) captured.result = body;
  res.writeHead(200).end("{}");
});
await new Promise((resolve) => callback.listen(0, "127.0.0.1", resolve));
const callbackBaseUrl = `http://127.0.0.1:${callback.address().port}`;

const port = 20500 + Math.floor(Math.random() * 400);
const base = `http://127.0.0.1:${port}`;
let log = "";
const host = spawn(process.execPath, ["src/host.mjs"], {
  env: {
    ...process.env, PORT: String(port), WEAVER_PLATFORM_TOKEN: TOKEN,
    WEAVER_RUNTIME_ID: RUNTIME_ID, WEAVER_DATA_DIR: dataDir,
  },
  stdio: ["ignore", "pipe", "pipe"],
});
host.stdout.on("data", (chunk) => (log += chunk));
host.stderr.on("data", (chunk) => (log += chunk));

async function waitFor(predicate, label, timeoutMs = 30000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  throw new Error(`timeout waiting for ${label}\nlog:\n${log}`.slice(0, 1200));
}

let exitCode = 0;
try {
  await waitFor(async () => { try { return (await fetch(`${base}/health`)).ok; } catch { return false; } }, "health");
  const accepted = await fetch(`${base}/runtime/v1/runs`, {
    method: "POST",
    headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify({
      runId: RUN_ID,
      deploymentRevisionId: randomUUID(),
      agentVersionId: randomUUID(),
      runtimeId: RUNTIME_ID,
      artifact: { uri: "weaver-agent-data:sha256:" + "a".repeat(64), digest: "sha256:" + "a".repeat(64), manifest: {} },
      input: { message: "contract check" },
      mcpServers: [{ id: "fake", transport: "streamable-http", url: mcpUrl, auth: { mode: "none" }, toolAllowlist: ["get_summary"] }],
      callbackBaseUrl,
    }),
  });
  captured.accepted = await accepted.json();
  if (accepted.status !== 202) throw new Error(`expected 202, got ${accepted.status}`);
  await waitFor(() => captured.result !== null && captured.batches.length > 0, "callbacks");

  const errors = [];
  errors.push(...validate(SCHEMA, { $ref: "#/$defs/RunAccepted" }, captured.accepted).map((e) => `accepted ${e}`));
  captured.batches.forEach((batch, index) => {
    errors.push(...validate(SCHEMA, { $ref: "#/$defs/RunEventBatch" }, batch).map((e) => `batch[${index}] ${e}`));
    for (const event of batch.events ?? []) {
      errors.push(...validate(SCHEMA, { $ref: "#/$defs/RunEvent" }, event).map((e) => `event ${e}`));
      if (event.runId !== RUN_ID) errors.push(`event runId mismatch: ${event.runId}`);
    }
  });
  errors.push(...validate(SCHEMA, { $ref: "#/$defs/RunResult" }, captured.result).map((e) => `result ${e}`));

  if (errors.length > 0) throw new Error(`schema violations:\n${errors.join("\n")}`);

  // Optional: publish the captured bodies as cross-language contract fixtures.
  const fixtureDir = process.env.WEAVER_FIXTURE_DIR;
  if (fixtureDir) {
    mkdirSync(fixtureDir, { recursive: true });
    writeFileSync(`${fixtureDir}/run-accepted.json`, JSON.stringify(captured.accepted, null, 2) + "\n");
    writeFileSync(`${fixtureDir}/run-events.json`, JSON.stringify(
      captured.batches.flatMap((batch) => batch.events), null, 2) + "\n");
    writeFileSync(`${fixtureDir}/run-result.json`, JSON.stringify(captured.result, null, 2) + "\n");
  }
  console.log(JSON.stringify({
    ok: true,
    accepted: true,
    events: captured.batches.flatMap((batch) => batch.events.map((event) => event.type)),
    resultOutcome: captured.result.outcome,
    schema: SCHEMA.$id ?? "runtime-adapter",
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure) }, null, 2));
} finally {
  host.kill("SIGKILL");
  callback.close();
  mcp.close();
  setTimeout(() => process.exit(exitCode), 100);
}
