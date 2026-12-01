import { lstatSync, readFileSync, realpathSync } from 'node:fs';
import { createRequire, isBuiltin } from 'node:module';
import type { ResolveFnOutput, ResolveHookContext } from 'node:module';
import { isAbsolute, join, relative, sep } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { digest, MAX_DOCUMENT_BYTES, object, parseCanonicalData, ReleaseError, requireCondition, sha256 } from './canonical.js';
import type { ClosureEdge, ClosureInstance, InstalledClosure } from './closure.js';
import { MAX_FILE_BYTES, releasePath } from './manifest.js';

export interface ReviewedClosureBinding {
  readonly from: string;
  readonly name: string;
  readonly to: string;
  /** Operator review identifier; no wildcard/default-name or runtime-computed permission. */
  readonly reason: string;
}
export interface ClosureRoutingOptions {
  readonly reviewedBindings?: readonly ReviewedClosureBinding[];
}
export type ClosureNextResolve = (specifier: string, context: Partial<ResolveHookContext>) => ResolveFnOutput;
export interface ClosureRouting {
  readonly resolve: (specifier: string, context: ResolveHookContext, nextResolve: ClosureNextResolve) => ResolveFnOutput;
  readonly ownerOf: (fileURL: string) => string;
}
interface PackageInstance { instance: ClosureInstance; directory: string; manifest: Record<string, unknown> }

function routingName(value: unknown): string {
  requireCondition(typeof value === 'string' && value.length <= 214
    && /^(?:@[a-zA-Z0-9][a-zA-Z0-9._-]*\/)?[a-zA-Z0-9][a-zA-Z0-9._-]*$/.test(value)
    && !isBuiltin(value), 'closure-routing-name');
  return releasePath(value);
}
function routingId(value: unknown): string {
  requireCondition(typeof value === 'string' && /^p\d{5}$/.test(value), 'closure-routing-id');
  return value;
}
function routingText(value: unknown, maximum: number): string {
  requireCondition(typeof value === 'string' && value.length > 0 && value.length <= maximum, 'closure-routing-text');
  return value;
}
function routingList(value: unknown, maximum: number): unknown[] {
  requireCondition(Array.isArray(value) && value.length <= maximum, 'closure-routing-list');
  return value;
}
function routingRecord(value: unknown): Record<string, unknown> {
  requireCondition(value !== null && typeof value === 'object' && !Array.isArray(value), 'closure-routing-record');
  return object(value, Object.keys(value));
}
function routingInside(root: string, path: string): boolean {
  const local = relative(root, path);
  return local === '' || (local !== '..' && !local.startsWith(`..${sep}`) && !isAbsolute(local));
}
function routingRead(root: string, local: string, maximum: number): Buffer {
  const path = join(root, releasePath(local));
  let current = root;
  for (const segment of local.split('/')) {
    current = join(current, segment);
    requireCondition(!lstatSync(current).isSymbolicLink(), 'closure-routing-link');
  }
  const stat = lstatSync(path);
  requireCondition(stat.isFile() && stat.nlink === 1 && stat.size <= maximum && realpathSync(path) === path,
    'closure-routing-file');
  const bytes = readFileSync(path);
  requireCondition(bytes.length === stat.size, 'closure-routing-file');
  return bytes;
}

