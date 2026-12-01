// @vitest-environment jsdom
import { QueryClient, QueryClientProvider, onlineManager } from '@tanstack/react-query';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { platformClient } from '../src/api/client';
import { ErrorState, LoadingState } from '../src/components/States';
import { NetworkStatus } from '../src/components/NetworkStatus';
import { StatusBadge } from '../src/components/StatusBadge';
import { I18nProvider, LanguageSelect, initialLocale, localeDate, localeStorageKey, translate } from '../src/i18n';
import { messages, type MessageKey } from '../src/i18n/catalog';
import { RunsPage, NewRunDialog } from '../src/pages/RunsPage';
import { RunDetailBody } from '../src/pages/RunDetailPage';
import { AgentsPage, CreateVersionDialog } from '../src/pages/ResourcePages';
import type { AgentDefinition, DeploymentDetail, Run, RunSummary } from '../src/api/contracts';

const deploymentId = '20000000-0000-4000-8000-000000000091';
const timestamp = '2026-09-05T00:00:00Z';
const agent: AgentDefinition = { id: '40000000-0000-4000-8000-000000000091', name: 'Runs', owner: 'Owner', createdAt: timestamp };
const deployment: DeploymentDetail = { id: deploymentId, name: 'Deployment', activeRevisionId: '30000000-0000-4000-8000-000000000091', createdAt: timestamp, agentId: agent.id, agentName: agent.name, agentVersionId: '50000000-0000-4000-8000-000000000091', version: '1.0.0', runtimeId: '60000000-0000-4000-8000-000000000091', runtimeName: 'Runtime', revision: 1, configuration: {}, configurationRedacted: false, admissionSource: 'legacy' };
const run: Run = { id: '10000000-0000-4000-8000-000000000091', deploymentRevisionId: deployment.activeRevisionId, runtimeId: deployment.runtimeId, agentVersionId: deployment.agentVersionId, status: 'running', sessionId: null, input: { prompt: 'Runs' }, createdAt: timestamp, updatedAt: timestamp };
const summary: RunSummary = { ...run, agentId: agent.id, agentName: agent.name, version: deployment.version, deploymentId, deploymentName: deployment.name, revision: 1, runtimeName: deployment.runtimeName };

beforeEach(() => {
  window.localStorage.clear();
  vi.spyOn(navigator, 'language', 'get').mockReturnValue('en-US');
  vi.spyOn(window, 'scrollTo').mockImplementation(() => undefined);
  vi.spyOn(platformClient, 'listAgents').mockResolvedValue({ items: [agent] });
  vi.spyOn(platformClient, 'listAgentVersions').mockResolvedValue({ items: [{ id: deployment.agentVersionId, agentId: agent.id, version: '1.0.0', artifactUri: 'preset://sample', digest: `sha256:${'a'.repeat(64)}`, manifest: {}, createdAt: timestamp }] });
  vi.spyOn(platformClient, 'listDeployments').mockResolvedValue({ items: [deployment] });
  vi.spyOn(platformClient, 'listRuntimes').mockResolvedValue({ items: [] });
  vi.spyOn(platformClient, 'getDeployment').mockResolvedValue(deployment);
  vi.spyOn(platformClient, 'listRuns').mockResolvedValue({ items: [summary], nextCursor: null });
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); onlineManager.setOnline(true); window.localStorage.clear(); });

function mount(page: JSX.Element, initial = '/runs'): { client: QueryClient; location: { current: string }; unmount: () => void } {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity }, mutations: { retry: false } } });
  const location = { current: '' };
  function Probe(): null { const value = useLocation(); location.current = value.pathname + value.search; return null; }
  const view = render(<I18nProvider><QueryClientProvider client={client}><MemoryRouter initialEntries={[initial]}><Probe /><LanguageSelect />{page}</MemoryRouter></QueryClientProvider></I18nProvider>);
  return { client, location, unmount: view.unmount };
}

async function switchTo(locale: 'en' | 'zh-CN', dialog?: HTMLElement): Promise<void> {
  const control = screen.getByTestId('language-select');
  if (dialog) {
    // Provider-reactivity contract, not a user interaction through the modal backdrop.
    expect(within(dialog).queryByTestId('language-select')).toBeNull();
    fireEvent.change(control, { target: { value: locale } });
  } else await userEvent.selectOptions(control, locale);
}

