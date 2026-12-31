/**
 * The SDK's portable SQLite storage core over PostgreSQL.
 *
 * pi-durable ships memory, JSONL and SQLite backends, and its SQLite storage is written against a
 * small `SqliteDatabase` facade (exec/run/get/all/transaction/close). Implementing that facade over
 * PostgreSQL keeps one durable journal that any host replica can open, instead of a file only the
 * pod that created it can see.
 *
 * The dialect gap is narrow: `STRICT`, `json_valid(...)` and `INSERT OR IGNORE` appear in the
 * migrations, and `ON CONFLICT` already means the same thing on both engines. Values stay TEXT so
 * the storage core's own JSON handling is untouched.
 *
 * Intent 0jBRf88DbD / R3：进程内按 conversationId（prefix）缓存句柄，禁止每轮新建 Pool + 迁移锁；
 * 驱逐为 LRU + 会话结束/空闲 TTL。附录 4：打开会话耗时打点。
 */
import pg from "pg";
import { SqliteStorage } from "@earendil-works/pi-durable/storage/sqlite";

const { Client, Pool, types } = pg;

// The ID and sequence namespaces live in BIGINT columns; their values stay far below 2^53.
types.setTypeParser(20, (value) => Number(value));

/** Rewrites the few SQLite-only constructs into their PostgreSQL spelling. */
export function toPostgresSql(sql) {
  let translated = sql.replace(/\s+STRICT\b/gu, "");
  // SQLite integers are 64-bit; PostgreSQL INTEGER is 32-bit, and the core uses MAX_SAFE_INTEGER
  // as an open-ended cutoff. BIGINT keeps those semantics.
  translated = translated.replace(/\bINTEGER\b/gu, "BIGINT");
  translated = translated.replace(/json_valid\s*\(\s*([A-Za-z_][A-Za-z0-9_.]*)\s*\)/gu,
    "(($1) IS NULL OR ($1)::jsonb IS NOT NULL)");
  translated = translated.replace(/INSERT\s+OR\s+IGNORE\s+INTO/giu, "INSERT INTO");
  if (/INSERT\s+OR\s+IGNORE/iu.test(sql)) translated = `${translated} ON CONFLICT DO NOTHING`;
  return translated;
}

/**
 * Rewrites the core's `?` placeholders into PostgreSQL's positional form.
 *
 * Quoted spans are skipped: a `?` inside a JSON literal or a check expression is data, not a
 * binding.
 */
export function toPostgresParams(sql) {
  let index = 0;
  let quoted = false;
  let out = "";
  for (const character of sql) {
    if (character === "'") quoted = !quoted;
    if (character === "?" && !quoted) { index += 1; out += `$${index}`; continue; }
    out += character;
  }
  return out;
}

function bind(sql) {
  return toPostgresParams(toPostgresSql(sql));
}

/** Development aid: print the statement that failed, with its bindings. */
function report(sql, params, failure) {
  if (process.env.WEAVER_PG_DEBUG === "1") {
    console.error(JSON.stringify({ sql: bind(sql).slice(0, 300), params: params.map((p) => String(p).slice(0, 40)),
      error: String(failure?.message ?? failure).slice(0, 200) }));
  }
  throw failure;
}

function normalise(value) {
  if (value instanceof Uint8Array) return Buffer.from(value);
  if (typeof value === "bigint") return value.toString();
  return value;
}

/**
 * One connection, operations serialised.
 *
 * The storage core documents that unrelated work must queue behind a transaction, so the adapter
 * keeps that guarantee itself rather than relying on the caller.
 */
class PgDatabase {
  constructor(pool) {
    this.pool = pool;
    this.tail = Promise.resolve();
  }

