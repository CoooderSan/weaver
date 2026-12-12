#!/usr/bin/env node
/**
 * Local end-to-end bootstrap for Weaver (Pi-only).
 *
 * Starts PostgreSQL (Docker), the Java control plane, and the pi-durable runtime host,
 * then publishes a Hello World agent and demonstrates admission, invocation, and replay.
 *
 * Usage:
 *   DEEPSEEK_API_KEY=sk-... node scripts/local-dev.mjs   # real DeepSeek model
 *   node scripts/local-dev.mjs --model faux              # no key, local faux model
 *   node scripts/local-dev.mjs --once                    # run once, then stop everything
 *   Ctrl+C                                              # stop this instance
 *
 * Environment:
 *   DEEPSEEK_API_KEY   real-model key (also sets --model real)
 *   WEAVER_MODEL_ID    model id, default deepseek-flash
 *   WEAVER_API_PORT    control-plane port, default 18080
 *   WEAVER_HOST_PORT   runtime-host port, default 8092
 */
/* global fetch, setTimeout -- Node 内置全局，eslint.config.js 只声明了 Buffer/console/process */
import { spawn, spawnSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { existsSync, mkdtempSync } from "node:fs";
import { createServer } from "node:http";
import { createServer as createPortProbe } from "node:net";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const REPO = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const HOST_DIR = join(REPO, "tools", "pi-durable-host-admission");

const API_PORT = Number(process.env.WEAVER_API_PORT ?? 18080);
const HOST_PORT = Number(process.env.WEAVER_HOST_PORT ?? 8092);
const BASE = `http://127.0.0.1:${API_PORT}`;
const HOST_BASE = `http://127.0.0.1:${HOST_PORT}`;

// Local credential model. The runtime host uses ONE token for both the inbound
// platform→host surface and the outbound host→platform heartbeat, so the platform's
// platform-token and runtime-token must be aligned (the default application.yaml keeps
// them distinct, which makes heartbeats 403). We align them here.
const USER_TOKEN = "local-user-token";
const RUNTIME_TOKEN = "local-runtime-token";

const RELEASE_DIGEST = "sha256:" + "b".repeat(64);
const COMPOSITION_ID = "demo-composition";
const POLICY_ID = "platform-default";
const ADAPTER_VERSION = "pi-durable-1.3.0";
const INVOCATION_KEY = "hello-world";
const GREETING = "Hello, world!";

const args = process.argv.slice(2);
const ONCE = args.includes("--once");
const MODEL_MODE = args.includes("--model") ? args[args.indexOf("--model") + 1] ?? "real"
  : (process.env.DEEPSEEK_API_KEY ? "real" : "faux");
const MODEL_ID = process.env.WEAVER_MODEL_ID ?? "deepseek-flash";

const children = new Set();
let pgContainer;
let modelServer;
let childFailure;

function log(...msg) { console.log("[local-dev]", ...msg); }
function die(...msg) { console.error("[local-dev]", ...msg); cleanup(); process.exit(1); }

function spawnLogged(cmd, args, opts = {}) {
  const child = spawn(cmd, args, { stdio: ["ignore", "inherit", "inherit"], ...opts });
  children.add(child);
  child.once("error", (error) => { childFailure = error; });
  child.on("exit", (code, signal) => {
    children.delete(child);
    childFailure ??= new Error(`${cmd} exited (${signal ?? code})`);
  });
  return child;
}

function run(cmd, args, opts = {}) {
  const res = spawnSync(cmd, args, { encoding: "utf8", ...opts });
  return res;
}

function cleanup() {
  for (const child of children) child.kill("SIGTERM");
  if (modelServer) {
    modelServer.close();
    modelServer.closeAllConnections();
    modelServer = undefined;
  }
  if (pgContainer) {
    const stopped = run("docker", ["stop", "--time", "3", pgContainer]);
    if (stopped.status !== 0) console.error("[local-dev] could not stop demo container:", pgContainer);
    pgContainer = undefined;
  }
}

async function waitFor(fn, label, timeoutMs = 90_000) {
  const start = Date.now();
  while (Date.now() - start < timeoutMs) {
    if (childFailure) throw childFailure;
    try { if (await fn()) return; } catch { /* retry */ }
    await sleep(1000);
  }
  die(`timed out waiting for ${label}`);
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function ensurePg() {
  const res = run("docker", ["run", "-d", "--rm", "-p", "127.0.0.1::5432",
    "-e", "POSTGRES_USER=weaver", "-e", "POSTGRES_PASSWORD=weaver", "-e", "POSTGRES_DB=weaver",
    "postgres:16"]);
  const id = res.stdout?.trim();
  if (res.status !== 0 || !id || !/^[a-f0-9]{64}$/.test(id)) {
    throw new Error(`failed to start the demo PostgreSQL container: ${res.stderr?.trim() || res.error?.message || "missing container ID"}`);
  }
  pgContainer = id;
  const published = run("docker", ["port", pgContainer, "5432/tcp"]);
  const port = published.stdout?.trim().match(/^127\.0\.0\.1:(\d+)$/)?.[1];
  if (published.status !== 0 || !port) throw new Error("could not resolve the demo PostgreSQL port");
  await waitFor(async () => {
    const r = run("docker", ["exec", pgContainer, "pg_isready", "-h", "127.0.0.1", "-U", "weaver"]);
    return r.status === 0 && r.stdout.includes("accepting");
  }, "PostgreSQL");
  log("PostgreSQL ready");
  return port;
}

function requireFreePort(port) {
  return new Promise((resolve, reject) => {
    const probe = createPortProbe();
    probe.once("error", (error) => reject(new Error(`Cannot bind demo port ${port}: ${error.message}`)));
    probe.listen(port, "127.0.0.1", () => probe.close(resolve));
  });
}

async function startApi(databasePort) {
  const args = [
    "-f", "apps/platform-api/pom.xml", "spring-boot:run",
    "-Dspring-boot.run.arguments=" +
      `--spring.profiles.active=local --server.address=127.0.0.1 --server.port=${API_PORT}` +
      ` --spring.datasource.url=jdbc:postgresql://127.0.0.1:${databasePort}/weaver` +
      " --spring.datasource.username=weaver --spring.datasource.password=weaver" +
      " --weaver.platform.admission.worker-enabled=true" +
      " --weaver.platform.dispatcher.enabled=true" +
      ` --weaver.platform.public-base-url=http://localhost:${API_PORT}` +
      ` --weaver.platform.local.user-token=${USER_TOKEN}` +
      ` --weaver.platform.local.runtime-token=${RUNTIME_TOKEN}` +
      ` --weaver.platform.local.platform-token=${RUNTIME_TOKEN}`,
  ];
  spawnLogged("./mvnw", args, { cwd: REPO });
  await waitFor(async () => {
    const res = await fetch(`${BASE}/actuator/health`).catch(() => null);
    return res?.ok ?? false;
  }, "control-plane API");
  log(`control plane up on :${API_PORT}`);
}

async function http(method, path, body, idempotencyKey = randomUUID(), extraHeaders = {}) {
  const headers = {
    "Content-Type": "application/json",
    Authorization: `Bearer ${USER_TOKEN}`,
    "Idempotency-Key": idempotencyKey,
    ...extraHeaders,
  };
  const res = await fetch(BASE + path, {
    method,
    headers,
    ...(body ? { body: JSON.stringify(body) } : {}),
  });
  const text = await res.text();
  if (!res.ok) throw new Error(`${method} ${path} -> ${res.status}: ${text}`);
  return text ? JSON.parse(text) : {};
}

async function registerRuntime() {
  const runtime = await http("POST", "/api/v1/runtimes", {
    name: "local-pi-runtime",
    adapterVersion: ADAPTER_VERSION,
    endpoint: `${HOST_BASE}`,
    capabilities: ["pi-runtime"],
    studio: { enabled: false, baseUrl: `http://localhost:${API_PORT}`, sessionDeepLink: "none", navigationVersion: "v1" },
  });
  log(`registered runtime ${runtime.id}`);
  return runtime.id;
}

async function startHost(runtimeId) {
  if (!existsSync(join(HOST_DIR, "node_modules"))) {
    log("installing runtime-host dependencies…");
    const r = run("npm", ["ci", "--ignore-scripts"], { cwd: HOST_DIR });
    if (r.status !== 0) die("npm install failed in the runtime host");
  }
  const dataDir = mkdtempSync(join(tmpdir(), "weaver-local-"));
  const env = {
    ...process.env,
    PORT: String(HOST_PORT),
    WEAVER_BIND_HOST: "127.0.0.1",
    WEAVER_STORAGE_URL: "",
    WEAVER_POD_IP: "",
    WEAVER_PLATFORM_TOKEN: RUNTIME_TOKEN,
    WEAVER_PLATFORM_URL: BASE,
    WEAVER_RUNTIME_ID: runtimeId,
    ...(MODEL_MODE === "real"
      ? { WEAVER_MODEL_MODE: "real", WEAVER_MODEL_ID: MODEL_ID }
      : { WEAVER_MODEL_MODE: "loopback", WEAVER_LOOPBACK_BASE_URL: await startFauxModel() }),
    WEAVER_DATA_DIR: dataDir,
    WEAVER_RUNTIME_RELEASE_DIGEST: RELEASE_DIGEST,
    WEAVER_COMPOSITION_ID: COMPOSITION_ID,
    WEAVER_POLICY_ID: POLICY_ID,
  };
  spawnLogged(process.env.WEAVER_NODE_EXECUTABLE ?? "node", ["src/host.mjs"], { cwd: HOST_DIR, env });
  await waitFor(async () => {
    const res = await fetch(`${HOST_BASE}/health`).catch(() => null);
    return res?.ok ?? false;
  }, "runtime host");
  log(`runtime host up on :${HOST_PORT} (model=${MODEL_MODE})`);
  await waitFor(async () => {
    const list = await http("GET", "/api/v1/runtimes");
    return list.items?.some((r) => r.id === runtimeId && r.health === "healthy");
  }, "runtime heartbeat");
  log("runtime heartbeat healthy");
}

/** Serve a deterministic model response while Pi still uses its real HTTP provider path. */
async function startFauxModel() {
  modelServer = createServer((request, response) => {
    request.resume();
    const chunk = (delta, finishReason) => `data: ${JSON.stringify({
      id: "hello-world", object: "chat.completion.chunk", model: "loopback-1",
      choices: [{ index: 0, delta, finish_reason: finishReason }],
    })}\n\n`;
    response.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache" });
    response.write(chunk({ role: "assistant", content: GREETING }, null));
    response.write(chunk({}, "stop"));
    response.end("data: [DONE]\n\n");
  });
  await new Promise((resolve, reject) => {
    modelServer.once("error", reject);
    modelServer.listen(0, "127.0.0.1", resolve);
  });
  return `http://127.0.0.1:${modelServer.address().port}/v1`;
}

async function catalogDigest() {
  const res = await fetch(`${HOST_BASE}/runtime/v1/catalog`, {
    headers: { Authorization: `Bearer ${RUNTIME_TOKEN}` },
  });
  const body = await res.json();
  return body.catalogDigest;
}

async function main() {
  if (args.includes("--down")) throw new Error("Stop the demo in the terminal that started it with Ctrl+C.");
  if (!MODEL_MODE || !["real", "faux"].includes(MODEL_MODE)) die("--model must be real or faux");
  if (MODEL_MODE === "real" && !process.env.DEEPSEEK_API_KEY) die("DEEPSEEK_API_KEY is required for --model real");
  if (![API_PORT, HOST_PORT].every((port) => Number.isInteger(port) && port >= 1 && port <= 65535)
      || API_PORT === HOST_PORT) {
    throw new Error("WEAVER_API_PORT and WEAVER_HOST_PORT must be distinct TCP ports from 1 to 65535.");
  }

  process.on("SIGINT", () => { log("stopping…"); cleanup(); process.exit(0); });
  process.on("SIGTERM", () => { log("stopping…"); cleanup(); process.exit(0); });

  await requireFreePort(API_PORT);
  await requireFreePort(HOST_PORT);
  await startApi(await ensurePg());
  const runtimeId = await registerRuntime();
  await startHost(runtimeId);

  const agent = await http("POST", "/api/v1/agents", {
    name: INVOCATION_KEY,
    description: "Hello World quick start",
    owner: "local-development",
  });
  log(`registered agent ${agent.id}`);

  const publication = await http("POST", `/api/v1/agents/${agent.id}/publications`, {
    version: "1.0.0",
    source: {
      kind: "declarative",
      runtimeId,
      compositionId: COMPOSITION_ID,
      runtimeReleaseDigest: RELEASE_DIGEST,
      catalogDigest: await catalogDigest(),
      definition: {
        prompt: `Reply with exactly "${GREETING}" as plain text, with no quotation marks.`,
        tools: [],
        inputSchema: { type: "object", properties: {}, required: [], additionalProperties: false },
        outputSchema: { type: "object", properties: {}, required: [], additionalProperties: false },
      },
    },
  });
  log(`published immutable version ${publication.id} (${publication.digest})`);

  const deployment = await http("POST", "/api/v1/deployments", {
    name: INVOCATION_KEY,
    agentVersionId: publication.id,
    runtimeId,
    configuration: { policyId: POLICY_ID, policyVersion: 1, timeoutMs: 60000, maxOutputTokens: 1024 },
  });
  log(`created deployment ${deployment.id}`);

  await waitFor(async () => {
    const admission = await http("GET", `/api/v1/deployments/${deployment.id}/admission`);
    return admission.status === "ready";
  }, "deployment admission");
  log("deployment admitted (host-receipt ready)");

  await http("PUT", `/api/v1/deployments/${deployment.id}/invocation-key`, { invocationKey: INVOCATION_KEY });
  const invoker = await http("POST", "/api/v1/invokers", { subject: "local-dev" });
  const issued = await http("POST", `/api/v1/invokers/${invoker.id}/credentials`);
  await http("PUT", `/api/v1/invokers/${invoker.id}/deployments/${deployment.id}`);
  log(`issued invoker ${invoker.id} (secret only in this process, not logged)`);
  const invokerHeader = { "X-Weaver-Invoker-Credential": issued.secret };
  const path = `/api/v1/invocations/by-key/${INVOCATION_KEY}/runs`;
  const idempotencyKey = randomUUID();
  const request = { input: {} };
  const run = await http("POST", path, request, idempotencyKey, invokerHeader);
  const replay = await http("POST", path, request, idempotencyKey, invokerHeader);
  if (!run.id || replay.id !== run.id) throw new Error("retry did not return the same Run");
  if (run.deploymentRevisionId !== deployment.activeRevisionId) throw new Error("Run revision does not match the deployment");
  log(`submitted run ${run.id}`);

  let terminal;
  await waitFor(async () => {
    const r = await http("GET", `/api/v1/runs/${run.id}`);
    if (["succeeded", "failed", "cancelled"].includes(r.status)) { terminal = r; return true; }
    return false;
  }, "run terminal state", 120_000);

  if (terminal.status !== "succeeded" || terminal.result?.output !== GREETING) {
    throw new Error(`Hello World did not succeed with the expected greeting (status: ${terminal.status})`);
  }
  const { events } = await http("GET", `/api/v1/runs/${run.id}/events`);
  if (!Array.isArray(events) || events.length === 0) throw new Error("Run did not record any events");

  console.log("\n=== run result ===");
  console.log(JSON.stringify({
    invocationKey: INVOCATION_KEY,
    runId: run.id,
    replayRunId: replay.id,
    deploymentRevisionId: run.deploymentRevisionId,
    status: terminal.status,
    output: terminal.result?.output,
    outcome: terminal.result?.outcome,
    usage: terminal.result?.usage,
    eventTypes: events.map((event) => event.type),
  }, null, 2));

  if (ONCE) { log("--once: stopping the local stack"); cleanup(); return; }
  log(`stack stays up — control plane ${BASE}, host ${HOST_BASE}`);
  log("submit more runs via the API, or Ctrl+C to stop");
}

main().catch((err) => { console.error("[local-dev]", err); cleanup(); process.exit(1); });
