/**
 * Vitest reporter that prints and persists per-case pass/fail with Run links.
 *
 * Uses onTestRunEnd (Vitest 4). Case rows are read from a per-batch JSONL file
 * so fork workers and concurrent CLI processes do not share one collector.
 * Written reports are reconciled with Vitest outcomes so passed flags match
 * the process exit conclusion.
 */

import { mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import type { Reporter, TestModule, Vitest } from "vitest/node";
import { failedCaseReport, type CaseReport } from "./report.ts";
import {
  beginReportBatch,
  currentBatchId,
  listCaseReports,
  resolveReportDirectory,
} from "./report-store.ts";
import { buildSuiteReport, formatSuiteReport } from "./report.ts";
import {
  applySuiteUnhandledErrors,
  ensureFailedVitestCasesRepresented,
  hasVitestFailures,
  reconcileCaseReportsWithVitest,
  selectFinalCaseReports,
  type SuiteUnhandledError,
  type VitestCaseOutcome,
} from "./report-reconcile.ts";

/**
 * 从已结束的 Vitest module 收集用例名与状态。
 *
 * @param testModules - onTestRunEnd 收到的模块
 * @returns 用于对齐 JSONL passed 标志的结果
 */
export function collectVitestCaseOutcomes(
  testModules: ReadonlyArray<TestModule>,
): VitestCaseOutcome[] {
  const outcomes: VitestCaseOutcome[] = [];
  for (const mod of testModules) {
    for (const test of mod.children.allTests()) {
      const state = test.result()?.state;
      if (!state || state === "skipped" || state === "pending") continue;
      const errors = test.result()?.errors;
      const errorMessage = Array.isArray(errors) && errors.length > 0
        ? String(errors[0]?.message ?? errors[0] ?? "")
        : undefined;
      outcomes.push({
        name: test.name,
        state,
        errorMessage: errorMessage || undefined,
      });
    }
  }
  return outcomes;
}

/**
 * Counts tests that actually ran (excludes skip/todo) across finished modules.
 *
 * @param testModules - Modules handed to onTestRunEnd
 * @returns Number of executed test cases
 */
export function countExecutedTests(testModules: ReadonlyArray<TestModule>): number {
  return collectVitestCaseOutcomes(testModules).length;
}

/**
 * Builds a fail-closed suite report when workers produced no case rows.
 *
 * @param baselineRuntime - Configured baseline pin
 * @param executedTests - Number of tests that ran in this suite
 * @returns Single failed CaseReport explaining the empty collection
 */
export function emptyCollectionFailure(
  baselineRuntime: string,
  executedTests: number,
): CaseReport {
  return failedCaseReport(
    "_suite_report_collection",
    "suite report collection",
    baselineRuntime,
    `Eval suite ran ${executedTests} test(s) but collected 0 case reports; `
      + "refusing to treat an empty main-process store as success-without-report",
  );
}

/**
 * 对齐 Vitest 结论并写出套件报告；失败时设置 exitCode。
 * `--retry` 只保留最终一次尝试；suite 未处理错误即使已有通过用例也不得全绿。
 *
 * @param options.cases - 本批 JSONL 原始行
 * @param options.outcomes - 已执行测试的最终 Vitest 结果
 * @param options.baselineRuntime - 配置基线 pin
 * @param options.outputDir - report.json / report.txt 目录
 * @param options.executedTests - 已执行测试数
 * @param options.unhandledErrors - onTestRunEnd 的未处理错误
 * @param options.interrupted - 测试运行被中断
 * @param options.runFailed - Vitest 以 failed 结束但可能没有失败用例
 * @returns 已写出的套件报告
 */
export function emitReconciledSuiteReport(options: {
  cases: CaseReport[];
  outcomes: readonly VitestCaseOutcome[];
  baselineRuntime: string;
  outputDir: string;
  executedTests: number;
  batchId?: string | null;
  /** When true, always write this batch's report even with zero executed tests */
  forceWrite?: boolean;
  unhandledErrors?: readonly SuiteUnhandledError[];
  interrupted?: boolean;
  /** Vitest onTestRunEnd reason === "failed" */
  runFailed?: boolean;
}): ReturnType<typeof buildSuiteReport> {
  const unhandledErrors = [...(options.unhandledErrors ?? [])];
  if (options.interrupted && unhandledErrors.length === 0) {
    unhandledErrors.push({ name: "Error", message: "Vitest run interrupted" });
  }
  // 收集失败或套件级错误时 reason=failed，但没有任何失败用例；不得据此写出全绿报告。
  if (
    options.runFailed
    && unhandledErrors.length === 0
    && !hasVitestFailures(options.outcomes)
  ) {
    unhandledErrors.push({
      message: "Vitest run failed without a failed test case (collection or suite-level error)",
    });
  }
  // --retry 只保留每个 caseId 的最后一次尝试，作为与最终 Vitest 结论对齐的行。
  let cases = selectFinalCaseReports(options.cases);
  if (cases.length === 0 && unhandledErrors.length === 0) {
    if (options.executedTests <= 0 && !options.forceWrite) {
      return buildSuiteReport([], options.baselineRuntime);
    }
    // Empty store after real tests, or collection-phase end with forceWrite:
    // always materialize this batch's report so a prior green report.json is
    // not mistaken for the current batch.
    cases = options.executedTests > 0
      ? [emptyCollectionFailure(options.baselineRuntime, options.executedTests)]
      : [failedCaseReport(
        "_suite_report_collection",
        "suite report collection",
        options.baselineRuntime,
        "Vitest finished without executing tests (collection/filter failure); "
          + "writing this batch's report instead of reusing a prior green artifact",
      )];
  }

  cases = reconcileCaseReportsWithVitest(cases, options.outcomes);
  cases = ensureFailedVitestCasesRepresented(cases, options.outcomes, options.baselineRuntime);
  cases = applySuiteUnhandledErrors(cases, unhandledErrors, options.baselineRuntime);
  const report = buildSuiteReport(cases, options.baselineRuntime);
  const text = formatSuiteReport(report);
  // eslint-disable-next-line no-console -- reporter output for CI logs
  console.log(`\n${text}\n`);
  mkdirSync(options.outputDir, { recursive: true, mode: 0o700 });
  const jsonBody = `${JSON.stringify(report, null, 2)}\n`;
  const textBody = `${text}\n`;
  // Convenience paths for single-process local runs.
  writeFileSync(join(options.outputDir, "report.json"), jsonBody, { mode: 0o600 });
  writeFileSync(join(options.outputDir, "report.txt"), textBody, { mode: 0o600 });
  // Batch-scoped copies so concurrent CLI processes sharing a directory stay distinct.
  if (options.batchId) {
    writeFileSync(join(options.outputDir, `report.${options.batchId}.json`), jsonBody, { mode: 0o600 });
    writeFileSync(join(options.outputDir, `report.${options.batchId}.txt`), textBody, { mode: 0o600 });
  }

  // Report and process conclusion must stay aligned with the CLI exit code.
  if (report.failed > 0 || hasVitestFailures(options.outcomes)) {
    process.exitCode = 1;
  }
  return report;
}

export default class WeaverCaseReporter implements Reporter {
  private baselineRuntime = "pi-durable-1.3.0";
  private outputDir = resolveReportDirectory();
  private batchId: string | null = null;

  onInit(ctx: Vitest): void {
    this.baselineRuntime = process.env.WEAVER_EVAL_BASELINE_RUNTIME?.trim() || this.baselineRuntime;
    const configured = ctx.config.env?.WEAVER_EVAL_REPORT_DIR?.trim()
      || process.env.WEAVER_EVAL_REPORT_DIR?.trim();
    this.outputDir = resolveReportDirectory(configured);
    // New batch file per CLI process; do not truncate other concurrent batches.
    this.batchId = beginReportBatch(this.outputDir);
    // Propagate into Vitest config env so fork workers inherit the batch id.
    if (ctx.config.env) {
      ctx.config.env.WEAVER_EVAL_BATCH_ID = this.batchId;
    }
    process.env.WEAVER_EVAL_BATCH_ID = this.batchId;
  }

  /**
   * Vitest 4 测试运行结束：写出本批报告。
   * 必须消费 unhandledErrors / interrupted，避免 suite 级错误时报告全绿。
   *
   * @param testModules - 已结束的测试模块
   * @param unhandledErrors - 未处理错误；缺省空数组
   * @param reason - passed / interrupted / failed
   */
  onTestRunEnd(
    testModules: ReadonlyArray<TestModule>,
    unhandledErrors: ReadonlyArray<{ message?: string; name?: string }> = [],
    reason?: "passed" | "interrupted" | "failed",
  ): void {
    const outcomes = collectVitestCaseOutcomes(testModules);
    const batchId = this.batchId || currentBatchId() || undefined;
    const cases = listCaseReports(this.outputDir, batchId);
    // Always emit this batch's artifacts, including collection-phase failures
    // with zero executed tests, so a prior green report.json is not reused.
    emitReconciledSuiteReport({
      cases,
      outcomes,
      baselineRuntime: this.baselineRuntime,
      outputDir: this.outputDir,
      executedTests: outcomes.length,
      batchId,
      forceWrite: true,
      unhandledErrors,
      interrupted: reason === "interrupted",
      runFailed: reason === "failed",
    });
  }
}
