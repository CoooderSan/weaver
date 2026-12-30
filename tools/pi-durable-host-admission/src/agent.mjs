/**
 * The agent a Run is supposed to execute.
 *
 * The platform publishes an `agent-data` document (prompt, tools, input/output schema) and
 * admits it under `artifact.digest`. A runtime that ignores that document is not running the
 * agent — it is running the model — so the host verifies the document against the admitted
 * digest and turns its prompt into the conversation's instructions.
 */
import { createHash } from "node:crypto";

const MAX_DOCUMENT_BYTES = 4 * 1024 * 1024;
const MAX_PROMPT_LENGTH = 64_000;

/** Canonical JSON as Weaver defines it: sorted keys, compact, integers only. */
export function canonicalJson(value) {
  if (value === null) return "null";
  if (typeof value === "boolean") return value ? "true" : "false";
  if (typeof value === "number") {
    if (!Number.isFinite(value) || !Number.isInteger(value)) throw new Error("invalid-number");
    return String(value);
  }
  if (typeof value === "string") return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(",")}]`;
  if (typeof value === "object") {
    const keys = Object.keys(value).sort();
    return `{${keys.map((key) => `${JSON.stringify(key)}:${canonicalJson(value[key])}`).join(",")}}`;
  }
  throw new Error("invalid-json");
}

export function digestOf(value) {
  return `sha256:${createHash("sha256").update(canonicalJson(value), "utf8").digest("hex")}`;
}

/**
 * Validates the admitted document and returns the agent the Run must execute: its prompt, the
 * tools it may use and the schema its input must satisfy. A document that does not hash to the
 * admitted digest is refused rather than executed.
 */
export function admittedAgent(documentCanonical, admittedDigest) {
  if (typeof documentCanonical !== "string" || documentCanonical.length === 0) {
    throw new Error("agent-document-missing");
  }
  if (Buffer.byteLength(documentCanonical, "utf8") > MAX_DOCUMENT_BYTES) {
    throw new Error("agent-document-too-large");
  }
  let document;
  try {
    document = JSON.parse(documentCanonical);
  } catch {
    throw new Error("agent-document-invalid");
  }
  if (!document || typeof document !== "object" || Array.isArray(document)) throw new Error("agent-document-invalid");
  if (document.schemaVersion !== 1 || document.kind !== "agent-data") throw new Error("agent-document-invalid");
  if (typeof document.prompt !== "string" || document.prompt.trim().length === 0
      || document.prompt.length > MAX_PROMPT_LENGTH) {
    throw new Error("agent-prompt-invalid");
  }
  if (!Array.isArray(document.tools) || document.tools.some((tool) => typeof tool !== "string")) {
    throw new Error("agent-document-invalid");
  }
  if (digestOf(document) !== admittedDigest) throw new Error("agent-document-digest-mismatch");
  const inputSchema = document.inputSchema && typeof document.inputSchema === "object" ? document.inputSchema : null;
  return {
    ...(Object.hasOwn(document, "codeArtifact") ? {
      codeArtifact: document.codeArtifact, compositionId: document.compositionId,
      runtimeReleaseDigest: document.runtimeReleaseDigest,
    } : {}),
    prompt: document.prompt,
    // An empty list means the agent declares no tools; the runtime offers none.
    tools: Object.freeze([...document.tools]),
    inputSchema,
    digest: admittedDigest,
  };
}
