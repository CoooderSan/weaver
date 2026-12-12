import { describe, expect, it } from "vitest";
import { BASELINE_SUITE, selectBaselineCases } from "../src/cases.ts";

describe("baseline suite", () => {
  it("uses synthetic fixtures only and pins Pi Durable 1.3.0 expectations", () => {
    expect(BASELINE_SUITE.length).toBeGreaterThanOrEqual(2);
    for (const evalCase of BASELINE_SUITE) {
      expect(JSON.stringify(evalCase)).not.toMatch(/sk-[a-z0-9]|password|kubeconfig/i);
      expect(evalCase.id).toMatch(/^[a-z0-9_]+$/);
    }
    expect(BASELINE_SUITE.some((evalCase) => evalCase.id === "greeting_exact")).toBe(true);
  });

  it("omits MCP cases unless a recorder URL is available", () => {
    expect(selectBaselineCases({ includeMcp: false }).every((evalCase) => !evalCase.requiresMcp)).toBe(true);
    expect(selectBaselineCases({ includeMcp: true })).toHaveLength(BASELINE_SUITE.length);
  });
});
