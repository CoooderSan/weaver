#!/usr/bin/env node
/**
 * Starts the synthetic test MCP Server on a stable loopback port so a Weaver
 * test Deployment can mount it while live evals read /__eval__/calls.
 */
import { startTestMcpServer } from "./mcp-server.ts";

const port = Number(process.env.WEAVER_EVAL_MCP_PORT ?? 19090);
if (!Number.isInteger(port) || port < 1 || port > 65535) {
  console.error("WEAVER_EVAL_MCP_PORT must be an integer from 1 to 65535");
  process.exit(1);
}

const server = await startTestMcpServer({ port });
console.log(`[agent-evals] test MCP Server listening on ${server.url}`);
console.log(`[agent-evals] call records: GET ${server.url}/__eval__/calls`);
console.log("[agent-evals] Ctrl+C to stop");

for (const signal of ["SIGINT", "SIGTERM"] as const) {
  process.on(signal, () => {
    void server.close().finally(() => process.exit(0));
  });
}
