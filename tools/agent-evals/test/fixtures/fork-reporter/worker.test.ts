/**
 * Fixture suite that records one CaseReport from a Vitest fork worker so the
 * parent case-reporter can prove cross-process report collection.
 */

import { expect, it } from "vitest";
import { recordCaseReport } from "../../../src/report-store.ts";

it("records a case report from the fork worker", () => {
  const directory = process.env.WEAVER_EVAL_REPORT_DIR;
  expect(directory).toBeTruthy();
  recordCaseReport({
    caseId: "fork_worker_case",
    description: "fork worker case",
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
  expect(true).toBe(true);
});
