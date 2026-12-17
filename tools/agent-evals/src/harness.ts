/**
 * vitest-evals custom harness that executes one synthetic case through the
 * Weaver Run API and attaches Deployment Revision / Run detail evidence.
 */

import { createHarness, getHarnessRunFromError, type Harness, toJsonValue } from "vitest-evals/harness";
import type { JsonValue } from "@vitest-evals/core";
import {
  assertMcpCalls,
  assertMcpOutputContainsToolEvidence,
  assertMcpOutputNotInputEcho,
  assertRunExpectation,
  type AssertionFailure,
} from "./assertions.ts";
import type { EvalCase } from "./cases.ts";
import {
  fetchMcpCallRecords,
  SYNTHETIC_LOOKUP_SOURCE,
  type McpCallRecord,
} from "./mcp-server.ts";
import {
  CreateAndWaitKnownRunError,
  createWeaverApiClient,
  type CreateAndWaitResult,
  type WeaverApiClient,
  type WeaverRunSnapshot,
} from "./client.ts";
import type { WeaverEvalConfig } from "./config.ts";
import { asCaseReport, failedCaseReport, type CaseReport } from "./report.ts";
import {
  assertRunBoundRuntimePresent,
  createRevisionPinState,
  pinOrCheckRevision,
  type RevisionPinState,
} from "./suite-gates.ts";

export type EvalCaseResult = {
  caseId: string;
  description: string;
  status: string;
  output: JsonValue | null;
  runId: string;
  deploymentRevisionId: string;
  detailsUrl: string | null;
  baselineRuntime: string;
  /**
   * Proven execution adapterVersion when available.
   * Always null today: Platform Run projections do not snapshot adapterVersion,
   * and live registry reads are not treated as proven execution evidence.
   */
  returnedRuntime: string | null;
  runtimeId: string | null;
  mcpCalls: McpCallRecord[];
  failures: AssertionFailure[];
  passed: boolean;
};

export type WeaverEvalHarnessDeps = {
  config: WeaverEvalConfig;
  client?: WeaverApiClient;
  fetchImpl?: typeof fetch;
  /**
   * Shared revision pin for every case in the suite/batch. When omitted a fresh
   * pin state is created for this harness instance (reuse one harness per suite).
   */
  revisionPin?: RevisionPinState;
};

/**
 * 从 `await run()` 抛出的错误上恢复 harness 已写入的 caseReport。
 *
 * vitest-evals 把 artifacts 挂在 error.vitestEvalsRun 上。失败仍判失败；
 * 没有已知 Run 时返回 null，调用方不得编造 ID。
 *
 * @param error - describeEval 入口 `await run()` 抛出的错误，可空未知类型
 * @returns 已恢复且标记失败的 CaseReport；无 artifacts 时为 null
 */
export function recoverCaseReportFromEvalError(error: unknown): CaseReport | null {
  const harnessRun = getHarnessRunFromError(error);
  const report = asCaseReport(harnessRun?.artifacts?.caseReport);
  if (!report) return null;
  // 抛错路径不得把已取得的证据改写成通过。
  if (!report.passed) return report;
  const detail = error instanceof Error ? error.message : "eval case failed after report was built";
  return {
    ...report,
    passed: false,
    executed: report.executed !== false,
    failureReason: report.failureReason ? `${report.failureReason}; ${detail}` : detail,
  };
}

/**
 * 构建失败 CaseReport，同时保留失败前已取得的 Run / revision。
 * 没有已知 Run 时不编造 ID。
 *
 * @param caseId - 用例 id
 * @param description - 用例描述
 * @param baselineRuntime - 配置基线 pin，不是本次执行版本
 * @param reason - 失败原因
 * @param partial - 失败前已取得的 Run 字段；缺省表示尚无已知 Run
 * @returns 标记失败的 CaseReport 行
 */
