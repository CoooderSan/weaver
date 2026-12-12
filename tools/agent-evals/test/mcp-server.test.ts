import { describe, expect, it } from "vitest";
import {
  clearMcpCallRecords,
  fetchMcpCallRecords,
  startTestMcpServer,
  WEAVER_RUN_ID_HEADER,
} from "../src/mcp-server.ts";

describe("startTestMcpServer", () => {
  it("lists tools and records tools/call with call-time Run attribution", async () => {
    const server = await startTestMcpServer();
    try {
      const listed = await rpc(server.url, {
        jsonrpc: "2.0",
        id: 1,
        method: "tools/list",
        params: {},
      });
      expect(listed.result.tools[0].name).toBe("lookup_synthetic");

      const runId = "bbbbbbbb-bbbb-4ccc-8ddd-eeeeeeeeeeee";
      await rpc(server.url, {
        jsonrpc: "2.0",
        id: 2,
        method: "tools/call",
        params: { name: "lookup_synthetic", arguments: { recordId: "rec-synthetic-42" } },
      }, { [WEAVER_RUN_ID_HEADER]: runId });

      const calls = await fetchMcpCallRecords(server.url, fetch, runId);
      expect(calls).toHaveLength(1);
      expect(calls[0]).toMatchObject({
        name: "lookup_synthetic",
        arguments: { recordId: "rec-synthetic-42" },
        runId,
      });

      await clearMcpCallRecords(server.url);
      expect(await fetchMcpCallRecords(server.url)).toEqual([]);
    } finally {
      await server.close();
    }
  });

  it("keeps unattributed calls out of a later Run's proven evidence", async () => {
    const server = await startTestMcpServer();
    try {
      const timedOutRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
      const laterRun = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";

      // Timed-out Run keeps calling MCP after the harness moved on.
      await rpc(server.url, {
        jsonrpc: "2.0",
        id: 1,
        method: "tools/call",
        params: { name: "lookup_synthetic", arguments: { recordId: "rec-synthetic-42" } },
      }, { [WEAVER_RUN_ID_HEADER]: timedOutRun });

      // Later case clears the server view then only fetches its own runId.
      await clearMcpCallRecords(server.url);
      // Late call from the timed-out Run arrives after clear, still stamped with old runId.
      await rpc(server.url, {
        jsonrpc: "2.0",
        id: 2,
        method: "tools/call",
        params: { name: "lookup_synthetic", arguments: { recordId: "rec-synthetic-42" } },
      }, { [WEAVER_RUN_ID_HEADER]: timedOutRun });

      // Later Run's own call.
      await rpc(server.url, {
        jsonrpc: "2.0",
        id: 3,
        method: "tools/call",
        params: { name: "lookup_synthetic", arguments: { recordId: "rec-other" } },
      }, { [WEAVER_RUN_ID_HEADER]: laterRun });

      expect(await fetchMcpCallRecords(server.url, fetch, laterRun)).toEqual([
        expect.objectContaining({
          runId: laterRun,
          arguments: { recordId: "rec-other" },
        }),
      ]);
      // Timed-out Run's leftover call is not attributed to the later Run.
      expect(await fetchMcpCallRecords(server.url, fetch, laterRun)).not.toEqual(
        expect.arrayContaining([
          expect.objectContaining({ arguments: { recordId: "rec-synthetic-42" } }),
        ]),
      );
      expect(await fetchMcpCallRecords(server.url, fetch, timedOutRun)).toHaveLength(1);
    } finally {
      await server.close();
    }
  });

  it("does not let ?runId= stamp tools/call attribution", async () => {
    const server = await startTestMcpServer();
    try {
      const forged = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";
      await fetch(`${server.url}/?runId=${forged}`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({
          jsonrpc: "2.0",
          id: 1,
          method: "tools/call",
          params: { name: "lookup_synthetic", arguments: { recordId: "rec-x" } },
        }),
      });
      const all = await fetchMcpCallRecords(server.url);
      expect(all).toEqual([
        expect.objectContaining({ runId: null, arguments: { recordId: "rec-x" } }),
      ]);
      expect(await fetchMcpCallRecords(server.url, fetch, forged)).toEqual([]);
    } finally {
      await server.close();
    }
  });

  it("aborts a slow call-record read and does not treat a timeout as empty evidence", async () => {
    const fetchImpl = async (_url: string, init?: RequestInit) => new Promise<Response>((resolve, reject) => {
      const timer = setTimeout(() => resolve(new Response(JSON.stringify({ calls: [] }), {
        status: 200,
        headers: { "content-type": "application/json" },
      })), 800);
      init?.signal?.addEventListener("abort", () => {
        clearTimeout(timer);
        const aborted = new Error("aborted");
        aborted.name = "AbortError";
        reject(aborted);
      }, { once: true });
    });
    const started = Date.now();
    await expect(fetchMcpCallRecords("http://127.0.0.1:9", fetchImpl as unknown as typeof fetch, "run", 400))
      .rejects.toThrow(/exceeded remaining case budget/i);
    expect(Date.now() - started).toBeLessThan(700);
  });

  it("records runId=null when the caller presents no Run identity", async () => {
    const server = await startTestMcpServer();
    try {
      await rpc(server.url, {
        jsonrpc: "2.0",
        id: 1,
        method: "tools/call",
        params: { name: "lookup_synthetic", arguments: { recordId: "rec-x" } },
      });
      expect(await fetchMcpCallRecords(server.url)).toEqual([
        expect.objectContaining({ runId: null, arguments: { recordId: "rec-x" } }),
      ]);
    } finally {
      await server.close();
    }
  });
});

async function rpc(
  url: string,
  payload: unknown,
  extraHeaders: Record<string, string> = {},
): Promise<{ result: { tools: Array<{ name: string }> } }> {
  const response = await fetch(url, {
    method: "POST",
    headers: { "content-type": "application/json", ...extraHeaders },
    body: JSON.stringify(payload),
  });
  expect(response.ok).toBe(true);
  return response.json() as Promise<{ result: { tools: Array<{ name: string }> } }>;
}
