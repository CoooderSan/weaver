import type { RunStatus } from '../api/contracts';
import { useI18n } from '../i18n';
import type { MessageKey } from '../i18n/catalog';

export type KeyCallOutcome = 'succeeded' | 'failed' | 'denied' | 'pending';

export function keyCallOutcomeMessage(outcome: KeyCallOutcome, runStatus: RunStatus): MessageKey {
  if (outcome === 'denied') return 'No access';
  if (outcome === 'succeeded') return 'succeeded';
  if (outcome === 'failed') return 'failed';
  return runStatus;
}

export function KeyCallStatus({ outcome, runStatus }: {
  readonly outcome: KeyCallOutcome;
  readonly runStatus: RunStatus;
}): JSX.Element {
  const { t } = useI18n();
  const tone = outcome === 'pending' ? runStatus : outcome;

  return (
    <span className={`status status--${tone} key-call-status`}>
      <span aria-hidden="true" className="status__dot" />
      {t(keyCallOutcomeMessage(outcome, runStatus))}
    </span>
  );
}
