/**
 * Stateless MCP sessions are released with HTTP DELETE, not notifications/cancelled.
 *
 * Each tools/list and tools/call opens its own session and deletes it. An aborted Run
 * signal stops an in-flight POST, and the following DELETE still uses a live signal.
 */
import http from "node:http";
import { discoverTools, registerMcpTools } from "./src/mcp.mjs";

const requests = [];
let sessions = 0;

const server = http.createServer(async (req, res) => {
  if (req.method === "DELETE") {
    requests.push({ http: "DELETE", session: req.headers["mcp-session-id"] ?? null });
    res.writeHead(200).end();
    return;
  }
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = chunks.length ? JSON.parse(Buffer.concat(chunks).toString("utf8")) : {};
  requests.push({ http: "POST", method: body.method ?? null, session: req.headers["mcp-session-id"] ?? null });
  if (body.method === "initialize") {
    sessions += 1;
    const session = `session-${sessions}`;
    res.writeHead(200, { "content-type": "application/json", "mcp-session-id": session });
    res.end(JSON.stringify({ jsonrpc: "2.0", id: body.id, result: { protocolVersion: "2025-06-18", capabilities: {} } }));
    return;
  }
  if (body.method === "notifications/initialized") {
    res.writeHead(202).end();
    return;
  }
  if (!req.headers["mcp-session-id"]) {
    res.writeHead(400).end();
    return;
  }
  if (body.method === "tools/list") {
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ jsonrpc: "2.0", id: body.id,
      result: { tools: [{ name: "get_quote", description: "quote", inputSchema: { type: "object" } }] } }));
    return;
  }
  if (body.method === "tools/call") {
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ jsonrpc: "2.0", id: body.id,
      result: { content: [{ type: "text", text: "{\"sku\":\"widget\"}" }] } }));
    return;
  }
  if (body.method === "tools/hang") {
    // 不返回，用来证明 AbortSignal 能中止进行中的 POST
    return;
  }
  res.writeHead(404).end();
});
await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
const url = `http://127.0.0.1:${server.address().port}/mcp`;

/**
 * tools/call 已经返回之后，DELETE 非 405 失败仍要留下正文和 isError
 *
 * @returns {Promise<{ successKept: boolean, errorKept: boolean }>}
 */
async function callDespiteDeleteFailure() {
  const calls = { deletes: 0 };
  const server = http.createServer(async (req, res) => {
    if (req.method === "DELETE") {
      calls.deletes += 1;
      res.writeHead(500).end();
      return;
    }
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const body = chunks.length ? JSON.parse(Buffer.concat(chunks).toString("utf8")) : {};
    if (body.method === "initialize") {
      res.writeHead(200, { "content-type": "application/json", "mcp-session-id": "delete-fails" });
      res.end(JSON.stringify({ jsonrpc: "2.0", id: body.id, result: {} }));
      return;
    }
    if (body.method === "notifications/initialized") {
      res.writeHead(202).end();
      return;
    }
    if (body.method === "tools/list") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ jsonrpc: "2.0", id: body.id, result: { tools: [
        { name: "ok_quote", inputSchema: { type: "object" } },
        { name: "bad_quote", inputSchema: { type: "object" } },
      ] } }));
      return;
    }
    if (body.method === "tools/call" && body.params?.name === "ok_quote") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ jsonrpc: "2.0", id: body.id, result: { content: [{ type: "text", text: "kept-success" }] } }));
      return;
    }
    if (body.method === "tools/call" && body.params?.name === "bad_quote") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ jsonrpc: "2.0", id: body.id,
        result: { content: [{ type: "text", text: "kept-error" }], isError: true } }));
      return;
    }
    res.writeHead(404).end();
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const url = `http://127.0.0.1:${server.address().port}/mcp`;
  const spec = { id: "keep", transport: "streamable-http", url, auth: { mode: "none" }, toolAllowlist: ["ok_quote", "bad_quote"] };
  const registered = [];
  const registry = { install: (extension) => registered.push(...(extension.tools ?? [])) };
  await registerMcpTools(registry, [spec], ["ok_quote", "bad_quote"]);
  const ok = registered.find((tool) => tool.name.endsWith("ok_quote"));
  const bad = registered.find((tool) => tool.name.endsWith("bad_quote"));
  const success = await ok.execute({});
  const failure = await bad.execute({});
  server.close();
  const successKept = !success.isError
    && String(success.output?.[0]?.text ?? "").includes("kept-success")
    && (success.diagnostics ?? []).some((item) => item.code === "PI_REMOTE_MCP_TEARDOWN_FAILED");
  const errorKept = failure.isError === true
    && String(failure.output?.[0]?.text ?? "").includes("kept-error")
    && (failure.diagnostics ?? []).some((item) => item.code === "PI_REMOTE_MCP_TEARDOWN_FAILED");
  if (calls.deletes < 2) throw new Error(`expected failing DELETEs, saw ${calls.deletes}`);
  return { successKept, errorKept };
}

