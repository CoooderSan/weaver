#!/usr/bin/env node
/**
 * Read-only Grafana MCP server (in-repo).
 *
 * The official `mcp-grafana` is a Go binary we cannot fetch on this network, and
 * the Grafana server itself exposes no MCP endpoint (checked: /api/mcp, /mcp,
 * /api/mcp/sse all 404 and no MCP plugin is installed). This adapter exists so the
 * host still gets exercised against a second real backend with a different tool
 * shape. It is NOT the official server and must be described as an in-repo adapter.
 *
 * Tools: list_datasources, search_dashboards. Both are GET-only.
 */
import { createServer } from "node:http";

const GRAFANA_URL = (process.env.GRAFANA_URL ?? "").replace(/\/$/, "");
const GRAFANA_TOKEN = process.env.GRAFANA_TOKEN ?? "";
if (!GRAFANA_URL || !GRAFANA_TOKEN) {
  console.error("GRAFANA_URL and GRAFANA_TOKEN are required");
  process.exit(2);
}

async function grafana(path) {
  const response = await fetch(`${GRAFANA_URL}${path}`, {
    headers: { authorization: `Bearer ${GRAFANA_TOKEN}`, accept: "application/json" },
    signal: AbortSignal.timeout(15000),
  });
  if (!response.ok) throw new Error(`grafana ${path} -> ${response.status}`);
  return response.json();
}

const TOOLS = [
  {
    name: "list_datasources",
    description: "List the Grafana datasources visible to this service account (names and types only).",
    inputSchema: { type: "object", properties: {}, additionalProperties: false },
    run: async () => {
      const datasources = await grafana("/api/datasources");
      return datasources.map((entry) => ({ name: entry.name, type: entry.type, uid: entry.uid }));
    },
  },
  {
    name: "search_dashboards",
    description: "Search dashboards by free-text query and return their titles and URLs.",
    inputSchema: {
      type: "object",
      properties: { query: { type: "string", minLength: 1, maxLength: 120 } },
      required: ["query"],
      additionalProperties: false,
    },
    run: async (args) => {
      const query = encodeURIComponent(String(args.query ?? ""));
      const hits = await grafana(`/api/search?type=dash-db&limit=5&query=${query}`);
      return hits.map((hit) => ({ title: hit.title, url: hit.url, folder: hit.folderTitle ?? null }));
    },
  },
];

function respond(id, result) { return { jsonrpc: "2.0", id, result }; }
function fail(id, code, message) { return { jsonrpc: "2.0", id, error: { code, message } }; }

const server = createServer(async (req, res) => {
  if (req.method !== "POST") { res.writeHead(405).end(); return; }
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  let request;
  try { request = JSON.parse(Buffer.concat(chunks).toString("utf8")); }
  catch { res.writeHead(400, { "content-type": "application/json" }).end(JSON.stringify(fail(null, -32700, "parse error"))); return; }

  const send = (body) => res.writeHead(200, { "content-type": "application/json" }).end(JSON.stringify(body));
  try {
    switch (request.method) {
      case "initialize":
        return send(respond(request.id, {
          protocolVersion: "2025-06-18",
          capabilities: { tools: {} },
          serverInfo: { name: "weaver-grafana-readonly", version: "0.1.0" },
        }));
      case "notifications/initialized":
        return send(respond(request.id, {}));
      case "tools/list":
        return send(respond(request.id, {
          tools: TOOLS.map((tool) => ({ name: tool.name, description: tool.description, inputSchema: tool.inputSchema })),
        }));
      case "tools/call": {
        const tool = TOOLS.find((entry) => entry.name === request.params?.name);
        if (!tool) return send(fail(request.id, -32602, `unknown tool ${request.params?.name}`));
        const value = await tool.run(request.params?.arguments ?? {});
        return send(respond(request.id, { content: [{ type: "text", text: JSON.stringify(value) }] }));
      }
      default:
        return send(fail(request.id, -32601, `unsupported method ${request.method}`));
    }
  } catch (error) {
    return send(fail(request.id, -32000, String(error?.message ?? error).slice(0, 200)));
  }
});

const port = Number(process.env.WEAVER_GRAFANA_MCP_PORT ?? 0);
server.listen(port, "127.0.0.1", () => {
  console.log(JSON.stringify({ grafanaMcp: "listening", port: server.address().port, url: GRAFANA_URL }));
});
