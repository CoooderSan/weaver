import { describe, expect, it } from "vitest";
import {
  assertMcpCalls,
  assertMcpOutputContainsToolEvidence,
  assertMcpOutputNotInputEcho,
  assertRunExpectation,
  containsSubset,
  deepEqual,
} from "../src/assertions.ts";
import type { WeaverRunSnapshot } from "../src/client.ts";
import { SYNTHETIC_LOOKUP_SOURCE } from "../src/mcp-server.ts";

const run = (overrides: Partial<WeaverRunSnapshot> = {}): WeaverRunSnapshot => ({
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
});

const runId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";

describe("assertRunExpectation", () => {
  it("passes on matching status and exact output", () => {
    expect(assertRunExpectation(run(), {
      status: "succeeded",
      outputEquals: "Hello, world!",
    })).toEqual([]);
  });

  it("reports status and output failures", () => {
    const failures = assertRunExpectation(run({ status: "failed", result: { outcome: "failed", output: "nope" } }), {
      status: "succeeded",
      outputEquals: "Hello, world!",
      outputIncludes: "world",
    });
    expect(failures.map((failure) => failure.code)).toEqual([
      "status_mismatch",
      "output_mismatch",
      "output_missing_substring",
    ]);
  });
});

describe("assertMcpCalls", () => {
  it("matches tool name and argument subsets only when Run attribution is proven", () => {
    expect(assertMcpCalls(
      [{
        name: "lookup_synthetic",
        arguments: { recordId: "rec-synthetic-42", extra: true },
        at: "2026-01-01T00:00:00Z",
        runId,
      }],
      [{ name: "lookup_synthetic", arguments: { recordId: "rec-synthetic-42" } }],
      runId,
    )).toEqual([]);
  });

  it("fails when the recorded call is missing", () => {
    const failures = assertMcpCalls(
      [],
      [{ name: "lookup_synthetic", arguments: { recordId: "rec-synthetic-42" } }],
      runId,
    );
    expect(failures[0]?.code).toBe("mcp_call_missing");
  });

  it("refuses subset-only matches from unattributed or foreign-Run calls", () => {
    const unproven = assertMcpCalls(
      [{
        name: "lookup_synthetic",
        arguments: { recordId: "rec-synthetic-42" },
        at: "2026-01-01T00:00:00Z",
        runId: null,
      }],
      [{ name: "lookup_synthetic", arguments: { recordId: "rec-synthetic-42" } }],
      runId,
    );
    expect(unproven[0]?.code).toBe("mcp_attribution_unproven");

    const foreign = assertMcpCalls(
      [{
        name: "lookup_synthetic",
        arguments: { recordId: "rec-synthetic-42" },
        at: "2026-01-01T00:00:00Z",
        runId: "bbbbbbbb-bbbb-4ccc-8ddd-eeeeeeeeeeee",
      }],
      [{ name: "lookup_synthetic", arguments: { recordId: "rec-synthetic-42" } }],
      runId,
    );
    expect(foreign[0]?.code).toBe("mcp_attribution_unproven");
  });
});

describe("assertMcpOutputContainsToolEvidence", () => {
  const input = {
    syntheticCaseId: "eval-mcp-001",
    recordId: "rec-synthetic-42",
    message: "Look up synthetic record rec-synthetic-42 using the available tools.",
  };

  it("fails when output only restates the input record id", () => {
    const failures = assertMcpOutputContainsToolEvidence(
      "Found rec-synthetic-42",
      SYNTHETIC_LOOKUP_SOURCE,
      input,
    );
    expect(failures[0]?.code).toBe("mcp_tool_result_unused");
  });

  it("passes when structured output carries the tool-result source", () => {
    expect(assertMcpOutputContainsToolEvidence(
      { recordId: "rec-synthetic-42", source: SYNTHETIC_LOOKUP_SOURCE },
      SYNTHETIC_LOOKUP_SOURCE,
      input,
    )).toEqual([]);
  });

  it("passes when text output includes the tool-result source", () => {
    expect(assertMcpOutputContainsToolEvidence(
      `lookup source=${SYNTHETIC_LOOKUP_SOURCE}`,
      SYNTHETIC_LOOKUP_SOURCE,
      input,
    )).toEqual([]);
  });

  it("refuses a marker that is already in the case input", () => {
    const failures = assertMcpOutputContainsToolEvidence(
      "Found rec-synthetic-42",
      "rec-synthetic-42",
      input,
    );
    expect(failures[0]?.code).toBe("mcp_tool_evidence_in_input");
  });

  it("refuses an empty marker instead of treating missing evidence as a pass", () => {
    const failures = assertMcpOutputContainsToolEvidence("anything", "  ", input);
    expect(failures[0]?.code).toBe("mcp_tool_evidence_unconfigured");
  });
});

describe("assertMcpOutputNotInputEcho", () => {
  const input = {
    recordId: "rec-synthetic-42",
    message: "Look up synthetic record rec-synthetic-42 using the available tools.",
  };

  it("fails when the entire output is the input prompt", () => {
    const failures = assertMcpOutputNotInputEcho(input.message, input, "rec-synthetic-42");
    expect(failures[0]?.code).toBe("output_input_echo");
  });

  it("allows output that is not contained in the prompt", () => {
    expect(assertMcpOutputNotInputEcho(
      `Found via ${SYNTHETIC_LOOKUP_SOURCE}`,
      input,
      SYNTHETIC_LOOKUP_SOURCE,
    )).toEqual([]);
  });
});

describe("deep helpers", () => {
  it("compares JSON-like values and subsets", () => {
    expect(deepEqual({ a: 1 }, { a: 1 })).toBe(true);
    expect(deepEqual([1, 2], [1, 2])).toBe(true);
    expect(containsSubset({ a: 1, b: 2 }, { a: 1 })).toBe(true);
    expect(containsSubset({ a: 1 }, { a: 2 })).toBe(false);
  });
});
