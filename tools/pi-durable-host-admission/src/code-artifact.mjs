import { performance } from "node:perf_hooks";
import { clearTimeout, setTimeout } from "node:timers";
import { readFileSync } from "node:fs";
import { Worker } from "node:worker_threads";
import { URL } from "node:url";
import { defineExtension, defineTool } from "@earendil-works/pi-durable";
import { artifactCache, ArtifactError, artifactFailure } from "./artifact-cache.mjs";

export const target = {
  format: "weaver-node-v1",
  harness: "pi-durable",
  harnessVersion: JSON.parse(readFileSync(new URL("../package.json", import.meta.resolve("@earendil-works/pi-durable")))).version,
  nodeVersion: process.versions.node,
  nodeModuleAbi: process.versions.modules,
  platform: process.platform + "-" + process.arch,
};

// The catalog and the runtime both check policy. A cached copy cannot grant authority.
export function codeCatalog(env = process.env, strict = false) {
  if (!env.WEAVER_ARTIFACT_APPROVALS || !env.WEAVER_ARTIFACT_CACHE_DIR ||
      !env.WEAVER_ARTIFACT_BASE_URL || target.nodeVersion !== "24.20.0") return {};
  try {
    const digests = [...new Set(readFileSync(env.WEAVER_ARTIFACT_APPROVALS, "utf8").split(/\s+/).filter(Boolean))].sort();
    if (!digests.length) return {};
    if (digests.length > 128 || !digests.every(d => /^sha256:[0-9a-f]{64}$/.test(d))) {
      throw new ArtifactError("artifact-approval-unavailable");
    }
    return { codeArtifactTarget: target, approvedCodeArtifactDigests: digests };
  } catch {
    if (strict) throw new ArtifactError("artifact-approval-unavailable");
    return {};
  }
}

function startWorker(path) {
  const worker = new Worker(new URL("./artifact-worker.mjs", import.meta.url), {
    workerData: path, env: {}, execArgv: [], stdout: true, stderr: true,
  });
  worker.stdout.resume();
  worker.stderr.resume();
  const pending = new Map();
  let sequence = 0;
  let stopped;
  function stop() {
    if (!stopped) {
      stopped = worker.terminate();
      for (const p of pending.values()) p.reject(new ArtifactError("artifact-worker-stopped"));
      pending.clear();
    }
    return stopped;
  }
  worker.on("error", stop);
  worker.on("exit", stop);
  worker.on("message", ({ id, failed, result }) => {
    const p = pending.get(id);
    if (!p) return;
    if (failed) p.reject(new ArtifactError("artifact-tool-failed"));
    else p.resolve(result);
  });
  async function call(index, args, signal) {
    if (stopped || signal?.aborted) throw new ArtifactError("artifact-worker-stopped");
    const id = sequence++;
    const timer = setTimeout(stop, id === 0 ? 10_000 : 60_000);
    signal?.addEventListener("abort", stop, { once: true });
    try {
      return await new Promise((resolve, reject) => {
        pending.set(id, { resolve, reject });
        if (id) worker.postMessage({ id, index, args });
      });
    } finally {
      clearTimeout(timer);
      pending.delete(id);
      signal?.removeEventListener("abort", stop);
    }
  }
  return { stop, call };
}

let probe;
export function artifactReady() {
  probe ??= (async () => {
    const sdk = await import("../../../packages/agent-release/lib/index.js");
    if (["normalizeCodeArtifact", "verifySnapshot", "unpackCodeArtifact"].some(key => typeof sdk[key] !== "function")) {
      throw new ArtifactError("artifact-sdk-unavailable");
    }
    const worker = startWorker(null);
    try { return await worker.call() === true; } finally { await worker.stop(); }
  })().catch(() => { probe = undefined; return false; });
  return probe;
}

let cache;

/**
 * 将 agent 的已批准工具安装到 registry，按 allowedTools 限制权限，signal 可选用于取消
 * @returns {Promise<object>} 可释放的安装句柄，加载或校验失败抛出制品异常
 */
export async function installCode(registry, agent, allowedTools, signal) {
  function checkApproval() {
    if (signal?.aborted) throw new ArtifactError("artifact-cancelled");
    if (!codeCatalog(process.env, true).approvedCodeArtifactDigests?.includes(agent.codeArtifact?.digest)) {
      throw new ArtifactError("artifact-not-approved");
    }
  }
  checkApproval();
  let snapshot;
  let worker;
  const release = async () => {
    try { await worker?.stop(); } finally { snapshot?.release(); }
  };
  try {
    const sdk = await import("../../../packages/agent-release/lib/index.js");
    const code = sdk.normalizeCodeArtifact(agent.codeArtifact);
    if (Object.entries(target).some(([k, v]) => code[k] !== v) ||
        agent.runtimeReleaseDigest !== process.env.WEAVER_RUNTIME_RELEASE_DIGEST ||
        agent.compositionId !== (process.env.WEAVER_COMPOSITION_ID ?? "pi-durable-standard")) {
      throw new ArtifactError("artifact-incompatible");
    }
    cache ??= artifactCache(process.env, sdk);
    const start = performance.now();
    snapshot = await cache.acquire(code, { compositions: [agent.compositionId], capabilities: ["pi-runtime"] });
    checkApproval();
    worker = startWorker(snapshot.path);
    const definitions = await worker.call(undefined, undefined, signal);
    checkApproval();
    const tools = definitions.map((definition, index) => {
      const { name } = definition;
      if (typeof name !== "string" || !/^[a-zA-Z0-9_-]{1,64}$/.test(name) ||
          name === "codemode" || name.startsWith("mcp__") ||
          !agent.tools.includes(name) || !allowedTools.includes(name)) {
        throw new ArtifactError("artifact-tool-not-approved");
      }
      return defineTool({
        ...definition,
        execute: (args, _api, context) => {
          checkApproval();
          return worker.call(index, args, context?.abortSignal);
        },
      });
    });
    const provided = new Set(definitions.map(tool => tool.name));
    if (provided.size !== definitions.length || allowedTools.some(name => !name.startsWith("mcp__") && !provided.has(name))) {
      throw new ArtifactError("artifact-tool-missing");
    }
    registry.install(defineExtension({ name: "weaver-code-" + code.digest.slice(7), tools }));
    return {
      release,
      evidence: { ...code, runtimeReleaseDigest: agent.runtimeReleaseDigest,
        loadMs: Math.round(performance.now() - start), cache: cache.stats() },
    };
  } catch (error) {
    await release();
    throw artifactFailure(error, "artifact-load-failed");
  }
}
