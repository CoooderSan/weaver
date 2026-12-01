#!/usr/bin/env node
/**
 * Local end-to-end bootstrap for Weaver (Pi-only).
 *
 * Starts PostgreSQL (Docker), the Java control plane, and the pi-durable runtime host,
 * then registers a Runtime → Agent → immutable version → Deployment, submits a Run, and
 * reports the terminal result. Everything is wired the way the production control plane
 * dispatches, but with local credentials and a local model.
 *
 * Usage:
 *   DEEPSEEK_API_KEY=sk-... node scripts/local-dev.mjs   # real DeepSeek model
 *   node scripts/local-dev.mjs --model faux              # no key, local faux model
 *   node scripts/local-dev.mjs --once                    # run once, then stop everything
 *   node scripts/local-dev.mjs --down                    # stop the local stack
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
const PG_NAME = "weaver-pg";

const args = process.argv.slice(2);
const WANT_DOWN = args.includes("--down");
const ONCE = args.includes("--once");
const MODEL_MODE = args.includes("--model") ? args[args.indexOf("--model") + 1] ?? "real"
  : (process.env.DEEPSEEK_API_KEY ? "real" : "faux");
const MODEL_ID = process.env.WEAVER_MODEL_ID ?? "deepseek-flash";

const children = new Set();
const running = new Set();

function log(...msg) { console.log("[local-dev]", ...msg); }
function die(...msg) { console.error("[local-dev]", ...msg); cleanup(); process.exit(1); }

function spawnLogged(cmd, args, opts = {}) {
  const child = spawn(cmd, args, { stdio: ["ignore", "inherit", "inherit"], ...opts });
  children.add(child);
  child.on("exit", (code, signal) => {
    children.delete(child);
    if (code !== 0 && !signal) log(`${cmd} exited with ${code}`);
  });
  return child;
}

function run(cmd, args, opts = {}) {
  const res = spawnSync(cmd, args, { encoding: "utf8", ...opts });
  return res;
}

function killPort(port) {
  const res = run("lsof", ["-ti", `TCP:${port}`, "-s", "TCP:LISTEN"]);
  if (res.status === 0 && res.stdout.trim()) {
    for (const pid of res.stdout.trim().split("\n")) run("kill", [pid.trim()]);
  }
}

function cleanup() {
  for (const child of children) child.kill("SIGTERM");
  killPort(HOST_PORT);
  killPort(API_PORT);
  run("docker", ["rm", "-f", PG_NAME]);
}

async function waitFor(fn, label, timeoutMs = 90_000) {
  const start = Date.now();
  while (Date.now() - start < timeoutMs) {
    try { if (await fn()) return; } catch { /* retry */ }
    await sleep(1000);
  }
  die(`timed out waiting for ${label}`);
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function ensurePg() {
  run("docker", ["rm", "-f", PG_NAME]);
  const res = run("docker", ["run", "-d", "--name", PG_NAME, "-p", "5432:5432",
    "-e", "POSTGRES_USER=weaver", "-e", "POSTGRES_PASSWORD=weaver", "-e", "POSTGRES_DB=weaver",
    "postgres:16"]);
  if (res.status !== 0) die("failed to start PostgreSQL container");
  await waitFor(async () => {
    const r = run("docker", ["exec", PG_NAME, "pg_isready", "-U", "weaver"]);
    return r.status === 0 && r.stdout.includes("accepting");
  }, "PostgreSQL");
  log("PostgreSQL ready");
}

async function startApi() {
  const args = [
    "-f", "apps/platform-api/pom.xml", "spring-boot:run",
    "-Dspring-boot.run.arguments=" +
      `--spring.profiles.active=local --server.port=${API_PORT}` +
      " --weaver.platform.admission.worker-enabled=true" +
      " --weaver.platform.dispatcher.enabled=true" +
      ` --weaver.platform.public-base-url=http://localhost:${API_PORT}` +
      ` --weaver.platform.local.platform-token=${RUNTIME_TOKEN}`,
  ];
  spawnLogged("./mvnw", args, { cwd: REPO });
  await waitFor(async () => {
    const res = await fetch(`${BASE}/actuator/health`).catch(() => null);
    return res?.ok ?? false;
  }, "control-plane API");
  log(`control plane up on :${API_PORT}`);
}

