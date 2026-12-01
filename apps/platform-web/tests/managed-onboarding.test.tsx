// @vitest-environment jsdom
import { QueryClient, QueryClientProvider, onlineManager } from '@tanstack/react-query';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { PlatformApiError, platformClient } from '../src/api/client';
import type { AgentVersion, DeploymentAdmission, DeploymentDetail, Runtime, RuntimeAgentCatalog } from '../src/api/contracts';
import { queryKeys } from '../src/api/query-keys';
import { I18nProvider, LanguageSelect } from '../src/i18n';
import { CreateVersionDialog } from '../src/pages/ResourcePages';
import { ManagedDeploymentDialog } from '../src/pages/ManagedDeploymentDialog';
import { validateBoundedSchema } from '../src/pages/ManagedPublicationDialog';
import { NewRunDialog } from '../src/pages/RunsPage';

const id = (n: number): string => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`;
const timestamp = '2026-09-06T00:00:00.000Z';
const digest = `sha256:${'a'.repeat(64)}`;
const agent = { id: id(1), name: 'Browser Agent', owner: 'team', createdAt: timestamp };
const runtime: Runtime = { id: id(2), name: 'Approved Runtime', endpoint: 'http://localhost:9999', adapterVersion: '1', capabilities: [], studio: { enabled: false, sessionDeepLink: 'none' }, health: 'healthy', lastHeartbeatAt: new Date().toISOString(), createdAt: timestamp, deploymentAdmission: 'version-dependent' };
const schema = { type: 'object', properties: { text: { type: 'string' } }, required: ['text'], additionalProperties: false };
const definition = { prompt: 'Installed prompt 原文', tools: ['required-tool'], inputSchema: schema, outputSchema: schema };
const manifest = { schemaVersion: 1 as const, kind: 'agent-data' as const, runtimeReleaseDigest: digest, compositionId: 'report/v1' };
const version: AgentVersion = { id: id(3), agentId: agent.id, version: '1.0.0', digest, artifactUri: 'weaver-agent-data://sha256/example', manifest, createdAt: timestamp };
const policy = { policyId: 'bounded', policyVersion: 1, timeoutMs: 10000, maxOutputTokens: 1000 };
const catalog: RuntimeAgentCatalog = { schemaVersion: 1, runtimeId: runtime.id, hostStateLineageId: id(8), catalogDigest: digest, compositions: [{ runtimeReleaseDigest: digest, compositionId: manifest.compositionId, tools: ['optional-tool', 'required-tool'], requiredTools: ['required-tool'], policies: [policy] }], prebuiltAgents: [{ artifactId: 'installed-report', artifact: { uri: version.artifactUri, digest, manifest }, artifactDocumentCanonical: JSON.stringify({ ...manifest, ...definition }) }] };
const deployment: DeploymentDetail = { id: id(4), name: 'Managed deployment', activeRevisionId: id(5), agentId: agent.id, agentName: agent.name, agentVersionId: version.id, version: version.version, runtimeId: runtime.id, runtimeName: runtime.name, revision: 1, configuration: policy, configurationRedacted: false, createdAt: timestamp, admissionSource: 'host-receipt' };
const admission: DeploymentAdmission = { deploymentId: deployment.id, deploymentRevisionId: deployment.activeRevisionId, agentVersionId: version.id, runtimeId: runtime.id, requestDigest: digest, admissionSource: 'host-receipt', status: 'pending', attempts: 0 };
const ready: DeploymentAdmission = { ...admission, status: 'ready', receipt: { requestDigest: digest, hostStateLineageId: id(8), admittedAt: timestamp } };
const nativeRuntime: Runtime = { ...runtime, id: id(20), name: 'Official Runtime', deploymentAdmission: 'trusted-installed-preset' };
const nativeVersion: AgentVersion = { ...version, id: id(21), artifactUri: 'oci://trusted/ops', manifest: { runtimeReleaseDigest: digest, compositionId: 'ops/v1' } };
const nativeDeployment: DeploymentDetail = { ...deployment, id: id(22), activeRevisionId: id(23), agentVersionId: nativeVersion.id, runtimeId: nativeRuntime.id, runtimeName: nativeRuntime.name, configuration: {}, admissionSource: 'trusted-installed-preset' };
const nativeReady: DeploymentAdmission = { deploymentId: nativeDeployment.id, deploymentRevisionId: nativeDeployment.activeRevisionId, agentVersionId: nativeVersion.id, runtimeId: nativeRuntime.id, requestDigest: digest, admissionSource: 'trusted-installed-preset', status: 'ready', attempts: 0, observedAt: timestamp };

beforeEach(() => {
  localStorage.clear(); onlineManager.setOnline(true);
  vi.spyOn(navigator, 'language', 'get').mockReturnValue('en');
  vi.spyOn(platformClient, 'listRuntimes').mockResolvedValue({ items: [runtime] });
  vi.spyOn(platformClient, 'getAgentCatalog').mockResolvedValue(catalog);
  vi.spyOn(platformClient, 'listAgentVersions').mockResolvedValue({ items: [version] });
  vi.spyOn(platformClient, 'listDeployments').mockResolvedValue({ items: [deployment] });
  vi.spyOn(platformClient, 'getDeployment').mockResolvedValue(deployment);
  vi.spyOn(platformClient, 'getDeploymentAdmission').mockResolvedValue(admission);
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.useRealTimers(); onlineManager.setOnline(true); localStorage.clear(); });

function mount(page: JSX.Element) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  const view = render(<I18nProvider><QueryClientProvider client={client}><MemoryRouter><LanguageSelect />{page}</MemoryRouter></QueryClientProvider></I18nProvider>);
  return { ...view, client };
}

describe('managed Agent authoring (component contract tests, not browser acceptance)', () => {
  it('publishes an installed artifact without browser URI/digest authoring', async () => {
    const publish = vi.spyOn(platformClient, 'publishAgentVersion').mockResolvedValue(version);
    const close = vi.fn();
    mount(<CreateVersionDialog agents={[agent]} initialAgentId={agent.id} onClose={close} />);
    await screen.findByRole('option', { name: 'installed-report' });
    expect(screen.queryByLabelText('Artifact URI')).toBeNull();
    fireEvent.change(screen.getByLabelText('Version'), { target: { value: '1.0.0' } });
    await userEvent.click(screen.getByRole('button', { name: 'Publish version' }));
    await waitFor(() => expect(publish).toHaveBeenCalledWith(agent.id, { version: '1.0.0', source: { kind: 'prebuilt', runtimeId: runtime.id, artifactId: 'installed-report', catalogDigest: digest } }, expect.any(String)));
    await waitFor(() => expect(close).toHaveBeenCalled());
  });

  it('fills approved template data, locks required tools and preserves frozen declaration/key over language switch and reopen', async () => {
    const publish = vi.spyOn(platformClient, 'publishAgentVersion').mockRejectedValueOnce(new Error('Response lost')).mockResolvedValue(version);
    const props = { agents: [agent], initialAgentId: agent.id, onClose: vi.fn() };
    const view = mount(<CreateVersionDialog {...props} />);
    await screen.findByRole('option', { name: 'installed-report' });
    await userEvent.selectOptions(screen.getByLabelText('Publication mode'), 'declarative');
    expect(screen.getByLabelText('Prompt')).toHaveProperty('value', definition.prompt);
    expect(screen.getByRole('checkbox', { name: /required-tool/ })).toHaveProperty('disabled', true);
    expect(JSON.parse((screen.getByLabelText('Input schema') as HTMLTextAreaElement).value)).toEqual(schema);
    fireEvent.change(screen.getByLabelText('Version'), { target: { value: '2.0.0' } });
    fireEvent.change(screen.getByLabelText('Prompt'), { target: { value: 'Custom report 自定义' } });
    await userEvent.click(screen.getByRole('checkbox', { name: 'optional-tool' }));
    await userEvent.click(screen.getByRole('button', { name: 'Publish version' }));
    await screen.findByRole('button', { name: 'Retry submission' });
    expect(screen.getByLabelText('Prompt').closest('fieldset')).toHaveProperty('disabled', true);
    // Provider reactivity injection, not a user interaction through the modal backdrop.
    fireEvent.change(screen.getByTestId('language-select'), { target: { value: 'zh-CN' } });
    expect(screen.getByLabelText('提示词')).toHaveProperty('value', 'Custom report 自定义');
    view.unmount();
    vi.mocked(platformClient.getAgentCatalog).mockRejectedValue(new Error('Catalog offline'));
    mount(<CreateVersionDialog {...props} />);
    expect(screen.getByLabelText('提示词')).toHaveProperty('value', 'Custom report 自定义');
    await screen.findByText('Catalog offline');
    await userEvent.click(screen.getByRole('button', { name: '重试提交' }));
    await waitFor(() => expect(publish).toHaveBeenCalledTimes(2));
    expect(publish.mock.calls[0]).toEqual(publish.mock.calls[1]);
    expect(publish.mock.calls[1]?.[1].source).toMatchObject({ kind: 'declarative', definition: { prompt: 'Custom report 自定义', tools: ['optional-tool', 'required-tool'], inputSchema: schema, outputSchema: schema } });
    await waitFor(() => expect(props.onClose).toHaveBeenCalled());
  });

  it('trims the Agent identifier once and preserves it with the exact publication retry', async () => {
    const paddedAgent = { ...agent, id: `  ${agent.id}  ` };
    const publish = vi.spyOn(platformClient, 'publishAgentVersion').mockRejectedValueOnce(new Error('Response lost')).mockResolvedValue(version);
    const props = { agents: [paddedAgent], initialAgentId: paddedAgent.id, onClose: vi.fn() };
    mount(<CreateVersionDialog {...props} />);
    await screen.findByRole('option', { name: 'installed-report' });
    fireEvent.change(screen.getByLabelText('Version'), { target: { value: '  1.0.0  ' } });
    await userEvent.click(screen.getByRole('button', { name: 'Publish version' }));
    await screen.findByRole('button', { name: 'Retry submission' });
    cleanup();

    mount(<CreateVersionDialog {...props} />);
    await userEvent.click(screen.getByRole('button', { name: 'Retry submission' }));
    await waitFor(() => expect(publish).toHaveBeenCalledTimes(2));
    expect(publish.mock.calls[0]).toEqual(publish.mock.calls[1]);
    expect(publish.mock.calls[0]?.[0]).toBe(agent.id);
    expect(publish.mock.calls[0]?.[1].version).toBe('1.0.0');
  });

  it('rejects unsupported schemas before publication and renders a stale catalog rejection in both languages', async () => {
    const publish = vi.spyOn(platformClient, 'publishAgentVersion').mockRejectedValue(new PlatformApiError(409, 'publication-catalog-stale'));
    mount(<CreateVersionDialog agents={[agent]} initialAgentId={agent.id} onClose={vi.fn()} />);
    await screen.findByRole('option', { name: 'installed-report' });
    await userEvent.selectOptions(screen.getByLabelText('Publication mode'), 'declarative');
    fireEvent.change(screen.getByLabelText('Version'), { target: { value: '3.0.0' } });
    fireEvent.change(screen.getByLabelText('Input schema'), { target: { value: '{"$ref":"https://example.test"}' } });
    await userEvent.click(screen.getByRole('button', { name: 'Publish version' }));
    expect(await screen.findByText('Use the supported bounded schema format.')).toBeTruthy();
    expect(publish).not.toHaveBeenCalled();
    fireEvent.change(screen.getByLabelText('Input schema'), { target: { value: JSON.stringify(schema) } });
    await userEvent.click(screen.getByRole('button', { name: 'Publish version' }));
    await screen.findByText('The approved catalog changed. Refresh it and review the publication.');
    expect(screen.getByLabelText('Prompt').closest('fieldset')).toHaveProperty('disabled', false);
    // Provider reactivity injection, not a user interaction through the modal backdrop.
    fireEvent.change(screen.getByTestId('language-select'), { target: { value: 'zh-CN' } });
    expect(screen.getByText('批准目录已变化。请刷新目录并重新检查发布内容。')).toBeTruthy();
  });

  it('creates a managed deployment with approved policy and exact retry identity', async () => {
    const create = vi.spyOn(platformClient, 'createDeployment').mockRejectedValueOnce(new Error('Response lost')).mockResolvedValue(deployment);
    const close = vi.fn();
    const props = { agents: [agent], runtimes: [runtime], versions: [version], initialVersionId: version.id, onClose: close };
    const view = mount(<ManagedDeploymentDialog {...props} />);
    await screen.findByRole('option', { name: 'bounded / 1' });
    fireEvent.change(screen.getByLabelText('Name'), { target: { value: 'Managed deployment' } });
    expect(screen.queryByLabelText(/Configuration/)).toBeNull();
    expect(screen.getByLabelText('Timeout (ms)')).toHaveProperty('value', '10000');
    await userEvent.click(screen.getByRole('button', { name: 'Create deployment' }));
    await screen.findByRole('button', { name: 'Retry submission' });
    // Provider reactivity injection, not a user interaction through the modal backdrop.
    fireEvent.change(screen.getByTestId('language-select'), { target: { value: 'zh-CN' } });
    view.unmount();
    vi.mocked(platformClient.listRuntimes).mockRejectedValue(new Error('Runtime refresh failed'));
    mount(<ManagedDeploymentDialog {...props} />);
    expect(screen.getByLabelText('名称')).toHaveProperty('value', deployment.name);
    expect(screen.getByLabelText('运行时')).toHaveProperty('value', runtime.id);
    await screen.findByText('Runtime refresh failed');
    await userEvent.click(screen.getByRole('button', { name: '重试提交' }));
    await waitFor(() => expect(close).toHaveBeenCalled());
    expect(create.mock.calls[0]).toEqual(create.mock.calls[1]);
    expect(create.mock.calls[0]?.[0]).toEqual({ name: deployment.name, agentVersionId: version.id, runtimeId: runtime.id, configuration: policy });
  });

  it('removes a cached Runtime selection and blocks deployment after its background refresh fails', async () => {
    let rejectRefresh!: (error: Error) => void;
    vi.mocked(platformClient.listRuntimes).mockImplementation(() => new Promise((_resolve, reject) => { rejectRefresh = reject; }));
    mount(<ManagedDeploymentDialog agents={[agent]} runtimes={[runtime]} versions={[version]} initialVersionId={version.id} onClose={vi.fn()} />);
    await waitFor(() => expect(screen.getByLabelText('Runtime')).toHaveProperty('value', runtime.id));

    await act(async () => { rejectRefresh(new Error('Runtime refresh failed')); });

    expect(await screen.findByText('Runtime refresh failed')).toBeTruthy();
    await waitFor(() => expect(screen.getByLabelText('Runtime')).toHaveProperty('value', ''));
    expect(screen.queryByRole('option', { name: runtime.name })).toBeNull();
    expect(screen.getByRole('button', { name: 'Create deployment' })).toHaveProperty('disabled', true);
  });

  it('clears a Runtime selection when its last heartbeat crosses the freshness boundary', async () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date('2026-09-09T00:00:00.000Z'));
    const agingRuntime = { ...runtime, lastHeartbeatAt: new Date(Date.now() - 29_000).toISOString() };
    vi.mocked(platformClient.listRuntimes).mockResolvedValue({ items: [agingRuntime] });
    mount(<ManagedDeploymentDialog agents={[agent]} runtimes={[agingRuntime]} versions={[version]} initialVersionId={version.id} onClose={vi.fn()} />);
    await act(async () => { await Promise.resolve(); });
    expect(screen.getByLabelText('Runtime')).toHaveProperty('value', agingRuntime.id);

    await act(async () => { await vi.advanceTimersByTimeAsync(2_000); });

    expect(screen.getByLabelText('Runtime')).toHaveProperty('value', '');
    expect(screen.queryByRole('option', { name: agingRuntime.name })).toBeNull();
    expect(screen.getByRole('button', { name: 'Create deployment' })).toHaveProperty('disabled', true);
  });

  it('creates an installed-Preset deployment with frozen empty configuration and no Host catalog request', async () => {
    const create = vi.spyOn(platformClient, 'createDeployment').mockResolvedValue(nativeDeployment);
    vi.mocked(platformClient.listRuntimes).mockResolvedValue({ items: [nativeRuntime] });
    vi.mocked(platformClient.getAgentCatalog).mockClear();
    mount(<ManagedDeploymentDialog agents={[agent]} runtimes={[nativeRuntime]} versions={[nativeVersion]} initialVersionId={nativeVersion.id} onClose={vi.fn()} />);
    fireEvent.change(screen.getByLabelText('Name'), { target: { value: nativeDeployment.name } });
    expect(screen.queryByLabelText(/Configuration/)).toBeNull();
    expect(screen.queryByLabelText('Execution policy')).toBeNull();
    expect(screen.getByText('This Runtime uses an installed trusted Preset. Runtime configuration is fixed by the platform.')).toBeTruthy();
    await userEvent.click(screen.getByRole('button', { name: 'Create deployment' }));
    await waitFor(() => expect(create).toHaveBeenCalledWith({ name: nativeDeployment.name, agentVersionId: nativeVersion.id, runtimeId: nativeRuntime.id, configuration: {} }, expect.any(String)));
    expect(platformClient.getAgentCatalog).not.toHaveBeenCalled();
  });

  it('accepts exact installed-Preset readiness without fabricating a Host receipt and rejects source mismatch', async () => {
    vi.mocked(platformClient.listDeployments).mockResolvedValue({ items: [nativeDeployment] });
    vi.mocked(platformClient.getDeployment).mockResolvedValue(nativeDeployment);
    vi.mocked(platformClient.getDeploymentAdmission).mockResolvedValue(nativeReady);
    const { client } = mount(<NewRunDialog initialDeploymentId={nativeDeployment.id} onClose={vi.fn()} />);
    await waitFor(() => expect(screen.getByRole('button', { name: 'Submit run' })).toHaveProperty('disabled', false));
    await act(async () => { client.setQueryData(queryKeys.admission(nativeDeployment.id), { ...nativeReady, admissionSource: 'host-receipt' }); });
    await waitFor(() => expect(screen.getByRole('button', { name: 'Submit run' })).toHaveProperty('disabled', true));
  });

  it('gates managed Runs on an exact receipt, keeps unknown/rejected/offline closed, and retries only the existing admission', async () => {
    const retry = vi.spyOn(platformClient, 'retryDeploymentAdmission').mockResolvedValue(admission);
    const create = vi.spyOn(platformClient, 'createRun').mockResolvedValue({ id: id(6), deploymentRevisionId: deployment.activeRevisionId, agentVersionId: version.id, runtimeId: runtime.id, status: 'queued', sessionId: null, input: {}, createdAt: timestamp, updatedAt: timestamp });
    const close = vi.fn();
    const { client } = mount(<NewRunDialog initialDeploymentId={deployment.id} onClose={close} />);
    await waitFor(() => expect(platformClient.getDeploymentAdmission).toHaveBeenCalledWith(deployment.id));
    expect(screen.getByRole('button', { name: 'Submit run' })).toHaveProperty('disabled', true);
    for (const status of ['unknown', 'rejected'] as const) {
      await act(async () => { client.setQueryData(queryKeys.admission(deployment.id), { ...admission, status }); });
      expect(screen.getByRole('button', { name: 'Submit run' })).toHaveProperty('disabled', true);
    }
    await userEvent.click(screen.getByRole('button', { name: 'Retry admission' }));
    expect(retry).toHaveBeenCalledWith(deployment.id);
    expect(create).not.toHaveBeenCalled();
    await act(async () => { client.setQueryData(queryKeys.admission(deployment.id), { ...ready, deploymentRevisionId: id(99) }); });
    expect(screen.getByRole('button', { name: 'Submit run' })).toHaveProperty('disabled', true);
    await act(async () => { client.setQueryData(queryKeys.admission(deployment.id), ready); });
    await waitFor(() => expect(screen.getByRole('button', { name: 'Submit run' })).toHaveProperty('disabled', false));
    await act(async () => { onlineManager.setOnline(false); });
    expect(screen.getByRole('button', { name: 'Submit run' })).toHaveProperty('disabled', true);
    vi.mocked(platformClient.getDeploymentAdmission).mockResolvedValue(ready);
    await act(async () => { onlineManager.setOnline(true); });
    await waitFor(() => expect(screen.getByRole('button', { name: 'Submit run' })).toHaveProperty('disabled', false));
    await userEvent.click(screen.getByRole('button', { name: 'Submit run' }));
    await waitFor(() => expect(close).toHaveBeenCalled());
    expect(create).toHaveBeenCalledTimes(1);
  });

  it('does not treat managed admission 404 or a partial managed marker as legacy ready', async () => {
    vi.mocked(platformClient.listAgentVersions).mockResolvedValue({ items: [{ ...version, artifactUri: 'preset://legacy-looking', manifest: { kind: 'agent-data' } }] });
    vi.mocked(platformClient.getDeploymentAdmission).mockRejectedValue(new PlatformApiError(404, 'Not found'));
    mount(<NewRunDialog initialDeploymentId={deployment.id} onClose={vi.fn()} />);
    await screen.findByText('Admission unavailable — runs are blocked.');
    expect(screen.getByRole('button', { name: 'Submit run' })).toHaveProperty('disabled', true);
  });

  it('blocks a cached READY observation when admission refresh fails', async () => {
    vi.mocked(platformClient.getDeploymentAdmission).mockResolvedValue(ready);
    const { client } = mount(<NewRunDialog initialDeploymentId={deployment.id} onClose={vi.fn()} />);
    await waitFor(() => expect(screen.getByRole('button', { name: 'Submit run' })).toHaveProperty('disabled', false));
    vi.mocked(platformClient.getDeploymentAdmission).mockRejectedValue(new Error('Host offline'));
    await act(async () => { await client.invalidateQueries({ queryKey: queryKeys.admission(deployment.id) }); });
    expect(await screen.findByText('Admission unavailable — runs are blocked.')).toBeTruthy();
    expect(screen.getByRole('button', { name: 'Submit run' })).toHaveProperty('disabled', true);
  });

  it('checks bounded schema types, required own fields, enum, depth and unknown keywords', () => {
    expect(() => validateBoundedSchema(schema)).not.toThrow();
    for (const value of [{ type: 'number' }, { ...schema, required: ['absent'] }, { ...schema, default: {} }, { type: 'string', enum: ['a', 'a'] }, { type: 'integer', enum: [0.5] }, { type: 'object', properties: {}, additionalProperties: false }]) expect(() => validateBoundedSchema(value)).toThrow();
    let nested: unknown = { type: 'string' }; for (let i = 0; i < 18; i++) nested = { type: 'array', items: nested };
    expect(() => validateBoundedSchema(nested)).toThrow();
  });
});
