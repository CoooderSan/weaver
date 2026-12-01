import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import type { AgentVersion, DeploymentDetail } from '../api/contracts';
import { platformClient } from '../api/client';
import { queryKeys } from '../api/query-keys';
import { useI18n } from '../i18n';
import { useNetworkOnline } from './NetworkStatus';
import { ErrorState } from './States';

export function isManagedVersion(version: AgentVersion): boolean {
  return /^weaver-agent-data:/i.test(version.artifactUri) || version.manifest.kind === 'agent-data';
}

/** Never infer legacy readiness from a missing/failed admission response. */
export function useDeploymentAdmission(deployment: DeploymentDetail | undefined) {
  const online = useNetworkOnline();
  const cache = useQueryClient();
  const managed = deployment ? deployment.admissionSource !== 'legacy' : undefined;
  const id = deployment?.id ?? '';
  const admission = useQuery({ queryKey: queryKeys.admission(id), queryFn: () => platformClient.getDeploymentAdmission(id), enabled: Boolean(deployment) && managed === true, refetchInterval: 2_000, staleTime: 0 });
  const observation = admission.data;
  const identityExact = observation && deployment && observation.deploymentId === deployment.id && observation.deploymentRevisionId === deployment.activeRevisionId && observation.agentVersionId === deployment.agentVersionId && observation.runtimeId === deployment.runtimeId && observation.admissionSource === deployment.admissionSource;
  const proofExact = observation?.admissionSource === 'host-receipt'
    ? observation.receipt?.requestDigest === observation.requestDigest
    : observation?.admissionSource === 'trusted-installed-preset' && observation.receipt === undefined && observation.observedAt !== undefined;
  const exact = Boolean(identityExact && proofExact);
  const ready = Boolean(online && (managed === false || (exact && observation?.status === 'ready' && !admission.isError && !admission.isPaused && !admission.isFetching)));
  const retry = useMutation({ mutationFn: () => platformClient.retryDeploymentAdmission(id), onSuccess: async () => { await cache.invalidateQueries({ queryKey: queryKeys.admission(id) }); } });
  return { ready, managed, admission, retry, online };
}

export function AdmissionPanel({ state }: { readonly state: ReturnType<typeof useDeploymentAdmission> }): JSX.Element {
  const { t } = useI18n();
  const status = state.admission.data?.status;
  return <section className="surface info-panel" aria-label={t('Deployment admission')}>
    <h2>{t('Deployment admission')}</h2>
    <p role="status">{!state.online ? t('Admission unavailable — reconnect before running.') : state.managed === false ? t('Legacy deployment — existing Runtime checks apply.') : state.ready ? t('Admission ready') : state.admission.isError ? t('Admission unavailable — runs are blocked.') : status === 'rejected' ? t('Admission rejected') : status === 'unknown' ? t('Admission unknown') : t('Admission pending')}</p>
    {state.managed !== false ? <p className="muted-copy">{t('Only the exact admitted revision can run. Retrying admission preserves this Deployment and never starts a Run.')}</p> : null}
    {state.admission.data?.reasonCode ? <p>{t(state.admission.data.reasonCode)}</p> : null}
    {state.admission.isError ? <ErrorState error={state.admission.error} retry={() => void state.admission.refetch()} /> : null}
    {state.managed && state.admission.data?.admissionSource === 'host-receipt' && !state.ready ? <button className="button button--secondary" type="button" disabled={!state.online || state.retry.isPending} onClick={() => state.retry.mutate()}>{state.retry.isPending ? t('Saving…') : t('Retry admission')}</button> : null}
    {state.retry.error ? <ErrorState error={state.retry.error} /> : null}
  </section>;
}
