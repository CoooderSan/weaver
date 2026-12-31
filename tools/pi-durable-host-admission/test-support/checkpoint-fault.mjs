/**
 * Test-only --import hook. Fails the next N inserts of a terminal callback row
 * so the smoke can watch a holder keep the turn lease across a lost checkpoint.
 */
import pg from "pg";

const original = pg.Pool.prototype.query;
let remaining = Number(process.env.WEAVER_CHECKPOINT_FAULTS ?? 0);

pg.Pool.prototype.query = function query(sql, values) {
  const text = typeof sql === "string" ? sql : sql?.text ?? "";
  const params = Array.isArray(values) ? values : sql?.values ?? [];
  if (remaining > 0 && text.includes("weaver_run_callbacks") && text.includes("INSERT")
      && String(params[2] ?? "").includes('"result"')) {
    remaining -= 1;
    return Promise.reject(new Error("checkpoint-unavailable"));
  }
  return original.apply(this, arguments);
};
