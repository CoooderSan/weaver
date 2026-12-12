/**
 * Minimal Weaver Run API client used by the eval harness.
 *
 * Only covers the create/get surfaces needed to submit a case and wait for a
 * terminal status. It never logs bearer tokens or full credential material.
 */

import { randomUUID } from "node:crypto";
import type { WeaverEvalConfig, WeaverEvalTarget } from "./config.ts";
import { MAX_NODE_TIMER_MS, runDetailsUrl } from "./config.ts";

export type WeaverRunSnapshot = {
  id: string;
  deploymentRevisionId: string;
  agentVersionId: string;
  runtimeId: string;
  status: string;
  input: unknown;
  result?: {
    outcome?: string;
    output?: unknown;
    summary?: string;
  } | null;
  createdAt: string;
  updatedAt: string;
};

/** Public Runtime projection (live registry; not a Run-bound execution snapshot) */
export type WeaverRuntimeSnapshot = {
  id: string;
  name: string;
  adapterVersion: string;
};

export type CreateAndWaitResult = {
  run: WeaverRunSnapshot;
  /** Console Run details link, or null when WEAVER_CONSOLE_BASE_URL is unset */
  detailsUrl: string | null;
  created: boolean;
};

/**
 * 创建已成功后，后续等待/轮询失败时携带已知 Run 快照。
 * 评测报告必须保留已取得的 Run ID / Revision / 详情链接，不能因为后续失败而丢掉证据。
 *
 * @param message - 失败原因
 * @param run - 已取得的 Run 快照，不可编造
 * @param detailsUrl - 控制台详情链接；未配置控制台时为 null
 * @param options.cause - 原始错误
 * @param options.name - Error.name，子类用来区分超时与轮询失败
 */
export class CreateAndWaitKnownRunError extends Error {
  readonly run: WeaverRunSnapshot;
  readonly detailsUrl: string | null;

  constructor(
    message: string,
    run: WeaverRunSnapshot,
    detailsUrl: string | null,
    options?: { cause?: unknown; name?: string },
  ) {
    super(message, options?.cause !== undefined ? { cause: options.cause } : undefined);
    this.name = options?.name ?? "CreateAndWaitKnownRunError";
    this.run = run;
    this.detailsUrl = detailsUrl;
  }
}

/**
 * 创建已成功但在超时预算内未到终态。
 * 携带最后一次轮询到的快照，供报告保留 Run / revision。
 *
 * @param run - 最后一次轮询到的 Run 快照
 * @param detailsUrl - 控制台链接；未配置时为 null
 * @param timeoutMs - 配置的等待预算，单位毫秒
 */
export class CreateAndWaitTimeoutError extends CreateAndWaitKnownRunError {
  constructor(run: WeaverRunSnapshot, detailsUrl: string | null, timeoutMs: number) {
    super(
      `Timed out waiting for Run ${run.id} after ${timeoutMs}ms (status=${run.status})`,
      run,
      detailsUrl,
      { name: "CreateAndWaitTimeoutError" },
    );
  }
}

export type WeaverEvalEntry = "management" | "invoker";

export type WeaverApiClient = {
  createRun: (input: unknown, idempotencyKey?: string) => Promise<{ run: WeaverRunSnapshot; created: boolean }>;
  waitForTerminal: (runId: string) => Promise<WeaverRunSnapshot>;
  createAndWait: (input: unknown, idempotencyKey?: string) => Promise<CreateAndWaitResult>;
  getRun: (runId: string) => Promise<WeaverRunSnapshot>;
  getRunEvents: (runId: string) => Promise<{ events: unknown[] }>;
  getRuntime: (runtimeId: string) => Promise<WeaverRuntimeSnapshot>;
};

type FetchLike = typeof fetch;

/**
 * 创建绑定到一份评测配置的 Weaver Run API 客户端。
 * 创建成功后的轮询失败会带上已知 Run 快照，供报告保留证据。
 *
 * @param config - 已加载的评测配置
 * @param fetchImpl - 测试注入的 fetch；默认全局 fetch
 * @returns 创建 Run 并等待终态的客户端
 */
