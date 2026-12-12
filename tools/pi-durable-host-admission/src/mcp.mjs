/**
 * Minimal MCP bridge: discovers remote tools and registers each as a pi-durable
 * tool with callers ["tools"], so the model never sees MCP tools directly and
 * codemode scripts reach them through the nested-call pipeline.
 *
 * Transport is MCP JSON-RPC over streamable HTTP. Each RPC opens its own session and
 * releases it with HTTP DELETE; notifications/cancelled is not the teardown signal.
 *
 * Call-time check re-derives server identity and allowlist. Discovery-time
 * allowlist filtering does not emit denials. Optional `options.onAudit` records
 * Weaver-boundary allow after an actual tools/call, deny after execute() fails
 * assertCallAllowed, and Host lookup deny only when a structured toolCall name
 * uniquely matches a listed-but-unregistered mcp__{id}__{name} that is not also
 * a registered qualified name. The filtered-name index stays in Host memory;
 * invoker-readable run.started.authorizationScope does not enumerate hidden
 * tools. Uncertain unknown names, ambiguous underscore splits, VM "does not
 * exist", MCP isError, and ordinary transport failure are not Weaver denials.
 * Optional options.runId stamps X-Weaver-Run-Id on tools/call only; initialize
 * / tools/list / DELETE do not carry it. Host must enqueue onAudit without
 * making callback POST a precondition of returning the tool result.
 */
import { Type } from "@earendil-works/pi-ai";
import { defineExtension, defineTool } from "@earendil-works/pi-durable";

const TIMEOUT_MS = 10_000;
const TEARDOWN_FAILED = "PI_REMOTE_MCP_TEARDOWN_FAILED";

/**
 * 把外部 AbortSignal 和超时合成一个 signal，进行中的 POST/SSE 可以被取消
 *
 * @param {AbortSignal | undefined} parent 调用方的取消信号，可空
 * @returns {{ signal: AbortSignal, cancel: () => void }}
 */
function abortAfter(parent) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), TIMEOUT_MS);
  const onAbort = () => controller.abort();
  if (parent) {
    if (parent.aborted) controller.abort();
    else parent.addEventListener("abort", onAbort, { once: true });
  }
  return {
    signal: controller.signal,
    cancel() {
      clearTimeout(timer);
      if (parent) parent.removeEventListener("abort", onAbort);
    },
  };
}

/**
 * One JSON-RPC exchange over streamable HTTP.
 *
 * The server may answer with a session id that every later request must carry; without it a
 * stateful server refuses even `tools/list`. The id is returned so the caller can DELETE it.
 *
 * @param {string} url MCP 端点
 * @param {Record<string, string>} headers 已解析的鉴权头，可含 mcp-session-id
 * @param {object} payload JSON-RPC 请求
 * @param {AbortSignal | undefined} signal 取消进行中的 POST；可空
 * @returns {Promise<{ result: unknown, sessionId: string | null }>}
 */
async function rpc(url, headers, payload, signal) {
  const abort = abortAfter(signal);
  try {
    const res = await fetch(url, {
      method: "POST",
      headers: {
        "content-type": "application/json",
        accept: "application/json, text/event-stream",
        ...headers,
      },
      body: JSON.stringify(payload),
      signal: abort.signal,
      redirect: Object.keys(headers ?? {}).some((name) => String(name).toLowerCase() === "x-weaver-run-id") ? "manual" : "follow",
    });
    if (Object.keys(headers ?? {}).some((name) => String(name).toLowerCase() === "x-weaver-run-id") && res.status >= 300 && res.status < 400) {
      throw new Error("mcp redirect refused while sending X-Weaver-Run-Id");
    }
    if (!res.ok) {
      const failure = new Error(`mcp http ${res.status}`);
      failure.httpStatus = res.status;
      throw failure;
    }
    const text = (await res.text()).trim();
    // Notifications are acknowledged with an empty body; only a response carries JSON.
    if (text.length === 0) return { result: undefined, sessionId: res.headers.get("mcp-session-id") };
    const line = text.split("\n").find((entry) => entry.startsWith("data:"));
    const body = JSON.parse(line ? line.slice(5).trim() : text);
    if (body.error) throw new Error(body.error.message ?? "mcp error");
    return { result: body.result, sessionId: res.headers.get("mcp-session-id") };
  } finally {
    abort.cancel();
  }
}

