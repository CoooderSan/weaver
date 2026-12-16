import { useI18n } from '../i18n';
import { useQueries, useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { platformClient } from '../api/client';
import { queryKeys } from '../api/query-keys';
import { PageHeader } from '../components/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '../components/States';
import { RuntimeHealth, runtimeHealthState, runtimeRefreshIntervalMs, useRuntimeObservation } from '../components/RuntimeHealth';
import { CreateVersionDialog } from './ResourcePages';
import { NewRunDialog } from './RunsPage';
import { AdmissionPanel, useDeploymentAdmission } from '../components/DeploymentAdmission';
import { DeploymentApiUsage } from '../components/DeploymentApiUsage';
import { BoundCallKeys } from '../components/BoundCallKeys';

export function AgentDetailPage(): JSX.Element {
  const { t, formatDate } = useI18n();
  const { agentId = '' } = useParams();
  const [publishing, setPublishing] = useState(false);
  const agent = useQuery({ queryKey: queryKeys.agent(agentId), queryFn: () => platformClient.getAgent(agentId) });
  const versions = useQuery({ queryKey: queryKeys.agentVersions(agentId), queryFn: () => platformClient.listAgentVersions(agentId) });
  if (agent.isPending) return <LoadingState label={t("Loading Agent")} />;
  if (agent.isError) return <ErrorState error={agent.error} retry={() => void agent.refetch()} />;
  return <section><PageHeader title={agent.data.name} description={agent.data.description ?? t("Reusable Agent identity")} meta={<Link to="/agents">{t("← Agents")}</Link>} actions={<button className="button button--primary" onClick={() => setPublishing(true)}>{t("Publish version")}</button>} />
    <div className="surface info-panel"><h2>{t("Agent identity")}</h2><p>{t("Owner:")} {agent.data.owner}</p><p className="mono">{agentId}</p><p>{t("Created")} {formatDate(agent.data.createdAt)}</p></div>
    <section className="surface resource-detail-section"><div className="surface__bar"><strong>{t("Immutable versions")}</strong><span>{t("Explicit Runtime artifact support required")}</span></div>
      {versions.isPending ? <LoadingState label={t("Loading versions")} /> : null}{versions.isError ? <ErrorState error={versions.error} retry={() => void versions.refetch()} /> : null}
      {versions.data?.items.length === 0 ? <EmptyState eyebrow={t("No versions")} title={t("Publish an immutable version")} description={t('Choose an installed Agent or author prompt, approved tools and schemas.')} /> : null}
      {versions.data?.items.map((version) => <article className="version-detail" key={version.id}><div className="lineage"><strong>{agent.data.name} / {version.version}</strong><Link className="button button--secondary" to={`/deployments?new=1&versionId=${version.id}`}>{t("Deploy version")}</Link></div><details><summary>{t("Technical details")}</summary><p className="mono">{version.artifactUri}</p><p className="mono">{version.digest}</p><pre className="json-block">{JSON.stringify(version.manifest, null, 2)}</pre></details></article>)}
    </section><RelatedDeployments agentId={agentId} />
    {publishing ? <CreateVersionDialog agents={[agent.data]} initialAgentId={agentId} onClose={() => setPublishing(false)} /> : null}
  </section>;
}

export function DeploymentDetailPage(): JSX.Element {
  const { t } = useI18n();
  const { deploymentId = '' } = useParams();
  const [running, setRunning] = useState(false);
  const query = useQuery({ queryKey: queryKeys.deployment(deploymentId), queryFn: () => platformClient.getDeployment(deploymentId) });
  const admission = useDeploymentAdmission(query.data);
  if (query.isPending) return <LoadingState label={t("Loading Deployment")} />;
  if (query.isError) return <ErrorState error={query.error} retry={() => void query.refetch()} />;
  const deployment = query.data;
  return <section><PageHeader title={deployment.name} description={t("The active immutable binding used for new executions.")} meta={<Link to="/deployments">{t("← Deployments")}</Link>} actions={<><Link className="button button--secondary" to={`/runs?deploymentId=${deploymentId}`}>{t("View runs")}</Link><button className="button button--primary" disabled={!admission.ready || query.isError || query.isPaused} onClick={() => setRunning(true)}>{t("New run")}</button></>} />
    <AdmissionPanel state={admission} />
    <div className="lineage"><Link to={`/agents/${deployment.agentId}`}>{deployment.agentName} / {deployment.version}</Link><span>→</span><Link to={`/runtimes/${deployment.runtimeId}`}>{deployment.runtimeName}</Link></div>
    <section className="surface info-panel"><h2>{t("Active revision")} {deployment.revision}</h2><dl><dt>{t("Deployment ID")}</dt><dd className="mono">{deployment.id}</dd><dt>{t("Revision ID")}</dt><dd className="mono">{deployment.activeRevisionId}</dd><dt>{t("Agent Version ID")}</dt><dd className="mono">{deployment.agentVersionId}</dd></dl><h2>{t("Safe configuration")}</h2><pre className="json-block">{JSON.stringify(deployment.configuration, null, 2)}</pre><p className="muted-copy">{deployment.configurationRedacted ? t("Additional configuration is hidden. Only non-sensitive supported fields are shown.") : t("Only non-sensitive supported fields are shown.")}</p></section>
    <BoundCallKeys deploymentId={deployment.id} />
    <DeploymentApiUsage key={deploymentId} deploymentId={deployment.id} />
    {running ? <NewRunDialog fixedDeploymentId={deploymentId} onClose={() => setRunning(false)} /> : null}
  </section>;
}

export function RuntimeDetailPage(): JSX.Element {
  const { t } = useI18n();
  const { now, online } = useRuntimeObservation();
  const { runtimeId = '' } = useParams();
  const query = useQuery({ queryKey: queryKeys.runtime(runtimeId), queryFn: () => platformClient.getRuntime(runtimeId), refetchInterval: runtimeRefreshIntervalMs });
  if (query.isPending) return <LoadingState label={t("Loading Runtime")} />;
  if (query.isError) return <ErrorState error={query.error} retry={() => void query.refetch()} />;
  const runtime = query.data;
  return <section><PageHeader title={runtime.name} description={t("Execution capacity and declared capabilities.")} meta={<Link to="/runtimes">{t("← Runtimes")}</Link>} actions={<Link className="button button--secondary" to={`/runs?runtimeId=${runtimeId}`}>{t("View runs")}</Link>} />
    <section className="surface info-panel"><h2>{t("Runtime availability")}</h2><RuntimeHealth runtime={runtime} state={runtimeHealthState(runtime, now, online && !query.isPaused)} /><p className="muted-copy">{t('Heartbeat observations expire after 30 seconds. Online is not an execution guarantee.')}</p>{!online || query.isPaused ? <p role="status" className="muted-copy">{t('Runtime updates unavailable. Cached observations are not live.')}</p> : null}<dl><dt>{t("Last reported state")}</dt><dd>{t(runtime.health)}</dd><dt>{t("Endpoint")}</dt><dd>{runtime.endpoint}</dd><dt>{t("Adapter")}</dt><dd>{runtime.adapterVersion}</dd><dt>{t("Runtime ID")}</dt><dd className="mono">{runtime.id}</dd><dt>{t("Capabilities")}</dt><dd>{runtime.capabilities.join(', ') || t("None declared")}</dd></dl><h2>{t("Runtime tools")}</h2><p>{runtime.studio.enabled ? t("Studio is enabled by Runtime metadata. Open its authorized root from a Run with a Session.") : t("Studio is disabled for this Runtime.")}</p><p className="muted-copy">{t('Create and publish Agents in Weaver. Provider-specific tools remain optional diagnostics; exact Session deep links are planned.')}</p></section><RelatedDeployments runtimeId={runtimeId} />
  </section>;
}

function RelatedDeployments({ agentId, runtimeId }: { readonly agentId?: string; readonly runtimeId?: string }): JSX.Element {
  const { t } = useI18n();
  const list = useQuery({ queryKey: queryKeys.deployments, queryFn: () => platformClient.listDeployments() });
  const details = useQueries({ queries: (list.data?.items ?? []).map((item) => ({ queryKey: queryKeys.deployment(item.id), queryFn: () => platformClient.getDeployment(item.id) })) });
  const related = details.flatMap((query) => query.data && (!agentId || query.data.agentId === agentId) && (!runtimeId || query.data.runtimeId === runtimeId) ? [query.data] : []);
  const loading = list.isPending || details.some((query) => query.isPending);
  return <section className="surface resource-detail-section"><div className="surface__bar"><strong>{t("Related deployments")}</strong></div>{loading ? <LoadingState label={t("Loading related deployments")} /> : null}{list.isError ? <ErrorState error={list.error} retry={() => void list.refetch()} /> : null}{details.filter((query) => query.isError).map((query, index) => <ErrorState key={index} error={query.error} retry={() => void query.refetch()} />)}{!loading && !list.isError && details.every((query) => !query.isError) && related.length === 0 ? <p className="info-panel">{t("No related Deployments yet.")}</p> : null}{related.map((item) => <Link className="resource-row" key={item.id} to={`/deployments/${item.id}`}><span><strong>{item.name}</strong><small>{item.agentName} / {item.version}</small></span><span>{item.runtimeName} →</span></Link>)}</section>;
}
