import { mkdtempSync, readFileSync, existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { spawnSync } from "node:child_process";
import { describe, expect, it } from "vitest";
import {
  beginReportBatch,
  caseReportsPath,
  listCaseReports,
  recordCaseReport,
} from "../src/report-store.ts";
import type { CaseReport } from "../src/report.ts";

const sample = (caseId: string): CaseReport => ({
  caseId,
  description: caseId,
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
});

describe("file-backed report-store", () => {
  it("appends and lists case reports for one batch", () => {
    const directory = mkdtempSync(join(tmpdir(), "weaver-eval-store-"));
    const batchId = beginReportBatch(directory, "batch-a");
    recordCaseReport(sample("greeting_exact"), directory, batchId);
    recordCaseReport(sample("greeting_repeatable"), directory, batchId);
    const rows = listCaseReports(directory, batchId);
    expect(rows.map((row) => row.caseId)).toEqual(["greeting_exact", "greeting_repeatable"]);
    expect(readFileSync(caseReportsPath(directory, batchId), "utf8").trim().split("\n")).toHaveLength(2);
  });

  it("keeps concurrent batches isolated under the same report directory", () => {
    const directory = mkdtempSync(join(tmpdir(), "weaver-eval-concurrent-"));
    const first = beginReportBatch(directory, "batch-one");
    recordCaseReport(sample("from_batch_one"), directory, first);
    const second = beginReportBatch(directory, "batch-two");
    recordCaseReport(sample("from_batch_two"), directory, second);
    // First batch file must still contain only its own row after the second begin.
    expect(listCaseReports(directory, first).map((row) => row.caseId)).toEqual(["from_batch_one"]);
    expect(listCaseReports(directory, second).map((row) => row.caseId)).toEqual(["from_batch_two"]);
    expect(existsSync(caseReportsPath(directory, first))).toBe(true);
    expect(existsSync(caseReportsPath(directory, second))).toBe(true);
  });

  it("reads rows written by a child process for the same batch id", () => {
    const directory = mkdtempSync(join(tmpdir(), "weaver-eval-fork-store-"));
    const batchId = beginReportBatch(directory, "batch-child");
    const child = spawnSync(
      process.execPath,
      [
        "--experimental-strip-types",
        "--input-type=module",
        "-e",
        `
          process.env.WEAVER_EVAL_BATCH_ID = ${JSON.stringify(batchId)};
          import { recordCaseReport } from ${JSON.stringify(new URL("../src/report-store.ts", import.meta.url).pathname)};
          recordCaseReport({
            caseId: "from_child",
            description: "child",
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
          }, ${JSON.stringify(directory)}, ${JSON.stringify(batchId)});
        `,
      ],
      { encoding: "utf8" },
    );
    expect(child.status, child.stderr).toBe(0);
    expect(listCaseReports(directory, batchId).map((row) => row.caseId)).toEqual(["from_child"]);
  });
});
