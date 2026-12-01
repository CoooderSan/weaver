// @vitest-environment jsdom
import { onlineManager, QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, cleanup, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, expect, it, vi } from 'vitest';
import { platformClient } from '../src/api/client';
import { RunsPage } from '../src/pages/RunsPage';
import { RuntimesPage } from '../src/pages/ResourcePages';
import { NetworkStatus } from '../src/components/NetworkStatus';
import { RunDetailBody } from '../src/pages/RunDetailPage';
import type { DeploymentCollection } from '../src/api/contracts';

afterEach(() => { cleanup(); onlineManager.setOnline(true); vi.restoreAllMocks(); });

it('URL resource filters retain their visible selection when catalog options arrive asynchronously', async () => {
  const id = '11111111-1111-4111-8111-111111111111';
  vi.spyOn(window, 'scrollTo').mockImplementation(() => undefined);
  vi.spyOn(platformClient, 'listAgents').mockResolvedValue({ items: [] });
  vi.spyOn(platformClient, 'listRuntimes').mockResolvedValue({ items: [] });
  let resolveDeployments!: (value: DeploymentCollection) => void;
  vi.spyOn(platformClient, 'listDeployments').mockReturnValue(new Promise(resolve => { resolveDeployments = resolve; }));
  vi.spyOn(platformClient, 'listRuns').mockResolvedValue({ items: [], nextCursor: null });
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(<QueryClientProvider client={client}><MemoryRouter initialEntries={[`/runs?deploymentId=${id}`]}><RunsPage /></MemoryRouter></QueryClientProvider>);
  expect(screen.getByLabelText('Deployment')).toHaveProperty('value', id);
  act(() => resolveDeployments({ items: [{ id, name: 'Async binding', activeRevisionId: id, createdAt: '2026-09-05T00:00:00Z' }] }));
  expect(await screen.findByRole('option', { name: 'Async binding' })).toHaveProperty('selected', true);
  expect(screen.getByLabelText('Deployment')).toHaveProperty('value', id);
});

it('terminal executions without events are not described as waiting for the Runtime', async () => {
  const id = '11111111-1111-4111-8111-111111111111';
  vi.spyOn(platformClient, 'getRun').mockResolvedValue({ id, deploymentRevisionId: id, agentVersionId: id, runtimeId: id, sessionId: null, status: 'cancelled', input: {}, result: null, createdAt: '2026-09-05T00:00:00Z', updatedAt: '2026-09-05T00:00:00Z' });
  vi.spyOn(platformClient, 'listRunEvents').mockResolvedValue({ events: [] });
  vi.spyOn(platformClient, 'getRunLineage').mockResolvedValue({ id, deploymentRevisionId: id, agentVersionId: id, runtimeId: id, agentId: id, agentName: 'Generic', version: 'v1', deploymentId: id, deploymentName: 'Sample', revision: 1, runtimeName: 'Runtime', status: 'cancelled', createdAt: '2026-09-05T00:00:00Z', updatedAt: '2026-09-05T00:00:00Z' });
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(<QueryClientProvider client={client}><MemoryRouter><RunDetailBody runId={id} /></MemoryRouter></QueryClientProvider>);
  expect(await screen.findByText('No events recorded')).toBeTruthy();
  expect(screen.queryByText('Waiting for Runtime')).toBeNull();
});

