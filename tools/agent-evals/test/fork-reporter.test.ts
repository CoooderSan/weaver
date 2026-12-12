import { mkdtempSync, readFileSync, existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { spawnSync } from "node:child_process";
import { describe, expect, it } from "vitest";
import { emptyCollectionFailure } from "../src/case-reporter.ts";

const fixtureDir = join(dirname(fileURLToPath(import.meta.url)), "fixtures/fork-reporter");
const vitestBin = join(dirname(fileURLToPath(import.meta.url)), "../node_modules/vitest/vitest.mjs");

/**
 * Runs the fork-reporter fixture suite under Vitest pool:forks.
 *
 * @param reportDir - Isolated WEAVER_EVAL_REPORT_DIR for this invocation
 * @param include - Vitest include glob relative to the fixture directory
 * @returns Child process status and combined output
 */
function runForkFixture(reportDir: string, include: string): { status: number | null; output: string } {
  const result = spawnSync(
    process.execPath,
    [vitestBin, "run", "--config", "vitest.fork-reporter.config.ts"],
    {
      cwd: fixtureDir,
      encoding: "utf8",
      env: {
        ...process.env,
        WEAVER_EVAL_REPORT_DIR: reportDir,
        WEAVER_EVAL_FORK_INCLUDE: include,
        // Clear any ambient batch id so the reporter begins a fresh batch.
        WEAVER_EVAL_BATCH_ID: "",
      },
    },
  );
  return {
    status: result.status,
    output: `${result.stdout ?? ""}\n${result.stderr ?? ""}`,
  };
}

describe("fork pool + case-reporter", () => {
  it("writes report.json/report.txt from case rows recorded in a fork worker", () => {
    const reportDir = mkdtempSync(join(tmpdir(), "weaver-eval-fork-report-"));
    const result = runForkFixture(reportDir, "worker.test.ts");
    expect(result.status, result.output).toBe(0);
    const jsonPath = join(reportDir, "report.json");
    const textPath = join(reportDir, "report.txt");
    expect(existsSync(jsonPath)).toBe(true);
    expect(existsSync(textPath)).toBe(true);
    const report = JSON.parse(readFileSync(jsonPath, "utf8")) as {
      cases: Array<{ caseId: string; passed: boolean }>;
      passed: number;
    };
    expect(report.cases.map((row) => row.caseId)).toEqual(["fork_worker_case"]);
    expect(report.passed).toBe(1);
    expect(readFileSync(textPath, "utf8")).toContain("[PASS] fork_worker_case");
  });

  it("fail-closes when tests ran but the main-process store stays empty", () => {
    const reportDir = mkdtempSync(join(tmpdir(), "weaver-eval-empty-report-"));
    const result = runForkFixture(reportDir, "empty-worker.test.ts");
    expect(result.status, result.output).not.toBe(0);
    const jsonPath = join(reportDir, "report.json");
    expect(existsSync(jsonPath)).toBe(true);
    const report = JSON.parse(readFileSync(jsonPath, "utf8")) as {
      cases: Array<{ caseId: string; passed: boolean; failureReason: string | null }>;
      failed: number;
    };
    expect(report.failed).toBe(1);
    expect(report.cases[0]?.caseId).toBe("_suite_report_collection");
    expect(report.cases[0]?.passed).toBe(false);
    expect(report.cases[0]?.failureReason).toMatch(/collected 0 case reports/i);
  });

  it("reconciles JSONL passed=true with a later Vitest failure into a failed report and non-zero exit", () => {
    const reportDir = mkdtempSync(join(tmpdir(), "weaver-eval-mismatch-report-"));
    const result = runForkFixture(reportDir, "mismatch-worker.test.ts");
    expect(result.status, result.output).not.toBe(0);
    const report = JSON.parse(readFileSync(join(reportDir, "report.json"), "utf8")) as {
      cases: Array<{ caseId: string; passed: boolean; failureReason: string | null }>;
      failed: number;
      passed: number;
    };
    expect(report.passed).toBe(0);
    expect(report.failed).toBe(1);
    expect(report.cases[0]?.caseId).toBe("early_passed_case");
    expect(report.cases[0]?.passed).toBe(false);
    expect(report.cases[0]?.failureReason).toMatch(/post-condition|false|true/i);
  });

  it("builds a deterministic empty-collection failure row", () => {
    const row = emptyCollectionFailure("pi-durable-1.3.0", 3);
    expect(row.passed).toBe(false);
    expect(row.caseId).toBe("_suite_report_collection");
    expect(row.failureReason).toContain("3 test");
  });
});
