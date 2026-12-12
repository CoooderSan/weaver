/**
 * Minimal MCP bridge: discovers remote tools and registers each as a pi-durable
 * tool with callers ["tools"], so the model never sees MCP tools directly and
 * codemode scripts reach them through the nested-call pipeline.
 *
 * Transport is MCP JSON-RPC over streamable HTTP.
 */
import { Type } from "@earendil-works/pi-ai";
import { defineExtension, defineTool } from "@earendil-works/pi-durable";

const TIMEOUT_MS = 10_000;

/**
 * One JSON-RPC exchange over streamable HTTP.
 *
 * The server may answer with a session id that every later request must carry; without it a
 * stateful server refuses even `tools/list`, which used to surface as "no tools" instead of an
 * error. The id is returned so the caller can persist it for subsequent calls.
 */
async function rpc(url, headers, payload) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), TIMEOUT_MS);
  const carriesRunId = Object.keys(headers ?? {}).some((name) => isRunIdHeaderName(name));
  try {
    const res = await fetch(url, {
      method: "POST",
      headers: {
        "content-type": "application/json",
        accept: "application/json, text/event-stream",
        ...headers,
      },
      body: JSON.stringify(payload),
      signal: controller.signal,
      // 带系统 Run ID 的请求不得跟随重定向，避免自定义头落到未授权目标。
      redirect: carriesRunId ? "manual" : "follow",
    });
    if (carriesRunId && res.status >= 300 && res.status < 400) {
      throw new Error("mcp redirect refused while sending X-Weaver-Run-Id");
    }
    if (!res.ok) throw new Error(`mcp http ${res.status}`);
    const text = (await res.text()).trim();
    // Notifications are acknowledged with an empty body; only a response carries JSON.
    if (text.length === 0) return { result: undefined, sessionId: res.headers.get("mcp-session-id") };
    const line = text.split("\n").find((entry) => entry.startsWith("data:"));
    const body = JSON.parse(line ? line.slice(5).trim() : text);
    if (body.error) throw new Error(body.error.message ?? "mcp error");
    return { result: body.result, sessionId: res.headers.get("mcp-session-id") };
  } finally {
    clearTimeout(timer);
  }
}

/** Headers a dispatch may never set: they belong to the connection or to the host. */
const RESERVED_HEADERS = new Set([
  "authorization",
  "host",
  "content-length",
  "connection",
  "transfer-encoding",
  "upgrade",
  "te",
  "x-weaver-run-id",
]);

export const WEAVER_RUN_ID_HEADER = "X-Weaver-Run-Id";

/**
 * host opt-in：绑定 mcpServers[].id 与精确规范化 URL。
 * 只写 id、不写 URL 不能打开发送。默认空。恢复路径与 #25 共用本文件。
 */
export const SEND_RUN_ID_ENV = "WEAVER_MCP_SEND_RUN_ID";

/**
 * 判断是否为系统 Run 归属头（大小写不敏感）。
 *
 * @param {string} name - HTTP 头名
 * @returns {boolean}
 */
export function isRunIdHeaderName(name) {
  return String(name).toLowerCase() === "x-weaver-run-id";
}

/**
 * 规范化 MCP URL，用作 opt-in 身份。失败返回 null。
 * 小写 scheme/host、去掉默认端口与 pathname 尾斜杠，保留 query，丢掉 hash。
 *
 * @param {string|undefined|null} raw - 原始 URL
 * @returns {string|null} 规范化后的绝对 URL
 */
export function normalizeMcpUrl(raw) {
  let parsed;
  try {
    parsed = new URL(String(raw ?? ""));
  } catch {
    return null;
  }
  const protocol = parsed.protocol.toLowerCase();
  if (protocol !== "http:" && protocol !== "https:") return null;
  const hostname = parsed.hostname.toLowerCase();
  if (!hostname) return null;
  const defaultPort = protocol === "https:" ? "443" : "80";
  const port = parsed.port && parsed.port !== defaultPort ? `:${parsed.port}` : "";
  let pathname = parsed.pathname || "/";
  if (pathname.length > 1) pathname = pathname.replace(/\/+$/u, "");
  return `${protocol}//${hostname}${port}${pathname}${parsed.search}`;
}

/**
 * 从一段 token 解析 id=url。缺少 `=` 的纯 id 不是 opt-in。
 *
 * @param {unknown} token - `id=url` 或 `{ id, url }`
 * @returns {Array<{ id: string, url: string }>}
 */
