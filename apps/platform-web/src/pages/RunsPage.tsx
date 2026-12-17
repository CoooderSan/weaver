import { useI18n } from '../i18n';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useState, type FormEvent } from 'react';
import { Link, useNavigate, useSearchParams } from 'react-router-dom';
import { RunListQuerySchema } from '@ecochain/weaver-runtime-adapter-contracts';
import { platformClient } from '../api/client';
import { queryKeys } from '../api/query-keys';
import type { CreateRunRequest } from '../api/contracts';
import { Dialog } from '../components/Dialog';
import { KeyCallStatus } from '../components/KeyCallStatus';
import { useNetworkOnline } from '../components/NetworkStatus';
import { PageHeader } from '../components/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '../components/States';
import { StatusBadge } from '../components/StatusBadge';
import { RunDetailBody } from './RunDetailPage';
import { AdmissionPanel, useDeploymentAdmission } from '../components/DeploymentAdmission';
import { useFrozenCommand } from '../api/frozen-command';

const filterNames = ['runId', 'status', 'agentId', 'deploymentId', 'runtimeId', 'createdAfter', 'createdBefore', 'cursor', 'limit'] as const;
const scrollPositions = new Map<string, number>();
// Keep ambiguous submissions across dialog close/reopen, without persisting input in browser storage.

