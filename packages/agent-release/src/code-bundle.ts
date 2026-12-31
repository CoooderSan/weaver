import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { object, ReleaseError, requireCondition, sha256 } from './canonical.js';
import { prepareInstalledClosure, type ClosureOptions } from './closure.js';
import { normalizeCodeArtifact, type CodeArtifact } from './code-artifact.js';
import { assertCompatibility, manifestDigest, normalizeManifest, releasePath,
  type ReleaseManifest, type RuntimePolicy } from './manifest.js';
import { createManifest, materializeSnapshot } from './snapshot.js';

// v1 is a bounded, in-memory interchange format. Larger releases need a streaming transport.
export const MAX_BUNDLE_BYTES = 128 * 1024 * 1024;

export interface PackCodeArtifactOptions extends ClosureOptions {
  compositionId: string;
  entrypoint: string;
  requiredCapabilities?: readonly string[];
  harnessVersion?: string;
}

/** Package an installed, quiescent project. Never run package scripts or import the extension. */
export async function packCodeArtifact(options: PackCodeArtifactOptions): Promise<{ bytes: Buffer; codeArtifact: CodeArtifact }> {
  const entry = releasePath(options.entrypoint);
  requireCondition(/\.[cm]?js$/.test(entry), 'invalid-code-entrypoint');
  const temp = await mkdtemp(join(tmpdir(), 'weaver-pack-'));
  try {
    const staging = join(temp, 'release');
    const graph = await prepareInstalledClosure(options, staging);
    const root = graph.instances.find(item => item.id === graph.rootInstanceId);
    requireCondition(root, 'missing-code-root');
    const path = releasePath(`${root.path}/${entry}`);
    const launch = `export { default } from ${JSON.stringify('./' + path)};\n`;
    await writeFile(join(staging, 'host.mjs'), launch, { flag: 'wx' });
    const harnessVersion = options.harnessVersion ?? '1.3.0';
    const manifest = await createManifest(staging, {
      schemaVersion: 1, compositionId: options.compositionId, requiredCapabilities: [...options.requiredCapabilities ?? []],
      compatibility: { nodeVersions: [graph.nodeVersion], platforms: [graph.platform], nodeModuleAbi: process.versions.modules, harnessVersion },
    });
    requireCondition(manifest.files.some(file => file.path === path), 'missing-code-entrypoint');
    const manifestHash = manifestDigest(manifest);
    const files: Record<string, string> = Object.create(null);
    let size = Buffer.byteLength(JSON.stringify({ manifest, files }));
    for (const file of manifest.files) {
      size += Math.ceil(file.size / 3) * 4 + file.path.length + 6;
      requireCondition(size <= MAX_BUNDLE_BYTES, 'bundle-limit');
      const data = await readFile(join(staging, file.path));
      requireCondition(sha256(data) === file.sha256, 'file-changed');
      files[file.path] = data.toString('base64');
    }
    const bytes = Buffer.from(JSON.stringify({ manifest, files }));
    const codeArtifact = normalizeCodeArtifact({
      format: 'weaver-node-v1', digest: sha256(bytes), manifestDigest: manifestHash, harness: 'pi-durable',
      harnessVersion, platform: graph.platform,
      nodeVersion: graph.nodeVersion, nodeModuleAbi: process.versions.modules,
    });
    return { bytes, codeArtifact };
  } finally {
    await rm(temp, { recursive: true, force: true });
  }
}

/** Caller provides the independently approved descriptor and an exclusive fresh destination. */
export async function unpackCodeArtifact(bytes: Buffer, destination: string, expected: CodeArtifact,
  policy: RuntimePolicy, reserve?: (manifest: ReleaseManifest) => Promise<void>): Promise<ReleaseManifest> {
  const code = normalizeCodeArtifact(expected);
  requireCondition(bytes.length <= MAX_BUNDLE_BYTES, 'bundle-limit');
  requireCondition(sha256(bytes) === code.digest, 'bundle-digest-mismatch');
  let decoded: unknown;
  try { decoded = JSON.parse(bytes.toString('utf8')); } catch { throw new ReleaseError('invalid-bundle'); }
  const bundle = object(decoded, ['manifest', 'files']);
  const manifest = normalizeManifest(bundle.manifest);
  requireCondition(manifestDigest(manifest) === code.manifestDigest, 'manifest-mismatch');
  requireCondition(manifest.compatibility.harnessVersion === code.harnessVersion, 'incompatible-harness');
  assertCompatibility(manifest, policy);
  requireCondition(code.nodeVersion === process.versions.node && code.nodeModuleAbi === process.versions.modules
    && code.platform === `${process.platform}-${process.arch}`, 'incompatible-runtime');
  const files = object(bundle.files, manifest.files.map(file => file.path));
  requireCondition(Object.hasOwn(files, 'host.mjs') && Object.hasOwn(files, 'closure.json'), 'invalid-code-bundle');
  await reserve?.(manifest);
  const staging = await mkdtemp(join(dirname(destination), '.weaver-unpack-'));
  try {
    for (const file of manifest.files) {
      const text = files[file.path];
      requireCondition(typeof text === 'string' && text.length === Math.ceil(file.size / 3) * 4, 'bundle-content-mismatch');
      const data = Buffer.from(text, 'base64');
      requireCondition(data.length === file.size && data.toString('base64') === text && sha256(data) === file.sha256,
        'bundle-content-mismatch');
      const output = join(staging, file.path);
      await mkdir(dirname(output), { recursive: true, mode: 0o700 });
      await writeFile(output, data, { flag: 'wx', mode: file.executable ? 0o700 : 0o600 });
    }
    return await materializeSnapshot(staging, destination, manifest, code.manifestDigest, policy);
  } catch (error) {
    if (error instanceof ReleaseError) throw error;
    const code = (error as NodeJS.ErrnoException)?.code;
    if (code && ['ENOSPC', 'EDQUOT', 'ENOENT', 'EIO', 'EMFILE', 'ENFILE', 'EBUSY',
      'ESTALE', 'EROFS', 'ETIMEDOUT', 'EAGAIN'].includes(code)) throw new ReleaseError(code);
    throw new ReleaseError('bundle-io-failure');
  } finally {
    await rm(staging, { recursive: true, force: true });
  }
}
