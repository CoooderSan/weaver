/**
 * Cross-process case-report collector for Vitest `pool: "forks"`.
 *
 * Each eval CLI batch gets its own JSONL file under the report directory
 * (`cases.<batchId>.jsonl`). Concurrent processes sharing WEAVER_EVAL_REPORT_DIR
 * therefore cannot truncate each other's collection or merge unrelated rows.
 */

import {
  appendFileSync,
  existsSync,
  mkdirSync,
  readFileSync,
  writeFileSync,
} from "node:fs";
import { join } from "node:path";
import { randomUUID } from "node:crypto";
import type { CaseReport } from "./report.ts";

const BATCH_ENV = "WEAVER_EVAL_BATCH_ID";

/**
 * Resolves the directory that holds JSONL case rows and suite report artifacts.
 *
 * @param override - Optional absolute/relative directory; when omitted uses
 *   WEAVER_EVAL_REPORT_DIR or `.eval` under cwd
 * @returns Report directory path without a trailing slash
 */
export function resolveReportDirectory(override?: string): string {
  const fromEnv = process.env.WEAVER_EVAL_REPORT_DIR?.trim();
  const chosen = override?.trim() || fromEnv || join(process.cwd(), ".eval");
  return chosen.replace(/\/$/, "");
}

/**
 * Returns the active batch id for this eval CLI process.
 *
 * @returns Batch id from WEAVER_EVAL_BATCH_ID, or null when unset
 */
export function currentBatchId(): string | null {
  const value = process.env[BATCH_ENV]?.trim();
  return value || null;
}

/**
 * Creates a new batch id, exports it for fork workers, and truncates that
 * batch's JSONL only (other concurrent batches are left alone).
 *
 * @param directory - Optional report directory override
 * @param batchId - Optional fixed batch id (tests); otherwise a new UUID
 * @returns The batch id now bound to this process
 */
export function beginReportBatch(directory?: string, batchId?: string): string {
  const id = batchId?.trim() || randomUUID();
  process.env[BATCH_ENV] = id;
  const dir = resolveReportDirectory(directory);
  mkdirSync(dir, { recursive: true, mode: 0o700 });
  writeFileSync(caseReportsPath(dir, id), "", { mode: 0o600 });
  return id;
}

/**
 * Returns the JSONL path used to share CaseReport rows for one batch.
 *
 * @param directory - Report directory; defaults via resolveReportDirectory()
 * @param batchId - Batch id; defaults to currentBatchId() (required when omitted)
 * @returns Absolute or relative path to cases.<batchId>.jsonl
 */
export function caseReportsPath(directory?: string, batchId?: string): string {
  const id = batchId?.trim() || currentBatchId();
  if (!id) {
    throw new Error(
      `Missing ${BATCH_ENV}; call beginReportBatch() before recording case reports`,
    );
  }
  return join(resolveReportDirectory(directory), `cases.${id}.jsonl`);
}

/**
 * Truncates this batch's JSONL. Prefer beginReportBatch() for a new suite.
 *
 * @param directory - Optional report directory override
 * @param batchId - Batch id; defaults to currentBatchId()
 */
export function resetCaseReports(directory?: string, batchId?: string): void {
  const id = batchId?.trim() || currentBatchId();
  if (!id) {
    beginReportBatch(directory);
    return;
  }
  const dir = resolveReportDirectory(directory);
  mkdirSync(dir, { recursive: true, mode: 0o700 });
  writeFileSync(caseReportsPath(dir, id), "", { mode: 0o600 });
}

/**
 * Appends one case report row for the suite summary (safe across fork workers).
 *
 * @param report - Case report artifact from the harness
 * @param directory - Optional report directory override (tests)
 * @param batchId - Optional batch id override (tests)
 */
export function recordCaseReport(
  report: CaseReport,
  directory?: string,
  batchId?: string,
): void {
  const id = batchId?.trim() || currentBatchId();
  if (!id) {
    throw new Error(
      `Missing ${BATCH_ENV}; call beginReportBatch() before recording case reports`,
    );
  }
  const dir = resolveReportDirectory(directory);
  mkdirSync(dir, { recursive: true, mode: 0o700 });
  // Embed batchId so emitReport can reject rows mixed from another batch file.
  const line = { batchId: id, case: report };
  appendFileSync(caseReportsPath(dir, id), `${JSON.stringify(line)}\n`, { mode: 0o600 });
}

/**
 * Reads collected case reports for one batch from its JSONL file.
 *
 * @param directory - Optional report directory override (tests)
 * @param batchId - Optional batch id override (tests)
 * @returns Case report rows in append order; empty when the file is missing
 */
export function listCaseReports(directory?: string, batchId?: string): CaseReport[] {
  const id = batchId?.trim() || currentBatchId();
  if (!id) return [];
  const path = caseReportsPath(directory, id);
  if (!existsSync(path)) return [];
  const text = readFileSync(path, "utf8");
  if (!text.trim()) return [];
  const rows: CaseReport[] = [];
  for (const line of text.split("\n")) {
    const trimmed = line.trim();
    if (!trimmed) continue;
    const parsed = JSON.parse(trimmed) as { batchId?: string; case?: CaseReport } | CaseReport;
    // Reject rows that do not belong to this batch (defense in depth).
    if ("case" in parsed && parsed.case) {
      if (parsed.batchId && parsed.batchId !== id) {
        throw new Error(
          `Case report batch mismatch: file batch=${id}, row batch=${parsed.batchId}`,
        );
      }
      rows.push(parsed.case);
      continue;
    }
    // Legacy plain CaseReport lines (unit tests / older fixtures).
    rows.push(parsed as CaseReport);
  }
  return rows;
}