  #enqueue(operation) {
    const settled = this.tail.then(operation, operation);
    this.tail = settled.then(() => undefined, () => undefined);
    return settled;
  }

  async exec(sql) {
    return this.#enqueue(async () => { await this.pool.query(toPostgresSql(sql)); });
  }

  async run(sql, ...params) {
    return this.#enqueue(async () => {
      try { await this.pool.query(bind(sql), params.map(normalise)); } catch (failure) { report(sql, params, failure); }
    });
  }

  async get(sql, ...params) {
    return this.#enqueue(async () => {
      try {
        const result = await this.pool.query(bind(sql), params.map(normalise));
        return result.rows[0];
      } catch (failure) { report(sql, params, failure); }
    });
  }

  async all(sql, ...params) {
    return this.#enqueue(async () => {
      try {
        const result = await this.pool.query(bind(sql), params.map(normalise));
        return result.rows;
      } catch (failure) { report(sql, params, failure); }
    });
  }

  async transaction(callback) {
    return this.#enqueue(async () => {
      const client = await this.pool.connect();
      try {
        await client.query("BEGIN");
        const handle = {
          exec: async (sql) => {
            try { await client.query(bind(sql)); } catch (failure) { report(sql, [], failure); }
          },
          run: async (sql, ...params) => {
            try { await client.query(bind(sql), params.map(normalise)); } catch (failure) { report(sql, params, failure); }
          },
          get: async (sql, ...params) => {
            try { return (await client.query(bind(sql), params.map(normalise))).rows[0]; } catch (failure) { report(sql, params, failure); }
          },
          all: async (sql, ...params) => {
            try { return (await client.query(bind(sql), params.map(normalise))).rows; } catch (failure) { report(sql, params, failure); }
          },
        };
        const value = await callback(handle);
        await client.query("COMMIT");
        return value;
      } catch (failure) {
        try {
          await client.query("ROLLBACK");
        } catch (rollbackFailure) {
          throw new AggregateError([failure, rollbackFailure], "transaction failed and rollback failed");
        }
        throw failure;
      } finally {
        client.release();
      }
    });
  }

  async close() {
    await this.pool.end();
  }
}

/**
 * Allocates ids from the shared row instead of from process memory.
 *
 * The core seeds a counter at open and advances it in memory; two replicas would hand out the same
 * id and collide on the primary key. Every id is therefore allocated with one atomic update, and
 * `commit` keeps the stored value through `max(stored, candidate)`, so a later commit cannot move
 * the counter backwards.
 */
function allocateFromDatabase(storage, database, table = "durable_metadata") {
  storage.mintId = async () => {
    const row = await database.get(
      `UPDATE ${table} SET next_id = ((next_id)::bigint + 1)::text WHERE singleton = 1 RETURNING ((next_id)::bigint - 1)::text AS id`);
    if (row === undefined) throw new Error("durable metadata row is missing");
    // The core's ids are numbers at runtime (the brand is erased); handing back a string would
    // break the ordering it relies on.
    return Number(row.id);
  };
  return storage;
}

/** True when the shared journal answers; used by the readiness probe. */
export async function pgReachable(connectionString, timeoutMs = 2_000) {
  const client = new Client({ connectionString, connectionTimeoutMillis: timeoutMs });
  try {
    await client.connect();
    await client.query("SELECT 1");
    return true;
  } catch {
    return false;
  } finally {
    await client.end().catch(() => undefined);
  }
}

/**
 * 句柄缓存键：连接串 + schema prefix（conversationId 映射后的 prefix）
 *
 * @param {string} connectionString PG 连接串；不可空
 * @param {string|undefined} prefix 表前缀；空串表示全局 journal
 * @returns {string}
 */
function cacheKey(connectionString, prefix) {
  return `${connectionString}\0${prefix ?? ""}`;
}

/**
 * 默认 LRU 容量与空闲 TTL（R3）。细则可按环境覆盖，不必改合同。
 * WEAVER_STORAGE_HANDLE_CACHE_MAX：最大句柄数，默认 32
 * WEAVER_STORAGE_HANDLE_IDLE_TTL_MS：空闲释放毫秒，默认 1800000（30min，对齐池 idle 量级）
 */
function cacheLimits() {
  const max = Number(process.env.WEAVER_STORAGE_HANDLE_CACHE_MAX ?? 32);
  const idleTtlMs = Number(process.env.WEAVER_STORAGE_HANDLE_IDLE_TTL_MS ?? 1_800_000);
  return {
    max: Number.isFinite(max) && max > 0 ? Math.floor(max) : 32,
    idleTtlMs: Number.isFinite(idleTtlMs) && idleTtlMs > 0 ? Math.floor(idleTtlMs) : 1_800_000,
  };
}

