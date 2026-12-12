/**
 * Deterministic assertion helpers for Run status, output, and MCP call records.
 */

import type { EvalCaseExpectation, ExpectedMcpCall } from "./cases.ts";
import type { McpCallRecord } from "./mcp-server.ts";
import type { WeaverRunSnapshot } from "./client.ts";

export type AssertionFailure = {
  /** Machine-readable failure code */
  code: string;
  /** Human-readable reason shown in the per-case report */
  reason: string;
};

/**
 * Checks Run status and output against a case expectation.
 *
 * @param run - Terminal Run snapshot from the control plane
 * @param expectation - Case expectation
 * @returns Failure list; empty means the Run assertions passed
 */
export function assertRunExpectation(
  run: WeaverRunSnapshot,
  expectation: EvalCaseExpectation,
): AssertionFailure[] {
  const failures: AssertionFailure[] = [];
  if (run.status !== expectation.status) {
    failures.push({
      code: "status_mismatch",
      reason: `Expected status ${expectation.status}, got ${run.status}`,
    });
  }
  const output = run.result?.output;
  if (expectation.outputEquals !== undefined) {
    if (!deepEqual(output, expectation.outputEquals)) {
      failures.push({
        code: "output_mismatch",
        reason: `Expected output ${JSON.stringify(expectation.outputEquals)}, got ${JSON.stringify(output)}`,
      });
    }
  }
  if (expectation.outputIncludes !== undefined) {
    const text = typeof output === "string" ? output : JSON.stringify(output ?? null);
    if (!text.includes(expectation.outputIncludes)) {
      failures.push({
        code: "output_missing_substring",
        reason: `Expected output to include ${JSON.stringify(expectation.outputIncludes)}, got ${JSON.stringify(output)}`,
      });
    }
  }
  return failures;
}

/**
 * MCP 用例的输出不能只靠回声输入提示来满足 substring 断言。
 * 调用证据仍须按本 Run 归属，本函数不替代 assertMcpCalls。
 *
 * @param output - Run 输出
 * @param input - 用例输入；提示里已含 recordId 时不得单独算通过
 * @param outputIncludes - 期望子串；未设置则不检查回声
 * @returns 失败列表；空表示输出不是输入回声
 */
export function assertMcpOutputNotInputEcho(
  output: unknown,
  input: unknown,
  outputIncludes?: string,
): AssertionFailure[] {
  if (outputIncludes === undefined) return [];
  const outputText = typeof output === "string" ? output : JSON.stringify(output ?? null);
  const trimmed = outputText.trim();
  if (!trimmed) return [];
  const inputText = JSON.stringify(input ?? null);
  const message = input && typeof input === "object" && !Array.isArray(input)
    && typeof (input as { message?: unknown }).message === "string"
    ? (input as { message: string }).message
    : "";
  // 整段输出等于提示或整包 input 时，提示单独就能“命中”子串，不能当作工具结果。
  if (trimmed === message || trimmed === inputText) {
    return [{
      code: "output_input_echo",
      reason: "MCP case output echoed the input prompt; tool result evidence is required",
    }];
  }
  const inputHoldsNeedle = message.includes(outputIncludes) || inputText.includes(outputIncludes);
  if (inputHoldsNeedle && (message.includes(trimmed) || inputText.includes(trimmed))) {
    return [{
      code: "output_input_echo",
      reason: "MCP case output is contained in the input prompt; refusing prompt-only substring match",
    }];
  }
  return [];
}

/**
 * 从 Run 输出里取出 JSON 对象；非对象或无法解析时返回 null。
 *
 * @param output - Run 输出，可能是对象或 JSON 字符串
 * @returns 可读取 source 的对象；无法作为结构化结果时为 null
 */
function asJsonObject(output: unknown): Record<string, unknown> | null {
  if (output && typeof output === "object" && !Array.isArray(output)) {
    return output as Record<string, unknown>;
  }
  if (typeof output !== "string") return null;
  const trimmed = output.trim();
  if (!trimmed.startsWith("{")) return null;
  try {
    const parsed: unknown = JSON.parse(trimmed);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      return parsed as Record<string, unknown>;
    }
  } catch {
    // 非 JSON 文本走子串路径。
  }
  return null;
}

/**
 * 断言输出包含合成工具结果中的稳定标识，且该标识不在输入中。
 * 优先核对结构化 `source`；否则要求文本包含 marker。不替代 assertMcpCalls。
 *
 * @param output - Run 输出
 * @param marker - 工具结果标识，例如 lookup 的 source；必须非空
 * @param input - 用例输入；若已含 marker 则用例配置失败，不得通过
 * @returns 失败列表；空表示输出用了工具结果标识
 */
