import { describe, expect, it } from "vitest";
import {
  ensureFailedVitestCasesRepresented,
  hasVitestFailures,
  reconcileCaseReportsWithVitest,
} from "../src/report-reconcile.ts";
import type { CaseReport } from "../src/report.ts";
import { emitReconciledSuiteReport } from "../src/case-reporter.ts";
import { mkdtempSync, readFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const passedRow = (caseId: string): CaseReport => ({
  caseId,
  description: caseId,
  passed: true,
  failureReason: null,
  deploymentRevisionId: "11111111-1111-4111-8111-111111111111",
  runId: "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
  detailsUrl: null,
  baselineRuntime: "pi-durable-1.3.0",
  returnedRuntime: "pi-durable-1.3.0",
  runtimeId: "33333333-3333-4333-8333-333333333333",
  status: "succeeded",
  mcpCallCount: 0,
});

describe("reconcileCaseReportsWithVitest", () => {
  it("flips JSONL passed=true when the matching Vitest test failed", () => {
    const rows = reconcileCaseReportsWithVitest(
      [passedRow("greeting_exact")],
      [{ name: "greeting_exact", state: "failed", errorMessage: "expected true to be false" }],
    );
    expect(rows[0]?.passed).toBe(false);
    expect(rows[0]?.failureReason).toContain("expected true to be false");
  });

  it("leaves already-failed rows and unrelated cases alone", () => {
    const failed: CaseReport = {
      ...passedRow("mcp_lookup_synthetic"),
      passed: false,
      failureReason: "runtime_mismatch",
    };
    const rows = reconcileCaseReportsWithVitest(
      [passedRow("greeting_exact"), failed],
      [{ name: "mcp_lookup_synthetic", state: "failed", errorMessage: "vitest" }],
    );
    expect(rows[0]?.passed).toBe(true);
    expect(rows[1]?.failureReason).toBe("runtime_mismatch");
  });
});

describe("ensureFailedVitestCasesRepresented", () => {
  it("adds a failed row when Vitest failed with no JSONL entry", () => {
    const rows = ensureFailedVitestCasesRepresented(
      [],
      [{ name: "missing_case", state: "failed", errorMessage: "boom" }],
      "pi-durable-1.3.0",
    );
    expect(rows).toHaveLength(1);
    expect(rows[0]?.caseId).toBe("missing_case");
    expect(rows[0]?.passed).toBe(false);
  });
});

describe("emitReconciledSuiteReport", () => {
  it("writes a failed report and sets exitCode when JSONL says passed but Vitest failed", () => {
    const directory = mkdtempSync(join(tmpdir(), "weaver-eval-reconcile-"));
    const previousExit = process.exitCode;
    process.exitCode = undefined;
    try {
      const report = emitReconciledSuiteReport({
        cases: [passedRow("early_passed_case")],
        outcomes: [{
          name: "early_passed_case",
          state: "failed",
          errorMessage: "intentional post-condition failure",
        }],
        baselineRuntime: "pi-durable-1.3.0",
        outputDir: directory,
        executedTests: 1,
        batchId: "batch-test",
      });
      expect(report.failed).toBe(1);
      expect(report.cases[0]?.passed).toBe(false);
      expect(process.exitCode).toBe(1);
      expect(hasVitestFailures([{ name: "early_passed_case", state: "failed" }])).toBe(true);
      const written = JSON.parse(readFileSync(join(directory, "report.json"), "utf8")) as {
        failed: number;
        cases: Array<{ passed: boolean }>;
      };
      expect(written.failed).toBe(1);
      expect(written.cases[0]?.passed).toBe(false);
      expect(readFileSync(join(directory, "report.batch-test.json"), "utf8")).toContain("early_passed_case");
    } finally {
      process.exitCode = previousExit;
    }
  });
});
