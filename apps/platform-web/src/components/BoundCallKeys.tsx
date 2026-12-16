import { useQuery } from '@tanstack/react-query';
import { Link } from 'react-router-dom';
import { platformClient } from '../api/client';
import { queryKeys } from '../api/query-keys';
import { useI18n } from '../i18n';
import { ErrorState, LoadingState } from './States';

/** Read-only aliases on a Deployment. This section does not generate, rotate, or unbind. */
export function BoundCallKeys({ deploymentId }: { readonly deploymentId: string }): JSX.Element {
  const { t } = useI18n();
  const query = useQuery({ queryKey: queryKeys.invokers, queryFn: () => platformClient.listInvokers() });
  const bound = (query.data?.items ?? []).filter((item) => item.deploymentIds.includes(deploymentId));
  return <section className="surface info-panel" aria-label={t('Bound call keys')}>
    <h2>{t('Bound call keys')}</h2>
    <p>{t('Read-only. Generate, regenerate, and unbind are on the call key page.')}</p>
    {query.isPending ? <LoadingState label={t('Loading call keys')} /> : null}
    {query.isError ? <ErrorState error={query.error} retry={() => void query.refetch()} /> : null}
    {!query.isPending && !query.isError && bound.length === 0 ? <p>{t('No call keys are bound to this Deployment.')}</p> : null}
    {bound.map((item) => <Link className="resource-row" key={item.id} to={`/invokers/${item.id}`}><span><strong>{item.subject}</strong></span><span>→</span></Link>)}
  </section>;
}
