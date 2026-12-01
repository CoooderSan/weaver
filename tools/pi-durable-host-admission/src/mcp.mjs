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
    });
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
const RESERVED_HEADERS = new Set(["authorization", "host", "content-length", "connection", "transfer-encoding", "upgrade", "te"]);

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
 * Registers the bridged tools a Run may call.
 *
 * `agentTools` is the bound agent's declared tool list: when present it is the outer bound in
 * addition to each server's own allowlist, so an agent cannot reach a tool it never declared.
 * An empty list means the agent declares no tools and nothing is registered.
 */
export async function registerMcpTools(registry, mcpServers, agentTools) {
  if (!Array.isArray(mcpServers) || mcpServers.length === 0) return 0;
  const declared = Array.isArray(agentTools) ? new Set(agentTools) : null;
  if (declared && declared.size === 0) return 0;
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
          const response = await rpc(tool.url, tool.headers, {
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
