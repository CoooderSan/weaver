import { describe, expect, it } from "vitest";
import {
  assertRunBoundRuntimePresent,
  createRevisionPinState,
  enforceSuiteRevisionPin,
  pinOrCheckRevision,
} from "../src/suite-gates.ts";
import { buildSuiteReport, type CaseReport } from "../src/report.ts";

describe("pinOrCheckRevision", () => {
  it("pins the first revision and accepts later matches", () => {
    const state = createRevisionPinState();
    expect(pinOrCheckRevision(state, "11111111-1111-4111-8111-111111111111")).toEqual([]);
    expect(state.pinnedRevisionId).toBe("11111111-1111-4111-8111-111111111111");
    expect(pinOrCheckRevision(state, "11111111-1111-4111-8111-111111111111")).toEqual([]);
  });

  it("fail-closes when a later case returns a different-but-valid revision UUID", () => {
    const state = createRevisionPinState();
    pinOrCheckRevision(state, "11111111-1111-4111-8111-111111111111");
    const failures = pinOrCheckRevision(state, "22222222-2222-4222-8222-222222222222");
    expect(failures).toHaveLength(1);
    expect(failures[0]?.code).toBe("revision_drift");
    expect(failures[0]?.reason).toContain("11111111-1111-4111-8111-111111111111");
    expect(failures[0]?.reason).toContain("22222222-2222-4222-8222-222222222222");
  });
});

describe("assertRunBoundRuntimePresent", () => {
  it("passes when the Run carries a runtimeId", () => {
    expect(assertRunBoundRuntimePresent(
      "pi-durable-1.3.0",
      "33333333-3333-4333-8333-333333333333",
    )).toEqual([]);
  });

  it("fail-closes when runtimeId is missing", () => {
    const failures = assertRunBoundRuntimePresent("pi-durable-1.3.0", "");
    expect(failures[0]?.code).toBe("runtime_id_missing");
  });
});

describe("enforceSuiteRevisionPin", () => {
  it("marks drifted cases failed even when each revision UUID is valid", () => {
    const rows = enforceSuiteRevisionPin([
      {
        caseId: "a",
        deploymentRevisionId: "11111111-1111-4111-8111-111111111111",
        passed: true,
        failureReason: null,
      },
      {
        caseId: "b",
        deploymentRevisionId: "22222222-2222-4222-8222-222222222222",
        passed: true,
        failureReason: null,
      },
    ]);
    expect(rows[0]?.passed).toBe(true);
    expect(rows[1]?.passed).toBe(false);
    expect(rows[1]?.failureReason).toMatch(/revision/i);
  });

  it("keeps a green suite when every case shares one revision", () => {
    const rows = enforceSuiteRevisionPin([
      {
        caseId: "a",
        deploymentRevisionId: "11111111-1111-4111-8111-111111111111",
        passed: true,
        failureReason: null,
      },
      {
        caseId: "b",
        deploymentRevisionId: "11111111-1111-4111-8111-111111111111",
        passed: true,
        failureReason: null,
      },
    ]);
    expect(rows.every((row) => row.passed)).toBe(true);
  });
});

describe("buildSuiteReport revision gate", () => {
  it("fails the suite summary when case revisions diverge", () => {
    const base = (overrides: Partial<CaseReport>): CaseReport => ({
      caseId: "greeting_exact",
      description: "greeting",
      passed: true,
      failureReason: null,
      deploymentRevisionId: "11111111-1111-4111-8111-111111111111",
      runId: "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
      detailsUrl: "http://127.0.0.1:5173/runs/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
      baselineRuntime: "pi-durable-1.3.0",
      returnedRuntime: null,
      runtimeId: "33333333-3333-4333-8333-333333333333",
      status: "succeeded",
      mcpCallCount: 0,
      ...overrides,
    });
    const report = buildSuiteReport([
      base({ caseId: "greeting_exact" }),
      base({
        caseId: "greeting_repeatable",
        deploymentRevisionId: "22222222-2222-4222-8222-222222222222",
      }),
    ], "pi-durable-1.3.0");
    expect(report.passed).toBe(1);
    expect(report.failed).toBe(1);
    expect(report.cases[1]?.failureReason).toMatch(/22222222-2222-4222-8222-222222222222/);
  });
});
