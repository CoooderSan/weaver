import type { ReactNode } from 'react';

export function PageHeader({
  title,
  description,
  meta,
  actions,
}: {
  readonly title: string;
  readonly description: string;
  readonly meta?: ReactNode;
  readonly actions?: ReactNode;
}): JSX.Element {
  return (
    <header className="page-header">
      <div>
        {meta ? <div className="page-header__meta">{meta}</div> : null}
        <h1>{title}</h1>
        <p>{description}</p>
      </div>
      {actions ? <div className="page-header__actions">{actions}</div> : null}
    </header>
  );
}
