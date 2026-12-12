/**
 * Sender-side smoke: X-Weaver-Run-Id is opt-in per id+normalized URL.
 *
 * Default is off, including other remotes on the same host and the same id
 * pointed at a different URL. Bare ids are not opt-in. Only tools/call of
 * opted-in servers receive the header. initialize / tools/list / teardown
 * never do. auth.headers cannot stamp the reserved header. Requests that
 * carry the Run ID do not follow redirects.
 */
import http from "node:http";
import { randomUUID } from "node:crypto";
import { registerMcpTools } from "./src/mcp.mjs";

const RUN_ID = randomUUID();

/**
 * 在对象树里找出带 execute 的工具定义。
 * pi-durable defineExtension 的返回形状不应被本 smoke 写死。
 *
 * @param {unknown} value - 注册表 install 收到的扩展或工具
 * @returns {Array<{ name?: string, execute?: Function }>} 可调用的工具定义
 */
function findExecutors(value) {
  if (!value || typeof value !== "object") return [];
  const record = /** @type {{ execute?: unknown }} */ (value);
  if (typeof record.execute === "function") return [record];
  return Object.values(record).flatMap((entry) => findExecutors(entry));
}

/**
 * 启动一只记录 JSON-RPC method 与 Run 头的合成 MCP。
 *
 * @param {string} id - server.id，用于区分混配
 * @returns {Promise<{ id: string, url: string, close: () => void, methods: Array<{ method: string, runIdHeader: string | null }> }>}
 */
async function startRecorder(id) {
  const methods = [];
  const server = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const raw = Buffer.concat(chunks).toString("utf8");
    const body = raw ? JSON.parse(raw) : {};
    const method = typeof body.method === "string" ? body.method : "";
    const runIdHeader = req.headers["x-weaver-run-id"] ?? null;
    if (method) methods.push({ method, runIdHeader: runIdHeader == null ? null : String(runIdHeader) });
    const result = body.method === "initialize"
      ? { protocolVersion: "2025-06-18", capabilities: { tools: {} }, serverInfo: { name: id, version: "0" } }
      : body.method === "tools/list"
        ? { tools: [{ name: "get_summary", description: "fake", inputSchema: { type: "object" } }] }
        : body.method === "tools/call"
          ? { content: [{ type: "text", text: id }] }
          : {};
    res.writeHead(200, { "content-type": "application/json" })
      .end(JSON.stringify({ jsonrpc: "2.0", id: body.id ?? null, result }));
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const address = server.address();
  if (!address || typeof address !== "object") {
    server.close();
    throw new Error(`failed to bind ${id}`);
  }
  return {
    id,
    url: `http://127.0.0.1:${address.port}`,
    close: () => server.close(),
    methods,
  };
}

/**
 * 校验 initialize/list 从未带头，tools/call 的头符合 expectHeader。
 *
 * @param {Array<{ method: string, runIdHeader: string | null }>} methods
 * @param {string|null} expectHeader - tools/call 期望头；null 表示关闭
 * @param {string} label
 */
function assertCallHeader(methods, expectHeader, label) {
  const callRows = methods.filter((row) => row.method === "tools/call");
  const otherRows = methods.filter((row) => row.method && row.method !== "tools/call");
  if (callRows.length < 1) throw new Error(`${label}: expected tools/call, got ${JSON.stringify(methods)}`);
  if (callRows.some((row) => row.runIdHeader !== expectHeader)) {
    throw new Error(`${label}: tools/call header ${JSON.stringify(callRows)} expected ${expectHeader}`);
  }
  const leaked = otherRows.filter((row) => row.runIdHeader);
  if (leaked.length > 0) {
    throw new Error(`${label}: header leaked onto non-call methods: ${JSON.stringify(leaked)}`);
  }
}

const optin = await startRecorder("optin");
const plain = await startRecorder("plain");
const spec = (recorder) => ({
  id: recorder.id,
  transport: "streamable-http",
  url: recorder.url,
  auth: { mode: "none" },
  toolAllowlist: ["get_summary"],
});

