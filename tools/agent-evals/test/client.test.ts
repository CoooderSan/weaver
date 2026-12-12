import { describe, expect, it, vi } from "vitest";
import {
  CreateAndWaitTimeoutError,
  createPath,
  createWeaverApiClient,
  isTerminal,
  waitSecondsForBudget,
} from "../src/client.ts";
import type { WeaverEvalConfig } from "../src/config.ts";

const baseConfig: WeaverEvalConfig = {
  apiBaseUrl: "http://127.0.0.1:18080",
  token: "test-token",
  target: { kind: "invocation-key", invocationKey: "eval-agent" },
  consoleBaseUrl: "http://127.0.0.1:5173",
  waitSeconds: 0,
  pollIntervalMs: 1,
  runTimeoutMs: 50,
  baselineRuntime: "pi-durable-1.3.0",
};

describe("createPath", () => {
  it("builds management by-key and deployment create paths", () => {
    expect(createPath({ kind: "invocation-key", invocationKey: "eval-agent" }, 30))
      .toBe("/api/v1/deployments/by-key/eval-agent/runs?waitSeconds=30");
    expect(createPath({ kind: "deployment-id", deploymentId: "dep" }, 0))
      .toBe("/api/v1/runs");
  });

  it("appends waitSeconds on invoker by-key and by-id create paths", () => {
    expect(createPath({ kind: "invocation-key", invocationKey: "eval-agent" }, 30, "invoker"))
      .toBe("/api/v1/invocations/by-key/eval-agent/runs?waitSeconds=30");
    expect(createPath({ kind: "deployment-id", deploymentId: "dep-uuid" }, 30, "invoker"))
      .toBe("/api/v1/invocations/by-id/dep-uuid/runs?waitSeconds=30");
    expect(createPath({ kind: "deployment-id", deploymentId: "dep-uuid" }, 0, "invoker"))
      .toBe("/api/v1/invocations/by-id/dep-uuid/runs");
  });
});

