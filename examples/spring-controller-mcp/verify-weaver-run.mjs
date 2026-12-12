#!/usr/bin/env node
/**
 * 用现有 Deployment mcpServers 让 Weaver Agent 调用目录示例，并核对 Run 详情。
 *
 * 不改共享生产默认，也不放宽空 tools: []。本脚本用隔离演示 composition，经
 * WEAVER_COMPOSITION_TOOLS 把唯一工具 mcp__catalog__get_quote 写入 host catalog，
 * definition.tools / composition.tools / Deployment allowlist 走同一条发布校验。
 * 管理 Bearer 只做 fixture（runtime/agent/publication/deployment/bind key/签发 invoker）。
 * 真正创建 Run 与读回详情走 `/api/v1/invocations/by-key/...` 和 invoker 凭证，不带管理 Bearer。
 *
 * 用法（仓库根目录）：
 *   ./mvnw -B -f examples/spring-controller-mcp/pom.xml -DskipTests package
 *   ./mvnw -B -f apps/platform-api/pom.xml -DskipTests package
 *   node examples/spring-controller-mcp/verify-weaver-run.mjs
 */
import { spawn, spawnSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { existsSync, mkdtempSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const REPO = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
const HOST_DIR = join(REPO, "tools", "pi-durable-host-admission");
const CATALOG_JAR = join(
  REPO,
  "examples/spring-controller-mcp/catalog-service/target/catalog-service-0.1.0-SNAPSHOT.jar",
);
const API_JAR = join(REPO, "apps/platform-api/target/platform-api-0.1.0-SNAPSHOT.jar");

const API_PORT = Number(process.env.WEAVER_API_PORT ?? 18081);
const HOST_PORT = Number(process.env.WEAVER_HOST_PORT ?? 8093);
const CATALOG_PORT = Number(process.env.CATALOG_PORT ?? 8081);
const BASE = `http://127.0.0.1:${API_PORT}`;
const HOST_BASE = `http://127.0.0.1:${HOST_PORT}`;
const CATALOG_BASE = `http://127.0.0.1:${CATALOG_PORT}`;
const MCP_URL = `${CATALOG_BASE}/mcp`;

const USER_TOKEN = "local-user-token";
const RUNTIME_TOKEN = "local-runtime-token";
const RELEASE_DIGEST = "sha256:" + "b".repeat(64);
const COMPOSITION_ID = "demo-catalog-quote";
const CATALOG_TOOL = "mcp__catalog__get_quote";
const POLICY_ID = "platform-default";
const ADAPTER_VERSION = "pi-durable-1.3.0";
const SUFFIX = randomUUID().slice(0, 8);
const INVOCATION_KEY = `catalog-quote-${SUFFIX}`;

const children = new Set();
let pgContainer;
let modelServer;

function log(...message) {
  console.log("[catalog-mcp]", ...message);
}

function shell(command, args, opts = {}) {
  return spawnSync(command, args, { encoding: "utf8", ...opts });
}

function spawnLogged(command, args, opts = {}) {
  const child = spawn(command, args, { stdio: ["ignore", "inherit", "inherit"], ...opts });
  children.add(child);
  child.on("exit", () => children.delete(child));
  return child;
}

function cleanup() {
  for (const child of children) child.kill("SIGTERM");
  if (modelServer) {
    modelServer.close();
    modelServer = undefined;
  }
  if (pgContainer) {
    shell("docker", ["stop", "--time", "3", pgContainer]);
    pgContainer = undefined;
  }
}

const sleep = (ms) => new Promise((resolveSleep) => setTimeout(resolveSleep, ms));

async function waitFor(fn, label, timeoutMs = 120_000) {
  const start = Date.now();
  let lastError;
  while (Date.now() - start < timeoutMs) {
    try {
      if (await fn()) return;
    } catch (error) {
      lastError = error;
    }
    await sleep(500);
  }
  throw new Error(`timed out waiting for ${label}${lastError ? `: ${lastError.message}` : ""}`);
}

/**
 * Docker 可用时起一个只监听回环的 PostgreSQL；否则要求本机库已经可连。
 *
 * @returns {Promise<string>} JDBC URL
 */
async function ensureDatabase() {
  const configured = process.env.WEAVER_DATABASE_URL;
  if (configured) return configured;
  const docker = shell("docker", ["version", "--format", "{{.Server.Version}}"]);
  if (docker.status === 0) {
    const started = shell("docker", ["run", "-d", "--rm", "-p", "127.0.0.1::5432",
      "-e", "POSTGRES_USER=weaver", "-e", "POSTGRES_PASSWORD=weaver", "-e", "POSTGRES_DB=weaver",
      "postgres:16"]);
    const id = started.stdout?.trim();
    if (started.status !== 0 || !id) {
      throw new Error(`failed to start PostgreSQL: ${started.stderr?.trim()}`);
    }
    pgContainer = id;
    const published = shell("docker", ["port", pgContainer, "5432/tcp"]);
    const port = published.stdout?.trim().match(/^127\.0\.0\.1:(\d+)$/)?.[1];
    if (!port) throw new Error("could not resolve the PostgreSQL port");
    await waitFor(() => {
      const ready = shell("docker", ["exec", pgContainer, "pg_isready", "-h", "127.0.0.1", "-U", "weaver"]);
      return ready.status === 0 && ready.stdout.includes("accepting");
    }, "PostgreSQL");
    log(`PostgreSQL ready on 127.0.0.1:${port}`);
    return `jdbc:postgresql://127.0.0.1:${port}/weaver`;
  }
  return "jdbc:postgresql://127.0.0.1:5432/weaver";
}

/**
 * loopback 模型：第一轮让 codemode 调用目录工具，第二轮把工具结果原样作为最终回答。
 *
 * @returns {Promise<string>} OpenAI 兼容 base URL
 */
async function startLoopbackModel() {
  modelServer = createServer(async (request, response) => {
    const chunks = [];
    for await (const chunk of request) chunks.push(chunk);
    const body = JSON.parse(Buffer.concat(chunks).toString("utf8") || "{}");
    const sawTool = (body.messages ?? []).some((message) => message.role === "tool");
    const toolText = (body.messages ?? [])
      .filter((message) => message.role === "tool")
      .map((message) => typeof message.content === "string" ? message.content : JSON.stringify(message.content))
      .join("\n");
    const chunk = (delta, finishReason) => `data: ${JSON.stringify({
      id: "catalog-quote", object: "chat.completion.chunk", model: "loopback-1",
      choices: [{ index: 0, delta, finish_reason: finishReason }],
    })}\n\n`;
    response.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache" });
    if (!sawTool) {
      const code = [
        "try {",
        "  const r = await tools.mcp__catalog__get_quote({ sku: \"widget\" });",
        "  return typeof r === \"string\" ? r : JSON.stringify(r);",
        "} catch (error) {",
        "  return String(error && error.message ? error.message : error);",
        "}",
      ].join("\n");
      response.write(chunk({
        role: "assistant",
        tool_calls: [{
          index: 0, id: "call_catalog", type: "function",
          function: { name: "codemode", arguments: JSON.stringify({ code }) },
        }],
      }, null));
      response.write(chunk({}, "tool_calls"));
    } else {
      response.write(chunk({ role: "assistant", content: toolText || "missing tool result" }, null));
      response.write(chunk({}, "stop"));
    }
    response.end("data: [DONE]\n\n");
  });
  await new Promise((resolveListen, reject) => {
    modelServer.once("error", reject);
    modelServer.listen(0, "127.0.0.1", resolveListen);
  });
  return `http://127.0.0.1:${modelServer.address().port}/v1`;
}

async function http(method, path, body, idempotencyKey = randomUUID()) {
  const response = await fetch(BASE + path, {
    method,
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${USER_TOKEN}`,
      "Idempotency-Key": idempotencyKey,
    },
    ...(body ? { body: JSON.stringify(body) } : {}),
  });
  const text = await response.text();
  if (!response.ok) throw new Error(`${method} ${path} -> ${response.status}: ${text}`);
  return text ? JSON.parse(text) : {};
}

/**
 * 外部访客路径：只带调用方凭证，不带管理 Bearer。
 *
 * @param {string} method HTTP 方法
 * @param {string} path 以 /api 开头
 * @param {object|undefined} body JSON 体；GET 省略
 * @param {string} secret 一次性 invoker 明文
 * @param {string} [idempotencyKey] 幂等键
 * @returns {Promise<object>} 解析后的 JSON
 */
async function invokeHttp(method, path, body, secret, idempotencyKey = randomUUID()) {
  const response = await fetch(BASE + path, {
    method,
    headers: {
      "Content-Type": "application/json",
      "Idempotency-Key": idempotencyKey,
      "X-Weaver-Invoker-Credential": secret,
    },
    ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
  });
  const text = await response.text();
  if (!response.ok) throw new Error(`${method} ${path} -> ${response.status}: ${text}`);
  return text ? JSON.parse(text) : {};
}

async function main() {
  process.on("SIGINT", () => { cleanup(); process.exit(130); });
  process.on("SIGTERM", () => { cleanup(); process.exit(143); });

  const databaseUrl = await ensureDatabase();
  spawnLogged("java", ["-jar", CATALOG_JAR], { cwd: REPO });
  await waitFor(async () => (await fetch(`${CATALOG_BASE}/health`).catch(() => null))?.ok === true, "catalog-service");
  log(`catalog MCP ${MCP_URL}`);

  spawnLogged("java", [
    "-jar", API_JAR,
    "--spring.profiles.active=local",
    "--server.address=127.0.0.1",
    `--server.port=${API_PORT}`,
    `--spring.datasource.url=${databaseUrl}`,
    "--spring.datasource.username=weaver",
    "--spring.datasource.password=weaver",
    "--weaver.platform.admission.worker-enabled=true",
    "--weaver.platform.dispatcher.enabled=true",
    `--weaver.platform.public-base-url=${BASE}`,
    `--weaver.platform.local.user-token=${USER_TOKEN}`,
    `--weaver.platform.local.runtime-token=${RUNTIME_TOKEN}`,
    `--weaver.platform.local.platform-token=${RUNTIME_TOKEN}`,
  ], { cwd: REPO });
  await waitFor(async () => (await fetch(`${BASE}/actuator/health`).catch(() => null))?.ok === true, "platform-api");
  log(`control plane ${BASE}`);

  const runtime = await http("POST", "/api/v1/runtimes", {
    name: `catalog-pi-${SUFFIX}`,
    adapterVersion: ADAPTER_VERSION,
    endpoint: HOST_BASE,
    capabilities: ["pi-runtime"],
    studio: { enabled: false, baseUrl: BASE, sessionDeepLink: "none", navigationVersion: "v1" },
  });

  if (!existsSync(join(HOST_DIR, "node_modules"))) {
    if (shell("npm", ["ci", "--ignore-scripts"], { cwd: HOST_DIR }).status !== 0) {
      throw new Error("npm ci failed in tools/pi-durable-host-admission");
    }
  }
  const modelUrl = await startLoopbackModel();
  spawnLogged(process.execPath, ["src/host.mjs"], {
    cwd: HOST_DIR,
    env: {
      ...process.env,
      PORT: String(HOST_PORT),
      WEAVER_BIND_HOST: "127.0.0.1",
      WEAVER_STORAGE_URL: "",
      WEAVER_POD_IP: "",
      WEAVER_PLATFORM_TOKEN: RUNTIME_TOKEN,
      WEAVER_PLATFORM_URL: BASE,
      WEAVER_RUNTIME_ID: runtime.id,
      WEAVER_MODEL_MODE: "loopback",
      WEAVER_LOOPBACK_BASE_URL: modelUrl,
      WEAVER_DATA_DIR: mkdtempSync(join(tmpdir(), "weaver-catalog-mcp-")),
      WEAVER_RUNTIME_RELEASE_DIGEST: RELEASE_DIGEST,
      WEAVER_COMPOSITION_ID: COMPOSITION_ID,
      WEAVER_COMPOSITION_TOOLS: CATALOG_TOOL,
      WEAVER_POLICY_ID: POLICY_ID,
    },
  });
  await waitFor(async () => (await fetch(`${HOST_BASE}/health`).catch(() => null))?.ok === true, "runtime host");
  await waitFor(async () => {
    const list = await http("GET", "/api/v1/runtimes");
    return list.items?.some((item) => item.id === runtime.id && item.health === "healthy");
  }, "runtime heartbeat");

  const catalog = await (await fetch(`${HOST_BASE}/runtime/v1/catalog`, {
    headers: { Authorization: `Bearer ${RUNTIME_TOKEN}` },
  })).json();
  const compositionTools = catalog.compositions?.[0]?.tools ?? [];
  if (!compositionTools.includes(CATALOG_TOOL)) {
    throw new Error(`demo composition did not declare ${CATALOG_TOOL}: ${JSON.stringify(compositionTools)}`);
  }

  const agent = await http("POST", "/api/v1/agents", {
    name: INVOCATION_KEY,
    description: "Catalog quote via Controller MCP",
    owner: "local-development",
  });
  const publication = await http("POST", `/api/v1/agents/${agent.id}/publications`, {
    version: "1.0.0",
    source: {
      kind: "declarative",
      runtimeId: runtime.id,
      compositionId: COMPOSITION_ID,
      runtimeReleaseDigest: RELEASE_DIGEST,
      catalogDigest: catalog.catalogDigest,
      definition: {
        prompt: "Look up the catalog quote for sku widget by calling get_quote. Reply with the tool result only.",
        tools: [CATALOG_TOOL],
        inputSchema: { type: "object", properties: {}, required: [], additionalProperties: false },
        outputSchema: { type: "object", properties: {}, required: [], additionalProperties: false },
      },
    },
  });
  await http("PUT", `/api/v1/agent-versions/${publication.id}/remote-mcp-slots`, {
    remoteMcpSlots: [{
      id: "catalog",
      transport: "streamable-http",
      description: "Catalog controller exposed as MCP",
      required: true,
    }],
  });
  const mcpServers = [{
    id: "catalog",
    transport: "streamable-http",
    url: MCP_URL,
    auth: { headers: { "X-Catalog-Actor": "clerk" } },
    toolAllowlist: ["get_quote"],
  }];
  const deployment = await http("POST", "/api/v1/deployments", {
    name: INVOCATION_KEY,
    agentVersionId: publication.id,
    runtimeId: runtime.id,
    configuration: { policyId: POLICY_ID, policyVersion: 1, timeoutMs: 60000, maxOutputTokens: 1024 },
    mcpServers,
  });
  await waitFor(async () => {
    const admission = await http("GET", `/api/v1/deployments/${deployment.id}/admission`);
    return admission.status === "ready";
  }, "deployment admission");
  await http("PUT", `/api/v1/deployments/${deployment.id}/invocation-key`, { invocationKey: INVOCATION_KEY });

  const stored = await http("GET", `/api/v1/deployments/${deployment.id}`);
  const projected = stored.mcpServers?.[0];
  if (projected?.id !== "catalog" || !projected.toolAllowlist?.includes("get_quote")) {
    throw new Error(`deployment did not keep mcpServers: ${JSON.stringify(stored.mcpServers)}`);
  }

  const invoker = await http("POST", "/api/v1/invokers", { subject: `catalog-quote-${SUFFIX}` });
  const issued = await http("POST", `/api/v1/invokers/${invoker.id}/credentials`);
  await http("PUT", `/api/v1/invokers/${invoker.id}/deployments/${deployment.id}`);
  if (!issued.secret || !String(issued.secret).startsWith("wvk_")) {
    throw new Error("fixture did not issue an invoker credential");
  }

  const run = await invokeHttp(
    "POST",
    `/api/v1/invocations/by-key/${INVOCATION_KEY}/runs`,
    { input: {} },
    issued.secret,
  );
  let terminal;
  await waitFor(async () => {
    const current = await invokeHttp("GET", `/api/v1/runs/${run.id}`, undefined, issued.secret);
    if (["succeeded", "failed", "cancelled"].includes(current.status)) {
      terminal = current;
      return true;
    }
    return false;
  }, "run terminal state", 180_000);
  const events = await invokeHttp("GET", `/api/v1/runs/${run.id}/events`, undefined, issued.secret);
  const output = JSON.stringify(terminal.result?.output ?? "");
  const started = (events.events ?? []).find((event) => event.type === "run.started");
  const completed = (events.events ?? []).find((event) => event.type === "tool.call.completed");
  const denied = (events.events ?? []).find((event) => event.type === "tool.authorization.denied");
  const invocationDenied = (events.events ?? []).find((event) => event.type === "invocation.authorization.denied");
  const chainText = JSON.stringify(events);
  const report = {
    deploymentId: deployment.id,
    runId: run.id,
    invokerId: invoker.id,
    entry: "invocations/by-key",
    status: terminal.status,
    deploymentRevisionId: run.deploymentRevisionId,
    output: terminal.result?.output ?? null,
    summary: terminal.result?.summary ?? null,
    eventTypes: (events.events ?? []).map((event) => event.type),
    mcpTools: started?.payload?.mcpTools ?? null,
    discovery: started?.payload?.authorizationScope?.discovery ?? null,
    toolCompleted: completed?.payload ?? null,
    hostAttemptedDenied: denied?.payload ?? null,
    entryDenied: invocationDenied?.type ?? null,
  };
  console.log(JSON.stringify(report, null, 2));
  if (chainText.includes(issued.secret) || chainText.includes("wvk_")) {
    throw new Error("invoker secret leaked onto the readable chain");
  }
  if (output.includes("Script failed") || output.includes("Script error")) {
    throw new Error("platform Run details classified the controller result as a script failure");
  }
  if (terminal.status !== "succeeded" || !output.includes("Demo widget") || !output.includes("1250")) {
    throw new Error("platform Run details did not include the controller quote");
  }
  if (report.mcpTools !== 1) throw new Error(`expected one MCP tool, got ${report.mcpTools}`);
  if (started?.payload?.authorizationScope?.discovery !== "filter-only") {
    throw new Error("run.started missing discovery filter-only authorizationScope from Host");
  }
  const scopeText = JSON.stringify(started?.payload?.authorizationScope ?? {});
  if (scopeText.includes("listedTools") || scopeText.includes("filteredAtDiscovery")) {
    throw new Error("readable scope must not enumerate hidden discovery names");
  }
  if (completed?.payload?.decision !== "allow"
    || completed?.payload?.matched?.layer !== "host-attempted"
    || completed?.payload?.toolName !== "get_quote") {
    throw new Error("platform did not read back Host tool.call.completed for get_quote");
  }
  if (denied) {
    throw new Error("quote success path must not record a Host-attempted tool deny");
  }
  log(`platform run ${run.id} shows the controller quote via invoker`);
}

main()
  .catch((error) => {
    console.error("[catalog-mcp]", error);
    process.exitCode = 1;
  })
  .finally(() => {
    cleanup();
    // 子进程被关掉后不必继续占着事件循环
    setTimeout(() => process.exit(process.exitCode ?? 0), 300);
  });
