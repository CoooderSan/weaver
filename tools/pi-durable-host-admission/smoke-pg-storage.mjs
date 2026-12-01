/**
 * Two host processes must see one journal.
 *
 * The SQLite backend keeps the durable journal in a file only its own pod can open, which is why
 * the deployment needs ReadWriteOnce and a single replica. This smoke runs the same storage core
 * over PostgreSQL: the first connection mints an id, the second must observe it and mint a greater
 * one, which is only possible when both read the same row.
 */
import { randomUUID } from "node:crypto";
import pg from "pg";
import { openPgStorage, clearPgStorageHandleCache } from "./src/storage-pg.mjs";

const url = process.env.WEAVER_TEST_PG_URL ?? "postgresql://weaver@127.0.0.1:25434/pi_durable_shared";
const database = `smoke_${randomUUID().replaceAll("-", "")}`;
const admin = new pg.Client({ connectionString: url.replace(/\/[^/]+$/u, "/postgres") });

let exitCode = 0;
let first;
let second;
try {
  await admin.connect();
  await admin.query(`CREATE DATABASE ${database}`);
  const connection = url.replace(/\/[^/]+$/u, `/${database}`);

  await clearPgStorageHandleCache();
  // 两个 prefix 模拟两个独立打开路径：跨“逻辑副本”仍共享 journal 计数器语义时用无 prefix。
  // 同 prefix 会命中进程缓存（见 test-storage-handle-cache.mjs / S1）；此处验证跨打开仍可见同一行。
  first = await openPgStorage(connection, { prefix: "replica_a_" });
  const mintedByFirst = await first.mintId();

  // 清空缓存后再开，强制第二条物理 Pool，证明共享 DB 行而非进程内存
  await clearPgStorageHandleCache();
  second = await openPgStorage(connection, { prefix: "replica_a_" });
  const mintedBySecond = await second.mintId();
  const conversations = await second.scanConversations({}, 10, undefined, {});

  if (!(BigInt(mintedBySecond) > BigInt(mintedByFirst))) {
    throw new Error(`shared counter did not advance: ${mintedByFirst} then ${mintedBySecond}`);
  }
  if (conversations.items.length !== 0) throw new Error("fresh journal is not empty");

  console.log(JSON.stringify({
    ok: true,
    sharedJournal: true,
    firstMinted: String(mintedByFirst),
    secondMinted: String(mintedBySecond),
    conversations: conversations.items.length,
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
