/**
 * Weaver runtime adapter surface (/runtime/v1/*) backed by a pi-durable Harness.
 *
 * One Run maps to one pi-durable submission. Conversation continuity is carried
 * by the caller's input (conversationId) and, once the control plane wires it,
 * by reusing the conversation storage. The adapter never owns model credentials.
 */
/* global fetch, setTimeout, clearTimeout, AbortController, AbortSignal, URL, queueMicrotask */
import { sharedCancellation } from "./shared-cancellation.mjs";
import http from "node:http";
import { performance } from "node:perf_hooks";
import { existsSync, lstatSync, mkdirSync, readdirSync, readFileSync, renameSync, statSync, unlinkSync, writeFileSync } from "node:fs";
import { join, resolve, sep } from "node:path";
import { randomUUID } from "node:crypto";
import { BACKGROUND_CONTEXT } from "@earendil-works/chord/context";
import { AssistantEntry, GenerationTask, Harness, createRegistry, defineExtension, hook } from "@earendil-works/pi-durable";
import { createCodemodeExtension } from "@earendil-works/pi-durable/codemode";
import { NodeExecutionEnv } from "@earendil-works/pi-durable/env/node";
import { CodemodeSandbox } from "@earendil-works/pi-codemode";
import { createModels, createProvider } from "@earendil-works/pi-ai/models";
import { deepseekProvider } from "@earendil-works/pi-ai/providers/deepseek";
import { openAICompletionsApi } from "@earendil-works/pi-ai/api/openai-completions.lazy";
import { fauxAssistantMessage, fauxProvider, fauxToolCall } from "@earendil-works/pi-ai/providers/faux";
import { openNodeSqliteStorage } from "@earendil-works/pi-durable/storage/sqlite/node";
import { openPgStorage, pgReachable, releasePgStorage, clearPgStorageHandleCache } from "./storage-pg.mjs";
import { openTurnLease, TurnLeaseBusy } from "./turn-lease.mjs";
import { startHeartbeat } from "./heartbeat.mjs";
import { createStubModels, createTranscriptFaux } from "./model.mjs";
import { admittedAgent, canonicalJson, digestOf } from "./agent.mjs";
import { artifactReady, codeCatalog, installCode, target as codeArtifactTarget } from "./code-artifact.mjs";
import { ArtifactError } from "./artifact-cache.mjs";
import { collectArtifacts } from "./artifacts.mjs";
import { validate } from "./schema-lite.mjs";
import { redactCredentials, sanitize } from "./sanitize.mjs";
import { buildLookupDenyIndex, lookupWeaverBoundaryDeny, registerMcpTools, toolAuditPayload } from "./mcp.mjs";

const PORT = Number(process.env.PORT ?? 8092);
const PLATFORM_TOKEN = process.env.WEAVER_PLATFORM_TOKEN ?? "";
/** Where heartbeats go; absent keeps the host silent (and the console shows it offline). */
const PLATFORM_URL = process.env.WEAVER_PLATFORM_URL ?? "";
const BIND_HOST = process.env.WEAVER_BIND_HOST ?? "127.0.0.1";
const RUNTIME_ID = process.env.WEAVER_RUNTIME_ID ?? "";
/** Identifies this process as the lease owner; unique per replica, stable for its lifetime. */
const HOST_ID = `${RUNTIME_ID || "host"}:${process.pid}:${randomUUID().slice(0, 8)}`;
/** Optional shared journal; absent keeps the pod-local SQLite file. */
const STORAGE_URL = process.env.WEAVER_STORAGE_URL?.trim() || "";

const DATA_DIR = process.env.WEAVER_DATA_DIR ?? "./data";
const MODEL_MODE = process.env.WEAVER_MODEL_MODE ?? "faux";
const ctx = BACKGROUND_CONTEXT;

mkdirSync(DATA_DIR, { recursive: true });
const RUNS_DIR = `${DATA_DIR}/runs`;
mkdirSync(RUNS_DIR, { recursive: true });
const FAUX_DELAY_MS = Number(process.env.WEAVER_FAUX_DELAY_MS ?? 0);
const RELEASE_DIGEST = process.env.WEAVER_RUNTIME_RELEASE_DIGEST ?? null;
const LINEAGE_PATH = join(DATA_DIR, "host-lineage.json");
/** Optional pod address for app sticky；缺省时平台仍走 Service。 */
const POD_IP = process.env.WEAVER_POD_IP?.trim() || "";
const POD_PORT = Number(process.env.PORT ?? 8092);
const REPLICA_ENDPOINT = POD_IP ? `http://${POD_IP}:${POD_PORT}` : "";

/**
 * 把权威 lineage 落本地 emptyDir；scale→0 后文件会丢，靠平台投影 hydrate。
 *
 * @param {string} hostStateLineageId
 */
function persistHostLineage(hostStateLineageId) {
  mkdirSync(DATA_DIR, { recursive: true });
  writeFileSync(LINEAGE_PATH, JSON.stringify({ hostStateLineageId }));
}

// The local file and environment are seeds only. A host connected to Weaver
// must confirm the canonical value before opening the listener, on every boot.
async function resolveHostLineage() {
  let seed;
  try {
    seed = JSON.parse(readFileSync(LINEAGE_PATH, "utf8")).hostStateLineageId;
  } catch {
    // A fresh emptyDir has no local projection.
  }
  seed ||= process.env.WEAVER_HOST_LINEAGE_ID?.trim();
  if (!PLATFORM_URL) {
    if (rolloutToken) throw new Error("protected-rollout-requires-platform");
    const standalone = seed || randomUUID();
    persistHostLineage(standalone);
    return standalone;
  }
  if (!RUNTIME_ID || !PLATFORM_TOKEN) throw new Error("lineage-platform-identity-missing");
  const base = `${PLATFORM_URL.replace(/\/$/, "")}/internal/v1/runtimes/${RUNTIME_ID}/host-lineage`;
  const headers = {
    authorization: `Bearer ${PLATFORM_TOKEN}`,
    "content-type": "application/json",
    "x-weaver-runtime-id": RUNTIME_ID,
  };
  const proposed = UUID.test(seed ?? "") ? seed : randomUUID();
  let delay = 250;
  for (;;) {
    let canonical;
    try {
      let response = await fetch(base, { headers, redirect: "error", signal: AbortSignal.timeout(5000) });
      if (response.status === 404) {
        await response.body?.cancel();
        response = await fetch(base, {
          method: "POST", headers, redirect: "error", signal: AbortSignal.timeout(5000),
          body: JSON.stringify({ hostStateLineageId: proposed }),
        });
      }
      if (response.ok) {
        const value = (await response.json())?.hostStateLineageId;
        if (typeof value === "string" && UUID.test(value)) canonical = value;
      } else {
        await response.body?.cancel();
      }
    } catch {
      // Retry timeouts, invalid replies and lost registration acknowledgements.
    }
    if (canonical) {
      persistHostLineage(canonical);
      return canonical;
    }
    console.warn(JSON.stringify({ lineage: "awaiting-platform", retryMs: delay }));
    await new Promise(resolve => setTimeout(resolve, delay));
    delay = Math.min(delay * 2, 5000);
  }
}

/** Single source for catalog publication, rollout checks and admission. */
function composition(catalog = {}) {
  return {
    runtimeReleaseDigest: RELEASE_DIGEST,
    compositionId: process.env.WEAVER_COMPOSITION_ID ?? "pi-durable-standard",
    ...catalog,
    tools: installedAgentTools(),
    requiredTools: installedAgentTools(),
    policies: [{
      policyId: process.env.WEAVER_POLICY_ID ?? "pi-durable-standard",
      policyVersion: Number(process.env.WEAVER_POLICY_VERSION ?? "1"),
      timeoutMs: Number(process.env.WEAVER_POLICY_TIMEOUT_MS ?? "120000"),
      maxOutputTokens: Number(process.env.WEAVER_POLICY_MAX_OUTPUT_TOKENS ?? "4096"),
    }],
    publicationMode: "declarative",
  };
}

function currentPolicy(binding) {
  const current = composition();
  const policy = binding.policy;
  const limit = current.policies[0];
  return binding.runtimeReleaseDigest === current.runtimeReleaseDigest &&
    binding.compositionId === current.compositionId &&
    policy?.policyId === limit.policyId && policy.policyVersion === limit.policyVersion &&
    ["timeoutMs", "maxOutputTokens"].every(key => Number.isSafeInteger(policy[key]) &&
      policy[key] > 0 && Number.isSafeInteger(limit[key]) && policy[key] <= limit[key]);
}

function currentTools(tools) {
  const current = composition();
  return Array.isArray(tools) && tools.every(tool => current.tools.includes(tool)) &&
    current.requiredTools.every(tool => tools.includes(tool));
}

function validateAdmissionBundle(bundle) {
  if (!bundle || typeof bundle !== "object" || Array.isArray(bundle)) return "bundle";
  const required = ["schemaVersion", "runtimeId", "deploymentRevisionId", "agentVersionId", "artifact",
    "artifactDocumentCanonical", "runtimeReleaseDigest", "compositionId", "policy",
    "expectedHostStateLineageId", "requestDigest"];
  for (const field of required) if (bundle[field] === undefined || bundle[field] === null) return field;
  if (bundle.schemaVersion !== 1) return "schemaVersion";
  if (bundle.runtimeId !== RUNTIME_ID) return "runtimeId";
  if (bundle.expectedHostStateLineageId !== HOST_LINEAGE) return "expectedHostStateLineageId";
  if (typeof bundle.artifactDocumentCanonical !== "string" || bundle.artifactDocumentCanonical.length === 0) {
    return "artifactDocumentCanonical";
  }
  return null;
}

