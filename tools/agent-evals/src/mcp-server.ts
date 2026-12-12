/**
 * Synthetic test MCP Server for Agent evals.
 *
 * Speaks the same streamable-http JSON-RPC shape the Pi durable host bridge
 * expects. Every tools/call is attributed at record time from the runtime
 * `X-Weaver-Run-Id` header. Application query `?runId=` only filters
 * `/__eval__/calls` reads and must not stamp call attribution. There is no
 * process-global epoch and no post-hoc bind: unattributed calls stay
 * runId=null and cannot count as proven evidence for a later case.
 */

import { createServer, type IncomingMessage, type Server, type ServerResponse } from "node:http";
import { MAX_NODE_TIMER_MS } from "./config.ts";

/** 未传入用例剩余预算时，读/清调用记录的默认上限（毫秒） */
export const DEFAULT_MCP_RECORD_TIMEOUT_MS = 10_000;

export type JsonObject = { [key: string]: JsonPrimitive | JsonObject | JsonArray };
export type JsonArray = Array<JsonPrimitive | JsonObject | JsonArray>;
export type JsonPrimitive = string | number | boolean | null;

/** Header the Pi durable host sends so tools/call is attributable at record time */
export const WEAVER_RUN_ID_HEADER = "x-weaver-run-id";

/**
 * lookup_synthetic 返回的稳定 source。不出现在用例输入里，live 评测用它证明答案用了工具结果。
 * 不用 label（含 recordId，会跟输入重叠）。
 */
export const SYNTHETIC_LOOKUP_SOURCE = "weaver-agent-evals";

export type McpCallRecord = {
  /** Tool name requested by the runtime */
  name: string;
  /** JSON-RPC tool arguments object */
  arguments: JsonObject;
  /** Wall-clock ISO timestamp when the call was recorded */
  at: string;
  /**
   * Run id proven at tools/call time via the runtime `X-Weaver-Run-Id` header.
   * Null when the caller did not present that header (unproven).
   */
  runId: string | null;
};

export type TestMcpTool = {
  name: string;
  description: string;
  inputSchema: JsonObject;
  /** Deterministic text content returned to the runtime */
  handler: (args: JsonObject) => string;
};

export type TestMcpServer = {
  /** MCP JSON-RPC endpoint the Deployment should mount */
  url: string;
  /** Bound TCP port */
  port: number;
  /** Returns a copy of recorded tools/call entries */
  getCalls: () => McpCallRecord[];
  /** Clears recorded calls so the next case starts clean */
  clearCalls: () => void;
  /** Stops the HTTP server */
  close: () => Promise<void>;
};

const DEFAULT_TOOLS: TestMcpTool[] = [
  {
    name: "lookup_synthetic",
    description: "Returns a synthetic record for eval fixtures only",
    inputSchema: {
      type: "object",
      properties: {
        recordId: { type: "string" },
      },
      required: ["recordId"],
      additionalProperties: false,
    },
    handler: (args) => {
      const recordId = typeof args.recordId === "string" ? args.recordId : "unknown";
      return JSON.stringify({ recordId, label: `synthetic-${recordId}`, source: SYNTHETIC_LOOKUP_SOURCE });
    },
  },
];

/**
 * Starts a loopback MCP server that records tool calls for deterministic asserts.
 *
 * @param options.port - Optional fixed port; 0 binds an ephemeral port
 * @param options.tools - Tool catalog; defaults to the synthetic lookup tool
 * @returns Handle with URL, call records, and shutdown
 */
export async function startTestMcpServer(options: {
  port?: number;
  tools?: TestMcpTool[];
} = {}): Promise<TestMcpServer> {
  const tools = options.tools ?? DEFAULT_TOOLS;
  const calls: McpCallRecord[] = [];
  const toolByName = new Map(tools.map((tool) => [tool.name, tool]));

  const server = createServer((req, res) => {
    void handleRequest(req, res, tools, toolByName, calls);
  });

  await listen(server, options.port ?? 0);
  const address = server.address();
  if (!address || typeof address === "string") {
    server.close();
    throw new Error("Test MCP server failed to bind a TCP port");
  }

  return {
    url: `http://127.0.0.1:${address.port}`,
    port: address.port,
    getCalls: () => calls.map((call) => ({
      ...call,
      arguments: { ...call.arguments },
    })),
    clearCalls: () => {
      calls.length = 0;
    },
    close: () =>
      new Promise((resolve, reject) => {
        server.close((error) => (error ? reject(error) : resolve()));
      }),
  };
}

