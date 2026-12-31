/**
 * S1 / S4 unit：同 pid 同 conversationId 复用 Pool；打开会话有 latency 打点样本
 */
import { randomUUID } from "node:crypto";
import assert from "node:assert/strict";
import pg from "pg";
import {
  openPgStorage,
  clearPgStorageHandleCache,
  storageHandleCacheStats,
  releasePgStorage,
} from "./src/storage-pg.mjs";

const url = process.env.WEAVER_TEST_PG_URL ?? "postgresql://weaver@127.0.0.1:25434/pi_durable_shared";
const database = `cache_${randomUUID().replaceAll("-", "")}`;
const admin = new pg.Client({ connectionString: url.replace(/\/[^/]+$/u, "/postgres") });

let exitCode = 0;
try {
  await admin.connect();
  await admin.query(`CREATE DATABASE ${database}`);
  const connection = url.replace(/\/[^/]+$/u, `/${database}`);
  const prefix = `c_${randomUUID().replaceAll("-", "")}`;

  await clearPgStorageHandleCache();
  const first = await openPgStorage(connection, { prefix });
  const second = await openPgStorage(connection, { prefix });
  const stats = storageHandleCacheStats();

  assert.equal(first.__weaverPool, second.__weaverPool, "same pid second open must reuse Pool");
  assert.equal(stats.creates, 1, "must create Pool only once");
  assert.equal(stats.hits, 1, "second open must be a cache hit");
  assert.ok(stats.openLatencyMs.length >= 2, "open-session latency samples required (S4)");
  assert.ok(stats.openLatencyMs.every((ms) => Number.isFinite(ms) && ms >= 0), "latency samples must be finite");

  // 必须用完整独立 prefix：存储核心可能截断过长前缀，`${prefix}_other` 会与原 conversation 撞表
  const otherPrefix = `c_${randomUUID().replaceAll("-", "")}`;
  const other = await openPgStorage(connection, { prefix: otherPrefix });
  assert.notEqual(other.__weaverPool, first.__weaverPool, "different conversation must use different Pool");

  await releasePgStorage(connection, { prefix });
  const afterRelease = storageHandleCacheStats();
  assert.equal(afterRelease.size, 1, "release removes only the targeted conversation handle");

  process.env.WEAVER_STORAGE_HANDLE_CACHE_MAX = "1";
  const active = await openPgStorage(connection, { prefix, pin: true });
  await openPgStorage(connection, { prefix: otherPrefix, pin: true });
  assert.ok(storageHandleCacheStats().keys.includes(prefix));
  assert.equal((await active.__weaverPool.query("select 1")).rowCount, 1);
  await releasePgStorage(connection, { prefix: otherPrefix });
  await releasePgStorage(connection, { prefix, keep: true });
  assert.equal((await openPgStorage(connection, { prefix })).__weaverPool, active.__weaverPool);

  console.log(JSON.stringify({
    ok: true,
    s1PoolReuse: true,
    s4OpenLatencySamples: stats.openLatencyMs.length,
    creates: stats.creates,
    hits: stats.hits,
  }, null, 2));
} catch (failure) {
  exitCode = 1;
  console.error(JSON.stringify({ ok: false, error: String(failure?.message ?? failure).slice(0, 400) }, null, 2));
} finally {
  await clearPgStorageHandleCache().catch(() => undefined);
  await admin.query(`DROP DATABASE IF EXISTS ${database} WITH (FORCE)`).catch(() => undefined);
  await admin.end().catch(() => undefined);
  setTimeout(() => process.exit(exitCode), 100);
}
