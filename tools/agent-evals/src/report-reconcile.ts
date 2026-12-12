/**
 * Keeps written suite reports aligned with the Vitest process conclusion.
 *
 * Case rows may be recorded before late post-condition expects; if Vitest then
 * fails the test, JSONL can still say passed=true. Reconciliation flips those
 * rows so report.json/report.txt match a non-zero CLI exit.
 */

import { failedCaseReport, type CaseReport } from "./report.ts";

export type VitestCaseOutcome = {
  /** Vitest test name; baseline suite uses the eval case id */
  name: string;
  state: "passed" | "failed" | "skipped" | "pending" | string;
  /** First error message when failed, if available */
  errorMessage?: string;
};

export type SuiteUnhandledError = {
  message?: string;
  name?: string;
};

/**
 * `--retry` 会为同一 caseId 追加多行。套件只保留最终一次尝试的结论与 Run 证据。
 * 先前尝试写入 attempts，不编造 Run 数据，也不把中间失败行当成额外用例。
 *
 * @param cases - JSONL 原始行，含重试产生的重复 caseId
 * @returns 每个 caseId 一行，对应最后一次尝试
 */
export function selectFinalCaseReports(cases: readonly CaseReport[]): CaseReport[] {
  const grouped = new Map<string, CaseReport[]>();
  const order: string[] = [];
  for (const row of cases) {
    const existing = grouped.get(row.caseId);
    if (!existing) {
      order.push(row.caseId);
      grouped.set(row.caseId, [row]);
    } else {
      existing.push(row);
    }
  }
  return order.map((caseId) => {
    const attempts = grouped.get(caseId)!;
    const final = attempts[attempts.length - 1]!;
    if (attempts.length === 1) return final;
    return {
      ...final,
      attempts: attempts.map((row) => ({
        passed: row.passed,
        failureReason: row.failureReason,
        runId: row.runId,
        deploymentRevisionId: row.deploymentRevisionId,
        detailsUrl: row.detailsUrl,
        status: row.status,
      })),
    };
  });
}

/**
 * suite 级未处理错误时不得写出全绿报告，无论是否已有通过用例。
 *
 * @param cases - 已折叠并对齐的用例行
 * @param unhandledErrors - Vitest onTestRunEnd 的未处理错误
 * @param baselineRuntime - 配置基线 pin
 * @returns 含 `_suite_unhandled_error` 失败行的列表；无未处理错误时原样返回
 */
export function applySuiteUnhandledErrors(
  cases: readonly CaseReport[],
  unhandledErrors: readonly SuiteUnhandledError[],
  baselineRuntime: string,
): CaseReport[] {
  if (unhandledErrors.length === 0) return [...cases];
  const detail = unhandledErrors
    .map((error) => {
      const name = error.name?.trim();
      const message = error.message?.trim() || "unhandled error";
      return name ? `${name}: ${message}` : message;
    })
    .join("; ");
  return [
    ...cases,
    failedCaseReport(
      "_suite_unhandled_error",
      "suite unhandled error",
      baselineRuntime,
      `Eval suite had unhandled error(s): ${detail}`,
    ),
  ];
}

/**
 * Marks JSONL rows failed when the matching Vitest test failed after recording.
 *
 * @param cases - Case rows collected during the suite
 * @param outcomes - Vitest test outcomes keyed by test name / case id
 * @returns Rows with passed flags reconciled to Vitest failures
 */
export function reconcileCaseReportsWithVitest(
  cases: readonly CaseReport[],
  outcomes: readonly VitestCaseOutcome[],
): CaseReport[] {
  const failedByName = new Map<string, VitestCaseOutcome>();
  for (const outcome of outcomes) {
    if (outcome.state === "failed") failedByName.set(outcome.name, outcome);
  }
  if (failedByName.size === 0) return [...cases];

  return cases.map((row) => {
    const failed = failedByName.get(row.caseId);
    if (!failed || !row.passed) return row;
    const detail = failed.errorMessage?.trim()
      || "Vitest test failed after case report recorded passed=true";
    const failureReason = row.failureReason
      ? `${row.failureReason}; ${detail}`
      : detail;
    return { ...row, passed: false, failureReason };
  });
}

/**
 * Returns true when any Vitest outcome is a failed executed test.
 *
 * @param outcomes - Vitest test outcomes
 * @returns Whether the process should exit non-zero for Vitest failures
 */
export function hasVitestFailures(outcomes: readonly VitestCaseOutcome[]): boolean {
  return outcomes.some((outcome) => outcome.state === "failed");
}

/**
 * 保证套件失败计数与进程退出一致。
 * Vitest 失败但 JSONL 仍全绿（含缺行）时，为这些测试补失败行。
 *
 * @param cases - 已对齐过的用例行
 * @param outcomes - Vitest 测试结果
 * @param baselineRuntime - 合成失败行使用的配置基线
 * @returns 反映每一条 Vitest 失败的用例列表
 */
export function ensureFailedVitestCasesRepresented(
  cases: readonly CaseReport[],
  outcomes: readonly VitestCaseOutcome[],
  baselineRuntime: string,
): CaseReport[] {
  const byId = new Map(cases.map((row) => [row.caseId, row]));
  const next = [...cases];
  for (const outcome of outcomes) {
    if (outcome.state !== "failed") continue;
    const existing = byId.get(outcome.name);
    if (existing && !existing.passed) continue;
    if (existing?.passed) {
      // Should already be flipped by reconcileCaseReportsWithVitest.
      continue;
    }
    if (!existing) {
      const reason = outcome.errorMessage?.trim()
        || "Vitest test failed without a recorded case report";
      next.push({
        caseId: outcome.name,
        description: outcome.name,
        passed: false,
        failureReason: reason,
        deploymentRevisionId: null,
        runId: null,
        detailsUrl: null,
        baselineRuntime,
        returnedRuntime: null,
        runtimeId: null,
        status: null,
        mcpCallCount: 0,
        executed: true,
      });
    }
  }
  return next;
}