export function RunsPage(): JSX.Element {
  const { t, formatDate } = useI18n();
  const online = useNetworkOnline();
  const [params, setParams] = useSearchParams();
  const selected = params.get('selected');
  const open = params.get('new') === '1';
  const raw = Object.fromEntries(filterNames.flatMap((key) => { const value = params.get(key); return value ? [[key, key === 'limit' ? Number(value) : value]] : []; }));
  const parsed = RunListQuerySchema.safeParse(raw);
  const filters = parsed.success ? parsed.data : {};
  const query = useQuery({ queryKey: queryKeys.runList(parsed.success ? filters : { invalid: params.toString() }), queryFn: () => platformClient.listRuns(filters), enabled: parsed.success, refetchInterval: 2_000 });
  const agents = useQuery({ queryKey: queryKeys.agents, queryFn: () => platformClient.listAgents() });
  const deployments = useQuery({ queryKey: queryKeys.deployments, queryFn: () => platformClient.listDeployments() });
  const runtimes = useQuery({ queryKey: queryKeys.runtimes, queryFn: () => platformClient.listRuntimes() });
  const scrollKey = JSON.stringify(filters);
  useEffect(() => { window.scrollTo?.(0, scrollPositions.get(scrollKey) ?? 0); return () => { scrollPositions.set(scrollKey, window.scrollY); }; }, [scrollKey]);
  const change = (key: string, value: string): void => { const next = new URLSearchParams(params); next.delete('cursor'); next.delete('selected'); if (value) next.set(key, value); else next.delete(key); setParams(next); };
  const closePanel = (): void => { const next = new URLSearchParams(params); next.delete('selected'); setParams(next); };
  const listParams = new URLSearchParams(params); listParams.delete('selected'); listParams.delete('new');
  const returnTo = `/runs${listParams.size ? `?${listParams}` : ''}`;
  const closeDialog = (): void => { const next = new URLSearchParams(params); next.delete('new'); setParams(next, { replace: true }); };
  return <section>
    <PageHeader title={t("Runs")} description={t("Explore server history, follow live execution, and inspect the result in context.")} actions={<button className="button button--primary" onClick={() => { const next = new URLSearchParams(params); next.set('new', '1'); setParams(next); }}>{t("+ New run")}</button>} />
    <form className="runs-filters" key={listParams.toString()} onSubmit={(event) => { event.preventDefault(); const data = new FormData(event.currentTarget); const next = new URLSearchParams(); for (const key of filterNames) { const value = String(data.get(key) ?? '').trim(); if (value) next.set(key, value); } setParams(next); }}>
      <label>{t("Run ID")}<input name="runId" placeholder={t("Exact Run UUID")} defaultValue={params.get('runId') ?? ''} /></label>
      <label>{t("Status")}<select name="status" defaultValue={params.get('status') ?? ''}><option value="">{t("All states")}</option>{(['queued', 'dispatching', 'running', 'succeeded', 'failed', 'cancelled'] as const).map((status) => <option key={status} value={status}>{t(status)}</option>)}</select></label>
      {([['agentId', t("Agent"), agents.data?.items], ['deploymentId', t("Deployment"), deployments.data?.items], ['runtimeId', t("Runtime"), runtimes.data?.items]] as const).map(([key, label, items]) => <ResourceFilterSelect key={`${key}:${params.get(key) ?? ''}`} name={key} label={label} initialValue={params.get(key) ?? ''} items={items} />)}
      <details className="date-filters" open={params.has('createdAfter') || params.has('createdBefore')}><summary>{t("Created time (UTC)")}</summary><label>{t("From, inclusive")}<input name="createdAfter" placeholder="2026-09-01T00:00:00Z" defaultValue={params.get('createdAfter') ?? ''} /></label><label>{t("Until, exclusive")}<input name="createdBefore" placeholder="2026-09-06T00:00:00Z" defaultValue={params.get('createdBefore') ?? ''} /></label></details>
      <label>{t("Page size")}<select name="limit" defaultValue={params.get('limit') ?? '25'}>{[10, 25, 50, 100].map((size) => <option key={size}>{size}</option>)}</select></label>
      <button className="button button--primary" type="submit">{t("Apply filters")}</button><button className="button button--ghost" type="button" onClick={() => setParams({})}>{t("Clear")}</button>
    </form>
    {[agents, deployments, runtimes].filter((resource) => resource.isError).map((resource, index) => <ErrorState key={index} error={resource.error} retry={() => void resource.refetch()} />)}
    {!parsed.success ? <div role="alert" className="state-card state-card--error">{t("Invalid filters. Use valid UUIDs, UTC timestamps and a page size between 1 and 100.")}</div> : null}
    <div className={`runs-workspace${selected ? ' runs-workspace--selected' : ''}`}>
      <div className="runs-list surface">
        <div className="surface__bar"><strong>{t("Execution history")}</strong><button className="button button--ghost" disabled={!parsed.success} onClick={() => { change('cursor', ''); if (!params.has('cursor')) void query.refetch(); }}>{t("Refresh latest")}</button></div>
        <p className="list-feedback" role="status">{!online || query.isPaused ? t("Offline — updates paused; displayed history may be stale.") : !parsed.success ? t("Updates paused — correct the filters.") : query.isFetching ? t("Refreshing server state…") : query.isError ? t("Refresh failed — displayed history may be stale.") : t("Live updates · newest first")}</p>
        {parsed.success && query.isPending ? <LoadingState label={t("Loading runs")} /> : null}
        {query.isError ? <ErrorState error={query.error} retry={() => void query.refetch()} /> : null}
        {query.data?.items.length === 0 ? <EmptyState eyebrow={t("No matching runs")} title={t("No runs in this view")} description={t("Adjust the filters or start a Run from a Deployment.")} action={<Link className="button button--secondary" to="/deployments">{t("View deployments")}</Link>} /> : null}
        {query.data?.items.map((run) => {
          const next = new URLSearchParams(params);
          next.set('selected', run.id);
          return <Link className={`run-list-row${run.id === selected ? ' run-list-row--selected' : ''}`} key={run.id} to={`/runs?${next}`} aria-current={run.id === selected ? 'true' : undefined}>
            <span><strong>{run.agentName} <span className="muted-copy">/ {run.version}</span></strong><small>{run.deploymentName} · {run.runtimeName}</small><small className="mono">{run.id}</small></span>
            <span>
              {run.keyCallOutcome == null ? <StatusBadge status={run.status} /> : <KeyCallStatus outcome={run.keyCallOutcome} runStatus={run.status} />}
              <time dateTime={run.createdAt}>{formatDate(run.createdAt)}</time>
            </span>
          </Link>;
        })}
        <div className="pagination"><button className="button button--secondary" disabled={!params.has('cursor')} onClick={() => change('cursor', '')}>{t("First page")}</button><span>{query.data?.items.length ?? 0} {t("shown")}</span><button className="button button--secondary" disabled={!query.data?.nextCursor} onClick={() => { const next = new URLSearchParams(params); next.delete('selected'); next.set('cursor', query.data?.nextCursor ?? ''); setParams(next); }}>{t("Next page")}</button></div>
      </div>
      {selected ? <aside className="run-side-panel" aria-label={t("Run details")}><div className="panel-toolbar"><button className="button button--secondary" onClick={closePanel}>{t("← Back to list")}</button><Link className="button button--ghost" to={`/runs/${encodeURIComponent(selected)}?returnTo=${encodeURIComponent(returnTo)}`}>{t("Full detail ↗")}</Link></div><RunDetailBody key={selected} runId={selected} returnTo={returnTo} /></aside> : null}
    </div>
    {open ? <NewRunDialog initialDeploymentId={params.get('deploymentId') ?? ''} onClose={closeDialog} /> : null}
  </section>;
}

function ResourceFilterSelect({ name, label, initialValue, items }: { readonly name: string; readonly label: string; readonly initialValue: string; readonly items: readonly { readonly id: string; readonly name: string }[] | undefined }): JSX.Element {
  const { t } = useI18n();
  const [value, setValue] = useState(initialValue);
  return <label>{label}<select name={name} value={value} onChange={(event) => setValue(event.target.value)}><option value="">{t(name === 'agentId' ? 'All agents' : name === 'deploymentId' ? 'All deployments' : 'All runtimes')}</option>{value && !items?.some((item) => item.id === value) ? <option value={value}>{value}</option> : null}{items?.map((item) => <option key={item.id} value={item.id}>{item.name}</option>)}</select></label>;
}

