import { describe, expect, it, vi } from "vitest";
import { BASELINE_SUITE, withLiveMcpToolResultExpect } from "../src/cases.ts";
import type { WeaverEvalConfig } from "../src/config.ts";
import { CreateAndWaitTimeoutError } from "../src/client.ts";
import { createWeaverRunHarness } from "../src/harness.ts";
import { startTestMcpServer, SYNTHETIC_LOOKUP_SOURCE, WEAVER_RUN_ID_HEADER } from "../src/mcp-server.ts";
import { createRevisionPinState } from "../src/suite-gates.ts";

const greetingCase = BASELINE_SUITE.find((evalCase) => evalCase.id === "greeting_exact")!;
const repeatCase = BASELINE_SUITE.find((evalCase) => evalCase.id === "greeting_repeatable")!;
const mcpCase = withLiveMcpToolResultExpect(
  BASELINE_SUITE.find((evalCase) => evalCase.id === "mcp_lookup_synthetic")!,
);
const toolResultOutput = JSON.stringify({
  recordId: "rec-synthetic-42",
  label: "synthetic-rec-synthetic-42",
  source: SYNTHETIC_LOOKUP_SOURCE,
});

const config: WeaverEvalConfig = {
  apiBaseUrl: "http://127.0.0.1:18080",
  token: "test-token",
  target: { kind: "invocation-key", invocationKey: "hello-world" },
  consoleBaseUrl: "http://127.0.0.1:5173",
  waitSeconds: 0,
  pollIntervalMs: 1,
  runTimeoutMs: 1000,
  baselineRuntime: "pi-durable-1.3.0",
};

function runSnapshot(overrides: Record<string, unknown> = {}) {
  return {
    id: "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
    deploymentRevisionId: "11111111-1111-4111-8111-111111111111",
    agentVersionId: "22222222-2222-4222-8222-222222222222",
    runtimeId: "33333333-3333-4333-8333-333333333333",
    status: "succeeded",
    input: {},
    result: { outcome: "succeeded", output: "Hello, world!" },
    createdAt: "2026-01-01T00:00:00Z",
    updatedAt: "2026-01-01T00:00:01Z",
    ...overrides,
  };
}

