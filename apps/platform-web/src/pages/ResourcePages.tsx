import { localizeError, useI18n } from '../i18n';
import { useMutation, useQueries, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useMemo, useState, type FormEvent, type ReactNode } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import { platformClient } from '../api/client';
import { queryKeys } from '../api/query-keys';
import type { AgentDefinition, AgentVersion, Runtime } from '../api/contracts';
import { Icon } from '../components/Icons';
import { PageHeader } from '../components/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '../components/States';
import { RuntimeHealth, runtimeHealthState, runtimeRefreshIntervalMs, useRuntimeObservation } from '../components/RuntimeHealth';
import { Dialog } from '../components/Dialog';
import { ManagedPublicationDialog } from './ManagedPublicationDialog';
import { ManagedDeploymentDialog } from './ManagedDeploymentDialog';


export function AgentsPage(): JSX.Element {
  const { t } = useI18n();
  const [agentDialogOpen, setAgentDialogOpen] = useState(false);
  const [versionDialogOpen, setVersionDialogOpen] = useState(false);
  const [selectedAgentId, setSelectedAgentId] = useState('');
  const agentsQuery = useQuery({ queryKey: queryKeys.agents, queryFn: () => platformClient.listAgents() });
  const agents = agentsQuery.data?.items ?? [];

  useEffect(() => {
    if (selectedAgentId === '' && agents[0] !== undefined) setSelectedAgentId(agents[0].id);
  }, [agents, selectedAgentId]);

  const versionsQuery = useQuery({
    enabled: selectedAgentId !== '',
    queryKey: queryKeys.agentVersions(selectedAgentId),
    queryFn: () => platformClient.listAgentVersions(selectedAgentId),
  });
  const versions = versionsQuery.data?.items ?? [];

  return (
    <section>
      <PageHeader
        actions={(
          <>
            <button className="button button--secondary" disabled={agents.length === 0} onClick={() => setVersionDialogOpen(true)} type="button"><Icon name="plus" /> {t("Publish version")}</button>
            <button className="button button--primary" onClick={() => setAgentDialogOpen(true)} type="button"><Icon name="plus" /> {t("Register agent")}</button>
          </>
        )}
        description={t('Register an Agent identity, then publish an installed or declarative Agent version.')}
        title={t("Agents & Versions")}
      />
      <div className="metric-grid">
        <Metric label={t("Registered agents")} value={String(agents.length)} detail={t("Reusable Agent identities")} />
        <Metric label={t("Selected versions")} value={selectedAgentId === '' ? '—' : String(versions.length)} detail={t("Immutable, digest-addressed")} />
        <Metric label={t("Version policy")} value={t('Immutable')} detail={t("Registration does not verify execution support")} />
      </div>
      {agentsQuery.isPending ? <LoadingState label={t("Loading agents")} /> : null}
      {agentsQuery.isError ? <ErrorState error={agentsQuery.error} retry={() => void agentsQuery.refetch()} /> : null}
      {!agentsQuery.isPending && !agentsQuery.isError && agents.length === 0 ? (
        <div className="surface"><EmptyState action={<button className="button button--secondary" onClick={() => setAgentDialogOpen(true)} type="button">{t("Register your first agent")}</button>} description={t("Agent identities are reusable across immutable versions and deployments.")} eyebrow={t("No agents")} title={t("Create the Agent catalog")} /></div>
      ) : null}
      {agents.length > 0 ? (
        <div className="resource-layout">
          <div className="surface surface--table">
            <div className="surface__bar"><strong>{t("Agent catalog")}</strong><span>{agents.length} {t("registered")}</span></div>
            {agents.map((agent) => (
              <button className={`resource-row${agent.id === selectedAgentId ? ' resource-row--selected' : ''}`} key={agent.id} onClick={() => setSelectedAgentId(agent.id)} type="button">
                <span><strong>{agent.name}</strong><small>{agent.description ?? t("No description")}</small></span>
                <span><small>{t("Owner")}</small>{agent.owner}</span>
              </button>
            ))}
          </div>
          <div className="surface surface--table">
            <div className="surface__bar"><strong>{t("Immutable versions")}</strong><Link to={`/agents/${selectedAgentId}`}>{t("Agent details →")}</Link></div>
            {versionsQuery.isPending ? <LoadingState label={t("Loading versions")} /> : null}
            {versionsQuery.isError ? <ErrorState error={versionsQuery.error} retry={() => void versionsQuery.refetch()} /> : null}
            {!versionsQuery.isPending && !versionsQuery.isError && versions.length === 0 ? (
              <EmptyState action={<button className="button button--secondary" onClick={() => setVersionDialogOpen(true)} type="button">{t("Publish first version")}</button>} description={t('Choose an installed Agent or author prompt, approved tools and schemas.')} eyebrow={t("No versions")} title={t("Publish an immutable version")} />
            ) : versions.map((version) => (
              <div className="resource-row" key={version.id}><span><strong>{version.version}</strong><details><summary>{t('Technical details')}</summary><small className="mono">{version.digest}</small><small>{version.artifactUri}</small></details></span><Link className="button button--secondary" to={`/deployments?versionId=${version.id}&new=1`}>{t("Deploy version")}</Link></div>
            ))}
          </div>
        </div>
      ) : null}
      {agentDialogOpen ? <CreateAgentDialog onCreated={setSelectedAgentId} onClose={() => setAgentDialogOpen(false)} /> : null}
      {versionDialogOpen ? <CreateVersionDialog agents={agents} initialAgentId={selectedAgentId} onClose={() => setVersionDialogOpen(false)} /> : null}
    </section>
  );
}

