/**
 * A stateful MCP server must still yield tools.
 *
 * Spring AI's streamable endpoint hands out `mcp-session-id` on initialize and refuses every later
 * request without it — including `tools/list`. The host used to ignore that header, and because
 * discovery failures are swallowed, the symptom was "the agent has no tools" rather than an error.
 * This server behaves the same way, so a regression fails loudly here.
 */
import http from "node:http";
import { discoverTools, registerMcpTools } from "./src/mcp.mjs";

const SESSION = "session-under-test";
const RUN_ID = "bbbbbbbb-bbbb-4ccc-8ddd-eeeeeeeeeeee";
const requests = [];

const server = http.createServer(async (req, res) => {
  if (req.method === "DELETE") {
    requests.push({ method: "DELETE", session: req.headers["mcp-session-id"] ?? null });
    res.writeHead(200).end();
    return;
  }
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = chunks.length ? JSON.parse(Buffer.concat(chunks).toString("utf8")) : {};
  requests.push({
    method: body.method,
    session: req.headers["mcp-session-id"] ?? null,
    runIdHeader: req.headers["x-weaver-run-id"] ?? null,
  });

  if (body.method === "initialize") {
    res.writeHead(200, { "content-type": "application/json", "mcp-session-id": SESSION });
    res.end(JSON.stringify({ jsonrpc: "2.0", id: body.id, result: { protocolVersion: "2025-06-18", capabilities: {} } }));
    return;
  }
  if (body.method === "notifications/initialized") {
    // Notifications are acknowledged with an empty body.
    res.writeHead(202).end();
    return;
  }
  if (req.headers["mcp-session-id"] !== SESSION) {
    res.writeHead(400, { "content-type": "application/json" });
    res.end(JSON.stringify({ jsonrpc: "2.0", id: body.id, error: { code: -32600, message: "missing session" } }));
    return;
  }
  if (body.method === "tools/list") {
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ jsonrpc: "2.0", id: body.id,
      result: { tools: [{ name: "metrics.get_summary", description: "summary", inputSchema: { type: "object" } }] } }));
    return;
  }
  if (body.method === "tools/call") {
    res.writeHead(200, { "content-type": "text/event-stream" });
    res.end(`data: ${JSON.stringify({ jsonrpc: "2.0", id: body.id,
      result: { content: [{ type: "text", text: JSON.stringify({ resourceId: "W1", caller: "authenticated" }) }] } })}\n\n`);
    return;
  }
  res.writeHead(404).end();
});
await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
const url = `http://127.0.0.1:${server.address().port}/mcp`;

let exitCode = 0;
try {
  const spec = { id: "demo", transport: "streamable-http", url, auth: { mode: "none" }, toolAllowlist: ["metrics.get_summary"] };
  const tools = await discoverTools(spec);
  if (tools.length !== 1) throw new Error(`discovery returned ${tools.length} tools; the session header was not carried`);
  const listed = requests.find((entry) => entry.method === "tools/list");
  if (listed?.session !== SESSION) throw new Error("tools/list did not carry the session id");

  const registered = [];
  const registry = { install: (extension) => registered.push(...(extension.tools ?? [])) };
  const count = await registerMcpTools(registry, [spec], undefined);
  if (count !== 1) throw new Error(`registered ${count} tools`);
  const outcome = await registered[0].execute({ resourceId: "W1" });
  const payload = JSON.parse(outcome.output[0].text);
  if (payload.resourceId !== "W1") throw new Error("tool call did not reach the server");
  const unmarkedCall = [...requests].reverse().find((entry) => entry.method === "tools/call");
  if (unmarkedCall?.runIdHeader) {
    throw new Error("X-Weaver-Run-Id must not be sent when options.runId is omitted");
  }

  const closedWithRunId = [];
  const closedRegistry = { install: (extension) => closedWithRunId.push(...(extension.tools ?? [])) };
  const closedCount = await registerMcpTools(closedRegistry, [spec], undefined, { runId: RUN_ID });
  if (closedCount !== 1) throw new Error(`closed-with-runId register ${closedCount}`);
  const closedBefore = requests.length;
  await closedWithRunId[0].execute({ resourceId: "W1" });
  const closedCall = requests.slice(closedBefore).find((entry) => entry.method === "tools/call");
  if (closedCall?.runIdHeader) {
    throw new Error("X-Weaver-Run-Id must not be sent when the server is not opted in");
  }

  const attributed = [];
  const attributedRegistry = { install: (extension) => attributed.push(...(extension.tools ?? [])) };
  const attributedCount = await registerMcpTools(
    attributedRegistry,
    [spec],
    undefined,
    { runId: RUN_ID, sendRunIdHeaderTo: [{ id: "demo", url }] },
  );
  if (attributedCount !== 1) throw new Error(`attributed register ${attributedCount}`);
  const beforeCall = requests.length;
  await attributed[0].execute({ resourceId: "W1" });
  const attributedSlice = requests.slice(beforeCall);
  const attributedCall = attributedSlice.filter((entry) => entry.method === "tools/call");
  const attributedOther = attributedSlice.filter((entry) => entry.method && entry.method !== "tools/call");
  if (attributedCall.length !== 1 || attributedCall[0].runIdHeader !== RUN_ID) {
    throw new Error(`tools/call header mismatch: ${JSON.stringify(attributedCall)}`);
  }
  const leaked = attributedOther.filter((entry) => entry.runIdHeader);
  if (leaked.length > 0) {
    throw new Error(`X-Weaver-Run-Id leaked onto non-call methods: ${JSON.stringify(leaked)}`);
  }

  console.log(JSON.stringify({
    ok: true,
    sessionCarried: true,
    tools: tools.map((tool) => tool.name),
    callReachedServer: true,
    headerOnlyOnToolsCall: true,
    headerMatchedRunId: true,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 300) }, null, 2));
} finally {
  server.close();
  setTimeout(() => process.exit(exitCode), 50);
}
