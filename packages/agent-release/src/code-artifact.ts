import { digest, identifier, object, requireCondition } from './canonical.js';

/** The admitted document pins content identities only. Repository access stays with the host. */
export interface CodeArtifact {
  readonly format: 'weaver-node-v1';
  readonly digest: string;
  readonly manifestDigest: string;
  readonly harness: 'pi-durable';
  readonly harnessVersion: string;
  readonly platform: string;
  readonly nodeVersion: string;
  readonly nodeModuleAbi: string;
}

function exactVersion(value: unknown): string {
  const version = identifier(value);
  requireCondition(/^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$/.test(version), 'invalid-code-version');
  return version;
}

export function normalizeCodeArtifact(value: unknown): CodeArtifact {
  const c = object(value, ['format', 'digest', 'manifestDigest', 'harness', 'harnessVersion', 'platform', 'nodeVersion', 'nodeModuleAbi']);
  requireCondition(c.format === 'weaver-node-v1' && c.harness === 'pi-durable', 'unsupported-code-artifact');
  requireCondition(typeof c.platform === 'string' && /^(linux|darwin|win32)-(x64|arm64)$/.test(c.platform), 'invalid-code-platform');
  requireCondition(typeof c.nodeModuleAbi === 'string' && /^[1-9][0-9]{0,5}$/.test(c.nodeModuleAbi), 'invalid-abi');
  return Object.freeze({
    format: c.format, digest: digest(c.digest), manifestDigest: digest(c.manifestDigest), harness: c.harness,
    harnessVersion: exactVersion(c.harnessVersion), platform: c.platform, nodeVersion: exactVersion(c.nodeVersion),
    nodeModuleAbi: c.nodeModuleAbi,
  });
}