/** @type {Map<string, { storage: object, pool: import('pg').Pool, lastUsed: number, creates: number, hits: number, openGeneration: number }>} */
const handleCache = new Map();
let cacheCreates = 0;
let cacheHits = 0;
let openLatencySamplesMs = [];

/**
 * 读取句柄缓存可观测快照（单测 / smoke S1）
 *
 * @returns {{ size: number, creates: number, hits: number, keys: string[], openLatencyMs: number[] }}
 */
export function storageHandleCacheStats() {
  return {
    size: handleCache.size,
    creates: cacheCreates,
    hits: cacheHits,
    keys: [...handleCache.keys()].map((key) => key.split("\0")[1] ?? ""),
    openLatencyMs: [...openLatencySamplesMs],
  };
}

/**
 * 清空进程内句柄缓存并关闭底层 Pool（测试或进程退出）
 *
 * @returns {Promise<void>}
 */
export async function clearPgStorageHandleCache() {
  const entries = [...handleCache.values()];
  handleCache.clear();
  cacheCreates = 0;
  cacheHits = 0;
  openLatencySamplesMs = [];
  await Promise.all(entries.map(async (entry) => {
    try {
      if (entry.storage.__weaverForceClose) await entry.storage.__weaverForceClose();
      else await entry.pool.end();
    } catch {
      await entry.pool.end().catch(() => undefined);
    }
  }));
}

/**
 * 会话结束时显式释放某一 conversation 句柄（R3：会话结束释放）
 *
 * @param {string} connectionString PG 连接串；不可空
 * @param {{ prefix?: string, keep?: boolean }} [options] keep 表示解除占用并保留空闲句柄
 * @returns {Promise<boolean>} 是否找到并释放
 */
export async function releasePgStorage(connectionString, options = {}) {
  const key = cacheKey(connectionString, options.prefix);
  const entry = handleCache.get(key);
  if (!entry) return false;
  if (options.keep) {
    entry.pinned = false;
    entry.lastUsed = Date.now();
    await evictIfNeeded();
    return true;
  }
  handleCache.delete(key);
  try {
    if (entry.storage.__weaverForceClose) await entry.storage.__weaverForceClose();
    else await entry.pool.end();
  } catch {
    await entry.pool.end().catch(() => undefined);
  }
  return true;
}

/**
 * 按 LRU + 空闲 TTL 驱逐超额句柄；真正 close Pool，避免泄漏
 *
 * @returns {Promise<void>}
 */
async function evictIfNeeded() {
  const { max, idleTtlMs } = cacheLimits();
  const now = Date.now();
  for (const [key, entry] of [...handleCache.entries()]) {
    if (entry.pinned || now - entry.lastUsed <= idleTtlMs) continue;
    handleCache.delete(key);
    try {
      if (entry.storage.__weaverForceClose) await entry.storage.__weaverForceClose();
      else await entry.pool.end();
    } catch {
      await entry.pool.end().catch(() => undefined);
    }
  }
  while (handleCache.size > max) {
    const oldest = [...handleCache].find(([, entry]) => !entry.pinned)?.[0];
    if (oldest === undefined) break;
    const entry = handleCache.get(oldest);
    handleCache.delete(oldest);
    if (!entry) continue;
    try {
      if (entry.storage.__weaverForceClose) await entry.storage.__weaverForceClose();
      else await entry.pool.end();
    } catch {
      await entry.pool.end().catch(() => undefined);
    }
  }
}

/**
 * 附录 4：打开会话耗时打点（日志字段 + 进程内样本，供 p95 决策）
 *
 * @param {{ cacheHit: boolean, prefix: string, durationMs: number, openGeneration: number }} sample
 */
