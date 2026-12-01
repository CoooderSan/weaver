/**
 * One turn per conversation at a time, across replicas.
 *
 * A conversation is the durable thing and a turn is the unit of work; two replicas must never run
 * the same conversation at once, while different conversations must stay parallel. The lock lives
 * in the shared database for the same reason the journal does — an in-process lock would only
 * protect the pod that happens to hold it.
 *
 * A lease carries an expiry so a replica that dies mid-turn cannot block the conversation forever;
 * the next turn may take an expired lease. Waiting is bounded: the caller either gets the lease or
 * learns that another turn is still running.
 */
import pg from "pg";

const TABLE = "weaver_turn_lease";

export class TurnLeaseBusy extends Error {
  constructor(conversationKey) {
    super(`turn-in-progress:${conversationKey}`);
    this.name = "TurnLeaseBusy";
  }
}

export async function openTurnLease(connectionString) {
  const pool = new pg.Pool({ connectionString, max: 2 });
  // Two replicas booting together would both run `CREATE TABLE IF NOT EXISTS`, which still races on
  // the catalog; the lock makes creation a one-time event.
  const creator = await pool.connect();
  try {
    await creator.query("BEGIN");
    await creator.query("SELECT pg_advisory_xact_lock(hashtext($1)::bigint)", [TABLE]);
    await creator.query(`CREATE TABLE IF NOT EXISTS ${TABLE} (
      conversation_key TEXT PRIMARY KEY,
      owner TEXT NOT NULL,
      expires_at TIMESTAMPTZ NOT NULL
    )`);
    await creator.query("COMMIT");
  } catch (failure) {
    await creator.query("ROLLBACK").catch(() => undefined);
    throw failure;
  } finally {
    creator.release();
  }

  return {
    /**
     * Takes the lease, or waits until it is free. Returns a release function; throws
     * {@link TurnLeaseBusy} when another turn still holds it after the wait budget.
     */
    async acquire(conversationKey, owner, { waitMs = 60_000, ttlMs = 45_000, heartbeatMs = 15_000 } = {}) {
      const deadline = Date.now() + waitMs;
      for (;;) {
        const taken = await pool.query(
          `INSERT INTO ${TABLE} (conversation_key, owner, expires_at) VALUES ($1, $2, now() + ($3 || ' milliseconds')::interval)
           ON CONFLICT (conversation_key) DO UPDATE
             SET owner = EXCLUDED.owner, expires_at = EXCLUDED.expires_at
             WHERE ${TABLE}.expires_at < now()
           RETURNING owner`,
          [conversationKey, owner, String(ttlMs)],
        );
        if (taken.rows[0]?.owner === owner) {
          // Keep the lease alive while the turn runs. Without this the expiry would have to cover
          // the longest possible turn, and a replica that dies would block the conversation for
          // that long; with it, a dead replica is replaced within one expiry.
          const heartbeat = setInterval(() => {
            void pool.query(
              `UPDATE ${TABLE} SET expires_at = now() + ($2 || ' milliseconds')::interval
               WHERE conversation_key = $1 AND owner = $3`,
              [conversationKey, String(ttlMs), owner],
            ).catch(() => undefined);
          }, heartbeatMs);
          heartbeat.unref?.();
          let released = false;
          return async () => {
            if (released) return;
            released = true;
            clearInterval(heartbeat);
            await pool.query(`DELETE FROM ${TABLE} WHERE conversation_key = $1 AND owner = $2`, [conversationKey, owner])
              .catch(() => undefined);
          };
        }
        if (Date.now() >= deadline) throw new TurnLeaseBusy(conversationKey);
        await new Promise((resolve) => setTimeout(resolve, 100));
      }
    },
    async close() { await pool.end(); },
  };
}
