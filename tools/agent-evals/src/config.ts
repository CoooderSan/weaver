/**
 * Environment configuration for the Weaver Agent eval harness.
 *
 * Live evals select one test Deployment (by invocation key or Deployment ID) and
 * re-run a fixed synthetic suite against it. Credentials stay in the environment;
 * they are never written into case fixtures or reports.
 */

/**
 * Node `setTimeout` 把延迟存成 32 位有符号整数；超过 `2^31-1` 会立刻按约 1ms 触发。
 * 轮询间隔必须落在这个范围内，否则会变成忙等。
 */
export const MAX_NODE_TIMER_MS = 2_147_483_647;

/** `vitest.evals.config.ts` 的 `testTimeout`，用例墙钟上限 */
export const VITEST_EVAL_TEST_TIMEOUT_MS = 180_000;

/**
 * 用例结束后写报告 / hook 的余量。180s 必须同时装下：
 * create POST（含最多 30s 的 waitSeconds 与其请求/正文）、Run GET/轮询、MCP 读记录、以及本余量。
 */
export const EVAL_CLEANUP_RESERVE_MS = 15_000;

/**
 * 单个用例 create+轮询+读记录的上限。低于 Vitest 180s，给清理/报告留余量。
 * waitSeconds 不再叠在这笔预算外面，由剩余毫秒截断。
 */
export const MAX_EVAL_RUN_TIMEOUT_MS = VITEST_EVAL_TEST_TIMEOUT_MS - EVAL_CLEANUP_RESERVE_MS;

/** by-key create 的 waitSeconds 合同上限（秒） */
export const MAX_EVAL_WAIT_SECONDS = 30;

export type WeaverEvalTarget =
  | { kind: "invocation-key"; invocationKey: string }
  | { kind: "deployment-id"; deploymentId: string };

export type WeaverEvalConfig = {
  /** Control-plane origin, for example http://127.0.0.1:18080 */
  apiBaseUrl: string;
  /** Bearer token for Platform user calls */
  token: string;
  /**
   * Optional invoker credential. When set, create Run and GET that Run use the
   * external invocation entry and this header instead of the management Bearer.
   * Runtime metadata still uses `token`.
   */
  invokerCredential?: string;
  /** Selected Deployment target */
  target: WeaverEvalTarget;
  /**
   * Console origin used to build Run detail links.
   * Null when WEAVER_CONSOLE_BASE_URL is unset — never falls back to the API origin.
   */
  consoleBaseUrl: string | null;
  /**
   * 创建 Run 的 waitSeconds（0–30）。
   * 管理 by-key、invoker by-key 与 invoker by-id 都会写入查询串；0 表示创建后改走 GET 轮询
   */
  waitSeconds: number;
  /** Poll interval while waiting for a terminal Run status */
  pollIntervalMs: number;
  /** Overall timeout for one case Run */
  runTimeoutMs: number;
  /**
   * Base URL of the test MCP Server that records tool calls.
   * Required only for cases that assert MCP evidence.
   */
  mcpBaseUrl?: string;
  /** Baseline runtime pin documented for this suite */
  baselineRuntime: string;
};

function required(name: string, value: string | undefined): string {
  const trimmed = value?.trim();
  if (!trimmed) {
    throw new Error(`Missing required environment variable ${name}`);
  }
  return trimmed;
}

/**
 * 解析可选非负整数（含 0）。waitSeconds=0 表示创建后改走 GET 轮询，须保留。
 *
 * @param name - 环境变量名，用于错误信息
 * @param value - 原始字符串，可空
 * @param fallback - 未设置时的默认值
 * @returns 解析后的整数
 */
function optionalNonNegativeInt(name: string, value: string | undefined, fallback: number): number {
  if (value === undefined || value.trim() === "") return fallback;
  const parsed = Number(value);
  if (!Number.isSafeInteger(parsed) || parsed < 0) {
    throw new Error(`${name} must be a non-negative integer`);
  }
  return parsed;
}

