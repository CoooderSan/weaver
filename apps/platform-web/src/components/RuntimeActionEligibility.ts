import { useMemo } from 'react';
import type { Runtime } from '../api/contracts';
import { runtimeHealthState, runtimeRefreshIntervalMs, useRuntimeObservation } from './RuntimeHealth';

export const runtimeActionQueryOptions = { refetchInterval: runtimeRefreshIntervalMs, staleTime: 0 } as const;

interface RuntimeQueryObservation {
  readonly data: { readonly items: readonly Runtime[] } | undefined;
  readonly isError: boolean;
  readonly isPaused: boolean;
}

/** Runtime history stays visible elsewhere; mutating actions require a current, healthy observation. */
export function useActionableRuntimes(query: RuntimeQueryObservation): readonly Runtime[] {
  const { now, online } = useRuntimeObservation();
  const observationAvailable = online && !query.isError && !query.isPaused;
  return useMemo(
    () => (query.data?.items ?? []).filter((runtime) => runtimeHealthState(runtime, now, observationAvailable) === 'online'),
    [now, observationAvailable, query.data?.items],
  );
}