export function DeploymentsPage(): JSX.Element {
  const { t } = useI18n();
  const [params, setParams] = useSearchParams();
  const [dialogOpen, setDialogOpen] = useState(params.get('new') === '1');
  const deploymentsQuery = useQuery({ queryKey: queryKeys.deployments, queryFn: () => platformClient.listDeployments() });
  const agentsQuery = useQuery({ queryKey: queryKeys.agents, queryFn: () => platformClient.listAgents() });
  const runtimesQuery = useQuery({ queryKey: queryKeys.runtimes, queryFn: () => platformClient.listRuntimes() });
  const versionQueries = useQueries({ queries: (agentsQuery.data?.items ?? []).map((agent) => ({ queryKey: queryKeys.agentVersions(agent.id), queryFn: () => platformClient.listAgentVersions(agent.id) })) });
  const versions = useMemo(() => versionQueries.flatMap((query) => query.data?.items ?? []), [versionQueries]);
  const deployments = deploymentsQuery.data?.items ?? [];
  const runtimes = runtimesQuery.data?.items ?? [];
  const prerequisitesReady = versions.length > 0 && runtimes.length > 0;

  return (
    <section>
      <PageHeader actions={<button className="button button--primary" disabled={!prerequisitesReady} onClick={() => setDialogOpen(true)} type="button"><Icon name="plus" /> {t("New deployment")}</button>} description={t("Bind an immutable Agent Version to a compatible Runtime and controlled configuration.")} title={t("Deployments")} />
      {deploymentsQuery.isPending ? <LoadingState label={t("Loading deployments")} /> : null}
      {deploymentsQuery.isError ? <ErrorState error={deploymentsQuery.error} retry={() => void deploymentsQuery.refetch()} /> : null}
      {!deploymentsQuery.isPending && !deploymentsQuery.isError ? (
        <div className="surface surface--table">
          <div className="surface__bar"><strong>{t("Active deployments")}</strong><span>{t("Version + Runtime + configuration")}</span></div>
          {deployments.length === 0 ? (
            <EmptyState action={prerequisitesReady ? <button className="button button--secondary" onClick={() => setDialogOpen(true)} type="button">{t("Create deployment")}</button> : <Link className="button button--secondary" to="/runtimes">{t("Review prerequisites")}</Link>} description={prerequisitesReady ? t("Deployments become executable entry points for new Runs.") : t("Publish an Agent Version and register a Runtime before creating a Deployment.")} eyebrow={t("No deployments")} title={t("Connect a version to a Runtime")} />
          ) : deployments.map((deployment) => (
            <Link className="resource-row" key={deployment.id} to={`/deployments/${deployment.id}`}><span><strong>{deployment.name}</strong><small className="mono">{deployment.id}</small></span><span>{t("View binding & run →")}</span></Link>
          ))}
        </div>
      ) : null}
      {!prerequisitesReady ? <p className="selection-context">{versions.length === 0 ? <Link to="/agents">{t("Publish an Agent Version")}</Link> : null}{versions.length === 0 && runtimes.length === 0 ? ` ${t('and')} ` : null}{runtimes.length === 0 ? <Link to="/runtimes">{t("register a Runtime")}</Link> : null} {t("to create a Deployment.")}</p> : null}
      {agentsQuery.isError ? <ErrorState error={agentsQuery.error} retry={() => void agentsQuery.refetch()} /> : null}
      {runtimesQuery.isError ? <ErrorState error={runtimesQuery.error} retry={() => void runtimesQuery.refetch()} /> : null}
      {versionQueries.filter((query) => query.isError).map((query, index) => <ErrorState key={index} error={query.error} retry={() => void query.refetch()} />)}
      {dialogOpen && prerequisitesReady ? <CreateDeploymentDialog initialVersionId={params.get('versionId') ?? ''} agents={agentsQuery.data?.items ?? []} onClose={() => { setDialogOpen(false); const next = new URLSearchParams(params); next.delete('new'); setParams(next, { replace: true }); }} runtimes={runtimes} versions={versions} /> : null}
    </section>
  );
}