it('renders Weaver object receipts as inspectable evidence instead of broken links', async () => {
  const id = '11111111-1111-4111-8111-111111111111';
  const digest = 'sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa';
  const reportUrl = 'https://outline.example.test/doc/incident-report';
  vi.spyOn(platformClient, 'getRun').mockResolvedValue({
    id, deploymentRevisionId: id, agentVersionId: id, runtimeId: id, sessionId: 'weaver-session', status: 'succeeded', input: {},
    result: {
      runId: id, sessionId: 'weaver-session', outcome: 'succeeded', completedAt: '2026-09-05T00:00:00Z', summary: 'Ops report published',
      output: { evidence: 'verified' }, artifacts: [
        { name: 'ops-report.json', uri: `weaver-object:${digest}`, mediaType: 'application/json', digest },
        { name: 'outline-publication-receipt.json', uri: `weaver-object:${digest}`, mediaType: 'application/json', digest },
      ],
    }, createdAt: '2026-09-05T00:00:00Z', updatedAt: '2026-09-05T00:00:00Z',
  });
  vi.spyOn(platformClient, 'listRunEvents').mockResolvedValue({ events: [{
    runId: id, sessionId: 'weaver-session', cursor: 0, type: 'ops.outline.published', occurredAt: '2026-09-05T00:00:00Z',
    payload: { schemaVersion: 'weaver.development-pi-ops-outline-publication.v1', reportDigest: digest, receipt: { verified: true, resourceId: 'outline-document-1', resourceUrl: reportUrl } },
  }] });
  vi.spyOn(platformClient, 'getRunLineage').mockResolvedValue({ id, deploymentRevisionId: id, agentVersionId: id, runtimeId: id, agentId: id, agentName: 'Pi Ops', version: 'development', deploymentId: id, deploymentName: 'Pi Ops', revision: 1, runtimeName: 'Pi Runtime', status: 'succeeded', createdAt: '2026-09-05T00:00:00Z', updatedAt: '2026-09-05T00:00:00Z' });
  vi.spyOn(platformClient, 'getStudioLink').mockResolvedValue({ available: false, directNavigation: false, sessionId: 'weaver-session', reason: 'disabled' });
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(<QueryClientProvider client={client}><MemoryRouter><RunDetailBody runId={id} /></MemoryRouter></QueryClientProvider>);
  expect(await screen.findByText('outline-publication-receipt.json')).toBeTruthy();
  expect(screen.getAllByText(digest).length).toBeGreaterThan(0);
  expect(screen.queryByRole('link', { name: 'outline-publication-receipt.json' })).toBeNull();
  expect(screen.getByRole('link', { name: /Open incident report/ })).toHaveProperty('href', reportUrl);
  expect(screen.getByText('outline-document-1')).toBeTruthy();
  expect(screen.getByText('Execution evidence')).toBeTruthy();
  expect(screen.getByText('Normalized events').parentElement?.textContent).toContain('1');
  expect(screen.getByText('Durable artifacts').parentElement?.textContent).toContain('2');
});

it('does not render an insecure Outline publication URL from a durable event', async () => {
  const id = '11111111-1111-4111-8111-111111111111';
  const digest = 'sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa';
  vi.spyOn(platformClient, 'getRun').mockResolvedValue({
    id, deploymentRevisionId: id, agentVersionId: id, runtimeId: id, sessionId: 'weaver-session', status: 'succeeded', input: {},
    result: { runId: id, sessionId: 'weaver-session', outcome: 'succeeded', completedAt: '2026-09-05T00:00:00Z', summary: 'Ops report published', output: {}, artifacts: [] },
    createdAt: '2026-09-05T00:00:00Z', updatedAt: '2026-09-05T00:00:00Z',
  });
  vi.spyOn(platformClient, 'listRunEvents').mockResolvedValue({ events: [{
    runId: id, sessionId: 'weaver-session', cursor: 0, type: 'ops.outline.published', occurredAt: '2026-09-05T00:00:00Z',
    payload: { schemaVersion: 'weaver.development-pi-ops-outline-publication.v1', reportDigest: digest, receipt: { verified: true, resourceId: 'outline-document-1', resourceUrl: 'http://outline.example.test/doc/incident-report' } },
  }] });
  vi.spyOn(platformClient, 'getRunLineage').mockResolvedValue({ id, deploymentRevisionId: id, agentVersionId: id, runtimeId: id, agentId: id, agentName: 'Pi Ops', version: 'development', deploymentId: id, deploymentName: 'Pi Ops', revision: 1, runtimeName: 'Pi Runtime', status: 'succeeded', createdAt: '2026-09-05T00:00:00Z', updatedAt: '2026-09-05T00:00:00Z' });
  vi.spyOn(platformClient, 'getStudioLink').mockResolvedValue({ available: false, directNavigation: false, sessionId: 'weaver-session', reason: 'disabled' });
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(<QueryClientProvider client={client}><MemoryRouter><RunDetailBody runId={id} /></MemoryRouter></QueryClientProvider>);
  expect(await screen.findByText('Run completed successfully')).toBeTruthy();
  expect(screen.queryByRole('link', { name: /Open incident report/ })).toBeNull();
});

