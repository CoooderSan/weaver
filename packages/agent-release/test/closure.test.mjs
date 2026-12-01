import assert from 'node:assert/strict';
import { chmod, link, lstat, mkdir, mkdtemp, readFile, readdir, rm, symlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import test from 'node:test';
import { prepareInstalledClosure, scanInstalledClosure } from '../lib/closure.js';

const code = (expected) => (error) => error.code === expected;
async function put(path, value) {
  await mkdir(dirname(path), { recursive: true });
  await writeFile(path, typeof value === 'string' || Buffer.isBuffer(value) ? value : JSON.stringify(value));
}
async function fixture(t) {
  const root = await mkdtemp(join(tmpdir(), 'weaver-closure-test-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const sourceRoot = join(root, 'source');
  const entry = join(sourceRoot, 'app');
  const lockfile = join(sourceRoot, 'pnpm-lock.yaml');
  await put(lockfile, 'lockfileVersion: 9\n# installed graph evidence only\n');
  await put(join(entry, 'package.json'), { name: '@fixture/host', version: '1.0.0', dependencies: { a: '1', b: '1' } });
  await put(join(entry, 'lib', 'host.mjs'), 'export const fixture = true;');
  await put(join(entry, '.env'), 'NOT_FOR_RELEASE');
  await put(join(entry, 'tests', 'test.js'), 'NOT_FOR_RELEASE');
  await put(join(entry, 'state', 'run.json'), 'NOT_FOR_RELEASE');
  const pkg = async (instance, manifest, files = {}) => {
    const directory = join(sourceRoot, 'node_modules', '.instances', instance, 'node_modules', manifest.name);
    await put(join(directory, 'package.json'), manifest);
    await put(join(directory, 'index.js'), `export const version = ${JSON.stringify(manifest.version)};`);
    for (const [path, bytes] of Object.entries(files)) await put(join(directory, path), bytes);
    return directory;
  };
  const bind = async (from, name, to) => {
    const target = join(from, 'node_modules', name);
    await mkdir(dirname(target), { recursive: true });
    await symlink(to, target, 'dir');
  };
  const a = await pkg('a', { name: 'a', version: '1.0.0', dependencies: { shared: '1' },
    optionalDependencies: { absent: '*' }, peerDependencies: { b: '*' } });
  const b = await pkg('b', { name: 'b', version: '1.0.0', dependencies: { shared: '2' },
    peerDependencies: { a: '*' }, devDependencies: { 'must-not-read': '*' } });
  const s1 = await pkg('s1', { name: 'shared', version: '1.0.0' }, { 'assets/data.json': '{"fixture":1}', 'native/addon.node': Buffer.from([1, 0, 255]) });
  const s2 = await pkg('s2', { name: 'shared', version: '2.0.0' });
  await bind(entry, 'a', a); await bind(entry, 'b', b);
  await bind(a, 'shared', s1); await bind(a, 'b', b);
  await bind(b, 'shared', s2); await bind(b, 'a', a);
  const options = { sourceRoot, rootPackage: entry, lockfile,
    workspacePackages: [{ directory: entry, include: ['package.json', 'lib'] }] };
  return { root, entry, a, b, s1, s2, pkg, bind, options, destination: join(root, 'prepared') };
}

test('read-only graph retains exact instances, optional absence, peers and cycles', async (t) => {
  const f = await fixture(t);
  const graph = await scanInstalledClosure(f.options);
  assert.equal(graph.instances.length, 5);
  assert.equal(graph.edges.length, 7);
  const byName = (name) => graph.instances.filter((entry) => entry.name === name);
  const a = byName('a')[0]; const b = byName('b')[0];
  const target = (from, name) => graph.edges.find((edge) => edge.from === from && edge.name === name).to;
  assert.notEqual(target(a.id, 'shared'), target(b.id, 'shared'));
  assert.equal(target(a.id, 'b'), b.id);
  assert.equal(target(b.id, 'a'), a.id);
  assert.deepEqual(graph.edges.find((edge) => edge.name === 'absent'), {
    from: a.id, name: 'absent', range: '*', kind: 'optionalDependencies', optional: true, to: null,
  });
  assert.equal(graph.instances.find((entry) => entry.id === graph.rootInstanceId).path, 'node_modules/@fixture/host');
  assert.equal(byName('shared').filter((entry) => entry.path.startsWith('instances/')).length, 1);
  assert.equal(graph.defaults.shared, byName('shared')[0].id);
  assert.ok(Object.isFrozen(graph)); assert.ok(Object.isFrozen(graph.edges[0]));
  assert.throws(() => { graph.edges[0].to = 'bad'; }, TypeError);
  assert.equal(JSON.stringify(graph).includes(f.root), false);
  await assert.rejects(lstat(f.destination), { code: 'ENOENT' });
  assert.deepEqual(await scanInstalledClosure(f.options), graph);
});

test('copies full package assets and hardlinks into fresh regular files; workspace is allowlisted', async (t) => {
  const f = await fixture(t);
  await chmod(join(f.s1, 'index.js'), 0o755);
  await link(join(f.s1, 'index.js'), join(f.s1, 'linked.js'));
  const graph = await prepareInstalledClosure(f.options, f.destination);
  const host = graph.instances.find((entry) => entry.id === graph.rootInstanceId);
  assert.equal(await readFile(join(f.destination, host.path, 'lib/host.mjs'), 'utf8'), 'export const fixture = true;');
  for (const excluded of ['.env', 'tests/test.js', 'state/run.json', 'node_modules/a']) {
    await assert.rejects(lstat(join(f.destination, host.path, excluded)), { code: 'ENOENT' });
  }
  const shared = graph.instances.find((entry) => entry.name === 'shared' && entry.version === '1.0.0');
  assert.deepEqual(await readFile(join(f.destination, shared.path, 'native/addon.node')), Buffer.from([1, 0, 255]));
  assert.equal(await readFile(join(f.destination, shared.path, 'assets/data.json'), 'utf8'), '{"fixture":1}');
  const original = await lstat(join(f.s1, 'index.js'));
  const copy = await lstat(join(f.destination, shared.path, 'index.js'));
  assert.equal(copy.nlink, 1); assert.notEqual(copy.ino, original.ino);
  assert.equal(copy.mode & 0o777, 0o755);
  assert.equal((await lstat(join(f.destination, shared.path, 'linked.js'))).nlink, 1);
  assert.equal(await readFile(join(f.destination, graph.lockfile.path), 'utf8'), await readFile(f.options.lockfile, 'utf8'));
  assert.deepEqual(JSON.parse(await readFile(join(f.destination, 'closure.json'), 'utf8')), graph);
  const walk = async (directory) => {
    for (const entry of await readdir(directory, { withFileTypes: true })) {
      assert.equal(entry.isSymbolicLink(), false);
      if (entry.isDirectory()) await walk(join(directory, entry.name));
    }
  };
  await walk(f.destination);
  await put(join(f.s1, 'assets/data.json'), 'source changed');
  assert.equal(await readFile(join(f.destination, shared.path, 'assets/data.json'), 'utf8'), '{"fixture":1}');
});

test('same name/version with different peer contexts retains separate realpath identities', async (t) => {
  const f = await fixture(t);
  await put(join(f.s2, 'package.json'), { name: 'shared', version: '1.0.0', peerDependencies: { a: '*' } });
  await f.bind(f.s2, 'a', f.a);
  const graph = await scanInstalledClosure(f.options);
  const instances = graph.instances.filter((entry) => entry.name === 'shared');
  assert.equal(instances.length, 2); assert.equal(instances[0].version, instances[1].version);
  assert.notEqual(instances[0].id, instances[1].id);
  assert.equal(graph.edges.filter((edge) => edge.from === instances[1].id && edge.kind === 'peerDependencies').length, 1);
});

test('optional override and optional peer are recorded without installing anything', async (t) => {
  const f = await fixture(t);
  await put(join(f.a, 'package.json'), { name: 'a', version: '1', dependencies: { absent: '1' },
    optionalDependencies: { absent: '2' }, peerDependencies: { absentPeer: '*' }, peerDependenciesMeta: { absentPeer: { optional: true } } });
  const graph = await scanInstalledClosure(f.options);
  assert.deepEqual(graph.edges.filter((edge) => edge.name === 'absent').map((edge) => [edge.range, edge.optional, edge.to]), [['2', true, null]]);
  assert.equal(graph.edges.find((edge) => edge.name === 'absentPeer').optional, true);
});

test('missing required dependencies or peers fail; no destination is created', async (t) => {
  const f = await fixture(t);
  for (const kind of ['dependencies', 'peerDependencies']) {
    await put(join(f.a, 'package.json'), { name: 'a', version: '1', [kind]: { missing: '*' } });
    await assert.rejects(prepareInstalledClosure(f.options, f.destination), code('closure-required-missing'));
    await assert.rejects(lstat(f.destination), { code: 'ENOENT' });
  }
});

test('workspace dependency requires its own explicit build/assets selection', async (t) => {
  const f = await fixture(t);
  const dependency = join(f.options.sourceRoot, 'workspace-plugin');
  await put(join(dependency, 'package.json'), { name: 'workspace-plugin', version: '1' });
  await put(join(dependency, 'lib/index.js'), 'export {};');
  await put(join(dependency, '.env'), 'EXCLUDE');
  await put(join(f.a, 'package.json'), { name: 'a', version: '1', dependencies: { 'workspace-plugin': '*' } });
  await f.bind(f.a, 'workspace-plugin', dependency);
  await assert.rejects(scanInstalledClosure(f.options), code('closure-workspace-selection-required'));
  const options = { ...f.options, workspacePackages: [...f.options.workspacePackages, { directory: dependency, include: ['package.json', 'lib'] }] };
  const graph = await prepareInstalledClosure(options, f.destination);
  const instance = graph.instances.find((entry) => entry.name === 'workspace-plugin');
  assert.deepEqual(instance.include, ['lib', 'package.json']);
  await assert.rejects(lstat(join(f.destination, instance.path, '.env')), { code: 'ENOENT' });
});

test('rejects unsafe, overlapping or absent workspace selections', async (t) => {
  const f = await fixture(t);
  for (const include of [[], ['.'], ['../app'], ['package.json', '.env'], ['package.json', 'tests'],
    ['package.json', 'state'], ['package.json', 'node_modules'], ['package.json', 'lib', 'lib/host.mjs']]) {
    await assert.rejects(scanInstalledClosure({ ...f.options, workspacePackages: [{ directory: f.entry, include }] }));
  }
  await assert.rejects(scanInstalledClosure({ ...f.options, workspacePackages: [] }), code('closure-workspace-selection-required'));
  await assert.rejects(prepareInstalledClosure({ ...f.options, workspacePackages: [{ directory: f.entry, include: ['package.json', 'absent'] }] }, f.destination));
  await assert.rejects(lstat(f.destination), { code: 'ENOENT' });
});

test('internal content links become files while escaping links and cycles are rejected', async (t) => {
  const f = await fixture(t);
  await symlink('assets/data.json', join(f.s1, 'alias.json'));
  await symlink('assets', join(f.s1, 'alias-assets'), 'dir');
  const graph = await prepareInstalledClosure(f.options, f.destination);
  const instance = graph.instances.find((entry) => entry.name === 'shared' && entry.version === '1.0.0');
  assert.equal((await lstat(join(f.destination, instance.path, 'alias.json'))).isFile(), true);
  assert.equal(await readFile(join(f.destination, instance.path, 'alias-assets/data.json'), 'utf8'), '{"fixture":1}');
  await symlink(f.options.lockfile, join(f.s2, 'escape'));
  await assert.rejects(prepareInstalledClosure(f.options, join(f.root, 'escape-copy')), code('closure-content-escape'));
  const other = await fixture(t);
  await symlink('.', join(other.s2, 'cycle'), 'dir');
  await assert.rejects(prepareInstalledClosure(other.options, other.destination), code('closure-content-cycle'));
});

test('workspace symlink cannot smuggle unselected state or tests', async (t) => {
  const f = await fixture(t);
  await symlink('../state/run.json', join(f.entry, 'lib/state.json'));
  await assert.rejects(prepareInstalledClosure(f.options, f.destination), code('closure-content-unselected'));
});

test('a selected build directory containing credentials is rejected before copying', async (t) => {
  const f = await fixture(t);
  await put(join(f.entry, 'lib/.env.production'), 'SECRET');
  await assert.rejects(prepareInstalledClosure(f.options, f.destination), code('closure-content-unselected'));
  await assert.rejects(lstat(f.destination), { code: 'ENOENT' });
});

test('case-folded package directory collisions fail before copying', async (t) => {
  const f = await fixture(t);
  await put(join(f.a, 'package.json'), { name: 'Conflicting', version: '1' });
  await put(join(f.b, 'package.json'), { name: 'conflicting', version: '1' });
  await assert.rejects(prepareInstalledClosure(f.options, f.destination), code('closure-path-conflict'));
  await assert.rejects(lstat(f.destination), { code: 'ENOENT' });
});

test('refuses existing and overlapping destinations, preserving existing content', async (t) => {
  const f = await fixture(t);
  await put(join(f.destination, 'keep'), 'existing');
  await assert.rejects(prepareInstalledClosure(f.options, f.destination), code('closure-destination-exists'));
  assert.equal(await readFile(join(f.destination, 'keep'), 'utf8'), 'existing');
  await assert.rejects(prepareInstalledClosure(f.options, join(f.entry, 'build-output')), code('closure-overlapping-roots'));
  await assert.rejects(prepareInstalledClosure(f.options, f.options.sourceRoot), code('closure-overlapping-roots'));
});

test('external package resolutions and external lockfile evidence are refused', async (t) => {
  const f = await fixture(t);
  const external = join(f.root, 'external');
  await put(join(external, 'package.json'), { name: 'outside', version: '1' });
  await put(join(f.a, 'package.json'), { name: 'a', version: '1', dependencies: { outside: '*' } });
  await f.bind(f.a, 'outside', external);
  await assert.rejects(scanInstalledClosure(f.options), code('closure-source-escape'));
  await assert.rejects(scanInstalledClosure({ ...f.options, lockfile: join(external, 'package.json') }), code('closure-source-escape'));
});

test('npm alias binding name differs from package name without changing instance identity', async (t) => {
  const f = await fixture(t);
  await put(join(f.a, 'package.json'), { name: 'a', version: '1', dependencies: { renamed: 'npm:shared@1' } });
  await f.bind(f.a, 'renamed', f.s1);
  const graph = await scanInstalledClosure(f.options);
  const edge = graph.edges.find((edge) => edge.name === 'renamed');
  assert.equal(graph.instances.find((entry) => entry.id === edge.to).name, 'shared');
});