/**
 * 解析可选正整数（≥1 且不超过 max）。
 * `Number.isSafeInteger` 仍可能大于 Node 定时器 32 位上限，必须再截到 max。
 * 未设置时用 fallback，兼容现有短超时（如 400ms）用法。
 *
 * @param name - 环境变量名，用于错误信息
 * @param value - 原始字符串，可空
 * @param fallback - 未设置时的默认值，须落在 1..max
 * @param max - 含上限；超时对齐 Vitest 预算，轮询间隔对齐 Node 定时器
 * @returns 解析后的正整数
 */
function optionalPositiveInt(
  name: string,
  value: string | undefined,
  fallback: number,
  max: number,
): number {
  if (value === undefined || value.trim() === "") return fallback;
  const parsed = Number(value);
  if (!Number.isSafeInteger(parsed) || parsed < 1 || parsed > max) {
    throw new Error(`${name} must be a positive integer between 1 and ${max}`);
  }
  return parsed;
}

/**
 * Loads eval configuration from process environment.
 *
 * @param env - Environment map; defaults to process.env
 * @returns Parsed configuration ready for the Run API harness
 */
export function loadEvalConfig(env: NodeJS.ProcessEnv = process.env): WeaverEvalConfig {
  const apiBaseUrl = required("WEAVER_API_BASE_URL", env.WEAVER_API_BASE_URL).replace(/\/$/, "");
  const token = required("WEAVER_TOKEN", env.WEAVER_TOKEN);
  const invokerCredential = env.WEAVER_INVOKER_CREDENTIAL?.trim() || undefined;
  const invocationKey = env.WEAVER_INVOCATION_KEY?.trim();
  const deploymentId = env.WEAVER_DEPLOYMENT_ID?.trim();
  if ((invocationKey ? 1 : 0) + (deploymentId ? 1 : 0) !== 1) {
    throw new Error("Set exactly one of WEAVER_INVOCATION_KEY or WEAVER_DEPLOYMENT_ID");
  }
  const waitSeconds = optionalNonNegativeInt("WEAVER_EVAL_WAIT_SECONDS", env.WEAVER_EVAL_WAIT_SECONDS, 30);
  if (waitSeconds > MAX_EVAL_WAIT_SECONDS) {
    throw new Error(`WEAVER_EVAL_WAIT_SECONDS must be between 0 and ${MAX_EVAL_WAIT_SECONDS}`);
  }
  // Do not fall back to apiBaseUrl; API origin is not the console.
  const consoleRaw = env.WEAVER_CONSOLE_BASE_URL?.trim();
  const consoleBaseUrl = consoleRaw ? consoleRaw.replace(/\/$/, "") : null;
  const mcpBaseUrl = env.WEAVER_EVAL_MCP_BASE_URL?.trim()?.replace(/\/$/, "") || undefined;
  return {
    apiBaseUrl,
    token,
    ...(invokerCredential ? { invokerCredential } : {}),
    target: invocationKey
      ? { kind: "invocation-key", invocationKey }
      : { kind: "deployment-id", deploymentId: deploymentId! },
    consoleBaseUrl,
    waitSeconds,
    pollIntervalMs: optionalPositiveInt(
      "WEAVER_EVAL_POLL_MS",
      env.WEAVER_EVAL_POLL_MS,
      1000,
      MAX_NODE_TIMER_MS,
    ),
    runTimeoutMs: optionalPositiveInt(
      "WEAVER_EVAL_RUN_TIMEOUT_MS",
      env.WEAVER_EVAL_RUN_TIMEOUT_MS,
      120_000,
      MAX_EVAL_RUN_TIMEOUT_MS,
    ),
    mcpBaseUrl,
    baselineRuntime: env.WEAVER_EVAL_BASELINE_RUNTIME?.trim() || "pi-durable-1.3.0",
  };
}

/**
 * Builds the console URL for an existing Run's execution details page.
 *
 * @param consoleBaseUrl - Console origin without a trailing slash, or null when unset
 * @param runId - Run UUID returned by the control plane
 * @returns Absolute link to `/runs/{runId}`, or null when console origin is unset
 */
export function runDetailsUrl(consoleBaseUrl: string | null, runId: string): string | null {
  if (!consoleBaseUrl) return null;
  return `${consoleBaseUrl.replace(/\/$/, "")}/runs/${encodeURIComponent(runId)}`;
}