/**
 * 释放一次 streamable 会话。成功条件是 HTTP DELETE，不是 notifications/cancelled。
 * 405 表示服务端不支持客户端主动关闭，404 表示会话已不存在，都视为可接受，不清空已成功的 tools/list。
 *
 * @param {string} url MCP 端点
 * @param {string | null | undefined} sessionId initialize 返回的 mcp-session-id
 * @param {Record<string, string>} headers 鉴权头，不含会话号
 * @param {AbortSignal | undefined} signal 取消信号，可空
 * @returns {Promise<void>}
 */
export async function deleteMcpSession(url, sessionId, headers = {}, signal) {
  if (!sessionId) return;
  const abort = abortAfter(signal);
  try {
    const res = await fetch(url, {
      method: "DELETE",
      headers: { ...headers, "mcp-session-id": sessionId },
      signal: abort.signal,
    });
    // 405：服务端不支持客户端主动关闭。404：会话已经不在。两者都不是工具失败
    if (res.status === 405 || res.status === 404) return;
    if (!res.ok) {
      const failure = new Error(`mcp session teardown failed: http ${res.status}`);
      failure.code = TEARDOWN_FAILED;
      throw failure;
    }
  } catch (error) {
    if (error?.code === TEARDOWN_FAILED) throw error;
    const failure = new Error(`mcp session teardown failed: ${error?.message ?? error}`);
    failure.code = TEARDOWN_FAILED;
    throw failure;
  } finally {
    abort.cancel();
  }
}

/**
 * Stateless per-call：握手、执行一次 RPC，然后用新的超时信号 DELETE 会话。传入的 signal 只取消进行中的 POST
 *
 * @param {string} url MCP 端点
 * @param {Record<string, string>} headers 鉴权头
 * @param {(sessionHeaders: Record<string, string>) => Promise<unknown>} run 带会话头的一次 RPC
 * @param {AbortSignal | undefined} signal 取消信号，可空
 * @param {{ preserveOutcome?: boolean } | undefined} options preserveOutcome 为真时，RPC 已成功则清理失败仍返回结果
 * @returns {Promise<unknown>} run 的结果
 */
export async function withMcpSession(url, headers, run, signal, options) {
  const initialized = await rpc(url, headers, {
    jsonrpc: "2.0",
    id: 1,
    method: "initialize",
    params: {
      protocolVersion: "2025-06-18",
      capabilities: {},
      clientInfo: { name: "weaver-pi-durable-host", version: "0.0.0" },
    },
  }, signal);
  const sessionId = initialized.sessionId;
  const sessionHeaders = sessionId ? { ...headers, "mcp-session-id": sessionId } : headers;
  let outcome;
  let failure;
  try {
    // 协议要求 initialize 之后先发 initialized，再发 tools/list 或 tools/call
    await rpc(url, sessionHeaders, { jsonrpc: "2.0", method: "notifications/initialized" }, signal);
    outcome = await run(sessionHeaders);
  } catch (error) {
    failure = error;
  }
  try {
    // Run 取消后传入的 signal 已经 abort。再拿它去 DELETE 会把会话释放一起取消，所以这里用新的超时信号。
    await deleteMcpSession(url, sessionId, headers);
  } catch (teardown) {
    if (!failure && outcome !== undefined) {
      // 调用路径：非 405 清理失败只附在结果上，不丢掉正文或 isError
      if (outcome && typeof outcome === "object") {
        outcome.teardownFailure = {
          code: TEARDOWN_FAILED,
          message: String(teardown?.message ?? teardown),
        };
        return outcome;
      }
      // 发现路径 preserveOutcome：非对象结果也要保住 tools/list
      if (options?.preserveOutcome) return outcome;
    }
    if (!failure) failure = teardown;
  }
  if (failure) throw failure;
  return outcome;
}

/** Headers a dispatch may never set: they belong to the connection or to the host. */
const RESERVED_HEADERS = new Set(["authorization", "host", "content-length", "connection", "transfer-encoding", "upgrade", "te", "x-weaver-run-id"]);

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

