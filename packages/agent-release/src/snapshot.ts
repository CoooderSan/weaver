import { createHash } from 'node:crypto';
import { constants } from 'node:fs';
import { chmod, lstat, mkdir, open, opendir, realpath } from 'node:fs/promises';
import { dirname, isAbsolute, join, relative, resolve } from 'node:path';
import { ReleaseError, canonicalData, digest, identifier, object, requireCondition, sha256 } from './canonical.js';
import { MANIFEST_FILE, MAX_MANIFEST_BYTES, MAX_FILES, MAX_FILE_BYTES, MAX_RELEASE_BYTES, assertCompatibility, canonicalManifest,
  manifestDigest, normalizeManifest, normalizeMetadata, releasePath,
  type ReleaseFile, type ReleaseManifest, type ReleaseMetadata, type RuntimePolicy } from './manifest.js';

async function directoryRoot(path: string): Promise<string> {
  requireCondition(isAbsolute(path), 'absolute-root-required');
  const stat = await lstat(path);
  requireCondition(stat.isDirectory() && !stat.isSymbolicLink(), 'invalid-root');
  return realpath(path);
}

/** No symlink resolution inside a release. Caller owns an exclusive, trusted installation tree. */
async function checkedFile(root: string, path: string): Promise<string> {
  const segments = releasePath(path).split('/');
  let current = root;
  for (const [index, segment] of segments.entries()) {
    current = join(current, segment);
    const stat = await lstat(current);
    requireCondition(!stat.isSymbolicLink(), 'link-rejected');
    requireCondition(index === segments.length - 1 ? stat.isFile() && stat.nlink === 1 : stat.isDirectory(), 'invalid-file-type');
  }
  return current;
}

async function hashFile(root: string, path: string, destination?: string): Promise<ReleaseFile> {
  const source = await checkedFile(root, path);
  const input = await open(source, constants.O_RDONLY | constants.O_NOFOLLOW);
  try {
    const before = await input.stat();
    requireCondition(before.isFile() && before.nlink === 1 && before.size <= MAX_FILE_BYTES, 'file-limit');
    const output = destination ? await open(destination, 'wx', 0o600) : undefined;
    try {
      const hash = createHash('sha256');
      let size = 0;
      for await (const chunk of input.createReadStream({ autoClose: false })) {
        size += chunk.length;
        requireCondition(size <= MAX_FILE_BYTES && size <= before.size, 'file-limit');
        hash.update(chunk);
        if (output) await output.writeFile(chunk);
      }
      const after = await input.stat();
      const observed = await lstat(source);
      requireCondition(size === before.size && after.size === before.size && after.mtimeMs === before.mtimeMs
        && after.ctimeMs === before.ctimeMs && observed.ino === before.ino && observed.dev === before.dev
        && observed.nlink === 1 && !observed.isSymbolicLink(), 'file-changed');
      if (output) await output.sync();
      return { path, size, sha256: `sha256:${hash.digest('hex')}`, executable: (before.mode & 0o111) !== 0 };
    } finally { await output?.close(); }
  } finally { await input.close(); }
}

async function inventory(root: string, hasManifest: boolean): Promise<{ files: ReleaseFile[]; directories: string[] }> {
  const files: ReleaseFile[] = [];
  const directories: string[] = [];
  let entries = 0;
  let bytes = 0;
  const walk = async (parent: string): Promise<void> => {
    let children = 0;
    for await (const { name } of await opendir(join(root, parent))) {
      children++;
      requireCondition(++entries <= MAX_FILES * 2, 'entry-limit');
      const path = parent ? `${parent}/${name}` : name;
      releasePath(path);
      const stat = await lstat(join(root, path));
      requireCondition(!stat.isSymbolicLink(), 'link-rejected');
      if (stat.isDirectory()) {
        directories.push(path);
        await walk(path);
      } else {
        requireCondition(stat.isFile() && stat.nlink === 1, 'invalid-file-type');
        if (path === MANIFEST_FILE) {
          requireCondition(hasManifest, 'reserved-manifest');
          continue;
        }
        requireCondition(files.length < MAX_FILES, 'file-limit');
        bytes += stat.size;
        requireCondition(bytes <= MAX_RELEASE_BYTES, 'release-limit');
        files.push(await hashFile(root, path));
      }
    }
    requireCondition(children > 0, 'unexpected-empty-directory');
  };
  await walk('');
  return { files, directories };
}

export async function createManifest(sourceRoot: string, metadata: ReleaseMetadata): Promise<ReleaseManifest> {
  const root = await directoryRoot(sourceRoot);
  const manifest = normalizeManifest({ ...normalizeMetadata(metadata), files: (await inventory(root, false)).files });
  canonicalManifest(manifest);
  return manifest;
}

async function readManifest(root: string): Promise<ReleaseManifest> {
  const path = await checkedFile(root, MANIFEST_FILE);
  const input = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW);
  try {
    const stat = await input.stat();
    requireCondition(stat.size <= MAX_MANIFEST_BYTES && stat.nlink === 1, 'manifest-limit');
    const buffer = Buffer.alloc(stat.size + 1);
    let length = 0;
    while (length < buffer.length) {
      const { bytesRead } = await input.read(buffer, length, buffer.length - length, null);
      if (bytesRead === 0) break;
      length += bytesRead;
    }
    requireCondition(length === stat.size, 'manifest-changed');
    const text = new TextDecoder('utf-8', { fatal: true }).decode(buffer.subarray(0, length));
    let parsed: unknown;
    try { parsed = JSON.parse(text); } catch { throw new ReleaseError('invalid-manifest'); }
    const manifest = normalizeManifest(parsed);
    requireCondition(canonicalManifest(manifest) === text, 'noncanonical-manifest');
    return manifest;
  } finally { await input.close(); }
}