/**
 * Fetches call records from a running test MCP Server's control surface.
 * 请求与读正文都受 timeoutMs 约束；超时或非 JSON 不得返回空数组冒充“无调用”。
 *
 * @param mcpBaseUrl - Base URL of the test MCP Server
 * @param fetchImpl - Injected fetch for tests
 * @param runId - When set, only returns calls attributed to that Run at call time
 * @param timeoutMs - 剩余用例预算；≤0 立即失败。默认 10s，避免无界挂起
 * @returns Recorded tools/call entries
 */
export async function fetchMcpCallRecords(
  mcpBaseUrl: string,
  fetchImpl: typeof fetch = fetch,
  runId?: string,
  timeoutMs: number = DEFAULT_MCP_RECORD_TIMEOUT_MS,
): Promise<McpCallRecord[]> {
  const base = `${mcpBaseUrl.replace(/\/$/, "")}/__eval__/calls`;
  const url = runId ? `${base}?runId=${encodeURIComponent(runId)}` : base;
  const parsed = await fetchJsonWithTimeout<{ calls?: McpCallRecord[] }>(
    url,
    { method: "GET" },
    fetchImpl,
    timeoutMs,
    "read MCP call records",
  );
  if (!Array.isArray(parsed.calls)) {
    throw new Error("MCP call records response is missing calls[]");
  }
  return parsed.calls;
}

/**
 * 按需清理测试 MCP 的调用记录。
 * 评测 harness 不得在无 runId 时调用本函数，否则会清空共享 recorder 上其他批次的证据。
 *
 * @param mcpBaseUrl - 测试 MCP Server 基址
 * @param fetchImpl - 测试注入的 fetch
 * @param runId - 设置时只清该 Run；省略则清全部（仅单测/显式维护使用）
 * @param timeoutMs - 剩余用例预算；≤0 立即失败
 */
export async function clearMcpCallRecords(
  mcpBaseUrl: string,
  fetchImpl: typeof fetch = fetch,
  runId?: string,
  timeoutMs: number = DEFAULT_MCP_RECORD_TIMEOUT_MS,
): Promise<void> {
  const base = `${mcpBaseUrl.replace(/\/$/, "")}/__eval__/calls`;
  const url = runId ? `${base}?runId=${encodeURIComponent(runId)}` : base;
  await fetchJsonWithTimeout(
    url,
    { method: "DELETE" },
    fetchImpl,
    timeoutMs,
    "clear MCP call records",
  );
}

/**
 * 从 tools/call 请求提取运行时归属 Run ID。
 * 只认 `X-Weaver-Run-Id` 头；`?runId=` 是 `/__eval__/calls` 的应用查询，不得抢占归属。
 *
 * @param req - 入站 HTTP 请求
 * @returns 非空头值；无合法头时为 null（无归属）
 */
export function extractRunIdFromRequest(req: IncomingMessage): string | null {
  const raw = req.headers[WEAVER_RUN_ID_HEADER];
  const fromHeader = Array.isArray(raw) ? raw[0] : raw;
  const trimmed = fromHeader?.trim();
  return trimmed || null;
}

async function handleRequest(
  req: IncomingMessage,
  res: ServerResponse,
  tools: TestMcpTool[],
  toolByName: Map<string, TestMcpTool>,
  calls: McpCallRecord[],
): Promise<void> {
  try {
    const url = new URL(req.url ?? "/", "http://127.0.0.1");
    const filterRunId = url.searchParams.get("runId");

    // ?runId= 只过滤读/清记录，不参与 tools/call 落盘归属。
    if (url.pathname === "/__eval__/calls" && req.method === "GET") {
      const filtered = filterRunId
        ? calls.filter((call) => call.runId === filterRunId)
        : calls;
      sendJson(res, 200, { calls: filtered });
      return;
    }
    if (url.pathname === "/__eval__/calls" && req.method === "DELETE") {
      if (filterRunId) {
        for (let index = calls.length - 1; index >= 0; index -= 1) {
          if (calls[index]?.runId === filterRunId) calls.splice(index, 1);
        }
      } else {
        calls.length = 0;
      }
      sendJson(res, 200, { cleared: true });
      return;
    }
    if (req.method !== "POST") {
      sendJson(res, 405, { error: "method not allowed" });
      return;
    }

    const raw = await readBody(req);
    const body = raw ? JSON.parse(raw) as {
      jsonrpc?: string;
      id?: string | number | null;
      method?: string;
      params?: { name?: string; arguments?: JsonObject };
    } : {};

    if (body.method === "initialize") {
      sendJson(res, 200, {
        jsonrpc: "2.0",
        id: body.id ?? null,
        result: {
          protocolVersion: "2025-06-18",
          capabilities: { tools: {} },
          serverInfo: { name: "weaver-agent-evals-mcp", version: "0.0.0" },
        },
      });
      return;
    }
    if (body.method === "notifications/initialized") {
      res.writeHead(202).end();
      return;
    }
    if (body.method === "tools/list") {
      sendJson(res, 200, {
        jsonrpc: "2.0",
        id: body.id ?? null,
        result: {
          tools: tools.map((tool) => ({
            name: tool.name,
            description: tool.description,
            inputSchema: tool.inputSchema,
          })),
        },
      });
      return;
    }
    if (body.method === "tools/call") {
      const name = body.params?.name ?? "";
      const args = body.params?.arguments ?? {};
      // 落盘归属只认运行时头，忽略 URL 查询。
      const runId = extractRunIdFromRequest(req);
      calls.push({
        name,
        arguments: { ...(args ?? {}) },
        at: new Date().toISOString(),
        runId,
      });
      const tool = toolByName.get(name);
      if (!tool) {
        sendJson(res, 200, {
          jsonrpc: "2.0",
          id: body.id ?? null,
          error: { code: -32601, message: `Unknown tool: ${name}` },
        });
        return;
      }
      sendJson(res, 200, {
        jsonrpc: "2.0",
        id: body.id ?? null,
        result: {
          content: [{ type: "text", text: tool.handler(args) }],
        },
      });
      return;
    }
    sendJson(res, 200, {
      jsonrpc: "2.0",
      id: body.id ?? null,
      result: {},
    });
  } catch (error) {
    sendJson(res, 500, {
      error: error instanceof Error ? error.message : "mcp handler failure",
    });
  }
}