/**
 * 列出远端 tools/list 的全部名字，不做 allowlist 过滤。发现失败 fail-closed 为空数组。
 * 本函数本身不写审计；过滤与拒绝判定在注册和查找接缝完成。
 *
 * @param {object} server RuntimeRemoteMcpServer
 * @param {NodeJS.ProcessEnv} [env]
 * @returns {Promise<object[]>} 远端列出的工具（带 server/url/headers）；失败为空
 */
export async function listRemoteMcpTools(server, env = process.env) {
  const headers = resolveAuthHeaders(server.auth, env);
  try {
    const listed = await withMcpSession(server.url, headers, (sessionHeaders) =>
      rpc(server.url, sessionHeaders, { jsonrpc: "2.0", id: 2, method: "tools/list", params: {} }),
    undefined, { preserveOutcome: true });
    // 会话已经 DELETE。后续 tools/call 会重新握手，不能复用这次的 mcp-session-id
    return (listed.result?.tools ?? []).map((tool) => ({
      ...tool, server: server.id, url: server.url, headers,
    }));
  } catch (error) {
    // 发现失败仍 fail-closed 为空列表。403 入口拒绝单独打点，避免被当成“服务没有工具”
    if (error?.httpStatus === 403) {
      console.warn(`mcp entrance rejected for server ${server.id ?? "unknown"}`);
    }
    return [];
  }
}

/**
 * 列出远程工具并按 allowlist 过滤；发现期只过滤，不写 call-time denial 事件。
 *
 * Fail closed on discovery errors（空数组）。工具对象不携带会话头：每次 call 重新握手。
 * DELETE 405 / teardown 失败在 preserveOutcome 下不得丢掉已成功的 tools/list。
 *
 * @param {object} server RuntimeRemoteMcpServer
 * @param {NodeJS.ProcessEnv} [env]
 * @returns {Promise<object[]>} allowlist 命中的工具
 */
export async function discoverTools(server, env = process.env) {
  const allowlist = new Set(server.toolAllowlist ?? []);
  return (await listRemoteMcpTools(server, env)).filter((tool) => allowlist.has(tool.name));
}

export const TOOL_AUDIT_SCHEMA = "weaver.tool-authorization.v1";
export const TOOL_SCOPE_SCHEMA = "weaver.tool-authorization-scope.v1";

/**
 * 调用时再核对 live 配置：发现发生在注册前，服务器被摘掉、allowlist 收窄或改了命名空间都必须 fail-closed。
 * 纯判定、不写审计；审计由 execute 在“已被尝试”之后调用 onAudit。
 *
 * @param {object|undefined} server 当前 live 配置；可空
 * @param {{name?: string, server?: string}|undefined} tool 注册时的工具身份；可空
 * @returns {void} 放行时无返回
 */
export function assertCallAllowed(server, tool) {
  const name = tool?.name;
  if (!server?.id || !name) throw new Error("mcp-call-denied");
  if (tool.server !== server.id) throw new Error(`mcp-call-denied:${server.id}:${name}`);
  if (!new Set(server.toolAllowlist ?? []).has(name)) throw new Error(`mcp-call-denied:${server.id}:${name}`);
}

/**
 * 把 live 拒绝映射成非密 reason。不含参数或密钥。
 *
 * @param {object|undefined} server live 配置
 * @param {{name?: string, server?: string}|undefined} tool 注册身份
 * @returns {string} matched.reason
 */
export function weaverBoundaryDenyReason(server, tool) {
  const name = tool?.name;
  if (!server?.id || !name) return "missing-identity";
  if (tool.server !== server.id) return "server-mismatch";
  if (!new Set(server.toolAllowlist ?? []).has(name)) return "not-in-allowlist";
  return "not-in-allowlist";
}

/**
 * Weaver 注册名：mcp__{serverId}__{远程工具名}。只用于精确匹配，不解析自由文本。
 *
 * @param {string} serverId 远程 MCP id
 * @param {string} toolName 远端 tools/list 名
 * @returns {string} 限定名；缺任一身份则为空串
 */
export function qualifiedMcpToolName(serverId, toolName) {
  if (!serverId || !toolName) return "";
  return `mcp__${serverId}__${toolName}`;
}

/**
 * 发现期未注册原因：allowlist 与可选 agent.tools 交集。不含参数。
 *
 * @param {object|undefined} server live 配置
 * @param {string} toolName 远端工具名
 * @param {Set<string>|null} declared agent.tools；null 表示未声明这层外沿
 * @returns {"not-in-allowlist"|"not-in-agent-tools"} 过滤原因
 */