export function RuntimesPage(): JSX.Element {
  const { t } = useI18n();
  const { now, online } = useRuntimeObservation();
  const [dialogOpen, setDialogOpen] = useState(false);
  const runtimesQuery = useQuery({ queryKey: queryKeys.runtimes, queryFn: () => platformClient.listRuntimes(), refetchInterval: runtimeRefreshIntervalMs });
  const runtimes = runtimesQuery.data?.items ?? [];
  const observationAvailable = online && !runtimesQuery.isError && !runtimesQuery.isPaused;
  const states = runtimes.map((runtime) => runtimeHealthState(runtime, now, observationAvailable));

  return (
    <section>
      <PageHeader actions={<button className="button button--primary" onClick={() => setDialogOpen(true)} type="button"><Icon name="plus" /> {t("Register runtime")}</button>} description={t("Observe execution capacity, adapter compatibility, capabilities, and runtime policy.")} title={t("Runtimes")} />
      <div className="metric-grid">
        <Metric label={t("Online runtimes")} value={String(states.filter((state) => state === 'online').length)} detail={t("Healthy heartbeat within 30 seconds")} />
        <Metric label={t("Needs attention")} value={String(states.filter((state) => state !== 'online').length)} detail={t("Degraded, offline, stale or unknown")} />
        <Metric label={t("Registered")} value={String(runtimes.length)} detail={t("Execution capacity")} positive />
      </div>
      <p className="muted-copy">{t('Heartbeat observations expire after 30 seconds. Online is not an execution guarantee.')}</p>
      {!observationAvailable ? <p role="status" className="muted-copy">{t('Runtime updates unavailable. Cached observations are not live.')}</p> : null}
      {runtimesQuery.isPending ? <LoadingState label={t("Loading runtimes")} /> : null}
      {runtimesQuery.isError ? <ErrorState error={runtimesQuery.error} retry={() => void runtimesQuery.refetch()} /> : null}
      {!runtimesQuery.isPending && !runtimesQuery.isError ? (
        <div className="surface surface--table">
          <div className="surface__bar"><strong>{t("Runtime registry")}</strong><span>{t("Health, adapter version, capabilities")}</span></div>
          {runtimes.length === 0 ? <EmptyState action={<button className="button button--secondary" onClick={() => setDialogOpen(true)} type="button">{t("Register your first runtime")}</button>} description={t("Register the Runtime Adapter endpoint and its declared capabilities.")} eyebrow={t("No runtimes")} title={t("Connect Runtime execution capacity")} /> : runtimes.map((runtime) => (
            <Link className="resource-row" key={runtime.id} to={`/runtimes/${runtime.id}`}><span><strong>{runtime.name}</strong><small>{runtime.endpoint}</small><small>{runtime.adapterVersion}</small></span><RuntimeHealth runtime={runtime} state={runtimeHealthState(runtime, now, observationAvailable)} /></Link>
          ))}
        </div>
      ) : null}
      {dialogOpen ? <CreateRuntimeDialog onClose={() => setDialogOpen(false)} /> : null}
    </section>
  );
}

