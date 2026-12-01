import { constants } from 'node:fs';
import { chmod, lstat, mkdir, open, readdir, realpath, writeFile } from 'node:fs/promises';
import { basename, dirname, isAbsolute, join, relative, resolve, sep } from 'node:path';
import { canonicalData, MAX_DOCUMENT_BYTES, ReleaseError, requireCondition, sha256 } from './canonical.js';
import { MAX_FILE_BYTES, MAX_FILES, MAX_RELEASE_BYTES, releasePath } from './manifest.js';

export interface WorkspaceSelection { directory: string; include: readonly string[] }
export interface ClosureOptions {
  /** All installed sources/resolution walks must remain inside this operator-selected root. */
  sourceRoot: string;
  rootPackage: string;
  lockfile: string;
  /** Required for every real package outside a node_modules tree, including rootPackage. */
  workspacePackages: readonly WorkspaceSelection[];
}
export interface ClosureInstance {
  readonly id: string;
  readonly name: string;
  readonly version: string;
  readonly path: string;
  readonly packageJsonSha256: string;
  /** null means entire installed package content, excluding all node_modules directories. */
  readonly include: readonly string[] | null;
}
export interface ClosureEdge {
  readonly from: string;
  /** Binding specifier, not necessarily the target manifest name (npm aliases). */
  readonly name: string;
  readonly range: string;
  readonly kind: 'dependencies' | 'optionalDependencies' | 'peerDependencies';
  readonly optional: boolean;
  readonly to: string | null;
}
export interface InstalledClosure {
  readonly schemaVersion: 1;
  readonly layout: 'physical-defaults-isolated-v1';
  readonly rootInstanceId: string;
  readonly platform: string;
  readonly nodeVersion: string;
  readonly instances: readonly ClosureInstance[];
  readonly edges: readonly ClosureEdge[];
  readonly defaults: Readonly<Record<string, string>>;
  readonly lockfile: { readonly path: 'pnpm-lock.yaml'; readonly sha256: string };
}
interface SourceInstance { directory: string; instance: ClosureInstance }
interface Scan { sourceRoot: string; graph: InstalledClosure; sources: SourceInstance[]; lockfile: Buffer }
interface SourceFile { source: string; path: string; size: number; sha256: string; executable: boolean }

function inside(root: string, path: string): boolean {
  const rel = relative(root, path);
  return rel === '' || (rel !== '..' && !rel.startsWith(`..${sep}`) && !isAbsolute(rel));
}
function packageName(value: unknown): string {
  requireCondition(typeof value === 'string' && value.length <= 214
    && /^(?:@[a-zA-Z0-9][a-zA-Z0-9._-]*\/)?[a-zA-Z0-9][a-zA-Z0-9._-]*$/.test(value), 'closure-invalid-package-name');
  releasePath(value);
  return value;
}
function record(value: unknown): Record<string, unknown> {
  requireCondition(value !== null && typeof value === 'object' && !Array.isArray(value), 'closure-invalid-package-json');
  return value as Record<string, unknown>;
}
async function exists(path: string): Promise<boolean> {
  try { await lstat(path); return true; } catch (error) {
    if ((error as NodeJS.ErrnoException).code === 'ENOENT') return false;
    throw error;
  }
}
async function directory(path: string, root?: string): Promise<string> {
  const canonical = await realpath(path);
  requireCondition(!root || inside(root, canonical), 'closure-source-escape');
  requireCondition((await lstat(canonical)).isDirectory(), 'closure-invalid-directory');
  return canonical;
}
async function bytes(path: string, maximum: number): Promise<Buffer> {
  const file = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW);
  try {
    const before = await file.stat();
    requireCondition(before.isFile() && before.size <= maximum, 'closure-file-limit');
    const result = await file.readFile();
    const after = await file.stat();
    requireCondition(result.length === before.size && after.size === before.size && after.mtimeMs === before.mtimeMs
      && after.ctimeMs === before.ctimeMs, 'closure-source-changed');
    return result;
  } finally { await file.close(); }
}
function selection(values: readonly string[]): readonly string[] {
  requireCondition(Array.isArray(values) && values.length > 0 && values.length <= 128, 'closure-invalid-selection');
  const items = values.map(value => releasePath(value)).sort();
  requireCondition(items.includes('package.json'), 'closure-invalid-selection');
  for (const [index, item] of items.entries()) {
    requireCondition(safeWorkspacePath(item), 'closure-invalid-selection');
    requireCondition(!items.slice(0, index).some(prior => item === prior || item.startsWith(`${prior}/`)), 'closure-invalid-selection');
  }
  return Object.freeze(items);
}
function safeWorkspacePath(path: string): boolean {
  return !path.split('/').some(segment => segment.startsWith('.')
    || /^(?:node_modules|test|tests|state|output|coverage|secrets|credentials)$/i.test(segment)
    || /\.(?:pem|key|p12|pfx)$/i.test(segment));
}
function selected(path: string, include: readonly string[]): boolean {
  return include.some(item => path === item || path.startsWith(`${item}/`));
}
function dependencyMap(value: unknown): Record<string, string> {
  if (value === undefined) return {};
  const entries = Object.entries(record(value));
  requireCondition(entries.length <= 2048, 'closure-graph-limit');
  return Object.fromEntries(entries.map(([name, range]) => {
    packageName(name);
    requireCondition(typeof range === 'string' && range.length > 0 && range.length <= 2048, 'closure-invalid-dependency');
    return [name, range];
  }));
}
async function resolveDependency(from: string, name: string, root: string): Promise<string | null> {
  for (let parent = from; inside(root, parent); parent = dirname(parent)) {
    if (basename(parent) !== 'node_modules') {
      const candidate = join(parent, 'node_modules', name);
      if (await exists(candidate)) return directory(candidate, root);
    }
    if (parent === root) break;
  }
  return null;
}

