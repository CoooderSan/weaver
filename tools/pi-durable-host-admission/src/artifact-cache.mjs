/** Per-Host cache. Only the platform owns the digest, retention and registry configuration. */
import { chmod, lstat, statfs, mkdir, mkdtemp, readFile, readdir, realpath, rename, rm, utimes } from "node:fs/promises";
import { join } from "node:path";
import { URL } from "node:url";
import { createHash } from "node:crypto";

export class ArtifactError extends Error {}

/**
 * 保留明确的制品错误，避免将缓存目录消失或磁盘资源不足误判为永久拒收
 * @param {unknown} error 捕获的异常，可为空
 * @param {string} fallback 非系统错误的默认错误码，不能为空
 * @returns {ArtifactError} 可供准入接口分类的异常
 */
export function artifactFailure(error, fallback) {
  if (error instanceof ArtifactError) return error;
  const temporary = ["ENOSPC", "EDQUOT", "ENOENT", "EIO", "EMFILE", "ENFILE", "EBUSY",
    "ESTALE", "EROFS", "ETIMEDOUT", "EAGAIN"].includes(error?.code);
  return new ArtifactError(temporary ? "artifact-unavailable" : fallback);
}

function positive(value, defaultValue) {
  const n = Number(value ?? defaultValue);
  if (!Number.isSafeInteger(n) || n < 1) throw new ArtifactError("artifact-config-invalid");
  return n;
}

async function download(repository, hex, tokenFile, limit) {
  try {
    const base = new URL(repository);
    if (base.search || base.hash || base.username || base.password || !base.pathname.endsWith("/") ||
        (base.protocol !== "https:" && !(base.protocol === "http:" &&
          ["localhost", "127.0.0.1", "[::1]"].includes(base.hostname)))) {
      throw new ArtifactError("artifact-origin-invalid");
    }
    const signal = globalThis.AbortSignal.timeout(30_000);
    for (let attempt = 0; attempt < 2; attempt++) {
      const token = tokenFile ? (await readFile(tokenFile, "utf8")).trim() : "";
      if (tokenFile && !token) throw new ArtifactError("artifact-authorization-failed");
      const res = await globalThis.fetch(new URL(hex + ".json", base), {
        headers: token ? { authorization: "Bearer " + token } : {}, redirect: "error", signal,
      });
      if (res.status === 401 || res.status === 403) {
        await res.body?.cancel();
        if (tokenFile && !attempt) continue;
        throw new ArtifactError("artifact-authorization-failed");
      }
      if (!res.ok || !res.body) {
        await res.body?.cancel();
        throw new ArtifactError("artifact-unavailable");
      }
      const chunks = [];
      let size = 0;
      for await (const chunk of res.body) {
        size += chunk.byteLength;
        if (size > limit) throw new ArtifactError("artifact-too-large");
        chunks.push(chunk);
      }
      const bytes = Buffer.concat(chunks);
      if (createHash("sha256").update(bytes).digest("hex") !== hex) throw new ArtifactError("artifact-digest-mismatch");
      return bytes;
    }
  } catch (error) {
    if (error instanceof ArtifactError) throw error;
    throw new ArtifactError("artifact-unavailable");
  }
}

// SDK snapshots contain read-only directories. Never follow a link during cleanup.
async function treeBytes(path, unlock = false) {
  const stat = await lstat(path);
  const allocated = Math.max(4096, stat.size, (stat.blocks ?? 0) * 512);
  if (!stat.isDirectory()) return allocated;
  if (unlock) await chmod(path, 0o700);
  let bytes = allocated;
  for (const file of await readdir(path)) bytes += await treeBytes(join(path, file), unlock);
  return bytes;
}
async function discard(path) {
  try {
    await treeBytes(path, true);
    await rm(path, { recursive: true });
  } catch (error) {
    // Forget an absent entry, but never free its accounting if a child
    // disappeared during traversal and the parent still occupies space.
    if (error.code !== "ENOENT") throw error;
    try { await lstat(path); } catch (check) {
      if (check.code === "ENOENT") return;
      throw check;
    }
    throw error;
  }
}

