import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdir, mkdtemp, readFile, realpath, rm, symlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import test from 'node:test';
import { pathToFileURL, URL } from 'node:url';
import { prepareInstalledClosure } from '../lib/closure.js';
import { createClosureRouting } from '../lib/closure-routing.js';
import { canonicalData, createManifest, sha256 } from '../lib/index.js';

const routingModule = new URL('../lib/closure-routing.js', import.meta.url).href;
const errorCode = (expected) => (error) => error.code === expected;
async function put(path, value) {
  await mkdir(dirname(path), { recursive: true });
  await writeFile(path, typeof value === 'string' ? value : JSON.stringify(value));
}

async function fixture(t, legacy = false) {
  const parent = await mkdtemp(join(tmpdir(), 'weaver-routing-test-'));
  t.after(() => rm(parent, { recursive: true, force: true }));
  const source = join(parent, 'source'); const entry = join(source, 'host');
  await put(join(source, 'pnpm-lock.yaml'), 'fixture installed lock evidence');
  await put(join(entry, 'package.json'), { name: 'host', version: '1', dependencies: { a: '*', b: '*', shared: '1', renamed: 'npm:shared@2' },
    optionalDependencies: { absent: '*' } });
  await put(join(entry, 'lib/index.mjs'), 'export {};');
  const pkg = async (id, manifest, files) => {
    const path = join(source, 'node_modules', '.store', id, 'node_modules', manifest.name);
    await put(join(path, 'package.json'), manifest);
    for (const [file, content] of Object.entries(files)) await put(join(path, file), content);
    return path;
  };
  const bind = async (from, name, to) => {
    const path = join(from, 'node_modules', name);
    await mkdir(dirname(path), { recursive: true }); await symlink(to, path, 'dir');
  };
  const shared = async (version) => pkg(`shared-${version}`, { name: 'shared', version,
    ...(legacy ? (version === '1' ? { main: './cjs.cjs' } : {})
      : { exports: { '.': { import: './esm.mjs', require: './cjs.cjs' }, './asset': './asset.json', './only': './only.mjs' } }) }, {
    'esm.mjs': `export default { version: '${version}', mode: 'import' };`,
    'cjs.cjs': `module.exports = { version: '${version}', mode: 'require' };`,
    'index.js': `module.exports = { version: '${version}', mode: 'index-fallback' };`,
    'asset.json': JSON.stringify({ version }), 'only.mjs': `export default '${version}';`,
  });
  const s1 = await shared('1'); const s2 = await shared('2');
  const a = await pkg('a', { name: 'a', version: '1', exports: { '.': { import: './index.mjs', require: './index.cjs' }, './self': './self.mjs' },
    imports: { '#local': { import: './local.mjs', require: './local.cjs' }, '#wild/*': './*.mjs', '#fs': 'fs', '#external': 'shared' },
    dependencies: { shared: '1' }, peerDependencies: { b: '*' } }, {
    'index.mjs': "import shared from 'shared'; import local from '#local'; import own from 'a/self'; export { shared, local, own };",
    'index.cjs': "module.exports={shared:require('shared'),local:require('#local')};",
    'local.mjs': "export default 'local-import';", 'local.cjs': "module.exports='local-require';",
    'self.mjs': "export default 'self-a';", 'imports.mjs': "export {default} from '#external';",
    'wild.mjs': "export {default} from '#wild/local';", 'builtin.mjs': "import {readFileSync} from '#fs'; export default typeof readFileSync;",
  });
  const b = await pkg('b', { name: 'b', version: '1', exports: { '.': { import: './index.mjs', require: './index.cjs' } },
    dependencies: { shared: '2' }, peerDependencies: { a: '*' } }, {
    'index.mjs': "import shared from 'shared'; export {shared};", 'index.cjs': "module.exports={shared:require('shared')};",
  });
  await bind(entry, 'a', a); await bind(entry, 'b', b); await bind(entry, 'shared', s1); await bind(entry, 'renamed', s2);
  await bind(a, 'shared', s1); await bind(a, 'b', b); await bind(b, 'shared', s2); await bind(b, 'a', a);
  const destination = join(parent, 'prepared');
  const graph = await prepareInstalledClosure({ sourceRoot: source, rootPackage: entry,
    lockfile: join(source, 'pnpm-lock.yaml'), workspacePackages: [{ directory: entry, include: ['package.json', 'lib'] }] }, destination);
  const root = await realpath(destination);
  const text = canonicalData(graph);
  await put(join(root, 'host.mjs'), 'export {};');
  // Executable traps are available both inside the snapshot defaults and in ambient ancestors.
  await put(join(parent, 'node_modules/trap/package.json'), { name: 'trap', main: 'index.cjs' });
  await put(join(parent, 'node_modules/trap/index.cjs'), "console.log('TRAP'); module.exports=1;");
  const runner = join(parent, 'runner.mjs');
  await put(runner, `
    import { registerHooks, isBuiltin } from 'node:module';
    import { readFileSync, lstatSync, realpathSync } from 'node:fs';
    import { createHash } from 'node:crypto';
    import { join, relative, sep } from 'node:path';
    import { pathToFileURL, fileURLToPath } from 'node:url';
    import { createClosureRouting } from ${JSON.stringify(routingModule)};
    const root = process.argv[2];
    const entry = pathToFileURL(root + '/host.mjs').href;
    const inventory = new Map(JSON.parse(process.argv[4]).files.map(file=>[file.path,file]));
    // Same essential inventory/URL/parent/load boundary as operator bootstrap,
    // not a bypass for synthetic or merely directory-local parents.
    const checkedURL = text => {
      if(isBuiltin(text)) return;
      const url=new URL(text), path=fileURLToPath(url);
      if(url.protocol!=='file:'||url.host||url.search||url.hash||pathToFileURL(path).href!==text) throw Error('GUARD_URL');
      const local=relative(root,path).split(sep).join('/');
      const expected=inventory.get(local);
      if(!expected) throw Error('GUARD_INVENTORY');
      let current=root;
      for(const segment of local.split('/')) {current=join(current,segment);if(lstatSync(current).isSymbolicLink()) throw Error('GUARD_LINK');}
      const info=lstatSync(path);
      if(!info.isFile()||info.nlink!==1||realpathSync(path)!==path||info.size!==expected.size
        ||Boolean(info.mode&0o111)!==expected.executable) throw Error('GUARD_FILE');
      if('sha256:'+createHash('sha256').update(readFileSync(path)).digest('hex')!==expected.sha256) throw Error('GUARD_DIGEST');
    };
    try {
      const router = createClosureRouting(root, readFileSync(root + '/closure.json','utf8'), JSON.parse(process.argv[3]));
      registerHooks({ resolve(specifier, context, next) {
        if (context.parentURL === import.meta.url && specifier === entry) {checkedURL(entry);return next(specifier, context);}
        checkedURL(context.parentURL);
        const result=router.resolve(specifier, context, (routed, forwarded)=>{
          checkedURL(forwarded.parentURL);
          return next(routed,forwarded);
        });
        checkedURL(result.url);
        return result;
      },load(url,context,next){checkedURL(url);return next(url,context);} });
      await import(entry);
    } catch(error) { process.stderr.write(error.code || 'UNKNOWN'); process.exitCode=1; }
  `);
  const run = async (body, options = {}) => {
    await put(join(root, 'host.mjs'), body);
    const manifest=await createManifest(root,{schemaVersion:1,compositionId:'routing-fixture/v1',requiredCapabilities:[],
      compatibility:{nodeVersions:[process.versions.node],platforms:[process.platform+'-'+process.arch],nodeModuleAbi:process.versions.modules}});
    return spawnSync(process.execPath, [runner, root, JSON.stringify(options),JSON.stringify(manifest)], {
      cwd: parent, env: { PATH: process.env.PATH }, encoding: 'utf8', timeout: 10_000,
    });
  };
  return { parent, root, graph, text, run, s1, s2, a, b };
}