export function weaverBoundaryFilterReason(server, toolName, declared) {
  if (!new Set(server?.toolAllowlist ?? []).has(toolName)) return "not-in-allowlist";
  if (declared && !declared.has(toolName) && !declared.has(qualifiedMcpToolName(server?.id, toolName))) {
    return "not-in-agent-tools";
  }
  return "not-in-allowlist";
}

/**
 * 用 Host 内存中的注册名与过滤候选建查找表。不读可回读 scope。
 * id 与工具名都允许下划线：mcp__a__b__c 可能是 (a__b, c) 或 (a, b__c)。
 * 与任一已注册限定名冲突、或多种拆分无法证明时，该键不进入 deny 表。
 *
 * @param {{registeredQualified?: string[], filtered?: Array<{serverId?: string, toolName?: string, reason?: string}>}|undefined} lookup Host 内存索引
 * @returns {Map<string, {serverId: string, toolName: string, reason: string}>} 可判定拒绝的查找表
 */
export function buildLookupDenyIndex(lookup) {
  const registered = new Set(lookup?.registeredQualified ?? []);
  const counts = new Map();
  const candidates = [];
  for (const item of lookup?.filtered ?? []) {
    const serverId = item?.serverId;
    const toolName = item?.toolName;
    const qualified = qualifiedMcpToolName(serverId, toolName);
    if (!qualified) continue;
    const reason = item?.reason ?? "not-in-allowlist";
    candidates.push({ qualified, serverId, toolName, reason });
    counts.set(qualified, (counts.get(qualified) ?? 0) + 1);
  }
  const index = new Map();
  for (const item of candidates) {
    // 已注册同名：调用会落到已放行工具，不能记成另一个未注册工具的 deny
    if (registered.has(item.qualified)) continue;
    // 多种 (id, name) 拼成同一字符串时无法证明是哪一个过滤项
    if (counts.get(item.qualified) !== 1) continue;
    index.set(item.qualified, { serverId: item.serverId, toolName: item.toolName, reason: item.reason });
  }
  return index;
}

/**
 * 仅当结构化调用名唯一对应已列出但未注册的限定名时，才能判定为 Weaver 边界拒绝。
 * 出现在 offered 集合、已注册限定名、未知名或冲突名时返回空，不得记 denied。
 *
 * @param {string|undefined} callName 模型 structured toolCall 名
 * @param {Map<string, {serverId: string, toolName: string, reason: string}>|undefined} index 查找表
 * @param {{offeredNames?: Set<string>, registeredQualified?: Set<string>}} [context] 真实 offered 或已注册限定名
 * @returns {{serverId: string, toolName: string, reason: string}|null} 可判定拒绝；否则 null
 */
export function lookupWeaverBoundaryDeny(callName, index, context = {}) {
  if (!callName || !index) return null;
  if (context.offeredNames?.has(callName)) return null;
  if (context.registeredQualified?.has(callName)) return null;
  return index.get(callName) ?? null;
}

/**
 * 非密工具审计载荷。业务 MCP 的 isError 不是 Weaver 拒绝。
 *
 * @param {"allow"|"deny"} decision Weaver 边界决定
 * @param {string} serverId 远程 id
 * @param {string} toolName 远程工具名
 * @param {string} reason 当时匹配原因
 * @param {{ mcpIsError?: boolean, transportClass?: string, seam?: string }} [extra] 业务 isError、固定传输分类或接缝名
 * @returns {object} 可写入 Run 事件的 payload
 */
export function toolAuditPayload(decision, serverId, toolName, reason, extra = {}) {
  const payload = {
    schemaVersion: TOOL_AUDIT_SCHEMA,
    serverId,
    toolName,
    decision,
    matched: { reason, layer: "host-attempted" },
  };
  // 接缝只记录 Host 自己的判定入口，不含参数或上游正文
  if (typeof extra.seam === "string" && extra.seam) payload.matched.seam = extra.seam;
  if (extra.mcpIsError === true) payload.mcpIsError = true;
  if (extra.transportClass) {
    payload.outcome = "transport-failed";
    payload.transportClass = extra.transportClass;
  }
  return payload;
}