/**
 * The receipt is the bundle's identity with this host's lineage and admission time: the platform
 * compares it field by field, so it must not drop or add anything else.
 */
function admissionReceipt(bundle) {
  const receipt = { ...bundle };
  delete receipt.artifactDocumentCanonical;
  receipt.hostStateLineageId = receipt.expectedHostStateLineageId;
  delete receipt.expectedHostStateLineageId;
  receipt.admittedAt = new Date().toISOString();
  return receipt;
}

const admissionDir = join(DATA_DIR, PLATFORM_URL || STORAGE_URL ? "confirmed-admissions" : "admissions");

function admissionPath(revisionId) {
  return join(admissionDir, `${revisionId}.json`);
}

/**
 * 本地 emptyDir 仅作热缓存；权威在平台 PG 投影（Intent R1）
 *
 * @param {string} revisionId
 * @param {object} receipt
 */
function persistAdmissionLocal(revisionId, receipt) {
  try {
    mkdirSync(admissionDir, { recursive: true });
    writeFileSync(admissionPath(revisionId), JSON.stringify(receipt));
    return true;
  } catch {
    console.error("admission-cache-unavailable");
    return false;
  }
}

// Only a successful platform round trip can populate the shared-mode cache.
// Older "admissions" files may have been written after a failed registration.
async function registerAdmissionReceipt(revisionId, receipt) {
  if (!PLATFORM_URL) return STORAGE_URL ? null : receipt;
  if (!RUNTIME_ID || !PLATFORM_TOKEN) return null;
  const base = `${PLATFORM_URL.replace(/\/$/, "")}/internal/v1/runtimes/${RUNTIME_ID}/admission-receipts/${revisionId}`;
  try {
    const response = await fetch(base, {
      method: "POST", redirect: "error", signal: globalThis.AbortSignal.timeout(5000),
      headers: {
        authorization: `Bearer ${PLATFORM_TOKEN}`,
        "content-type": "application/json",
        "x-weaver-runtime-id": RUNTIME_ID,
      },
      body: JSON.stringify({ receiptCanonical: JSON.stringify(receipt), admittedAt: receipt.admittedAt }),
    });
    if (!response.ok) return null;
    const body = await response.json();
    if (typeof body?.receiptCanonical !== "string") return null;
    const stored = JSON.parse(body.receiptCanonical);
    // First writer wins. A retry may have proposed a different timestamp.
    if (typeof stored?.admittedAt !== "string" || new Date(stored.admittedAt).toISOString() !== stored.admittedAt ||
        canonicalJson(stored) !== canonicalJson({ ...receipt, admittedAt: stored.admittedAt })) return null;
    return stored;
  } catch {
    return null;
  }
}

/**
 * 从平台 hydrate 回执（本地缺失时）；写回 emptyDir 缓存
 *
 * @param {string} revisionId
 * @returns {Promise<object|null>}
 */
async function hydrateAdmissionReceipt(revisionId) {
  if (!PLATFORM_URL || !RUNTIME_ID || !PLATFORM_TOKEN) return null;
  const base = `${PLATFORM_URL.replace(/\/$/, "")}/internal/v1/runtimes/${RUNTIME_ID}/admission-receipts/${revisionId}`;
  try {
    const response = await fetch(base, {
      redirect: "error", signal: globalThis.AbortSignal.timeout(4000),
      headers: {
        authorization: `Bearer ${PLATFORM_TOKEN}`,
        "x-weaver-runtime-id": RUNTIME_ID,
      },
    });
    if (!response.ok) return null;
    const body = await response.json();
    if (typeof body?.receiptCanonical !== "string" || body.receiptCanonical.length === 0) return null;
    const receipt = JSON.parse(body.receiptCanonical);
    if (receipt?.runtimeId !== RUNTIME_ID || receipt.deploymentRevisionId !== revisionId ||
        receipt.hostStateLineageId !== HOST_LINEAGE) return null;
    persistAdmissionLocal(revisionId, receipt);
    return receipt;
  } catch {
    return null;
  }
}

/**
 * 持久化准入回执：本地缓存 + 平台权威投影
 *
 * @param {string} revisionId
 * @param {object} receipt
 * @returns {Promise<object|null>} 权威回执，登记失败返回 null
 */
async function persistAdmission(revisionId, receipt) {
  const canonical = await registerAdmissionReceipt(revisionId, receipt);
  if (!canonical) return null;
  if (!persistAdmissionLocal(revisionId, canonical) && !PLATFORM_URL) return null;
  return canonical;
}

/**
 * 读取准入回执：本地 → 平台 hydrate
 *
 * @param {string} revisionId
 * @returns {Promise<object|null>}
 */
async function readAdmission(revisionId) {
  try {
    return JSON.parse(readFileSync(admissionPath(revisionId), "utf8"));
  } catch {
    return hydrateAdmissionReceipt(revisionId);
  }
}

/** Tools this host can offer outside an agent's own declaration; none are prebuilt today. */
/**
 * 本 host catalog 声明的预置能力。默认空数组。
 * 本地演示可通过 WEAVER_COMPOSITION_TOOLS 显式写入受信工具名。
 *
 * @returns {string[]} 已排序的工具名；未配置时为空
 */
function installedAgentTools() {
  const raw = process.env.WEAVER_COMPOSITION_TOOLS ?? "";
  if (!raw.trim()) return [];
  const unique = [...new Set(raw.split(",").map((item) => item.trim()).filter(Boolean))];
  unique.sort((left, right) => (left < right ? -1 : left > right ? 1 : 0));
  return unique;
}

/** Agents pre-installed on this host. The declarative publication path needs none. */
function installedAgents() {
  return [];
}
/** starting until recovery completes, then ready; draining rejects new work but keeps results. */
let readiness = "starting";

const runs = new Map();

/**
 * 202 接受体：附带 replica 身份供平台 sticky 钉住
 *
 * @param {string} runId
 * @param {string} executionIdValue
 */
function acceptBody(runId, executionIdValue) {
  const body = {
    runId,
    sessionId: executionIdValue,
    executionId: executionIdValue,
    acceptedAt: new Date().toISOString(),
    replicaId: HOST_ID,
  };
  if (REPLICA_ENDPOINT) body.replicaEndpoint = REPLICA_ENDPOINT;
  return body;
}

// Only the specific pre-accept rejection can be retried. This process cannot
// attest to earlier attempts on other replicas; the dispatcher owns that fence.
function rejectBeforeAccept(res, body, reason) {
  if (body && typeof body.runId === "string" && UUID.test(body.runId) &&
      !runs.has(body.runId) && !validateSubmit(body)) {
    try {
      lstatSync(metadataPath(body.runId));
    } catch (error) {
      if (error.code === "ENOENT") res.setHeader("X-Weaver-Run-Not-Accepted", body.runId);
    }
  }
  return send(res, 503, reason);
}

function send(res, status, body) {
  const text = JSON.stringify(body);
  res.writeHead(status, { "content-type": "application/json", "content-length": Buffer.byteLength(text) });
  res.end(text);
}

async function readJson(req, limit = 4 * 1024 * 1024) {
  const chunks = [];
  let size = 0;
  for await (const chunk of req) {
    size += chunk.length;
    if (size > limit) throw new Error("body-too-large");
    chunks.push(chunk);
  }
  return JSON.parse(Buffer.concat(chunks).toString("utf8"));
}

function metadataPath(runId) {
  return `${RUNS_DIR}/${runId}.json`;
}

/** 持久化恢复点；入参为已分配 ID 的 Run，无返回值，写入失败向调用方抛出 */
function persist(run) {
  const target = metadataPath(run.runId);
  const temp = target + ".tmp";
  writeFileSync(temp, JSON.stringify({
    runId: run.runId,
    callbackBaseUrl: run.callbackBaseUrl,
    input: run.input,
    conversationId: run.conversationId ?? null,
    mcpServers: run.mcpServers,
    cancelled: run.status === "cancelled",
    ...(run.status === "cancelled" && !run.result ? {
      pendingCancellation: { events: run.events, flushed: run.flushed ?? 0 },
    } : {}),
    agent: run.agent ?? null,
    agentVersionId: run.agentVersionId ?? null,
    artifactDigest: run.artifactDigest ?? null,
    deploymentRevisionId: run.deploymentRevisionId ?? null,
    resultSent: run.resultSent === true,
    ...(!run.result && run.events.length ? { callbackProgress: { events: run.events, flushed: run.flushed } } : {}),
    ...(run.candidate ? {
      pendingCheck: { candidate: run.candidate, events: run.events, flushed: run.flushed },
    } : {}),
    completed: run.status === "succeeded" || run.status === "failed" || run.status === "cancelled",
    ...(run.result && !run.resultSent ? {
      pendingDelivery: { events: run.events, flushed: run.flushed, result: run.result },
    } : {}),
  }), { mode: 0o600, flush: true });
  renameSync(temp, target);
}

function executionId(runId) {
  return `pi-durable-${runId}`;
}

function appendEvent(run, type, payload) {
  run.events.push({
    runId: run.runId,
    sessionId: run.executionId,
    cursor: run.events.length,
    type,
    occurredAt: new Date().toISOString(),
    payload,
  });
}

