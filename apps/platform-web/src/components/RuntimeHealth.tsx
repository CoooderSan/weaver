import { useEffect, useState } from 'react';
import type { Runtime } from '../api/contracts';
import { useI18n } from '../i18n';
import { useNetworkOnline } from './NetworkStatus';
import { StatusBadge } from './StatusBadge';

// The resident adapter reports every 10 seconds. This observation window is
// not a guarantee that the next request will execute successfully.
export const runtimeHeartbeatFreshnessMs = 30_000;
export const runtimeRefreshIntervalMs = 2_000;
export type RuntimeHealthState = 'online' | 'degraded' | 'offline' | 'unknown' | 'stale';

export function runtimeHealthState(runtime: Pick<Runtime, 'health' | 'lastHeartbeatAt'>, now: number, observationAvailable = true): RuntimeHealthState {
  const heartbeat = runtime.lastHeartbeatAt ? Date.parse(runtime.lastHeartbeatAt) : NaN;
  if (!Number.isFinite(heartbeat) || heartbeat > now) return 'unknown';
  if (!observationAvailable || now - heartbeat > runtimeHeartbeatFreshnessMs) return 'stale';
  return runtime.health === 'healthy' ? 'online' : runtime.health;
}

/** Advance cached observations even when reads fail or return identical data. */
export function useRuntimeObservation(): { readonly now: number; readonly online: boolean } {
  const [now, setNow] = useState(Date.now);
  const online = useNetworkOnline();
  useEffect(() => {
    const tick = (): void => { if (document.visibilityState !== 'hidden') setNow(Date.now()); };
    const timer = window.setInterval(tick, runtimeRefreshIntervalMs);
    document.addEventListener('visibilitychange', tick);
    return () => { window.clearInterval(timer); document.removeEventListener('visibilitychange', tick); };
  }, []);
  return { now, online };
}

export function RuntimeHealth({ runtime, state }: { readonly runtime: Runtime; readonly state: RuntimeHealthState }): JSX.Element {
  const { t, formatDate } = useI18n();
  return <span><StatusBadge status={state} /><small>{runtime.lastHeartbeatAt ? t('Last heartbeat: {date}', { date: formatDate(runtime.lastHeartbeatAt) }) : t('No heartbeat received')}</small></span>;
}