/** expectedDigest must come from operator trust, never the artifact being verified. Does not import code. */
export async function verifySnapshot(snapshotRoot: string, expectedDigest: string, policy: RuntimePolicy): Promise<ReleaseManifest> {
  digest(expectedDigest);
  const root = await directoryRoot(snapshotRoot);
  const manifest = await readManifest(root);
  requireCondition(manifestDigest(manifest) === expectedDigest, 'manifest-mismatch');
  assertCompatibility(manifest, policy);
  const actual = normalizeManifest({ ...manifest, files: (await inventory(root, true)).files });
  requireCondition(canonicalManifest(actual) === canonicalManifest(manifest), 'inventory-mismatch');
  // A second read detects observed manifest mutation across the inventory pass.
  requireCondition(manifestDigest(await readManifest(root)) === expectedDigest, 'manifest-changed');
  return manifest;
}

/** Requires pre-expanded dependencies: symlinks (including pnpm links) must be flattened upstream. */
export async function materializeSnapshot(sourceRoot: string, destinationRoot: string, value: unknown,
  expectedDigest: string, policy: RuntimePolicy): Promise<ReleaseManifest> {
  const manifest = normalizeManifest(value);
  requireCondition(manifestDigest(manifest) === digest(expectedDigest), 'manifest-mismatch');
  assertCompatibility(manifest, policy);
  const source = await directoryRoot(sourceRoot);
  requireCondition(isAbsolute(destinationRoot), 'absolute-root-required');
  const parent = await directoryRoot(dirname(destinationRoot));
  const destination = join(parent, releasePath(relative(dirname(destinationRoot), destinationRoot)));
  requireCondition(resolve(destination) !== source && !destination.startsWith(source + '/'), 'overlapping-roots');
  const before = await inventory(source, false);
  requireCondition(manifestDigest({ ...manifest, files: before.files }) === expectedDigest, 'inventory-mismatch');
  // Exclusive reservation: never overwrite an existing install, even an empty directory.
  await mkdir(destination, { mode: 0o700 });
  for (const directory of before.directories) await mkdir(join(destination, directory), { mode: 0o700 });
  for (const file of manifest.files) {
    const copied = await hashFile(source, file.path, join(destination, file.path));
    requireCondition(copied.sha256 === file.sha256 && copied.size === file.size && copied.executable === file.executable, 'file-changed');
    await chmod(join(destination, file.path), file.executable ? 0o555 : 0o444);
  }
  requireCondition(manifestDigest({ ...manifest, files: (await inventory(source, false)).files }) === expectedDigest,
    'inventory-mismatch');
  // Last file is the completeness marker. Failed copies remain non-admissible; no automatic deletion.
  const output = await open(join(destination, MANIFEST_FILE), 'wx', 0o600);
  try { await output.writeFile(canonicalManifest(manifest)); await output.sync(); } finally { await output.close(); }
  const verified = await verifySnapshot(destination, expectedDigest, policy);
  await chmod(join(destination, MANIFEST_FILE), 0o444);
  for (const directory of [...before.directories].reverse()) await chmod(join(destination, directory), 0o555);
  await chmod(destination, 0o555);
  return verified;
}

export interface CatalogEntry { releaseId: string; snapshotRoot: string; manifestDigest: string; compositionId: string }

/** Entries are operator configuration; never derive expected hashes from a release's own manifest. */
export function createTrustedCatalog(entries: readonly CatalogEntry[]) {
  requireCondition(Array.isArray(entries) && entries.length > 0 && entries.length <= 128, 'invalid-catalog');
  const copied = entries.map((value) => {
    const entry = object(value, ['releaseId', 'snapshotRoot', 'manifestDigest', 'compositionId']);
    requireCondition(typeof entry.snapshotRoot === 'string' && isAbsolute(entry.snapshotRoot), 'absolute-root-required');
    return { releaseId: identifier(entry.releaseId), snapshotRoot: entry.snapshotRoot,
      manifestDigest: digest(entry.manifestDigest), compositionId: identifier(entry.compositionId) };
  }).sort((a, b) => a.releaseId < b.releaseId ? -1 : 1);
  requireCondition(copied.length > 0 && copied.length <= 128 && new Set(copied.map((entry) => entry.releaseId)).size === copied.length,
    'invalid-catalog');
  for (const entry of copied) {
    requireCondition(isAbsolute(entry.snapshotRoot), 'absolute-root-required');
    digest(entry.manifestDigest);
    Object.freeze(entry);
  }
  return Object.freeze({
    // Paths are deliberately not part of the public catalog identity/projection.
    digest: sha256(canonicalData(copied.map(({ releaseId, manifestDigest, compositionId }) => ({ releaseId, manifestDigest, compositionId })))),
    async verify(releaseId: string, policy: RuntimePolicy): Promise<ReleaseManifest> {
      const entry = copied.find((item) => item.releaseId === releaseId);
      requireCondition(entry, 'unknown-release');
      const manifest = await verifySnapshot(entry.snapshotRoot, entry.manifestDigest, policy);
      requireCondition(manifest.compositionId === entry.compositionId, 'composition-mismatch');
      return manifest;
    },
  });
}