describe("createWeaverApiClient", () => {
  it("creates a run by invocation key and returns detail links", async () => {
    const fetchImpl = vi.fn(async () => new Response(JSON.stringify({
      id: "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
      deploymentRevisionId: "11111111-1111-4111-8111-111111111111",
      agentVersionId: "22222222-2222-4222-8222-222222222222",
      runtimeId: "33333333-3333-4333-8333-333333333333",
      status: "succeeded",
      input: {},
      result: { outcome: "succeeded", output: "Hello, world!" },
      createdAt: "2026-01-01T00:00:00Z",
      updatedAt: "2026-01-01T00:00:01Z",
    }), { status: 201, headers: { "content-type": "application/json" } }));

    const client = createWeaverApiClient(baseConfig, fetchImpl as unknown as typeof fetch);
    const result = await client.createAndWait({});
    expect(result.run.status).toBe("succeeded");
    expect(result.detailsUrl).toContain("/runs/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");
    expect(fetchImpl).toHaveBeenCalledOnce();
    const firstCall = fetchImpl.mock.calls[0] as unknown as [string, RequestInit];
    expect(String(firstCall[0])).toBe("http://127.0.0.1:18080/api/v1/deployments/by-key/eval-agent/runs");
    expect(firstCall[1]?.headers).toMatchObject({ authorization: "Bearer test-token" });
  });

  it("reads Runtime adapterVersion for baseline cross-checks", async () => {
    const fetchImpl = vi.fn(async () => new Response(JSON.stringify({
      id: "33333333-3333-4333-8333-333333333333",
      name: "local-pi-runtime",
      adapterVersion: "pi-durable-1.3.0",
      endpoint: "http://127.0.0.1:8092",
      capabilities: ["pi-runtime"],
      studio: { enabled: false, baseUrl: "http://127.0.0.1:18080", sessionDeepLink: "none", navigationVersion: "v1" },
      health: "healthy",
      createdAt: "2026-01-01T00:00:00Z",
      deploymentAdmission: "version-dependent",
    }), { status: 200, headers: { "content-type": "application/json" } }));
    const client = createWeaverApiClient(baseConfig, fetchImpl as unknown as typeof fetch);
    const runtime = await client.getRuntime("33333333-3333-4333-8333-333333333333");
    expect(runtime.adapterVersion).toBe("pi-durable-1.3.0");
    expect(String((fetchImpl.mock.calls[0] as unknown as [string])[0]))
      .toBe("http://127.0.0.1:18080/api/v1/runtimes/33333333-3333-4333-8333-333333333333");
  });

  it("posts deploymentId when targeting a Deployment UUID", async () => {
    const fetchImpl = vi.fn(async () => new Response(JSON.stringify({
      id: "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
      deploymentRevisionId: "11111111-1111-4111-8111-111111111111",
      agentVersionId: "22222222-2222-4222-8222-222222222222",
      runtimeId: "33333333-3333-4333-8333-333333333333",
      status: "succeeded",
      input: { syntheticCaseId: "x" },
      result: { outcome: "succeeded", output: "ok" },
      createdAt: "2026-01-01T00:00:00Z",
      updatedAt: "2026-01-01T00:00:01Z",
    }), { status: 201, headers: { "content-type": "application/json" } }));

    const client = createWeaverApiClient({
      ...baseConfig,
      target: { kind: "deployment-id", deploymentId: "44444444-4444-4444-8444-444444444444" },
    }, fetchImpl as unknown as typeof fetch);
    await client.createAndWait({ syntheticCaseId: "x" });
    const firstCall = fetchImpl.mock.calls[0] as unknown as [string, RequestInit];
    const body = JSON.parse(String(firstCall[1]?.body));
    expect(body).toEqual({
      deploymentId: "44444444-4444-4444-8444-444444444444",
      input: { syntheticCaseId: "x" },
    });
  });

  it("polls until the run becomes terminal", async () => {
    const payloads = [
      { status: 201, body: { id: "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee", deploymentRevisionId: "11111111-1111-4111-8111-111111111111", agentVersionId: "22222222-2222-4222-8222-222222222222", runtimeId: "33333333-3333-4333-8333-333333333333", status: "running", input: {}, result: null, createdAt: "2026-01-01T00:00:00Z", updatedAt: "2026-01-01T00:00:00Z" } },
      { status: 200, body: { id: "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee", deploymentRevisionId: "11111111-1111-4111-8111-111111111111", agentVersionId: "22222222-2222-4222-8222-222222222222", runtimeId: "33333333-3333-4333-8333-333333333333", status: "succeeded", input: {}, result: { outcome: "succeeded", output: "Hello, world!" }, createdAt: "2026-01-01T00:00:00Z", updatedAt: "2026-01-01T00:00:01Z" } },
    ];
    const fetchImpl = vi.fn(async () => {
      const next = payloads.shift()!;
      return new Response(JSON.stringify(next.body), {
        status: next.status,
        headers: { "content-type": "application/json" },
      });
    });
    const client = createWeaverApiClient(baseConfig, fetchImpl as unknown as typeof fetch);
    const result = await client.createAndWait({});
    expect(result.run.status).toBe("succeeded");
    expect(fetchImpl).toHaveBeenCalledTimes(2);
  });

  it("sends the full legal waitSeconds when the remaining budget can hold it", async () => {
    const fetchImpl = vi.fn(async () => new Response(JSON.stringify({
      id: "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
      deploymentRevisionId: "11111111-1111-4111-8111-111111111111",
      agentVersionId: "22222222-2222-4222-8222-222222222222",
      runtimeId: "33333333-3333-4333-8333-333333333333",
      status: "succeeded",
      input: {},
      result: { outcome: "succeeded", output: "ok" },
      createdAt: "2026-01-01T00:00:00Z",
      updatedAt: "2026-01-01T00:00:01Z",
    }), { status: 201, headers: { "content-type": "application/json" } }));
    const client = createWeaverApiClient({
      ...baseConfig,
      waitSeconds: 30,
      runTimeoutMs: 165_000,
    }, fetchImpl as unknown as typeof fetch);
    await client.createAndWait({});
    const firstUrl = String((fetchImpl.mock.calls[0] as unknown as [string])[0]);
    expect(firstUrl).toContain("waitSeconds=30");
  });

  it("applies remaining-budget abort to a slow create POST and does not invent a Run id", async () => {
    const fetchImpl = vi.fn((_url: string, init?: RequestInit) => new Promise<Response>((resolve, reject) => {
      const timer = setTimeout(() => resolve(new Response("{}", { status: 201 })), 800);
      init?.signal?.addEventListener("abort", () => {
        clearTimeout(timer);
        const aborted = new Error("aborted");
        aborted.name = "AbortError";
        reject(aborted);
      }, { once: true });
    }));
    const client = createWeaverApiClient({
      ...baseConfig,
      waitSeconds: 30,
      runTimeoutMs: 400,
    }, fetchImpl as unknown as typeof fetch);
    const started = Date.now();
    await expect(client.createAndWait({})).rejects.toThrow(/poll budget|aborted|exceeded remaining/i);
    const elapsed = Date.now() - started;
    expect(elapsed).toBeLessThan(700);
    const firstUrl = String((fetchImpl.mock.calls[0] as unknown as [string])[0]);
    expect(firstUrl).not.toContain("waitSeconds=");
  });

  it("uses invoker by-id waitSeconds and reads GET /api/v1/runs/{id} with the credential header", async () => {
    const runId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
    const deploymentId = "44444444-4444-4444-8444-444444444444";
    const payloads = [
      {
        status: 201,
        body: {
          id: runId,
          deploymentRevisionId: "11111111-1111-4111-8111-111111111111",
          agentVersionId: "22222222-2222-4222-8222-222222222222",
          runtimeId: "33333333-3333-4333-8333-333333333333",
          status: "running",
          input: {},
          result: null,
          createdAt: "2026-01-01T00:00:00Z",
          updatedAt: "2026-01-01T00:00:00Z",
        },
      },
      {
        status: 200,
        body: {
          id: runId,
          deploymentRevisionId: "11111111-1111-4111-8111-111111111111",
          agentVersionId: "22222222-2222-4222-8222-222222222222",
          runtimeId: "33333333-3333-4333-8333-333333333333",
          status: "succeeded",
          input: {},
          result: { outcome: "succeeded", output: "Hello, world!" },
          createdAt: "2026-01-01T00:00:00Z",
          updatedAt: "2026-01-01T00:00:01Z",
        },
      },
    ];
    const fetchImpl = vi.fn(async () => {
      const next = payloads.shift()!;
      return new Response(JSON.stringify(next.body), {
        status: next.status,
        headers: { "content-type": "application/json" },
      });
    });
    const client = createWeaverApiClient({
      ...baseConfig,
      invokerCredential: "wvk_test",
      waitSeconds: 30,
      runTimeoutMs: 165_000,
      target: { kind: "deployment-id", deploymentId },
    }, fetchImpl as unknown as typeof fetch);
    const result = await client.createAndWait({});
    expect(result.run.status).toBe("succeeded");
    const createCall = fetchImpl.mock.calls[0] as unknown as [string, RequestInit];
    expect(String(createCall[0]))
      .toBe(`http://127.0.0.1:18080/api/v1/invocations/by-id/${deploymentId}/runs?waitSeconds=30`);
    expect(createCall[1]?.headers).toMatchObject({
      "X-Weaver-Invoker-Credential": "wvk_test",
    });
    expect(createCall[1]?.headers).not.toHaveProperty("authorization");
    expect(JSON.parse(String(createCall[1]?.body))).toEqual({ input: {} });
    const getCall = fetchImpl.mock.calls[1] as unknown as [string, RequestInit];
    expect(String(getCall[0])).toBe(`http://127.0.0.1:18080/api/v1/runs/${runId}`);
    expect(getCall[1]?.headers).toMatchObject({
      "X-Weaver-Invoker-Credential": "wvk_test",
    });
    expect(getCall[1]?.headers).not.toHaveProperty("authorization");
  });

  it("uses invoker by-key waitSeconds and does not send a management Bearer", async () => {
    const fetchImpl = vi.fn(async () => new Response(JSON.stringify({
      id: "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
      deploymentRevisionId: "11111111-1111-4111-8111-111111111111",
      agentVersionId: "22222222-2222-4222-8222-222222222222",
      runtimeId: "33333333-3333-4333-8333-333333333333",
      status: "succeeded",
      input: {},
      result: { outcome: "succeeded", output: "ok" },
      createdAt: "2026-01-01T00:00:00Z",
      updatedAt: "2026-01-01T00:00:01Z",
    }), { status: 201, headers: { "content-type": "application/json" } }));
    const client = createWeaverApiClient({
      ...baseConfig,
      invokerCredential: "wvk_test",
      waitSeconds: 30,
      runTimeoutMs: 165_000,
    }, fetchImpl as unknown as typeof fetch);
    await client.createAndWait({});
    const firstCall = fetchImpl.mock.calls[0] as unknown as [string, RequestInit];
    expect(String(firstCall[0]))
      .toBe("http://127.0.0.1:18080/api/v1/invocations/by-key/eval-agent/runs?waitSeconds=30");
    expect(firstCall[1]?.headers).toMatchObject({
      "X-Weaver-Invoker-Credential": "wvk_test",
    });
    expect(firstCall[1]?.headers).not.toHaveProperty("authorization");
  });

  it("keeps the created Run id when polling times out after create", async () => {
    const runId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
    const fetchImpl = vi.fn(async () => new Response(JSON.stringify({
      id: runId,
      deploymentRevisionId: "11111111-1111-4111-8111-111111111111",
      agentVersionId: "22222222-2222-4222-8222-222222222222",
      runtimeId: "33333333-3333-4333-8333-333333333333",
      status: "running",
      input: {},
      result: null,
      createdAt: "2026-01-01T00:00:00Z",
      updatedAt: "2026-01-01T00:00:00Z",
    }), { status: 201, headers: { "content-type": "application/json" } }));
    const client = createWeaverApiClient({
      ...baseConfig,
      waitSeconds: 0,
      pollIntervalMs: 5,
      runTimeoutMs: 20,
    }, fetchImpl as unknown as typeof fetch);
    const error = await client.createAndWait({}).catch((thrown: unknown) => thrown);
    expect(error).toBeInstanceOf(CreateAndWaitTimeoutError);
    expect(error).toMatchObject({
      name: "CreateAndWaitTimeoutError",
      run: { id: runId, status: "running" },
    });
    expect((error as Error).message).toContain(runId);
  });
});

describe("waitSecondsForBudget", () => {
  it("caps waitSeconds to remaining whole seconds and drops a sub-second remainder", () => {
    expect(waitSecondsForBudget(30, 165_000)).toBe(30);
    expect(waitSecondsForBudget(30, 1_500)).toBe(1);
    expect(waitSecondsForBudget(30, 400)).toBe(0);
    expect(waitSecondsForBudget(0, 120_000)).toBe(0);
  });
});

describe("isTerminal", () => {
  it("recognizes terminal statuses", () => {
    expect(isTerminal("succeeded")).toBe(true);
    expect(isTerminal("failed")).toBe(true);
    expect(isTerminal("cancelled")).toBe(true);
    expect(isTerminal("running")).toBe(false);
  });
});
