import { mkdtempSync, readFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { describe, expect, it } from "vitest";
import {
  buildSuiteReport,
  failedCaseReport,
  formatSuiteReport,
  writeSuiteReport,
  type CaseReport,
} from "../src/report.ts";

const sample: CaseReport = {
  caseId: "greeting_exact",
  description: "greeting",
  passed: true,
  failureReason: null,
  deploymentRevisionId: "11111111-1111-4111-8111-111111111111",
  runId: "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
  detailsUrl: "http://127.0.0.1:5173/runs/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
  baselineRuntime: "pi-durable-1.3.0",
  returnedRuntime: "pi-durable-1.3.0",
  runtimeId: "33333333-3333-4333-8333-333333333333",
  status: "succeeded",
  mcpCallCount: 0,
};

describe("suite report", () => {
  it("formats pass/fail rows with revision, run id, and details link", () => {
    const failed = failedCaseReport("mcp_lookup_synthetic", "mcp", "pi-durable-1.3.0", "boom");
    const report = buildSuiteReport([sample, failed], "pi-durable-1.3.0");
    expect(report.passed).toBe(1);
    expect(report.failed).toBe(1);
    const text = formatSuiteReport(report);
    expect(text).toContain("executed adapterVersion is unproven unless a Run snapshot carries it");
    expect(text).not.toContain("executed adapterVersion is proven per case");
    expect(text).toContain("[PASS] greeting_exact");
    expect(text).toContain("runId=aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");
    expect(text).toContain("revision=11111111-1111-4111-8111-111111111111");
    expect(text).toContain("runtime=pi-durable-1.3.0");
    expect(text).toContain("details=http://127.0.0.1:5173/runs/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");
    expect(text).toContain("[FAIL] mcp_lookup_synthetic");
    expect(text).toContain("reason=\"boom\"");
  });

  it("writes json and text artifacts", async () => {
    const directory = mkdtempSync(join(tmpdir(), "weaver-eval-report-"));
    const report = buildSuiteReport([sample], "pi-durable-1.3.0");
    const paths = await writeSuiteReport(directory, report);
    expect(JSON.parse(readFileSync(paths.jsonPath, "utf8")).cases[0].caseId).toBe("greeting_exact");
    expect(readFileSync(paths.textPath, "utf8")).toContain("passed=1 failed=0");
  });
});