class RejectedCallback extends Error {}

/** Delivers one callback with bounded exponential retry; 4xx (except 429) is terminal. */
async function postJson(url, body, attempts = 5) {
  let lastError;
  for (let attempt = 0; attempt < attempts; attempt += 1) {
    try {
      const res = await fetch(url, {
        method: "POST",
        headers: {
          "content-type": "application/json",
          authorization: `Bearer ${PLATFORM_TOKEN}`,
          ...(RUNTIME_ID ? { "x-weaver-runtime-id": RUNTIME_ID } : {}),
        },
        body: JSON.stringify(body),
        signal: globalThis.AbortSignal.timeout(5_000),
      });
      await res.body?.cancel().catch(() => {});
      if (res.ok) return;
      lastError = new Error(`callback ${res.status}`);
      if (res.status >= 400 && res.status < 500 && res.status !== 408 && res.status !== 429) {
        lastError = new RejectedCallback(lastError.message);
        break;
      }
    } catch (failure) {
      lastError = failure;
    }
    if (attempt + 1 < attempts) await new Promise((resolve) => setTimeout(resolve, Math.min(3000, 200 * 2 ** attempt)));
  }
  throw lastError ?? new Error("callback failed");
}

/**
 * Model selection. `faux` scripts a real pi-ai provider pipeline locally:
 * one codemode call into the first bridged MCP tool, then a final answer.
 * `stub` is the plain Models stub. A production host must bind a real
 * host-owned Models port instead (`real`).
 */
function buildModels(mcpToolCount) {
  if (MODEL_MODE === "real") {
    // Real vendor: the provider factory reads DEEPSEEK_API_KEY from the host environment.
    // Credentials never enter a Run payload; only the model reference does.
    if (!process.env.DEEPSEEK_API_KEY) throw new Error("DEEPSEEK_API_KEY is required in real mode");
    const models = createModels();
    models.setProvider(deepseekProvider());
    const modelId = process.env.WEAVER_MODEL_ID ?? "deepseek-flash";
    if (!models.getModel("deepseek", modelId)) throw new Error(`unknown deepseek model ${modelId}`);
    return { models, modelRef: { provider: "deepseek", modelId } };
  }
  if (MODEL_MODE === "transcript") {
    return createTranscriptFaux(process.env.WEAVER_FAUX_TRANSCRIPT_DIR);
  }
  if (MODEL_MODE === "loopback") {
    // Real HTTP provider path against a local OpenAI-compatible server. This
    // exercises pi-ai's request building and SSE parsing without a vendor key.
    const baseUrl = process.env.WEAVER_LOOPBACK_BASE_URL;
    if (!baseUrl) throw new Error("WEAVER_LOOPBACK_BASE_URL is required in loopback mode");
    const model = {
      id: "loopback-1",
      name: "Loopback",
      api: "openai-completions",
      baseUrl,
      provider: "loopback",
      reasoning: false,
      input: ["text"],
      cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
      contextWindow: 128000,
      maxTokens: 4096,
    };
    const provider = createProvider({
      id: "loopback",
      name: "Loopback",
      baseUrl,
      auth: {
        apiKey: {
          name: "Loopback key",
          resolve: async () => ({ auth: { apiKey: "loopback" }, source: "loopback" }),
        },
      },
      models: [model],
      api: openAICompletionsApi(),
    });
    const models = createModels();
    models.setProvider(provider);
    return { models, modelRef: { provider: "loopback", modelId: "loopback-1" } };
  }
  if (MODEL_MODE === "stub") {
    return { models: createStubModels(), modelRef: { provider: "stub", modelId: "stub-1" } };
  }
  if (MODEL_MODE === "faux") {
    const faux = fauxProvider();
    const models = createModels();
    models.setProvider(faux.provider);
    const model = faux.getModel();
    // A non-zero delay lets a restart happen while the run is still live.
    const delayed = (message) => FAUX_DELAY_MS > 0
      ? async () => {
          await new Promise((resolve) => setTimeout(resolve, FAUX_DELAY_MS));
          return message;
        }
      : message;
    if (mcpToolCount > 0) {
      faux.setResponses([
        delayed(fauxAssistantMessage([fauxToolCall("codemode", {
          code: 'const r = await tools.mcp__fake__get_summary({});\nreturn typeof r === "string" ? r : JSON.stringify(r);',
        })], { stopReason: "toolUse" })),
        delayed(fauxAssistantMessage("faux final answer")),
      ]);
    } else {
      faux.setResponses([delayed(fauxAssistantMessage("faux final answer"))]);
    }
    return { models, modelRef: { provider: model.provider, modelId: model.id } };
  }
  throw new Error("WEAVER_MODEL_MODE=real requires a host-owned Models port");
}

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const DIGEST = /^sha256:[a-f0-9]{64}$/;

