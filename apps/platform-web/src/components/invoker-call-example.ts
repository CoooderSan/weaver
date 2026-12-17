const DEPLOYMENT_ID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/iu;

/**
 * Integrator example for one bound Deployment. Uses the invocation entry and
 * the call-key header. It never uses the admin user token or POST /api/v1/runs.
 */
export function invokerCallExample(deploymentId: string): string {
  if (!DEPLOYMENT_ID.test(deploymentId)) {
    throw new Error('deployment id must be a uuid');
  }
  return [
    'curl --fail-with-body --request POST',
    `  "\${WEAVER_API_BASE_URL:?Set the Java API origin}/api/v1/invocations/by-id/${deploymentId}/runs"`,
    '  --header "X-Weaver-Invoker-Credential: ${WEAVER_INVOKER_CREDENTIAL:?Paste the call key shown once}"',
    '  --header "Idempotency-Key: ${WEAVER_IDEMPOTENCY_KEY:?Set and retain an operation key}"',
    "  --header 'Content-Type: application/json'",
    `  --data '{"input":{}}'`,
  ].join(' \\\n');
}

/** Same rules as create: non-empty, at most 128, no ISO control characters. Does not trim. */
export function aliasError(value: string): 'empty' | 'invalid' | null {
  if (value.length === 0 || value.trim().length === 0) return 'empty';
  if (value.length > 128 || hasIsoControl(value)) return 'invalid';
  return null;
}

function hasIsoControl(value: string): boolean {
  for (let index = 0; index < value.length; index += 1) {
    const code = value.charCodeAt(index);
    if (code <= 0x1f || (code >= 0x7f && code <= 0x9f)) return true;
  }
  return false;
}
