#!/usr/bin/env node
/**
 * 同一测试 Deployment 配方：两条问候 + 一条 lookup_synthetic。
 *
 * 不改共享 hello-world / demo-composition。隔离 composition 声明
 * mcp__eval-recorder__lookup_synthetic，host 用 WEAVER_MCP_SEND_RUN_ID 把
 * X-Weaver-Run-Id 只发给测试 MCP。loopback 模型无厂商密钥。
 *
 * 用法（tools/agent-evals）：
 *   npm run prepare-eval-deployment
 * 保持进程；另一终端 source .eval/live.env 后 npm run eval。
 */
import { spawn, spawnSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { existsSync, mkdirSync, mkdtempSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { createServer as createPortProbe } from "node:net";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const EVALS_DIR = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const REPO = resolve(EVALS_DIR, "../..");
const HOST_DIR = join(REPO, "tools", "pi-durable-host-admission");

const API_PORT = Number(process.env.WEAVER_API_PORT ?? 18080);
const HOST_PORT = Number(process.env.WEAVER_HOST_PORT ?? 8092);
const MCP_PORT = Number(process.env.WEAVER_EVAL_MCP_PORT ?? 19090);
const BASE = `http://127.0.0.1:${API_PORT}`;
const HOST_BASE = `http://127.0.0.1:${HOST_PORT}`;
const MCP_URL = `http://127.0.0.1:${MCP_PORT}`;

const USER_TOKEN = "local-user-token";
const RUNTIME_TOKEN = "local-runtime-token";
const RELEASE_DIGEST = "sha256:" + "b".repeat(64);
const COMPOSITION_ID = "agent-evals-baseline";
const POLICY_ID = "platform-default";
const ADAPTER_VERSION = "pi-durable-1.3.0";
const INVOCATION_KEY = "agent-evals-baseline";
const MCP_ID = "eval-recorder";
const LOOKUP_TOOL = "mcp__eval-recorder__lookup_synthetic";
const GREETING = "Hello, world!";
const RECORD_ID = "rec-synthetic-42";

const children = new Set();
let pgContainer;
let modelServer;
let childFailure;

function log(...message) {
  console.log("[eval-deployment]", ...message);
}

function die(...message) {
  console.error("[eval-deployment]", ...message);
  cleanup();
  process.exit(1);
}

/**
 * 启动子进程并纳入清理列表。
 *
 * @param {string} command 可执行文件
 * @param {string[]} args 参数
 * @param {import("node:child_process").SpawnOptions} [opts] spawn 选项
 * @returns {import("node:child_process").ChildProcess} 子进程
 */
function spawnLogged(command, args, opts = {}) {
  const child = spawn(command, args, { stdio: ["ignore", "inherit", "inherit"], ...opts });
  children.add(child);
  child.once("error", (error) => {
    childFailure = error;
  });
  child.on("exit", (code, signal) => {
    children.delete(child);
    childFailure ??= new Error(`${command} exited (${signal ?? code})`);
  });
  return child;
}

/**
 * 同步执行命令。
 *
 * @param {string} command 可执行文件
 * @param {string[]} args 参数
 * @param {import("node:child_process").SpawnSyncOptions} [opts] 选项
 * @returns {import("node:child_process").SpawnSyncReturns<string>} 结果
 */
function run(command, args, opts = {}) {
  return spawnSync(command, args, { encoding: "utf8", ...opts });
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
    if (stopped.status !== 0) {
      console.error("[eval-deployment] could not stop demo container:", pgContainer);
    }
    pgContainer = undefined;
  }
}

const sleep = (ms) => new Promise((resolveSleep) => setTimeout(resolveSleep, ms));

/**
 * 轮询直到条件成立。
 *
 * @param {() => Promise<boolean>|boolean} fn 条件
 * @param {string} label 超时说明
 * @param {number} [timeoutMs] 上限毫秒
 * @returns {Promise<void>}
 */
async function waitFor(fn, label, timeoutMs = 180_000) {
  const start = Date.now();
  while (Date.now() - start < timeoutMs) {
    if (childFailure) throw childFailure;
    try {
      if (await fn()) return;
    } catch {
      // 重试
    }
    await sleep(1000);
  }
  die(`timed out waiting for ${label}`);
}

/**
 * 启动只监听回环的演示 PostgreSQL。
 *
 * @returns {Promise<string>} 映射端口
 */
async function ensurePg() {
  const docker = run("docker", ["version", "--format", "{{.Server.Version}}"]);
  if (docker.status !== 0) {
    throw new Error(`Docker is required for this recipe: ${docker.stderr?.trim() || docker.error?.message || "docker missing"}`);
  }
  const started = run("docker", ["run", "-d", "--rm", "-p", "127.0.0.1::5432",
    "-e", "POSTGRES_USER=weaver", "-e", "POSTGRES_PASSWORD=weaver", "-e", "POSTGRES_DB=weaver",
    "postgres:16"]);
  const id = started.stdout?.trim();
  if (started.status !== 0 || !id || !/^[a-f0-9]{64}$/.test(id)) {
    throw new Error(`failed to start PostgreSQL: ${started.stderr?.trim() || started.error?.message || "missing container ID"}`);
  }
  pgContainer = id;
  const published = run("docker", ["port", pgContainer, "5432/tcp"]);
  const port = published.stdout?.trim().match(/^127\.0\.0\.1:(\d+)$/)?.[1];
  if (published.status !== 0 || !port) throw new Error("could not resolve the PostgreSQL port");
  await waitFor(() => {
    const ready = run("docker", ["exec", pgContainer, "pg_isready", "-h", "127.0.0.1", "-U", "weaver"]);
    return ready.status === 0 && String(ready.stdout).includes("accepting");
  }, "PostgreSQL");
  log(`PostgreSQL ready on 127.0.0.1:${port}`);
  return port;
}

/**
 * 确认本机端口空闲。
 *
 * @param {number} port TCP 端口
 * @returns {Promise<void>}
 */
function requireFreePort(port) {
  return new Promise((resolveListen, reject) => {
    const probe = createPortProbe();
    probe.once("error", (error) => reject(new Error(`Cannot bind demo port ${port}: ${error.message}`)));
    probe.listen(port, "127.0.0.1", () => probe.close(resolveListen));
  });
}

/**
 * 启动控制面。
 *
 * @param {string} databasePort PostgreSQL 端口
 * @returns {Promise<void>}
 */
async function startApi(databasePort) {
  const args = [
    "-f", "apps/platform-api/pom.xml", "spring-boot:run",
    "-Dspring-boot.run.arguments="
      + `--spring.profiles.active=local --server.address=127.0.0.1 --server.port=${API_PORT}`
      + ` --spring.datasource.url=jdbc:postgresql://127.0.0.1:${databasePort}/weaver`
      + " --spring.datasource.username=weaver --spring.datasource.password=weaver"
      + " --weaver.platform.admission.worker-enabled=true"
      + " --weaver.platform.dispatcher.enabled=true"
      + ` --weaver.platform.public-base-url=http://localhost:${API_PORT}`
      + ` --weaver.platform.local.user-token=${USER_TOKEN}`
      + ` --weaver.platform.local.runtime-token=${RUNTIME_TOKEN}`
      + ` --weaver.platform.local.platform-token=${RUNTIME_TOKEN}`,
  ];
  spawnLogged("./mvnw", args, { cwd: REPO });
  await waitFor(async () => {
    const response = await fetch(`${BASE}/actuator/health`).catch(() => null);
    return response?.ok ?? false;
  }, "control-plane API", 300_000);
  log(`control plane up on :${API_PORT}`);
}

/**
 * 管理面 HTTP。
 *
 * @param {string} method HTTP 方法
 * @param {string} path 以 /api 开头
 * @param {object} [body] JSON 体
 * @param {string} [idempotencyKey] 幂等键
 * @param {Record<string, string>} [extraHeaders] 额外头
 * @returns {Promise<object>} 解析后的 JSON
 */
async function http(method, path, body, idempotencyKey = randomUUID(), extraHeaders = {}) {
  const response = await fetch(BASE + path, {
    method,
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${USER_TOKEN}`,
      "Idempotency-Key": idempotencyKey,
      ...extraHeaders,
    },
    ...(body ? { body: JSON.stringify(body) } : {}),
  });
  const text = await response.text();
  if (!response.ok) throw new Error(`${method} ${path} -> ${response.status}: ${text}`);
  return text ? JSON.parse(text) : {};
}

/**
 * 从 OpenAI 风格 messages 抽出 user 文本，避免系统 prompt 误触发 lookup。
 *
 * @param {object} body 模型请求 JSON
 * @returns {string} 用户回合拼接
 */
function userText(body) {
  const messages = Array.isArray(body?.messages) ? body.messages : [];
  return messages
    .filter((message) => message?.role === "user")
    .map((message) => {
      if (typeof message.content === "string") return message.content;
      if (Array.isArray(message.content)) {
        return message.content
          .map((part) => (typeof part === "string" ? part : part?.text ?? JSON.stringify(part)))
          .join("");
      }
      return JSON.stringify(message.content ?? {});
    })
    .join("\n");
}

/**
 * loopback：问候原样返回 Hello, world!；MCP 用例先 codemode 调 lookup，再回工具正文。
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
      .map((message) => (typeof message.content === "string" ? message.content : JSON.stringify(message.content)))
      .join("\n");
    const chunk = (delta, finishReason) => `data: ${JSON.stringify({
      id: "agent-evals-baseline", object: "chat.completion.chunk", model: "loopback-1",
      choices: [{ index: 0, delta, finish_reason: finishReason }],
    })}\n\n`;
    response.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache" });
    if (sawTool) {
      response.write(chunk({ role: "assistant", content: toolText || "missing tool result" }, null));
      response.write(chunk({}, "stop"));
    } else if (userText(body).includes(RECORD_ID)) {
      // 工具名含连字符时不能写 tools.mcp__eval-recorder__…，会被解析成减法
      const code = [
        "try {",
        `  const r = await tools[${JSON.stringify(LOOKUP_TOOL)}]({ recordId: ${JSON.stringify(RECORD_ID)} });`,
        "  return typeof r === \"string\" ? r : JSON.stringify(r);",
        "} catch (error) {",
        "  return String(error && error.message ? error.message : error);",
        "}",
      ].join("\n");
      response.write(chunk({
        role: "assistant",
        tool_calls: [{
          index: 0, id: "call_lookup", type: "function",
          function: { name: "codemode", arguments: JSON.stringify({ code }) },
        }],
      }, null));
      response.write(chunk({}, "tool_calls"));
    } else {
      response.write(chunk({ role: "assistant", content: GREETING }, null));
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

/**
 * 写出 gitignored 的 live.env，供 npm run eval 使用。
 *
 * @param {{ deploymentId: string, invokerSecret: string }} values 非日志字段
 * @returns {string} 文件路径
 */
function writeLiveEnv(values) {
  const directory = join(EVALS_DIR, ".eval");
  mkdirSync(directory, { recursive: true, mode: 0o700 });
  const path = join(directory, "live.env");
  const lines = [
    `WEAVER_API_BASE_URL=${BASE}`,
    `WEAVER_TOKEN=${USER_TOKEN}`,
    `WEAVER_DEPLOYMENT_ID=${values.deploymentId}`,
    `WEAVER_INVOKER_CREDENTIAL=${values.invokerSecret}`,
    `WEAVER_EVAL_MCP_BASE_URL=${MCP_URL}`,
    "WEAVER_EVAL_WAIT_SECONDS=30",
    `WEAVER_EVAL_BASELINE_RUNTIME=${ADAPTER_VERSION}`,
    "",
  ];
  writeFileSync(path, lines.join("\n"), { mode: 0o600 });
  return path;
}

async function main() {
  for (const port of [API_PORT, HOST_PORT, MCP_PORT]) {
    if (!Number.isInteger(port) || port < 1 || port > 65535) {
      die("WEAVER_API_PORT, WEAVER_HOST_PORT, and WEAVER_EVAL_MCP_PORT must be TCP ports 1–65535");
    }
  }
  if (new Set([API_PORT, HOST_PORT, MCP_PORT]).size !== 3) {
    die("API, host, and MCP ports must be distinct");
  }

  process.on("SIGINT", () => {
    log("stopping…");
    cleanup();
    process.exit(0);
  });
  process.on("SIGTERM", () => {
    log("stopping…");
    cleanup();
    process.exit(0);
  });

  await requireFreePort(API_PORT);
  await requireFreePort(HOST_PORT);
  await requireFreePort(MCP_PORT);

  if (!existsSync(join(EVALS_DIR, "node_modules"))) {
    log("installing agent-evals dependencies…");
    const installed = run("npm", ["ci"], { cwd: EVALS_DIR });
    if (installed.status !== 0) die("npm ci failed in tools/agent-evals");
  }
  spawnLogged(process.execPath, ["--experimental-strip-types", "src/start-mcp.ts"], {
    cwd: EVALS_DIR,
    env: { ...process.env, WEAVER_EVAL_MCP_PORT: String(MCP_PORT) },
  });
  await waitFor(async () => {
    const response = await fetch(`${MCP_URL}/__eval__/calls`).catch(() => null);
    return response?.ok ?? false;
  }, "test MCP server");
  log(`test MCP ${MCP_URL} (id=${MCP_ID})`);

  const databasePort = await ensurePg();
  await startApi(databasePort);

  const runtime = await http("POST", "/api/v1/runtimes", {
    name: "agent-evals-pi-runtime",
    adapterVersion: ADAPTER_VERSION,
    endpoint: HOST_BASE,
    capabilities: ["pi-runtime"],
    studio: { enabled: false, baseUrl: BASE, sessionDeepLink: "none", navigationVersion: "v1" },
  });
  log(`registered runtime ${runtime.id}`);

  if (!existsSync(join(HOST_DIR, "node_modules"))) {
    log("installing runtime-host dependencies…");
    const installed = run("npm", ["ci", "--ignore-scripts"], { cwd: HOST_DIR });
    if (installed.status !== 0) die("npm ci failed in tools/pi-durable-host-admission");
  }
  const modelUrl = await startLoopbackModel();
  const dataDir = mkdtempSync(join(tmpdir(), "weaver-agent-evals-"));
  spawnLogged(process.env.WEAVER_NODE_EXECUTABLE ?? "node", ["src/host.mjs"], {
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
      WEAVER_DATA_DIR: dataDir,
      WEAVER_RUNTIME_RELEASE_DIGEST: RELEASE_DIGEST,
      WEAVER_COMPOSITION_ID: COMPOSITION_ID,
      WEAVER_COMPOSITION_TOOLS: LOOKUP_TOOL,
      WEAVER_POLICY_ID: POLICY_ID,
      WEAVER_MCP_SEND_RUN_ID: `${MCP_ID}=${MCP_URL}`,
    },
  });
  await waitFor(async () => {
    const response = await fetch(`${HOST_BASE}/health`).catch(() => null);
    return response?.ok ?? false;
  }, "runtime host");
  await waitFor(async () => {
    const list = await http("GET", "/api/v1/runtimes");
    return list.items?.some((item) => item.id === runtime.id && item.health === "healthy");
  }, "runtime heartbeat");
  log(`runtime host up on :${HOST_PORT}; WEAVER_MCP_SEND_RUN_ID=${MCP_ID}=${MCP_URL}`);

  const catalog = await (await fetch(`${HOST_BASE}/runtime/v1/catalog`, {
    headers: { Authorization: `Bearer ${RUNTIME_TOKEN}` },
  })).json();
  const compositionTools = catalog.compositions?.[0]?.tools ?? [];
  if (!compositionTools.includes(LOOKUP_TOOL)) {
    throw new Error(`demo composition did not declare ${LOOKUP_TOOL}: ${JSON.stringify(compositionTools)}`);
  }

  const agent = await http("POST", "/api/v1/agents", {
    name: INVOCATION_KEY,
    description: "Agent evals baseline: greeting plus lookup_synthetic",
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
        prompt: [
          `When the user input does not ask to look up a record, reply with exactly "${GREETING}" as plain text, with no quotation marks.`,
          "When asked to look up a synthetic record, call lookup_synthetic with that recordId and reply with the tool result JSON only.",
        ].join(" "),
        tools: [LOOKUP_TOOL],
        inputSchema: {
          type: "object",
          properties: {
            syntheticCaseId: { type: "string" },
            recordId: { type: "string" },
            message: { type: "string" },
          },
          required: [],
          additionalProperties: false,
        },
        outputSchema: { type: "object", properties: {}, required: [], additionalProperties: false },
      },
    },
  });
  await http("PUT", `/api/v1/agent-versions/${publication.id}/remote-mcp-slots`, {
    remoteMcpSlots: [{
      id: MCP_ID,
      transport: "streamable-http",
      description: "Agent evals synthetic lookup recorder",
      required: true,
    }],
  });
  const mcpServers = [{
    id: MCP_ID,
    transport: "streamable-http",
    url: MCP_URL,
    auth: { mode: "none" },
    toolAllowlist: ["lookup_synthetic"],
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
  if (projected?.id !== MCP_ID || !projected.toolAllowlist?.includes("lookup_synthetic")) {
    throw new Error(`deployment did not keep mcpServers: ${JSON.stringify(stored.mcpServers)}`);
  }

  const invoker = await http("POST", "/api/v1/invokers", { subject: "agent-evals-baseline" });
  const issued = await http("POST", `/api/v1/invokers/${invoker.id}/credentials`);
  await http("PUT", `/api/v1/invokers/${invoker.id}/deployments/${deployment.id}`);
  if (!issued.secret || !String(issued.secret).startsWith("wvk_")) {
    throw new Error("fixture did not issue an invoker credential");
  }

  const envPath = writeLiveEnv({
    deploymentId: deployment.id,
    invokerSecret: issued.secret,
  });
  log(`admitted deployment ${deployment.id} revision=${deployment.activeRevisionId}`);
  log(`wrote ${envPath} (gitignored; contains the invoker secret)`);
  log("in another terminal:");
  log(`  cd ${EVALS_DIR}`);
  log("  set -a && . .eval/live.env && set +a && npm run eval");
  log(`stack stays up — control plane ${BASE}, host ${HOST_BASE}, mcp ${MCP_URL}`);
  log("Ctrl+C to stop");
}

main().catch((error) => {
  console.error("[eval-deployment]", error);
  cleanup();
  process.exit(1);
});
