/**
 * Fixed synthetic case suite for Agent regression evals.
 *
 * The suite is the regression baseline against Pi Durable 1.3.0. Inputs are
 * synthetic only: no real business identifiers, credentials, or intranet hosts.
 */

import { SYNTHETIC_LOOKUP_SOURCE } from "./mcp-server.ts";

export type ExpectedMcpCall = {
  /** Exact tool name the runtime must invoke */
  name: string;
  /** Subset of arguments that must match (deep equality on provided keys) */
  arguments: { [key: string]: string | number | boolean | null };
};

export type EvalCaseExpectation = {
  /** Required terminal Run status */
  status: "succeeded" | "failed" | "cancelled";
  /** Exact output equality when set */
  outputEquals?: unknown;
  /** Substring that must appear in string output */
  outputIncludes?: string;
  /**
   * 必须来自合成工具结果、且不得出现在输入中的稳定标识（如 lookup 的 source）。
   * live 评测由 selectBaselineCases 填入；单元测试夹具不设此字段。
   */
  outputIncludesToolEvidence?: string;
  /** Required MCP tool calls verified against the test MCP Server records */
  mcpCalls?: ExpectedMcpCall[];
};

export type EvalCase = {
  /** Stable case id used in reports */
  id: string;
  /** One-line description for humans */
  description: string;
  /** Synthetic Run input payload */
  input: Record<string, unknown>;
  /** Deterministic expectations */
  expect: EvalCaseExpectation;
  /**
   * When true, the case is skipped unless WEAVER_EVAL_MCP_BASE_URL is configured.
   * Tool evidence comes from the test MCP Server, not from model text alone.
   */
  requiresMcp?: boolean;
};

/**
 * Baseline suite pinned for Pi Durable 1.3.0 Deployments.
 *
 * greeting_exact matches the Hello World quick-start agent. The MCP case expects
 * a test Deployment whose agent calls `lookup_synthetic` for the given record id.
 *
 * MCP 用例的输出断言钉在 lookup 的 `source`（不在输入中），而不是输入里的 recordId。
 * `cases/baseline.suite.json` 由本字面量经 `selectBaselineCases({ includeMcp: true })`
 * 生成，禁止手改另一份以免漂移。
 */
export const BASELINE_SUITE: readonly EvalCase[] = [
  {
    id: "greeting_exact",
    description: "Empty synthetic input yields the baseline greeting with succeeded status",
    input: {},
    expect: {
      status: "succeeded",
      outputEquals: "Hello, world!",
    },
  },
  {
    id: "greeting_repeatable",
    description: "Repeating the same empty input stays deterministic across suite runs",
    input: {},
    expect: {
      status: "succeeded",
      outputEquals: "Hello, world!",
    },
  },
  {
    id: "mcp_lookup_synthetic",
    description: "Agent looks up a synthetic record through the test MCP Server",
    input: {
      syntheticCaseId: "eval-mcp-001",
      recordId: "rec-synthetic-42",
      // 提示只给 recordId，不泄露 lookup 返回的 source / label，避免答案写在输入里。
      message: "Look up synthetic record rec-synthetic-42 using the available tools.",
    },
    requiresMcp: true,
    expect: {
      status: "succeeded",
      outputIncludes: SYNTHETIC_LOOKUP_SOURCE,
      outputIncludesToolEvidence: SYNTHETIC_LOOKUP_SOURCE,
      mcpCalls: [
        {
          name: "lookup_synthetic",
          arguments: { recordId: "rec-synthetic-42" },
        },
      ],
    },
  },
];

/**
 * 把 MCP 用例的输出断言钉在 lookup 结果里的稳定 source。
 * 该标识不在输入中；输入里的 recordId 或自然语言重述不能单独算通过。
 * 对已带 live 字段的字面量是幂等覆盖。
 *
 * @param evalCase - 基线用例，可空 MCP 字段
 * @returns MCP 用例为覆盖 expect 后的浅拷贝；非 MCP 原样返回
 */
export function withLiveMcpToolResultExpect(evalCase: EvalCase): EvalCase {
  if (!evalCase.requiresMcp || !evalCase.expect.mcpCalls) return evalCase;
  return {
    ...evalCase,
    expect: {
      ...evalCase.expect,
      outputIncludes: SYNTHETIC_LOOKUP_SOURCE,
      outputIncludesToolEvidence: SYNTHETIC_LOOKUP_SOURCE,
    },
  };
}

/**
 * 返回可执行的基线用例。未配置 MCP recorder 时不注册 MCP 用例，避免误跑。
 * 配置了 recorder 时，MCP 用例走 live 工具结果标识，而不是输入里已有的 recordId。
 *
 * @param options.includeMcp - MCP 用例是否可执行
 * @returns 供 describeEval 注册的用例列表
 */
export function selectBaselineCases(options: { includeMcp: boolean }): EvalCase[] {
  return BASELINE_SUITE
    .filter((evalCase) => options.includeMcp || !evalCase.requiresMcp)
    .map((evalCase) => (options.includeMcp ? withLiveMcpToolResultExpect(evalCase) : evalCase));
}

/**
 * 返回因缺少 MCP recorder 而不能执行的基线用例。
 * 这些用例必须写入报告且不得计为通过。
 *
 * @param options.includeMcp - MCP 用例是否可执行
 * @returns 应显示为未执行的 MCP 用例；已配置 recorder 时为空
 */
export function listNotExecutedMcpCases(options: { includeMcp: boolean }): EvalCase[] {
  if (options.includeMcp) return [];
  return BASELINE_SUITE.filter((evalCase) => Boolean(evalCase.requiresMcp));
}

/** 生成到 `cases/baseline.suite.json` 的稳定文档名 */
export const BASELINE_SUITE_DOCUMENT_NAME = "weaver-agent-baseline";

/**
 * 序列化 live 可执行基线套件，作为 `cases/baseline.suite.json` 的唯一生成结果。
 * JSON 不是运行时加载源；漂移由 `test/cases.test.ts` 失败关闭。
 *
 * @returns 可供 JSON.stringify 的套件文档
 */
export function baselineSuiteDocument(): {
  name: string;
  baselineRuntime: string;
  description: string;
  cases: EvalCase[];
} {
  return {
    name: BASELINE_SUITE_DOCUMENT_NAME,
    baselineRuntime: "pi-durable-1.3.0",
    description: "Generated from src/cases.ts selectBaselineCases({ includeMcp: true }). Do not edit by hand; run npm run generate:baseline-suite.",
    cases: selectBaselineCases({ includeMcp: true }),
  };
}
