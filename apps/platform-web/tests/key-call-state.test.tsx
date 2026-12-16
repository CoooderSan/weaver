// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { platformClient } from '../src/api/client';
import type { Run, RunEvent, RunStatus } from '../src/api/contracts';
import { I18nProvider, LanguageSelect } from '../src/i18n';
import { RunDetailBody } from '../src/pages/RunDetailPage';

const runId = '10000000-0000-4000-8000-000000000091';
const invokerId = '00000000-0000-4000-8000-0000000000bb';
const deploymentId = '10000000-0000-4000-8000-0000000000aa';
const timestamp = '2026-12-16T00:00:00Z';

beforeEach(() => {
  window.localStorage.clear();
  vi.spyOn(navigator, 'language', 'get').mockReturnValue('en-US');
});

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  window.localStorage.clear();
});

describe('key-initiated run three-state', () => {
  it('shows the current alias and id, hides the call chain, and keeps a tool denial as success', async () => {
    mockRun('succeeded', keyEvents({
      decision: 'allow',
      reason: 'bound',
      boundDeploymentIds: [deploymentId],
      toolDenied: true,
    }));
    vi.spyOn(platformClient, 'getInvoker').mockResolvedValue({
      id: invokerId,
      subject: 'renamed-bot',
      createdAt: timestamp,
      deploymentIds: [deploymentId],
    });
    mount();

    const panel = await screen.findByTestId('key-call-state');
    expect(screen.queryByTestId('call-chain')).toBeNull();
    await waitFor(() => expect(callerValue(panel)).toBe(`renamed-bot ${invokerId}`));
    expect(outcomeValue(panel)).toBe('succeeded');
    expect(topStatus()).toBe('succeeded');
    expect(panel.textContent).not.toContain('调用 Key');
    expect(panel.textContent).not.toContain('Call key');
    expect(screen.queryByRole('heading', { name: 'Call chain' })).toBeNull();

    await userEvent.selectOptions(screen.getByTestId('language-select'), 'zh-CN');
    expect(outcomeValue(panel)).toBe('成功');
    expect(topStatus()).toBe('成功');
    expect(within(panel).getByRole('heading', { name: '调用结果' })).toBeTruthy();
    expect(callerValue(panel)).toBe(`renamed-bot ${invokerId}`);
    expect(panel.textContent).not.toContain('调用 Key');
    expect(screen.queryByRole('heading', { name: '调用链' })).toBeNull();
    expect(screen.queryByTestId('call-chain')).toBeNull();
  });

  it('shows no access for an auth denial and does not open the call chain', async () => {
    mockRun('failed', keyEvents({ decision: 'deny', reason: 'not-bound', boundDeploymentIds: [], deniedEvent: true }));
    vi.spyOn(platformClient, 'getInvoker').mockResolvedValue({
      id: invokerId,
      subject: 'billing-bot',
      createdAt: timestamp,
      deploymentIds: [],
    });
    mount();

    const panel = await screen.findByTestId('key-call-state');
    expect(outcomeValue(panel)).toBe('No access');
    expect(topStatus()).toBe('No access');
    expect(topStatus()).not.toBe('failed');
    await waitFor(() => expect(callerValue(panel)).toBe(`billing-bot ${invokerId}`));
    expect(screen.queryByTestId('call-chain')).toBeNull();
    await userEvent.selectOptions(screen.getByTestId('language-select'), 'zh-CN');
    expect(outcomeValue(panel)).toBe('无权限');
    expect(topStatus()).toBe('无权限');
    expect(topStatus()).not.toBe('失败');
    expect(callerValue(panel)).toBe(`billing-bot ${invokerId}`);
    expect(panel.textContent).not.toContain('调用 Key');
  });

  it('shows failed only after auth passed', async () => {
    mockRun('failed', keyEvents({ decision: 'allow', reason: 'bound', boundDeploymentIds: [deploymentId] }));
    vi.spyOn(platformClient, 'getInvoker').mockResolvedValue({
      id: invokerId,
      subject: 'billing-bot',
      createdAt: timestamp,
      deploymentIds: [deploymentId],
    });
    mount();
    const failed = await screen.findByTestId('key-call-state');
    expect(outcomeValue(failed)).toBe('failed');
    expect(topStatus()).toBe('failed');
    expect(screen.queryByTestId('call-chain')).toBeNull();
    await userEvent.selectOptions(screen.getByTestId('language-select'), 'zh-CN');
    expect(outcomeValue(failed)).toBe('失败');
    expect(topStatus()).toBe('失败');
    expect(screen.queryByTestId('call-chain')).toBeNull();
  });

  it('keeps an in-flight key run on its own status instead of failed', async () => {
    mockRun('running', keyEvents({ decision: 'allow', reason: 'bound', boundDeploymentIds: [deploymentId] }));
    vi.spyOn(platformClient, 'getInvoker').mockResolvedValue({
      id: invokerId,
      subject: 'billing-bot',
      createdAt: timestamp,
      deploymentIds: [deploymentId],
    });
    mount();
    const pending = await screen.findByTestId('key-call-state');
    expect(outcomeValue(pending)).toBe('running');
    expect(outcomeValue(pending)).not.toBe('failed');
    expect(topStatus()).toBe('running');
    expect(topStatus()).not.toBe('failed');
    expect(screen.queryByTestId('call-chain')).toBeNull();
    await userEvent.selectOptions(screen.getByTestId('language-select'), 'zh-CN');
    expect(outcomeValue(pending)).toBe('运行中');
    expect(topStatus()).toBe('运行中');
    expect(outcomeValue(pending)).not.toBe('失败');
  });

  it('falls back to the event alias when the current key cannot be loaded', async () => {
    mockRun('succeeded', keyEvents({ decision: 'allow', reason: 'bound', boundDeploymentIds: [deploymentId] }));
    const getInvoker = vi.spyOn(platformClient, 'getInvoker').mockRejectedValue(new Error('offline'));
    mount();
    const panel = await screen.findByTestId('key-call-state');
    await waitFor(() => expect(getInvoker).toHaveBeenCalled());
    expect(callerValue(panel)).toBe(`old-alias ${invokerId}`);
    expect(outcomeValue(panel)).toBe('succeeded');
    expect(screen.queryByText('offline')).toBeNull();
    expect(screen.queryByTestId('call-chain')).toBeNull();
  });

  it('keeps the call chain for a run this key did not start', async () => {
    mockRun('succeeded', [{
      runId,
      sessionId: 'session-console',
      cursor: 0,
      type: 'custom.event',
      occurredAt: timestamp,
      payload: { title: 'console' },
    }]);
    const getInvoker = vi.spyOn(platformClient, 'getInvoker');
    mount();
    expect(await screen.findByTestId('call-chain')).toBeTruthy();
    expect(screen.queryByTestId('key-call-state')).toBeNull();
    expect(screen.getByRole('heading', { name: 'Call chain' })).toBeTruthy();
    expect(topStatus()).toBe('succeeded');
    expect(document.querySelector('[data-testid="run-status"] .status--succeeded')).toBeTruthy();
    expect(getInvoker).not.toHaveBeenCalled();
  });

  it('does not show the call chain while events are still loading', async () => {
    mockRun('failed', []);
    const pending: Array<(value: { events: RunEvent[] }) => void> = [];
    vi.spyOn(platformClient, 'listRunEvents').mockImplementation(
      () => new Promise((resolve) => { pending.push(resolve); }),
    );
    mount();
    await screen.findByTestId('run-status');
    expect(screen.queryByTestId('call-chain')).toBeNull();
    expect(screen.queryByRole('heading', { name: 'Call chain' })).toBeNull();
    expect(screen.queryByTestId('key-call-state')).toBeNull();
    for (const resolve of pending) {
      resolve({ events: keyEvents({ decision: 'deny', reason: 'invalid-credential', boundDeploymentIds: [], deniedEvent: true }) });
    }
    expect(await screen.findByTestId('key-call-state')).toBeTruthy();
    expect(screen.queryByTestId('call-chain')).toBeNull();
    expect(topStatus()).toBe('No access');
  });

  it('does not leave the call chain up when events fail to load', async () => {
    mockRun('failed', []);
    vi.spyOn(platformClient, 'listRunEvents').mockRejectedValue(new Error('events unavailable'));
    mount();
    expect(await screen.findByRole('alert')).toBeTruthy();
    expect(screen.queryByTestId('call-chain')).toBeNull();
    expect(screen.queryByRole('heading', { name: 'Call chain' })).toBeNull();
    expect(screen.queryByTestId('key-call-state')).toBeNull();
  });
});