function routingGraph(text: string): InstalledClosure {
  const input = object(parseCanonicalData(text), ['schemaVersion', 'layout', 'rootInstanceId', 'platform',
    'nodeVersion', 'instances', 'edges', 'defaults', 'lockfile']);
  requireCondition(input.schemaVersion === 1 && input.layout === 'physical-defaults-isolated-v1', 'closure-routing-schema');
  requireCondition(input.nodeVersion === process.versions.node && input.platform === `${process.platform}-${process.arch}`,
    'closure-routing-platform');
  const instances = routingList(input.instances, 2048).map((value): ClosureInstance => {
    const item = object(value, ['id', 'name', 'version', 'path', 'packageJsonSha256', 'include']);
    const include = item.include === null ? null : routingList(item.include, 128).map(releasePath);
    requireCondition(include === null || (include.includes('package.json') && new Set(include).size === include.length),
      'closure-routing-include');
    return { id: routingId(item.id), name: routingName(item.name), version: routingText(item.version, 256),
      path: releasePath(item.path), packageJsonSha256: digest(item.packageJsonSha256), include };
  });
  requireCondition(instances.length > 0, 'closure-routing-instances');
  const byId = new Map(instances.map(instance => [instance.id, instance]));
  requireCondition(byId.size === instances.length && byId.has(routingId(input.rootInstanceId)), 'closure-routing-instances');
  const defaults = routingRecord(input.defaults);
  const names = new Set(instances.map(instance => instance.name));
  requireCondition(Object.keys(defaults).length === names.size, 'closure-routing-defaults');
  for (const [name, value] of Object.entries(defaults)) {
    routingName(name);
    requireCondition(byId.get(routingId(value))?.name === name, 'closure-routing-defaults');
  }
  const paths = new Set<string>();
  for (const instance of instances) {
    const expected = defaults[instance.name] === instance.id ? `node_modules/${instance.name}`
      : `instances/${instance.id}/node_modules/${instance.name}`;
    requireCondition(instance.path === expected && !paths.has(instance.path.toLowerCase()), 'closure-routing-path');
    paths.add(instance.path.toLowerCase());
  }
  const edgeKeys = new Set<string>();
  const bindings = new Map<string, string | null>();
  const edges = routingList(input.edges, 20_000).map((value): ClosureEdge => {
    const edge = object(value, ['from', 'name', 'range', 'kind', 'optional', 'to']);
    const from = routingId(edge.from); const name = routingName(edge.name);
    const to = edge.to === null ? null : routingId(edge.to);
    requireCondition(byId.has(from) && (to === null || byId.has(to)), 'closure-routing-edge');
    requireCondition(edge.kind === 'dependencies' || edge.kind === 'optionalDependencies' || edge.kind === 'peerDependencies',
      'closure-routing-edge');
    requireCondition(typeof edge.optional === 'boolean' && (to !== null || edge.optional), 'closure-routing-edge');
    const binding = `${from}:${name}`; const key = `${binding}:${edge.kind}`;
    requireCondition(!edgeKeys.has(key) && (!bindings.has(binding) || bindings.get(binding) === to), 'closure-routing-conflict');
    edgeKeys.add(key); bindings.set(binding, to);
    return { from, name, to, kind: edge.kind, optional: edge.optional, range: routingText(edge.range, 2048) };
  });
  const reachable = new Set([input.rootInstanceId as string]);
  for (let changed = true; changed;) {
    changed = false;
    for (const edge of edges) {
      if (reachable.has(edge.from) && edge.to !== null && !reachable.has(edge.to)) { reachable.add(edge.to); changed = true; }
    }
  }
  requireCondition(reachable.size === instances.length, 'closure-routing-unreachable');
  const lockfile = object(input.lockfile, ['path', 'sha256']);
  requireCondition(lockfile.path === 'pnpm-lock.yaml', 'closure-routing-lockfile');
  return { schemaVersion: 1, layout: 'physical-defaults-isolated-v1', rootInstanceId: input.rootInstanceId as string,
    platform: input.platform as string, nodeVersion: input.nodeVersion as string, instances, edges,
    defaults: defaults as Record<string, string>, lockfile: { path: 'pnpm-lock.yaml', sha256: digest(lockfile.sha256) } };
}

function routingDeclarations(pkg: PackageInstance, edges: readonly ClosureEdge[]): void {
  const expected = new Map<string, { range: string; optional: boolean }>();
  const manifest = pkg.manifest;
  const optionals = manifest.optionalDependencies === undefined ? {} : routingRecord(manifest.optionalDependencies);
  const metadata = manifest.peerDependenciesMeta === undefined ? {} : routingRecord(manifest.peerDependenciesMeta);
  for (const kind of ['dependencies', 'optionalDependencies', 'peerDependencies'] as const) {
    const values = manifest[kind] === undefined ? {} : routingRecord(manifest[kind]);
    for (const [name, range] of Object.entries(values)) {
      routingName(name);
      if (kind === 'dependencies' && Object.hasOwn(optionals, name)) continue;
      const peer = kind === 'peerDependencies' && Object.hasOwn(metadata, name) ? routingRecord(metadata[name]) : {};
      expected.set(`${kind}:${name}`, { range: routingText(range, 2048), optional: kind === 'optionalDependencies' || peer.optional === true });
    }
  }
  const actual = edges.filter(edge => edge.from === pkg.instance.id);
  requireCondition(actual.length === expected.size && actual.every(edge => {
    const declaration = expected.get(`${edge.kind}:${edge.name}`);
    return declaration?.range === edge.range && declaration.optional === edge.optional;
  }), 'closure-routing-declarations');
}