describe('locale catalog and preference boundary', () => {
  it('has complete nonempty catalogs and matching interpolation placeholders', () => {
    expect(Object.keys(messages.en).sort()).toEqual(Object.keys(messages['zh-CN']).sort());
    for (const key of Object.keys(messages.en) as MessageKey[]) {
      expect(translate('en', key).length).toBeGreaterThan(0);
      expect(translate('zh-CN', key).length).toBeGreaterThan(0);
      expect(messages.en[key].match(/\{\w+\}/g) ?? []).toEqual(messages['zh-CN'][key].match(/\{\w+\}/g) ?? []);
    }
    expect(translate('zh-CN', 'Run {id}', { id: 'abc' })).toBe('运行 abc');
  });

  it('detects Chinese, falls back to English, and prioritizes only valid saved preferences', () => {
    vi.spyOn(navigator, 'language', 'get').mockReturnValue('zh-TW');
    expect(initialLocale()).toBe('zh-CN');
    localStorage.setItem(localeStorageKey, 'unsupported');
    expect(initialLocale()).toBe('zh-CN');
    localStorage.setItem(localeStorageKey, 'en');
    expect(initialLocale()).toBe('en');
    localStorage.removeItem(localeStorageKey);
    vi.spyOn(navigator, 'language', 'get').mockReturnValue('fr-FR');
    expect(initialLocale()).toBe('en');
  });

  it('persists explicit choice across remounts without persisting browser defaults', async () => {
    const view = mount(<LoadingState />);
    expect(localStorage.length).toBe(0);
    await switchTo('zh-CN');
    expect(document.documentElement.lang).toBe('zh-CN');
    expect(screen.getByText('正在加载数据')).toBeTruthy();
    expect(localStorage.getItem(localeStorageKey)).toBe('zh-CN');
    view.unmount();
    mount(<LoadingState />);
    expect(screen.getByText('正在加载数据')).toBeTruthy();
  });

  it('works when both storage reads and writes are denied', async () => {
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => { throw new DOMException('denied', 'SecurityError'); });
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new DOMException('denied', 'SecurityError'); });
    mount(<LoadingState />);
    await switchTo('zh-CN');
    expect(screen.getByText('正在加载数据')).toBeTruthy();
    await switchTo('en');
    expect(screen.getByText('Loading data')).toBeTruthy();
  });

  it('formats dates by selected locale but preserves invalid/raw values', () => {
    expect(localeDate('en', timestamp)).not.toBe(localeDate('zh-CN', timestamp));
    expect(localeDate('zh-CN', 'raw-time')).toBe('raw-time');
  });
});

