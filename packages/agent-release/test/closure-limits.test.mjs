import assert from 'node:assert/strict';
import { lstat, mkdir, mkdtemp, open, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { prepareInstalledClosure, scanInstalledClosure } from '../lib/closure.js';
import { MAX_FILE_BYTES } from '../lib/manifest.js';

async function minimalClosure(t, manifest = { name: 'fixture', version: '1' }) {
  const root = await mkdtemp(join(tmpdir(), 'weaver-closure-limits-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const sourceRoot = join(root, 'source');
  const rootPackage = join(sourceRoot, 'app');
  await mkdir(join(rootPackage, 'lib'), { recursive: true });
  await writeFile(join(rootPackage, 'package.json'), JSON.stringify(manifest));
  await writeFile(join(rootPackage, 'lib', 'entry.js'), 'export {};');
  const lockfile = join(sourceRoot, 'pnpm-lock.yaml');
  await writeFile(lockfile, 'lockfileVersion: 9\n');
  return {
    options: { sourceRoot, rootPackage, lockfile,
      workspacePackages: [{ directory: rootPackage, include: ['package.json', 'lib'] }] },
    destination: join(root, 'prepared'),
  };
}

test('oversized dependency maps reject before resolution or destination creation', async t => {
  const f = await minimalClosure(t, { name: 'fixture', version: '1',
    optionalDependencies: Object.fromEntries(Array.from({ length: 2049 }, (_, i) => [`dep-${i}`, '*'])) });
  await assert.rejects(scanInstalledClosure(f.options), { code: 'closure-graph-limit' });
  await assert.rejects(prepareInstalledClosure(f.options, f.destination), { code: 'closure-graph-limit' });
  await assert.rejects(lstat(f.destination), { code: 'ENOENT' });
});

test('file byte limit is enforced before reading sparse content or creating staging', async t => {
  const f = await minimalClosure(t);
  const path = join(f.options.rootPackage, 'lib', 'oversized.bin');
  const file = await open(path, 'wx');
  try { await file.truncate(MAX_FILE_BYTES + 1); } finally { await file.close(); }
  await assert.rejects(prepareInstalledClosure(f.options, f.destination), { code: 'closure-file-limit' });
  await assert.rejects(lstat(f.destination), { code: 'ENOENT' });
  assert.equal((await lstat(path)).size, MAX_FILE_BYTES + 1);
});

test('overdeep output paths reject before copying any selected file', async t => {
  const f = await minimalClosure(t);
  const deep = join(f.options.rootPackage, 'lib', ...Array(64).fill('d'));
  await mkdir(deep, { recursive: true });
  await writeFile(join(deep, 'asset'), 'fixture');
  await assert.rejects(prepareInstalledClosure(f.options, f.destination), { code: 'invalid-path' });
  await assert.rejects(lstat(f.destination), { code: 'ENOENT' });
});

test('empty directories are omitted while allowed file bytes are preserved', async t => {
  const f = await minimalClosure(t);
  await mkdir(join(f.options.rootPackage, 'lib', 'empty'));
  const graph = await prepareInstalledClosure(f.options, f.destination);
  const entry = graph.instances.find(instance => instance.id === graph.rootInstanceId);
  assert.ok(entry);
  assert.equal(await readFile(join(f.destination, entry.path, 'lib', 'entry.js'), 'utf8'), 'export {};');
  await assert.rejects(lstat(join(f.destination, entry.path, 'lib', 'empty')), { code: 'ENOENT' });
});
