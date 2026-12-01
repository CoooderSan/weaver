// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { useState } from 'react';
import { MemoryRouter, Routes, Route, useLocation, useNavigate, type NavigateFunction } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { platformClient } from '../src/api/client';
import { queryKeys } from '../src/api/query-keys';
import type { DeploymentDetail, Run, RunEventBatch, RunSummary } from '../src/api/contracts';
import { Dialog } from '../src/components/Dialog';
import { RunDetailBody, RunDetailPage, safeRunsReturn } from '../src/pages/RunDetailPage';
import { RunsPage, NewRunDialog } from '../src/pages/RunsPage';
import { DeploymentsPage } from '../src/pages/ResourcePages';
import { DeploymentDetailPage } from '../src/pages/ResourceDetailPages';

const runId = '10000000-0000-4000-8000-000000000001';
const deploymentId = '20000000-0000-4000-8000-000000000001';
const revisionId = '30000000-0000-4000-8000-000000000001';
const agentId = '40000000-0000-4000-8000-000000000001';
const versionId = '50000000-0000-4000-8000-000000000001';
const runtimeId = '60000000-0000-4000-8000-000000000001';
const timestamp = '2026-09-05T00:00:00Z';
const summary: RunSummary = { id: runId, agentId, agentName: 'Example Agent', agentVersionId: versionId, version: '1.0.0', deploymentId, deploymentName: 'Example Deployment', deploymentRevisionId: revisionId, revision: 1, runtimeId, runtimeName: 'Local Runtime', status: 'running', createdAt: timestamp, updatedAt: timestamp };
const run: Run = { id: runId, deploymentRevisionId: revisionId, runtimeId, agentVersionId: versionId, status: 'running', sessionId: 'session-test', input: { message: 'hello' }, createdAt: timestamp, updatedAt: timestamp };
const deployment: DeploymentDetail = { id: deploymentId, name: 'Example Deployment', activeRevisionId: revisionId, createdAt: timestamp, agentId, agentName: 'Example Agent', agentVersionId: versionId, version: '1.0.0', runtimeId, runtimeName: 'Local Runtime', revision: 1, configuration: {}, configurationRedacted: false, admissionSource: 'legacy' };
const eventBatch: RunEventBatch = { events: [{ runId, sessionId: 'session-test', cursor: 0, type: 'agent.completed', occurredAt: timestamp, payload: { message: 'Final response' } }] };