describe('reactive UI localization without execution changes', () => {
  it('changes state/error copy while preserving raw technical details', async () => {
    mount(<><StatusBadge status="failed" /><ErrorState error={new Error('Input must be valid JSON.')} /><ErrorState error={new Error('Raw backend detail: Runs')} /><NetworkStatus /></>);
    act(() => onlineManager.setOnline(false));
    await switchTo('zh-CN');
    expect(screen.getByText('失败')).toBeTruthy();
    expect(screen.getByText('输入必须是有效的 JSON。')).toBeTruthy();
    expect(screen.queryByText('Input must be valid JSON.')).toBeNull();
    expect(screen.getByText('Raw backend detail: Runs')).toBeTruthy();
    expect(screen.getByText('技术详情')).toBeTruthy();
    expect(screen.getByText(/已离线 — 更新已暂停/)).toBeTruthy();
  });

  it('keeps URL, unsaved filters, query keys and enum values unchanged on switch', async () => {
    const { client, location } = mount(<RunsPage />, '/runs?status=running&limit=10&cursor=opaque');
    await screen.findByRole('link', { name: /Runs.*1.0.0.*Deployment/ });
    const keys = client.getQueryCache().getAll().map((query) => query.queryHash);
    await userEvent.type(screen.getByLabelText('Run ID'), 'unsaved');
    await switchTo('zh-CN');
    expect(location.current).toBe('/runs?status=running&limit=10&cursor=opaque');
    expect(screen.getByLabelText('运行 ID')).toHaveProperty('value', 'unsaved');
    expect(screen.getByLabelText('状态')).toHaveProperty('value', 'running');
    expect(screen.getByRole('option', { name: '成功' })).toHaveProperty('value', 'succeeded');
    expect(screen.getByRole('option', { name: '全部部署' })).toHaveProperty('value', '');
    expect(client.getQueryCache().getAll().map((query) => query.queryHash)).toEqual(keys);
    expect(platformClient.listRuns).toHaveBeenCalledTimes(1);
    expect(screen.getByRole('link', { name: /Runs.*1.0.0.*Deployment/ })).toBeTruthy();
  });

  it('preserves open form input and localizes already-displayed validation', async () => {
    mount(<AgentsPage />);
    await userEvent.click(await screen.findByRole('button', { name: 'Register agent' }));
    const dialog = screen.getByRole('dialog');
    await userEvent.type(within(dialog).getByLabelText('Name'), 'Original Agent 输入');
    await userEvent.click(within(dialog).getByRole('button', { name: 'Register agent' }));
    expect(within(dialog).getByText('Owner is required.')).toBeTruthy();
    await switchTo('zh-CN', dialog);
    expect(screen.getByRole('dialog')).toBe(dialog);
    expect(within(dialog).getByLabelText('名称')).toHaveProperty('value', 'Original Agent 输入');
    expect(within(dialog).getByText('请填写负责人。')).toBeTruthy();
    expect(within(dialog).queryByText('Owner is required.')).toBeNull();
    expect(within(dialog).getByRole('button', { name: '关闭对话框' })).toBeTruthy();
  });

  it('does not expose the retired legacy artifact registration flow', async () => {
    mount(<CreateVersionDialog agents={[agent]} initialAgentId={agent.id} onClose={() => undefined} />);
    await screen.findByRole('dialog');
    expect(screen.queryByText('Advanced compatibility')).toBeNull();
    expect(screen.queryByRole('button', { name: 'Register legacy artifact' })).toBeNull();
  });

  it('preserves ambiguous Run payload/key across language changes and pending request', async () => {
    let finish!: (value: Run) => void;
    const create = vi.spyOn(platformClient, 'createRun').mockRejectedValueOnce(new Error('Response lost')).mockImplementationOnce(() => new Promise((resolve) => { finish = resolve; }));
    const close = vi.fn();
    mount(<NewRunDialog initialDeploymentId={deploymentId} onClose={close} />);
    const dialog = screen.getByRole('dialog');
    await waitFor(() => expect(within(dialog).getByRole('button', { name: 'Submit run' })).toHaveProperty('disabled', false));
    fireEvent.change(within(dialog).getByLabelText('Input JSON'), { target: { value: '{"prompt":"Original 你好"}' } });
    await userEvent.click(within(dialog).getByRole('button', { name: 'Submit run' }));
    await within(dialog).findByRole('button', { name: 'Retry submission' });
    await switchTo('zh-CN', dialog);
    expect(create).toHaveBeenCalledTimes(1);
    expect(within(dialog).getByLabelText('输入 JSON')).toHaveProperty('value', '{"prompt":"Original 你好"}');
    await userEvent.click(within(dialog).getByRole('button', { name: '重试提交' }));
    await switchTo('en', dialog);
    expect(create.mock.calls[0]).toEqual(create.mock.calls[1]);
    expect(create).toHaveBeenCalledTimes(2);
    expect(within(dialog).getByRole('button', { name: 'Submitting…' })).toHaveProperty('disabled', true);
    await userEvent.keyboard('{Escape}');
    expect(close).not.toHaveBeenCalled();
    await act(async () => finish(run));
    await waitFor(() => expect(close).toHaveBeenCalledTimes(1));
  });

  it('localizes terminal inspection and Studio explanations, preserving model and event data', async () => {
    const data = { title: 'Runs', note: 'Input must be valid JSON.' };
    vi.spyOn(platformClient, 'getRun').mockResolvedValue({ ...run, status: 'succeeded', sessionId: 'session-raw', input: data, result: { runId: run.id, sessionId: 'session-raw', outcome: 'succeeded', summary: 'Original model summary 你好', output: data, completedAt: timestamp, artifacts: [] } });
    vi.spyOn(platformClient, 'getRunLineage').mockResolvedValue(summary);
    vi.spyOn(platformClient, 'listRunEvents').mockResolvedValue({ events: [{ runId: run.id, sessionId: 'session-raw', cursor: 0, type: 'custom.event', occurredAt: timestamp, payload: data }] });
    vi.spyOn(platformClient, 'getStudioLink').mockResolvedValue({ available: true, sessionId: 'session-raw', url: 'http://localhost:3000', directNavigation: false });
    mount(<RunDetailBody runId={run.id} />);
    await screen.findByText('Original model summary 你好');
    await switchTo('zh-CN');
    expect(screen.getByRole('heading', { name: '运行标识' })).toBeTruthy();
    expect(screen.getByRole('heading', { name: '输入快照' })).toBeTruthy();
    expect(screen.queryByRole('button', { name: '取消运行' })).toBeNull();
    expect(screen.getByText('运行已成功完成')).toBeTruthy();
    expect(screen.getByText('运行时已进入成功终态。请在事件和已连接系统中查看 Agent 输出。')).toBeTruthy();
    expect(screen.getByRole('link', { name: '打开 Runtime 诊断' })).toHaveProperty('href', 'http://localhost:3000/');
    expect(screen.getByText('当前 Runtime 版本不支持直达指定 Session，请在 Runtime 诊断中使用上方的 Session ID。')).toBeTruthy();
    expect(screen.getByText('Original model summary 你好')).toBeTruthy();
    await userEvent.click(screen.getByText('检查事件 #0'));
    for (const node of document.querySelectorAll('.json-block')) expect(node.textContent).toContain('Input must be valid JSON.');
    expect(platformClient.getRun).toHaveBeenCalledTimes(1);
    expect(platformClient.listRunEvents).toHaveBeenCalledTimes(1);
  });
});