/**
 * 有界 JSON 请求。超时或 abort 时抛错，避免慢 recorder 拖破用例预算，也避免空结果被当成无调用通过。
 *
 * @param url - 完整 URL
 * @param init - fetch 选项（不含 signal）
 * @param fetchImpl - fetch 实现
 * @param timeoutMs - 剩余毫秒；≤0 不发请求
 * @param label - 错误信息前缀
 * @returns 解析后的 JSON 对象；正文为空时为 {}
 */
async function fetchJsonWithTimeout<T>(
  url: string,
  init: RequestInit,
  fetchImpl: typeof fetch,
  timeoutMs: number,
  label: string,
): Promise<T> {
  if (!Number.isFinite(timeoutMs) || timeoutMs <= 0) {
    throw new Error(`Failed to ${label}: no remaining case budget`);
  }
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), Math.min(timeoutMs, MAX_NODE_TIMER_MS));
  let response: Response;
  let text: string;
  try {
    response = await fetchImpl(url, { ...init, signal: controller.signal });
    text = await readAbortableText(response, controller.signal);
  } catch (error) {
    const name = error && typeof error === "object" ? (error as { name?: string }).name : "";
    if (controller.signal.aborted || name === "AbortError" || name === "TimeoutError") {
      throw new Error(`Failed to ${label}: exceeded remaining case budget`);
    }
    throw error;
  } finally {
    clearTimeout(timer);
  }
  if (!response.ok) {
    throw new Error(`Failed to ${label}: HTTP ${response.status}`);
  }
  if (!text) return {} as T;
  try {
    return JSON.parse(text) as T;
  } catch {
    throw new Error(`Failed to ${label}: non-JSON body`);
  }
}

/**
 * 读取响应正文；abort 时取消 body，避免慢正文拖到 Vitest。
 *
 * @param response - fetch 已得到的 Response
 * @param signal - 用例剩余预算 abort
 * @returns 原始正文
 */
async function readAbortableText(response: Response, signal: AbortSignal): Promise<string> {
  if (signal.aborted) {
    try { await response.body?.cancel(); } catch { /* 超时路径只需要停下 */ }
    const skipped = new Error("response body skipped: case budget exhausted");
    skipped.name = "AbortError";
    throw skipped;
  }
  return new Promise((resolve, reject) => {
    const onAbort = () => {
      void response.body?.cancel().catch(() => undefined);
      const aborted = new Error("response body exceeded remaining case budget");
      aborted.name = "AbortError";
      reject(aborted);
    };
    signal.addEventListener("abort", onAbort, { once: true });
    response.text().then(
      (text) => {
        signal.removeEventListener("abort", onAbort);
        resolve(text);
      },
      (error) => {
        signal.removeEventListener("abort", onAbort);
        reject(error);
      },
    );
  });
}

function listen(server: Server, port: number): Promise<void> {
  return new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(port, "127.0.0.1", () => {
      server.off("error", reject);
      resolve();
    });
  });
}

function readBody(req: IncomingMessage): Promise<string> {
  return new Promise((resolve, reject) => {
    const chunks: Buffer[] = [];
    req.on("data", (chunk) => chunks.push(Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk)));
    req.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
    req.on("error", reject);
  });
}

function sendJson(res: ServerResponse, status: number, body: unknown): void {
  res.writeHead(status, { "content-type": "application/json" });
  res.end(JSON.stringify(body));
}
