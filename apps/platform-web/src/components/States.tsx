import { localizeError, useI18n } from '../i18n';
import type { ReactNode } from 'react';

export function LoadingState({ label }: { readonly label?: string }): JSX.Element {
  const { t } = useI18n();
  return (
    <div aria-live="polite" className="state-card state-card--loading" role="status">
      <span aria-hidden="true" className="spinner" />
      <div><strong>{label ?? t('Loading data')}</strong><span>{t("Syncing with Weaver Platform API…")}</span></div>
    </div>
  );
}

export function ErrorState({ error, retry }: { readonly error: unknown; readonly retry?: () => void }): JSX.Element {
  const { t, locale } = useI18n();
  const message = error instanceof Error ? error.message : 'The request could not be completed.';
  const localized = localizeError(locale, message);
  return (
    <div className="state-card state-card--error" role="alert">
      <div><strong>{t("Unable to load this view")}</strong><span>{localized ?? t('The request could not be completed.')}</span>{localized === undefined ? <details><summary>{t('Technical details')}</summary><span>{message}</span></details> : null}</div>
      {retry ? <button className="button button--secondary" onClick={retry} type="button">{t("Try again")}</button> : null}
    </div>
  );
}

export function EmptyState({
  eyebrow,
  title,
  description,
  action,
}: {
  readonly eyebrow: string;
  readonly title: string;
  readonly description: string;
  readonly action?: ReactNode;
}): JSX.Element {
  return (
    <div className="empty-state">
      <span className="empty-state__mark" aria-hidden="true">W</span>
      <span className="eyebrow">{eyebrow}</span>
      <h2>{title}</h2>
      <p>{description}</p>
      {action}
    </div>
  );
}
