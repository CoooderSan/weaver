import pg from "pg";
import { setTimeout } from "node:timers";

// The Service can point at a different pool while the execution still lives on
// the old Host. Keep requests durable across connection loss and Host restart.
export function sharedCancellation(url, runtime, active, cancel) {
  const pool = new pg.Pool({ connectionString: url, max: 2, connectionTimeoutMillis: 2000, statement_timeout: 3000 });
  pool.on("error", () => console.error("cancel-pool-disconnected"));
  let initialized;
  async function init() {
    const client = await pool.connect();
    try {
      await client.query("BEGIN");
      await client.query("SELECT pg_advisory_xact_lock(hashtext('weaver_run_cancellations'))");
      await client.query(`CREATE TABLE IF NOT EXISTS weaver_run_cancellations (
        runtime_id text NOT NULL, run_id text NOT NULL, requested_at timestamptz NOT NULL DEFAULT now(),
        PRIMARY KEY(runtime_id, run_id))`);
      await client.query(`CREATE TABLE IF NOT EXISTS weaver_run_callbacks (
        runtime_id text NOT NULL, run_id text NOT NULL, payload text NOT NULL,
        delivered boolean NOT NULL DEFAULT false, PRIMARY KEY(runtime_id, run_id))`);
      await client.query("COMMIT");
    } catch (error) {
      await client.query("ROLLBACK").catch(() => {});
      throw error;
    } finally {
      client.release();
    }
  }
  async function query(sql, ids, ...values) {
    initialized ??= init().catch(error => { initialized = undefined; throw error; });
    await initialized;
    return pool.query(sql, [runtime, ids, ...values]);
  }
  async function check(ids) {
    const result = await query("SELECT run_id FROM weaver_run_cancellations WHERE runtime_id=$1 AND run_id=ANY($2::text[])", ids);
    await Promise.all(result.rows.map(row => cancel(row.run_id)));
  }
  async function poll() {
    try {
      // Admission tickets in the drain set are symbols, not Run IDs.
      const ids = [...active].filter(id => typeof id === "string");
      if (ids.length) await check(ids);
    } catch {
      console.error("cancel-poll-unavailable");
    } finally {
      setTimeout(poll, 200).unref();
    }
  }
  void poll();
  return {
    check,
    async completion(id) {
      const { rows } = await query("SELECT payload,delivered FROM weaver_run_callbacks WHERE runtime_id=$1 AND run_id=$2", id);
      if (!rows.length) return null;
      return { ...JSON.parse(rows[0].payload), resultSent: rows[0].delivered };
    },
    async checkpoint(run) {
      // Preserve the first terminal envelope even across a lost HTTP or database ACK.
      const payload = JSON.stringify({ callbackBaseUrl: run.callbackBaseUrl, events: run.events, flushed: run.flushed, result: run.result });
      const { rows } = await query(`INSERT INTO weaver_run_callbacks AS old(runtime_id,run_id,payload)
        VALUES ($1,$2,$3) ON CONFLICT(runtime_id,run_id) DO UPDATE SET payload=EXCLUDED.payload
        WHERE NOT (old.payload::jsonb ? 'result') RETURNING run_id`, run.runId, payload);
      if (!rows.length) return this.completion(run.runId);
      return null;
    },
    async delivered(id) {
      await query("UPDATE weaver_run_callbacks SET delivered=true WHERE runtime_id=$1 AND run_id=$2", id);
    },
    async request(id) {
      // Late retries can arrive after terminal cleanup. Expire orphan requests
      // on subsequent writes, without sweeping other runtimes.
      await query(`WITH expired AS (
        DELETE FROM weaver_run_cancellations WHERE runtime_id=$1 AND run_id<>$2
          AND requested_at < now() - interval '30 days'
      ) INSERT INTO weaver_run_cancellations(runtime_id,run_id) VALUES ($1,$2)
        ON CONFLICT (runtime_id,run_id) DO UPDATE SET requested_at=now()`, id);
    },
    async finish(id) {
      await query("DELETE FROM weaver_run_cancellations WHERE runtime_id=$1 AND run_id=$2", id);
    },
  };
}