function recordOpenLatency(sample) {
  openLatencySamplesMs.push(sample.durationMs);
  if (openLatencySamplesMs.length > 256) openLatencySamplesMs.shift();
  console.log(JSON.stringify({
    event: "weaver.storage.open_session",
    cacheHit: sample.cacheHit,
    prefix: sample.prefix || "",
    durationMs: sample.durationMs,
    openGeneration: sample.openGeneration,
  }));
}

/**
 * 真正打开（并 migrate）共享 journal；仅缓存未命中时调用
 *
 * @param {string} connectionString
 * @param {{ prefix?: string, max?: number }} options
 * @returns {Promise<{ storage: object, pool: import('pg').Pool }>}
 */
async function openPgStorageUncached(connectionString, options = {}) {
  const pool = new Pool({ connectionString, max: Number(options.max ?? 4) });
  const database = new PgDatabase(pool);
  // Migrations create tables, and two replicas booting at the same time would race on the catalog.
  // The lock is keyed by the schema prefix, so different conversations still open in parallel.
  const lockKey = options.prefix ?? "";
  const guard = new pg.Client({ connectionString });
  await guard.connect();
  await guard.query("SELECT pg_advisory_lock(hashtext($1)::bigint)", [lockKey]);
  try {
    const storage = await SqliteStorage.open(database, options.prefix === undefined ? {} : { prefix: options.prefix });
    // The prefix namespaces the tables, so the allocator must target the same table the core uses.
    allocateFromDatabase(storage, database, `${options.prefix ?? ""}durable_metadata`);
    // 供 S1 断言：同 pid 复用时 pool 身份不变
    storage.__weaverPool = pool;
    storage.__weaverCacheKey = cacheKey(connectionString, options.prefix);
    return { storage, pool };
  } catch (failure) {
    await pool.end().catch(() => undefined);
    throw failure;
  } finally {
    await guard.query("SELECT pg_advisory_unlock(hashtext($1)::bigint)", [lockKey]).catch(() => undefined);
    await guard.end().catch(() => undefined);
  }
}

/**
 * Opens (and migrates) the durable journal in PostgreSQL.
 *
 * 同 pid、同 conversationId（prefix）第二次打开必须命中进程缓存，不得再 open Pool + advisory migrate。
 *
 * @param {string} connectionString PG 连接串；不可空
 * @param {{ prefix?: string, max?: number, pin?: boolean }} [options] prefix 按 conversation 分片；max 为 Pool 连接上限
 * @returns {Promise<object>} SqliteStorage 句柄（带 __weaverPool 供观测）
 */
export async function openPgStorage(connectionString, options = {}) {
  const started = Date.now();
  const key = cacheKey(connectionString, options.prefix);
  const cached = handleCache.get(key);
  if (cached) {
    handleCache.delete(key);
    if (options.pin) cached.pinned = true;
    cached.lastUsed = Date.now();
    cached.hits += 1;
    cacheHits += 1;
    handleCache.set(key, cached);
    recordOpenLatency({
      cacheHit: true,
      prefix: options.prefix ?? "",
      durationMs: Date.now() - started,
      openGeneration: cached.openGeneration,
    });
    return cached.storage;
  }

  await evictIfNeeded();
  const opened = await openPgStorageUncached(connectionString, options);
  cacheCreates += 1;
  const entry = {
    pinned: Boolean(options.pin),
    storage: opened.storage,
    pool: opened.pool,
    lastUsed: Date.now(),
    creates: 1,
    hits: 0,
    openGeneration: cacheCreates,
  };
  handleCache.set(key, entry);
  // close() 不再拆缓存池：权威释放走 releasePgStorage / clear / idle eviction，避免多轮复用被误关
  const originalClose = opened.storage.close?.bind(opened.storage);
  opened.storage.close = async () => {
    // 调用方 close 只表示本轮不用；句柄仍可由缓存持有直至驱逐
    return undefined;
  };
  opened.storage.__weaverForceClose = originalClose;
  recordOpenLatency({
    cacheHit: false,
    prefix: options.prefix ?? "",
    durationMs: Date.now() - started,
    openGeneration: entry.openGeneration,
  });
  await evictIfNeeded();
  return opened.storage;
}