async function scan(options: ClosureOptions): Promise<Scan> {
  const sourceRoot = await directory(options.sourceRoot);
  const root = await directory(options.rootPackage, sourceRoot);
  const lockPath = await realpath(options.lockfile);
  requireCondition(inside(sourceRoot, lockPath), 'closure-source-escape');
  const lockfile = await bytes(lockPath, MAX_FILE_BYTES);
  const selections = new Map<string, readonly string[]>();
  requireCondition(Array.isArray(options.workspacePackages) && options.workspacePackages.length <= 2048, 'closure-invalid-selection');
  for (const item of options.workspacePackages) {
    const path = await directory(item.directory, sourceRoot);
    requireCondition(!selections.has(path), 'closure-invalid-selection');
    selections.set(path, selection(item.include));
  }
  const sources: SourceInstance[] = [];
  const identities = new Map<string, string>();
  const defaults = new Map<string, string>();
  const edges: ClosureEdge[] = [];
  // Breadth-first sorted bindings choose physical defaults deterministically; no semver substitutions.
  const visit = async (path: string): Promise<string> => {
    const known = identities.get(path);
    if (known) return known;
    requireCondition(sources.length < 2048, 'closure-graph-limit');
    const include = selections.get(path) ?? null;
    requireCondition(include !== null || (path !== root && relative(sourceRoot, path).split(sep).includes('node_modules')),
      'closure-workspace-selection-required');
    const jsonPath = join(path, 'package.json');
    requireCondition(await realpath(jsonPath) === jsonPath, 'closure-package-json-link');
    const jsonBytes = await bytes(jsonPath, MAX_DOCUMENT_BYTES);
    let parsed: unknown;
    try { parsed = JSON.parse(jsonBytes.toString('utf8')); } catch { throw new ReleaseError('closure-invalid-package-json'); }
    const manifest = record(parsed);
    const name = packageName(manifest.name);
    requireCondition(typeof manifest.version === 'string' && manifest.version.length > 0 && manifest.version.length <= 256,
      'closure-invalid-package-version');
    const id = `p${String(sources.length).padStart(5, '0')}`;
    const instancePath = defaults.has(name) ? `instances/${id}/node_modules/${name}` : `node_modules/${name}`;
    if (!defaults.has(name)) defaults.set(name, id);
    const instance: ClosureInstance = Object.freeze({ id, name, version: manifest.version, path: releasePath(instancePath),
      packageJsonSha256: sha256(jsonBytes), include });
    identities.set(path, id);
    sources.push({ directory: path, instance });
    manifests.set(id, manifest);
    return id;
  };
  const manifests = new Map<string, Record<string, unknown>>();
  const rootInstanceId = await visit(root);
  for (let index = 0; index < sources.length; index++) {
    const source = sources[index]!;
    const manifest = manifests.get(source.instance.id)!;
    const optional = dependencyMap(manifest.optionalDependencies);
    const peers = manifest.peerDependenciesMeta === undefined ? {} : record(manifest.peerDependenciesMeta);
    for (const kind of ['dependencies', 'optionalDependencies', 'peerDependencies'] as const) {
      const dependencies = kind === 'optionalDependencies' ? optional : dependencyMap(manifest[kind]);
      for (const name of Object.keys(dependencies).sort()) {
        if (kind === 'dependencies' && Object.hasOwn(optional, name)) continue;
        requireCondition(edges.length < 20_000, 'closure-graph-limit');
        const peerMeta = kind === 'peerDependencies' && Object.hasOwn(peers, name) ? record(peers[name]) : {};
        const isOptional = kind === 'optionalDependencies' || peerMeta.optional === true;
        const target = await resolveDependency(source.directory, name, sourceRoot);
        requireCondition(target !== null || isOptional, 'closure-required-missing');
        const to = target === null ? null : await visit(target);
        edges.push(Object.freeze({ from: source.instance.id, name, range: dependencies[name]!, kind, optional: isOptional, to }));
      }
    }
  }
  const graph: InstalledClosure = Object.freeze({
    schemaVersion: 1, layout: 'physical-defaults-isolated-v1', rootInstanceId,
    platform: `${process.platform}-${process.arch}`, nodeVersion: process.versions.node,
    instances: Object.freeze(sources.map(source => source.instance)), edges: Object.freeze(edges),
    defaults: Object.freeze(Object.fromEntries([...defaults].sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0))),
    lockfile: Object.freeze({ path: 'pnpm-lock.yaml', sha256: sha256(lockfile) }),
  });
  canonicalData(graph);
  return { sourceRoot, graph, sources, lockfile };
}