export function assertMcpOutputContainsToolEvidence(
  output: unknown,
  marker: string,
  input: unknown,
): AssertionFailure[] {
  const token = marker.trim();
  if (!token) {
    return [{
      code: "mcp_tool_evidence_unconfigured",
      reason: "MCP tool-result marker is empty; refusing to treat missing evidence as a pass",
    }];
  }
  const inputText = JSON.stringify(input ?? null);
  const message = input && typeof input === "object" && !Array.isArray(input)
    && typeof (input as { message?: unknown }).message === "string"
    ? (input as { message: string }).message
    : "";
  // 标识若已写在输入里，substring 无法证明答案用了工具结果。
  if (message.includes(token) || inputText.includes(token)) {
    return [{
      code: "mcp_tool_evidence_in_input",
      reason: `MCP tool-result marker ${JSON.stringify(token)} is already in the case input; `
        + "refusing prompt-hinted evidence",
    }];
  }
  const structured = asJsonObject(output);
  if (structured) {
    if (structured.source === token) return [];
    return [{
      code: "mcp_tool_result_unused",
      reason: `Expected structured tool result source ${JSON.stringify(token)}, `
        + `got ${JSON.stringify(structured.source ?? null)}`,
    }];
  }
  const outputText = typeof output === "string" ? output : JSON.stringify(output ?? null);
  if (!outputText.includes(token)) {
    return [{
      code: "mcp_tool_result_unused",
      reason: `Expected output to include tool-result marker ${JSON.stringify(token)}; `
        + "restating the input or echoing recordId is not enough",
    }];
  }
  return [];
}

/**
 * Checks expected MCP calls against records that are proven for a specific Run.
 *
 * Subset matching on tool name/arguments alone is not enough: each matching
 * record must carry runId === requiredRunId from tools/call-time attribution.
 * Unattributed or foreign-Run calls never count toward a pass.
 *
 * @param calls - Call records (typically already filtered by runId)
 * @param expected - Expected tool name/argument subsets
 * @param requiredRunId - Run id that must be proven on every accepted call
 * @returns Failure list; empty means proven MCP evidence matched
 */
export function assertMcpCalls(
  calls: readonly McpCallRecord[],
  expected: readonly ExpectedMcpCall[],
  requiredRunId: string,
): AssertionFailure[] {
  const failures: AssertionFailure[] = [];
  if (!requiredRunId) {
    return [{
      code: "mcp_run_id_missing",
      reason: "Cannot verify MCP evidence without a proven Run id",
    }];
  }
  // Only calls attributed to this Run at record time may satisfy expectations.
  const attributed = calls.filter((call) => call.runId === requiredRunId);
  const unproven = calls.filter((call) => call.runId !== requiredRunId);
  if (unproven.length > 0 && attributed.length === 0 && expected.length > 0) {
    failures.push({
      code: "mcp_attribution_unproven",
      reason: `Expected MCP calls attributed to Run ${requiredRunId}, but recorded calls lack that Run identity; `
        + `refusing subset-only match. recorded=${JSON.stringify(calls)}`,
    });
    return failures;
  }
  for (const want of expected) {
    const match = attributed.find(
      (call) => call.name === want.name && containsSubset(call.arguments, want.arguments),
    );
    if (!match) {
      failures.push({
        code: "mcp_call_missing",
        reason: `Expected MCP call ${want.name} with ${JSON.stringify(want.arguments)} `
          + `attributed to Run ${requiredRunId}; attributed=${JSON.stringify(attributed)}`,
      });
    }
  }
  return failures;
}

/**
 * Returns true when actual contains every key/value in expected (deep equality).
 *
 * @param actual - Recorded tool arguments
 * @param expected - Required argument subset
 * @returns Whether actual satisfies the subset
 */
export function containsSubset(
  actual: Record<string, unknown>,
  expected: Record<string, string | number | boolean | null>,
): boolean {
  for (const [key, value] of Object.entries(expected)) {
    if (!deepEqual(actual[key], value)) return false;
  }
  return true;
}

/**
 * Structural deep equality for JSON-like values used in deterministic asserts.
 *
 * @param left - Left value
 * @param right - Right value
 * @returns Whether the values are deeply equal
 */
export function deepEqual(left: unknown, right: unknown): boolean {
  if (Object.is(left, right)) return true;
  if (typeof left !== typeof right) return false;
  if (left === null || right === null) return left === right;
  if (Array.isArray(left) && Array.isArray(right)) {
    return left.length === right.length && left.every((item, index) => deepEqual(item, right[index]));
  }
  if (typeof left === "object" && typeof right === "object") {
    const leftRecord = left as Record<string, unknown>;
    const rightRecord = right as Record<string, unknown>;
    const leftKeys = Object.keys(leftRecord);
    const rightKeys = Object.keys(rightRecord);
    if (leftKeys.length !== rightKeys.length) return false;
    return leftKeys.every((key) => deepEqual(leftRecord[key], rightRecord[key]));
  }
  return false;
}