let exitCode = 0;
try {
  const spec = { id: "catalog", transport: "streamable-http", url, auth: { mode: "none" }, toolAllowlist: ["get_quote"] };
  const tools = await discoverTools(spec);
  if (tools.length !== 1) throw new Error(`expected one tool, got ${tools.length}`);
  const listed = requests.filter((entry) => entry.method === "tools/list");
  const deleted = requests.filter((entry) => entry.http === "DELETE");
  if (listed.length !== 1 || listed[0].session !== "session-1") throw new Error("tools/list did not use its own session");
  if (!deleted.some((entry) => entry.session === "session-1")) throw new Error("tools/list session was not deleted");

  const registered = [];
  const registry = { install: (extension) => registered.push(...(extension.tools ?? [])) };
  const count = await registerMcpTools(registry, [spec], undefined);
  if (count !== 1) throw new Error(`registered ${count}`);
  const outcome = await registered[0].execute({ sku: "widget" });
  if (!outcome.output[0].text.includes("widget")) throw new Error("tool call missed the server");
  const calls = requests.filter((entry) => entry.method === "tools/call");
  if (calls.length !== 1 || calls[0].session === "session-1") throw new Error("tools/call reused the deleted session");
  if (!requests.some((entry) => entry.http === "DELETE" && entry.session === calls[0].session)) {
    throw new Error("tools/call session was not deleted");
  }
  if (requests.some((entry) => entry.method === "notifications/cancelled")) {
    throw new Error("teardown must not depend on notifications/cancelled");
  }

  let hangDeletes = 0;
  const hanging = http.createServer(async (req, res) => {
    if (req.method === "DELETE") {
      hangDeletes += 1;
      res.writeHead(200).end();
      return;
    }
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const body = chunks.length ? JSON.parse(Buffer.concat(chunks).toString("utf8")) : {};
    if (body.method === "initialize") {
      res.writeHead(200, { "content-type": "application/json", "mcp-session-id": "hang" });
      res.end(JSON.stringify({ jsonrpc: "2.0", id: body.id, result: {} }));
      return;
    }
    if (body.method === "notifications/initialized") {
      res.writeHead(202).end();
      return;
    }
    if (body.method === "tools/list") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ jsonrpc: "2.0", id: body.id,
        result: { tools: [{ name: "get_quote", description: "quote", inputSchema: { type: "object" } }] } }));
      return;
    }
    // tools/call 故意不结束，直到 execute 传入的 Run 取消信号中止这次 POST
  });
  await new Promise((resolve) => hanging.listen(0, "127.0.0.1", resolve));
  const hangUrl = `http://127.0.0.1:${hanging.address().port}/mcp`;
  const hangTools = [];
  const hangRegistry = { install: (extension) => hangTools.push(...(extension.tools ?? [])) };
  const hangSpec = { id: "hang", transport: "streamable-http", url: hangUrl, auth: { mode: "none" }, toolAllowlist: ["get_quote"] };
  const hangCount = await registerMcpTools(hangRegistry, [hangSpec], ["get_quote"]);
  if (hangCount !== 1) throw new Error(`expected the cancel fixture to register one tool, got ${hangCount}`);
  const controller = new AbortController();
  const pending = hangTools[0].execute({}, {}, { abortSignal: controller.signal });
  setTimeout(() => controller.abort(), 30);
  let aborted = false;
  try {
    await pending;
  } catch {
    aborted = true;
  }
  hanging.close();
  if (!aborted) throw new Error("Run cancel signal did not stop the in-flight POST");
  if (hangDeletes < 1) throw new Error("cleanup reused the cancelled signal and never reached DELETE");

  let methodNotAllowed = 0;
  const unsupported = http.createServer(async (req, res) => {
    if (req.method === "DELETE") {
      methodNotAllowed += 1;
      res.writeHead(405).end();
      return;
    }
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const body = chunks.length ? JSON.parse(Buffer.concat(chunks).toString("utf8")) : {};
    if (body.method === "initialize") {
      res.writeHead(200, { "content-type": "application/json", "mcp-session-id": "no-delete" });
      res.end(JSON.stringify({ jsonrpc: "2.0", id: body.id, result: {} }));
      return;
    }
    if (body.method === "notifications/initialized") {
      res.writeHead(202).end();
      return;
    }
    if (body.method === "tools/list") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ jsonrpc: "2.0", id: body.id,
        result: { tools: [{ name: "get_quote", description: "quote", inputSchema: { type: "object" } }] } }));
      return;
    }
    res.writeHead(404).end();
  });
  await new Promise((resolve) => unsupported.listen(0, "127.0.0.1", resolve));
  const unsupportedUrl = `http://127.0.0.1:${unsupported.address().port}/mcp`;
  const unsupportedSpec = {
    id: "catalog", transport: "streamable-http", url: unsupportedUrl, auth: { mode: "none" }, toolAllowlist: ["get_quote"],
  };
  const discovered = await discoverTools(unsupportedSpec);
  if (discovered.length !== 1) throw new Error(`405 teardown dropped tools/list: ${discovered.length}`);
  const allowedDespiteEmptyAgent = [];
  const allowedRegistry = { install: (extension) => allowedDespiteEmptyAgent.push(...(extension.tools ?? [])) };
  const emptyAgentCount = await registerMcpTools(allowedRegistry, [unsupportedSpec], []);
  const declaredCount = await registerMcpTools(
    { install: (extension) => allowedDespiteEmptyAgent.push(...(extension.tools ?? [])) },
    [unsupportedSpec],
    ["get_quote"],
  );
  unsupported.close();
  if (methodNotAllowed < 1) throw new Error("DELETE 405 was never observed");
  // 主线：空的 agent.tools 与 Deployment allowlist 取交集后为空白，不得注册远程工具
  if (emptyAgentCount !== 0) throw new Error(`empty agent.tools still registered remote tools: ${emptyAgentCount}`);
  if (declaredCount !== 1) throw new Error(`declared agent.tools should keep the allowlisted remote tool: ${declaredCount}`);

  let goneDeletes = 0;
  const gone = http.createServer(async (req, res) => {
    if (req.method === "DELETE") {
      goneDeletes += 1;
      res.writeHead(404).end();
      return;
    }
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const body = chunks.length ? JSON.parse(Buffer.concat(chunks).toString("utf8")) : {};
    if (body.method === "initialize") {
      res.writeHead(200, { "content-type": "application/json", "mcp-session-id": "already-gone" });
      res.end(JSON.stringify({ jsonrpc: "2.0", id: body.id, result: {} }));
      return;
    }
    if (body.method === "notifications/initialized") {
      res.writeHead(202).end();
      return;
    }
    if (body.method === "tools/list") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ jsonrpc: "2.0", id: body.id,
        result: { tools: [{ name: "get_quote", description: "quote", inputSchema: { type: "object" } }] } }));
      return;
    }
    res.writeHead(404).end();
  });
  await new Promise((resolve) => gone.listen(0, "127.0.0.1", resolve));
  const goneUrl = `http://127.0.0.1:${gone.address().port}/mcp`;
  const goneDiscovered = await discoverTools({
    id: "catalog", transport: "streamable-http", url: goneUrl, auth: { mode: "none" }, toolAllowlist: ["get_quote"],
  });
  gone.close();
  if (goneDeletes < 1) throw new Error("DELETE 404 was never observed");
  if (goneDiscovered.length !== 1) throw new Error(`404 teardown dropped tools/list: ${goneDiscovered.length}`);

  const preserved = await callDespiteDeleteFailure();
  if (!preserved.successKept || !preserved.errorKept) {
    throw new Error(`tool result was dropped after DELETE failed: ${JSON.stringify(preserved)}`);
  }

  console.log(JSON.stringify({
    ok: true,
    deletedSessions: deleted.length + 1,
    listSessionDeleted: true,
    callSessionDeleted: true,
    stateless: true,
    aborted: true,
    methodNotAllowedKeepsTools: true,
    goneSessionKeepsTools: true,
    emptyAgentToolsRegistersNothing: true,
    declaredAgentToolsKeepsAllowlistedRemote: true,
    callResultKeptAfterTeardownFailure: true,
    errorResultKeptAfterTeardownFailure: true,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 400) }, null, 2));
} finally {
  server.close();
  setTimeout(() => process.exit(exitCode), 50);
}
