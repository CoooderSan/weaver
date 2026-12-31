import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { chmod, mkdir, mkdtemp, readFile, readdir, rename, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL, fileURLToPath, URL } from 'node:url';
import test from 'node:test';
import {
  createProviderNeutralEchoAgent, manifestDigest, normalizeCodeArtifact,
  packCodeArtifact, publishProviderNeutralAgent, sha256, unpackCodeArtifact,
  verifyAgentDocument, verifySnapshot,
} from '../lib/index.js';

const policy = { compositions: ['fixture/v1'], capabilities: [] };
const cli = fileURLToPath(new URL('../bin/pack.mjs', import.meta.url));
const json = value => Buffer.from(JSON.stringify(value));

async function fixture(t) {
  const root = await mkdtemp(join(tmpdir(), 'bundle-'));
  async function writable(path) {
    await chmod(path, 0o700);
    for (const entry of await readdir(path, { withFileTypes: true })) {
      if (entry.isDirectory()) await writable(join(path, entry.name));
    }
  }
  t.after(async () => {
    await writable(root);
    await rm(root, { recursive: true });
  });
  const app = join(root, 'app');
  const lockfile = join(app, 'pnpm-lock.yaml');
  await mkdir(app);
  await writeFile(lockfile, "lockfileVersion: '9.0'\n");
  await writeFile(join(app, 'package.json'), json({
    name: 'demo', version: '1.0.0', dependencies: { libx: '1.0.0' }, devDependencies: { compiler: '1.0.0' },
  }));
  await writeFile(join(app, 'index.mjs'), "import x from 'libx'; export default () => x;");
  for (const name of ['libx', 'compiler']) {
    const dir = join(app, 'node_modules', name);
    await mkdir(dir, { recursive: true });
    await writeFile(join(dir, 'package.json'), json({ name, version: '1.0.0', exports: './index.mjs' }));
    await writeFile(join(dir, 'index.mjs'), "export default 'ready'");
  }
  const options = {
    sourceRoot: app, rootPackage: app, lockfile, compositionId: 'fixture/v1', entrypoint: 'index.mjs',
    workspacePackages: [{ directory: app, include: ['index.mjs', 'package.json'] }],
  };
  return { root, app, options, ...await packCodeArtifact(options) };
}

test('same production closure packs reproducibly and materializes in cold directories', async t => {
  const { root, app, options, bytes, codeArtifact } = await fixture(t);
  assert.deepEqual(await packCodeArtifact(options), { bytes, codeArtifact });
  const upgraded = await packCodeArtifact({ ...options, harnessVersion: '1.4.0' });
  assert.notEqual(upgraded.codeArtifact.digest, codeArtifact.digest);
  assert.notEqual(upgraded.codeArtifact.manifestDigest, codeArtifact.manifestDigest);
  await assert.rejects(unpackCodeArtifact(bytes, join(root, 'wrong'), { ...codeArtifact, harnessVersion: '1.4.0' }, policy),
    { code: 'incompatible-harness' });
  assert.equal(sha256(bytes), codeArtifact.digest);
  const { manifest } = JSON.parse(bytes);
  assert.equal(manifestDigest(manifest), codeArtifact.manifestDigest);
  assert.ok(!manifest.files.some(f => f.path.includes('compiler')));
  assert.ok(manifest.files.some(f => f.path === 'node_modules/libx/index.mjs'));
  await rename(app, join(root, 'hidden'));
  for (const name of ['cold-a', 'cold-b']) {
    const destination = join(root, name);
    await unpackCodeArtifact(bytes, destination, codeArtifact, policy);
    assert.deepEqual(await verifySnapshot(destination, codeArtifact.manifestDigest, policy), manifest);
    assert.equal((await import(pathToFileURL(join(destination, 'host.mjs')))).default(), 'ready');
    await assert.rejects(unpackCodeArtifact(bytes, destination, codeArtifact, policy), { code: 'bundle-io-failure' });
  }
});

test('CLI names objects by byte digest and reuses identical output', async t => {
  const { root, app, codeArtifact, bytes } = await fixture(t);
  const target = join(root, 'objects');
  for (let i = 0; i < 2; i++) {
    const result = spawnSync(process.execPath, [cli, app, 'index.mjs', 'fixture/v1', target], { encoding: 'utf8' });
    assert.equal(result.status, 0, result.stderr);
    assert.deepEqual(JSON.parse(result.stdout), codeArtifact);
    assert.deepEqual(await readFile(join(target, codeArtifact.digest.slice(7) + '.json')), bytes);
  }
});

test('document digest binds the exact descriptor and never accepts a URL', async t => {
  const { codeArtifact } = await fixture(t);
  const definition = createProviderNeutralEchoAgent(sha256('base'));
  const plain = publishProviderNeutralAgent(definition);
  const pub = publishProviderNeutralAgent({ ...definition, codeArtifact });
  assert.deepEqual(pub.definition.codeArtifact, codeArtifact);
  assert.equal(Object.hasOwn(plain.definition, 'codeArtifact'), false);
  assert.notEqual(plain.documentDigest, pub.documentDigest);
  assert.deepEqual(verifyAgentDocument(pub.documentCanonical, pub.documentDigest,
    { ...definition, requiredTools: [] }).codeArtifact, codeArtifact);
  for (const patch of [{ digest: 'bad' }, { uri: 'file:///tmp' }, { platform: 'x86' }, { nodeModuleAbi: '-1' },
    { harnessVersion: 'latest' }, { format: 'other' }, { nodeVersion: '0.00.1' }]) {
    assert.throws(() => normalizeCodeArtifact({ ...codeArtifact, ...patch }));
  }
});

test('invalid content, compatibility, inventory or entrypoint fails closed', async t => {
  const { root, bytes, codeArtifact, options } = await fixture(t);
  const dest = join(root, 'rejected');
  await assert.rejects(unpackCodeArtifact(bytes, join(root, 'missing-parent', 'snapshot'), codeArtifact, policy),
    { code: 'ENOENT' });
  await assert.rejects(unpackCodeArtifact(Buffer.from('broken'), dest, codeArtifact, policy), { code: 'bundle-digest-mismatch' });
  await assert.rejects(unpackCodeArtifact(bytes, dest, { ...codeArtifact, manifestDigest: sha256('other') }, policy),
    { code: 'manifest-mismatch' });
  await assert.rejects(unpackCodeArtifact(bytes, dest, { ...codeArtifact, nodeVersion: '1.2.3' }, policy),
    { code: 'incompatible-runtime' });
  await assert.rejects(unpackCodeArtifact(bytes, dest, codeArtifact, { ...policy, compositions: [] }),
    { code: 'unknown-composition' });
  const content = JSON.parse(bytes);
  content.files['host.mjs'] = 'c2VjcmV0';
  const altered = json(content);
  await assert.rejects(unpackCodeArtifact(altered, dest, { ...codeArtifact, digest: sha256(altered) }, policy),
    { code: 'bundle-content-mismatch' });
  content.files['../outside'] = 'YQ==';
  const extra = json(content);
  await assert.rejects(unpackCodeArtifact(extra, dest, { ...codeArtifact, digest: sha256(extra) }, policy),
    { code: 'invalid-fields' });
  await assert.rejects(packCodeArtifact({ ...options, entrypoint: 'missing.js' }), { code: 'missing-code-entrypoint' });
  await assert.rejects(readFile(join(root, 'outside')), { code: 'ENOENT' });
  await assert.rejects(readdir(dest), { code: 'ENOENT' });
});