function CreateAgentDialog({ onClose, onCreated }: { readonly onClose: () => void; readonly onCreated: (id: string) => void }): JSX.Element {
  const { t } = useI18n();
  const queryClient = useQueryClient();
  const [name, setName] = useState('');
  const [owner, setOwner] = useState('');
  const [description, setDescription] = useState('');
  const [validationError, setValidationError] = useState<string | null>(null);
  const mutation = useMutation({ mutationFn: () => platformClient.createAgent({ name: name.trim(), owner: owner.trim(), ...(description.trim() === '' ? {} : { description: description.trim() }) }), onSuccess: async (agent) => { onCreated(agent.id); await queryClient.invalidateQueries({ queryKey: queryKeys.agents }); onClose(); } });
  return <ResourceDialog onClose={onClose} title={t("Register agent")} eyebrow={t("Agent identity")}><form onSubmit={(event) => requiredSubmit(event, [['Name', name], ['Owner', owner]], setValidationError, () => mutation.mutate())}><TextField autoFocus label={t("Name")} onChange={setName} value={name} /><TextField label={t("Owner")} onChange={setOwner} value={owner} /><TextField label={t("Description")} onChange={setDescription} required={false} value={description} /><DialogFeedback error={validationError} mutationError={mutation.error} /><DialogActions onClose={onClose} pending={mutation.isPending} submitLabel={t("Register agent")} /></form></ResourceDialog>;
}

export function CreateVersionDialog({ agents, initialAgentId, onClose }: { readonly agents: readonly AgentDefinition[]; readonly initialAgentId: string; readonly onClose: () => void }): JSX.Element {
  return <ManagedPublicationDialog agents={agents} initialAgentId={initialAgentId} onClose={onClose} />;
}

function CreateRuntimeDialog({ onClose }: { readonly onClose: () => void }): JSX.Element {
  const { t } = useI18n();
  const queryClient = useQueryClient();
  const [name, setName] = useState('');
  const [adapterVersion, setAdapterVersion] = useState('0.1.0');
  const [endpoint, setEndpoint] = useState('');
  const [capabilities, setCapabilities] = useState('runs.submit, runs.cancel');
  const [validationError, setValidationError] = useState<string | null>(null);
  const mutation = useMutation({ mutationFn: () => platformClient.registerRuntime({ name: name.trim(), adapterVersion: adapterVersion.trim(), endpoint: endpoint.trim(), capabilities: [...new Set(capabilities.split(',').map((value) => value.trim()).filter(Boolean))], studio: { enabled: false, sessionDeepLink: 'none' } }), onSuccess: async () => { await queryClient.invalidateQueries({ queryKey: queryKeys.runtimes }); onClose(); } });
  function submit(event: FormEvent<HTMLFormElement>): void {
    event.preventDefault();
    const missing = [['Name', name], ['Adapter version', adapterVersion], ['Endpoint', endpoint], ['Capabilities', capabilities]].find(([, value]) => (value ?? '').trim() === '');
    if (missing !== undefined) { setValidationError(`${missing[0]} is required.`); return; }
    try { new URL(endpoint.trim()); } catch { setValidationError('Endpoint must be a valid absolute URL.'); return; }
    setValidationError(null); mutation.mutate();
  }
  return <ResourceDialog onClose={onClose} title={t("Register runtime")} eyebrow={t("Runtime capacity")}><form onSubmit={submit}><TextField autoFocus label={t("Name")} onChange={setName} value={name} /><TextField label={t("Adapter version")} onChange={setAdapterVersion} value={adapterVersion} /><TextField label={t("Endpoint")} onChange={setEndpoint} placeholder="https://runtime.example/adapter" value={endpoint} /><TextField label={t("Capabilities")} onChange={setCapabilities} value={capabilities} /><DialogFeedback error={validationError} mutationError={mutation.error} /><DialogActions onClose={onClose} pending={mutation.isPending} submitLabel={t("Register runtime")} /></form></ResourceDialog>;
}