it('paused offline history is labelled stale and reconnect resumes the server read', async () => {
  vi.spyOn(window, 'scrollTo').mockImplementation(() => undefined);
  vi.spyOn(platformClient, 'listAgents').mockResolvedValue({ items: [] });
  vi.spyOn(platformClient, 'listDeployments').mockResolvedValue({ items: [] });
  vi.spyOn(platformClient, 'listRuntimes').mockResolvedValue({ items: [] });
  const list = vi.spyOn(platformClient, 'listRuns').mockResolvedValue({ items: [], nextCursor: null });
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  onlineManager.setOnline(false);
  render(<QueryClientProvider client={client}><MemoryRouter><NetworkStatus /><RunsPage /></MemoryRouter></QueryClientProvider>);
  expect(screen.getByText(/Offline — updates are paused/)).toBeTruthy();
  expect(screen.getByText(/Offline — updates paused/)).toBeTruthy();
  expect(screen.queryByText(/Live updates/)).toBeNull();
  expect(list).not.toHaveBeenCalled();
  act(() => onlineManager.setOnline(true));
  expect(await screen.findByText(/Live updates/)).toBeTruthy();
  expect(list).toHaveBeenCalledTimes(1);
  expect(screen.queryByText(/Offline — updates are paused/)).toBeNull();
});

it('invalid filters cannot display or refresh a cached unfiltered catalog', async () => {
  vi.spyOn(window, 'scrollTo').mockImplementation(() => undefined);
  vi.spyOn(platformClient, 'listAgents').mockResolvedValue({ items: [] });
  vi.spyOn(platformClient, 'listDeployments').mockResolvedValue({ items: [] });
  vi.spyOn(platformClient, 'listRuntimes').mockResolvedValue({ items: [] });
  const list = vi.spyOn(platformClient, 'listRuns').mockResolvedValue({ items: [], nextCursor: null });
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  client.setQueryData(['runs', {}], { items: [], nextCursor: 'cached-next' });
  render(<QueryClientProvider client={client}><MemoryRouter initialEntries={['/runs?runId=invalid']}><RunsPage /></MemoryRouter></QueryClientProvider>);
  expect(await screen.findByRole('alert')).toHaveProperty('textContent', expect.stringContaining('Invalid filters'));
  expect(screen.queryByText('No runs in this view')).toBeNull();
  expect(screen.getByRole('button', { name: 'Next page' })).toHaveProperty('disabled', true);
  const refresh = screen.getByRole('button', { name: 'Refresh latest' });
  expect(refresh).toHaveProperty('disabled', true);
  await userEvent.click(refresh);
  expect(list).not.toHaveBeenCalled();
});

it('resource dialogs restore focus after their initially focused text input unmounts', async () => {
  vi.spyOn(platformClient, 'listRuntimes').mockResolvedValue({ items: [] });
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(<QueryClientProvider client={client}><MemoryRouter><RuntimesPage /></MemoryRouter></QueryClientProvider>);
  const trigger = screen.getByRole('button', { name: 'Register runtime' });
  await userEvent.click(trigger);
  expect(document.activeElement).toBe(screen.getByLabelText('Name'));
  await userEvent.keyboard('{Escape}');
  expect(screen.queryByRole('dialog')).toBeNull();
  expect(document.activeElement).toBe(trigger);
});
