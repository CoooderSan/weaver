/**
 * Strips credential-shaped substrings from anything that leaves the host:
 * terminal summaries, HTTP error bodies and logs. A formatter is not a
 * boundary, so callers must still never place secrets in these values.
 */
export function sanitize(value, limit = 500) {
  let text = String(value ?? "");
  text = text.replace(/Bearer\s+[^\s,;]+/gi, "Bearer [redacted]");
  text = text.replace(/(api[_-]?key|access[_-]?token|refresh[_-]?token|secret|password)\s*[=:]\s*[^\s,;]+/gi, "$1=[redacted]");
  text = text.replace(/https?:\/\/[^\s/@]+:[^\s/@]+@/gi, "https://[redacted]@");
  return text.length > limit ? `${text.slice(0, limit)}…` : text;
}

/**
 * Vendor credential shapes that must never reach the platform or a conversation store.
 * A model can echo them back from its own context or a tool result, so they are scanned as a
 * boundary, not only formatted away.
 */
const CREDENTIAL_SHAPES = [
  /\bsk-[A-Za-z0-9_-]{16,}\b/g,          // DeepSeek / OpenAI style
  /\bglpat-[A-Za-z0-9_.-]{16,}\b/g,      // GitLab personal access token
  /\bglsa_[A-Za-z0-9_-]{16,}\b/g,        // GitLab service account token
  /\bol_api_[A-Za-z0-9_-]{16,}\b/g,      // Outline
  /\bteable_[A-Za-z0-9_-]{16,}\b/g,      // Teable
  /\bghp_[A-Za-z0-9]{20,}\b/g,           // GitHub
];

/**
 * Returns the text with every credential-shaped substring replaced, and whether anything was
 * found. Callers decide whether to record a finding; silently delivering the secret is the one
 * outcome that must not happen.
 */
export function redactCredentials(value) {
  let text = String(value ?? "");
  let redacted = 0;
  for (const shape of CREDENTIAL_SHAPES) {
    text = text.replace(shape, () => {
      redacted += 1;
      return "[redacted-credential]";
    });
  }
  return { text, redacted };
}
