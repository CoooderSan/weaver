// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, render, screen, within } from '@testing-library/react';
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
    }), 'succeeded', { invokerId, invokerSubject: 'renamed-bot' });
    mount();

    const panel = await screen.findByTestId('key-call-state');
    expect(screen.queryByTestId('call-chain')).toBeNull();
    expect(callerValue(panel)).toBe(`renamed-bot ${invokerId}`);
    const authorization = screen.getByText('Authorization passed');
    const execution = screen.getByText('Runtime execution');
    expect(authorization.compareDocumentPosition(execution) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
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

  it('shows authorization denial and keeps raw platform events folded', async () => {
    mockRun('failed', keyEvents({ decision: 'deny', reason: 'not-bound', boundDeploymentIds: [], deniedEvent: true }), 'denied');
    const getStudio = vi.spyOn(platformClient, 'getStudioLink');
    mount();

    const panel = await screen.findByTestId('key-call-state');
    expect(outcomeValue(panel)).toBe('No access');
    expect(topStatus()).toBe('No access');
    expect(topStatus()).not.toBe('failed');
    expect(callerValue(panel)).toBe(`billing-bot ${invokerId}`);
    expect(screen.queryByTestId('call-chain')).toBeNull();
    await userEvent.selectOptions(screen.getByTestId('language-select'), 'zh-CN');
    expect(outcomeValue(panel)).toBe('无权限');
    expect(topStatus()).toBe('无权限');
    expect(screen.getByText('鉴权拒绝')).toBeTruthy();
    expect(screen.getByText('Weaver · 未派发')).toBeTruthy();
    const troubleshooting = screen.getByText('平台原始事件（排障）');
    const inspector = troubleshooting.closest('details');
    expect(inspector?.open).toBe(false);
    await userEvent.click(troubleshooting);
    expect(inspector?.open).toBe(true);
    const rawEvents = inspector?.querySelector('pre')?.textContent ?? '';
    expect(rawEvents).toContain('invocation.authorization.denied');
    expect(rawEvents).not.toContain('run.started');
    expect(screen.queryByText('run started')).toBeNull();
    expect(screen.queryByText('Runtime Studio')).toBeNull();
    expect(screen.queryByText('等待中')).toBeNull();
    expect(screen.queryByText('Runtime 执行')).toBeNull();
    expect(document.querySelector('.pending-result')).toBeNull();
    expect(getStudio).not.toHaveBeenCalled();
    expect(topStatus()).not.toBe('失败');
    expect(callerValue(panel)).toBe(`billing-bot ${invokerId}`);
    expect(panel.textContent).not.toContain('调用 Key');
  });

  it('shows failed only after auth passed', async () => {
    mockRun('failed', [], 'failed');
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
    mockRun('running', [], 'pending');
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

  it('shows caller and failure for a Run cancelled before dispatch', async () => {
    mockRun('cancelled', [], 'failed');
    mount();

    const panel = await screen.findByTestId('key-call-state');
    expect(callerValue(panel)).toBe(`billing-bot ${invokerId}`);
    expect(outcomeValue(panel)).toBe('failed');
    expect(topStatus()).toBe('failed');
    expect(screen.getByText('Authorization passed')).toBeTruthy();
    expect(await screen.findByText('No events recorded')).toBeTruthy();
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

  it('shows an unattributed denial with no caller before events load', async () => {
    mockRun('failed', [], 'denied', null);
    vi.spyOn(platformClient, 'listRunEvents').mockImplementation(() => new Promise(() => {}));
    mount();

    const panel = await screen.findByTestId('key-call-state');
    expect(callerValue(panel)).toBe('');
    expect(topStatus()).toBe('No access');
    expect(screen.getByText('Authorization denied')).toBeTruthy();
    expect(screen.queryByTestId('call-chain')).toBeNull();
  });

  it('keeps the caller and outcome when events fail to load', async () => {
    mockRun('succeeded', [], 'succeeded');
    vi.spyOn(platformClient, 'listRunEvents').mockRejectedValue(new Error('events unavailable'));
    mount();

    expect(await screen.findByText('events unavailable')).toBeTruthy();
    const panel = screen.getByTestId('key-call-state');
    expect(callerValue(panel)).toBe(`billing-bot ${invokerId}`);
    expect(topStatus()).toBe('succeeded');
    expect(screen.queryByTestId('call-chain')).toBeNull();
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

function mockRun(
  status: RunStatus,
  events: RunEvent[],
  outcome?: Run['keyCallOutcome'],
  caller: Run['keyCaller'] | null = { invokerId, invokerSubject: 'billing-bot' },
): void {
  const run: Run = {
    id: runId,
    deploymentRevisionId: deploymentId,
    agentVersionId: deploymentId,
    runtimeId: deploymentId,
    sessionId: null,
    status,
    ...(outcome === undefined ? {} : { keyCallOutcome: outcome }),
    ...(outcome === undefined || caller == null ? {} : { keyCaller: caller }),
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
      ...(scope.decision === 'deny' ? { admission: 'denied' } : {}),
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