async function inventory(scan: Scan): Promise<SourceFile[]> {
  const files: SourceFile[] = [];
  const paths = new Map<string, { path: string; directory: boolean }>();
  let total = scan.lockfile.length;
  const registerPath = (path: string, isDirectory: boolean): void => {
    releasePath(path);
    const parts = path.split('/');
    for (let length = 1; length <= parts.length; length++) {
      const current = parts.slice(0, length).join('/');
      const directory = length < parts.length || isDirectory;
      const prior = paths.get(current.toLowerCase());
      requireCondition(!prior || (prior.path === current && prior.directory && directory), 'closure-path-conflict');
      paths.set(current.toLowerCase(), { path: current, directory });
      requireCondition(paths.size <= MAX_FILES * 4, 'closure-file-limit');
    }
  };
  for (const source of scan.sources) {
    const { directory: root, instance } = source;
    const walk = async (path: string, output: string, ancestors: Set<string>, depth: number): Promise<void> => {
      requireCondition(depth <= 64, 'closure-file-limit');
      const canonical = await realpath(path);
      requireCondition(inside(root, canonical), 'closure-content-escape');
      const packageRelative = relative(root, canonical).split(sep).join('/');
      requireCondition(!packageRelative.split('/').includes('node_modules'), 'closure-content-escape');
      requireCondition(instance.include === null || selected(packageRelative, instance.include), 'closure-content-unselected');
      requireCondition(instance.include === null || safeWorkspacePath(packageRelative), 'closure-content-unselected');
      const stat = await lstat(canonical);
      if (instance.include !== null) {
        requireCondition(safeWorkspacePath(output.slice(instance.path.length + 1)), 'closure-content-unselected');
      }
      registerPath(output, stat.isDirectory());
      if (stat.isDirectory()) {
        requireCondition(!ancestors.has(canonical), 'closure-content-cycle');
        const next = new Set(ancestors).add(canonical);
        const entries = await readdir(canonical);
        requireCondition(entries.length <= MAX_FILES, 'closure-file-limit');
        for (const entry of entries.sort()) {
          if (entry === 'node_modules') continue;
          await walk(join(canonical, entry), `${output}/${entry}`, next, depth + 1);
        }
      } else {
        requireCondition(stat.isFile() && files.length + 2 < MAX_FILES, 'closure-file-limit');
        total += stat.size;
        requireCondition(total <= MAX_RELEASE_BYTES, 'closure-release-limit');
        const content = await bytes(canonical, MAX_FILE_BYTES);
        const hash = sha256(content);
        if (output === `${instance.path}/package.json`) requireCondition(hash === instance.packageJsonSha256, 'closure-source-changed');
        files.push({ source: canonical, path: output, size: content.length, sha256: hash, executable: Boolean(stat.mode & 0o111) });
      }
    };
    const entries = instance.include ?? (await readdir(root)).filter(name => name !== 'node_modules').sort();
    for (const entry of entries) await walk(join(root, entry), `${instance.path}/${entry}`, new Set([root]), 0);
  }
  return files;
}

