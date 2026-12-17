import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";
import { BASELINE_SUITE, baselineSuiteDocument, selectBaselineCases } from "../src/cases.ts";
import { SYNTHETIC_LOOKUP_SOURCE } from "../src/mcp-server.ts";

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

  it("requires live MCP cases to prove the tool-result source instead of the input record id", () => {
    const mcpCase = selectBaselineCases({ includeMcp: true })
      .find((evalCase) => evalCase.id === "mcp_lookup_synthetic");
    expect(mcpCase?.expect.outputIncludes).toBe(SYNTHETIC_LOOKUP_SOURCE);
    expect(mcpCase?.expect.outputIncludesToolEvidence).toBe(SYNTHETIC_LOOKUP_SOURCE);
    expect(JSON.stringify(mcpCase?.input)).not.toContain(SYNTHETIC_LOOKUP_SOURCE);
  });

  it("keeps cases/baseline.suite.json generated from selectBaselineCases", () => {
    const onDisk = JSON.parse(readFileSync(
      join(dirname(fileURLToPath(import.meta.url)), "../cases/baseline.suite.json"),
      "utf8",
    )) as unknown;
    expect(onDisk).toEqual(baselineSuiteDocument());
  });
});
