import assert from 'node:assert/strict';
import { chmod, link, mkdir, mkdtemp, readFile, readdir, rm, stat, symlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { URL } from 'node:url';
import test from 'node:test';
import { MANIFEST_FILE, canonicalData, parseCanonicalData, sha256, canonicalManifest, manifestDigest,
  normalizeManifest, createManifest, materializeSnapshot, verifySnapshot, createTrustedCatalog,
  canonicalAgentDocument, agentDocumentDigest, verifyAgentDocument, assertBootstrapEnvironment } from '../lib/index.js';

const metadata = () => ({ schemaVersion: 1, compositionId: 'fixture/v1', requiredCapabilities: ['tool.read'],
  compatibility: { nodeVersions: [process.versions.node], platforms: [`${process.platform}-${process.arch}`], nodeModuleAbi: process.versions.modules } });
const policy = { compositions: ['fixture/v1'], capabilities: ['tool.read'] };
const rejectsCode = (code) => (error) => error.code === code;

async function fixture(t) {
  const root = await mkdtemp(join(tmpdir(), 'weaver-release-test-'));
  t.after(async () => {
    const writable = async (path) => {
      await chmod(path, 0o700);
      for (const item of await readdir(path, { withFileTypes: true })) {
        if (item.isDirectory()) await writable(join(path, item.name));
      }
    };
    await writable(root);
    await rm(root, { recursive: true });
  });
  const source = join(root, 'source');
  const snapshot = join(root, 'snapshot');
  await mkdir(join(source, 'node_modules', 'fixture', 'native'), { recursive: true });
  const files = {
    'host.mjs': 'export const name = "fixture";',
    'package.json': '{"type":"module","dependencies":{"fixture":"1.0.0"}}',
    'pnpm-lock.yaml': 'lockfileVersion: 9',
    'node_modules/fixture/package.json': '{"name":"fixture","version":"1.0.0"}',
    'node_modules/fixture/index.js': 'export const read = () => 1;',
    'node_modules/fixture/native/fixture.node': Buffer.from([0, 255, 1, 42]),
  };
  for (const [path, content] of Object.entries(files)) await writeFile(join(source, path), content);
  const manifest = await createManifest(source, metadata());
  const expected = manifestDigest(manifest);
  const install = () => materializeSnapshot(source, snapshot, manifest, expected, policy);
  return { root, source, snapshot, manifest, expected, install };
}

test('physical copy inventories all dependency and native bytes; source changes do not alter snapshot', async (t) => {
  const f = await fixture(t);
  await f.install();
  assert.equal(f.manifest.files.length, 6);
  assert.deepEqual(await verifySnapshot(f.snapshot, f.expected, policy), f.manifest);
  await writeFile(join(f.source, 'host.mjs'), 'changed workspace');
  assert.equal(await readFile(join(f.snapshot, 'host.mjs'), 'utf8'), 'export const name = "fixture";');
  assert.deepEqual(await verifySnapshot(f.snapshot, f.expected, policy), f.manifest);
  await assert.rejects(f.install); // cannot silently replace an existing install
});

for (const path of ['host.mjs', 'pnpm-lock.yaml', 'node_modules/fixture/index.js', 'node_modules/fixture/native/fixture.node']) {
  test(`reject content tamper: ${path}`, async (t) => {
    const f = await fixture(t); await f.install();
    await chmod(join(f.snapshot, path), 0o600); await writeFile(join(f.snapshot, path), 'tampered');
    await assert.rejects(verifySnapshot(f.snapshot, f.expected, policy), rejectsCode('inventory-mismatch'));
  });
}

for (const action of ['add', 'delete', 'symlink', 'hardlink', 'empty-directory']) {
  test(`reject ${action} in installed inventory`, async (t) => {
    const f = await fixture(t); await f.install(); await chmod(f.snapshot, 0o700);
    if (action === 'add') await writeFile(join(f.snapshot, 'extra.js'), 'unexpected');
    if (action === 'delete') await rm(join(f.snapshot, 'host.mjs'));
    if (action === 'symlink') { await rm(join(f.snapshot, 'host.mjs')); await symlink(join(f.source, 'host.mjs'), join(f.snapshot, 'host.mjs')); }
    if (action === 'hardlink') await link(join(f.snapshot, 'host.mjs'), join(f.snapshot, 'alias.mjs'));
    if (action === 'empty-directory') await mkdir(join(f.snapshot, 'extra'));
    await assert.rejects(verifySnapshot(f.snapshot, f.expected, policy));
  });
}

test('source links (including dependency directories) rejected instead of following outside workspace', async (t) => {
  const f = await fixture(t);
  await symlink(f.root, join(f.source, 'outside'));
  await assert.rejects(createManifest(f.source, metadata()), rejectsCode('link-rejected'));
  await assert.rejects(f.install, rejectsCode('link-rejected'));
});

test('tampered manifest cannot nominate its own trusted digest', async (t) => {
  const f = await fixture(t); await f.install();
  const entries = [{ releaseId: 'approved', snapshotRoot: f.snapshot, manifestDigest: f.expected, compositionId: 'fixture/v1' }];
  const catalog = createTrustedCatalog(entries);
  const altered = { ...f.manifest, requiredCapabilities: [] };
  entries[0].manifestDigest = manifestDigest(altered);
  await chmod(join(f.snapshot, MANIFEST_FILE), 0o600);
  await writeFile(join(f.snapshot, MANIFEST_FILE), canonicalManifest(altered));
  await assert.rejects(catalog.verify('approved', policy), rejectsCode('manifest-mismatch'));
  await assert.rejects(catalog.verify('unknown', policy), rejectsCode('unknown-release'));
});

test('catalog digest stable by entry identity and independent of installation path', async (t) => {
  const f = await fixture(t); await f.install();
  const entry = { releaseId: 'approved', snapshotRoot: f.snapshot, manifestDigest: f.expected, compositionId: 'fixture/v1' };
  const catalog = createTrustedCatalog([entry]);
  assert.equal(catalog.digest, createTrustedCatalog([{ ...entry, snapshotRoot: f.source }]).digest);
  assert.deepEqual(await catalog.verify('approved', policy), f.manifest);
  await assert.rejects(createTrustedCatalog([{ ...entry, compositionId: 'wrong' }]).verify('approved', policy), rejectsCode('composition-mismatch'));
});

test('unknown composition/capability/runtime reject without importing any release code', async (t) => {
  const f = await fixture(t); await f.install();
  await assert.rejects(verifySnapshot(f.snapshot, f.expected, { ...policy, compositions: [] }), rejectsCode('unknown-composition'));
  await assert.rejects(verifySnapshot(f.snapshot, f.expected, { ...policy, capabilities: [] }), rejectsCode('missing-capability'));
  for (const compatibility of [
    { ...f.manifest.compatibility, nodeVersions: ['0.0.0'] },
    { ...f.manifest.compatibility, platforms: [process.platform === 'linux' ? 'darwin-x64' : 'linux-x64'] },
    { ...f.manifest.compatibility, nodeModuleAbi: '1' },
  ]) {
    const manifest = { ...f.manifest, compatibility };
    await assert.rejects(materializeSnapshot(f.source, join(f.root, 'incompatible'), manifest, manifestDigest(manifest), policy), rejectsCode('incompatible-runtime'));
  }
});

test('manifest canonical format is sorted and fixed-order; noncanonical on-disk input rejects', async (t) => {
  const f = await fixture(t);
  assert.equal(canonicalManifest({ ...f.manifest, files: [...f.manifest.files].reverse() }), canonicalManifest(f.manifest));
  assert.match(canonicalManifest(f.manifest), /^\{"schemaVersion":1,"compositionId":"fixture\/v1","requiredCapabilities":/);
  await f.install(); await chmod(join(f.snapshot, MANIFEST_FILE), 0o600);
  await writeFile(join(f.snapshot, MANIFEST_FILE), JSON.stringify(f.manifest, null, 2));
  await assert.rejects(verifySnapshot(f.snapshot, f.expected, policy), rejectsCode('noncanonical-manifest'));
});

test('path escapes, reserved/case-conflicting paths, limits and unknown fields reject', async (t) => {
  const f = await fixture(t);
  for (const path of ['../escape', '/absolute', 'a//b', 'a/./b', 'a\\b', 'a%2fb', 'C:drive', 'aux.txt', 'a.', MANIFEST_FILE, 'Weaver-release.json', `${MANIFEST_FILE}/child`]) {
    assert.throws(() => normalizeManifest({ ...f.manifest, files: [{ ...f.manifest.files[0], path }] }));
  }
  assert.throws(() => normalizeManifest({ ...f.manifest, injectedModule: '/tmp/evil.js' }));
  assert.throws(() => normalizeManifest({ ...f.manifest, files: [{ ...f.manifest.files[0], size: Number.MAX_SAFE_INTEGER }] }));
  assert.throws(() => normalizeManifest({ ...f.manifest, files: [{ ...f.manifest.files[0], path: 'A' }, { ...f.manifest.files[0], path: 'a' }] }));
  assert.throws(() => normalizeManifest({ ...f.manifest, files: [{ ...f.manifest.files[0], path: 'a' }, { ...f.manifest.files[0], path: 'a/b' }] }));
  assert.throws(() => normalizeManifest({ ...f.manifest, files: [{ ...f.manifest.files[0], path: 'Dir/a' }, { ...f.manifest.files[0], path: 'dir/b' }] }));
  await assert.rejects(materializeSnapshot(f.source, join(f.source, 'nested'), f.manifest, f.expected, policy), rejectsCode('overlapping-roots'));
});

test('source changed after manifest construction refuses physical installation', async (t) => {
  const f = await fixture(t);
  await writeFile(join(f.source, 'host.mjs'), 'different approved bytes?');
  await assert.rejects(f.install, rejectsCode('inventory-mismatch'));
});

test('native helper execute bit is integrity-covered without preserving write or special bits', async (t) => {
  const f = await fixture(t);
  await chmod(join(f.source, 'host.mjs'), 0o755);
  const manifest = await createManifest(f.source, metadata());
  const expected = manifestDigest(manifest);
  assert.notEqual(expected, f.expected);
  await materializeSnapshot(f.source, f.snapshot, manifest, expected, policy);
  assert.equal((await stat(join(f.snapshot, 'host.mjs'))).mode & 0o7777, 0o555);
  await chmod(join(f.snapshot, 'host.mjs'), 0o444);
  await assert.rejects(verifySnapshot(f.snapshot, expected, policy), rejectsCode('inventory-mismatch'));
});

test('ambient loaders/module search paths are rejected before host import', () => {
  assert.doesNotThrow(() => assertBootstrapEnvironment({}, ['--enable-source-maps']));
  for (const env of [{ NODE_PATH: '/tmp/modules' }, { NODE_OPTIONS: '--require=/tmp/hooks.cjs' }]) {
    assert.throws(() => assertBootstrapEnvironment(env, []), rejectsCode('ambient-module-environment'));
  }
  for (const flag of ['--import=hook', '--require', '-rhook', '--loader=hook', '--experimental-loader', '--conditions=unsafe', '--eval=code']) {
    assert.throws(() => assertBootstrapEnvironment({}, [flag]), rejectsCode('ambient-module-arguments'));
  }
});

test('portable canonical JSON golden string; duplicate keys and noncanonical spelling reject', () => {
  const text = '{"a":[true,null,9007199254740991],"z":"中文😀\\n","é":"/"}';
  assert.equal(canonicalData({ é: '/', z: '中文😀\n', a: [true, null, 9007199254740991] }), text);
  assert.equal(canonicalData(parseCanonicalData(text)), text);
  assert.equal(sha256('abc'), 'sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad');
  for (const input of ['{"a":1,"a":2}', '{ "a":1}', '1e0', '-0', '"\\u0061"', '"\\ud800"']) assert.throws(() => parseCanonicalData(input));
  for (const input of [NaN, Infinity, -0, 1.1, 9007199254740992, '\ud800', '\udc00', undefined, new Date(), [undefined], Array(1)]) assert.throws(() => canonicalData(input));
  const cycle = {}; cycle.self = cycle; assert.throws(() => canonicalData(cycle));
  let getterCalls = 0;
  const withGetter = [1];
  Object.defineProperty(withGetter, '0', { enumerable: true, get() { getterCalls++; return 1; } });
  assert.throws(() => canonicalData(withGetter));
  assert.equal(getterCalls, 0);
});

test('checked-in golden vectors bind canonical UTF-8 digest for future Java interoperability', async () => {
  const vectors = JSON.parse(await readFile(new URL('./canonical-golden.json', import.meta.url), 'utf8'));
  assert.equal(canonicalData(vectors.data.value), vectors.data.canonical);
  assert.equal(sha256(vectors.data.canonical), vectors.data.digest);
  assert.equal(canonicalManifest(vectors.manifest.value), vectors.manifest.canonical);
  assert.equal(manifestDigest(vectors.manifest.value), vectors.manifest.digest);
});

const dataDocument = (codeDigest) => ({ schemaVersion: 1, kind: 'agent-data', runtimeReleaseDigest: codeDigest,
  compositionId: 'fixture/v1', prompt: 'Explain the facts / 解释事实', tools: ['tool.read'],
  inputSchema: { type: 'object', properties: { language: { type: 'string', enum: ['en', 'zh-CN'] } }, required: ['language'], additionalProperties: false },
  outputSchema: { type: 'string' } });

test('shared integer value normalization preserves strict canonical wire admission', async () => {
  const vectors = JSON.parse(await readFile(new URL('./canonical-golden.json', import.meta.url), 'utf8'));
  for (const vector of vectors.integerNormalization) {
    assert.equal(canonicalData(JSON.parse(vector.wire)), vector.canonical);
    assert.throws(() => parseCanonicalData(vector.wire));
  }
  const value = { ['a'.repeat(50_001)]: 1 };
  const canonical = canonicalData(value);
  assert.equal(canonical.length, 50_007);
  assert.deepEqual(parseCanonicalData(canonical), value);
});

test('data versions bind exact code release but may coexist without code replacement', () => {
  const code = sha256('immutable code');
  const approval = { runtimeReleaseDigest: code, compositionId: 'fixture/v1', tools: ['tool.read'], requiredTools: ['tool.read'] };
  const first = dataDocument(code);
  const second = { ...first, prompt: 'Another approved prompt' };
  assert.notEqual(agentDocumentDigest(first), agentDocumentDigest(second));
  for (const doc of [first, second]) assert.deepEqual(verifyAgentDocument(canonicalAgentDocument(doc), agentDocumentDigest(doc), approval), doc);
  assert.throws(() => verifyAgentDocument(canonicalAgentDocument(first), sha256('wrong'), approval), rejectsCode('agent-digest-mismatch'));
  assert.throws(() => verifyAgentDocument(canonicalAgentDocument(first), agentDocumentDigest(first), { ...approval, runtimeReleaseDigest: sha256('new code') }), rejectsCode('code-release-mismatch'));
  assert.throws(() => verifyAgentDocument(canonicalAgentDocument(first), agentDocumentDigest(first), { ...approval, tools: [] }), rejectsCode('tool-capability-mismatch'));
  const noTools = { ...first, tools: [] };
  assert.throws(() => verifyAgentDocument(canonicalAgentDocument(noTools), agentDocumentDigest(noTools), approval), rejectsCode('tool-capability-mismatch'));
});

test('data documents reject arbitrary plugin/code/module/schema reference/unsafe number payloads', () => {
  const doc = dataDocument(sha256('code'));
  for (const altered of [
    { ...doc, module: '/tmp/plugin.js' }, { ...doc, kind: 'executable' },
    { ...doc, inputSchema: { $ref: 'https://example.invalid/schema' } },
    { ...doc, inputSchema: { type: 'number' } }, { ...doc, outputSchema: { type: 'string', default: 'code' } },
    { ...doc, outputSchema: { type: 'integer', enum: [9007199254740992] } },
    { ...doc, outputSchema: { type: 'string', enum: [42] } }, { ...doc, prompt: '\ud800' },
  ]) assert.throws(() => canonicalAgentDocument(altered));
});
