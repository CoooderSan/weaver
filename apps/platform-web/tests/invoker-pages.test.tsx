// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { platformClient } from '../src/api/client';
import { aliasError, invokerCallExample } from '../src/components/invoker-call-example';
import { BoundCallKeys } from '../src/components/BoundCallKeys';
import { InvokerDetailPage, InvokersPage } from '../src/pages/InvokerPages';

const keyId = '00000000-0000-4000-8000-0000000000aa';
const deploymentId = '00000000-0000-4000-8000-0000000000bb';
const otherDeploymentId = '00000000-0000-4000-8000-0000000000cc';
const secret = `wvk_${'ab'.repeat(32)}`;

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

describe('call key console', () => {
  it('lists aliases and does not treat the admin run API as the integrator example', () => {
    const example = invokerCallExample(deploymentId);
    expect(example).toContain(`/api/v1/invocations/by-id/${deploymentId}/runs`);
    expect(example).toContain('X-Weaver-Invoker-Credential');
    expect(example).not.toContain('WEAVER_USER_TOKEN');
    expect(example).not.toContain('Authorization');
    expect(example).not.toContain('/api/v1/runs');
    expect(aliasError('')).toBe('empty');
    expect(aliasError('ok')).toBeNull();
    expect(aliasError('bad\u0000name')).toBe('invalid');
  });

  it('creates one secret, copies it, and hides it on the detail page', async () => {
    vi.spyOn(platformClient, 'listInvokers')
      .mockResolvedValueOnce({ items: [] })
      .mockResolvedValue({
        items: [{
          id: keyId,
          subject: 'billing-bot',
          createdAt: '2026-12-16T00:00:00Z',
          boundDeploymentCount: 1,
          deploymentIds: [deploymentId],
          status: 'enabled',
        }],
      });
    vi.spyOn(platformClient, 'listDeployments').mockResolvedValue({
      items: [{ id: deploymentId, name: 'Billing', activeRevisionId: deploymentId, createdAt: '2026-12-16T00:00:00Z' }],
    });
    const create = vi.spyOn(platformClient, 'createInvoker').mockResolvedValue({
      id: keyId, subject: 'billing-bot', createdAt: '2026-12-16T00:00:00Z', status: 'enabled', deploymentIds: [],
    });
    const issue = vi.spyOn(platformClient, 'issueInvokerCredential').mockResolvedValue({
      credentialId: keyId, invokerId: keyId, subject: 'billing-bot', secret,
    });
    const rotate = vi.spyOn(platformClient, 'rotateInvokerCredential');
    vi.spyOn(platformClient, 'bindInvokerDeployment').mockResolvedValue({
      id: keyId, subject: 'billing-bot', createdAt: '2026-12-16T00:00:00Z', status: 'enabled', deploymentIds: [deploymentId],
    });
    vi.spyOn(platformClient, 'getInvoker').mockResolvedValue({
      id: keyId, subject: 'billing-bot', createdAt: '2026-12-16T00:00:00Z', status: 'enabled', deploymentIds: [deploymentId],
      currentSecretHint: 'wvk_****abab',
    });
    vi.spyOn(platformClient, 'listInvokerRuns').mockResolvedValue({ items: [] });
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
    renderConsole('/invokers');

    const table = await screen.findByRole('table', { name: 'Call keys' });
    expect(within(table).getByRole('columnheader', { name: 'Alias' })).toBeTruthy();
    expect(within(table).getByRole('columnheader', { name: 'Status' })).toBeTruthy();
    expect(within(table).getByRole('columnheader', { name: 'Bound Deployment count' })).toBeTruthy();
    await within(table).findByText('No call keys yet');
    await userEvent.click(screen.getAllByRole('button', { name: 'Create call key' })[0]!);
    await userEvent.type(screen.getByLabelText('Alias'), 'billing-bot');
    await userEvent.click(screen.getByRole('checkbox', { name: 'Billing' }));
    await userEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Create call key' }));

    await expectVisibleSecret();
    expect(document.activeElement).toBe(screen.getByRole('region', { name: 'New call key' }));
    expect(screen.getByText('The secret is shown only once. It cannot be shown again after you leave this page.')).toBeTruthy();
    await userEvent.click(screen.getByRole('button', { name: 'Copy Call key' }));
    expect(writeText.mock.calls.some(([value]) => value === secret), 'clipboard receives the issued credential').toBe(true);
    expect(create).toHaveBeenCalledTimes(1);
    expect(issue).toHaveBeenCalledTimes(1);
    expect(rotate).not.toHaveBeenCalled();
    const row = await within(table).findByRole('row', { name: 'billing-bot Enabled 1' });
    expect(within(row).getByRole('link', { name: 'billing-bot' }).getAttribute('href')).toBe(`/invokers/${keyId}`);
    expect(within(row).getByRole('cell', { name: '1' })).toBeTruthy();

    await userEvent.click(screen.getByRole('link', { name: 'Open call key' }));
    expect(await screen.findByRole('heading', { name: 'billing-bot' })).toBeTruthy();
    expect(screen.queryAllByDisplayValue(secret).length, 'issued credential is hidden on detail').toBe(0);
    expect(within(screen.getByRole('region', { name: 'Credential' })).getByText('wvk_****abab')).toBeTruthy();
    const example = screen.getByLabelText('Create Run request');
    expect(example).toHaveProperty('value', expect.stringContaining('X-Weaver-Invoker-Credential'));
    expect((example as HTMLTextAreaElement).value).not.toContain('WEAVER_USER_TOKEN');
    expect(screen.queryByText('Copy the secret before leaving. It is not stored in the browser.')).toBeNull();
    expect(screen.getByRole('button', { name: 'Rename alias' })).toBeTruthy();
    expect(screen.queryByRole('textbox', { name: 'Alias' })).toBeNull();
    expect(await screen.findByText('No calls from this key yet')).toBeTruthy();
  });

  it('renames from an explicit dialog and regenerates through rotate, not append', async () => {
    const getInvoker = vi.spyOn(platformClient, 'getInvoker').mockResolvedValue({
      id: keyId, subject: 'billing-bot', createdAt: '2026-12-16T00:00:00Z', status: 'enabled', deploymentIds: [deploymentId, otherDeploymentId],
    });
    vi.spyOn(platformClient, 'listInvokerRuns').mockResolvedValue({ items: [] });
    vi.spyOn(platformClient, 'listDeployments').mockResolvedValue({ items: [] });
    vi.spyOn(platformClient, 'listInvokers').mockResolvedValue({ items: [] });
    const rename = vi.spyOn(platformClient, 'renameInvoker').mockResolvedValue({
      id: keyId, subject: 'renamed-bot', createdAt: '2026-12-16T00:00:00Z', status: 'enabled', deploymentIds: [deploymentId, otherDeploymentId],
    });
    const rotate = vi.spyOn(platformClient, 'rotateInvokerCredential').mockResolvedValue({
      credentialId: keyId, invokerId: keyId, subject: 'billing-bot', secret,
    });
    const issue = vi.spyOn(platformClient, 'issueInvokerCredential');
    renderConsole(`/invokers/${keyId}`);

    await screen.findByRole('heading', { name: 'billing-bot' });
    const credential = within(screen.getByRole('region', { name: 'Credential' }));
    expect(credential.getByText('The current secret is not shown again.')).toBeTruthy();
    await userEvent.click(screen.getByRole('button', { name: 'Rename alias' }));
    const alias = within(screen.getByRole('dialog')).getByLabelText('Alias');
    expect(document.activeElement).toBe(alias);
    await userEvent.clear(alias);
    await userEvent.keyboard('{Enter}');
    expect(screen.getByRole('alert').textContent).toBe('Alias is required.');
    expect(rename).not.toHaveBeenCalled();
    await userEvent.type(alias, 'renamed-bot');
    await userEvent.keyboard('{Enter}');
    await waitFor(() => expect(rename).toHaveBeenCalledWith(keyId, { subject: 'renamed-bot' }));

    getInvoker.mockResolvedValue({
      id: keyId, subject: 'renamed-bot', createdAt: '2026-12-16T00:00:00Z', status: 'enabled',
      deploymentIds: [deploymentId, otherDeploymentId], currentSecretHint: 'wvk_****abab',
    });
    await userEvent.click(screen.getByRole('button', { name: 'Regenerate' }));
    await userEvent.click(within(screen.getByRole('dialog', { name: 'Confirm regenerate' })).getByRole('button', { name: 'Regenerate' }));
    await expectVisibleSecret();
    expect(await credential.findByText('wvk_****abab')).toBeTruthy();
    expect(credential.queryByRole('button', { name: /Copy/ })).toBeNull();
    await userEvent.click(screen.getByRole('link', { name: '← Call keys' }));
    expect(screen.queryAllByDisplayValue(secret).length, 'regenerated credential is hidden after navigation').toBe(0);
    expect(rotate).toHaveBeenCalledWith(keyId);
    expect(issue).not.toHaveBeenCalled();
  });

  it('retries only issuance and keeps the secret through a failed binding refresh', async () => {
    const invoker = { id: keyId, subject: 'billing-bot', createdAt: '2026-12-16T00:00:00Z', status: 'enabled', deploymentIds: [] };
    vi.spyOn(platformClient, 'listInvokers').mockResolvedValue({ items: [] });
    vi.spyOn(platformClient, 'listDeployments').mockResolvedValue({
      items: [{ id: deploymentId, name: 'Billing', activeRevisionId: deploymentId, createdAt: invoker.createdAt }],
    });
    const create = vi.spyOn(platformClient, 'createInvoker').mockResolvedValue(invoker);
    const issue = vi.spyOn(platformClient, 'issueInvokerCredential')
      .mockRejectedValueOnce(new Error('Issuance unavailable'))
      .mockResolvedValue({ credentialId: keyId, invokerId: keyId, subject: invoker.subject, secret });
    vi.spyOn(platformClient, 'bindInvokerDeployment').mockResolvedValue({ ...invoker, deploymentIds: [deploymentId] });
    vi.spyOn(platformClient, 'getInvoker').mockRejectedValue(new Error('Refresh unavailable'));
    renderConsole('/invokers');

    await userEvent.click(screen.getAllByRole('button', { name: 'Create call key' })[0]!);
    const dialog = within(screen.getByRole('dialog'));
    await userEvent.type(dialog.getByLabelText('Alias'), invoker.subject);
    await userEvent.click(await dialog.findByRole('checkbox', { name: 'Billing' }));
    await userEvent.click(dialog.getByRole('button', { name: 'Create call key' }));
    await dialog.findByText('Call key created. Retry issuing its secret.');
    await userEvent.click(dialog.getByRole('button', { name: 'Retry issuance' }));

    await screen.findByText('Refresh unavailable');
    await expectVisibleSecret();
    expect(create).toHaveBeenCalledTimes(1);
    expect(issue.mock.calls).toEqual([[keyId], [keyId]]);
  });

  it('refreshes Deployment grants and retries only the remaining binding', async () => {
    const invoker = { id: keyId, subject: 'billing-bot', createdAt: '2026-12-16T00:00:00Z', status: 'enabled', deploymentIds: [] };
    const partial = { ...invoker, deploymentIds: [deploymentId] };
    const complete = { ...invoker, deploymentIds: [deploymentId, otherDeploymentId] };
    const get = vi.spyOn(platformClient, 'getInvoker')
      .mockResolvedValueOnce(invoker).mockResolvedValueOnce(partial).mockResolvedValue(complete);
    vi.spyOn(platformClient, 'listDeployments').mockResolvedValue({
      items: [
        { id: deploymentId, name: 'Billing', activeRevisionId: deploymentId, createdAt: invoker.createdAt },
        { id: otherDeploymentId, name: 'Shipping', activeRevisionId: otherDeploymentId, createdAt: invoker.createdAt },
      ],
    });
    const bind = vi.spyOn(platformClient, 'bindInvokerDeployment')
      .mockResolvedValueOnce(partial).mockRejectedValueOnce(new Error('Binding unavailable')).mockResolvedValue(complete);
    renderConsole(`/invokers/${keyId}`);

    await userEvent.click(await screen.findByRole('button', { name: 'Bind' }));
    const dialog = within(screen.getByRole('dialog'));
    await userEvent.click(dialog.getByRole('checkbox', { name: 'Billing' }));
    await userEvent.click(dialog.getByRole('checkbox', { name: 'Shipping' }));
    await userEvent.click(dialog.getByRole('button', { name: 'Bind' }));
    await dialog.findByText('Some bindings failed. You can retry.');
    expect(dialog.getByRole('listitem').textContent).toBe('Shipping');
    expect(dialog.queryByRole('checkbox', { name: 'Billing' })).toBeNull();
    const grants = within(screen.getByRole('region', { name: 'Authorized Deployments' }));
    expect(grants.getByText('Billing')).toBeTruthy();
    await userEvent.click(dialog.getByRole('button', { name: 'Retry' }));
    await grants.findByText('Shipping');
    expect(get).toHaveBeenCalledTimes(3);
    expect(bind.mock.calls).toEqual([[keyId, deploymentId], [keyId, otherDeploymentId], [keyId, otherDeploymentId]]);
  });

  it('keeps the regenerated secret visible and copyable when detail refresh fails', async () => {
    vi.spyOn(platformClient, 'getInvoker').mockResolvedValueOnce({
      id: keyId, subject: 'billing-bot', createdAt: '2026-12-16T00:00:00Z', status: 'enabled', deploymentIds: [],
    }).mockRejectedValue(new Error('Refresh unavailable'));
    vi.spyOn(platformClient, 'listDeployments').mockResolvedValue({ items: [] });
    vi.spyOn(platformClient, 'rotateInvokerCredential').mockResolvedValue({
      credentialId: keyId, invokerId: keyId, subject: 'billing-bot', secret,
    });
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
    renderConsole(`/invokers/${keyId}`);

    await userEvent.click(await screen.findByRole('button', { name: 'Regenerate' }));
    await userEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Regenerate' }));
    await screen.findByText('Refresh unavailable');
    const banner = within(screen.getByRole('region', { name: 'Regenerated key' }));
    await userEvent.click(banner.getByRole('button', { name: 'Copy Call key' }));
    expect(writeText.mock.calls.some(([value]) => value === secret), 'clipboard receives the regenerated credential').toBe(true);
  });

  it('lists bound keys on a Deployment without generate, rotate, or unbind', async () => {
    vi.spyOn(platformClient, 'listInvokers').mockResolvedValue({
      items: [{
        id: keyId,
        subject: 'billing-bot',
        createdAt: '2026-12-16T00:00:00Z',
        boundDeploymentCount: 1,
        deploymentIds: [deploymentId],
        status: 'enabled',
      }],
    });
    renderPage(<BoundCallKeys deploymentId={deploymentId} />);
    const section = await screen.findByRole('region', { name: 'Bound call keys' });
    const link = await within(section).findByRole('link', { name: /billing-bot/ });
    expect(link).toHaveProperty('href', expect.stringContaining(`/invokers/${keyId}`));
    expect(within(section).queryByRole('button', { name: 'Regenerate' })).toBeNull();
    expect(within(section).queryByRole('button', { name: 'Unbind' })).toBeNull();
    expect(within(section).queryByRole('button', { name: 'Create call key' })).toBeNull();
  });

  it('confirms disable and delete, and refuses regenerate while disabled', async () => {
    const enabled = {
      id: keyId, subject: 'billing-bot', createdAt: '2026-12-16T00:00:00Z', status: 'enabled' as const,
      deploymentIds: [deploymentId], currentSecretHint: 'wvk_****abab',
    };
    const disabled = { ...enabled, status: 'disabled' as const };
    const getInvoker = vi.spyOn(platformClient, 'getInvoker').mockResolvedValue(enabled);
    vi.spyOn(platformClient, 'listInvokerRuns').mockResolvedValue({ items: [] });
    vi.spyOn(platformClient, 'listDeployments').mockResolvedValue({ items: [] });
    vi.spyOn(platformClient, 'listInvokers').mockResolvedValue({
      items: [{ ...enabled, boundDeploymentCount: 1 }],
    });
    const disable = vi.spyOn(platformClient, 'disableInvoker').mockImplementation(async () => {
      getInvoker.mockResolvedValue(disabled);
      return disabled;
    });
    const enable = vi.spyOn(platformClient, 'enableInvoker');
    const remove = vi.spyOn(platformClient, 'deleteInvoker').mockResolvedValue(undefined);
    const rotate = vi.spyOn(platformClient, 'rotateInvokerCredential');
    renderConsole(`/invokers/${keyId}`);

    expect(await screen.findByText('Enabled')).toBeTruthy();
    expect(screen.getByRole('button', { name: 'Regenerate' })).toHaveProperty('disabled', false);
    await userEvent.click(screen.getByRole('button', { name: 'Disable' }));
    const disableDialog = within(screen.getByRole('dialog', { name: 'Confirm disable' }));
    expect(disable).not.toHaveBeenCalled();
    await userEvent.click(disableDialog.getByRole('button', { name: 'Disable' }));
    await waitFor(() => expect(disable).toHaveBeenCalledWith(keyId));
    getInvoker.mockResolvedValue(disabled);
    await screen.findByText('Disabled');
    expect(screen.getByRole('button', { name: 'Regenerate' })).toHaveProperty('disabled', true);
    expect(screen.getByText('Enable this key before regenerating. The current secret stays until then.')).toBeTruthy();
    expect(rotate).not.toHaveBeenCalled();
    expect(enable).not.toHaveBeenCalled();

    await userEvent.click(screen.getByRole('button', { name: 'Delete' }));
    const deleteDialog = within(screen.getByRole('dialog', { name: 'Confirm delete' }));
    expect(remove).not.toHaveBeenCalled();
    await userEvent.click(deleteDialog.getByRole('button', { name: 'Cancel' }));
    expect(remove).not.toHaveBeenCalled();
    await userEvent.click(screen.getByRole('button', { name: 'Delete' }));
    await userEvent.click(within(screen.getByRole('dialog', { name: 'Confirm delete' })).getByRole('button', { name: 'Delete' }));
    await waitFor(() => expect(remove).toHaveBeenCalledWith(keyId));
  });

  it('lists this key’s calls newest first as succeeded, failed, or no access', async () => {
    const newest = '10000000-0000-4000-8000-000000000001';
    const denied = '10000000-0000-4000-8000-000000000002';
    const failed = '10000000-0000-4000-8000-000000000003';
    const oldest = '10000000-0000-4000-8000-000000000004';
    vi.spyOn(platformClient, 'getInvoker').mockResolvedValue({
      id: keyId, subject: 'billing-bot', createdAt: '2026-12-16T00:00:00Z', status: 'enabled', deploymentIds: [deploymentId],
    });
    vi.spyOn(platformClient, 'listDeployments').mockResolvedValue({ items: [] });
    vi.spyOn(platformClient, 'listInvokers').mockResolvedValue({ items: [] });
    vi.spyOn(platformClient, 'listInvokerRuns').mockResolvedValue({
      items: [
        { runId: newest, createdAt: '2026-12-16T04:00:00Z', deploymentId, deploymentName: 'Billing', runStatus: 'succeeded', outcome: 'succeeded' },
        { runId: denied, createdAt: '2026-12-16T03:00:00Z', deploymentId: otherDeploymentId, deploymentName: 'Other', runStatus: 'failed', outcome: 'denied' },
        { runId: failed, createdAt: '2026-12-16T02:00:00Z', deploymentId, deploymentName: 'Billing', runStatus: 'failed', outcome: 'failed' },
        { runId: oldest, createdAt: '2026-12-16T01:00:00Z', deploymentId, deploymentName: 'Billing', runStatus: 'running', outcome: 'pending' },
      ],
    });
    renderConsole(`/invokers/${keyId}`);
    const history = await screen.findByRole('region', { name: 'Call history' });
    const table = within(history).getByRole('table', { name: 'Call history' });
    expect(within(table).getAllByRole('columnheader').map((header) => header.textContent)).toEqual(['Time', 'Deployment', 'Outcome']);
    const links = within(table).getAllByRole('link');
    expect(links.map((link) => link.getAttribute('href'))).toEqual([
      `/runs/${newest}`,
      `/runs/${denied}`,
      `/runs/${failed}`,
      `/runs/${oldest}`,
    ]);
    const rows = within(table).getAllByRole('row').slice(1);
    expect(within(rows[0]!).getByRole('cell', { name: 'succeeded' })).toBeTruthy();
    expect(within(rows[0]!).getByRole('link', { name: 'Billing', description: /succeeded/ })).toBeTruthy();
    expect(within(rows[1]!).getByRole('cell', { name: 'No access' })).toBeTruthy();
    expect(within(rows[1]!).getByRole('link', { name: 'Other', description: /No access/ })).toBeTruthy();
    expect(within(rows[2]!).getByRole('cell', { name: 'failed' })).toBeTruthy();
    expect(within(rows[2]!).queryByRole('cell', { name: 'No access' })).toBeNull();
    expect(within(rows[3]!).getByRole('cell', { name: 'running' })).toBeTruthy();
    expect(history.textContent).not.toContain('调用 Key');
    expect(history.textContent).not.toContain('Call key');
    expect(within(history).queryByRole('searchbox')).toBeNull();
    expect(within(history).queryByRole('textbox')).toBeNull();
  });
});

async function expectVisibleSecret(): Promise<void> {
  const field = await screen.findByLabelText<HTMLTextAreaElement>('Call key');
  expect(field.value === secret, 'shown credential matches the issued value').toBe(true);
}

function renderConsole(path: string): void {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  render(
    <QueryClientProvider client={queryClient}>
      <MemoryRouter initialEntries={[path]}>
        <Routes>
          <Route path="/invokers" element={<InvokersPage />} />
          <Route path="/invokers/:invokerId" element={<InvokerDetailPage />} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

function renderPage(page: JSX.Element): void {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  render(<QueryClientProvider client={queryClient}><MemoryRouter>{page}</MemoryRouter></QueryClientProvider>);
}