async function http(method, path, body, token = USER_TOKEN) {
  const res = await fetch(BASE + path, {
    method,
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${token}`,
      "Idempotency-Key": randomUUID(),
    },
    ...(body ? { body: JSON.stringify(body) } : {}),
  });
  const text = await res.text();
  if (!res.ok && res.status !== 409) throw new Error(`${method} ${path} -> ${res.status}: ${text}`);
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
    const r = run("npm", ["install", "--ignore-scripts"], { cwd: HOST_DIR });
    if (r.status !== 0) die("npm install failed in the runtime host");
  }
  const dataDir = mkdtempSync(join(tmpdir(), "weaver-local-"));
  running.add(dataDir);
  const env = {
    ...process.env,
    PORT: String(HOST_PORT),
    WEAVER_PLATFORM_TOKEN: RUNTIME_TOKEN,
    WEAVER_PLATFORM_URL: BASE,
    WEAVER_RUNTIME_ID: runtimeId,
    WEAVER_MODEL_MODE: MODEL_MODE,
    ...(MODEL_MODE === "real" ? { WEAVER_MODEL_ID: MODEL_ID } : {}),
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

async function catalogDigest() {
  const res = await fetch(`${HOST_BASE}/runtime/v1/catalog`, {
    headers: { Authorization: `Bearer ${RUNTIME_TOKEN}` },
  });
  const body = await res.json();
  return body.catalogDigest;
}

async function main() {
  if (WANT_DOWN) { log("stopping the local stack"); cleanup(); return; }

  if (!MODEL_MODE || !["real", "faux"].includes(MODEL_MODE)) die("--model must be real or faux");
  if (MODEL_MODE === "real" && !process.env.DEEPSEEK_API_KEY) die("DEEPSEEK_API_KEY is required for --model real");

  process.on("SIGINT", () => { log("stopping…"); cleanup(); process.exit(0); });
  process.on("SIGTERM", () => { log("stopping…"); cleanup(); process.exit(0); });

  await ensurePg();
  await startApi();
  const runtimeId = await registerRuntime();
  await startHost(runtimeId);

  const agent = await http("POST", "/api/v1/agents", {
    name: `demo-agent-${Date.now()}`,
    description: "local end-to-end demo",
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
        prompt: "Always answer with exactly the token DEMO-OK-42 and nothing else.",
        tools: [],
        inputSchema: { type: "object", properties: {}, required: [], additionalProperties: false },
        outputSchema: { type: "object", properties: {}, required: [], additionalProperties: false },
      },
    },
  });
  log(`published immutable version ${publication.id} (${publication.digest})`);

  const deployment = await http("POST", "/api/v1/deployments", {
    name: `demo-deployment-${Date.now()}`,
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

  const run = await http("POST", "/api/v1/runs", { deploymentId: deployment.id, input: {} });
  log(`submitted run ${run.id}`);

  let terminal;
  await waitFor(async () => {
    const r = await http("GET", `/api/v1/runs/${run.id}`);
    if (["succeeded", "failed", "cancelled"].includes(r.status)) { terminal = r; return true; }
    return false;
  }, "run terminal state", 120_000);

  console.log("\n=== run result ===");
  console.log(JSON.stringify({
    status: terminal.status,
    output: terminal.result?.output,
    outcome: terminal.result?.outcome,
    usage: terminal.result?.usage,
  }, null, 2));

  if (ONCE) { log("--once: stopping the local stack"); cleanup(); return; }
  log(`stack stays up — control plane ${BASE}, host ${HOST_BASE}`);
  log("submit more runs via the API, or Ctrl+C to stop");
}

main().catch((err) => { console.error("[local-dev]", err); cleanup(); process.exit(1); });