/**
 * Operator-only, read-only conservative installed graph scan. No installs, package imports,
 * scripts or semver solving. Real directories are identities even for equal name/version.
 * Metadata is deeply frozen and has no source paths; it is NOT an installation approval,
 * executable resolver, compatible-runtime claim, or replacement for the release manifest.
 */
export async function scanInstalledClosure(options: ClosureOptions): Promise<InstalledClosure> {
  try { return (await scan(options)).graph; } catch (error) {
    if (error instanceof ReleaseError) throw error;
    throw new ReleaseError('closure-io-failure');
  }
}

/**
 * Prepare fresh physical staging bytes, preserving whole installed packages and selected
 * workspace build/assets. Source must be a trusted, quiescent operator build tree; this
 * is not a race-proof hostile-filesystem sandbox. All content is read/hashed before writes,
 * then rechecked during copy. Internal links are dereferenced; external links fail closed.
 * Files are fresh 0644/0755 copies, never source hardlinks; snapshot sealing is a later step.
 * Destination's parent must exist, destination must not exist or overlap sourceRoot.
 * On a write-time failure, the partial directory is deliberately retained for operator
 * inspection; no overwrite, automatic cleanup, imports or install scripts are performed.
 * Exact edge routing/native discovery and actual official execution remain unproved.
 */
export async function prepareInstalledClosure(options: ClosureOptions, destination: string): Promise<InstalledClosure> {
  try {
    const scanned = await scan(options);
    const requested = resolve(destination);
    const parent = await directory(dirname(requested));
    const target = join(parent, basename(requested));
    requireCondition(!inside(scanned.sourceRoot, target) && !inside(target, scanned.sourceRoot), 'closure-overlapping-roots');
    requireCondition(!await exists(target), 'closure-destination-exists');
    const files = await inventory(scanned);
    const metadata = canonicalData(scanned.graph);
    requireCondition(files.reduce((sum, file) => sum + file.size, scanned.lockfile.length + Buffer.byteLength(metadata))
      <= MAX_RELEASE_BYTES, 'closure-release-limit');
    await mkdir(target, { mode: 0o700 });
    for (const file of files) {
      requireCondition(await realpath(file.source) === file.source, 'closure-source-changed');
      const content = await bytes(file.source, MAX_FILE_BYTES);
      const stat = await lstat(file.source);
      requireCondition(content.length === file.size && sha256(content) === file.sha256
        && Boolean(stat.mode & 0o111) === file.executable, 'closure-source-changed');
      const output = join(target, file.path);
      await mkdir(dirname(output), { recursive: true, mode: 0o755 });
      await writeFile(output, content, { flag: 'wx', mode: file.executable ? 0o755 : 0o644 });
      await chmod(output, file.executable ? 0o755 : 0o644);
    }
    await writeFile(join(target, scanned.graph.lockfile.path), scanned.lockfile, { flag: 'wx', mode: 0o644 });
    await writeFile(join(target, 'closure.json'), metadata, { flag: 'wx', mode: 0o644 });
    return scanned.graph;
  } catch (error) {
    if (error instanceof ReleaseError) throw error;
    throw new ReleaseError('closure-io-failure');
  }
}