export function createWeaverApiClient(
  config: WeaverEvalConfig,
  fetchImpl: FetchLike = fetch,
): WeaverApiClient {
  const invokerEntry = Boolean(config.invokerCredential?.trim());
  const entry: WeaverEvalEntry = invokerEntry ? "invoker" : "management";

  /**
   * 管理面用 Bearer；调用入口只用 invoker 头，避免管理凭证冒充调用方。
   *
   * @param idempotencyKey - Idempotency-Key
   * @param auth - management 走 WEAVER_TOKEN；invocation 走 WEAVER_INVOKER_CREDENTIAL
   * @returns 不含对方凭证的请求头
   */
  const headers = (idempotencyKey: string, auth: "management" | "invocation" = "management"): Record<string, string> => {
    const next: Record<string, string> = {
      "content-type": "application/json",
      "Idempotency-Key": idempotencyKey,
    };
    if (auth === "invocation" && config.invokerCredential) {
      next["X-Weaver-Invoker-Credential"] = config.invokerCredential;
      return next;
    }
    next.authorization = `Bearer ${config.token}`;
    return next;
  };

  /**
   * JSON 请求。create 与已知 Run 的轮询都传入 timeoutMs，fetch 与读正文受统一剩余预算约束。
   * 创建超时且响应里没有 Run ID 时不编造证据。
   *
   * @param method - HTTP 方法
   * @param path - 以 /api 开头的路径
   * @param body - JSON 体；GET 为 undefined
   * @param idempotencyKey - Idempotency-Key
   * @param timeoutMs - 剩余预算；≤0 立即失败，不发请求
   * @param auth - 默认管理 Bearer；create/get Run 在 invoker 模式下用 invocation
   */
  async function requestJson<T>(
    method: string,
    path: string,
    body: unknown | undefined,
    idempotencyKey: string,
    timeoutMs?: number,
    auth: "management" | "invocation" = "management",
  ): Promise<{ status: number; body: T }> {
    let controller: AbortController | undefined;
    let timer: ReturnType<typeof setTimeout> | undefined;
    if (timeoutMs !== undefined) {
      if (timeoutMs <= 0) {
        throw newPollBudgetError(`${method} ${path} skipped: no remaining poll budget`);
      }
      controller = new AbortController();
      timer = setTimeout(() => controller?.abort(), Math.min(timeoutMs, MAX_NODE_TIMER_MS));
    }
    let response: Response;
    let text: string;
    try {
      response = await fetchImpl(`${config.apiBaseUrl}${path}`, {
        method,
        headers: headers(idempotencyKey, auth),
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
        ...(controller ? { signal: controller.signal } : {}),
      });
      // fetch 的 signal 对已返回的 Response.text() 并不总是立刻取消，正文再绑一次剩余预算。
      text = await readResponseText(response, controller?.signal);
    } catch (error) {
      if (controller?.signal.aborted || isAbortError(error)) {
        throw newPollBudgetError(`${method} ${path} exceeded remaining poll budget`);
      }
      throw error;
    } finally {
      if (timer !== undefined) clearTimeout(timer);
    }
    let parsed: unknown = null;
    if (text) {
      try {
        parsed = JSON.parse(text);
      } catch {
        throw new Error(`${method} ${path} returned non-JSON body (HTTP ${response.status})`);
      }
    }
    if (!response.ok) {
      // Keep failure text short and never echo Authorization material.
      const detail = typeof parsed === "object" && parsed !== null
        ? JSON.stringify(parsed).slice(0, 500)
        : text.slice(0, 500);
      throw new Error(`${method} ${path} -> HTTP ${response.status}: ${detail}`);
    }
    return { status: response.status, body: parsed as T };
  }

  /**
   * 读取已知 Run。轮询传入 timeoutMs，让 GET 与读正文受剩余预算约束。
   *
   * @param runId - 已创建的 Run UUID
   * @param timeoutMs - 剩余毫秒；省略则不截断（公开 getRun / 非轮询路径）
   * @returns Run 快照
   */
  async function getRun(runId: string, timeoutMs?: number): Promise<WeaverRunSnapshot> {
    const { body } = await requestJson<WeaverRunSnapshot>(
      "GET",
      `/api/v1/runs/${encodeURIComponent(runId)}`,
      undefined,
      randomUUID(),
      timeoutMs,
      invokerEntry ? "invocation" : "management",
    );
    return body;
  }

  /**
   * 读回目标 Run 事件。invoker 模式不用管理 Bearer。
   *
   * @param runId - 已创建的 Run UUID
   * @returns events 数组包装
   */
  async function getRunEvents(runId: string): Promise<{ events: unknown[] }> {
    const { body } = await requestJson<{ events: unknown[] }>(
      "GET",
      `/api/v1/runs/${encodeURIComponent(runId)}/events`,
      undefined,
      randomUUID(),
      undefined,
      invokerEntry ? "invocation" : "management",
    );
    return body;
  }

  async function getRuntime(runtimeId: string): Promise<WeaverRuntimeSnapshot> {
    const { body } = await requestJson<WeaverRuntimeSnapshot>(
      "GET",
      `/api/v1/runtimes/${encodeURIComponent(runtimeId)}`,
      undefined,
      randomUUID(),
    );
    return body;
  }

  /**
   * 创建 Run。waitSeconds 按剩余预算截断；POST 与读正文受同一 deadline 约束。
   *
   * @param input - 用例输入
   * @param idempotencyKey - Idempotency-Key
   * @param deadline - Date.now() 截止时间戳，与后续轮询共用
   * @returns 控制面返回的快照；没有 id 时抛错，不编造
   */
  async function createRun(
    input: unknown,
    idempotencyKey: string = randomUUID(),
    deadline: number = Date.now() + config.runTimeoutMs,
  ): Promise<{ run: WeaverRunSnapshot; created: boolean }> {
    const waitSeconds = waitSecondsForBudget(config.waitSeconds, remainingMs(deadline));
    const path = createPath(config.target, waitSeconds, entry);
    // 管理 UUID 入口把 deploymentId 放进 body；外部 by-id/by-key 的 body 只能有 input
    const payload = !invokerEntry && config.target.kind === "deployment-id"
      ? { deploymentId: config.target.deploymentId, input }
      : { input };
    const { status, body } = await requestJson<WeaverRunSnapshot>(
      "POST",
      path,
      payload,
      idempotencyKey,
      remainingMs(deadline),
      invokerEntry ? "invocation" : "management",
    );
    if (!body || typeof body !== "object" || typeof (body as WeaverRunSnapshot).id !== "string"
      || !(body as WeaverRunSnapshot).id.trim()) {
      throw new Error("create Run response did not include a Run id");
    }
    return { run: body, created: status === 201 };
  }

  /**
   * 按剩余预算轮询已知 Run，直到终态或截止。
   * 睡眠不超过剩余时间；截止后不再发 GET。GET/读正文带 timeout，避免控制面慢响应拖到 Vitest。
   *
   * @param runId - 已创建的 Run id
   * @param deadline - 与 create 共用的截止时间戳
   * @returns 终态 Run 快照
   */
  async function waitForTerminal(
    runId: string,
    deadline: number = Date.now() + config.runTimeoutMs,
  ): Promise<WeaverRunSnapshot> {
    let last: WeaverRunSnapshot | undefined;
    try {
      last = await getRun(runId, remainingMs(deadline));
      if (isTerminal(last.status)) return last;
      for (;;) {
        const waitMs = remainingMs(deadline);
        if (waitMs <= 0) break;
        await sleep(Math.min(config.pollIntervalMs, waitMs));
        const budget = remainingMs(deadline);
        if (budget <= 0) break;
        last = await getRun(runId, budget);
        if (isTerminal(last.status)) return last;
      }
    } catch (error) {
      if (last) {
        const detailsUrl = runDetailsUrl(config.consoleBaseUrl, last.id);
        if (isPollBudgetError(error)) {
          throw new CreateAndWaitTimeoutError(last, detailsUrl, config.runTimeoutMs);
        }
        throw new CreateAndWaitKnownRunError(
          error instanceof Error ? error.message : "waitForTerminal polling failed",
          last,
          detailsUrl,
          { cause: error },
        );
      }
      throw error;
    }
    if (!last) {
      throw new Error(`Timed out waiting for Run ${runId} without a snapshot`);
    }
    throw new CreateAndWaitTimeoutError(
      last,
      runDetailsUrl(config.consoleBaseUrl, last.id),
      config.runTimeoutMs,
    );
  }

  return {
    getRun,
    getRunEvents,
    getRuntime,
    createRun,
    waitForTerminal,
    async createAndWait(input, idempotencyKey = randomUUID()) {
      // 先启动统一计时：create 的 waitSeconds/POST/正文与后续 GET 轮询共用剩余预算。
      const deadline = Date.now() + config.runTimeoutMs;
      const created = await createRun(input, idempotencyKey, deadline);
      const detailsUrl = runDetailsUrl(config.consoleBaseUrl, created.run.id);
      try {
        const run = isTerminal(created.run.status)
          ? created.run
          : await waitForTerminal(created.run.id, deadline);
        return {
          run,
          created: created.created,
          detailsUrl: runDetailsUrl(config.consoleBaseUrl, run.id),
        };
      } catch (error) {
        // waitForTerminal 已包装为 KnownRunError 的直接抛出；其余失败至少保留 create 快照。
        if (error instanceof CreateAndWaitKnownRunError) throw error;
        throw new CreateAndWaitKnownRunError(
          error instanceof Error ? error.message : "createAndWait failed after create",
          created.run,
          detailsUrl,
          { cause: error },
        );
      }
    },
  };
}

