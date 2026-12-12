import { defineConfig } from "vitest/config";

export default defineConfig({
  test: {
    include: ["test/**/*.test.ts"],
    exclude: ["test/fixtures/**"],
    watch: false,
    pool: "forks",
    // Nested vitest fixtures can take longer than the default 5s timeout.
    testTimeout: 60_000,
  },
});
