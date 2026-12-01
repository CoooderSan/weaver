// Operator-owned entrypoint; never launch the bootstrap supplied by a release.
import { createHash } from 'node:crypto';
import { lstatSync, readFileSync, realpathSync } from 'node:fs';
import { isBuiltin, registerHooks } from 'node:module';
import { isAbsolute, join, relative, sep } from 'node:path';
import process from 'node:process';
import { fileURLToPath, pathToFileURL, URL } from 'node:url';
import { ReleaseError, assertBootstrapEnvironment, verifySnapshot } from '../lib/index.js';
import { createClosureRouting } from '../lib/closure-routing.js';

// registerHooks and the official loader/native integration must be tested per Node release.
// This initial bootstrap supports only the locally tested release, not all Node 22/24.
try {
  assertBootstrapEnvironment();
  if (process.versions.node !== '24.20.0') throw new ReleaseError('unsupported-bootstrap-node');
  if (process.argv.length !== 5) throw new ReleaseError('invalid-bootstrap-arguments');
  const [, , suppliedRoot, expectedDigest, policyText] = process.argv;
  if (typeof suppliedRoot !== 'string' || typeof expectedDigest !== 'string' || typeof policyText !== 'string') {
    throw new ReleaseError('invalid-bootstrap-arguments');
  }
  if (!isAbsolute(suppliedRoot)) throw new ReleaseError('absolute-root-required');
  const policy = JSON.parse(policyText);
  if (!policy || typeof policy !== 'object' || Array.isArray(policy)
    || Object.keys(policy).sort().join(',') !== 'capabilities,compositions'
    || !['capabilities', 'compositions'].every((key) => Array.isArray(policy[key])
      && policy[key].length <= 128 && policy[key].every((item) => typeof item === 'string'))) {
    throw new ReleaseError('invalid-bootstrap-policy');
  }
  // These must be fixed by the launcher BEFORE this Node process starts.
  // No optional native package downloads, temporary native copies or local builds.
  const nativePolicy = {
    NARB_DISABLE_NATIVE_CACHE: '1', NARB_DISABLE_LOCAL_BUILD: '1', NARB_BACKEND: 'napi',
  };
  if (Object.entries(nativePolicy).some(([key, value]) => process.env[key] !== value)
    || Object.keys(process.env).some((key) => key.startsWith('NARB_') && !Object.hasOwn(nativePolicy, key))) {
    throw new ReleaseError('invalid-native-environment');
  }
  const manifest = await verifySnapshot(suppliedRoot, expectedDigest, policy);
  const root = realpathSync(suppliedRoot);
  const files = new Map(manifest.files.map((file) => [file.path, file]));
  const entryURL = pathToFileURL(join(root, 'host.mjs')).href;
  const bootstrapURL = import.meta.url;

  /**
   * Check before delegating load; links, aliases and external modules cannot run.
   * @param {string} value
   */
  function checkedURL(value) {
    if (isBuiltin(value)) return;
    let url;
    try { url = new URL(value); } catch { throw new ReleaseError('module-url-rejected'); }
    if (url.protocol !== 'file:' || url.search || url.hash || url.host) {
      throw new ReleaseError('module-url-rejected');
    }
    const path = fileURLToPath(url);
    if (pathToFileURL(path).href !== value) throw new ReleaseError('module-url-rejected');
    const local = relative(root, path).split(sep).join('/');
    const expected = files.get(local);
    if (!expected) throw new ReleaseError('module-outside-snapshot');
    let current = root;
    for (const segment of local.split('/')) {
      current = join(current, segment);
      if (lstatSync(current).isSymbolicLink()) throw new ReleaseError('module-link-rejected');
    }
    const stat = lstatSync(path);
    if (!stat.isFile() || stat.nlink !== 1 || realpathSync(path) !== path
      || stat.size !== expected.size || ((stat.mode & 0o111) !== 0) !== expected.executable) {
      throw new ReleaseError('module-file-mismatch');
    }
    const hash = `sha256:${createHash('sha256').update(readFileSync(path)).digest('hex')}`;
    if (hash !== expected.sha256) throw new ReleaseError('module-file-mismatch');
  }

  checkedURL(entryURL);
  // The graph is approved snapshot data, not an authority for extra permissions.
  // Synthetic snapshots without a graph retain the inventory-only fixture path.
  /** @type {import('../lib/closure-routing.js').ClosureRouting | undefined} */
  let routing;
  if (files.has('closure.json')) {
    const graphURL = pathToFileURL(join(root, 'closure.json'));
    checkedURL(graphURL.href);
    routing = createClosureRouting(root, readFileSync(graphURL, 'utf8'));
  }
  registerHooks({
    resolve(specifier, context, nextResolve) {
      // Node canonicalizes some percent escapes before returning its URL.
      // Reject specifier aliases before resolution, not only afterwards.
      if (specifier.includes('%') || specifier.includes('\\') || specifier.includes('?')
        || (specifier.includes('#') && !specifier.startsWith('#'))) {
        throw new ReleaseError('module-specifier-rejected');
      }
      // Only this fixed bootstrap may cross into the fixed entrypoint.
      if (context.parentURL === bootstrapURL) {
        if (specifier !== entryURL) throw new ReleaseError('bootstrap-entry-rejected');
      } else if (context.parentURL) checkedURL(context.parentURL);
      else throw new ReleaseError('module-parent-rejected');
      if (/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(specifier)) checkedURL(specifier);
      const result = routing && context.parentURL !== bootstrapURL
        ? routing.resolve(specifier, context, nextResolve)
        : nextResolve(specifier, context);
      checkedURL(result.url);
      return result;
    },
    load(url, context, nextLoad) {
      checkedURL(url);
      return nextLoad(url, context);
    },
  });
  await import(entryURL);
} catch (error) {
  // Bootstrap/OS/package errors may contain private paths or payloads.
  process.stderr.write(`Weaver bootstrap rejected: ${error instanceof ReleaseError ? error.code : 'host-start-failed'}\n`);
  process.exit(1);
}
