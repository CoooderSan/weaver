// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { platformClient } from '../src/api/client';
import { declarativeInstalledAgents, supportsDeclaration } from '../src/api/composition-capabilities';
import type { RuntimeAgentCatalog } from '../src/api/contracts';
import { I18nProvider } from '../src/i18n';
import { AgentTemplateDetailPage, AgentTemplateEditor } from '../src/pages/AgentTemplatePages';
import { ManagedPublicationDialog } from '../src/pages/ManagedPublicationDialog';
import { catalog, runtime, template, timestamp } from './template-fixtures';

const fixed: RuntimeAgentCatalog = { ...catalog, compositions: catalog.compositions.map((item) => ({ ...item, publicationMode: 'prebuilt-only' })) };
const agent = { id: '91000000-0000-4000-8000-000000000001', name: 'Custom Agent', owner: 'team', createdAt: timestamp };
beforeEach(() => {
  localStorage.clear();
  vi.spyOn(navigator, 'language', 'get').mockReturnValue('en');
  vi.spyOn(platformClient, 'listRuntimes').mockResolvedValue({ items: [runtime] });
  vi.spyOn(platformClient, 'getAgentCatalog').mockResolvedValue(fixed);
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); localStorage.clear(); });

function mount(element: JSX.Element, path = '/') {
  return render(<I18nProvider><QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}><MemoryRouter initialEntries={[path]}>{element}</MemoryRouter></QueryClientProvider></I18nProvider>);
}

it('keeps legacy declarations and filters fixed defaults by exact release and composition', () => {
  expect(supportsDeclaration(catalog.compositions[0]!)).toBe(true);
  expect(declarativeInstalledAgents(catalog)).toHaveLength(1);
  expect(declarativeInstalledAgents(fixed)).toHaveLength(0);
  expect(declarativeInstalledAgents({ ...catalog, compositions: catalog.compositions.map((item) => ({ ...item, runtimeReleaseDigest: `sha256:${'b'.repeat(64)}` })) })).toHaveLength(0);
});

it.each(['en', 'zh-CN'])('offers fixed presets as installed Agents, not editable declarations (%s)', async (locale) => {
  vi.spyOn(navigator, 'language', 'get').mockReturnValue(locale);
  const publish = vi.spyOn(platformClient, 'publishAgentVersion');
  mount(<ManagedPublicationDialog agents={[agent]} initialAgentId={agent.id} onClose={vi.fn()} />);
  await screen.findByRole('option', { name: 'installed-report' });
  expect(screen.queryByLabelText(locale === 'en' ? 'Prompt' : '提示词')).toBeNull();
  await userEvent.selectOptions(screen.getByLabelText(locale === 'en' ? 'Publication mode' : '发布模式'), 'declarative');
  expect(within(screen.getByLabelText(locale === 'en' ? 'Composition' : '能力组合')).queryAllByRole('option')).toHaveLength(0);
  expect(await screen.findByText(locale === 'en'
    ? 'This Runtime provides fixed installed Agents only. Use Installed Agent mode; their presets cannot be edited here.'
    : '此运行时仅提供固定的已安装 Agent。请选择“已安装 Agent”模式；不能在此编辑其 Preset。')).toBeTruthy();
  expect(screen.getByLabelText(locale === 'en' ? 'Prompt' : '提示词').closest('fieldset')).toHaveProperty('disabled', true);
  expect(screen.getByRole('button', { name: locale === 'en' ? 'Publish version' : '发布版本' })).toHaveProperty('disabled', true);
  expect(publish).not.toHaveBeenCalled();
});

it('does not copy a fixed preset into a template draft', async () => {
  mount(<AgentTemplateEditor onClose={vi.fn()} onSaved={vi.fn()} />);
  await userEvent.click(screen.getByText('Start from installed defaults'));
  await userEvent.selectOptions(screen.getByLabelText('Runtime'), runtime.id);
  await screen.findByText('No editable installed defaults. Fixed presets are published through Installed Agent mode, not the template editor.');
  expect(screen.queryByRole('button', { name: /Copy installed defaults/ })).toBeNull();
});

it('blocks template publication against a fixed-only composition', async () => {
  vi.spyOn(platformClient, 'getAgentTemplate').mockResolvedValue(template);
  vi.spyOn(platformClient, 'listAgentTemplateVersions').mockResolvedValue({ items: [], nextCursor: null });
  const publish = vi.spyOn(platformClient, 'publishAgentTemplate');
  mount(<Routes><Route path="/templates/:templateId" element={<AgentTemplateDetailPage />} /></Routes>, `/templates/${template.id}`);
  await userEvent.click(await screen.findByRole('button', { name: 'Publish template version' }));
  await userEvent.selectOptions(screen.getByLabelText('Runtime'), runtime.id);
  fireEvent.change(screen.getByLabelText('Version'), { target: { value: 'v1' } });
  await screen.findByText('This Runtime does not provide the template’s exact release and composition.');
  await waitFor(() => expect(within(screen.getByRole('dialog')).getByRole('button', { name: 'Publish template version' })).toHaveProperty('disabled', true));
  expect(publish).not.toHaveBeenCalled();
});