function mount(): { unmount: () => void } {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  const view = render(
    <I18nProvider>
      <QueryClientProvider client={client}>
        <MemoryRouter>
          <LanguageSelect />
          <RunDetailBody runId={runId} />
        </MemoryRouter>
      </QueryClientProvider>
    </I18nProvider>,
  );
  return { unmount: view.unmount };
}

function mockRun(status: RunStatus, events: RunEvent[]): void {
  const run: Run = {
    id: runId,
    deploymentRevisionId: deploymentId,
    agentVersionId: deploymentId,
    runtimeId: deploymentId,
    sessionId: null,
    status,
    input: {},
    result: null,
    createdAt: timestamp,
    updatedAt: timestamp,
  };
  vi.spyOn(platformClient, 'getRun').mockResolvedValue(run);
  vi.spyOn(platformClient, 'listRunEvents').mockResolvedValue({ events });
  vi.spyOn(platformClient, 'getRunLineage').mockResolvedValue({
    ...run,
    agentId: deploymentId,
    agentName: 'Hello',
    version: 'v1',
    deploymentId,
    deploymentName: 'hello-world',
    revision: 1,
    runtimeName: 'Runtime',
  });
}

function keyEvents(scope: {
  readonly decision: 'allow' | 'deny';
  readonly reason: string;
  readonly boundDeploymentIds: readonly string[];
  readonly toolDenied?: boolean;
  readonly deniedEvent?: boolean;
}): RunEvent[] {
  const events: RunEvent[] = [{
    runId,
    sessionId: scope.decision === 'deny' ? `weaver-denied-${runId}` : 'session-key',
    cursor: 0,
    type: 'run.started',
    occurredAt: timestamp,
    payload: {
      caller: {
        schemaVersion: 'weaver.run-caller.v1',
        invokerId,
        invokerSubject: 'old-alias',
        entry: 'by-id',
        authorization: {
          schemaVersion: 'weaver.invocation-authorization-scope.v1',
          decision: scope.decision,
          reason: scope.reason,
          targetDeploymentId: deploymentId,
          boundDeploymentIds: [...scope.boundDeploymentIds],
        },
      },
    },
  }];
  if (scope.deniedEvent) {
    events.push({
      runId,
      sessionId: `weaver-denied-${runId}`,
      cursor: 1,
      type: 'invocation.authorization.denied',
      occurredAt: timestamp,
      payload: { decision: 'deny', matched: { reason: scope.reason } },
    });
  }
  if (scope.toolDenied) {
    events.push({
      runId,
      sessionId: 'session-key',
      cursor: 1,
      type: 'tool.authorization.denied',
      occurredAt: timestamp,
      payload: { toolName: 'allowed_tool', decision: 'deny', matched: { reason: 'not-in-allowlist' } },
    });
  }
  return events;
}

function topStatus(): string {
  return screen.getByTestId('run-status').textContent ?? '';
}

function callerValue(panel: HTMLElement): string {
  const label = within(panel).queryByText('Caller') ?? within(panel).getByText('调用方');
  return label.parentElement?.querySelector('dd')?.textContent ?? '';
}

function outcomeValue(panel: HTMLElement): string {
  const label = within(panel).queryByText('Outcome') ?? within(panel).getByText('结果');
  return label.parentElement?.querySelector('dd')?.textContent ?? '';
}