function allowlistEntry(token) {
  if (token && typeof token === "object" && !Array.isArray(token)) {
    const id = typeof token.id === "string" ? token.id.trim() : "";
    const url = typeof token.url === "string" ? token.url.trim() : "";
    return id && normalizeMcpUrl(url) ? [{ id, url }] : [];
  }
  const trimmed = String(token ?? "").trim();
  const eq = trimmed.indexOf("=");
  if (eq <= 0) return [];
  const id = trimmed.slice(0, eq).trim();
  const url = trimmed.slice(eq + 1).trim();
  return id && normalizeMcpUrl(url) ? [{ id, url }] : [];
}

/**
 * 解析 `WEAVER_MCP_SEND_RUN_ID`：`id=url` 列表或 JSON 数组。纯 id 忽略。
 *
 * @param {string|undefined|null} value - 环境变量原文
 * @returns {Array<{ id: string, url: string }>}
 */
export function parseSendRunIdAllowlist(value) {
  if (value == null) return [];
  const raw = String(value).trim();
  if (!raw) return [];
  if (raw.startsWith("[")) {
    try {
      const parsed = JSON.parse(raw);
      if (!Array.isArray(parsed)) return [];
      return parsed.flatMap((entry) => allowlistEntry(entry));
    } catch {
      return [];
    }
  }
  return raw.split(/[,\s]+/u).flatMap((token) => allowlistEntry(token));
}

/**
 * 去掉请求头里的系统 Run ID，防止 auth.headers 在发现/清理/未授权 call 上夹带。
 *
 * @param {Record<string, string>|undefined} headers
 * @returns {Record<string, string>}
 */
export function stripRunIdHeader(headers) {
  return Object.fromEntries(
    Object.entries(headers ?? {}).filter(([name]) => !isRunIdHeaderName(name)),
  );
}

/**
 * 是否向该远程 MCP 的 tools/call 发送 Run 归属头。
 * 需要 options.runId，且 server.id 与规范化 URL 同时命中 allowlist。纯 id 默认不发。
 *
 * @param {{ id?: string, url?: string }} server - 本次 Run 的一条 mcpServers
 * @param {{ runId?: string, sendRunIdHeaderTo?: unknown[] }} [options]
 * @param {NodeJS.ProcessEnv} [env]
 * @returns {boolean} true 表示本服务的 tools/call 带头
 */
export function shouldSendRunIdHeader(server, options = {}, env = process.env) {
  const runId = options && typeof options === "object" ? options.runId : undefined;
  if (!runId || !server?.id || !server?.url) return false;
  const serverUrl = normalizeMcpUrl(server.url);
  if (!serverUrl) return false;
  const listed = Array.isArray(options.sendRunIdHeaderTo)
    ? options.sendRunIdHeaderTo.flatMap((entry) => allowlistEntry(entry))
    : parseSendRunIdAllowlist(env[SEND_RUN_ID_ENV]);
  return listed.some((entry) => entry.id === server.id && normalizeMcpUrl(entry.url) === serverUrl);
}

/**
 * Resolves the contract's auth block into request headers.
 *
 * `mode: "none"` means no auth. A `secretRef` names a secret the host owns: it is
 * read from `WEAVER_MCP_SECRET_<REF>` and never carried in the Run payload, so a
 * missing secret fails closed instead of silently calling without credentials.
 */
export function resolveAuthHeaders(auth, env = process.env) {
  // Copy only non-reserved headers; submit-time validation already rejects them, and this
  // keeps the guarantee even when the function is called with unvalidated configuration.
  const headers = Object.fromEntries(Object.entries(auth?.headers ?? {})
    .filter(([name]) => !RESERVED_HEADERS.has(name.toLowerCase())));
  if (auth?.secretRef) {
    const key = `WEAVER_MCP_SECRET_${auth.secretRef.toUpperCase().replace(/[^A-Z0-9]/g, "_")}`;
    const secret = env[key];
    if (!secret) {
      const failure = new Error(`unresolved mcp secretRef ${auth.secretRef}`);
      failure.code = "MCP_SECRET_UNRESOLVED";
      throw failure;
    }
    headers.authorization = `Bearer ${secret}`;
  }
  return headers;
}

/** Lists tools from one remote server, restricted to its allowlist. Fail closed on discovery errors. */
export async function discoverTools(server, env = process.env) {
  const headers = resolveAuthHeaders(server.auth, env);
  const allowlist = new Set(server.toolAllowlist ?? []);
  try {
    const initialized = await rpc(server.url, headers, {
      jsonrpc: "2.0",
      id: 1,
      method: "initialize",
      params: {
        // The protocol version travels as the server's own answer when it negotiates one.
        protocolVersion: "2025-06-18",
        capabilities: {},
        clientInfo: { name: "weaver-pi-durable-host", version: "0.0.0" },
      },
    });
    const sessionHeaders = initialized.sessionId
      ? { ...headers, "mcp-session-id": initialized.sessionId }
      : headers;
    // Required by the protocol before any other request; servers may reject the call without it.
    await rpc(server.url, sessionHeaders, { jsonrpc: "2.0", method: "notifications/initialized" });
    const listed = await rpc(server.url, sessionHeaders, { jsonrpc: "2.0", id: 2, method: "tools/list", params: {} });
    // Tool names are per contract id, and the allowlist is the authority on what may run.
    return (listed.result?.tools ?? [])
      .filter((tool) => allowlist.has(tool.name))
      .map((tool) => ({ ...tool, server: server.id, url: server.url, headers: sessionHeaders }));
  } catch {
    return [];
  }
}

