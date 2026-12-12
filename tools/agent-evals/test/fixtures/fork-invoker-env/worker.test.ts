import { expect, it } from "vitest";
import { loadEvalConfig } from "../../../src/config.ts";

it("loads WEAVER_INVOKER_CREDENTIAL from process.env in the fork worker", () => {
  const config = loadEvalConfig();
  expect(config.invokerCredential).toBe("wvk_fork_probe");
  expect(config.target).toEqual({
    kind: "deployment-id",
    deploymentId: "11111111-1111-4111-8111-111111111111",
  });
});