/**
 * Build, but DO NOT install, a synchronous Node resolve hook for an already independently
 * verified, quiescent snapshot. Bootstrap must still verify its approved manifest/digest,
 * sanitize environment, gate its fixed entry crossing, and enforce inventory on resolve
 * AND load. This helper is exact routing, not a code sandbox or a standalone integrity gate.
 *
 * Conditions/exports/subpaths remain Node's responsibility. One canonical physical target
 * directory retains shared ESM/CJS identity. Only host.mjs maps to the root package edges;
 * arbitrary root files and ambient parents have no owner. Builtins retain Node semantics.
 *
 * Native helper and configurable loader imports require reviewedBindings from trusted
 * operator code, with exact from/name/to and a review identifier. No graph/default-name
 * wildcard, undeclared import fallback, or override of missing/declared edges is allowed.
 * This option does not grant cross-package relative/absolute private-file access.
 *
 * Package-local #imports (including conditional/pattern mappings and builtin targets)
 * delegate to Node. External-package #imports fail closed: Node returns the hoisted URL
 * without the original selected bare target/subpath, which cannot safely be rerouted by
 * guessing exports. Supporting that case requires a separately reviewed resolver design.
 */
export function createClosureRouting(snapshotRoot: string, canonicalClosureText: string,
  options: ClosureRoutingOptions = {}): ClosureRouting {
  try {
    requireCondition(isAbsolute(snapshotRoot) && realpathSync(snapshotRoot) === snapshotRoot
      && lstatSync(snapshotRoot).isDirectory(), 'closure-routing-root');
    const graph = routingGraph(canonicalClosureText);
    requireCondition(sha256(routingRead(snapshotRoot, 'pnpm-lock.yaml', MAX_FILE_BYTES)) === graph.lockfile.sha256,
      'closure-routing-lockfile');
    const packages = new Map<string, PackageInstance>();
    for (const instance of graph.instances) {
      const content = routingRead(snapshotRoot, `${instance.path}/package.json`, MAX_DOCUMENT_BYTES);
      requireCondition(sha256(content) === instance.packageJsonSha256, 'closure-routing-package-digest');
      const manifest = routingRecord(JSON.parse(content.toString('utf8')));
      requireCondition(manifest.name === instance.name && manifest.version === instance.version, 'closure-routing-package-identity');
      const pkg = { instance, directory: join(snapshotRoot, instance.path), manifest };
      routingDeclarations(pkg, graph.edges);
      packages.set(instance.id, pkg);
    }
    const bindings = new Map(graph.edges.map(edge => [`${edge.from}:${edge.name}`, edge.to]));
    const optionsRecord = object(options, Object.hasOwn(options, 'reviewedBindings') ? ['reviewedBindings'] : []);
    for (const value of routingList(optionsRecord.reviewedBindings ?? [], 1024)) {
      const binding = object(value, ['from', 'name', 'to', 'reason']);
      const from = routingId(binding.from); const to = routingId(binding.to); const name = routingName(binding.name);
      routingText(binding.reason, 256);
      requireCondition(packages.has(from) && packages.has(to) && !bindings.has(`${from}:${name}`)
        && name !== packages.get(from)!.instance.name, 'closure-routing-dynamic-binding');
      bindings.set(`${from}:${name}`, to);
    }
    const hostURL = pathToFileURL(join(snapshotRoot, 'host.mjs')).href;
    const checkedPath = (urlText: string): string => {
      const url = new URL(urlText);
      requireCondition(url.protocol === 'file:' && !url.host && !url.search && !url.hash, 'closure-routing-url');
      const path = fileURLToPath(url);
      requireCondition(pathToFileURL(path).href === urlText && routingInside(snapshotRoot, path), 'closure-routing-url');
      const local = relative(snapshotRoot, path).split(sep).join('/');
      releasePath(local);
      let current = snapshotRoot;
      for (const segment of local.split('/')) {
        current = join(current, segment);
        requireCondition(!lstatSync(current).isSymbolicLink(), 'closure-routing-link');
      }
      const stat = lstatSync(path);
      requireCondition(stat.isFile() && stat.nlink === 1 && realpathSync(path) === path, 'closure-routing-file');
      return path;
    };
    const ownerOf = (urlText: string): string => {
      const path = checkedPath(urlText);
      if (urlText === hostURL) return graph.rootInstanceId;
      const owner = [...packages.values()].find(pkg => routingInside(pkg.directory, path));
      requireCondition(owner, 'closure-routing-owner');
      // A nested node_modules path is not owned by its surrounding package.
      requireCondition(!relative(owner.directory, path).split(sep).includes('node_modules'), 'closure-routing-owner');
      return owner.instance.id;
    };
    let delegated: { specifier: string; parentURL: string; targetId: string; result?: ResolveFnOutput } | undefined;
    const resolve = (specifier: string, context: ResolveHookContext, nextResolve: ClosureNextResolve): ResolveFnOutput => {
      try {
        // createRequire.resolve re-enters synchronous hooks with the real target package
        // manifest as parent. Only this exact active delegation may bypass rerouting.
        if (delegated && specifier === delegated.specifier && context.parentURL === delegated.parentURL) {
          const result = nextResolve(specifier, context);
          requireCondition(ownerOf(result.url) === delegated.targetId, 'closure-routing-target');
          delegated.result = result;
          return result;
        }
        requireCondition(typeof context.parentURL === 'string', 'closure-routing-parent');
        const ownerId = ownerOf(context.parentURL);
        requireCondition(specifier.length > 0 && specifier.length <= 2048 && !/[\\%?]/.test(specifier)
          && (!specifier.includes('#') || (specifier.startsWith('#') && specifier.indexOf('#', 1) < 0)), 'closure-routing-specifier');
        if (isBuiltin(specifier)) {
          const result = nextResolve(specifier, context);
          requireCondition(isBuiltin(result.url), 'closure-routing-target');
          return result;
        }
        if (specifier.startsWith('#') || specifier.startsWith('.') || specifier.startsWith('/')
          || /^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(specifier)) {
          if (specifier.startsWith('#')) requireCondition(specifier !== '#' && !specifier.startsWith('#/'), 'closure-routing-specifier');
          else if (!specifier.startsWith('./') && !specifier.startsWith('../')) checkedPath(specifier.startsWith('/')
            ? pathToFileURL(specifier).href : specifier);
          const result = nextResolve(specifier, context);
          if (specifier.startsWith('#') && isBuiltin(result.url)) return result;
          requireCondition(ownerOf(result.url) === ownerId,
            specifier.startsWith('#') ? 'closure-imports-external-unroutable' : 'closure-routing-cross-instance');
          return result;
        }
        const segments = specifier.split('/');
        const count = specifier.startsWith('@') ? 2 : 1;
        const name = routingName(segments.slice(0, count).join('/'));
        const subpath = segments.slice(count);
        requireCondition(subpath.every(part => part.length > 0 && part !== '.' && part !== '..'), 'closure-routing-specifier');
        const owner = packages.get(ownerId)!;
        const key = `${ownerId}:${name}`;
        requireCondition(name === owner.instance.name || bindings.has(key), 'closure-routing-undeclared');
        const targetId = name === owner.instance.name ? ownerId : bindings.get(key);
        requireCondition(typeof targetId === 'string', 'closure-routing-optional-missing');
        const target = packages.get(targetId)!;
        // Real package.json is an inventory-listed parent usable by bootstrap guards.
        const parentURL = pathToFileURL(join(target.directory, 'package.json')).href;
        const routed = target.instance.name + (subpath.length ? `/${subpath.join('/')}` : '');
        let result: ResolveFnOutput;
        if (context.conditions.includes('require')) {
          // Node 24's CJS default nextResolve ignores a changed parentURL. Re-enter
          // through a real createRequire parent instead; never evaluate the module.
          const previous = delegated;
          const frame: NonNullable<typeof delegated> = { specifier: routed, parentURL, targetId };
          delegated = frame;
          try {
            const path = createRequire(parentURL).resolve(routed);
            result = { ...(frame.result ?? { url: pathToFileURL(path).href }), shortCircuit: true };
          } finally { delegated = previous; }
        } else result = nextResolve(routed, { ...context, parentURL });
        requireCondition(ownerOf(result.url) === targetId, 'closure-routing-target');
        return result;
      } catch (error) {
        if (error instanceof ReleaseError) throw error;
        throw new ReleaseError('closure-routing-resolution-failed');
      }
    };
    return Object.freeze({ resolve, ownerOf });
  } catch (error) {
    if (error instanceof ReleaseError) throw error;
    throw new ReleaseError('closure-routing-invalid');
  }
}
