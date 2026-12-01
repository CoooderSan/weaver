import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { chmod, mkdir, mkdtemp, readFile, readdir, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import test from 'node:test';
import { fileURLToPath, URL } from 'node:url';
import { prepareInstalledClosure } from '../lib/closure.js';
import { canonicalData, createManifest, manifestDigest, materializeSnapshot } from '../lib/index.js';

const bootstrap = fileURLToPath(new URL('../bootstrap/host.mjs', import.meta.url));
const policy = { compositions: ['fixture/v1'], capabilities: [] };

async function putClosureFile(path, value) {
  await mkdir(dirname(path), { recursive: true });
  await writeFile(path, typeof value === 'string' ? value : JSON.stringify(value));
}

async function sealedClosure(t, host, alterGraph) {
  const root = await mkdtemp(join(tmpdir(), 'weaver-bootstrap-closure-'));
  t.after(async () => {
    const unlock = async path => {
      await chmod(path, 0o700);
      for (const entry of await readdir(path, { withFileTypes: true })) {
        if (entry.isDirectory()) await unlock(join(path, entry.name));
      }
    };
    await unlock(root);
    await rm(root, { recursive: true });
  });
  const source = join(root, 'source');
  const app = join(source, 'app');
  const lockfile = join(source, 'pnpm-lock.yaml');
  await putClosureFile(lockfile, 'lockfileVersion: 9\n');
  await putClosureFile(join(app, 'package.json'), { name: 'fixture-host', version: '1', dependencies: { a: '*', b: '*' } });
  for (const [name, version] of [['a', '1'], ['b', '2']]) {
    const pkg = join(app, 'node_modules', name);
    await putClosureFile(join(pkg, 'package.json'), { name, version: '1',
      dependencies: { shared: version, ...(name === 'b' ? { optional: '*' } : {}) },
      ...(name === 'a' ? { optionalDependencies: { optional: '*' } } : {}),
      exports: { '.': { import: './entry.mjs', require: './entry.cjs' }, './optional': './optional.mjs' } });
    await putClosureFile(join(pkg, 'entry.mjs'), "export {default} from 'shared';");
    await putClosureFile(join(pkg, 'entry.cjs'), "module.exports=require('shared');");
    await putClosureFile(join(pkg, 'optional.mjs'), "import 'optional'; console.log('OPTIONAL_BODY');");
    await putClosureFile(join(pkg, 'node_modules/shared/package.json'), { name: 'shared', version,
      exports: { '.': { import: './entry.mjs', require: './entry.cjs' } } });
    await putClosureFile(join(pkg, 'node_modules/shared/entry.mjs'), `export default '${version}:esm';`);
    await putClosureFile(join(pkg, 'node_modules/shared/entry.cjs'), `module.exports='${version}:cjs';`);
    if (name === 'b') {
      await putClosureFile(join(pkg, 'node_modules/optional/package.json'), { name: 'optional', version: '1', main: 'entry.cjs' });
      await putClosureFile(join(pkg, 'node_modules/optional/entry.cjs'), "console.log('TRAP'); module.exports=1;");
    }
  }
  const staging = join(root, 'staging');
  await prepareInstalledClosure({ sourceRoot: source, rootPackage: app, lockfile,
    workspacePackages: [{ directory: app, include: ['package.json'] }] }, staging);
  await putClosureFile(join(staging, 'host.mjs'), host);
  if (alterGraph) {
    const graph = JSON.parse(await readFile(join(staging, 'closure.json'), 'utf8'));
    alterGraph(graph);
    await putClosureFile(join(staging, 'closure.json'), canonicalData(graph));
  }
  const manifest = await createManifest(staging, { schemaVersion: 1, compositionId: 'fixture/v1', requiredCapabilities: [],
    compatibility: { nodeVersions: [process.versions.node], platforms: [`${process.platform}-${process.arch}`], nodeModuleAbi: process.versions.modules } });
  const digest = manifestDigest(manifest);
  const snapshot = join(root, 'snapshot');
  await materializeSnapshot(staging, snapshot, manifest, digest, policy);
  const result = spawnSync(process.execPath, [bootstrap, snapshot, digest, JSON.stringify(policy)], {
    cwd: root, env: { PATH: process.env.PATH, NARB_DISABLE_NATIVE_CACHE: '1', NARB_DISABLE_LOCAL_BUILD: '1', NARB_BACKEND: 'napi' },
    encoding: 'utf8', timeout: 10_000,
  });
  return { result, root };
}

test('trusted bootstrap routes sealed exact ESM and CJS instances through inventory gates', async t => {
  const { result } = await sealedClosure(t, `
    import a from 'a'; import b from 'b'; import {createRequire} from 'node:module';
    const require=createRequire(import.meta.url);
    console.log(JSON.stringify([a,b,require('a'),require('b')]));
  `);
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(JSON.parse(result.stdout), ['1:esm', '2:esm', '1:cjs', '2:cjs']);
});

test('sealed optional absence cannot fall through to another installed default', async t => {
  const { result, root } = await sealedClosure(t, "import 'a/optional'; console.log('HOST_BODY');");
  assert.equal(result.status, 1);
  assert.equal(result.stdout, '');
  assert.match(result.stderr, /closure-routing-optional-missing/);
  assert.equal(result.stderr.includes(root), false);
});

test('sealed graph with omitted manifest dependency fails before fixed Host effects', async t => {
  const { result, root } = await sealedClosure(t, "console.log('HOST_BODY');", graph => {
    const a = graph.instances.find(instance => instance.name === 'a');
    graph.edges = graph.edges.filter(edge => edge.from !== a.id || edge.name !== 'optional');
  });
  assert.equal(result.status, 1);
  assert.equal(result.stdout, '');
  assert.match(result.stderr, /closure-routing-declarations/);
  assert.equal(result.stderr.includes(root), false);
});

test('inventory membership alone cannot authorize cross-instance private file imports', async t => {
  const { result } = await sealedClosure(t, "import './node_modules/b/entry.mjs'; console.log('HOST_BODY');");
  assert.equal(result.status, 1);
  assert.equal(result.stdout, '');
  assert.match(result.stderr, /closure-routing-cross-instance/);
});