function CreateDeploymentDialog({ onClose, runtimes, versions, agents, initialVersionId }: { readonly onClose: () => void; readonly runtimes: readonly Runtime[]; readonly versions: readonly AgentVersion[]; readonly agents: readonly AgentDefinition[]; readonly initialVersionId: string }): JSX.Element {
  return <ManagedDeploymentDialog onClose={onClose} runtimes={runtimes} versions={versions} agents={agents} initialVersionId={initialVersionId} />;
}

function ResourceDialog({ children, eyebrow, onClose, title }: { readonly children: ReactNode; readonly eyebrow: string; readonly onClose: () => void; readonly title: string }): JSX.Element {
  return <Dialog title={title} eyebrow={eyebrow} onClose={onClose}>{children}</Dialog>;
}

function TextField({ autoFocus = false, label, onChange, placeholder, required = true, value }: { readonly autoFocus?: boolean; readonly label: string; readonly onChange: (value: string) => void; readonly placeholder?: string; readonly required?: boolean; readonly value: string }): JSX.Element {
  const { t } = useI18n();
  return <label className="field"><span>{label}{required ? null : <em>{t('Optional')}</em>}</span><input data-initial-focus={autoFocus || undefined} onChange={(event) => onChange(event.target.value)} placeholder={placeholder} value={value} /></label>;
}

function DialogFeedback({ error, mutationError }: { readonly error: string | null; readonly mutationError: unknown }): JSX.Element | null {
  const { locale, t } = useI18n();
  if (error !== null) return <div className="inline-error" role="alert">{localizeError(locale, error) ?? t('The value is invalid.')}</div>;
  if (mutationError !== null) return <ErrorState error={mutationError} />;
  return null;
}

function DialogActions({ onClose, pending, submitLabel }: { readonly onClose: () => void; readonly pending: boolean; readonly submitLabel: string }): JSX.Element {
  const { t } = useI18n();
  return <div className="dialog__actions"><button className="button button--ghost" onClick={onClose} type="button">{t("Cancel")}</button><button className="button button--primary" disabled={pending} type="submit">{pending ? t("Saving…") : submitLabel}</button></div>;
}

function requiredSubmit(event: FormEvent<HTMLFormElement>, fields: readonly (readonly [string, string])[], setError: (value: string | null) => void, submit: () => void): void {
  event.preventDefault();
  const missing = fields.find(([, value]) => value.trim() === '');
  if (missing !== undefined) { setError(`${missing[0]} is required.`); return; }
  setError(null); submit();
}

export function parseObject(value: string, label: string): Record<string, unknown> {
  let parsed: unknown;
  try { parsed = JSON.parse(value) as unknown; } catch { throw new Error(`${label} must be valid JSON.`); }
  if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) throw new Error(`${label} must be a JSON object.`);
  return parsed as Record<string, unknown>;
}

function Metric({ label, value, detail, positive = false }: { readonly label: string; readonly value: string; readonly detail: string; readonly positive?: boolean }): JSX.Element {
  return <div className="metric-card"><span>{label}</span><strong className={positive ? 'positive' : ''}>{value}</strong><small>{detail}</small></div>;
}
