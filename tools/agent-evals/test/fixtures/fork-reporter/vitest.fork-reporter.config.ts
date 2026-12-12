import { defineConfig } from "vitest/config";

/**
 * Minimal forks pool + WeaverCaseReporter config for integration coverage.
 */
export default defineConfig({
  test: {
    include: [process.env.WEAVER_EVAL_FORK_INCLUDE ?? "worker.test.ts"],
    watch: false,
    pool: "forks",
    maxWorkers: 1,
    fileParallelism: false,
    reporters: ["default", "../../../src/case-reporter.ts"],
    env: {
      WEAVER_EVAL_REPORT_DIR: process.env.WEAVER_EVAL_REPORT_DIR ?? "",
      WEAVER_EVAL_BASELINE_RUNTIME: "pi-durable-1.3.0",
    },
  },
});
