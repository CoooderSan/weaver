/**
 * Per-case regression report shapes and formatting.
 *
 * Each case records pass/fail, failure reason, Deployment Revision, Run ID,
 * the Runtime adapterVersion actually returned by the platform, and a link to
 * the existing Run execution details page.
 */

import { mkdir, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { enforceSuiteRevisionPin } from "./suite-gates.ts";

export type CaseReport = {
  caseId: string;
  description: string;
  passed: boolean;
  failureReason: string | null;
  deploymentRevisionId: string | null;
  runId: string | null;
  detailsUrl: string | null;
  /** 配置基线 pin（期望值），不是本次 Run 的已验证执行版本 */
  baselineRuntime: string;
  /**
   * 已证实的执行 adapterVersion；无法证实时为 null。
   * 不得把 live registry 当前版本当作本次 Run 的执行证据。
   */
  returnedRuntime: string | null;
  /** runtimeId from the Run snapshot */
  runtimeId: string | null;
  status: string | null;
  mcpCallCount: number;
  /**
   * false 表示该用例未执行（例如缺少 MCP recorder）。
   * 缺省或 true 表示已执行。未执行不得计入 passed。
   */
  executed?: boolean;
  /**
   * `--retry` 时先前尝试的证据明细。套件结论只看本行（最终一次）。
   * 不得把中间失败行当成额外用例，也不得编造 Run 数据。
   */
  attempts?: CaseAttemptEvidence[];
};

/** 单次尝试留下的 Run 证据；字段均可空，空表示该次尚未取得 Run */
export type CaseAttemptEvidence = {
  passed: boolean;
  failureReason: string | null;
  runId: string | null;
  deploymentRevisionId: string | null;
  detailsUrl: string | null;
  status: string | null;
};

export type SuiteReport = {
  schemaVersion: 1;
  generatedAt: string;
  baselineRuntime: string;
  cases: CaseReport[];
  passed: number;
  failed: number;
  /** 因缺少前置条件而未执行的用例数，不计入 passed */
  notExecuted: number;
};

/**
 * 从逐条 CaseReport 汇总套件报告。
 * 未执行行不计为通过；配置基线与已验证执行版本分开计数。
 *
 * @param cases - 逐条报告行
 * @param baselineRuntime - 文档化的配置基线 pin，例如 pi-durable-1.3.0
 * @returns 汇总后的套件报告
 */
export function buildSuiteReport(cases: readonly CaseReport[], baselineRuntime: string): SuiteReport {
  const gated = enforceSuiteRevisionPin(cases);
  const executedRows = gated.filter((row) => row.executed !== false);
  return {
    schemaVersion: 1,
    generatedAt: new Date().toISOString(),
    baselineRuntime,
    cases: gated,
    passed: executedRows.filter((row) => row.passed).length,
    failed: executedRows.filter((row) => !row.passed).length,
    notExecuted: gated.filter((row) => row.executed === false).length,
  };
}

/**
 * 把套件报告格式化为 CI 日志文本。
 * 明确区分配置基线与已验证执行版本；不得把 adapterVersion 写成已证明。
 * 未执行用例显示为 NOT EXECUTED 而非 PASS。
 *
 * @param report - 套件报告
 * @returns 多行人类可读摘要
 */
export function formatSuiteReport(report: SuiteReport): string {
  const lines = [
    `Weaver Agent evals (config baseline ${report.baselineRuntime}; executed adapterVersion is unproven unless a Run snapshot carries it, never a live registry read)`,
    `passed=${report.passed} failed=${report.failed} notExecuted=${report.notExecuted} total=${report.cases.length}`,
  ];
  for (const row of report.cases) {
    const verdict = row.executed === false ? "NOT EXECUTED" : row.passed ? "PASS" : "FAIL";
    const reason = row.failureReason ? ` reason=${JSON.stringify(row.failureReason)}` : "";
    lines.push(
      `- [${verdict}] ${row.caseId}`
        + ` baseline=${row.baselineRuntime}`
        + ` executed=${row.returnedRuntime ?? "unproven"}`
        + ` runId=${row.runId ?? "n/a"}`
        + ` revision=${row.deploymentRevisionId ?? "n/a"}`
        + ` runtime=${row.returnedRuntime ?? "n/a"}`
        + ` runtimeId=${row.runtimeId ?? "n/a"}`
        + ` details=${row.detailsUrl ?? "n/a"}`
        + (row.attempts && row.attempts.length > 1 ? ` attempts=${row.attempts.length}` : "")
        + reason,
    );
  }
  return lines.join("\n");
}

/**
 * Writes JSON and text reports under a directory (typically `.eval/`).
 *
 * @param directory - Output directory created when missing
 * @param report - Suite report to persist
 * @returns Paths of the written files
 */
export async function writeSuiteReport(
  directory: string,
  report: SuiteReport,
): Promise<{ jsonPath: string; textPath: string }> {
  await mkdir(directory, { recursive: true, mode: 0o700 });
  const jsonPath = join(directory, "report.json");
  const textPath = join(directory, "report.txt");
  await writeFile(jsonPath, `${JSON.stringify(report, null, 2)}\n`, { mode: 0o600 });
  await writeFile(textPath, `${formatSuiteReport(report)}\n`, { mode: 0o600 });
  return { jsonPath, textPath };
}

/**
 * 在尚未取得 Run 快照时创建失败行。不编造 Run ID。
 *
 * @param caseId - 用例 id
 * @param description - 用例描述
 * @param baselineRuntime - 配置基线 pin
 * @param reason - 失败原因
 * @returns 标记失败的 CaseReport 行
 */
export function failedCaseReport(
  caseId: string,
  description: string,
  baselineRuntime: string,
  reason: string,
): CaseReport {
  return {
    caseId,
    description,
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
  };
}

/**
 * 创建“未执行”行：缺 MCP 等前置条件时必须可见，且不得计为通过。
 *
 * @param caseId - 用例 id
 * @param description - 用例描述
 * @param baselineRuntime - 配置基线 pin
 * @param reason - 未执行原因
 * @returns executed=false 且 passed=false 的 CaseReport 行
 */
export function notExecutedCaseReport(
  caseId: string,
  description: string,
  baselineRuntime: string,
  reason: string,
): CaseReport {
  return {
    ...failedCaseReport(caseId, description, baselineRuntime, reason),
    executed: false,
  };
}

/**
 * 把未知 artifact 收窄为 CaseReport。缺少 caseId/passed 时视为无效，避免编造证据。
 *
 * @param value - harness artifact 或任意未知值
 * @returns 合法 CaseReport；无法识别时为 null
 */
export function asCaseReport(value: unknown): CaseReport | null {
  if (!value || typeof value !== "object" || Array.isArray(value)) return null;
  const row = value as { caseId?: unknown; passed?: unknown };
  if (typeof row.caseId !== "string" || typeof row.passed !== "boolean") return null;
  return value as CaseReport;
}