beforeEach(() => {
  vi.spyOn(platformClient, 'listAgentVersions').mockResolvedValue({ items: [{ id: versionId, agentId, version: '1.0.0', artifactUri: 'preset://sample', digest: `sha256:${'a'.repeat(64)}`, manifest: {}, createdAt: timestamp }] });
  vi.spyOn(window, 'scrollTo').mockImplementation(() => undefined);
  vi.spyOn(platformClient, 'listAgents').mockResolvedValue({ items: [{ id: agentId, name: 'Example Agent', owner: 'team', createdAt: timestamp }] });
  vi.spyOn(platformClient, 'listDeployments').mockResolvedValue({ items: [{ id: deploymentId, name: deployment.name, activeRevisionId: revisionId, createdAt: timestamp }] });
  vi.spyOn(platformClient, 'listRuntimes').mockResolvedValue({ items: [{ id: runtimeId, name: 'Local Runtime', adapterVersion: '1', endpoint: 'http://localhost:9999', capabilities: ['runs.submit'], studio: { enabled: false, sessionDeepLink: 'none' }, health: 'healthy', lastHeartbeatAt: new Date().toISOString(), createdAt: timestamp, deploymentAdmission: 'version-dependent' }] });
  vi.spyOn(platformClient, 'getDeployment').mockResolvedValue(deployment);
  vi.spyOn(platformClient, 'getRunLineage').mockResolvedValue(summary);
  vi.spyOn(platformClient, 'getRun').mockResolvedValue(run);
  vi.spyOn(platformClient, 'listRunEvents').mockResolvedValue({ events: [] });
  vi.spyOn(platformClient, 'getStudioLink').mockResolvedValue({ available: false, reason: 'Studio disabled.' });
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

function mount(page: JSX.Element, initial = '/runs'): { client: QueryClient; router: { state: { location: { pathname: string; search: string } }; navigate: NavigateFunction } } {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  const router = { state: { location: { pathname: '', search: '' } }, navigate: (() => undefined) as NavigateFunction };
  function Probe(): null { router.state.location = useLocation(); router.navigate = useNavigate(); return null; }
  render(<QueryClientProvider client={client}><MemoryRouter initialEntries={[initial]}><Probe /><Routes><Route path="/runs" element={page} /><Route path="/runs/:runId" element={<RunDetailPage />} /><Route path="/deployments/:deploymentId" element={<DeploymentDetailPage />} /></Routes></MemoryRouter></QueryClientProvider>);
  return { client, router };
}

describe('Runs explorer interactions', () => {
  it('uses server history and preserves filters/cursor through panel, full detail and browser history', async () => {
    const list = vi.spyOn(platformClient, 'listRuns').mockResolvedValue({ items: [summary], nextCursor: 'opaque-next' });
    const { router } = mount(<RunsPage />, '/runs?status=running&limit=10');
    await screen.findByText('Execution history');
    await waitFor(() => expect(list).toHaveBeenCalledWith({ status: 'running', limit: 10 }));
    await userEvent.click(screen.getByRole('button', { name: 'Next page' }));
    await waitFor(() => expect(list).toHaveBeenCalledWith({ status: 'running', limit: 10, cursor: 'opaque-next' }));
    await userEvent.click(screen.getByRole('link', { name: /Example Agent.*1.0.0.*Example Deployment/ }));
    expect(router.state.location.search).toContain(`selected=${runId}`);
    expect(await screen.findByRole('complementary', { name: 'Run details' })).toBeTruthy();
    await userEvent.click(screen.getByRole('link', { name: 'Full detail ↗' }));
    expect(router.state.location.pathname).toBe(`/runs/${runId}`);
    await userEvent.click(await screen.findByRole('link', { name: /^Runs$/ }));
    expect(router.state.location.search).toContain('cursor=opaque-next');
    expect(router.state.location.search).toContain('status=running');
    await act(() => router.navigate(-1));
    expect(router.state.location.pathname).toBe(`/runs/${runId}`);
    await act(() => router.navigate(-1));
    expect(router.state.location.search).toContain(`selected=${runId}`);
  });

  it('validates URL input and resets page when filters change', async () => {
    const list = vi.spyOn(platformClient, 'listRuns').mockResolvedValue({ items: [], nextCursor: null });
    const { router } = mount(<RunsPage />, '/runs?runId=invalid');
    expect(await screen.findByRole('alert')).toHaveProperty('textContent', expect.stringContaining('Invalid filters'));
    expect(list).not.toHaveBeenCalled();
    await userEvent.click(screen.getByRole('button', { name: 'Clear' }));
    await screen.findByText('No runs in this view');
    await act(() => router.navigate('/runs?status=running&cursor=opaque-next'));
    await userEvent.selectOptions(screen.getByLabelText('Status'), 'succeeded');
    await userEvent.click(screen.getByRole('button', { name: 'Apply filters' }));
    expect(router.state.location.search).toContain('status=succeeded');
    expect(router.state.location.search).not.toContain('cursor');
  });

  it('keeps errors distinct from empty results and opens/closes new-run by URL history', async () => {
    vi.spyOn(platformClient, 'listRuns').mockRejectedValue(new Error('Network offline'));
    const { router } = mount(<RunsPage />);
    expect(await screen.findByText('Network offline')).toBeTruthy();
    expect(screen.queryByText('No runs in this view')).toBeNull();
    await act(() => router.navigate('/runs?new=1'));
    await screen.findByRole('dialog');
    await act(() => router.navigate(-1));
    expect(screen.queryByRole('dialog')).toBeNull();
  });
});

describe('Run detail lifecycle', () => {
  it('starts a fresh event read after terminal observation and ignores a late older live response', async () => {
    let releaseLive!: (value: RunEventBatch) => void;
    const live = new Promise<RunEventBatch>((resolve) => { releaseLive = resolve; });
    const events = vi.mocked(platformClient.listRunEvents).mockReset().mockReturnValueOnce(live).mockResolvedValue(eventBatch);
    const { client } = mount(<RunDetailBody runId={runId} />);
    await waitFor(() => expect(events).toHaveBeenCalledTimes(1));
    act(() => client.setQueryData(['run', runId], { ...run, status: 'succeeded' }));
    await waitFor(() => expect(events).toHaveBeenCalledTimes(2));
    await act(async () => releaseLive({ events: [] }));
    await userEvent.click(await screen.findByText('Inspect event #0'));
    expect(screen.getByText(/Final response/)).toBeTruthy();
    expect(screen.queryByText('No events yet')).toBeNull();
  });

  it('keeps failed final synchronization visible and retryable', async () => {
    vi.mocked(platformClient.getRun).mockResolvedValue({ ...run, status: 'succeeded' });
    vi.mocked(platformClient.listRunEvents).mockRejectedValueOnce(new Error('Offline')).mockResolvedValue(eventBatch);
    mount(<RunDetailBody runId={runId} />);
    await screen.findByText('Final event synchronization is pending. Retry to complete inspection.');
    await userEvent.click(screen.getByRole('button', { name: 'Try again' }));
    expect(await screen.findByText('Inspect event #0')).toBeTruthy();
  });

  it('requires cancellation confirmation, handles failure and updates list after success', async () => {
    const cancel = vi.spyOn(platformClient, 'cancelRun').mockRejectedValueOnce(new Error('Cancellation unavailable')).mockResolvedValue();
    mount(<RunDetailBody runId={runId} />);
    await userEvent.click(await screen.findByRole('button', { name: 'Cancel run' }));
    expect(cancel).not.toHaveBeenCalled();
    const modal = screen.getByRole('dialog');
    await userEvent.click(within(modal).getByRole('button', { name: 'Confirm cancellation' }));
    await within(modal).findByText('Cancellation unavailable');
    vi.mocked(platformClient.getRun).mockResolvedValue({ ...run, status: 'cancelled' });
    await userEvent.click(within(modal).getByRole('button', { name: 'Confirm cancellation' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(screen.queryByRole('button', { name: 'Cancel run' })).toBeNull();
  });

  it('closes cancellation confirmation without sending a stale cancel when the Run becomes terminal', async () => {
    const cancel = vi.spyOn(platformClient, 'cancelRun').mockResolvedValue();
    const { client } = mount(<RunDetailBody runId={runId} />);
    await userEvent.click(await screen.findByRole('button', { name: 'Cancel run' }));
    expect(screen.getByRole('dialog')).toBeTruthy();
    await act(async () => { client.setQueryData(queryKeys.run(runId), { ...run, status: 'succeeded' }); });
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(cancel).not.toHaveBeenCalled();
  });

  it('fails Studio access closed during refetch, after refetch error, and for another Session', async () => {
    let rejectRefetch!: (error: Error) => void;
    const matching = { available: true as const, directNavigation: false as const, sessionId: run.sessionId!, url: 'https://studio.example.test/' };
    const studio = vi.mocked(platformClient.getStudioLink).mockReset()
      .mockResolvedValueOnce(matching)
      .mockImplementationOnce(() => new Promise((_resolve, reject) => { rejectRefetch = reject; }))
      .mockResolvedValueOnce({ ...matching, sessionId: 'another-session' })
      .mockResolvedValueOnce(matching);
    const { client } = mount(<RunDetailBody runId={runId} />);
    expect(await screen.findByRole('link', { name: 'Open Runtime diagnostics' })).toHaveProperty('href', 'https://studio.example.test/');

    act(() => { void client.invalidateQueries({ queryKey: queryKeys.studioLink(runId) }); });
    await waitFor(() => expect(screen.queryByRole('link', { name: 'Open Runtime diagnostics' })).toBeNull());
    await act(async () => { rejectRefetch(new Error('Studio refresh failed')); });
    expect(await screen.findByText('Studio refresh failed')).toBeTruthy();
    expect(screen.queryByRole('link', { name: 'Open Runtime diagnostics' })).toBeNull();

    await userEvent.click(screen.getByRole('button', { name: 'Try again' }));
    expect(await screen.findByText('Studio metadata does not match this Session.')).toBeTruthy();
    await act(async () => {
      await client.invalidateQueries({ queryKey: queryKeys.studioLink(runId) });
    });
    expect(await screen.findByRole('link', { name: 'Open Runtime diagnostics' })).toHaveProperty('href', 'https://studio.example.test/');
    expect(studio).toHaveBeenCalledTimes(4);
  });

  it('shows a clear successful outcome without unavailable terminal actions', async () => {
    vi.mocked(platformClient.getRun).mockResolvedValue({ ...run, status: 'succeeded' });
    mount(<RunDetailBody runId={runId} />);
    const outcome = (await screen.findByText('Run completed successfully')).closest('[role="status"]');
    expect(outcome).not.toBeNull();
    expect(outcome?.classList.contains('run-outcome--succeeded')).toBe(true);
    expect(screen.queryByRole('button', { name: 'Cancel run' })).toBeNull();
    expect(screen.queryByRole('button', { name: 'Open Runtime diagnostics' })).toBeNull();
    expect(screen.queryByRole('link', { name: 'Open Runtime diagnostics' })).toBeNull();
    expect(await screen.findByText('Studio disabled.')).toBeTruthy();
  });

  it('rejects outside return locations', () => {
    expect(safeRunsReturn('https://evil.example/runs')).toBe('/runs');
    expect(safeRunsReturn('//evil.example')).toBe('/runs');
    expect(safeRunsReturn('/runs/../other')).toBe('/runs');
    expect(safeRunsReturn('/runs?status=failed&cursor=opaque')).toBe('/runs?status=failed&cursor=opaque');
  });
});

describe('Forms and continuous resource workflow', () => {
  it('traps focus, supports Escape and restores the invoking button', async () => {
    function Fixture(): JSX.Element { const [open, setOpen] = useState(false); return <><button onClick={() => setOpen(true)}>Open</button>{open ? <Dialog title="Accessible form" onClose={() => setOpen(false)}><input aria-label="First input" /><button>Last action</button></Dialog> : null}</>; }
    mount(<Fixture />);
    const trigger = screen.getByRole('button', { name: 'Open' });
    await userEvent.click(trigger);
    expect(document.activeElement).toBe(screen.getByRole('textbox'));
    await userEvent.click(screen.getByRole('button', { name: 'Last action' }));
    await userEvent.tab();
    expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Close dialog' }));
    await userEvent.tab({ shift: true });
    expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Last action' }));
    await userEvent.keyboard('{Escape}');
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(document.activeElement).toBe(trigger);
  });

  it('retries an ambiguous submission with identical payload/key and blocks pending dismissal', async () => {
    let release!: (value: Run) => void;
    const create = vi.spyOn(platformClient, 'createRun').mockRejectedValueOnce(new Error('Response lost')).mockImplementationOnce(() => new Promise((resolve) => { release = resolve; }));
    const onClose = vi.fn();
    mount(<NewRunDialog initialDeploymentId={deploymentId} onClose={onClose} />);
    await waitFor(() => expect(screen.getByRole('button', { name: 'Submit run' })).toHaveProperty('disabled', false));
    await userEvent.click(screen.getByRole('button', { name: 'Submit run' }));
    await userEvent.click(await screen.findByRole('button', { name: 'Retry submission' }));
    await userEvent.keyboard('{Escape}');
    expect(onClose).not.toHaveBeenCalled();
    expect(create.mock.calls[0]).toEqual(create.mock.calls[1]);
    await act(async () => release(run));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
  });

  it('keeps Deployment selection available from the global Runs dialog', async () => {
    const otherDeploymentId = '20000000-0000-4000-8000-000000000002';
    const otherDeployment = { ...deployment, id: otherDeploymentId, name: 'Other Deployment' };
    vi.mocked(platformClient.listDeployments).mockResolvedValue({ items: [deployment, otherDeployment] });
    vi.mocked(platformClient.getDeployment).mockImplementation(async (id) => id === otherDeploymentId ? otherDeployment : deployment);
    mount(<NewRunDialog initialDeploymentId={deploymentId} onClose={vi.fn()} />);
    const selector = await screen.findByRole('combobox', { name: 'Deployment' });
    expect(await screen.findByRole('option', { name: deployment.name })).toBeTruthy();
    expect(screen.getByRole('option', { name: otherDeployment.name })).toBeTruthy();
    await userEvent.selectOptions(selector, otherDeploymentId);
    await waitFor(() => expect(platformClient.getDeployment).toHaveBeenCalledWith(otherDeploymentId));
    expect(selector).toHaveProperty('value', otherDeploymentId);
  });

  it('submits and retries a fixed Deployment with the exact frozen payload and operation key', async () => {
    const create = vi.spyOn(platformClient, 'createRun').mockRejectedValueOnce(new Error('Response lost')).mockResolvedValue(run);
    const onClose = vi.fn();
    const input = '{\n  "message": "  preserve input whitespace  ",\n  "quantity": 1.25\n}';
    mount(<NewRunDialog fixedDeploymentId={deploymentId} onClose={onClose} />);
    await waitFor(() => expect(screen.getByRole('button', { name: 'Submit run' })).toHaveProperty('disabled', false));
    const inputField = screen.getByRole('textbox', { name: /Input/ });
    fireEvent.change(inputField, { target: { value: input } });
    await userEvent.click(screen.getByRole('button', { name: 'Submit run' }));
    await screen.findByRole('button', { name: 'Retry submission' });
    expect(create.mock.calls[0]?.[0]).toEqual({ deploymentId, input: { message: '  preserve input whitespace  ', quantity: 1.25 } });
    cleanup();

    mount(<NewRunDialog fixedDeploymentId={deploymentId} onClose={onClose} />);
    expect(screen.queryByRole('combobox', { name: 'Deployment' })).toBeNull();
    await userEvent.click(await screen.findByRole('button', { name: 'Retry submission' }));
    await waitFor(() => expect(create).toHaveBeenCalledTimes(2));
    expect(create.mock.calls[1]).toEqual(create.mock.calls[0]);
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
  });

  it('fails closed when a fixed Deployment conflicts with an unresolved Run submission', async () => {
    const otherDeploymentId = '20000000-0000-4000-8000-000000000003';
    const otherDeployment = { ...deployment, id: otherDeploymentId, name: 'Fixed Deployment' };
    vi.mocked(platformClient.listDeployments).mockResolvedValue({ items: [deployment, otherDeployment] });
    vi.mocked(platformClient.getDeployment).mockImplementation(async (id) => id === otherDeploymentId ? otherDeployment : deployment);
    const create = vi.spyOn(platformClient, 'createRun').mockRejectedValueOnce(new Error('Response lost')).mockResolvedValue(run);

    mount(<NewRunDialog initialDeploymentId={deploymentId} onClose={vi.fn()} />);
    await waitFor(() => expect(screen.getByRole('button', { name: 'Submit run' })).toHaveProperty('disabled', false));
    await userEvent.click(screen.getByRole('button', { name: 'Submit run' }));
    await screen.findByRole('button', { name: 'Retry submission' });
    cleanup();
    vi.mocked(platformClient.listDeployments).mockClear();

    mount(<NewRunDialog fixedDeploymentId={otherDeploymentId} onClose={vi.fn()} />);
    expect(await screen.findByRole('alert')).toHaveProperty('textContent', 'Another Deployment has an unresolved Run submission. Retry it from Runs before starting a Run here.');
    expect(screen.queryByRole('combobox', { name: 'Deployment' })).toBeNull();
    const fixedDeployment = screen.getByLabelText('Deployment');
    expect(fixedDeployment).toHaveProperty('readOnly', true);
    await waitFor(() => expect(fixedDeployment).toHaveProperty('value', `${otherDeployment.name} (${otherDeploymentId})`));
    expect(platformClient.listDeployments).not.toHaveBeenCalled();
    expect(screen.getByRole('button', { name: 'Submit run' })).toHaveProperty('disabled', true);
    expect(create).toHaveBeenCalledTimes(1);
    cleanup();

    mount(<NewRunDialog onClose={vi.fn()} />);
    const unresolvedSelector = await screen.findByRole('combobox', { name: 'Deployment' });
    await waitFor(() => expect(unresolvedSelector).toHaveProperty('value', deploymentId));
    await userEvent.click(screen.getByRole('button', { name: 'Retry submission' }));
    await waitFor(() => expect(create).toHaveBeenCalledTimes(2));
    expect(create.mock.calls[0]).toEqual(create.mock.calls[1]);
  });

  it('preselects version with Agent names even when version labels match, then opens Deployment detail', async () => {
    const secondAgent = '40000000-0000-4000-8000-000000000002';
    const secondVersion = '50000000-0000-4000-8000-000000000002';
    vi.mocked(platformClient.listAgents).mockResolvedValue({ items: [{ id: agentId, name: 'First Agent', owner: 'team', createdAt: timestamp }, { id: secondAgent, name: 'Second Agent', owner: 'team', createdAt: timestamp }] });
    vi.spyOn(platformClient, 'listAgentVersions').mockImplementation(async (id) => ({ items: [{ id: id === agentId ? versionId : secondVersion, agentId: id, version: '1.0.0', artifactUri: 'preset://example', digest: `sha256:${'a'.repeat(64)}`, manifest: {}, createdAt: timestamp }] }));
    const create = vi.spyOn(platformClient, 'createDeployment').mockResolvedValue({ id: deploymentId, name: deployment.name, activeRevisionId: revisionId, createdAt: timestamp });
    const { router } = mount(<DeploymentsPage />, `/runs?new=1&versionId=${secondVersion}`);
    await screen.findByRole('dialog');
    expect(screen.getByLabelText('Agent Version')).toHaveProperty('value', secondVersion);
    expect(screen.getByRole('option', { name: 'First Agent / 1.0.0' })).toBeTruthy();
    expect(screen.getByRole('option', { name: 'Second Agent / 1.0.0' })).toBeTruthy();
    await userEvent.type(screen.getByLabelText('Name'), 'Example Deployment');
    await userEvent.click(screen.getByRole('button', { name: 'Create deployment' }));
    await waitFor(() => expect(create).toHaveBeenCalledWith(expect.objectContaining({ agentVersionId: secondVersion })));
    await waitFor(() => expect(router.state.location.pathname).toBe(`/deployments/${deploymentId}`));
    vi.mocked(platformClient.listDeployments).mockClear();
    await userEvent.click(await screen.findByRole('button', { name: 'New run' }));
    expect(screen.queryByRole('combobox', { name: 'Deployment' })).toBeNull();
    expect(screen.getByLabelText('Deployment')).toHaveProperty('readOnly', true);
    expect(screen.getByLabelText('Deployment')).toHaveProperty('value', `${deployment.name} (${deploymentId})`);
    expect(platformClient.listDeployments).not.toHaveBeenCalled();
  });
});
