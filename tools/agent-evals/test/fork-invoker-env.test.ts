import { spawnSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";

const packageRoot = join(dirname(fileURLToPath(import.meta.url)), "..");
const fixtureDir = join(packageRoot, "test/fixtures/fork-invoker-env");
const vitestBin = join(packageRoot, "node_modules/vitest/vitest.mjs");

/**
 * 在 forks 池里跑夹具，验证凭证来自 process.env 而不是 Vitest test.env。
 *
 * @returns 子进程退出码与合并输出
 */
function runForkInvokerFixture(): { status: number | null; output: string } {
  const result = spawnSync(
    process.execPath,
    [vitestBin, "run", "--config", "vitest.fork-invoker.config.ts"],
    {
      cwd: fixtureDir,
      encoding: "utf8",
      env: {
        ...process.env,
        NO_COLOR: "1",
        FORCE_COLOR: "0",
        WEAVER_API_BASE_URL: "http://127.0.0.1:18080",
        WEAVER_TOKEN: "test-token",
        WEAVER_DEPLOYMENT_ID: "11111111-1111-4111-8111-111111111111",
        WEAVER_INVOKER_CREDENTIAL: "wvk_fork_probe",
        WEAVER_EVAL_WAIT_SECONDS: "30",
      },
    },
  );
  return {
    status: result.status,
    output: `${result.stdout ?? ""}\n${result.stderr ?? ""}`,
  };
}

describe("fork pool invoker credential", () => {
  it("does not copy WEAVER_INVOKER_CREDENTIAL into vitest.evals.config.ts test.env", () => {
    const source = readFileSync(join(packageRoot, "vitest.evals.config.ts"), "utf8");
    expect(source).not.toMatch(/WEAVER_INVOKER_CREDENTIAL\s*:/);
    expect(source).not.toMatch(/\benv\s*:/);
  });

  it("lets a fork worker load WEAVER_INVOKER_CREDENTIAL from process.env", () => {
    const result = runForkInvokerFixture();
    expect(result.status, result.output).toBe(0);
    expect(result.output.replace(/\u001b\[[0-9;]*m/g, "")).toMatch(/1 passed/);
  });
});