it('still publishes a fixed installed artifact without a declarative payload', async () => {
  const artifact = fixed.prebuiltAgents[0]!;
  const close = vi.fn();
  const publish = vi.spyOn(platformClient, 'publishAgentVersion').mockResolvedValue({
    id: '91000000-0000-4000-8000-000000000002', agentId: agent.id, version: 'v1',
    digest: artifact.artifact.digest, artifactUri: artifact.artifact.uri,
    manifest: artifact.artifact.manifest, createdAt: timestamp,
  });
  mount(<ManagedPublicationDialog agents={[agent]} initialAgentId={agent.id} onClose={close} />);
  await screen.findByRole('option', { name: 'installed-report' });
  fireEvent.change(screen.getByLabelText('Version'), { target: { value: 'v1' } });
  await userEvent.click(screen.getByRole('button', { name: 'Publish version' }));
  await waitFor(() => expect(close).toHaveBeenCalledOnce());
  expect(publish).toHaveBeenCalledExactlyOnceWith(agent.id, {
    version: 'v1', source: { kind: 'prebuilt', runtimeId: runtime.id, artifactId: artifact.artifactId, catalogDigest: fixed.catalogDigest },
  }, expect.any(String));
});

it('retains explicit declarative authoring alongside fixed presets in a mixed catalog', async () => {
  vi.mocked(platformClient.getAgentCatalog).mockResolvedValue({ ...catalog, compositions: [
    { ...fixed.compositions[0]!, compositionId: 'fixed/v1' },
    { ...catalog.compositions[0]!, publicationMode: 'declarative' },
  ] });
  mount(<ManagedPublicationDialog agents={[agent]} initialAgentId={agent.id} onClose={vi.fn()} />);
  await screen.findByRole('option', { name: 'installed-report' });
  await userEvent.selectOptions(screen.getByLabelText('Publication mode'), 'declarative');
  expect(within(screen.getByLabelText('Composition')).getAllByRole('option').map((item) => item.textContent)).toEqual(['report/v1']);
  expect(screen.getByLabelText('Prompt')).toHaveProperty('value', 'Installed prompt');
  expect(screen.getByLabelText('Prompt').closest('fieldset')).toHaveProperty('disabled', false);
});

it('does not seed or offer installed defaults from a different release', async () => {
  vi.mocked(platformClient.getAgentCatalog).mockResolvedValue({ ...catalog,
    compositions: catalog.compositions.map((item) => ({ ...item, runtimeReleaseDigest: `sha256:${'b'.repeat(64)}` })),
  });
  mount(<ManagedPublicationDialog agents={[agent]} initialAgentId={agent.id} onClose={vi.fn()} />);
  await screen.findByRole('option', { name: 'installed-report' });
  await userEvent.selectOptions(screen.getByLabelText('Publication mode'), 'declarative');
  expect(screen.getByLabelText('Prompt')).toHaveProperty('value', '');
  expect(screen.queryByLabelText('Template')).toBeNull();
});

it('preserves a dirty declaration but removes fixed defaults after a capability refresh', async () => {
  vi.mocked(platformClient.getAgentCatalog).mockResolvedValue(catalog);
  const publish = vi.spyOn(platformClient, 'publishAgentVersion');
  mount(<ManagedPublicationDialog agents={[agent]} initialAgentId={agent.id} onClose={vi.fn()} />);
  await screen.findByRole('option', { name: 'installed-report' });
  await userEvent.selectOptions(screen.getByLabelText('Publication mode'), 'declarative');
  fireEvent.change(screen.getByLabelText('Prompt'), { target: { value: 'Preserve my unsaved draft' } });
  fireEvent.change(screen.getByLabelText('Version'), { target: { value: 'v1' } });
  expect(screen.getByLabelText('Template')).toBeTruthy();
  vi.mocked(platformClient.getAgentCatalog).mockResolvedValue(fixed);
  await userEvent.click(screen.getByRole('button', { name: 'Refresh approved catalog' }));
  await screen.findByText('This Runtime provides fixed installed Agents only. Use Installed Agent mode; their presets cannot be edited here.');
  expect(screen.queryByLabelText('Template')).toBeNull();
  expect(screen.getByLabelText('Prompt')).toHaveProperty('value', 'Preserve my unsaved draft');
  expect(screen.getByLabelText('Prompt').closest('fieldset')).toHaveProperty('disabled', true);
  expect(screen.getByRole('button', { name: 'Publish version' })).toHaveProperty('disabled', true);
  expect(publish).not.toHaveBeenCalled();
});
