import { describe, expect, it } from "vitest";
import {
  loadEvalConfig,
  MAX_EVAL_RUN_TIMEOUT_MS,
  MAX_NODE_TIMER_MS,
  runDetailsUrl,
} from "../src/config.ts";

describe("loadEvalConfig", () => {
  it("loads an invocation-key target without inventing a console origin", () => {
    const config = loadEvalConfig({
      WEAVER_API_BASE_URL: "http://127.0.0.1:18080/",
      WEAVER_TOKEN: "test-token",
      WEAVER_INVOCATION_KEY: "eval-agent",
    });
    expect(config.apiBaseUrl).toBe("http://127.0.0.1:18080");
    expect(config.target).toEqual({ kind: "invocation-key", invocationKey: "eval-agent" });
    expect(config.baselineRuntime).toBe("pi-durable-1.3.0");
    expect(config.waitSeconds).toBe(30);
    expect(config.consoleBaseUrl).toBeNull();
  });

  it("loads a deployment-id target and console override", () => {
    const config = loadEvalConfig({
      WEAVER_API_BASE_URL: "http://127.0.0.1:18080",
      WEAVER_TOKEN: "test-token",
      WEAVER_DEPLOYMENT_ID: "11111111-1111-4111-8111-111111111111",
      WEAVER_CONSOLE_BASE_URL: "http://127.0.0.1:5173",
      WEAVER_EVAL_MCP_BASE_URL: "http://127.0.0.1:19090/",
      WEAVER_EVAL_WAIT_SECONDS: "0",
    });
    expect(config.target).toEqual({
      kind: "deployment-id",
      deploymentId: "11111111-1111-4111-8111-111111111111",
    });
    expect(config.consoleBaseUrl).toBe("http://127.0.0.1:5173");
    expect(config.mcpBaseUrl).toBe("http://127.0.0.1:19090");
    expect(config.waitSeconds).toBe(0);
    expect(config.invokerCredential).toBeUndefined();
  });

  it("loads WEAVER_INVOKER_CREDENTIAL into the runtime config", () => {
    const config = loadEvalConfig({
      WEAVER_API_BASE_URL: "http://127.0.0.1:18080",
      WEAVER_TOKEN: "test-token",
      WEAVER_DEPLOYMENT_ID: "11111111-1111-4111-8111-111111111111",
      WEAVER_INVOKER_CREDENTIAL: "wvk_test",
    });
    expect(config.invokerCredential).toBe("wvk_test");
    expect(config.target).toEqual({
      kind: "deployment-id",
      deploymentId: "11111111-1111-4111-8111-111111111111",
    });
    expect(config.waitSeconds).toBe(30);
  });

  it("rejects missing target selection", () => {
    expect(() => loadEvalConfig({
      WEAVER_API_BASE_URL: "http://127.0.0.1:18080",
      WEAVER_TOKEN: "test-token",
    })).toThrow(/exactly one/i);
  });

  it("keeps 400ms timeouts and waitSeconds=0, and rejects POLL_MS=0 plus over-budget values", () => {
    const base = {
      WEAVER_API_BASE_URL: "http://127.0.0.1:18080",
      WEAVER_TOKEN: "test-token",
      WEAVER_INVOCATION_KEY: "eval-agent",
    };
    const short = loadEvalConfig({
      ...base,
      WEAVER_EVAL_WAIT_SECONDS: "0",
      WEAVER_EVAL_RUN_TIMEOUT_MS: "400",
      WEAVER_EVAL_POLL_MS: "50",
    });
    expect(short.waitSeconds).toBe(0);
    expect(short.runTimeoutMs).toBe(400);
    expect(short.pollIntervalMs).toBe(50);
    const maxLegal = loadEvalConfig({
      ...base,
      WEAVER_EVAL_WAIT_SECONDS: "30",
      WEAVER_EVAL_RUN_TIMEOUT_MS: String(MAX_EVAL_RUN_TIMEOUT_MS),
      WEAVER_EVAL_POLL_MS: String(MAX_NODE_TIMER_MS),
    });
    expect(maxLegal.waitSeconds).toBe(30);
    expect(maxLegal.runTimeoutMs).toBe(MAX_EVAL_RUN_TIMEOUT_MS);
    expect(maxLegal.pollIntervalMs).toBe(MAX_NODE_TIMER_MS);
    expect(() => loadEvalConfig({ ...base, WEAVER_EVAL_POLL_MS: "0" })).toThrow(/positive integer/i);
    expect(() => loadEvalConfig({ ...base, WEAVER_EVAL_RUN_TIMEOUT_MS: "0" })).toThrow(/positive integer/i);
    expect(() => loadEvalConfig({
      ...base,
      WEAVER_EVAL_RUN_TIMEOUT_MS: String(MAX_EVAL_RUN_TIMEOUT_MS + 1),
    })).toThrow(/between 1 and/i);
  });
});

describe("runDetailsUrl", () => {
  it("links to the existing Run details route", () => {
    expect(runDetailsUrl("http://127.0.0.1:5173/", "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"))
      .toBe("http://127.0.0.1:5173/runs/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");
  });

  it("returns null when the console origin is unset", () => {
    expect(runDetailsUrl(null, "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee")).toBeNull();
  });
});
