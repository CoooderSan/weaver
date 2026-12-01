import { useI18n } from '../i18n';
import { onlineManager } from '@tanstack/react-query';
import { useSyncExternalStore } from 'react';

const subscribe = (notify: () => void): (() => void) => onlineManager.subscribe(notify);
const snapshot = (): boolean => onlineManager.isOnline();

export function useNetworkOnline(): boolean {
  return useSyncExternalStore(subscribe, snapshot, snapshot);
}

export function NetworkStatus(): JSX.Element | null {
  const { t } = useI18n();
  const online = useNetworkOnline();
  return online ? null : <p className="state-card state-card--error" role="status">{t("Offline — updates are paused. Displayed data may be stale; reconnect to refresh.")}</p>;
}
