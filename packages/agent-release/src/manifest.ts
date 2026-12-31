import { digest, identifier, object, requireCondition, sha256 } from './canonical.js';

export const MANIFEST_FILE = 'weaver-release.json';
export const MAX_MANIFEST_BYTES = 16 * 1024 * 1024;
export const MAX_FILES = 50_000;
export const MAX_FILE_BYTES = 128 * 1024 * 1024;
export const MAX_RELEASE_BYTES = 2 * 1024 * 1024 * 1024;

export interface ReleaseFile { path: string; size: number; sha256: string; executable: boolean }
export interface ReleaseMetadata {
  schemaVersion: 1;
  compositionId: string;
  requiredCapabilities: string[];
  compatibility: { nodeVersions: string[]; platforms: string[]; nodeModuleAbi: string; harnessVersion?: string };
}
export interface ReleaseManifest extends ReleaseMetadata { files: ReleaseFile[] }
export interface RuntimePolicy {
  compositions: readonly string[];
  capabilities: readonly string[];
}

export function releasePath(value: unknown): string {
  requireCondition(typeof value === 'string' && value.length > 0 && value.length <= 1024, 'invalid-path');
  const segments = value.split('/');
  requireCondition(segments.length <= 64 && segments.every((part) =>
    /^[a-zA-Z0-9@_+.-]+$/.test(part) && part !== '.' && part !== '..' && !part.endsWith('.')
    && !/^(con|prn|aux|nul|com[0-9]|lpt[0-9])(?:\.|$)/i.test(part)), 'invalid-path');
  return value;
}

function strings(value: unknown, pattern?: RegExp): string[] {
  requireCondition(Array.isArray(value) && value.length > 0 && value.length <= 128, 'invalid-list');
  const items = Array.from(value, (item: unknown) => identifier(item));
  requireCondition(new Set(items).size === items.length && (!pattern || items.every((item) => pattern.test(item))), 'invalid-list');
  return items.sort();
}

export function normalizeMetadata(value: unknown): ReleaseMetadata {
  const record = object(value, ['schemaVersion', 'compositionId', 'requiredCapabilities', 'compatibility']);
  requireCondition(record.schemaVersion === 1, 'unsupported-schema');
  const pinned = record.compatibility != null && Object.hasOwn(record.compatibility, 'harnessVersion');
  const compatibility = object(record.compatibility, ['nodeVersions', 'platforms', 'nodeModuleAbi',
    ...(pinned ? ['harnessVersion'] : [])]);
  const version = pinned ? identifier(compatibility.harnessVersion) : undefined;
  if (version !== undefined) requireCondition(/^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/.test(version), 'invalid-code-version');
  requireCondition(typeof compatibility.nodeModuleAbi === 'string' && /^[1-9][0-9]{0,5}$/.test(compatibility.nodeModuleAbi), 'invalid-abi');
  requireCondition(Array.isArray(record.requiredCapabilities), 'invalid-capabilities');
  return {
    schemaVersion: 1,
    compositionId: identifier(record.compositionId),
    requiredCapabilities: record.requiredCapabilities.length === 0 ? [] : strings(record.requiredCapabilities),
    compatibility: {
      nodeVersions: strings(compatibility.nodeVersions, /^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$/),
      platforms: strings(compatibility.platforms, /^(linux|darwin|win32)-(x64|arm64)$/),
      nodeModuleAbi: compatibility.nodeModuleAbi,
      ...(version === undefined ? {} : { harnessVersion: version }),
    },
  };
}

export function normalizeManifest(value: unknown): ReleaseManifest {
  const record = object(value, ['schemaVersion', 'compositionId', 'requiredCapabilities', 'compatibility', 'files']);
  const metadata = normalizeMetadata({ schemaVersion: record.schemaVersion, compositionId: record.compositionId,
    requiredCapabilities: record.requiredCapabilities, compatibility: record.compatibility });
  requireCondition(Array.isArray(record.files) && record.files.length > 0 && record.files.length <= MAX_FILES, 'file-limit');
  let total = 0;
  const paths = new Set<string>();
  const files = record.files.map((value: unknown): ReleaseFile => {
    const file = object(value, ['path', 'size', 'sha256', 'executable']);
    const path = releasePath(file.path);
    requireCondition(path.split('/')[0]?.toLowerCase() !== MANIFEST_FILE && !paths.has(path.toLowerCase()), 'duplicate-or-reserved-path');
    paths.add(path.toLowerCase());
    requireCondition(Number.isSafeInteger(file.size) && typeof file.size === 'number' && !Object.is(file.size, -0) && file.size >= 0
      && file.size <= MAX_FILE_BYTES, 'file-limit');
    requireCondition(typeof file.executable === 'boolean', 'invalid-file-mode');
    total += file.size;
    requireCondition(total <= MAX_RELEASE_BYTES, 'release-limit');
    return { path, size: file.size, sha256: digest(file.sha256), executable: file.executable };
  }).sort((a, b) => a.path < b.path ? -1 : a.path > b.path ? 1 : 0);
  const directories = new Map<string, string>();
  for (const file of files) {
    const originalSegments = file.path.split('/');
    originalSegments.pop();
    while (originalSegments.length) {
      const original = originalSegments.join('/');
      const prior = directories.get(original.toLowerCase());
      requireCondition(!prior || prior === original, 'directory-case-conflict');
      directories.set(original.toLowerCase(), original);
      originalSegments.pop();
    }
    const segments = file.path.toLowerCase().split('/');
    segments.pop();
    while (segments.length) {
      requireCondition(!paths.has(segments.join('/')), 'path-conflict');
      segments.pop();
    }
  }
  return { ...metadata, files };
}

export function canonicalManifest(value: unknown): string {
  const text = JSON.stringify(normalizeManifest(value));
  requireCondition(Buffer.byteLength(text) <= MAX_MANIFEST_BYTES, 'manifest-limit');
  return text;
}

export function manifestDigest(value: unknown): string { return sha256(canonicalManifest(value)); }

export function assertCompatibility(manifest: ReleaseManifest, policy: RuntimePolicy): void {
  requireCondition(policy.compositions.includes(manifest.compositionId), 'unknown-composition');
  requireCondition(manifest.requiredCapabilities.every((item) => policy.capabilities.includes(item)), 'missing-capability');
  requireCondition(manifest.compatibility.nodeVersions.includes(process.versions.node)
    && manifest.compatibility.platforms.includes(`${process.platform}-${process.arch}`)
    && manifest.compatibility.nodeModuleAbi === process.versions.modules, 'incompatible-runtime');
}
