// @vitest-environment jsdom
import { onlineManager, QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { Runtime } from '../src/api/contracts';
import { platformClient } from '../src/api/client';
import { queryKeys } from '../src/api/query-keys';
import { runtimeHealthState } from '../src/components/RuntimeHealth';
import { I18nProvider, LanguageSelect, localeStorageKey } from '../src/i18n';
import { RuntimeDetailPage } from '../src/pages/ResourceDetailPages';
import { RuntimesPage } from '../src/pages/ResourcePages';

const timestamp = '2026-09-06T00:00:00.000Z';
const now = Date.parse(timestamp);
const runtime: Runtime = { id: '11111111-1111-4111-8111-111111111111', name: 'Resident Runtime', endpoint: 'http://localhost:8091', adapterVersion: '1', capabilities: ['runs.submit'], studio: { enabled: false, sessionDeepLink: 'none' }, health: 'healthy', lastHeartbeatAt: timestamp, createdAt: timestamp, deploymentAdmission: 'version-dependent' };
const clients: QueryClient[] = [];

afterEach(() => {
  cleanup();
  clients.splice(0).forEach((client) => client.clear());
  onlineManager.setOnline(true);
  localStorage.clear();
  vi.useRealTimers();
  vi.restoreAllMocks();
});

describe('Runtime heartbeat observation', () => {
  it('requires a recent valid heartbeat before reporting online', () => {
    expect(runtimeHealthState(runtime, now)).toBe('online');
    expect(runtimeHealthState(runtime, now + 30_000)).toBe('online');
    expect(runtimeHealthState(runtime, now + 30_001)).toBe('stale');
    expect(runtimeHealthState({ health: 'healthy' }, now)).toBe('unknown');
    expect(runtimeHealthState({ ...runtime, lastHeartbeatAt: 'invalid' }, now)).toBe('unknown');
    expect(runtimeHealthState(runtime, now - 1)).toBe('unknown');
    expect(runtimeHealthState(runtime, now, false)).toBe('stale');
    for (const health of ['offline', 'degraded', 'unknown'] as const) {
      expect(runtimeHealthState({ ...runtime, health }, now)).toBe(health);
      expect(runtimeHealthState({ ...runtime, health }, now + 30_001)).toBe('stale');
    }
  });

  it('ages identical cached responses and restores online after a new heartbeat', async () => {
    vi.useFakeTimers(); vi.setSystemTime(now);
    let observed = runtime;
    const list = vi.spyOn(platformClient, 'listRuntimes').mockImplementation(async () => ({ items: [observed] }));
    renderRuntimePage(false);
    expect(screen.getByText('online')).toBeTruthy();
    await act(() => vi.advanceTimersByTimeAsync(32_000));
    expect(screen.getByText('stale')).toBeTruthy();
    expect(screen.queryByText('online')).toBeNull();
    expect(list.mock.calls.length).toBeGreaterThan(1);
    observed = { ...runtime, lastHeartbeatAt: new Date(Date.now()).toISOString() };
    await act(() => vi.advanceTimersByTimeAsync(2_000));
    expect(screen.getByText('online')).toBeTruthy();
    const card = screen.getByText('Online runtimes').closest('.metric-card');
    expect(card?.querySelector('strong')?.textContent).toBe('1');
  });

  it('does not count cached healthy state as online while the browser is offline', async () => {
    vi.useFakeTimers(); vi.setSystemTime(now);
    vi.spyOn(platformClient, 'listRuntimes').mockResolvedValue({ items: [runtime] });
    renderRuntimePage(false);
    act(() => onlineManager.setOnline(false));
    expect(screen.getByText('stale')).toBeTruthy();
    expect(screen.getByText(/Runtime updates unavailable/)).toBeTruthy();
    expect(screen.getByText('Online runtimes').closest('.metric-card')?.querySelector('strong')?.textContent).toBe('0');
    act(() => onlineManager.setOnline(true));
    await act(() => vi.advanceTimersByTimeAsync(10));
    expect(screen.getByText('online')).toBeTruthy();
  });

  it('shows read failures without a misleading online count', async () => {
    vi.useFakeTimers(); vi.setSystemTime(now);
    vi.spyOn(platformClient, 'listRuntimes').mockRejectedValue(new Error('API unavailable'));
    renderRuntimePage(false);
    await act(() => vi.advanceTimersByTimeAsync(2_010));
    expect(screen.getByText('API unavailable')).toBeTruthy();
    expect(screen.getByText(/Runtime updates unavailable/)).toBeTruthy();
    expect(screen.getByText('Online runtimes').closest('.metric-card')?.querySelector('strong')?.textContent).toBe('0');
    expect(screen.queryByText('online')).toBeNull();
  });

  it('keeps heartbeat detail and availability bilingual without changing route identity', () => {
    vi.useFakeTimers(); vi.setSystemTime(now);
    vi.spyOn(platformClient, 'getRuntime').mockResolvedValue(runtime);
    vi.spyOn(platformClient, 'listDeployments').mockResolvedValue({ items: [] });
    renderRuntimePage(true);
    expect(screen.getByText('online')).toBeTruthy();
    expect(screen.getByText(/Last heartbeat:/)).toBeTruthy();
    fireEvent.change(screen.getByTestId('language-select'), { target: { value: 'zh-CN' } });
    expect(screen.getByText('在线')).toBeTruthy();
    expect(screen.getByText('运行时可用状态')).toBeTruthy();
    expect(screen.getByText(/最近心跳：/)).toBeTruthy();
    expect(screen.getByRole('heading', { name: runtime.name })).toBeTruthy();
    expect(screen.getByRole('link', { name: '查看运行记录' }).getAttribute('href')).toBe(`/runs?runtimeId=${runtime.id}`);
    act(() => onlineManager.setOnline(false));
    expect(screen.getByText('已过期')).toBeTruthy();
    expect(screen.getByText(/运行时更新不可用/)).toBeTruthy();
    fireEvent.change(screen.getByTestId('language-select'), { target: { value: 'en' } });
    expect(screen.getByText('stale')).toBeTruthy();
  });

  it('distinguishes missing heartbeat from a recent explicit offline report', async () => {
    vi.useFakeTimers(); vi.setSystemTime(now);
    const { lastHeartbeatAt: _lastHeartbeatAt, ...withoutHeartbeat } = runtime;
    const offline = { ...runtime, id: '22222222-2222-4222-8222-222222222222', name: 'Stopped Runtime', health: 'offline' as const };
    vi.spyOn(platformClient, 'listRuntimes').mockResolvedValue({ items: [withoutHeartbeat, offline] });
    const client = renderRuntimePage(false);
    act(() => client.setQueryData(queryKeys.runtimes, { items: [withoutHeartbeat, offline] }));
    await act(() => vi.advanceTimersByTimeAsync(10));
    expect(within(screen.getByRole('link', { name: /Resident Runtime/ })).getByText('unknown')).toBeTruthy();
    expect(screen.getByText('No heartbeat received')).toBeTruthy();
    expect(within(screen.getByRole('link', { name: /Stopped Runtime/ })).getByText('offline')).toBeTruthy();
  });
});

function renderRuntimePage(detail: boolean): QueryClient {
  localStorage.setItem(localeStorageKey, 'en');
  const client = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: 1_000 } } });
  clients.push(client);
  client.setQueryData(queryKeys.runtimes, { items: [runtime] });
  client.setQueryData(queryKeys.runtime(runtime.id), runtime);
  render(<I18nProvider><QueryClientProvider client={client}><MemoryRouter initialEntries={[detail ? `/runtimes/${runtime.id}` : '/runtimes']}><LanguageSelect /><Routes><Route path="/runtimes" element={<RuntimesPage />} /><Route path="/runtimes/:runtimeId" element={<RuntimeDetailPage />} /></Routes></MemoryRouter></QueryClientProvider></I18nProvider>);
  return client;
}