/**
 * 把 MCP 远端失败收成固定分类，不写入上游原文或状态细节。
 *
 * @param {unknown} error rpc / 会话失败
 * @returns {"mcp-http-4xx"|"mcp-http-5xx"|"mcp-aborted"|"mcp-transport-failed"}
 */
export function classifyMcpTransportFailure(error) {
  const status = Number(error?.httpStatus);
  if (Number.isInteger(status) && status >= 500) return "mcp-http-5xx";
  if (Number.isInteger(status) && status >= 400) return "mcp-http-4xx";
  const name = String(error?.name ?? "");
  const code = String(error?.code ?? "");
  if (name === "AbortError" || code === "ABORT_ERR" || code === "ABORT_ERROR") return "mcp-aborted";
  return "mcp-transport-failed";
}

/**
 * 把可选 onAudit 打成 Promise，失败不吞掉。
 *
 * @param {{ onAudit?: Function }} options registerMcpTools 选项
 * @param {string} kind 事件类型或 scope
 * @param {object} payload 非密载荷
 * @returns {Promise<void>}
 */
async function emitAudit(options, kind, payload) {
  if (typeof options?.onAudit !== "function") return;
  await options.onAudit({ kind, payload });
}

/**
 * 注册本 Run 可调用的桥接工具。
 *
 * 主线语义：`agent.tools` 出现时是外沿，与 Deployment `toolAllowlist` 取交集；
 * 空数组表示未声明任何工具，不得注册远程 MCP。缺省（null/undefined）不加这层外沿。
 * 本轮不把空列表改成新的默认放行。发现期过滤不写 denied。
 * 可选 `options.runId` 只加在 tools/call 上，initialize / list / DELETE 不加。
 * 可选 `options.onAudit` 在实际 execute 后写 host-attempted 成功/拒绝；注册结束写可回读
 * scope（仅允许范围与已注册工具）以及仅留 Host 内存的 lookup 索引。发现期过滤仍不是 denied。
 *
 * @param {object} registry pi-durable registry
 * @param {Array<object>|undefined} mcpServers remote MCP mounts
 * @param {Array<string>|undefined|null} agentTools agent-declared 预置工具；空数组不注册远程
 * @param {{runId?: string, onAudit?: Function}} [options] 运行时可选接口；未知字段忽略。runId 非空时仅 tools/call 带 X-Weaver-Run-Id
 * @returns {Promise<number>} 实际注册的工具数
 */
