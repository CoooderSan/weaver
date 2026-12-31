// One worker for one verified release and one Run. This isolates module lifetime,
// not hostile code. Only tools from explicitly trusted releases are supported.
import { readFileSync } from "node:fs";
import { registerHooks } from "node:module";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { parentPort, workerData } from "node:worker_threads";
import { defineExtension, defineTool } from "@earendil-works/pi-durable";
import { createClosureRouting } from "../../../packages/agent-release/lib/index.js";

// A probe must load the same Pi and SDK modules as a real tool worker.
if (workerData === null) {
  parentPort.postMessage({ id: 0, result: typeof createClosureRouting === "function" && typeof registerHooks === "function" });
  process.exit(0);
}

const root = workerData;
const routing = createClosureRouting(root, readFileSync(join(root, "closure.json"), "utf8"));
const entry = pathToFileURL(join(root, "host.mjs")).href;
registerHooks({
  resolve(specifier, context, nextResolve) {
    if (context.parentURL === import.meta.url && specifier === entry) return nextResolve(specifier, context);
    return routing.resolve(specifier, context, nextResolve);
  },
});

const factory = (await import(entry)).default;
const extension = await factory({ defineTool, defineExtension });
if (!Array.isArray(extension.tools) || !extension.tools.length ||
    Object.keys(extension).some(key => !["name", "tools"].includes(key))) {
  throw new Error("invalid-extension");
}
const definitions = extension.tools.map(({ name, description, parameters, execute }) => {
  if (typeof execute !== "function" || typeof description !== "string" || parameters?.type !== "object") {
    throw new Error("invalid-tool");
  }
  return { name, description, parameters };
});
parentPort.on("message", async ({ id, index, args }) => {
  try {
    const output = await extension.tools[index].execute(args);
    const content = output?.output ?? output?.content;
    if (!Array.isArray(content)) throw new Error("invalid-result");
    parentPort.postMessage({ id, result: { output: content, isError: output.isError === true } });
  } catch {
    parentPort.postMessage({ id, failed: true });
  }
});
parentPort.postMessage({ id: 0, result: definitions });