export function failedCaseReportPreservingRun(
  caseId: string,
  description: string,
  baselineRuntime: string,
  reason: string,
  partial?: {
    run?: WeaverRunSnapshot | null;
    detailsUrl?: string | null;
    mcpCallCount?: number;
  },
): CaseReport {
  const base = failedCaseReport(caseId, description, baselineRuntime, reason);
  const run = partial?.run;
  if (!run) {
    return {
      ...base,
      detailsUrl: partial?.detailsUrl ?? null,
      mcpCallCount: partial?.mcpCallCount ?? 0,
      executed: true,
    };
  }
  return {
    ...base,
    deploymentRevisionId: run.deploymentRevisionId ?? null,
    runId: run.id ?? null,
    detailsUrl: partial?.detailsUrl ?? null,
    runtimeId: run.runtimeId ?? null,
    status: run.status ?? null,
    mcpCallCount: partial?.mcpCallCount ?? 0,
    executed: true,
  };
}

/**
 * 创建 vitest-evals harness，把 EvalCase 提交到 Weaver Deployment。
 * create/轮询/读 MCP 记录共用用例剩余预算；读失败或超时保留已知 Run，缺记录不得通过。
 * 失败路径统一把已取得的 caseReport 写入 artifact，供 eval 入口从错误上恢复。
 *
 * @param deps - 配置及可选注入的 client/fetch/pins，测试可替换
 * @returns output 为带通过/失败证据的 EvalCaseResult 的 harness
 */