export function NewRunDialog({ onClose, initialDeploymentId = '', fixedDeploymentId }: { readonly onClose: () => void; readonly initialDeploymentId?: string; readonly fixedDeploymentId?: string }): JSX.Element {
  const { t } = useI18n();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const deployments = useQuery({ queryKey: queryKeys.deployments, queryFn: () => platformClient.listDeployments(), enabled: fixedDeploymentId === undefined });
  const command = useFrozenCommand<CreateRunRequest>('run');
  const snapshotConflict = fixedDeploymentId !== undefined && command.snapshot !== undefined && command.snapshot.deploymentId !== fixedDeploymentId;
  const frozenSnapshot = snapshotConflict ? undefined : command.snapshot;
  const [deploymentId, setDeploymentId] = useState(fixedDeploymentId ?? command.snapshot?.deploymentId ?? initialDeploymentId);
  const [input, setInput] = useState(frozenSnapshot ? JSON.stringify(frozenSnapshot.input, null, 2) : '{\n  "prompt": "Say hello in one sentence."\n}');
  const detail = useQuery({ queryKey: queryKeys.deployment(deploymentId), queryFn: () => platformClient.getDeployment(deploymentId), enabled: deploymentId !== '' });
  const admission = useDeploymentAdmission(detail.data);
  const mutation = useMutation({ mutationFn: async () => {
    if (snapshotConflict) throw new Error('Another Deployment has an unresolved Run submission. Retry it from Runs before starting a Run here.');
    if (!deploymentId) throw new Error('Select a Deployment.');
    let parsedInput: unknown; try { parsedInput = JSON.parse(input); } catch { throw new Error('Input must be valid JSON.'); }
    const request: CreateRunRequest = { deploymentId: deploymentId.trim(), input: parsedInput };
    if (!admission.online || (!frozenSnapshot && (!admission.ready || detail.isError || detail.isPaused))) throw new Error('Admission unavailable — runs are blocked.');
    return command.execute(request, (frozen, key) => platformClient.createRun(frozen, key));
  }, onSuccess: async (run) => { await queryClient.invalidateQueries({ queryKey: queryKeys.runs }); onClose(); navigate(`/runs/${encodeURIComponent(run.id)}`); } });
  function submit(event: FormEvent<HTMLFormElement>): void { event.preventDefault(); if (!mutation.isPending) mutation.mutate(); }
  const guardedClose = (): void => { if (!mutation.isPending) onClose(); };
  return <Dialog title={t("Create a new run")} eyebrow={t("Execution request")} onClose={guardedClose}><form onSubmit={submit}>
    {fixedDeploymentId === undefined && deployments.isPending ? <LoadingState label={t("Loading deployments")} /> : null}
    {fixedDeploymentId === undefined && deployments.isError ? <ErrorState error={deployments.error} retry={() => void deployments.refetch()} /> : null}
    {fixedDeploymentId === undefined && deployments.data?.items.length === 0 ? <p>{t("Create a")} <Link to="/deployments">{t("Deployment")}</Link> {t("before submitting work.")}</p> : null}
    {fixedDeploymentId === undefined
      ? <label className="field"><span>{t("Deployment")}</span><select disabled={mutation.isPending || Boolean(command.snapshot)} value={deploymentId} onChange={(event) => setDeploymentId(event.target.value)}><option value="">{t("Select a Deployment")}</option>{deployments.data?.items.map((deployment) => <option key={deployment.id} value={deployment.id}>{deployment.name}</option>)}</select></label>
      : <label className="field"><span>{t("Deployment")}</span><input readOnly value={detail.data ? `${detail.data.name} (${fixedDeploymentId})` : fixedDeploymentId} /></label>}
    {detail.isError ? <ErrorState error={detail.error} retry={() => void detail.refetch()} /> : null}
    {detail.data ? <p className="selection-context">{detail.data.agentName} / {detail.data.version} → {detail.data.runtimeName} · {t('revision')} {detail.data.revision}</p> : null}
    {detail.data ? <AdmissionPanel state={admission} /> : null}
    <label className="field"><span>{t("Input")} <em>JSON</em></span><textarea rows={7} disabled={mutation.isPending || Boolean(frozenSnapshot) || snapshotConflict} value={input} onChange={(event) => setInput(event.target.value)} /></label>
    {snapshotConflict ? <p role="alert">{t('Another Deployment has an unresolved Run submission. Retry it from Runs before starting a Run here.')}</p> : null}
    {frozenSnapshot ? <p role="status">{t('Outcome unknown. Fields are frozen; retry sends the exact same request and identity.')}</p> : null}
    {mutation.isError ? <><ErrorState error={mutation.error} /><p className="muted-copy">{t("Retrying unchanged input reuses this submission’s identity.")}</p></> : null}
    <div className="dialog__actions"><button className="button button--ghost" type="button" disabled={mutation.isPending} onClick={guardedClose}>{t("Cancel")}</button><button className="button button--primary" disabled={snapshotConflict || mutation.isPending || !admission.online || (!frozenSnapshot && (!admission.ready || detail.isError || detail.isPaused))} type="submit">{mutation.isPending ? t("Submitting…") : mutation.isError || frozenSnapshot ? t("Retry submission") : t("Submit run")}</button></div>
  </form></Dialog>;
}