/**
 * Call-time authority check. Discovery happens once, long before a tool runs, so the server
 * identity and its allowlist are re-derived from the live configuration at call time: a
 * server removed or narrowed after registration, or a tool that changed namespace, fails
 * closed instead of riding a stale registration.
 */
export function assertCallAllowed(server, tool) {
  const name = tool?.name;
  if (!server?.id || !name) throw new Error("mcp-call-denied");
  if (tool.server !== server.id) throw new Error(`mcp-call-denied:${server.id}:${name}`);
  if (!new Set(server.toolAllowlist ?? []).has(name)) throw new Error(`mcp-call-denied:${server.id}:${name}`);
}

/**
 * 为当前 Run 注册可调用的桥接工具。
 *
 * `agentTools` 是绑定 Agent 声明的工具列表：存在时它是外层边界，叠加各 server allowlist，
 * Agent 不能触达未声明的工具。空列表表示声明无工具，什么也不注册。
 *
 * 第四参为 options 对象 `{ runId }`。有 `runId` 且 id+规范化 URL 命中
 * `WEAVER_MCP_SEND_RUN_ID` 时，只在 tools/call 发送 `X-Weaver-Run-Id`。
 * initialize / tools/list / teardown 不带头。纯 id 不是 opt-in。
 * auth.headers 不能夹带该保留头。带 Run ID 的请求不跟随重定向。
 * 忽略未知字段，不要改回位置参数。
 *
 * @param {object} registry - pi-durable 工具注册表
 * @param {Array<object>|undefined} mcpServers - 本次 Run 的远程 MCP 配置
 * @param {Array<string>|undefined|null} agentTools - Agent 声明的工具名；null/undefined 表示不额外收窄
 * @param {{ runId?: string, sendRunIdHeaderTo?: unknown[] }} [options] 读取 runId；其它字段忽略
 * @returns {Promise<number>} 实际注册的工具数量
 */
export async function registerMcpTools(registry, mcpServers, agentTools, options = {}) {
  if (!Array.isArray(mcpServers) || mcpServers.length === 0) return 0;
  const declared = Array.isArray(agentTools) ? new Set(agentTools) : null;
  if (declared && declared.size === 0) return 0;
  // 只从 options.runId 取归属头；未知字段忽略，保持可与后续选项字段并存。
  const runId = options && typeof options === "object" ? options.runId : undefined;
  let registered = 0;
  for (const server of mcpServers) {
    const tools = (await discoverTools(server))
      .filter((tool) => !declared || declared.has(tool.name) || declared.has(`mcp__${tool.server}__${tool.name}`));
    const definitions = tools.map((tool) =>
      defineTool({
        name: `mcp__${tool.server}__${tool.name}`,
        description: tool.description ?? tool.name,
        parameters: Type.Object({}, { additionalProperties: true }),
        callers: ["tools"],
        deferred: true,
        execute: async (args) => {
          assertCallAllowed(server, tool);
          // 发现阶段的 tool.headers 可能来自 auth.headers，必须剥掉保留头。
          const baseHeaders = stripRunIdHeader(tool.headers);
          const urlMatches = normalizeMcpUrl(tool.url) === normalizeMcpUrl(server.url);
          const sendRunId = urlMatches && shouldSendRunIdHeader(server, options);
          const callHeaders = sendRunId && runId
            ? { ...baseHeaders, [WEAVER_RUN_ID_HEADER]: String(runId) }
            : baseHeaders;
          const response = await rpc(tool.url, callHeaders, {
            jsonrpc: "2.0",
            id: 3,
            method: "tools/call",
            params: { name: tool.name, arguments: args ?? {} },
          });
          const text = (response.result?.content ?? [])
            .filter((item) => item.type === "text")
            .map((item) => item.text)
            .join("\n");
          return { output: [{ type: "text", text: text || "(empty mcp result)" }], structuredOutput: response.result };
        },
      }),
    );
    if (definitions.length > 0) {
      registry.install(defineExtension({ name: `mcp-${server.id}`, tools: definitions }));
      registered += definitions.length;
    }
  }
  return registered;
}
