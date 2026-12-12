import { describe, expect, it } from "vitest";
import { assertMcpCalls, assertRunExpectation, containsSubset, deepEqual } from "../src/assertions.ts";
import type { WeaverRunSnapshot } from "../src/client.ts";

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

describe("deep helpers", () => {
  it("compares JSON-like values and subsets", () => {
    expect(deepEqual({ a: 1 }, { a: 1 })).toBe(true);
    expect(deepEqual([1, 2], [1, 2])).toBe(true);
    expect(containsSubset({ a: 1, b: 2 }, { a: 1 })).toBe(true);
    expect(containsSubset({ a: 1 }, { a: 2 })).toBe(false);
  });
});
