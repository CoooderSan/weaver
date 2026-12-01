import type { RunStatus } from '../api/contracts';
import { useI18n } from '../i18n';

type Status = RunStatus | 'healthy' | 'degraded' | 'offline' | 'unknown' | 'online' | 'stale';

export function StatusBadge({ status }: { readonly status: Status }): JSX.Element {
  const { t } = useI18n();
  return (
    <span className={`status status--${status}`}>
      <span aria-hidden="true" className="status__dot" />
      {t(status)}
    </span>
  );
}

export function isTerminal(status: RunStatus): boolean {
  return status === 'succeeded' || status === 'failed' || status === 'cancelled';
}