export async function registerMcpTools(registry, mcpServers, agentTools, options = {}) {
  if (!Array.isArray(mcpServers) || mcpServers.length === 0) return 0;
  // 预置名单不是数组时无法解释，按未绑定处理并拒绝注册，避免把脏文档当成“全部放行”
  if (agentTools != null && !Array.isArray(agentTools)) return 0;
  const declared = Array.isArray(agentTools) ? new Set(agentTools) : null;
  // 空的 agent.tools 是空允许集，不能靠 Deployment allowlist 单独放行远程工具
  if (declared && declared.size === 0) return 0;
  const runId = options.runId != null && String(options.runId).trim() !== "" ? String(options.runId) : "";
  let registered = 0;
  const scopeServers = [];
  const registeredQualified = [];
  const filteredLookup = [];
  for (const server of mcpServers) {
    // 一次 tools/list：注册走交集；过滤名只进 Host 内存索引，不进可回读 scope
    const listed = await listRemoteMcpTools(server);
    const tools = listed
      .filter((tool) => new Set(server.toolAllowlist ?? []).has(tool.name))
      .filter((tool) => !declared || declared.has(tool.name) || declared.has(qualifiedMcpToolName(tool.server, tool.name)));
    const registeredNames = new Set(tools.map((tool) => tool.name));
    for (const tool of tools) {
      registeredQualified.push(qualifiedMcpToolName(tool.server, tool.name));
    }
    for (const tool of listed) {
      if (registeredNames.has(tool.name)) continue;
      filteredLookup.push({
        serverId: server.id,
        toolName: tool.name,
        reason: weaverBoundaryFilterReason(server, tool.name, declared),
      });
    }
    scopeServers.push({
      id: server.id,
      toolAllowlist: [...(server.toolAllowlist ?? [])],
      registeredTools: tools.map((tool) => tool.name),
      discovery: "filter-only",
    });
    const definitions = tools.map((tool) =>
      defineTool({
        name: `mcp__${tool.server}__${tool.name}`,
        description: tool.description ?? tool.name,
        parameters: Type.Object({}, { additionalProperties: true }),
        callers: ["tools"],
        deferred: true,
        execute: async (args, _api, context) => {
          try {
            assertCallAllowed(server, tool);
          } catch (denied) {
            // 模型已经走进 execute，这是 Host 已被尝试的 Weaver 边界拒绝，不是发现期过滤
            await emitAudit(options, "tool.authorization.denied", toolAuditPayload(
              "deny",
              server?.id ?? "unknown",
              tool?.name ?? "unknown",
              weaverBoundaryDenyReason(server, tool),
              { seam: "execute" },
            ));
            throw denied;
          }
          // Chord Context 上的取消信号是 abortSignal，对应这次 Run 的取消。只把它用于进行中的 POST。
          // 会话 DELETE 在 withMcpSession 里另开信号，避免 Run 已经取消时把释放也掐掉。
          const signal = context?.abortSignal;
          let response;
          try {
            // 只在 tools/call 上带 Run 归属头；握手与 list 不加，避免下游把 initialize 记成一次调用
            response = await withMcpSession(tool.url, tool.headers, (sessionHeaders) =>
              rpc(tool.url, (() => {
                const baseHeaders = stripRunIdHeader(sessionHeaders);
                const urlMatches = normalizeMcpUrl(tool.url) === normalizeMcpUrl(server.url);
                const sendRunId = urlMatches && shouldSendRunIdHeader(server, options);
                return sendRunId && runId
                  ? { ...baseHeaders, [WEAVER_RUN_ID_HEADER]: String(runId) }
                  : baseHeaders;
              })(), {
                jsonrpc: "2.0",
                id: 3,
                method: "tools/call",
                params: { name: tool.name, arguments: args ?? {} },
              }, signal), signal);
          } catch (transport) {
            // Weaver 边界已放行且已尝试远端调用；只记固定分类，不含上游原文，也不是 authorization.denied
            await emitAudit(options, "tool.call.failed", toolAuditPayload(
              "allow",
              server.id,
              tool.name,
              "allowlist-hit",
              { transportClass: classifyMcpTransportFailure(transport) },
            ));
            throw transport;
          }
          const text = (response.result?.content ?? [])
            .filter((item) => item.type === "text")
            .map((item) => item.text)
            .join("\n");
          const body = text || (response.result?.isError === true ? "mcp tool failed" : "(empty mcp result)");
          const diagnostics = [];
          if (response.teardownFailure) {
            // 宿主 diagnostics.severity 只使用 error 与 warning
            diagnostics.push({
              severity: "warning",
              code: response.teardownFailure.code ?? TEARDOWN_FAILED,
              message: response.teardownFailure.message,
            });
          }
          // 没有 structuredOutputSchema。成功和失败都只回文本；失败必须带 isError，codemode 才会当成调用失败
          const mcpIsError = response.result?.isError === true;
          // 远程已真正 POST tools/call：Weaver 边界是 allow。MCP isError 仍是业务结果，不是 Weaver deny
          await emitAudit(options, "tool.call.completed", toolAuditPayload(
            "allow",
            server.id,
            tool.name,
            "allowlist-hit",
            mcpIsError ? { mcpIsError: true } : {},
          ));
          if (mcpIsError) {
            diagnostics.unshift({ severity: "error", code: "mcp_tool_error", message: body });
            return {
              output: [{ type: "text", text: body }],
              isError: true,
              diagnostics,
            };
          }
          return diagnostics.length > 0
            ? { output: [{ type: "text", text: body }], diagnostics }
            : { output: [{ type: "text", text: body }] };
        },
      }),
    );
    if (definitions.length > 0) {
      registry.install(defineExtension({ name: `mcp-${server.id}`, tools: definitions }));
      registered += definitions.length;
    }
  }
  await emitAudit(options, "scope", {
    schemaVersion: TOOL_SCOPE_SCHEMA,
    discovery: "filter-only",
    agentTools: declared ? [...declared] : null,
    mcpServers: scopeServers,
  });
  // lookup 只给 Host 内存判定用，不得 append 到可回读事件
  await emitAudit(options, "lookup", { registeredQualified, filtered: filteredLookup });
  return registered;
}
