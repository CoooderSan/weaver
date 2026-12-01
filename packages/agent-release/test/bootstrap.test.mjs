import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { chmod, mkdir, mkdtemp, readdir, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import process from 'node:process';
import test from 'node:test';
import { fileURLToPath, URL } from 'node:url';
import { createManifest, manifestDigest, materializeSnapshot } from '../lib/index.js';

const bootstrap = fileURLToPath(new URL('../bootstrap/host.mjs', import.meta.url));
const policy = { compositions: ['fixture/v1'], capabilities: [] };
const environment = () => ({
  PATH: process.env.PATH,
  NARB_DISABLE_NATIVE_CACHE: '1', NARB_DISABLE_LOCAL_BUILD: '1', NARB_BACKEND: 'napi',
});

async function prepare(t, host) {
  const root = await mkdtemp(join(tmpdir(), 'weaver-bootstrap-test-'));
  t.after(async () => {
    const unlock = async (directory) => {
      await chmod(directory, 0o700);
      for (const entry of await readdir(directory, { withFileTypes: true })) {
        if (entry.isDirectory()) await unlock(join(directory, entry.name));
      }
    };
    await unlock(root);
    await rm(root, { recursive: true });
  });
  const source = join(root, 'source');
  const snapshot = join(root, 'snapshot');
  await mkdir(join(source, 'node_modules', 'fixture'), { recursive: true });
  const files = {
    'host.mjs': host,
    'package.json': JSON.stringify({ type: 'module', imports: { '#inside': './inside.mjs' } }),
    'inside.mjs': 'export default "snapshot";',
    'data.json': '{"value":"json-asset"}',
    'node_modules/fixture/package.json': JSON.stringify({ name: 'fixture', version: '1.0.0',
      exports: { '.': { import: './esm.mjs', require: './cjs.cjs' }, './asset': './asset.json' } }),
    'node_modules/fixture/esm.mjs': 'export default "esm-snapshot";',
    'node_modules/fixture/cjs.cjs': 'module.exports = "cjs-snapshot";',
    'node_modules/fixture/asset.json': '{"value":"package-json-asset"}',
  };
  for (const [path, content] of Object.entries(files)) await writeFile(join(source, path), content);
  // A resolvable parent-package trap must never execute, even with an unrelated cwd.
  await mkdir(join(root, 'node_modules', 'trap'), { recursive: true });
  await writeFile(join(root, 'node_modules', 'trap', 'package.json'), '{"main":"index.cjs"}');
  await writeFile(join(root, 'node_modules', 'trap', 'index.cjs'), 'console.log("TRAP_EXECUTED"); module.exports=42;');
  const manifest = await createManifest(source, { schemaVersion: 1, compositionId: 'fixture/v1', requiredCapabilities: [],
    compatibility: { nodeVersions: [process.versions.node], platforms: [`${process.platform}-${process.arch}`], nodeModuleAbi: process.versions.modules } });
  const digest = manifestDigest(manifest);
  await materializeSnapshot(source, snapshot, manifest, digest, policy);
  const run = (env = environment(), expected = digest) => spawnSync(process.execPath,
    [bootstrap, snapshot, expected, JSON.stringify(policy)], { cwd: root, env, encoding: 'utf8', timeout: 10_000 });
  return { root, source, snapshot, run };
}

test('fixed bootstrap executes copied ESM/CJS, conditional exports, #imports and JSON assets', async (t) => {
  const f = await prepare(t, `
    import value from '#inside';
    import esm from 'fixture';
    import data from './data.json' with { type: 'json' };
    import { createRequire } from 'node:module';
    const require = createRequire(import.meta.url);
    console.log(JSON.stringify([value, esm, require('fixture'), data.value, require('fixture/asset').value]));
  `);
  await writeFile(join(f.source, 'inside.mjs'), 'export default "MUTABLE_SOURCE";');
  const result = f.run();
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(JSON.parse(result.stdout), ['snapshot', 'esm-snapshot', 'cjs-snapshot', 'json-asset', 'package-json-asset']);
});

for (const expression of ["await import('trap')", "require('trap')", "require.resolve('trap')",
  "await import('data:text/javascript,console.log(123)')", "await import('./inside.mjs?alias')",
  "await import('./inside.mjs#alias')", "await import('./%69nside.mjs')"]) {
  test(`refuses module escape before side effects: ${expression}`, async (t) => {
    const f = await prepare(t, `
      import { createRequire } from 'node:module';
      const require = createRequire(import.meta.url);
      ${expression};
      console.log('UNEXPECTED_SUCCESS');
    `);
    const result = f.run();
    assert.equal(result.status, 1);
    assert.equal(result.stdout, '');
    assert.match(result.stderr, /Weaver bootstrap rejected: module-/);
    assert.ok(!result.stderr.includes(f.root));
  });
}

test('digest and byte tampering refuse entrypoint execution', async (t) => {
  const f = await prepare(t, 'console.log("HOST_EXECUTED");');
  const mismatch = f.run(environment(), `sha256:${'0'.repeat(64)}`);
  assert.equal(mismatch.status, 1);
  assert.equal(mismatch.stdout, '');
  assert.match(mismatch.stderr, /manifest-mismatch/);
  await chmod(join(f.snapshot, 'inside.mjs'), 0o600);
  await writeFile(join(f.snapshot, 'inside.mjs'), 'console.log("TAMPER_EXECUTED");');
  const tampered = f.run();
  assert.equal(tampered.status, 1);
  assert.equal(tampered.stdout, '');
  assert.match(tampered.stderr, /inventory-mismatch/);
});

test('rejects ambient search path and native-cache overrides before host import', async (t) => {
  const f = await prepare(t, 'console.log("HOST_EXECUTED");');
  for (const overrides of [{ NODE_PATH: f.root }, { NARB_DISABLE_NATIVE_CACHE: '0' },
    { NARB_DISABLE_LOCAL_BUILD: '' }, { NARB_NATIVE_CACHE_DIR: f.root }, { NARB_BACKEND: 'auto' }]) {
    const result = f.run({ ...environment(), ...overrides });
    assert.equal(result.status, 1);
    assert.equal(result.stdout, '');
    assert.match(result.stderr, /ambient-module-environment|invalid-native-environment/);
  }
});

test('rejects malformed launch arguments and policy before host import', async (t) => {
  const f = await prepare(t, 'console.log("HOST_EXECUTED");');
  for (const args of [[], [f.snapshot], [f.snapshot, 'digest', '{}', 'extra'],
    [f.snapshot, 'digest', '{}'], [f.snapshot, 'digest', 'null'],
    [f.snapshot, 'digest', '{"compositions":[],"capabilities":[1]}'],
    [f.snapshot, 'digest', '{"compositions":[],"capabilities":[],"extra":true}']]) {
    const result = spawnSync(process.execPath, [bootstrap, ...args], {
      cwd: f.root, env: environment(), encoding: 'utf8', timeout: 10_000,
    });
    assert.equal(result.status, 1);
    assert.equal(result.stdout, '');
    assert.match(result.stderr, /^Weaver bootstrap rejected: invalid-bootstrap-(arguments|policy)\n$/);
  }
});
