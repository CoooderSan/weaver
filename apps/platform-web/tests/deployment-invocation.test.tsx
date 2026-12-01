// @vitest-environment jsdom
import { QueryClient, QueryClientProvider, onlineManager } from '@tanstack/react-query';
import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { PlatformApiError, platformClient } from '../src/api/client';
import { queryKeys } from '../src/api/query-keys';
import { DeploymentApiUsage } from '../src/components/DeploymentApiUsage';
import { I18nProvider, LanguageSelect } from '../src/i18n';

const id = (n: number): string => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`;

function mount(deploymentId: string) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  const view = render(<I18nProvider><QueryClientProvider client={client}><LanguageSelect /><DeploymentApiUsage deploymentId={deploymentId} /></QueryClientProvider></I18nProvider>);
  return { ...view, client };
}

beforeEach(() => {
  localStorage.clear(); onlineManager.setOnline(true);
  vi.spyOn(navigator, 'language', 'get').mockReturnValue('en');
  vi.spyOn(platformClient, 'createRun').mockRejectedValue(new Error('Must not create Runs'));
  vi.spyOn(platformClient, 'createRunByInvocationKey').mockRejectedValue(new Error('Must not create Runs'));
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); onlineManager.setOnline(true); localStorage.clear(); });

describe('Deployment API usage', () => {
  it('separates loading/error from unbound, and always retains UUID documentation', async () => {
    const get = vi.spyOn(platformClient, 'getDeploymentInvocationKey').mockImplementationOnce(() => new Promise(() => {}));
    const view = mount(id(1));
    expect(screen.getByText('Loading invocation key')).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Review binding' })).toBeNull();
    expect(screen.getByLabelText('Create Run request')).toHaveProperty('value', expect.stringContaining('/api/v1/runs'));
    view.unmount();
    get.mockRejectedValueOnce(new PlatformApiError(403, 'Denied'));
    mount(id(2));
    await screen.findByRole('alert');
    expect(screen.queryByRole('button', { name: 'Review binding' })).toBeNull();
    get.mockResolvedValue({ deploymentId: id(2), invocationKey: null });
    await userEvent.click(screen.getByRole('button', { name: 'Try again' }));
    expect(await screen.findByRole('button', { name: 'Review binding' })).toBeTruthy();
  });

  it('validates without normalization and confirms immutable binding without creating a Run', async () => {
    const get = vi.spyOn(platformClient, 'getDeploymentInvocationKey').mockResolvedValue({ deploymentId: id(3), invocationKey: null });
    const bind = vi.spyOn(platformClient, 'bindDeploymentInvocationKey').mockImplementation(async (_id, input) => {
      const result = { deploymentId: id(3), invocationKey: input.invocationKey };
      get.mockResolvedValue(result); return result;
    });
    mount(id(3));
    const field = await screen.findByLabelText('Invocation key (optional)');
    for (const bad of ['ab', 'UPPER', ' report-test', 'report test', 'a'.repeat(65)]) {
      fireEvent.change(field, { target: { value: bad } });
      await userEvent.click(screen.getByRole('button', { name: 'Review binding' }));
      expect(await screen.findByText('Enter a valid invocation key before continuing.')).toBeTruthy();
      expect(screen.queryByRole('dialog')).toBeNull();
    }
    fireEvent.change(field, { target: { value: 'report-test' } });
    await userEvent.click(screen.getByRole('button', { name: 'Review binding' }));
    const dialog = screen.getByRole('dialog', { name: 'Confirm permanent binding' });
    expect(within(dialog).getByRole('button', { name: 'Cancel' })).toBe(document.activeElement);
    expect(bind).not.toHaveBeenCalled();
    await userEvent.keyboard('{Escape}');
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(screen.getByRole('button', { name: 'Review binding' })).toBe(document.activeElement);
    await userEvent.click(screen.getByRole('button', { name: 'Review binding' }));
    await userEvent.click(screen.getByRole('button', { name: 'Bind permanently' }));
    expect(await screen.findByLabelText('Invocation key')).toHaveProperty('value', 'report-test');
    expect(bind).toHaveBeenCalledExactlyOnceWith(id(3), { invocationKey: 'report-test' });
    expect(get.mock.calls.length).toBeGreaterThan(1);
    expect(screen.queryByLabelText('Invocation key (optional)')).toBeNull();
    expect(platformClient.createRun).not.toHaveBeenCalled();
    expect(platformClient.createRunByInvocationKey).not.toHaveBeenCalled();
  });

  it('freezes an uncertain pair across locale change and remount, then rereads after exact retry', async () => {
    const get = vi.spyOn(platformClient, 'getDeploymentInvocationKey').mockResolvedValue({ deploymentId: id(4), invocationKey: null });
    const bind = vi.spyOn(platformClient, 'bindDeploymentInvocationKey').mockRejectedValueOnce(new Error('Response lost')).mockImplementationOnce(async () => {
      const result = { deploymentId: id(4), invocationKey: 'same-pair' }; get.mockResolvedValue(result); return result;
    });
    const view = mount(id(4));
    fireEvent.change(await screen.findByLabelText('Invocation key (optional)'), { target: { value: 'same-pair' } });
    await userEvent.click(screen.getByRole('button', { name: 'Review binding' }));
    expect(within(screen.getByRole('dialog')).queryByTestId('language-select')).toBeNull();
    await userEvent.click(screen.getByRole('button', { name: 'Bind permanently' }));
    await screen.findByRole('button', { name: 'Retry binding' });
    await userEvent.selectOptions(screen.getByLabelText('Language'), 'zh-CN');
    expect(screen.getByLabelText('调用标识（可选）')).toHaveProperty('disabled', true);
    view.unmount();
    mount(id(4));
    expect(screen.getByLabelText('调用标识（可选）')).toHaveProperty('value', 'same-pair');
    await userEvent.click(screen.getByRole('button', { name: '重试绑定' }));
    await userEvent.click(screen.getByRole('button', { name: '永久绑定' }));
    await screen.findByLabelText('调用标识');
    expect(bind.mock.calls).toEqual([[id(4), { invocationKey: 'same-pair' }], [id(4), { invocationKey: 'same-pair' }]]);
  });

  it('recovers conflict by authoritative refresh without showing rename controls', async () => {
    const get = vi.spyOn(platformClient, 'getDeploymentInvocationKey').mockResolvedValue({ deploymentId: id(5), invocationKey: null });
    vi.spyOn(platformClient, 'bindDeploymentInvocationKey').mockRejectedValue(new PlatformApiError(409, 'Binding conflict'));
    mount(id(5));
    fireEvent.change(await screen.findByLabelText('Invocation key (optional)'), { target: { value: 'wanted-key' } });
    await userEvent.click(screen.getByRole('button', { name: 'Review binding' }));
    await userEvent.click(screen.getByRole('button', { name: 'Bind permanently' }));
    await screen.findByRole('button', { name: 'Refresh binding' });
    expect(screen.getByLabelText('Invocation key (optional)')).toHaveProperty('disabled', false);
    get.mockResolvedValue({ deploymentId: id(5), invocationKey: 'another-tab-key' });
    await userEvent.click(screen.getByRole('button', { name: 'Refresh binding' }));
    expect(await screen.findByLabelText('Invocation key')).toHaveProperty('value', 'another-tab-key');
    expect(screen.queryByRole('button', { name: 'Review binding' })).toBeNull();
  });

  it('supports key and UUID snippets, localized clipboard success and manual fallback without side effects', async () => {
    vi.spyOn(platformClient, 'getDeploymentInvocationKey').mockResolvedValue({ deploymentId: id(6), invocationKey: 'stock-test' });
    mount(id(6));
    await screen.findByLabelText('Invocation key');
    const copy = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText: copy } });
    const snippet = screen.getByLabelText('Create Run request') as HTMLTextAreaElement;
    expect(snippet.value).toContain('/api/v1/deployments/by-key/stock-test/runs');
    expect(snippet.value).toContain('${WEAVER_API_BASE_URL:');
    expect(snippet.value).toContain('${WEAVER_USER_TOKEN:');
    expect(snippet.value).not.toContain(window.location.origin);
    fireEvent.click(screen.getByRole('button', { name: 'Copy Create Run request' }));
    await screen.findByText('Copied to clipboard.');
    expect(copy).toHaveBeenCalledWith(snippet.value);
    await userEvent.click(screen.getByRole('button', { name: 'By Deployment UUID' }));
    expect(screen.getByLabelText('Create Run request')).toHaveProperty('value', expect.stringContaining(`"deploymentId":"${id(6)}"`));
    copy.mockRejectedValue(new Error('Clipboard denied'));
    await userEvent.selectOptions(screen.getByLabelText('Language'), 'zh-CN');
    expect(screen.getByRole('button', { name: '使用部署 UUID' }).getAttribute('aria-pressed')).toBe('true');
    fireEvent.click(screen.getByRole('button', { name: '复制创建运行请求' }));
    await screen.findByText('无法自动复制。文本已选中，请手动复制。');
    const selected = screen.getByLabelText('创建运行请求') as HTMLTextAreaElement;
    expect(selected).toBe(document.activeElement);
    expect(selected.selectionStart).toBe(0); expect(selected.selectionEnd).toBe(selected.value.length);
    expect(platformClient.createRun).not.toHaveBeenCalled(); expect(platformClient.createRunByInvocationKey).not.toHaveBeenCalled();
  });

  it('pauses binding offline without asserting readiness and preserves UUID examples', async () => {
    vi.spyOn(platformClient, 'getDeploymentInvocationKey').mockResolvedValue({ deploymentId: id(7), invocationKey: null });
    const { client } = mount(id(7));
    await screen.findByLabelText('Invocation key (optional)');
    await act(async () => { onlineManager.setOnline(false); });
    expect(screen.getByText('Invocation key updates paused. Reconnect to read the current binding.')).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Review binding' })).toBeNull();
    expect(screen.getByLabelText('Create Run request')).toBeTruthy();
    await act(async () => { onlineManager.setOnline(true); await client.invalidateQueries({ queryKey: queryKeys.deploymentInvocationKey(id(7)) }); });
    expect(await screen.findByRole('button', { name: 'Review binding' })).toBeTruthy();
  });

  it('blocks duplicate confirmation while pending and keeps a successful binding visible if read refresh fails', async () => {
    const get = vi.spyOn(platformClient, 'getDeploymentInvocationKey').mockResolvedValue({ deploymentId: id(8), invocationKey: null });
    let complete: ((value: { deploymentId: string; invocationKey: string }) => void) | undefined;
    const bind = vi.spyOn(platformClient, 'bindDeploymentInvocationKey').mockImplementation(() => new Promise((resolve) => { complete = resolve; }));
    mount(id(8));
    fireEvent.change(await screen.findByLabelText('Invocation key (optional)'), { target: { value: 'pending-key' } });
    await userEvent.click(screen.getByRole('button', { name: 'Review binding' }));
    const confirm = screen.getByRole('button', { name: 'Bind permanently' });
    await userEvent.dblClick(confirm);
    expect(bind).toHaveBeenCalledTimes(1);
    expect(confirm).toHaveProperty('disabled', true);
    await userEvent.keyboard('{Escape}');
    expect(screen.getByRole('dialog')).toBeTruthy();
    get.mockRejectedValue(new Error('Read unavailable'));
    await act(async () => { complete?.({ deploymentId: id(8), invocationKey: 'pending-key' }); });
    expect(await screen.findByLabelText('Invocation key')).toHaveProperty('value', 'pending-key');
    await screen.findByRole('alert');
    expect(screen.queryByLabelText('Invocation key (optional)')).toBeNull();
    expect(screen.queryByRole('dialog')).toBeNull();
  });
});