/** Returns the first invalid field name, or null when the submit body is admissible. */
function validateSubmit(body) {
  if (!body || typeof body !== "object" || Array.isArray(body)) return "body";
  for (const field of ["runId", "deploymentRevisionId", "agentVersionId"]) {
    if (typeof body[field] !== "string" || !UUID.test(body[field])) return field;
  }
  if (body.runtimeId !== undefined && (typeof body.runtimeId !== "string" || !UUID.test(body.runtimeId))) {
    return "runtimeId";
  }
  const artifact = body.artifact;
  if (!artifact || typeof artifact !== "object") return "artifact";
  if (typeof artifact.uri !== "string" || artifact.uri.length === 0 || artifact.uri.length > 2048) return "artifact.uri";
  if (typeof artifact.digest !== "string" || !DIGEST.test(artifact.digest)) return "artifact.digest";
  if (!artifact.manifest || typeof artifact.manifest !== "object") return "artifact.manifest";
  if (body.agent !== undefined) {
    if (!body.agent || typeof body.agent !== "object" || Array.isArray(body.agent)) return "agent";
    if (Object.keys(body.agent).some((key) => !["documentCanonical", "codeArtifactDigest"].includes(key))) return "agent.keys";
    if (typeof body.agent.documentCanonical !== "string" || body.agent.documentCanonical.length === 0
            || Buffer.byteLength(body.agent.documentCanonical, "utf8") > 4 * 1024 * 1024) {
      return "agent.documentCanonical";
    }
    // Older Hosts reject this sibling, so a rolling update cannot silently drop code.
    try {
      const doc = JSON.parse(body.agent.documentCanonical);
      if (Object.hasOwn(doc, "codeArtifact")) {
        if (!DIGEST.test(body.agent.codeArtifactDigest ?? "") || body.agent.codeArtifactDigest !== doc.codeArtifact?.digest) {
          return "agent.codeArtifactDigest";
        }
        if (canonicalJson(doc) !== body.agent.documentCanonical || digestOf(doc) !== artifact.digest) {
          return "agent.documentCanonical";
        }
      } else if (Object.hasOwn(body.agent, "codeArtifactDigest")) return "agent.codeArtifactDigest";
    } catch {
      return "agent.documentCanonical";
    }
  }
  if (body.input === undefined || body.input === null) return "input";
  // conversationId selects a storage file, so it must be a UUID and never a path.
  for (const candidate of [body.conversationId, STORAGE_URL || body.agent ? undefined : body.input?.conversationId]) {
    if (candidate !== undefined && (typeof candidate !== "string" || !UUID.test(candidate))) {
      return "conversationId";
    }
  }
  if (typeof body.callbackBaseUrl !== "string" || !/^https?:\/\//i.test(body.callbackBaseUrl)) return "callbackBaseUrl";
  if (body.mcpServers !== undefined) {
    if (!Array.isArray(body.mcpServers) || body.mcpServers.length > 32) return "mcpServers";
    for (let index = 0; index < body.mcpServers.length; index += 1) {
      const invalid = validateRemoteMcpServer(body.mcpServers[index]);
      if (invalid) return `mcpServers[${index}].${invalid}`;
    }
  }
  return null;
}

const REMOTE_MCP_ID = /^[a-zA-Z0-9][a-zA-Z0-9._:@/-]{0,127}$/;
const MAX_AUTH_HEADERS = 32;
/** Headers the dispatch may never set: they are the connection's or ours. */
const RESERVED_HEADERS = new Set(["authorization", "host", "content-length", "connection", "transfer-encoding", "upgrade", "te", "x-weaver-run-id"]);
const SECRET_REF = /^[a-z0-9][a-z0-9._/-]{0,127}$/;
const REMOTE_MCP_KEYS = new Set(["id", "transport", "url", "auth", "toolAllowlist"]);
const AUTH_KEYS = new Set(["mode", "secretRef", "headers"]);

/**
 * Validates one mcpServers entry against RuntimeRemoteMcpServer. The host does not
 * invent its own shape: a runtime that accepted something the contract forbids would
 * hide a broken dispatch until the tool call failed at run time.
 *
 * Returns the first invalid field name relative to the entry, or null.
 */
function validateRemoteMcpServer(server) {
  if (!server || typeof server !== "object" || Array.isArray(server)) return "self";
  if (Object.keys(server).some((key) => !REMOTE_MCP_KEYS.has(key))) return "keys";
  if (typeof server.id !== "string" || !REMOTE_MCP_ID.test(server.id)) return "id";
  if (server.transport !== "streamable-http") return "transport";
  if (typeof server.url !== "string" || !/^https?:\/\//i.test(server.url) || server.url.length > 2048) return "url";
  const auth = server.auth;
  if (!auth || typeof auth !== "object" || Array.isArray(auth)) return "auth";
  if (Object.keys(auth).some((key) => !AUTH_KEYS.has(key))) return "auth.keys";
  if (auth.mode !== undefined && auth.mode !== "none") return "auth.mode";
  if (auth.secretRef !== undefined && (typeof auth.secretRef !== "string" || !SECRET_REF.test(auth.secretRef))) return "auth.secretRef";
  if (auth.headers !== undefined) {
    if (!auth.headers || typeof auth.headers !== "object" || Array.isArray(auth.headers)) return "auth.headers";
    if (Object.keys(auth.headers).length > MAX_AUTH_HEADERS) return "auth.headers";
    for (const [name, value] of Object.entries(auth.headers)) {
      if (!/^[A-Za-z0-9-]{1,64}$/.test(name) || typeof value !== "string" || value.length === 0 || value.length > 1024) {
        return "auth.headers";
      }
      // A Run payload must not be able to set the transport or override our own bearer.
      if (RESERVED_HEADERS.has(name.toLowerCase())) return "auth.headers";
    }
  }
  if (auth.secretRef && !process.env[`WEAVER_MCP_SECRET_${auth.secretRef.toUpperCase().replace(/[^A-Z0-9]/g, "_")}`]) {
    // The host owns the secret; failing at submit beats failing halfway through a run.
    return "auth.secretRef";
  }
  if (!Array.isArray(server.toolAllowlist) || server.toolAllowlist.length > 128) return "toolAllowlist";
  if (server.toolAllowlist.some((tool) => typeof tool !== "string" || !REMOTE_MCP_ID.test(tool))) return "toolAllowlist";
  return null;
}

function textInput(input) {
  if (typeof input === "string") return input;
  if (input && typeof input.message === "string") return input.message;
  return JSON.stringify(input ?? {});
}

/**
 * Normalises the model usage recorded on the assistant entry to the adapter's
 * usage shape. A runtime that cannot meter simply omits the field.
 */
function usageOf(entry) {
  const messages = Array.isArray(entry?.model) ? entry.model : [];
  const assistant = [...messages].reverse().find((message) => message?.role === "assistant");
  const usage = assistant?.usage;
  if (!usage) return null;
  const inputTokens = Number(usage.input ?? 0);
  const outputTokens = Number(usage.output ?? 0);
  if (!Number.isFinite(inputTokens) || !Number.isFinite(outputTokens)) return null;
  const normalised = {
    inputTokens: Math.max(0, Math.trunc(inputTokens)),
    outputTokens: Math.max(0, Math.trunc(outputTokens)),
  };
  for (const [from, to] of [["cacheRead", "cacheReadTokens"], ["cacheWrite", "cacheWriteTokens"], ["totalTokens", "totalTokens"]]) {
    const value = Number(usage[from]);
    if (Number.isFinite(value) && value >= 0) normalised[to] = Math.trunc(value);
  }
  const cost = Number(usage.cost?.total);
  if (Number.isFinite(cost) && cost >= 0) normalised.costUsd = cost;
  if (assistant.model) normalised.modelId = String(assistant.model);
  return normalised;
}

function answerText(entry) {
  const messages = Array.isArray(entry?.model) ? entry.model : [];
  const answer = messages.find((message) => message?.role === "assistant");
  const content = answer?.content;
  if (!Array.isArray(content)) return undefined;
  return content.filter((item) => item.type === "text").map((item) => item.text).join("\n");
}

function applySavedCompletion(run, saved) {
  Object.assign(run, saved, { status: saved.result.outcome });
  run.reusedCompletion = true;
}

function localRunRecord(runId) {
  const live = runs.get(runId);
  if (live) return live;
  try {
    lstatSync(metadataPath(runId));
    return { runId, executionId: executionId(runId) };
  } catch (error) {
    if (error.code === "ENOENT") return null;
    throw error;
  }
}

/**
 * Takes this conversation's turn, or reuses another replica's terminal envelope.
 * A waiter must not mint a failed result: the holder still has to finish setup and the
 * model budget after it acquires, so a wait bounded by policy.timeoutMs is too short.
 * The lease itself outlives the budget by a margin so a long turn is not stolen mid-flight;
 * a replica that dies leaves an expiry behind instead of a permanent lock.
 */
async function takeTurnLease(run, prefix) {
  const lease = await openTurnLease(STORAGE_URL);
  let owned = false;
  try {
    for (;;) {
      const saved = await cancellations?.completion(run.runId);
      if (saved?.result) {
        applySavedCompletion(run, saved);
        return false;
      }
      try {
        // Short slices so a waiter notices the holder's checkpoint without waiting out
        // the admitted budget. Heartbeat still covers a dead replica within one expiry.
        const release = await lease.acquire(prefix, HOST_ID,
          { waitMs: 1_000, ttlMs: 45_000, heartbeatMs: 15_000 });
        const again = await cancellations?.completion(run.runId);
        if (again?.result) {
          applySavedCompletion(run, again);
          await release().catch(() => {});
          return false;
        }
        owned = true;
        run.releaseTurn = async () => { try { await release(); } finally { await lease.close(); } };
        return true;
      } catch (error) {
        if (!(error instanceof TurnLeaseBusy)) throw error;
        if (run.status === "cancelled") await cancellations?.request(run.runId).catch(() => {});
      }
    }
  } finally {
    if (!owned) await lease.close().catch(() => {});
  }
}

/**
 * Namespaces one conversation inside the shared journal.
 *
 * The storage core accepts a schema prefix, so a conversation id becomes a namespace instead of a
 * file. A UUID is not a valid SQL identifier, hence the hex form; the prefix rule (`c_` + hex) is
 * checked by the storage core itself as well.
 */
function conversationPrefix(conversationId) {
  return `c_${String(conversationId).replaceAll("-", "").toLowerCase()}`;
}

const BUDGET_EXCEEDED = Symbol("budget-exceeded");

/** Waits for the submission, or for the admitted policy's deadline, whichever comes first. */
async function waitWithinBudget(submission, policy, ctx) {
  if (!policy || !Number.isFinite(Number(policy.timeoutMs)) || Number(policy.timeoutMs) <= 0) {
    return submission.wait(ctx);
  }
  const timeoutMs = Number(policy.timeoutMs);
  let timer;
  const deadline = new Promise((resolve) => {
    timer = setTimeout(() => resolve(BUDGET_EXCEEDED), timeoutMs);
  });
  try {
    return await Promise.race([submission.wait(ctx), deadline]);
  } finally {
    clearTimeout(timer);
  }
}

/**
 * 在 Generation 收到模型 structured toolCall 之后、按 offered 集合分发之前判定。
 * 查找表来自 Host 内存 lookup，不读可回读 scope。只有唯一可证明的
 * 已列出未注册限定名才写 host-attempted deny；未知名与冲突名保持 tool_unavailable。
 * 事件只记这一次拒绝，不附带整份隐藏清单。不 await flush。
 *
 * @param {object} registry pi-durable registry
 * @param {object} run 当前 Run
 * @param {object|undefined} lookupAdmission Host 内存过滤索引
 * @returns {void}
 */
function installWeaverLookupAdmission(registry, run, lookupAdmission) {
  const index = buildLookupDenyIndex(lookupAdmission);
  const registeredQualified = new Set(lookupAdmission?.registeredQualified ?? []);
  registry.install(defineExtension({
    name: "weaver-tool-lookup-admission",
    hooks: [
      hook(GenerationTask, {
        afterResponse: (message) => {
          const calls = Array.isArray(message?.content) ? message.content : [];
          for (let offset = 0; offset < calls.length; offset += 1) {
            const block = calls[offset];
            if (block?.type !== "toolCall") continue;
            // offered 集合此处拿不到同步快照；已注册限定名足以排除会落到已放行工具的冲突名
            const judged = lookupWeaverBoundaryDeny(block.name, index, { registeredQualified });
            if (!judged) continue;
            run.lookupDenySeen ??= new Set();
            const key = block.id ? `id:${block.id}` : `idx:${offset}:${block.name}`;
            if (run.lookupDenySeen.has(key)) continue;
            run.lookupDenySeen.add(key);
            appendEvent(run, "tool.authorization.denied", toolAuditPayload(
              "deny",
              judged.serverId,
              judged.toolName,
              judged.reason,
              { seam: "model-offered-lookup" },
            ));
            flush(run).catch(() => {});
          }
        },
      }),
    ],
  }));
}

const inFlight = new Set();

// The rollout barrier stops new submissions before Kubernetes can select an old
// replica for deletion. Keep health and the heartbeat alive for the duration:
// taking every replica out of Service would also break cancellation and probes.
const rolloutToken = process.env.RUNTIME_DRAIN_TOKEN;
let barrier;
function admissionBlocked() {
  return readiness !== "ready" || (barrier && performance.now() < barrier.expires);
}

async function rolloutDrain(req, res) {
  if (!rolloutToken || rolloutToken === PLATFORM_TOKEN || req.headers.authorization !== "Bearer " + rolloutToken) {
    return send(res, 403, { code: "drain-denied" });
  }
  const body = await readJson(req, 1024).catch(() => null);
  if (body?.runtimeId !== RUNTIME_ID || !UUID.test(body?.owner ?? "") ||
      !["hold", "seal", "release", "status"].includes(body?.action)) {
    return send(res, 422, { code: "drain-invalid" });
  }
  if (body.action === "status") {
    const reachable = STORAGE_URL && await pgReachable(STORAGE_URL);
    const catalog = codeCatalog();
    const accepting = Boolean(PLATFORM_URL && reachable && !admissionBlocked() &&
      DIGEST.test(RELEASE_DIGEST ?? "") && (!process.env.WEAVER_ARTIFACT_APPROVALS || (catalog.codeArtifactTarget && await artifactReady())));
    return send(res, accepting ? 200 : 503, {
      runtimeId: RUNTIME_ID, accepting, hostStateLineageId: HOST_LINEAGE,
      runtimeReleaseDigest: RELEASE_DIGEST, codeArtifactTarget,
      compositionId: process.env.WEAVER_COMPOSITION_ID ?? "pi-durable-standard",
      compositionDigest: digestOf(composition(catalog)),
      approvalDigest: digestOf(catalog.approvedCodeArtifactDigests ?? []),
    });
  }
  const now = performance.now();
  if (barrier && barrier.expires > now && barrier.owner !== body.owner) {
    return send(res, 409, { code: "drain-owned" });
  }
  if (body.action === "release") {
    barrier = undefined;
    return send(res, 200, { released: true });
  }
  if (readiness !== "ready" || !STORAGE_URL) return send(res, 503, { code: "drain-unavailable" });
  if (body.action === "seal" && (!barrier || barrier.expires <= now)) {
    return send(res, 409, { code: "drain-expired" });
  }
  const sealed = body.action === "seal" || barrier?.expires === Infinity;
  barrier = { owner: body.owner, expires: sealed ? Infinity : now + 60_000 };
  // Include queued work and undelivered terminal callbacks even after execute returns.
  const busy = hasPendingWork();
  return send(res, 200, { owner: barrier.owner, runtimeId: RUNTIME_ID, instance: HOST_ID, busy });
}
function requireActive(run) {
  if (run.status === "cancelled") throw new Error("run-cancelled");
}

async function cancelLocal(id) {
  const run = runs.get(id);
  if (!run || run.resultSent || (run.result && run.status !== "cancelled")) return;
  run.status = "cancelled";
  run.cancellation?.abort();
  let writeError;
  if (!run.cancelPersisted) {
    try {
      persist(run);
      run.cancelPersisted = true;
    } catch (error) { writeError = error; }
  }
  if (run.submission) {
    run.abortAttempt ??= Promise.resolve().then(() => run.submission.abort(ctx))
      .catch(error => { run.abortAttempt = undefined; throw error; });
    await run.abortAttempt;
  }
  if (writeError) throw writeError;
}

const cancellations = STORAGE_URL && RUNTIME_ID
  ? sharedCancellation(STORAGE_URL, RUNTIME_ID, inFlight, cancelLocal) : null;

/**
 * 先保存候选结果，再核对跨副本取消；故障期间保持在途，避免排空或重复执行工具
 * @param {object} run 已产生候选结果的非空执行记录
 * @returns {Promise<void>} 临时故障内部重试，确认取消时抛出取消异常交由执行入口收尾
 */
async function reconcileResult(run) {
  for (;;) {
    try {
      persist(run);
      await cancellations?.check([run.runId]);
      break;
    } catch {
      console.error(JSON.stringify({ runId: run.runId, code: "RESULT_CHECK_UNAVAILABLE" }));
      await new Promise(resolve => setTimeout(resolve, 1000));
    }
  }
  const result = run.candidate;
  delete run.candidate;
  requireActive(run);
  run.result = result;
  run.status = result.outcome;
  appendEvent(run, run.status === "succeeded" ? "run.completed" : "run.failed", { status: run.status });
}

/** 执行或恢复非空 Run；返回 Promise<void>，执行异常转换为终态回调 */
async function execute(run) {
  inFlight.add(run.runId);
  run.cancellation = new AbortController();
  let codeHandle;
  let ownedTurn = false;
  try {
    // 已结算的模型不再提交，重启后只恢复取消核对
    if (run.candidate) {
      await reconcileResult(run);
      return;
    }
    await cancellations?.check([run.runId]);
    requireActive(run);
    // A conversation runs one turn at a time across replicas. Take the lease before hydrating a
    // receipt or installing code, otherwise a waiter that fails preparation would freeze `failed`
    // while the holder is still succeeding.
    const prefix = run.conversationId ? conversationPrefix(run.conversationId)
      : "r_" + run.runId.replaceAll("-", "").toLowerCase();
    if (STORAGE_URL) {
      ownedTurn = await takeTurnLease(run, prefix);
      if (run.result) return;
    } else {
      ownedTurn = true;
    }
    const saved = await cancellations?.completion(run.runId);
    if (saved?.result) {
      applySavedCompletion(run, saved);
      return;
    }
    if (saved?.events?.length) {
      run.callbackBaseUrl = saved.callbackBaseUrl;
      run.events = saved.events;
      run.flushed = saved.flushed;
    }
    requireActive(run);
    // Conversation-scoped storage is what makes turn N+1 see turn N.
    const scope = run.conversationId ? `conversations/${run.conversationId}` : `runs/${run.runId}`;
    // Second line of defence: even a validated identifier must stay under the data root.
    const storagePath = resolve(DATA_DIR, `${scope}.sqlite`);
    if (!storagePath.startsWith(`${resolve(DATA_DIR)}${sep}`)) throw new Error("unsafe storage scope");
    // The bound agent decides the prompt, the tools and the accepted input; resolve it before
    // anything reaches the model or the tool registry.
    const agent = run.agent ? admittedAgent(run.agent.documentCanonical, run.artifactDigest) : undefined;
    if (agent?.inputSchema) {
      const problems = validate({}, agent.inputSchema, run.input ?? {});
      if (Array.isArray(problems) && problems.length > 0) {
        throw new Error(`agent-input-rejected:${problems[0].path ?? "$"}`);
      }
    }
    // A run-scoped workspace is what artifact capture can honestly call "this Run's output".
    const workspace = join(DATA_DIR, "workspaces", run.runId);
    mkdirSync(workspace, { recursive: true });
    // The admitted revision carries the execution policy; it bounds how long this run may take.
    const receipt = await readAdmission(run.deploymentRevisionId);
    requireActive(run);
    const policy = receipt?.policy ?? null;
    const registry = createRegistry();
    const boundReceipt = receipt?.artifact?.digest === run.artifactDigest &&
      receipt?.deploymentRevisionId === run.deploymentRevisionId && receipt?.agentVersionId === run.agentVersionId &&
      receipt?.runtimeId === RUNTIME_ID && receipt.hostStateLineageId === HOST_LINEAGE &&
      receipt.runtimeReleaseDigest === RELEASE_DIGEST;
    if (agent && (PLATFORM_URL || STORAGE_URL)) {
      if (!boundReceipt || !currentPolicy(receipt) || !currentTools(agent.tools)) {
        throw new ArtifactError("admission-policy-unavailable");
      }
    }
    if (receipt?.codeArtifactDigest || (agent && Object.hasOwn(agent, "codeArtifact"))) {
      if (!agent?.codeArtifact || !receipt?.codeArtifactDigest ||
          receipt.codeArtifactDigest !== agent.codeArtifact.digest || !boundReceipt) {
        throw new ArtifactError("artifact-binding-mismatch");
      }
      codeHandle = await installCode(registry, agent, installedAgentTools(), run.cancellation.signal);
      appendEvent(run, "agent.artifact.loaded", codeHandle.evidence);
      requireActive(run);
    }
    // A shared journal is what lets any replica continue a conversation. With a storage URL the
    // journal lives in PostgreSQL; without one the host keeps the single-file SQLite journal that
    // only the pod holding the volume can read.
    requireActive(run);
    const storage = STORAGE_URL
      ? await openPgStorage(STORAGE_URL, { prefix, pin: true })
      : await openNodeSqliteStorage(storagePath);
    if (STORAGE_URL) {
      run.releaseStorage = () => releasePgStorage(STORAGE_URL, {
        prefix, keep: Boolean(run.conversationId) && process.env.WEAVER_STORAGE_RELEASE_ON_TURN !== "1",
      });
    }
    // The agent's tool list bounds what the model can reach; an empty list means none.
    // 只传 { runId }；是否发送由 WEAVER_MCP_SEND_RUN_ID 的 id=url 绑定决定。
    // 恢复 execute() 走同一调用：纯 id 或 URL 对不上默认不发头。不要改回位置参数。
    // onAudit 只入队已被尝试的 Weaver 边界决定；发现期过滤走 scope，不写成 denied。
    // 传输不得 await：审计 POST 失败不能把已成功的 tools/call 变成模型可见失败。
    requireActive(run);
    let authorizationScope;
    let lookupAdmission;
    const mcpCount = await registerMcpTools(registry, run.mcpServers, agent?.tools, {
      runId: run.runId,
      onAudit: (event) => {
        if (event?.kind === "scope") {
          authorizationScope = event.payload;
          return;
        }
        if (event?.kind === "lookup") {
          // 过滤名索引留在进程内，不得写入可被 invoker GET 的事件
          lookupAdmission = event.payload;
          return;
        }
        if (
          event?.kind !== "tool.call.completed"
          && event?.kind !== "tool.authorization.denied"
          && event?.kind !== "tool.call.failed"
        ) return;
        appendEvent(run, event.kind, event.payload);
        flush(run).catch(() => {});
      },
    });
    if (codeHandle) {
      const registered = new Set(registry.snapshot().tools().map(entry => entry.tool.name));
      if (installedAgentTools().some(name => !registered.has(name))) throw new ArtifactError("artifact-tool-missing");
    }
    // 查找接缝只消费结构化 toolCall 名；无权工具仍不注册、不进入 ALL_TOOLS
    installWeaverLookupAdmission(registry, run, lookupAdmission);
    requireActive(run);
    const { models, modelRef } = buildModels(mcpCount);
    const sandbox = new CodemodeSandbox({ timeoutMs: 60_000 });
    registry.install(createCodemodeExtension({ sandbox, models: false }));
    // The Run must execute the agent the platform admitted, using its prompt as the
    // conversation instructions; a document that does not hash to the admitted digest is refused.
    // The admitted policy bounds the provider call itself: the native stream timeout, and the
    // output-token cap pi-ai accepts per request. The run-level race stays as a backstop for a
    // provider that ignores both.
    const streamOptions = policy
      ? {
          ...(policy.timeoutMs ? { timeoutMs: Number(policy.timeoutMs) } : {}),
          ...(policy.maxOutputTokens ? { maxTokens: Number(policy.maxOutputTokens) } : {}),
        }
      : {};
    const harness = await Harness.open(storage, {
      models,
      registry,
      ...(Object.keys(streamOptions).length > 0 ? { settings: { stream: streamOptions } } : {}),
      env: (target) => new NodeExecutionEnv({ cwd: target.cwd ?? workspace }),
    }, ctx);
    const agentChange = agent
      ? { agent: { model: modelRef, instructions: agent.prompt } }
      : { agent: { model: modelRef } };
    // With a shared journal every conversation lives in one transcript database, so the platform's
    // conversation is resolved through a mapping instead of being implied by the storage file.
    const conversation = await harness.root(ctx, agentChange);
    // Idempotent; schedules any task a previous process left unfinished.
    requireActive(run);
    await cancellations?.check([run.runId]);
    requireActive(run);
    harness.resume();
    run.harness = harness;
    run.conversation = conversation;
    run.status = "running";
    appendEvent(run, "run.started", {
      status: "running",
      mcpTools: mcpCount,
      ...(authorizationScope ? { authorizationScope } : {}),
    });
    // Deliver liveness before generation so a crash mid-run is observable.
    await flush(run);
    await cancellations?.check([run.runId]);
    requireActive(run);
    const submission = await conversation.submit(
      { type: "input", content: textInput(run.input), requestId: run.runId },
      ctx,
    );
    run.submission = submission;
    if (run.status === "cancelled") {
      await cancelLocal(run.runId);
      requireActive(run);
    }
    const settled = await waitWithinBudget(submission, policy, ctx);
    if (settled === BUDGET_EXCEEDED) {
      throw new Error(`run-budget-exceeded:${policy.timeoutMs}ms`);
    }
    // settled.answer is the assistant entry id; read the committed entry for text.
    const answerEntry = settled.status === "done"
      ? await conversation.commit((tx) => tx.entry(AssistantEntry, settled.answer), ctx)
      : undefined;
    const output = settled.status === "done" ? answerText(answerEntry) : undefined;
    // Usage is per Run: pi-durable keeps it on the assistant entry it settled with.
    const usage = usageOf(answerEntry);
    requireActive(run);
    // A model can echo a credential from its context or a tool result; redact before the
    // output leaves the host, and say so rather than silently rewriting it.
    const scanned = redactCredentials(output ?? "");
    if (scanned.redacted > 0) {
      console.error(JSON.stringify({ runId: run.runId, redactedCredentials: scanned.redacted }));
    }
    run.candidate = {
      runId: run.runId,
      sessionId: run.executionId,
      outcome: settled.status === "done" ? "succeeded" : "failed",
      completedAt: new Date().toISOString(),
      summary: settled.status === "done"
        ? (scanned.redacted > 0 ? "pi-durable submission done (redacted credentials)" : "pi-durable submission done")
        : "pi-durable submission unanswered",
      output: scanned.text,
      ...(usage ? { usage } : {}),
      artifacts: collectArtifacts(workspace),
    };
    await reconcileResult(run);
  } catch (failure) {
    if (!ownedTurn) {
      const saved = await cancellations?.completion(run.runId).catch(() => null);
      if (saved?.result) {
        applySavedCompletion(run, saved);
        return;
      }
      console.error(JSON.stringify({ runId: run.runId, failure: sanitize(failure?.message ?? failure) }));
      await new Promise((resolve) => setTimeout(resolve, 1000));
      queueMicrotask(() => { if (!run.result) void execute(run); });
      return;
    }
    if (run.status === "cancelled") {
      run.result = { runId: run.runId, sessionId: run.executionId, outcome: "cancelled",
        completedAt: new Date().toISOString(), summary: "run-cancelled", artifacts: [] };
      appendEvent(run, "run.cancelled", { status: run.status });
      return;
    }
    // A run that fails silently is unoperable; keep the sanitized reason on stderr.
    console.error(JSON.stringify({ runId: run.runId, failure: sanitize(failure?.message ?? failure) }));
    run.status = "failed";
    run.result = {
      runId: run.runId,
      sessionId: run.executionId,
      outcome: "failed",
      completedAt: new Date().toISOString(),
      summary: sanitize(failure?.message ?? failure),
      artifacts: [],
    };
    appendEvent(run, "run.failed", { status: "failed" });
  } finally {
    // Delivery errors must never change a settled execution into a failed Run.
    if (run.result) await deliverTerminal(run);
    if (codeHandle) await codeHandle.release().catch(() => {});
    if (run.releaseStorage) await run.releaseStorage().catch(() => {});
    // Keep the turn lease until the callback table has the result, otherwise a waiter
    // can acquire, fail preparation, and freeze `failed` ahead of this retry.
    if (turnPersisted(run)) {
      inFlight.delete(run.runId);
      const release = run.releaseTurn;
      run.releaseTurn = undefined;
      if (release) {
        await release().catch(() => {});
        if (ownedTurn) await cancellations?.finish(run.runId).catch(() => console.error("cancel-cleanup-unavailable"));
      }
    }
  }
}

function hasPendingWork() {
  return recoveryPending || inFlight.size > 0 || [...runs.values()].some(run => !run.resultSent);
}

function consumeFault(path) {
  try {
    unlinkSync(path);
    return true;
  } catch (error) {
    if (error.code === "ENOENT") return false;
    throw error;
  }
}

function turnPersisted(run) {
  return !run.result || run.resultCheckpointed === true || !cancellations;
}

async function releaseHeldTurn(run) {
  if (!turnPersisted(run)) return;
  inFlight.delete(run.runId);
  const release = run.releaseTurn;
  if (!release) return;
  run.releaseTurn = undefined;
  await release().catch(() => {});
  await cancellations?.finish(run.runId).catch(() => console.error("cancel-cleanup-unavailable"));
}

// Only one terminal retry chain per Run. flush() also serializes this with
// outstanding tool callbacks, and always drains the events before the result.
async function deliverTerminal(run) {
  try {
    persist(run);
    if (cancellations && run.result) {
      if (consumeFault(join(DATA_DIR, "checkpoint.fault"))) throw new Error("checkpoint-unavailable");
      const stored = await cancellations.checkpoint(run);
      if (stored?.result) Object.assign(run, stored, { status: stored.result.outcome });
      run.resultCheckpointed = true;
    } else if (run.result) {
      run.resultCheckpointed = true;
    }
    await flush(run);
    persist(run);
    await releaseHeldTurn(run);
  } catch (error) {
    const retry = !(error instanceof RejectedCallback) && !run.resultSent;
    console.error(JSON.stringify({ runId: run.runId, code: "CALLBACK_UNCONFIRMED", retry }));
    if (retry) setTimeout(() => void deliverTerminal(run), 1_000);
  }
}

/**
 * 同一 Run 的回调互斥：上一拍完全结束后再发。工具处 fire-and-forget 也占这把锁。
 *
 * @param {object} run 当前 Run
 * @returns {Promise<void>} 本拍排空完成或失败
 */
async function flush(run) {
  if (!run.callbackBaseUrl) return;
  const prev = run.flushTail ?? Promise.resolve();
  let release;
  const mine = new Promise((resolve) => {
    release = resolve;
  });
  run.flushTail = mine;
  await prev.catch(() => {});
  try {
    await drainCallbacks(run);
  } finally {
    release();
  }
}

/**
 * 反复发送未 ACK 批次，每批只把 flushed 推进 pending.length。
 * 发 result 之前再看一眼队列，避免等待网络时新入队的工具事件被终态抢先。
 *
 * @param {object} run 当前 Run
 * @returns {Promise<void>}
 */
async function drainCallbacks(run) {
  if (!run.callbackBaseUrl) return;
  if (run.resultSent) return;
  let base;
  for (;;) {
    if (cancellations) {
      const terminal = run.result;
      const count = run.events.length;
      const stored = await cancellations.checkpoint(run);
      if (!stored && (terminal !== run.result || count !== run.events.length)) continue;
      if (stored?.result) {
        Object.assign(run, stored, { status: stored.result.outcome });
        if (run.resultSent) return;
      }
    }
    base = run.callbackBaseUrl.replace(/\/$/, "");
    persist(run);
    const from = run.flushed ?? 0;
    const pending = run.events.slice(from);
    if (pending.length === 0) break;
    await postJson(`${base}/internal/v1/runs/${run.runId}/events`, { events: pending });
    run.flushed = from + pending.length;
    persist(run);
    if (run.flushed === run.events.length) break;
  }
  if (run.result && !run.resultSent) {
    await postJson(`${base}/internal/v1/runs/${run.runId}/result`, run.result);
    await cancellations?.delivered(run.runId);
    run.resultSent = true;
  }
}

const ADAPTER_VERSION = process.env.WEAVER_ADAPTER_VERSION ?? "pi-durable-1.3.0";
const RUNTIME_INSTANCE_ID = process.env.WEAVER_RUNTIME_INSTANCE_ID ?? `${RUNTIME_ID || "host"}-instance`;
const CAPABILITIES = ["pi-runtime"];
let stopHeartbeat = () => {};

/** 处理运行时 HTTP 请求 req，通过 res 返回响应；返回 Promise<void>，异常转为错误响应 */
const server = http.createServer(async (req, res) => {
  try {
    const url = new URL(req.url ?? "/", "http://localhost");
    if (req.method === "POST" && url.pathname === "/runtime/v1/rollout-drain") {
      return await rolloutDrain(req, res);
    }
    if (req.method === "GET" && url.pathname === "/health") {
      // Ready means "can serve a turn": a replica that cannot reach the shared journal must be
      // taken out of the Service instead of accepting work it cannot finish.
      const storage = STORAGE_URL ? await pgReachable(STORAGE_URL) : true;
      const release = !process.env.WEAVER_ARTIFACT_APPROVALS || (DIGEST.test(RELEASE_DIGEST ?? "") && await artifactReady());
      const ready = readiness === "ready" && storage && release;
      return send(res, ready ? 200 : 503, {
        status: !release ? "release-unavailable" : (storage ? readiness : "storage-unavailable"),
        storage: STORAGE_URL ? (storage ? "shared" : "unreachable") : "local",
        runtimeId: RUNTIME_ID,
        modelMode: MODEL_MODE,
        releaseDigest: RELEASE_DIGEST,
        liveRuns: runs.size,
      });
    }
    // Reads leak run input and results, and cancel can stop work another client owns, so
    // every runtime surface requires the platform bearer. /health stays open for probes.
    if (url.pathname.startsWith("/runtime/v1/") && PLATFORM_TOKEN
            && req.headers.authorization !== `Bearer ${PLATFORM_TOKEN}`) {
      return send(res, 401, { code: "unauthorized" });
    }
    if (req.method === "POST" && url.pathname === "/runtime/v1/runs") {
      const body = await readJson(req).catch(() => null);
      const invalid = validateSubmit(body);
      if (invalid) return send(res, 422, { code: "invalid-run-submit", field: invalid });
      const existing = localRunRecord(body.runId);
      if (existing) return send(res, 202, acceptBody(body.runId, existing.executionId ?? executionId(body.runId)));
      let saved;
      if (cancellations) {
        try { saved = await cancellations.completion(body.runId); }
        catch { return rejectBeforeAccept(res, body, { code: "run-storage-unavailable" }); }
        if (saved?.resultSent) return send(res, 202, acceptBody(body.runId, executionId(body.runId)));
      }
      if (!saved?.result && admissionBlocked()) {
        return rejectBeforeAccept(res, body, { code: "runtime-not-ready", status: readiness === "ready" ? "quiescing" : readiness });
      }
      if (!saved?.result && body.agent?.codeArtifactDigest) {
        const doc = JSON.parse(body.agent.documentCanonical);
        let catalog;
        try { catalog = codeCatalog(process.env, true); } catch {
          return rejectBeforeAccept(res, body, { code: "artifact-approval-unavailable" });
        }
        if (!catalog.approvedCodeArtifactDigests?.includes(body.agent.codeArtifactDigest) ||
            Object.entries(catalog.codeArtifactTarget).some(([key, value]) => doc.codeArtifact[key] !== value) ||
            !DIGEST.test(RELEASE_DIGEST ?? "") || doc.runtimeReleaseDigest !== RELEASE_DIGEST ||
            body.runtimeId !== RUNTIME_ID) {
          return send(res, 422, { code: "artifact-not-approved" });
        }
      }
      const run = {
        runId: body.runId,
        executionId: executionId(body.runId),
        callbackBaseUrl: body.callbackBaseUrl,
        input: body.input,
        conversationId: body.conversationId ?? (STORAGE_URL || body.agent ? null : body.input?.conversationId) ?? null,
        mcpServers: body.mcpServers ?? [],
        agent: body.agent ?? null,
        agentVersionId: body.agentVersionId,
        artifactDigest: body.artifact?.digest ?? null,
        deploymentRevisionId: body.deploymentRevisionId ?? null,
        status: "queued",
        events: [],
        flushed: 0,
      };
      if (saved?.result) Object.assign(run, saved, { status: saved.result.outcome });
      // 同步落盘成功后才允许重复提交命中，防止未调度的幽灵 Run 阻塞排空
      try {
        persist(run);
      } catch {
        return rejectBeforeAccept(res, body, { code: "run-storage-unavailable" });
      }
      runs.set(run.runId, run);
      send(res, 202, acceptBody(run.runId, run.executionId));
      // Enable scheduling before the run leaves the request, so a crash still has a live task.
      queueMicrotask(() => run.result ? deliverTerminal(run) : execute(run));
      return;
    }
    if (req.method === "POST" && url.pathname === "/runtime/v1/admission") {
      const bundle = await readJson(req).catch(() => null);
      if (admissionBlocked()) return send(res, 503, { code: "runtime-not-ready" });
      const invalid = validateAdmissionBundle(bundle);
      if (invalid) return send(res, 422, { code: "invalid-admission-bundle", field: invalid });
      const admissionId = Symbol("admission");
      inFlight.add(admissionId);
      try {
        const receipt = admissionReceipt(bundle);
        delete receipt.codeArtifactDigest;
        try {
          const document = JSON.parse(bundle.artifactDocumentCanonical);
          if ((PLATFORM_URL || STORAGE_URL) && (!currentPolicy(bundle) || !currentTools(document.tools))) {
            throw new ArtifactError("composition-not-approved");
          }
          if (Object.hasOwn(document, "codeArtifact")) {
            const agent = admittedAgent(bundle.artifactDocumentCanonical, bundle.artifact?.digest);
            if (!DIGEST.test(RELEASE_DIGEST ?? "") || canonicalJson(document) !== bundle.artifactDocumentCanonical ||
                bundle.runtimeReleaseDigest !== agent.runtimeReleaseDigest ||
                bundle.compositionId !== agent.compositionId || !UUID.test(bundle.deploymentRevisionId)) {
              throw new ArtifactError("artifact-binding-mismatch");
            }
            const check = await installCode(createRegistry(), agent, installedAgentTools());
            await check.release();
            receipt.codeArtifactDigest = agent.codeArtifact.digest;
          }
        } catch (error) {
          const code = error instanceof ArtifactError ? error.message : "artifact-document-invalid";
          const temporary = ["artifact-approval-unavailable", "artifact-unavailable", "artifact-cache-full", "artifact-cache-busy", "artifact-authorization-failed"].includes(code);
          return send(res, temporary ? 503 : 422, { code });
        }
        if (admissionBlocked()) return send(res, 503, { code: "runtime-not-ready" });
        const canonical = await persistAdmission(receipt.deploymentRevisionId, receipt);
        if (!canonical) return send(res, 503, { code: "admission-receipt-unavailable" });
        return send(res, 200, canonical);
      } finally {
        inFlight.delete(admissionId);
      }
    }
    const admissionMatch = url.pathname.match(/^\/runtime\/v1\/admission\/([0-9a-f-]{36})$/);
    if (req.method === "GET" && admissionMatch) {
      // The admission worker can promote a GET result to READY, so an old
      // local cache alone cannot authorize this transition.
      const stored = PLATFORM_URL ? await hydrateAdmissionReceipt(admissionMatch[1]) : await readAdmission(admissionMatch[1]);
      if (stored && (PLATFORM_URL || STORAGE_URL) && !currentPolicy(stored)) {
        return send(res, 422, { code: "composition-not-approved" });
      }
      if (stored?.codeArtifactDigest) {
        let catalog;
        try { catalog = codeCatalog(process.env, true); } catch {
          return send(res, 503, { code: "artifact-approval-unavailable" });
        }
        if (!catalog.approvedCodeArtifactDigests?.includes(stored.codeArtifactDigest) ||
            stored.runtimeReleaseDigest !== RELEASE_DIGEST ||
            stored.compositionId !== (process.env.WEAVER_COMPOSITION_ID ?? "pi-durable-standard")) {
          return send(res, 422, { code: "artifact-not-approved" });
        }
      }
      return stored ? send(res, 200, stored) : send(res, 404, { code: "admission-not-found" });
    }
    if (req.method === "GET" && url.pathname === "/runtime/v1/catalog") {
      // Publication admits an agent against the runtime's own catalog: compositions it can run
      // and the agents already installed for it. Without this the platform cannot publish an
      // agent for this runtime at all.
      let catalog;
      try { catalog = codeCatalog(process.env, true); } catch {
        return send(res, 503, { code: "artifact-approval-unavailable" });
      }
      if (catalog.codeArtifactTarget && !await artifactReady()) return send(res, 503, { code: "artifact-unavailable" });
      const payload = {
        schemaVersion: 1,
        runtimeId: RUNTIME_ID,
        hostStateLineageId: HOST_LINEAGE,
        compositions: RELEASE_DIGEST
          ? [composition(catalog)]
          : [],
        prebuiltAgents: installedAgents(),
      };
      payload.catalogDigest = digestOf(payload);
      return send(res, 200, payload);
    }
    if (req.method === "GET" && url.pathname === "/runtime/v1/runs") {
      return send(res, 200, { runs: listRuns() });
    }
    if (req.method === "GET" && url.pathname === "/runtime/v1/conversations") {
      return send(res, 200, { conversations: listConversations() });
    }
    const match = url.pathname.match(/^\/runtime\/v1\/runs\/([^/]+)(\/events|\/result|\/cancel)?$/);
    if (match) {
      const run = runs.get(match[1]);
      if (req.method === "POST" && match[2] === "/cancel" && UUID.test(match[1])) {
        if (run) {
          try { await cancelLocal(run.runId); } catch {
            return send(res, 503, { code: "cancel-unavailable" });
          }
          return send(res, 202, { runId: run.runId, status: run.status });
        }
        if (cancellations) {
          try { await cancellations.request(match[1]); } catch {
            return send(res, 503, { code: "cancel-unavailable" });
          }
          return send(res, 202, { runId: match[1], status: "cancelling" });
        }
      }
      if (!run) return send(res, 404, { code: "run-not-found" });
      const suffix = match[2] ?? "";
      if (req.method === "GET" && suffix === "") {
        return send(res, 200, {
          runId: run.runId,
          status: run.status,
          executionId: run.executionId,
          conversationId: run.conversationId ?? null,
          events: run.events.length,
          resumed: run.resumed === true,
        });
      }
      if (req.method === "GET" && suffix === "/events") {
        const after = Number(url.searchParams.get("after") ?? "-1");
        return send(res, 200, { events: run.events.filter((event) => event.cursor > after) });
      }
      if (req.method === "GET" && suffix === "/result") {
        return run.result ? send(res, 200, run.result) : send(res, 404, { code: "result-not-ready" });
      }

    }
    return send(res, 404, { code: "not-found" });
  } catch {
    // Never echo internal error text to a caller; it may carry URLs or credentials.
    return send(res, 500, { code: "host-error" });
  }
});

/**
 * Operational view: the in-memory runs win, and metadata files cover runs this
 * process has not recovered yet. Absolute paths are never exposed.
 */
function listRuns() {
  const merged = new Map();
  for (const name of readdirSync(RUNS_DIR)) {
    if (!name.endsWith(".json")) continue;
    try {
      const meta = JSON.parse(readFileSync(`${RUNS_DIR}/${name}`, "utf8"));
      merged.set(meta.runId, {
        runId: meta.runId,
        conversationId: meta.conversationId ?? null,
        status: meta.resultSent ? "delivered" : "pending",
        resultSent: meta.resultSent === true,
        events: 0,
        resumed: false,
      });
    } catch {
      // ignore truncated metadata
    }
  }
  for (const run of runs.values()) {
    merged.set(run.runId, {
      runId: run.runId,
      conversationId: run.conversationId ?? null,
      status: run.status,
      resultSent: run.resultSent === true,
      events: run.events.length,
      resumed: run.resumed === true,
    });
  }
  return [...merged.values()];
}

function listConversations() {
  const grouped = new Map();
  for (const run of listRuns()) {
    const key = run.conversationId ?? "(none)";
    const entry = grouped.get(key) ?? {
      conversationId: run.conversationId ?? null,
      runs: 0, active: 0, terminal: 0, resumed: 0,
    };
    entry.runs += 1;
    if (run.status === "queued" || run.status === "running") entry.active += 1;
    if (run.status === "succeeded" || run.status === "failed" || run.status === "cancelled") entry.terminal += 1;
    if (run.resumed) entry.resumed += 1;
    grouped.set(key, entry);
  }
  for (const entry of grouped.values()) {
    if (!entry.conversationId) continue;
    const file = `${DATA_DIR}/conversations/${entry.conversationId}.sqlite`;
    entry.storage = { present: existsSync(file), bytes: existsSync(file) ? statSync(file).size : 0 };
  }
  return [...grouped.values()];
}

/**
 * 无参恢复未送达的执行记录，按持久化阶段续跑；目录读取失败时抛出异常
 * @returns {Promise<number>} 恢复的记录数
 */
async function recover() {
  const pending = [];
  for (const name of readdirSync(RUNS_DIR)) {
    if (!name.endsWith(".json")) continue;
    // Finish the entire scan before dispatching anything so retries cannot replay work.
    const meta = JSON.parse(readFileSync(`${RUNS_DIR}/${name}`, "utf8"));
    if (meta.resultSent !== true) pending.push(meta);
    else runs.set(meta.runId, { runId: meta.runId, executionId: executionId(meta.runId),
      status: meta.cancelled ? "cancelled" : "delivered", resultSent: true, events: [] });
  }
  for (const meta of pending) {
    const run = {
      runId: meta.runId,
      agent: meta.agent ?? null,
      agentVersionId: meta.agentVersionId ?? null,
      artifactDigest: meta.artifactDigest ?? null,
      deploymentRevisionId: meta.deploymentRevisionId ?? null,
      executionId: executionId(meta.runId),
      callbackBaseUrl: meta.callbackBaseUrl,
      input: meta.input,
      conversationId: meta.conversationId ?? null,
      mcpServers: meta.mcpServers ?? [],
      status: meta.cancelled ? "cancelled" : "queued",
      events: [],
      flushed: 0,
      resumed: true,
    };
    runs.set(run.runId, run);
    if (meta.cancelled && meta.pendingCancellation && !meta.pendingDelivery) {
      // Preserve exact event bytes and cursors, including any unacknowledged suffix.
      Object.assign(run, meta.pendingCancellation);
      run.result = { runId: run.runId, sessionId: run.executionId, outcome: "cancelled",
        completedAt: new Date().toISOString(), summary: "run-cancelled", artifacts: [] };
      appendEvent(run, "run.cancelled", { status: run.status });
      void deliverTerminal(run);
      continue;
    }
    if (meta.pendingCheck) {
      const { candidate, events, flushed } = meta.pendingCheck;
      Object.assign(run, { candidate, events, flushed, status: meta.cancelled ? "cancelled" : "running" });
      void execute(run);
      continue;
    }
    if (meta.pendingDelivery) {
      const { result, events, flushed } = meta.pendingDelivery;
      Object.assign(run, { result, events, flushed, status: result.outcome });
      void deliverTerminal(run);
      continue;
    }
    if (meta.callbackProgress) Object.assign(run, meta.callbackProgress);
    appendEvent(run, "run.resumed", { status: "queued" });
    void execute(run);
  }
  return pending.length;
}

// Loopback by default: the platform and the runtime share a host in every supported
// deployment. A container deployment binds the pod address explicitly and relies on the
// NetworkPolicy, so this is opt-in rather than the default.
// 先 hydrate lineage 再监听，避免 catalog/admission 读到空 lineage
const HOST_LINEAGE = await resolveHostLineage();

let recoveryPending = true;
server.listen(PORT, BIND_HOST, async () => {
  let recovered;
  while (readiness === "starting") {
    try {
      recovered = await recover();
      recoveryPending = false;
      break;
    } catch {
      console.error("run-recovery-unavailable");
      await new Promise(resolve => setTimeout(resolve, 1000));
    }
  }
  if (readiness === "draining") return;
  readiness = "ready";
  // Tell the platform this runtime exists and is alive; without it every pi-durable runtime shows
  // as unknown in the console and counts as offline.
  stopHeartbeat = startHeartbeat({
    platformUrl: PLATFORM_URL, token: PLATFORM_TOKEN, runtimeId: RUNTIME_ID,
    runtimeInstanceId: RUNTIME_INSTANCE_ID, adapterVersion: ADAPTER_VERSION, capabilities: CAPABILITIES,
    onError: (failure) => console.error(JSON.stringify({ heartbeat: sanitize(failure?.message ?? failure) })),
  });
  console.log(JSON.stringify({ listening: server.address().port, bind: BIND_HOST, modelMode: MODEL_MODE,
    runtimeId: RUNTIME_ID, recovered, releaseDigest: RELEASE_DIGEST, hostStateLineageId: HOST_LINEAGE }));
});


// Drain: stop admitting work, let in-flight callbacks finish, then exit.
for (const signal of ["SIGTERM", "SIGINT"]) {
  process.on(signal, () => {
    if (readiness === "draining") return;
    readiness = "draining";
    // Stop claiming liveness once this process stops accepting work.
    stopHeartbeat();
    // Keep callbacks, leases and storage alive until the last accepted run settles.
    const configured = Number(process.env.WEAVER_HOST_DRAIN_MS);
    const budget = Number.isSafeInteger(configured) && configured >= 2000 ? configured : 25_000;
    const deadline = Date.now() + budget;
    const finish = () => {
      if (hasPendingWork() && Date.now() < deadline) {
        setTimeout(finish, 100);
        return;
      }
      if (hasPendingWork()) {
        const unconfirmed = [...runs.values()].filter(run => run.result && !run.resultSent).length;
        console.error(JSON.stringify({ code: "DRAIN_TIMEOUT", inFlight: inFlight.size, unconfirmed }));
        process.exit(1);
      }
      void clearPgStorageHandleCache().catch(() => undefined).finally(() => process.exit(0));
    };
    setTimeout(finish, 2000);
  });
}