export function artifactCache(env, sdk, now = Date.now) {
  const limit = positive(env.WEAVER_ARTIFACT_CACHE_BYTES, 512 * 1024 * 1024);
  const ttl = positive(env.WEAVER_ARTIFACT_IDLE_MS, 24 * 3600_000);
  const active = new Map();
  const copies = new Map();
  const preparing = new Map();
  const counts = { hits: 0, misses: 0, evictions: 0, repairs: 0, failures: 0 };
  let root;
  let tail = Promise.resolve();
  let cold = Promise.resolve();

  // Serialize metadata and eviction only. Never block a warm hit on another download.
  function exclusive(fn) {
    const work = tail.then(fn);
    tail = work.catch(() => {});
    return work;
  }
  let rootId;
  async function initialize() {
    // The volume may be cleared between runs. Never reuse an old index for a
    // replacement directory, or let a new copy take over a live worker's path.
    const directory = env.WEAVER_ARTIFACT_CACHE_DIR;
    await mkdir(directory, { recursive: true, mode: 0o700 });
    const stat = await lstat(directory);
    if (!stat.isDirectory()) throw new ArtifactError("artifact-cache-invalid");
    const id = [stat.dev, stat.ino, stat.birthtimeMs].join(":");
    if (root && rootId === id) return;
    if (active.size) throw new ArtifactError("artifact-cache-busy");
    copies.clear();
    root = undefined;
    const dir = await realpath(env.WEAVER_ARTIFACT_CACHE_DIR);
    for (const key of await readdir(dir)) {
      const path = join(dir, key);
      if (/^\.incoming-[A-Za-z0-9]{6}$/.test(key)) await discard(path);
      if (/^[a-f0-9]{64}-[a-f0-9]{64}$/.test(key)) {
        copies.set(key, { path, size: await treeBytes(path), last: (await lstat(path)).mtimeMs });
      }
    }
    root = dir;
    rootId = id;
  }
  const bytes = () => [...copies.values()].reduce((sum, item) => sum + item.size, 0);
  async function prune(extra = 0) {
    let total = bytes() + extra;
    for (const [key, item] of [...copies].sort((a, b) => a[1].last - b[1].last)) {
      if (active.has(key)) continue;
      if (total <= limit && now() - item.last < ttl) break;
      await discard(item.path);
      total -= item.size;
      copies.delete(key);
      counts.evictions++;
    }
    if (total > limit) throw new ArtifactError("artifact-cache-full");
  }

  async function reserve(manifest) {
    const dirs = new Set();
    const fs = await statfs(root);
    const block = Math.max(fs.bsize, 4096);
    const rounded = size => Math.ceil(size / block) * block;
    let dataBytes = 0;
    for (const file of manifest.files) {
      dataBytes += rounded(file.size);
      for (let i = file.path.indexOf("/"); i >= 0; i = file.path.indexOf("/", i + 1)) {
        dirs.add(file.path.slice(0, i));
      }
    }
    const entries = manifest.files.length + dirs.size + 2;
    const snapshot = dataBytes + (dirs.size + 2) * block + rounded(Buffer.byteLength(sdk.canonicalManifest(manifest)));
    // Charge retained snapshots against the logical cache cap. Scratch space
    // and the new snapshot must also coexist on the underlying filesystem.
    if (snapshot > limit) throw new ArtifactError("artifact-cache-full");
    await prune(snapshot);
    const enough = async () => {
      const free = await statfs(root);
      return free.bavail * free.bsize >= 2 * snapshot && (!free.files || free.ffree >= 2 * entries);
    };
    for (const [key, item] of [...copies].sort((a, b) => a[1].last - b[1].last)) {
      if (await enough()) return;
      if (active.has(key)) continue;
      await discard(item.path);
      copies.delete(key);
      counts.evictions++;
    }
    if (!await enough()) throw new ArtifactError("artifact-cache-full");
  }

  async function prepare(key, descriptor, policy) {
    const cached = copies.get(key);
    if (cached) {
      const alreadyInUse = active.get(key) > 1;
      try {
        const manifest = await sdk.verifySnapshot(join(cached.path, "snapshot"), descriptor.manifestDigest, policy);
        counts.hits++;
        return { item: cached, manifest };
      } catch {
        // Do not replace a directory while another worker can still resolve imports.
        if (alreadyInUse) throw new ArtifactError("artifact-cache-busy");
        await exclusive(async () => {
          await discard(cached.path);
          copies.delete(key);
        });
        counts.repairs++;
      }
    }
    counts.misses++;
    // Bound in-memory JSON, unpack scratch and the pending snapshot together.
    // Metadata and warm hits remain independent of the cold-install queue.
    const task = cold.then(() => install(key, descriptor, policy));
    cold = task.catch(() => {});
    return task;
  }

  async function install(key, descriptor, policy) {
    const data = await download(env.WEAVER_ARTIFACT_BASE_URL, descriptor.digest.slice(7),
      env.WEAVER_ARTIFACT_TOKEN_FILE, sdk.MAX_BUNDLE_BYTES);
    const stage = await mkdtemp(join(root, ".incoming-"));
    try {
      const ready = join(stage, "snapshot");
      const manifest = await sdk.unpackCodeArtifact(data, ready, descriptor, policy, value => exclusive(() => reserve(value)));
      const size = await treeBytes(stage);
      if (size > limit) throw new ArtifactError("artifact-cache-full");
      return await exclusive(async () => {
        await prune(size);
        const path = join(root, key);
        await rename(stage, path);
        const item = { path, size, last: now() };
        copies.set(key, item);
        return { item, manifest };
      });
    } catch (error) {
      await discard(stage);
      throw error;
    }
  }

  /** 按非空制品描述 descriptor 和策略 policy 获取快照，返回路径及释放函数，失败抛出制品或系统异常 */
  async function acquire(descriptor, policy) {
    const key = descriptor.digest.slice(7) + "-" + descriptor.manifestDigest.slice(7);
    if (!/^[a-f0-9]{64}-[a-f0-9]{64}$/.test(key)) throw new ArtifactError("artifact-descriptor-invalid");
    const { work } = await exclusive(async () => {
      await initialize();
      await prune();
      active.set(key, (active.get(key) ?? 0) + 1);
      let work = preparing.get(key);
      if (!work) {
        work = prepare(key, descriptor, policy).finally(() => preparing.delete(key));
        preparing.set(key, work);
      }
      return { work };
    });
    let released = false;
    const release = () => {
      if (released) return;
      released = true;
      const refs = active.get(key) - 1;
      if (refs) active.set(key, refs);
      else active.delete(key);
      const item = copies.get(key);
      if (item) item.last = now();
    };
    try {
      const { item, manifest } = await work;
      // Validate every waiter even when concurrent requests shared a download.
      if (manifest.compatibility.harnessVersion !== descriptor.harnessVersion) {
        throw new ArtifactError("artifact-incompatible");
      }
      item.last = now();
      await utimes(item.path, new Date(item.last), new Date(item.last));
      return { path: join(item.path, "snapshot"), release };
    } catch (error) {
      release();
      counts.failures++;
      throw artifactFailure(error, "artifact-verification-failed");
    }
  }
  return { acquire, stats: () => ({ ...counts, bytes: bytes(), active: active.size, entries: copies.size }) };
}
