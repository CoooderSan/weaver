import { defineConfig } from "vitest/config";

/**
 * Live evals hit a Weaver Deployment. Keep them serial so Run IDs and MCP
 * call records stay attributable to one case at a time.
 *
 * 不把 WEAVER_TOKEN / WEAVER_INVOKER_CREDENTIAL 写入 `test.env`：那会进入可序列化的 Vitest 配置。
 * fork worker 使用正常 process.env（由父进程继承），因此 live 的 invoker 凭证必须 export 在外壳里。
 */
export default defineConfig({
  test: {
    include: ["evals/**/*.eval.ts"],
    watch: false,
    pool: "forks",
    maxWorkers: 1,
    fileParallelism: false,
    sequence: { concurrent: false },
    testTimeout: 180_000,
    hookTimeout: 60_000,
    reporters: ["default", "./src/case-reporter.ts"],
  },
});
