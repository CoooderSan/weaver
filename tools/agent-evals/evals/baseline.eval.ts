/**
 * Live baseline suite against a selected Weaver test Deployment.
 *
 * Requires:
 *   WEAVER_API_BASE_URL, WEAVER_TOKEN, and exactly one of
 *   WEAVER_INVOCATION_KEY / WEAVER_DEPLOYMENT_ID
 *
 * Optional:
 *   WEAVER_CONSOLE_BASE_URL, WEAVER_EVAL_MCP_BASE_URL,
 *   WEAVER_EVAL_BASELINE_RUNTIME (default pi-durable-1.3.0),
 *   WEAVER_INVOKER_CREDENTIAL (invoker-only create/get Run; token still for getRuntime)
 */

import { beforeAll, expect } from "vitest";
import { describeEval } from "vitest-evals";
import { listNotExecutedMcpCases, selectBaselineCases } from "../src/cases.ts";
import { loadEvalConfig } from "../src/config.ts";
import {
  createWeaverRunHarness,
  recoverCaseReportFromEvalError,
  type EvalCaseResult,
} from "../src/harness.ts";
import { currentBatchId, recordCaseReport } from "../src/report-store.ts";
import { asCaseReport, failedCaseReport, notExecutedCaseReport, type CaseReport } from "../src/report.ts";
import { createRevisionPinState } from "../src/suite-gates.ts";

const config = loadEvalConfig();
const revisionPin = createRevisionPinState();
const harness = createWeaverRunHarness({ config, revisionPin });
const cases = selectBaselineCases({ includeMcp: Boolean(config.mcpBaseUrl) });

beforeAll(() => {
  // 缺 MCP 的用例必须出现在报告里且不得计为通过；不在 worker 之间重复注册 Vitest 用例。
  if (!currentBatchId()) return;
  for (const evalCase of listNotExecutedMcpCases({ includeMcp: Boolean(config.mcpBaseUrl) })) {
    recordCaseReport(notExecutedCaseReport(
      evalCase.id,
      evalCase.description,
      config.baselineRuntime,
      "WEAVER_EVAL_MCP_BASE_URL is unset; MCP case was not executed",
    ));
  }
});

/**
 * 在 artifact 缺失时从 harness 输出补一份 CaseReport。
 *
 * @param evalCaseId - 用例 id
 * @param description - 用例描述
 * @param output - 可用时的 EvalCaseResult；缺失则记失败且不编造 Run ID
 * @returns CaseReport 行
 */
function caseReportFromOutput(
  evalCaseId: string,
  description: string,
  output: EvalCaseResult | undefined,
): CaseReport {
  if (!output) {
    return failedCaseReport(
      evalCaseId,
      description,
      config.baselineRuntime,
      "Harness did not return EvalCaseResult",
    );
  }
  return {
    caseId: evalCaseId,
    description,
    passed: output.passed,
    failureReason: output.passed
      ? null
      : output.failures.map((failure) => failure.reason).join("; "),
    deploymentRevisionId: output.deploymentRevisionId ?? null,
    runId: output.runId ?? null,
    detailsUrl: output.detailsUrl ?? null,
    baselineRuntime: config.baselineRuntime,
    returnedRuntime: output.returnedRuntime ?? null,
    runtimeId: output.runtimeId ?? null,
    status: output.status ?? null,
    mcpCallCount: output.mcpCalls?.length ?? 0,
    executed: true,
  };
}

describeEval("Weaver Agent baseline suite", { harness }, (it) => {
  for (const evalCase of cases) {
    it(evalCase.id, async ({ run }) => {
      // Record only after post-condition expects (or in finally on failure) so
      // JSONL passed flags cannot claim success when Vitest later exits non-zero.
      let pending: CaseReport | null = null;
      try {
        const result = await run(evalCase);
        const output = result.output as EvalCaseResult;
        pending = asCaseReport(result.artifacts?.caseReport)
          ?? caseReportFromOutput(evalCase.id, evalCase.description, output);

        expect(result.errors, `harness errors for ${evalCase.id}`).toEqual([]);
        expect(output.passed, output.failures.map((failure) => failure.reason).join("; ")).toBe(true);
        // Accept any RFC UUID version nibble (including v7), not only 1–5.
        expect(output.runId).toMatch(
          /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i,
        );
        expect(output.deploymentRevisionId).toMatch(
          /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i,
        );
        if (config.consoleBaseUrl) {
          expect(output.detailsUrl).toContain(`/runs/${output.runId}`);
        } else {
          expect(output.detailsUrl).toBeNull();
        }
      // Run-bound runtimeId is required; live registry adapterVersion is not proven evidence.
      expect(output.runtimeId).toBeTruthy();
      expect(output.returnedRuntime).toBeNull();
      expect(output.baselineRuntime).toBe(config.baselineRuntime);
      } catch (error) {
        // await run() 抛错时优先从 vitest-evals 错误上恢复已取得的 caseReport。
        if (!pending) {
          pending = recoverCaseReportFromEvalError(error);
        }
        if (pending?.passed) {
          const detail = error instanceof Error ? error.message : "Vitest post-condition failed";
          pending = {
            ...pending,
            passed: false,
            failureReason: pending.failureReason
              ? `${pending.failureReason}; ${detail}`
              : detail,
          };
        } else if (!pending) {
          // 无已知 Run：不编造 ID，只记录失败原因。
          pending = failedCaseReport(
            evalCase.id,
            evalCase.description,
            config.baselineRuntime,
            error instanceof Error ? error.message : "case failed before a report was built",
          );
        }
        throw error;
      } finally {
        if (pending) recordCaseReport(pending);
      }
    });
  }
});
