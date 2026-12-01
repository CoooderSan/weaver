import { useEffect, useState, type FormEvent } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from 'react-router-dom';
import { CreateManagedDeploymentRequestSchema } from '@ecochain/weaver-runtime-adapter-contracts';
import type { AgentDefinition, AgentVersion, CreateDeploymentRequest, Runtime } from '../api/contracts';
import { platformClient } from '../api/client';
import { queryKeys } from '../api/query-keys';
import { useFrozenCommand } from '../api/frozen-command';
import { Dialog } from '../components/Dialog';
import { ErrorState, LoadingState } from '../components/States';
import { isManagedVersion } from '../components/DeploymentAdmission';
import { useNetworkOnline } from '../components/NetworkStatus';
import { runtimeActionQueryOptions, useActionableRuntimes } from '../components/RuntimeActionEligibility';
import { useI18n } from '../i18n';

export function ManagedDeploymentDialog({ onClose, runtimes, versions, agents, initialVersionId }: {
  readonly onClose: () => void; readonly runtimes: readonly Runtime[]; readonly versions: readonly AgentVersion[]; readonly agents: readonly AgentDefinition[]; readonly initialVersionId: string;
}): JSX.Element {
  const { t } = useI18n();
  const online = useNetworkOnline();
  const navigate = useNavigate();
  const cache = useQueryClient();
  const command = useFrozenCommand<CreateDeploymentRequest>('deployment');
  const runtimesQuery = useQuery({ queryKey: queryKeys.runtimes, queryFn: () => platformClient.listRuntimes(), initialData: { items: [...runtimes] }, ...runtimeActionQueryOptions });
  const actionableRuntimes = useActionableRuntimes(runtimesQuery);
  const [name, setName] = useState(command.snapshot?.name ?? '');
  const [versionId, setVersionId] = useState(command.snapshot?.agentVersionId ?? (versions.some((version) => version.id === initialVersionId) ? initialVersionId : versions[0]?.id ?? ''));
  const [runtimeId, setRuntimeId] = useState(command.snapshot?.runtimeId ?? '');
  const [policyIndex, setPolicyIndex] = useState('0');
  const [timeout, setTimeoutValue] = useState(command.snapshot ? String(command.snapshot.configuration.timeoutMs ?? '') : '');
  const [tokens, setTokens] = useState(command.snapshot ? String(command.snapshot.configuration.maxOutputTokens ?? '') : '');
  const [configuration, setConfiguration] = useState('{}');
  // sibling mcpServers JSON（正在补齐 remote MCP 挂载能力；不得写入 exact-4 configuration）
  const [mcpServersJson, setMcpServersJson] = useState('');
  const [validation, setValidation] = useState<Error | null>(null);
  const version = versions.find((item) => item.id === versionId);
  const runtime = (command.snapshot ? runtimes : actionableRuntimes).find((item) => item.id === runtimeId);
  const native = runtime?.deploymentAdmission === 'trusted-installed-preset';
  const managed = !native && (version ? isManagedVersion(version) : false);
  const admitted = native || managed;
  const catalog = useQuery({ queryKey: queryKeys.agentCatalog(runtimeId), queryFn: () => platformClient.getAgentCatalog(runtimeId), enabled: managed && Boolean(runtimeId), staleTime: 0 });
  const composition = catalog.data?.compositions.find((item) => item.compositionId === version?.manifest.compositionId && item.runtimeReleaseDigest === version?.manifest.runtimeReleaseDigest);
  const policy = composition?.policies[Number(policyIndex)];
  const locked = command.snapshot !== undefined;
  useEffect(() => {
    if (locked) return;
    setRuntimeId((current) => actionableRuntimes.some((item) => item.id === current) ? current : actionableRuntimes[0]?.id ?? '');
  }, [actionableRuntimes, locked]);
  const mutation = useMutation({ mutationFn: (request: CreateDeploymentRequest) => admitted || locked ? command.execute(request, (frozen, key) => platformClient.createDeployment(frozen, key)) : platformClient.createDeployment(request), onSuccess: async (deployment) => { await cache.invalidateQueries({ queryKey: queryKeys.deployments }); onClose(); navigate(`/deployments/${deployment.id}`); } });
  const close = (): void => { if (!mutation.isPending) onClose(); };
  function submit(event: FormEvent<HTMLFormElement>): void {
    event.preventDefault(); if (!online || mutation.isPending) return;
    if (command.snapshot) { mutation.mutate(command.snapshot); return; }
    try {
      if (!name.trim()) throw new Error('Name is required.');
      let config: Record<string, unknown>;
      if (native) {
        config = {};
      } else if (managed) {
        if (!policy || catalog.isError || catalog.isFetching) throw new Error('Choose an approved policy for this version and Runtime.');
        const timeoutMs = Number(timeout || policy.timeoutMs); const maxOutputTokens = Number(tokens || policy.maxOutputTokens);
        if (timeoutMs > policy.timeoutMs || maxOutputTokens > policy.maxOutputTokens) throw new Error('Policy limits cannot exceed the approved maxima.');
        config = { policyId: policy.policyId, policyVersion: policy.policyVersion, timeoutMs, maxOutputTokens };
      } else {
        const parsed: unknown = JSON.parse(configuration);
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new Error('Configuration must be a JSON object.');
        config = parsed as Record<string, unknown>;
      }
      const request: CreateDeploymentRequest = {
        name: name.trim(), agentVersionId: versionId.trim(), runtimeId: runtimeId.trim(), configuration: config,
      };
      if (mcpServersJson.trim()) {
        const parsedMcp: unknown = JSON.parse(mcpServersJson);
        if (!Array.isArray(parsedMcp)) throw new Error('mcpServers must be a JSON array (sibling of configuration).');
        const checked = CreateManagedDeploymentRequestSchema.safeParse({ ...request, mcpServers: parsedMcp });
        if (!checked.success) throw new Error('mcpServers failed schema validation.');
        request.mcpServers = checked.data.mcpServers;
      }
      if (managed && !CreateManagedDeploymentRequestSchema.safeParse(request).success) throw new Error('Choose positive whole-number policy limits.');
      setValidation(null); mutation.mutate(request);
    } catch (error) { setValidation(error instanceof SyntaxError ? new Error('Configuration must be valid JSON.') : error as Error); }
  }
  return <Dialog onClose={close} title={t('Create deployment')} eyebrow={t('Executable binding')}><form onSubmit={submit}>
    {locked ? <p role="status">{t('Outcome unknown. Fields are frozen; retry sends the exact same request and identity.')}</p> : null}
    <fieldset className="onboarding-fields" disabled={locked || mutation.isPending}>
      <label className="field"><span>{t('Name')}</span><input value={name} maxLength={160} onChange={(event) => setName(event.target.value)} /></label>
      <label className="field"><span>{t('Agent Version')}</span><select value={versionId} onChange={(event) => { setVersionId(event.target.value); setPolicyIndex('0'); setTimeoutValue(''); setTokens(''); }}>{versions.map((item) => <option key={item.id} value={item.id}>{agents.find((agent) => agent.id === item.agentId)?.name ?? item.agentId} / {item.version}</option>)}</select></label>
      <label className="field"><span>{t('Runtime')}</span><select value={runtimeId} onChange={(event) => { setRuntimeId(event.target.value); setPolicyIndex('0'); setTimeoutValue(''); setTokens(''); }}><option value="">{t('Select an online Runtime')}</option>{(locked && runtime ? [runtime] : actionableRuntimes).map((item) => <option key={item.id} value={item.id}>{item.name}</option>)}</select></label>
      {native ? <p>{t('This Runtime uses an installed trusted Preset. Runtime configuration is fixed by the platform.')}</p> : managed ? <>
        <label className="field"><span>{t('Execution policy')}</span><select value={policyIndex} onChange={(event) => { setPolicyIndex(event.target.value); setTimeoutValue(''); setTokens(''); }}>{composition?.policies.map((item, index) => <option key={`${item.policyId}:${item.policyVersion}`} value={String(index)}>{item.policyId} / {item.policyVersion}</option>)}</select></label>
        <label className="field"><span>{t('Timeout (ms)')}</span><input type="number" min={1} max={policy?.timeoutMs} step={1} value={timeout || policy?.timeoutMs || ''} onChange={(event) => setTimeoutValue(event.target.value)} /></label>
        <label className="field"><span>{t('Maximum output tokens')}</span><input type="number" min={1} max={policy?.maxOutputTokens} step={1} value={tokens || policy?.maxOutputTokens || ''} onChange={(event) => setTokens(event.target.value)} /></label>
        <label className="field"><span>{t('Remote MCP servers')}<em>{t('optional sibling JSON array')}</em></span><textarea value={mcpServersJson} rows={4} placeholder='[{"id":"metrics-report","transport":"streamable-http",...}]' onChange={(event) => setMcpServersJson(event.target.value)} /></label>
        <p>{t('Deployment starts pending. Run becomes available only after the Runtime admits this exact revision.')}</p>
        {!catalog.isPending && !composition ? <p role="status">{t('No approved composition matches this version. Select its publication Runtime.')}</p> : null}
      </> : <label className="field"><span>{t('Configuration')}<em>{t('JSON object')}</em></span><textarea value={configuration} rows={6} onChange={(event) => setConfiguration(event.target.value)} /></label>}
    </fieldset>
    {!locked && actionableRuntimes.length === 0 && !runtimesQuery.isPending ? <p role="status">{t('No online Runtimes are available for this action.')}</p> : null}
    {runtimesQuery.isError ? <ErrorState error={runtimesQuery.error} retry={() => void runtimesQuery.refetch()} /> : null}
    {managed && catalog.isPending ? <LoadingState /> : null}
    {managed && catalog.isError ? <ErrorState error={catalog.error} retry={() => void catalog.refetch()} /> : null}
    {validation ? <ErrorState error={validation} /> : null}{mutation.error ? <ErrorState error={mutation.error} /> : null}
    <div className="dialog__actions"><button className="button button--ghost" type="button" disabled={mutation.isPending} onClick={close}>{t('Cancel')}</button><button className="button button--primary" type="submit" disabled={!online || mutation.isPending || (!locked && (!runtime || (managed && (!policy || catalog.isError || catalog.isFetching))))}>{mutation.isPending ? t('Saving…') : locked ? t('Retry submission') : t('Create deployment')}</button></div>
  </form></Dialog>;
}
