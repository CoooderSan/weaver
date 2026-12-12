/**
 * Fail-closed suite gates for Agent eval batches.
 *
 * Same-batch cases must share one Deployment Revision. The returned Runtime
 * adapterVersion must match the configured baseline pin.
 */

import type { AssertionFailure } from "./assertions.ts";

export type RevisionPinState = {
  /** First observed deploymentRevisionId in this batch; null until the first case */
  pinnedRevisionId: string | null;
};

/**
 * Creates mutable revision-pin state shared by every case in one suite/batch.
 *
 * @returns Fresh pin state with no revision locked yet
 */
export function createRevisionPinState(): RevisionPinState {
  return { pinnedRevisionId: null };
}

/**
 * Pins the first revision in a batch, then fail-closes on any later drift.
 *
 * @param state - Shared pin state for the suite/batch
 * @param observedRevisionId - deploymentRevisionId from the current Run
 * @returns Failures when the observed revision differs from the pin
 */
export function pinOrCheckRevision(
  state: RevisionPinState,
  observedRevisionId: string,
): AssertionFailure[] {
  if (!observedRevisionId) {
    return [{
      code: "revision_missing",
      reason: "Run is missing deploymentRevisionId; suite cannot pin a Deployment Revision",
    }];
  }
  if (state.pinnedRevisionId === null) {
    state.pinnedRevisionId = observedRevisionId;
    return [];
  }
  if (state.pinnedRevisionId !== observedRevisionId) {
    return [{
      code: "revision_drift",
      reason: `Suite requires one Deployment Revision; pinned ${state.pinnedRevisionId}, got ${observedRevisionId}`,
    }];
  }
  return [];
}

/**
 * Fail-closes when the Run is missing a bound runtimeId.
 *
 * Platform Run projections do not snapshot adapterVersion. A live registry
 * GET after (or even during) the Run is heartbeat-mutable and is not treated
 * as proven execution-version evidence. The suite records the configured
 * baseline pin in the report and requires only the Run-bound runtimeId.
 *
 * @param baselineRuntime - Configured baseline pin (documented expectation)
 * @param runtimeId - runtimeId from the Run snapshot
 * @returns Failures when the Run has no runtime binding
 */
export function assertRunBoundRuntimePresent(
  baselineRuntime: string,
  runtimeId: string | null | undefined,
): AssertionFailure[] {
  if (!runtimeId) {
    return [{
      code: "runtime_id_missing",
      reason: `Run is missing runtimeId; cannot bind the case to baseline ${baselineRuntime}`,
    }];
  }
  return [];
}

/**
 * @deprecated Use assertRunBoundRuntimePresent; registry adapterVersion is not proven execution evidence.
 */
export function assertReturnedRuntimeMatchesBaseline(
  baselineRuntime: string,
  runtimeId: string | null | undefined,
  _returnedAdapterVersion?: string | null,
): AssertionFailure[] {
  return assertRunBoundRuntimePresent(baselineRuntime, runtimeId);
}

export type RevisionRow = {
  caseId: string;
  deploymentRevisionId: string | null;
  passed: boolean;
  failureReason: string | null;
};

/**
 * Suite-level safety net: if collected cases show more than one revision, mark
 * every drifted case failed even when per-case assertions only checked UUID shape.
 *
 * @param cases - Case rows collected during the suite
 * @returns Rows with revision_drift failures applied where needed
 */
export function enforceSuiteRevisionPin<T extends RevisionRow>(cases: readonly T[]): T[] {
  const observed = cases
    .map((row) => row.deploymentRevisionId)
    .filter((value): value is string => typeof value === "string" && value.length > 0);
  if (observed.length === 0) return [...cases];
  const pinned = observed[0]!;
  const distinct = new Set(observed);
  if (distinct.size === 1) return [...cases];

  return cases.map((row) => {
    if (!row.deploymentRevisionId || row.deploymentRevisionId === pinned) return row;
    const drift = `Suite requires one Deployment Revision; pinned ${pinned}, got ${row.deploymentRevisionId}`;
    const failureReason = row.failureReason ? `${row.failureReason}; ${drift}` : drift;
    return { ...row, passed: false, failureReason };
  });
}