/**
 * 把配置的 waitSeconds 截到剩余预算内的整秒。剩余不足 1s 时为 0（改走 GET 轮询）。
 *
 * @param configuredWaitSeconds - 配置值，0–30
 * @param remainingBudgetMs - 统一剩余毫秒，可空或已过期
 * @returns 实际写入 create 查询的秒数，0 表示不带 waitSeconds
 */
export function waitSecondsForBudget(configuredWaitSeconds: number, remainingBudgetMs: number): number {
  if (configuredWaitSeconds <= 0 || remainingBudgetMs <= 0) return 0;
  return Math.min(configuredWaitSeconds, Math.floor(remainingBudgetMs / 1000));
}

/**
 * Builds the create-Run path for the selected Deployment target.
 *
 * Default is the existing management surface. `invoker` uses the Issue #22
 * external entry and must not be mixed with a management Bearer.
 *
 * @param target - Invocation key or Deployment UUID
 * @param waitSeconds - Optional short synchronous wait for by-key creates
 * @param entry - management keeps old URLs; invoker uses /api/v1/invocations
 * @returns Absolute API path beginning with /api/v1
 */
export function createPath(
  target: WeaverEvalTarget,
  waitSeconds: number,
  entry: WeaverEvalEntry = "management",
): string {
  const query = waitSeconds > 0 ? `?waitSeconds=${waitSeconds}` : "";
  if (entry === "invoker") {
    if (target.kind === "invocation-key") {
      return `/api/v1/invocations/by-key/${encodeURIComponent(target.invocationKey)}/runs${query}`;
    }
    return `/api/v1/invocations/by-id/${encodeURIComponent(target.deploymentId)}/runs`;
  }
  if (target.kind === "invocation-key") {
    return `/api/v1/deployments/by-key/${encodeURIComponent(target.invocationKey)}/runs${query}`;
  }
  return "/api/v1/runs";
}

