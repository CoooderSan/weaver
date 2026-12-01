/**
 * Liveness the control plane can see.
 *
 * The host served `/health` for its own probes but never told the platform it was alive, so the
 * console showed every pi-durable runtime as `unknown` and counted none of them as online. The
 * heartbeat carries the identity the platform checks for restarts — instance, incarnation and a
 * digest of this process's configuration — so a silent restart is visible instead of assumed.
 *
 * A rejected heartbeat must not take the host down: the run surface keeps working, and the
 * platform shows the runtime as unhealthy, which is the truth.
 */
import { createHash, randomUUID } from "node:crypto";

const CONFIG_KEYS = [
  "WEAVER_RUNTIME_ID", "WEAVER_RUNTIME_RELEASE_DIGEST", "WEAVER_COMPOSITION_ID",
  "WEAVER_MODEL_MODE", "WEAVER_PI_MODEL", "WEAVER_PI_MODEL_ID", "WEAVER_PI_MODEL_BASE_URL",
  "WEAVER_STORAGE_URL", "WEAVER_POLICY_MAX_OUTPUT_TOKENS",
];

/** Stable digest of the configuration that affects behaviour, not of the environment at large. */
export function configDigest(environment = process.env) {
  const canonical = JSON.stringify(CONFIG_KEYS.map((key) => [key, environment[key] ?? null]));
  return `sha256:${createHash("sha256").update(canonical).digest("hex")}`;
}

export function heartbeatBody({ runtimeInstanceId, adapterVersion, capabilities, health, environment }) {
  return {
    observedAt: new Date().toISOString(),
    health,
    adapterVersion,
    capabilities,
    runtimeInstanceId,
    incarnationId: randomUUID(),
    configDigest: configDigest(environment),
  };
}

/**
 * Sends heartbeats until stopped. `incarnationId` is minted once per process lifetime so the
 * platform can tell a restart from a blip.
 */
export function startHeartbeat({ platformUrl, token, runtimeId, runtimeInstanceId, adapterVersion,
  capabilities, intervalMs = 15_000, environment = process.env, onError = () => {} }) {
  if (!platformUrl || !runtimeId || !token) return () => {};
  const incarnationId = randomUUID();
  const digest = configDigest(environment);
  const send = async () => {
    const body = {
      observedAt: new Date().toISOString(), health: "healthy", adapterVersion, capabilities,
      runtimeInstanceId, incarnationId, configDigest: digest,
    };
    try {
      const response = await fetch(`${platformUrl.replace(/\/$/, "")}/internal/v1/runtimes/${runtimeId}/heartbeat`, {
        method: "POST",
        headers: {
          "content-type": "application/json",
          authorization: `Bearer ${token}`,
          "x-weaver-runtime-id": runtimeId,
        },
        body: JSON.stringify(body),
      });
      if (!response.ok) onError(new Error(`heartbeat ${response.status}`));
    } catch (failure) {
      onError(failure);
    }
  };
  void send();
  const timer = setInterval(() => { void send(); }, intervalMs);
  timer.unref?.();
  return () => clearInterval(timer);
}