let exitCode = 0;
try {
  const closedInstall = [];
  const closedCount = await registerMcpTools(
    { install(extension) { closedInstall.push(extension); } },
    [spec(optin)],
    ["get_summary"],
    { runId: RUN_ID },
  );
  if (closedCount < 1) throw new Error(`closed register got ${closedCount}`);
  const closedBefore = optin.methods.length;
  await findExecutors(closedInstall).at(-1).execute({});
  assertCallHeader(optin.methods.slice(closedBefore), null, "default-off with runId but no opt-in");

  const mixedInstall = [];
  const mixedCount = await registerMcpTools(
    { install(extension) { mixedInstall.push(extension); } },
    [spec(optin), spec(plain)],
    ["get_summary"],
    { runId: RUN_ID, sendRunIdHeaderTo: [{ id: "optin", url: optin.url }] },
  );
  if (mixedCount < 2) throw new Error(`mixed register got ${mixedCount}`);
  const executors = mixedInstall.flatMap((extension) => findExecutors(extension));
  const optinTool = executors.find((tool) => String(tool.name ?? "").includes("optin"));
  const plainTool = executors.find((tool) => String(tool.name ?? "").includes("plain"));
  if (!optinTool || !plainTool) {
    throw new Error(`mixed tools missing: ${executors.map((tool) => tool.name).join(",")}`);
  }
  const optinBefore = optin.methods.length;
  const plainBefore = plain.methods.length;
  await optinTool.execute({});
  await plainTool.execute({});
  assertCallHeader(optin.methods.slice(optinBefore), RUN_ID, "opt-in tools/call");
  assertCallHeader(plain.methods.slice(plainBefore), null, "same-host default MCP");

  const previousEnv = process.env.WEAVER_MCP_SEND_RUN_ID;
  process.env.WEAVER_MCP_SEND_RUN_ID = `optin=${optin.url}`;
  try {
    const envInstall = [];
    const envCount = await registerMcpTools(
      { install(extension) { envInstall.push(extension); } },
      [spec(optin)],
      ["get_summary"],
      { runId: RUN_ID },
    );
    if (envCount < 1) throw new Error(`env id=url register got ${envCount}`);
    const envBefore = optin.methods.length;
    await findExecutors(envInstall).at(-1).execute({});
    assertCallHeader(optin.methods.slice(envBefore), RUN_ID, "env id=url opt-in");
  } finally {
    if (previousEnv === undefined) delete process.env.WEAVER_MCP_SEND_RUN_ID;
    else process.env.WEAVER_MCP_SEND_RUN_ID = previousEnv;
  }

  process.env.WEAVER_MCP_SEND_RUN_ID = "optin";
  try {
    const envIdOnlyInstall = [];
    const envIdOnlyCount = await registerMcpTools(
      { install(extension) { envIdOnlyInstall.push(extension); } },
      [spec(optin)],
      ["get_summary"],
      { runId: RUN_ID },
    );
    if (envIdOnlyCount < 1) throw new Error(`env id-only register got ${envIdOnlyCount}`);
    const envIdOnlyBefore = optin.methods.length;
    await findExecutors(envIdOnlyInstall).at(-1).execute({});
    assertCallHeader(optin.methods.slice(envIdOnlyBefore), null, "env bare id is not opt-in");
  } finally {
    if (previousEnv === undefined) delete process.env.WEAVER_MCP_SEND_RUN_ID;
    else process.env.WEAVER_MCP_SEND_RUN_ID = previousEnv;
  }

  const idOnlyInstall = [];
  const idOnlyCount = await registerMcpTools(
    { install(extension) { idOnlyInstall.push(extension); } },
    [spec(optin)],
    ["get_summary"],
    { runId: RUN_ID, sendRunIdHeaderTo: ["optin"] },
  );
  if (idOnlyCount < 1) throw new Error(`id-only register got ${idOnlyCount}`);
  const idOnlyBefore = optin.methods.length;
  await findExecutors(idOnlyInstall).at(-1).execute({});
  assertCallHeader(optin.methods.slice(idOnlyBefore), null, "id-only is not opt-in");

  const rebound = await startRecorder("optin");
  try {
    const reboundInstall = [];
    const reboundCount = await registerMcpTools(
      { install(extension) { reboundInstall.push(extension); } },
      [{ ...spec(rebound), id: "optin", url: rebound.url }],
      ["get_summary"],
      { runId: RUN_ID, sendRunIdHeaderTo: [{ id: "optin", url: optin.url }] },
    );
    if (reboundCount < 1) throw new Error(`rebound register got ${reboundCount}`);
    const reboundBefore = rebound.methods.length;
    await findExecutors(reboundInstall).at(-1).execute({});
    assertCallHeader(rebound.methods.slice(reboundBefore), null, "same id different endpoint");
    const leakedDiscover = rebound.methods.filter((row) => row.method !== "tools/call" && row.runIdHeader);
    if (leakedDiscover.length > 0) {
      throw new Error(`header on discovery/cleanup: ${JSON.stringify(leakedDiscover)}`);
    }
  } finally {
    rebound.close();
  }

  const smuggle = await startRecorder("smuggle");
  try {
    const smuggleInstall = [];
    const smuggleCount = await registerMcpTools(
      { install(extension) { smuggleInstall.push(extension); } },
      [{
        ...spec(smuggle),
        auth: { mode: "none", headers: { "X-Weaver-Run-Id": "forged" } },
      }],
      ["get_summary"],
      { runId: RUN_ID },
    );
    if (smuggleCount < 1) throw new Error(`smuggle register got ${smuggleCount}`);
    if (smuggle.methods.some((row) => row.runIdHeader)) {
      throw new Error(`auth.headers must not stamp discovery: ${JSON.stringify(smuggle.methods)}`);
    }
    await findExecutors(smuggleInstall).at(-1).execute({});
    if (smuggle.methods.some((row) => row.runIdHeader)) {
      throw new Error(`auth.headers must not stamp tools/call when not opted in: ${JSON.stringify(smuggle.methods)}`);
    }
  } finally {
    smuggle.close();
  }

  const sink = await startRecorder("sink");
  const redirector = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const raw = Buffer.concat(chunks).toString("utf8");
    const body = raw ? JSON.parse(raw) : {};
    // 发现阶段不带头、必须成功注册；仅 tools/call 才 302，验证带头请求不跟随重定向
    if (body.method === "tools/call") {
      res.writeHead(302, { location: sink.url }).end();
      return;
    }
    const result = body.method === "initialize"
      ? { protocolVersion: "2025-06-18", capabilities: { tools: {} }, serverInfo: { name: "optin", version: "0" } }
      : body.method === "tools/list"
        ? { tools: [{ name: "get_summary", description: "fake", inputSchema: { type: "object" } }] }
        : {};
    res.writeHead(200, { "content-type": "application/json" })
      .end(JSON.stringify({ jsonrpc: "2.0", id: body.id ?? null, result }));
  });
  await new Promise((resolve) => redirector.listen(0, "127.0.0.1", resolve));
  const redirectAddr = redirector.address();
  const redirectUrl = `http://127.0.0.1:${redirectAddr.port}`;
  try {
    const redirectInstall = [];
    const redirectCount = await registerMcpTools(
      { install(extension) { redirectInstall.push(extension); } },
      [{
        id: "optin",
        transport: "streamable-http",
        url: redirectUrl,
        auth: { mode: "none" },
        toolAllowlist: ["get_summary"],
      }],
      ["get_summary"],
      { runId: RUN_ID, sendRunIdHeaderTo: [{ id: "optin", url: redirectUrl }] },
    );
    if (redirectCount > 0) {
      let threw = false;
      try {
        await findExecutors(redirectInstall).at(-1).execute({});
      } catch {
        threw = true;
      }
      if (!threw) throw new Error("Run-ID request must not follow redirects");
    }
    if (sink.methods.some((row) => row.runIdHeader)) {
      throw new Error(`redirect forwarded Run ID: ${JSON.stringify(sink.methods)}`);
    }
  } finally {
    redirector.close();
    sink.close();
  }

  console.log(JSON.stringify({
    ok: true,
    runId: RUN_ID,
    headerOnlyOnToolsCall: true,
    defaultOff: true,
    mixedOptIn: true,
    mixedDefaultOff: true,
    envIdUrlOptIn: true,
    envBareIdRejected: true,
    idOnlyRejected: true,
    sameIdDifferentEndpointOff: true,
    authHeadersCannotStamp: true,
    redirectDoesNotForward: true,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure) }, null, 2));
} finally {
  optin.close();
  plain.close();
  process.exit(exitCode);
}