/**
 * Returns true when a Run status is terminal.
 *
 * @param status - Run status string from the control plane
 * @returns Whether the harness should stop polling
 */
export function isTerminal(status: string): boolean {
  return status === "succeeded" || status === "failed" || status === "cancelled";
}

/**
 * 距 deadline 的剩余毫秒；已过期为 0。
 *
 * @param deadline - Date.now() 截止时间戳
 * @returns 非负剩余预算
 */
function remainingMs(deadline: number): number {
  return Math.max(0, deadline - Date.now());
}

/**
 * 读取响应正文。传入 abort signal 时，剩余预算耗尽会取消 body，避免慢正文拖到 Vitest。
 *
 * @param response - fetch 已得到的 Response
 * @param signal - 轮询预算 abort；create 路径为 undefined
 * @returns 原始正文文本，可为空字符串
 */
async function readResponseText(response: Response, signal?: AbortSignal): Promise<string> {
  if (!signal) return response.text();
  if (signal.aborted) {
    await cancelResponseBody(response);
    const skipped = new Error("response body skipped: poll budget exhausted");
    skipped.name = "AbortError";
    throw skipped;
  }
  return new Promise((resolve, reject) => {
    const onAbort = () => {
      void cancelResponseBody(response);
      const aborted = new Error("response body exceeded remaining poll budget");
      aborted.name = "AbortError";
      reject(aborted);
    };
    signal.addEventListener("abort", onAbort, { once: true });
    response.text().then(
      (text) => {
        signal.removeEventListener("abort", onAbort);
        resolve(text);
      },
      (error) => {
        signal.removeEventListener("abort", onAbort);
        reject(error);
      },
    );
  });
}

/**
 * 取消未读完的响应流。失败忽略：超时路径只需要停下等待。
 *
 * @param response - 可能仍挂起的 Response
 */
async function cancelResponseBody(response: Response): Promise<void> {
  try {
    await response.body?.cancel();
  } catch {
    // 取消失败不影响超时路径
  }
}

/**
 * 把轮询睡眠限制在 Node 定时器可用范围内，避免超大间隔变成 1ms 忙等。
 *
 * @param ms - 计划睡眠毫秒
 * @returns Promise，在截断后的延迟后 resolve
 */
function sleep(ms: number): Promise<void> {
  const delay = Math.min(Math.max(0, ms), MAX_NODE_TIMER_MS);
  if (delay === 0) return Promise.resolve();
  return new Promise((resolve) => setTimeout(resolve, delay));
}

/**
 * 构造轮询预算耗尽错误，供 waitForTerminal 转成超时并保留已知 Run。
 *
 * @param message - 失败原因
 * @returns 带 name=TimeoutError 的 Error
 */
function newPollBudgetError(message: string): Error {
  const error = new Error(message);
  error.name = "TimeoutError";
  return error;
}

/**
 * 判断是否为剩余预算耗尽（主动 abort 或跳过请求）。
 *
 * @param error - 捕获的未知错误
 * @returns 是否应按超时处理
 */
function isPollBudgetError(error: unknown): boolean {
  if (isAbortError(error)) return true;
  return error instanceof Error && error.name === "TimeoutError";
}

/**
 * 判断 fetch/AbortController 的中止错误。
 *
 * @param error - 捕获的未知错误
 * @returns 是否为 abort
 */
function isAbortError(error: unknown): boolean {
  if (!error || typeof error !== "object") return false;
  const name = (error as { name?: string }).name;
  return name === "AbortError" || name === "TimeoutError";
}