describe("createWeaverRunHarness", () => {
  it("passes when revision stays pinned and the Run carries a runtimeId", async () => {
    const client = {
      getRun: vi.fn(),
      getRuntime: vi.fn(),
      getRunEvents: vi.fn(),
      createRun: vi.fn(),
      waitForTerminal: vi.fn(),
      createAndWait: vi.fn(async () => ({
        created: true,
        detailsUrl: "http://127.0.0.1:5173/runs/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
        run: runSnapshot(),
      })),
    };
    const harness = createWeaverRunHarness({ config, client });
    const first = await harness.run(greetingCase, {
      artifacts: {},
      setArtifact: () => undefined,
    });
    const second = await harness.run(repeatCase, {
      artifacts: {},
      setArtifact: () => undefined,
    });
    expect(first.output.passed).toBe(true);
    expect(second.output.passed).toBe(true);
    expect(first.output.returnedRuntime).toBeNull();
    expect(first.output.runtimeId).toBe("33333333-3333-4333-8333-333333333333");
    // Live registry adapterVersion is not consulted as proven execution evidence.
    expect(client.getRuntime).not.toHaveBeenCalled();
  });

  it("fail-closes when two cases in the same batch return different revision UUIDs", async () => {
    const revisionPin = createRevisionPinState();
    const client = {
      getRun: vi.fn(),
      getRuntime: vi.fn(),
      getRunEvents: vi.fn(),
      createRun: vi.fn(),
      waitForTerminal: vi.fn(),
      createAndWait: vi.fn()
        .mockResolvedValueOnce({
          created: true,
          detailsUrl: "http://127.0.0.1:5173/runs/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
          run: runSnapshot({
            id: "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
            deploymentRevisionId: "11111111-1111-4111-8111-111111111111",
          }),
        })
        .mockResolvedValueOnce({
          created: true,
          detailsUrl: "http://127.0.0.1:5173/runs/bbbbbbbb-bbbb-4ccc-8ddd-eeeeeeeeeeee",
          run: runSnapshot({
            id: "bbbbbbbb-bbbb-4ccc-8ddd-eeeeeeeeeeee",
            deploymentRevisionId: "22222222-2222-4222-8222-222222222222",
          }),
        }),
    };
    const harness = createWeaverRunHarness({ config, client, revisionPin });
    const first = await harness.run(greetingCase, {
      artifacts: {},
      setArtifact: () => undefined,
    });
    const second = await harness.run(repeatCase, {
      artifacts: {},
      setArtifact: () => undefined,
    });
    expect(first.output.passed).toBe(true);
    expect(second.output.passed).toBe(false);
    expect(second.output.failures.some((failure) => failure.code === "revision_drift")).toBe(true);
  });

  it("preserves Run and revision ids when createAndWait times out after create", async () => {
    const timedOut = runSnapshot({ status: "running" });
    const client = {
      getRun: vi.fn(),
      getRuntime: vi.fn(),
      getRunEvents: vi.fn(),
      createRun: vi.fn(),
      waitForTerminal: vi.fn(),
      createAndWait: vi.fn(async () => {
        throw new CreateAndWaitTimeoutError(
          timedOut,
          "http://127.0.0.1:5173/runs/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
          1000,
        );
      }),
    };
    const harness = createWeaverRunHarness({ config, client });
    const artifacts: Record<string, unknown> = {};
    await expect(harness.run(greetingCase, {
      artifacts: artifacts as never,
      setArtifact: (name, value) => {
        artifacts[name] = value;
      },
    })).rejects.toBeInstanceOf(CreateAndWaitTimeoutError);
    expect(artifacts.caseReport).toMatchObject({
      passed: false,
      runId: timedOut.id,
      deploymentRevisionId: timedOut.deploymentRevisionId,
      runtimeId: timedOut.runtimeId,
      status: "running",
    });
  });

  it("verifies MCP evidence only for calls attributed to this Run at call time", async () => {
    const mcp = await startTestMcpServer();
    try {
      const mcpConfig: WeaverEvalConfig = { ...config, mcpBaseUrl: mcp.url, target: { kind: "invocation-key", invocationKey: "eval-mcp" } };
      const thisRunId = "bbbbbbbb-bbbb-4ccc-8ddd-eeeeeeeeeeee";
      const staleRunId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
      const client = {
        getRun: vi.fn(),
        getRuntime: vi.fn(),
        getRunEvents: vi.fn(),
        createRun: vi.fn(),
        waitForTerminal: vi.fn(),
        createAndWait: vi.fn(async () => {
          // Leftover call from a previously timed-out Run (same tool shape).
          await fetch(mcp.url, {
            method: "POST",
            headers: {
              "content-type": "application/json",
              [WEAVER_RUN_ID_HEADER]: staleRunId,
            },
            body: JSON.stringify({
              jsonrpc: "2.0",
              id: 1,
              method: "tools/call",
              params: { name: "lookup_synthetic", arguments: { recordId: "rec-synthetic-42" } },
            }),
          });
          // This Run's own attributed call.
          await fetch(mcp.url, {
            method: "POST",
            headers: {
              "content-type": "application/json",
              [WEAVER_RUN_ID_HEADER]: thisRunId,
            },
            body: JSON.stringify({
              jsonrpc: "2.0",
              id: 2,
              method: "tools/call",
              params: { name: "lookup_synthetic", arguments: { recordId: "rec-synthetic-42" } },
            }),
          });
          return {
            created: true,
            detailsUrl: `http://127.0.0.1:5173/runs/${thisRunId}`,
            run: runSnapshot({
              id: thisRunId,
              input: mcpCase.input,
              result: { outcome: "succeeded", output: toolResultOutput },
            }),
          };
        }),
      };
      const harness = createWeaverRunHarness({ config: mcpConfig, client });
      const artifacts: Record<string, unknown> = {};
      const result = await harness.run(mcpCase, {
        artifacts: artifacts as never,
        setArtifact: (name, value) => {
          artifacts[name] = value;
        },
      });
      expect(result.output.passed).toBe(true);
      expect(result.output.mcpCalls).toHaveLength(1);
      expect(result.output.mcpCalls[0]?.runId).toBe(thisRunId);
      expect(artifacts.caseReport).toMatchObject({
        caseId: "mcp_lookup_synthetic",
        passed: true,
        runId: thisRunId,
      });
    } finally {
      await mcp.close();
    }
  });

  it("fail-closes MCP cases when only unattributed subset-shaped calls exist", async () => {
    const mcp = await startTestMcpServer();
    try {
      const mcpConfig: WeaverEvalConfig = { ...config, mcpBaseUrl: mcp.url };
      const thisRunId = "bbbbbbbb-bbbb-4ccc-8ddd-eeeeeeeeeeee";
      const client = {
        getRun: vi.fn(),
        getRuntime: vi.fn(),
        getRunEvents: vi.fn(),
        createRun: vi.fn(),
        waitForTerminal: vi.fn(),
        createAndWait: vi.fn(async () => {
          // Call without X-Weaver-Run-Id: shape matches but attribution is unproven.
          await fetch(mcp.url, {
            method: "POST",
            headers: { "content-type": "application/json" },
            body: JSON.stringify({
              jsonrpc: "2.0",
              id: 2,
              method: "tools/call",
              params: { name: "lookup_synthetic", arguments: { recordId: "rec-synthetic-42" } },
            }),
          });
          return {
            created: true,
            detailsUrl: `http://127.0.0.1:5173/runs/${thisRunId}`,
            run: runSnapshot({
              id: thisRunId,
              input: mcpCase.input,
              result: { outcome: "succeeded", output: toolResultOutput },
            }),
          };
        }),
      };
      const harness = createWeaverRunHarness({ config: mcpConfig, client });
      const result = await harness.run(mcpCase, {
        artifacts: {},
        setArtifact: () => undefined,
      });
      expect(result.output.passed).toBe(false);
      expect(result.output.failures.some((failure) =>
        failure.code === "mcp_call_missing" || failure.code === "mcp_attribution_unproven"
      )).toBe(true);
    } finally {
      await mcp.close();
    }
  });

  it("fails MCP cases that only restate the input record id", async () => {
    const mcp = await startTestMcpServer();
    try {
      const mcpConfig: WeaverEvalConfig = { ...config, mcpBaseUrl: mcp.url };
      const thisRunId = "bbbbbbbb-bbbb-4ccc-8ddd-eeeeeeeeeeee";
      const client = {
        getRun: vi.fn(),
        getRuntime: vi.fn(),
        getRunEvents: vi.fn(),
        createRun: vi.fn(),
        waitForTerminal: vi.fn(),
        createAndWait: vi.fn(async () => {
          await fetch(mcp.url, {
            method: "POST",
            headers: {
              "content-type": "application/json",
              [WEAVER_RUN_ID_HEADER]: thisRunId,
            },
            body: JSON.stringify({
              jsonrpc: "2.0",
              id: 1,
              method: "tools/call",
              params: { name: "lookup_synthetic", arguments: { recordId: "rec-synthetic-42" } },
            }),
          });
          return {
            created: true,
            detailsUrl: `http://127.0.0.1:5173/runs/${thisRunId}`,
            run: runSnapshot({
              id: thisRunId,
              input: mcpCase.input,
              result: { outcome: "succeeded", output: "Found rec-synthetic-42" },
            }),
          };
        }),
      };
      const harness = createWeaverRunHarness({ config: mcpConfig, client });
      const result = await harness.run(mcpCase, {
        artifacts: {},
        setArtifact: () => undefined,
      });
      expect(result.output.passed).toBe(false);
      expect(result.output.failures.some((failure) => failure.code === "mcp_tool_result_unused")).toBe(true);
    } finally {
      await mcp.close();
    }
  });

  it("does not accept MCP calls whose only Run id arrived as ?runId=", async () => {
    const mcp = await startTestMcpServer();
    try {
      const mcpConfig: WeaverEvalConfig = { ...config, mcpBaseUrl: mcp.url };
      const thisRunId = "bbbbbbbb-bbbb-4ccc-8ddd-eeeeeeeeeeee";
      const client = {
        getRun: vi.fn(),
        getRuntime: vi.fn(),
        getRunEvents: vi.fn(),
        createRun: vi.fn(),
        waitForTerminal: vi.fn(),
        createAndWait: vi.fn(async () => {
          await fetch(`${mcp.url}/?runId=${thisRunId}`, {
            method: "POST",
            headers: { "content-type": "application/json" },
            body: JSON.stringify({
              jsonrpc: "2.0",
              id: 1,
              method: "tools/call",
              params: { name: "lookup_synthetic", arguments: { recordId: "rec-synthetic-42" } },
            }),
          });
          return {
            created: true,
            detailsUrl: `http://127.0.0.1:5173/runs/${thisRunId}`,
            run: runSnapshot({
              id: thisRunId,
              input: mcpCase.input,
              result: { outcome: "succeeded", output: toolResultOutput },
            }),
          };
        }),
      };
      const harness = createWeaverRunHarness({ config: mcpConfig, client });
      const result = await harness.run(mcpCase, {
        artifacts: {},
        setArtifact: () => undefined,
      });
      expect(result.output.passed).toBe(false);
      expect(result.output.failures.some((failure) =>
        failure.code === "mcp_call_missing" || failure.code === "mcp_attribution_unproven"
      )).toBe(true);
    } finally {
      await mcp.close();
    }
  });
});