test('routes ESM/CJS aliases, subpaths, import conditions and shared singleton identity to exact instances', async (t) => {
  const f = await fixture(t);
  const result = await f.run(`
    import {createRequire} from 'node:module';
    import {shared as a, local, own} from 'a'; import {shared as b} from 'b';
    import shared from 'shared'; import renamed from 'renamed';
    import asset from 'renamed/asset' with {type:'json'};
    const require=createRequire(import.meta.url);
    const ca=require('a'), cb=require('b');
    console.log(JSON.stringify({versions:[a.version,b.version],modes:[a.mode,b.mode],
      identity:[a===shared,b===renamed,ca.shared===require('shared'),cb.shared===require('renamed')],
      cjs:[ca.shared.version,cb.shared.version,ca.local],local,own,asset:asset.version,
      resolved:require.resolve('renamed').includes('/shared/cjs.cjs')}));
  `);
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(JSON.parse(result.stdout), { versions: ['1','2'], modes: ['import','import'],
    identity: [true,true,true,true], cjs: ['1','2','local-require'], local: 'local-import', own: 'self-a', asset: '2', resolved: true });
});

test('CJS legacy main and index fallback preserve exact alternate instance and shared identity', async (t) => {
  const f = await fixture(t, true);
  const alternate = f.graph.instances.find(i => i.name === 'shared' && i.version === '1');
  assert.match(alternate.path, /^instances\//);
  const result = await f.run(`
    import {createRequire} from 'node:module';
    const require=createRequire(import.meta.url);
    const a=require('a').shared, b=require('b').shared;
    console.log(JSON.stringify({versions:[a.version,b.version],modes:[a.mode,b.mode],
      identity:[a===require('shared'),b===require('renamed')],
      alternate:require.resolve('shared').includes(${JSON.stringify(`/${alternate.path}/cjs.cjs`)}),
      fallback:require.resolve('renamed').endsWith('/shared/index.js')}));
  `);
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(JSON.parse(result.stdout), {versions:['1','2'],modes:['require','index-fallback'],
    identity:[true,true],alternate:true,fallback:true});
});

test('constructor is side-effect free and owner mapping is instance-specific', async (t) => {
  const f = await fixture(t);
  const router = createClosureRouting(f.root, f.text);
  assert.ok(Object.isFrozen(router));
  for (const instance of f.graph.instances) {
    assert.equal(router.ownerOf(pathToFileURL(join(f.root, instance.path, 'package.json')).href), instance.id);
  }
  assert.equal(router.ownerOf(pathToFileURL(join(f.root,'host.mjs')).href), f.graph.rootInstanceId);
  assert.throws(() => router.ownerOf(pathToFileURL(join(f.parent,'runner.mjs')).href), errorCode('closure-routing-url'));
});

test('Node resolves conditional, wildcard and builtin package-local #imports without custom export logic', async (t) => {
  const f = await fixture(t);
  const instance = f.graph.instances.find(i => i.name === 'a');
  const wildcard = pathToFileURL(join(f.root, instance.path,'wild.mjs')).href;
  const builtin = pathToFileURL(join(f.root, instance.path,'builtin.mjs')).href;
  // Put the fixed Host inside the owner through a declared entry export, never bypass private exports.
  await put(join(f.root, instance.path, 'index.mjs'), `import local from ${JSON.stringify(wildcard)}; import builtin from ${JSON.stringify(builtin)}; export {local,builtin};`);
  const result = await f.run("import {local,builtin} from 'a'; console.log(JSON.stringify([local,builtin]));");
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(JSON.parse(result.stdout), ['local-import','function']);
});

for (const expression of ["await import('trap')", "require('trap')", "require.resolve('trap')", "await import('absent')",
  "await import('shared/private')", "await import('shared/../esm.mjs')", "await import('./host.mjs?alias')",
  "await import('data:text/javascript,console.log(123)')", "await import('./%68ost.mjs')"]) {
  test(`rejects undeclared/missing/escaping resolution before side effects: ${expression}`, async (t) => {
    const f = await fixture(t);
    const result = await f.run(`import {createRequire} from 'node:module'; const require=createRequire(import.meta.url); ${expression}; console.log('BAD');`);
    assert.equal(result.status, 1); assert.equal(result.stdout, '');
    assert.match(result.stderr, /^closure-/); assert.equal(result.stderr.includes(f.root), false);
  });
}

test('undeclared installed defaults are not an ambient capability grant; exact reviewed binding enables only that import', async (t) => {
  const f = await fixture(t);
  const a = f.graph.instances.find(i => i.name === 'a');
  const s2 = f.graph.instances.find(i => i.name === 'shared' && i.version === '2');
  await put(join(f.root, a.path, 'index.mjs'), "import value from 'approved-dynamic'; export default value.version;");
  const body = "import value from 'a';console.log(value);";
  const denied = await f.run(body);
  assert.equal(denied.status, 1); assert.equal(denied.stderr, 'closure-routing-undeclared');
  const bindings = [{ from: a.id, name: 'approved-dynamic', to: s2.id, reason: 'fixture-review-v1' }];
  const allowed = await f.run(body, { reviewedBindings: bindings });
  assert.equal(allowed.status, 0, allowed.stderr); assert.equal(allowed.stdout.trim(), '2');
  const router = createClosureRouting(f.root, f.text, { reviewedBindings: bindings });
  bindings[0].to = 'bad';
  assert.equal(router.ownerOf(pathToFileURL(join(f.root,a.path,'index.mjs')).href), a.id);
  for (const name of ['shared','a']) {
    assert.throws(() => createClosureRouting(f.root, f.text, { reviewedBindings: [{ from:a.id,name,to:s2.id,reason:'review' }] }), errorCode('closure-routing-dynamic-binding'));
  }
});

test('external #imports cannot silently select a hoisted version instead of exact edge', async (t) => {
  const f = await fixture(t);
  const a = f.graph.instances.find(i=>i.name==='a');
  await put(join(f.root,a.path,'index.mjs'), "export {default} from '#external';");
  const result = await f.run("import value from 'a';console.log(value);");
  assert.equal(result.status,1); assert.equal(result.stdout,'');
  assert.equal(result.stderr,'closure-imports-external-unroutable');
});

test('relative and absolute cross-instance private files cannot bypass declared exports', async (t) => {
  const f = await fixture(t);
  const target = f.graph.instances.find(i=>i.name==='shared');
  for (const specifier of [`./${target.path}/esm.mjs`, pathToFileURL(join(f.root,target.path,'esm.mjs')).href]) {
    const result = await f.run(`await import(${JSON.stringify(specifier)});console.log('BAD');`);
    assert.equal(result.status,1); assert.equal(result.stdout,''); assert.equal(result.stderr,'closure-routing-cross-instance');
  }
});

test('canonical graph validates exact fields, bindings, layout, reachability, platform, declarations and package evidence', async (t) => {
  const f = await fixture(t);
  for (const mutate of [
    g => {g.extra=true;}, g => {g.schemaVersion=2;}, g => {g.layout='flat';}, g => {g.nodeVersion='0.0.0';},
    g => {g.platform='unsupported';}, g => {g.rootInstanceId='p99999';}, g => {g.instances[0].extra=true;},
    g => {g.instances[0].path='../escape';}, g => {g.instances[1].id=g.instances[0].id;},
    g => {g.defaults.a='p99999';}, g => {g.defaults.extra=g.instances[0].id;},
    g => {g.edges[0].to='p99999';}, g => {g.edges[0].optional=false;g.edges[0].to=null;},
    g => {g.edges.push({...g.edges[0]});}, g => {g.edges[0].range='modified';},
    g => {g.edges=g.edges.filter(e=>e.name!=='a');}, g => {g.lockfile.sha256=sha256('wrong');},
    g => {g.instances[0].packageJsonSha256=sha256('wrong');},
  ]) {
    const graph=JSON.parse(f.text); mutate(graph);
    assert.throws(()=>createClosureRouting(f.root,canonicalData(graph)));
  }
  assert.throws(()=>createClosureRouting(f.root,JSON.stringify(f.graph,null,2)),errorCode('noncanonical-document'));
  const duplicateBinding=JSON.parse(f.text);
  const edge=duplicateBinding.edges.find(e=>e.name==='shared');
  duplicateBinding.edges.push({...edge,kind:'peerDependencies',to:duplicateBinding.rootInstanceId});
  assert.throws(()=>createClosureRouting(f.root,canonicalData(duplicateBinding)),errorCode('closure-routing-conflict'));
  await put(join(f.root,'pnpm-lock.yaml'),'changed');
  assert.throws(()=>createClosureRouting(f.root,f.text),errorCode('closure-routing-lockfile'));
});

test('checked package evidence rejects source links and no-parent/foreign-parent resolves', async (t) => {
  const f=await fixture(t);
  const router=createClosureRouting(f.root,f.text);
  const next=()=>{throw new Error('must not delegate');};
  assert.throws(()=>router.resolve('a',{parentURL:undefined,conditions:[],importAttributes:{}},next),errorCode('closure-routing-parent'));
  assert.throws(()=>router.resolve('a',{parentURL:pathToFileURL(join(f.parent,'runner.mjs')).href,conditions:[],importAttributes:{}},next),errorCode('closure-routing-url'));
  const instance=f.graph.instances.find(i=>i.name==='a');
  const path=join(f.root,instance.path,'package.json');
  const original=await readFile(path,'utf8');
  await rm(path);await put(join(f.parent,'outside.json'),original);await symlink(join(f.parent,'outside.json'),path);
  assert.throws(()=>createClosureRouting(f.root,f.text),errorCode('closure-routing-link'));
});
