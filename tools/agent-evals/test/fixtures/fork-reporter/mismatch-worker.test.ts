/**
 * Records passed=true into JSONL, then fails a Vitest expect. The reporter must
 * reconcile so report.json shows failed and the CLI exits non-zero.
 */

import { expect, it } from "vitest";
import { recordCaseReport } from "../../../src/report-store.ts";

it("early_passed_case", () => {
  const directory = process.env.WEAVER_EVAL_REPORT_DIR;
  expect(directory).toBeTruthy();
  recordCaseReport({
    caseId: "early_passed_case",
    description: "recorded passed before Vitest post-condition",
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
  }, directory);
  // Late post-condition failure: process exits non-zero while JSONL said passed.
  expect(false, "intentional post-condition failure").toBe(true);
});