export function createWeaverRunHarness(
  deps: WeaverEvalHarnessDeps,
): Harness<EvalCase, EvalCaseResult> {
  const fetchImpl = deps.fetchImpl ?? fetch;
  const client = deps.client ?? createWeaverApiClient(deps.config, fetchImpl);
  const revisionPin = deps.revisionPin ?? createRevisionPinState();

  return createHarness<EvalCase, EvalCaseResult>({
    name: "weaver-run-api",
    run: async ({ input, setArtifact }) => {
      const evalCase = input;
      setArtifact("caseId", evalCase.id);
      setArtifact("baselineRuntime", deps.config.baselineRuntime);

      if (evalCase.requiresMcp && !deps.config.mcpBaseUrl) {
        throw new Error(`Case ${evalCase.id} requires WEAVER_EVAL_MCP_BASE_URL`);
      }
      // 不在共享 recorder 上做无 runId 的全量清空：多批次并发时会抹掉彼此证据。
      // 归属只按本次 Run ID 精确过滤；外 Run 与无归属记录不得计为通过。

      const caseDeadline = Date.now() + deps.config.runTimeoutMs;
      let waited: CreateAndWaitResult;
      try {
        waited = await client.createAndWait(evalCase.input);
      } catch (error) {
        // 创建成功后的超时/轮询失败走同一条证据路径：保留已知 Run，不编造 ID。
        if (error instanceof CreateAndWaitKnownRunError) {
          const report = failedCaseReportPreservingRun(
            evalCase.id,
            evalCase.description,
            deps.config.baselineRuntime,
            error.message,
            { run: error.run, detailsUrl: error.detailsUrl },
          );
          setArtifact("caseReport", report);
          throw error;
        }
        const reason = error instanceof Error ? error.message : "createAndWait failed";
        setArtifact("caseReport", failedCaseReport(
          evalCase.id,
          evalCase.description,
          deps.config.baselineRuntime,
          reason,
        ));
        throw error;
      }

      let mcpCalls: McpCallRecord[] = [];
      if (evalCase.expect.mcpCalls && deps.config.mcpBaseUrl) {
        try {
          // 只把 tools/call 当时归到本 Run 的记录当作证据。
          mcpCalls = await fetchMcpCallRecords(
            deps.config.mcpBaseUrl,
            fetchImpl,
            waited.run.id,
            Math.max(0, caseDeadline - Date.now()),
          );
        } catch (error) {
          // MCP 读取失败时 Run 已创建，必须保留 Run ID / Revision / 详情链接。
          const reason = error instanceof Error ? error.message : "failed to read MCP call records";
          setArtifact("caseReport", failedCaseReportPreservingRun(
            evalCase.id,
            evalCase.description,
            deps.config.baselineRuntime,
            reason,
            { run: waited.run, detailsUrl: waited.detailsUrl },
          ));
          throw error;
        }
      }

      // Do not GET /runtimes after terminal as "proven execution adapterVersion".
      const returnedRuntime: string | null = null;
      const runtimeFailures = assertRunBoundRuntimePresent(
        deps.config.baselineRuntime,
        waited.run.runtimeId,
      );

      const failures = [
        ...assertRunExpectation(waited.run, evalCase.expect),
        ...(evalCase.expect.mcpCalls
          ? [
            ...assertMcpOutputNotInputEcho(
              waited.run.result?.output,
              evalCase.input,
              evalCase.expect.outputIncludes,
            ),
            // MCP 用例必须带工具结果标识；缺字段不得静默跳过，否则只复述 recordId 会算通过
            ...assertMcpOutputContainsToolEvidence(
              waited.run.result?.output,
              evalCase.expect.outputIncludesToolEvidence ?? SYNTHETIC_LOOKUP_SOURCE,
              evalCase.input,
            ),
            ...assertMcpCalls(mcpCalls, evalCase.expect.mcpCalls, waited.run.id),
          ]
          : []),
        ...pinOrCheckRevision(revisionPin, waited.run.deploymentRevisionId),
        ...runtimeFailures,
      ];

      const result: EvalCaseResult = {
        caseId: evalCase.id,
        description: evalCase.description,
        status: waited.run.status,
        output: (toJsonValue(waited.run.result?.output) ?? null) as JsonValue | null,
        runId: waited.run.id,
        deploymentRevisionId: waited.run.deploymentRevisionId,
        detailsUrl: waited.detailsUrl,
        baselineRuntime: deps.config.baselineRuntime,
        returnedRuntime,
        runtimeId: waited.run.runtimeId ?? null,
        mcpCalls,
        failures,
        passed: failures.length === 0,
      };

      const caseReport: CaseReport = {
        caseId: result.caseId,
        description: result.description,
        passed: result.passed,
        failureReason: result.passed
          ? null
          : result.failures.map((failure) => failure.reason).join("; "),
        deploymentRevisionId: result.deploymentRevisionId,
        runId: result.runId,
        detailsUrl: result.detailsUrl,
        baselineRuntime: result.baselineRuntime,
        returnedRuntime: result.returnedRuntime,
        runtimeId: result.runtimeId,
        status: result.status,
        mcpCallCount: result.mcpCalls.length,
        executed: true,
      };
      setArtifact("caseReport", caseReport);
      setArtifact("runId", result.runId);
      setArtifact("deploymentRevisionId", result.deploymentRevisionId);
      if (result.detailsUrl) setArtifact("detailsUrl", result.detailsUrl);

      return {
        output: result,
        events: [
          { type: "message", role: "user", content: JSON.stringify(evalCase.input) },
          {
            type: "message",
            role: "assistant",
            content: typeof result.output === "string"
              ? result.output
              : JSON.stringify(result.output),
          },
          ...result.mcpCalls.map((call, index) => ({
            type: "tool_call" as const,
            id: `mcp-${index}`,
            name: call.name,
            arguments: call.arguments,
          })),
        ],
        usage: {
          provider: "weaver",
          model: result.returnedRuntime ?? deps.config.baselineRuntime,
          toolCalls: result.mcpCalls.length,
        },
        metadata: {
          runId: result.runId,
          deploymentRevisionId: result.deploymentRevisionId,
          detailsUrl: result.detailsUrl,
          returnedRuntime: result.returnedRuntime,
          runtimeId: result.runtimeId,
          passed: result.passed,
        },
      };
    },
  });
}
