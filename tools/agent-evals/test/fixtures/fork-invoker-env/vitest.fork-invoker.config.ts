import { defineConfig } from "vitest/config";

/**
 * 模拟 live evals 的 forks 池：不把凭证写入可序列化的 `test.env`。
 * 子进程必须从父进程的 process.env 读到 WEAVER_INVOKER_CREDENTIAL。
 */
export default defineConfig({
  test: {
    include: ["worker.test.ts"],
    watch: false,
    pool: "forks",
    maxWorkers: 1,
    fileParallelism: false,
  },
});
