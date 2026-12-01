import assert from 'node:assert/strict';
import { chmod, lstat, mkdir, mkdtemp, readdir, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { MAX_DOCUMENT_BYTES } from '../lib/canonical.js';
import { MANIFEST_FILE, MAX_MANIFEST_BYTES, canonicalData, canonicalManifest, createManifest, manifestDigest,
  materializeSnapshot, normalizeManifest, sha256, verifySnapshot } from '../lib/index.js';

const metadata = () => ({ schemaVersion: 1, compositionId: 'manifest-limit/v1', requiredCapabilities: [],
  compatibility: { nodeVersions: [process.versions.node], platforms: [`${process.platform}-${process.arch}`],
    nodeModuleAbi: process.versions.modules } });
const policy = { compositions: ['manifest-limit/v1'], capabilities: [] };
const rejectsCode = (code) => (error) => error.code === code;
const commonDirectory = Array.from({ length: 7 }, (_, index) =>
  `segment-${index}-${'x'.repeat(98)}`).join('/');

function manifestFiles(count) {
  const digest = sha256('');
  return Array.from({ length: count }, (_, index) => ({
    path: `${commonDirectory}/file-${String(index).padStart(5, '0')}`,
    size: 0,
    sha256: digest,
    executable: false,
  }));
}

async function makeWritable(path) {
  await chmod(path, 0o700);
  for (const item of await readdir(path, { withFileTypes: true })) {
    if (item.isDirectory()) await makeWritable(join(path, item.name));
  }
}

test('manifest above the document limit materializes and cold-verifies below 16 MiB', async (t) => {
  const root = await mkdtemp(join(tmpdir(), 'weaver-manifest-limit-'));
  t.after(async () => {
    await makeWritable(root);
    await rm(root, { recursive: true });
  });
  const source = join(root, 'source');
  const snapshot = join(root, 'snapshot');
  const directory = join(source, commonDirectory);
  await mkdir(directory, { recursive: true });

  const files = manifestFiles(5_000);
  for (let offset = 0; offset < files.length; offset += 200) {
    await Promise.all(files.slice(offset, offset + 200)
      .map((file) => writeFile(join(source, file.path), '')));
  }

  const manifest = await createManifest(source, metadata());
  const text = canonicalManifest(manifest);
  const bytes = Buffer.byteLength(text);
  assert.ok(bytes > MAX_DOCUMENT_BYTES, `${bytes} must cross the 4 MiB document boundary`);
  assert.ok(bytes <= MAX_MANIFEST_BYTES, `${bytes} must stay within the 16 MiB manifest boundary`);

  const expectedDigest = manifestDigest(manifest);
  assert.deepEqual(await materializeSnapshot(source, snapshot, manifest, expectedDigest, policy), manifest);
  assert.deepEqual(await verifySnapshot(snapshot, expectedDigest, policy), manifest);
});

test('manifest above 16 MiB is rejected by canonicalization, digest, materialization and cold read', async (t) => {
  const value = { ...metadata(), files: manifestFiles(20_000) };
  const normalized = normalizeManifest(value);
  assert.ok(Buffer.byteLength(JSON.stringify(normalized)) > MAX_MANIFEST_BYTES);
  assert.throws(() => canonicalManifest(normalized), rejectsCode('manifest-limit'));
  assert.throws(() => manifestDigest(normalized), rejectsCode('manifest-limit'));

  const snapshot = await mkdtemp(join(tmpdir(), 'weaver-oversized-manifest-'));
  t.after(() => rm(snapshot, { recursive: true }));
  const destination = join(snapshot, 'materialized');
  await assert.rejects(materializeSnapshot('/not-read-before-manifest-validation', destination,
    normalized, sha256('oversized manifest'), policy), rejectsCode('manifest-limit'));
  await assert.rejects(lstat(destination), (error) => error.code === 'ENOENT');
  await writeFile(join(snapshot, MANIFEST_FILE), Buffer.alloc(MAX_MANIFEST_BYTES + 1, 0x20));
  await assert.rejects(verifySnapshot(snapshot, sha256('oversized manifest'), policy), rejectsCode('manifest-limit'));
});

test('ordinary canonical data above 4 MiB remains rejected with document-limit', () => {
  const value = 'x'.repeat(MAX_DOCUMENT_BYTES);
  assert.ok(Buffer.byteLength(JSON.stringify(value)) > MAX_DOCUMENT_BYTES);
  assert.throws(() => canonicalData(value), rejectsCode('document-limit'));
});
