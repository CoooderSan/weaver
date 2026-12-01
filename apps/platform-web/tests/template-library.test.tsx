// @vitest-environment jsdom
import { QueryClient, QueryClientProvider, onlineManager } from '@tanstack/react-query';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { PlatformApiError, platformClient } from '../src/api/client';
import { queryKeys } from '../src/api/query-keys';
import { I18nProvider, LanguageSelect } from '../src/i18n';
import { AgentTemplateDetailPage, AgentTemplateEditor, AgentTemplatesPage, AgentTemplateVersionPage } from '../src/pages/AgentTemplatePages';
import { ManagedPublicationDialog } from '../src/pages/ManagedPublicationDialog';
import { catalog, digest, published, runtime, template, timestamp } from './template-fixtures';

beforeEach(() => {
  localStorage.clear(); onlineManager.setOnline(true);
  vi.spyOn(navigator, 'language', 'get').mockReturnValue('en');
  vi.spyOn(window, 'confirm').mockReturnValue(true);
  vi.spyOn(platformClient, 'listRuntimes').mockResolvedValue({ items: [runtime] });
  vi.spyOn(platformClient, 'getAgentCatalog').mockResolvedValue(catalog);
  vi.spyOn(platformClient, 'listAgentTemplates').mockResolvedValue({ items: [template], nextCursor: null });
  vi.spyOn(platformClient, 'getAgentTemplate').mockResolvedValue(template);
  vi.spyOn(platformClient, 'listAgentTemplateVersions').mockResolvedValue({ items: [published], nextCursor: null });
  vi.spyOn(platformClient, 'getAgentTemplateVersion').mockResolvedValue(published);
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); onlineManager.setOnline(true); });

function mount(element: JSX.Element, path = '/templates') {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  const view = render(<I18nProvider><QueryClientProvider client={client}><MemoryRouter initialEntries={[path]}><LanguageSelect />{element}</MemoryRouter></QueryClientProvider></I18nProvider>);
  return { ...view, client };
}
function detail(): JSX.Element { return <Routes><Route path="/templates/:templateId" element={<AgentTemplateDetailPage />} /></Routes>; }

describe('template library UI (component tests, not browser acceptance)', () => {
  it('lists persisted templates with deterministic paging, loading and empty states', async () => {
    vi.mocked(platformClient.listAgentTemplates).mockResolvedValueOnce({ items: [template], nextCursor: 'next' }).mockResolvedValue({ items: [], nextCursor: null });
    mount(<AgentTemplatesPage />);
    expect(await screen.findByRole('link', { name: /Reusable report/ })).toHaveProperty('href', `http://localhost:3000/templates/${template.id}`);
    await userEvent.click(screen.getByRole('button', { name: 'Next page' }));
    await screen.findByText('No templates yet. Create a draft to get started.');
    expect(platformClient.listAgentTemplates).toHaveBeenCalledWith('next');
  });

  it('creates a bilingual draft from installed defaults without publishing or running', async () => {
    const create = vi.spyOn(platformClient, 'createAgentTemplate').mockResolvedValue(template);
    const onSaved = vi.fn();
    mount(<AgentTemplateEditor onClose={vi.fn()} onSaved={onSaved} />);
    await userEvent.click(screen.getByText('Start from installed defaults'));
    await userEvent.selectOptions(screen.getByLabelText('Runtime'), runtime.id);
    await userEvent.click(await screen.findByRole('button', { name: 'Copy installed defaults: installed-report' }));
    expect(window.confirm).not.toHaveBeenCalled();
    fireEvent.change(screen.getByLabelText('Name'), { target: { value: 'New template 中文' } });
    // Provider reactivity injection, not a user interaction through the modal backdrop.
    fireEvent.change(screen.getByTestId('language-select'), { target: { value: 'zh-CN' } });
    expect(screen.getByLabelText('提示词')).toHaveProperty('value', 'Installed prompt');
    await userEvent.click(screen.getByRole('button', { name: '保存草稿' }));
    await waitFor(() => expect(onSaved).toHaveBeenCalledWith(template));
    expect(create).toHaveBeenCalledWith({ name: 'New template 中文', description: '', draft: { ...template.draft, definition: { ...template.draft.definition, prompt: 'Installed prompt' } } }, expect.any(String));
  });

  it('preserves unsaved fields and expected revision on conflict, then supports close/reload', async () => {
    const save = vi.spyOn(platformClient, 'saveAgentTemplateDraft').mockRejectedValue(new PlatformApiError(409, 'template-revision-conflict'));
    const close = vi.fn();
    mount(<AgentTemplateEditor template={template} onClose={close} onSaved={vi.fn()} />);
    fireEvent.change(screen.getByLabelText('Prompt'), { target: { value: 'My unsaved prompt' } });
    await userEvent.click(screen.getByRole('button', { name: 'Save draft' }));
    await screen.findByText(/The draft changed elsewhere/);
    expect(screen.getByLabelText('Prompt')).toHaveProperty('value', 'My unsaved prompt');
    expect(screen.getByLabelText('Prompt').closest('fieldset')).toHaveProperty('disabled', false);
    expect(save.mock.calls[0]?.[1]).toMatchObject({ expectedRevision: 1, draft: { definition: { prompt: 'My unsaved prompt' } } });
    await userEvent.click(screen.getByRole('button', { name: 'Cancel' }));
    expect(window.confirm).toHaveBeenCalledWith('Discard unsaved changes?');
    expect(close).toHaveBeenCalled();
  });

  it('freezes complete save payload and key across locale/remount and later server changes', async () => {
    const save = vi.spyOn(platformClient, 'saveAgentTemplateDraft').mockRejectedValueOnce(new Error('Lost response')).mockResolvedValue(template);
    const saved = vi.fn();
    const view = mount(<AgentTemplateEditor template={template} onClose={vi.fn()} onSaved={saved} />);
    fireEvent.change(screen.getByLabelText('Prompt'), { target: { value: 'Frozen prompt' } });
    await userEvent.click(screen.getByRole('button', { name: 'Save draft' }));
    await screen.findByRole('button', { name: 'Retry submission' });
    // Provider reactivity injection, not a user interaction through the modal backdrop.
    fireEvent.change(screen.getByTestId('language-select'), { target: { value: 'zh-CN' } });
    view.unmount();
    mount(<AgentTemplateEditor template={{ ...template, draftRevision: 8 }} onClose={vi.fn()} onSaved={saved} />);
    expect(screen.getByLabelText('提示词')).toHaveProperty('value', 'Frozen prompt');
    expect(screen.getByLabelText('提示词').closest('fieldset')).toHaveProperty('disabled', true);
    expect(document.activeElement).toBe(screen.getByRole('button', { name: '重试提交' }));
    await userEvent.tab();
    expect(document.activeElement).toBe(screen.getByRole('button', { name: '关闭对话框' }));
    await userEvent.click(screen.getByRole('button', { name: '重试提交' }));
    await waitFor(() => expect(saved).toHaveBeenCalled());
    expect(save.mock.calls[0]).toEqual(save.mock.calls[1]);
    expect(save.mock.calls[1]?.[1].expectedRevision).toBe(1);
  });

  it('saves structurally valid drafts during Host outage but rejects unsupported schema', async () => {
    vi.mocked(platformClient.listRuntimes).mockRejectedValue(new Error('Offline catalog'));
    const save = vi.spyOn(platformClient, 'saveAgentTemplateDraft').mockResolvedValue(template);
    const saved = vi.fn();
    mount(<AgentTemplateEditor template={template} onClose={vi.fn()} onSaved={saved} />);
    fireEvent.change(screen.getByLabelText('Input schema'), { target: { value: '{"$ref":"https://bad"}' } });
    await userEvent.click(screen.getByRole('button', { name: 'Save draft' }));
    await screen.findByText('Use the supported bounded schema format.');
    expect(save).not.toHaveBeenCalled();
    fireEvent.change(screen.getByLabelText('Input schema'), { target: { value: JSON.stringify(template.draft.definition.inputSchema) } });
    await userEvent.click(screen.getByRole('button', { name: 'Save draft' }));
    await waitFor(() => expect(saved).toHaveBeenCalled());
  });

  it('publishes saved revision with exact retry identity despite Host outage and locale change', async () => {
    const publish = vi.spyOn(platformClient, 'publishAgentTemplate').mockRejectedValueOnce(new Error('Lost response')).mockResolvedValue(published);
    const view = mount(detail(), `/templates/${template.id}`);
    await userEvent.click(await screen.findByRole('button', { name: 'Publish template version' }));
    fireEvent.change(screen.getByLabelText('Version'), { target: { value: '1.0.0' } });
    await userEvent.selectOptions(screen.getByLabelText('Runtime'), runtime.id);
    const buttons = await screen.findAllByRole('button', { name: 'Publish template version' });
    await waitFor(() => expect(buttons[1]).toHaveProperty('disabled', false));
    await userEvent.click(buttons[1]!);
    await screen.findByRole('button', { name: 'Retry submission' });
    // Provider reactivity injection, not a user interaction through the modal backdrop.
    fireEvent.change(screen.getByTestId('language-select'), { target: { value: 'zh-CN' } });
    view.unmount();
    vi.mocked(platformClient.getAgentCatalog).mockRejectedValue(new Error('Catalog offline'));
    mount(detail(), `/templates/${template.id}`);
    await userEvent.click(await screen.findByRole('button', { name: '发布模板版本' }));
    await userEvent.click(await screen.findByRole('button', { name: '重试提交' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(publish.mock.calls[0]).toEqual(publish.mock.calls[1]);
    expect(publish.mock.calls[0]?.[1]).toEqual({ expectedRevision: 1, version: '1.0.0', runtimeId: runtime.id, catalogDigest: digest });
  });

  it('blocks template publication on incompatible release and exposes immutable version details', async () => {
    vi.mocked(platformClient.getAgentCatalog).mockResolvedValue({ ...catalog, compositions: [{ ...catalog.compositions[0]!, runtimeReleaseDigest: `sha256:${'b'.repeat(64)}` }] });
    const view = mount(detail(), `/templates/${template.id}`);
    await userEvent.click(await screen.findByRole('button', { name: 'Publish template version' }));
    await userEvent.selectOptions(screen.getByLabelText('Runtime'), runtime.id);
    await screen.findByText('This Runtime does not provide the template’s exact release and composition.');
    expect(screen.getAllByRole('button', { name: 'Publish template version' })[1]).toHaveProperty('disabled', true);
    view.unmount();
    mount(<Routes><Route path="/templates/:templateId/versions/:versionId" element={<AgentTemplateVersionPage />} /></Routes>, `/templates/${template.id}/versions/${published.id}`);
    await screen.findByRole('heading', { name: 'Reusable report / 1.0.0' });
    expect(screen.queryByRole('button', { name: 'Edit draft' })).toBeNull();
    await userEvent.selectOptions(screen.getByTestId('language-select'), 'zh-CN');
    expect(screen.getByText('Library prompt 原文')).toBeTruthy();
    expect(screen.getByText('此版本不可变。发布声明式 Agent 时，可从模板库选择器复制它。')).toBeTruthy();
  });

  it('copies only a selected published version, confirms dirty replacement, and blocks release drift', async () => {
    const agent = { id: '85000000-0000-4000-8000-000000000001', name: 'New Agent', owner: 'team', createdAt: timestamp };
    const { client } = mount(<ManagedPublicationDialog agents={[agent]} initialAgentId={agent.id} onClose={vi.fn()} />);
    await screen.findByRole('option', { name: 'installed-report' });
    await userEvent.selectOptions(screen.getByLabelText('Publication mode'), 'declarative');
    await userEvent.click(screen.getByText('Choose a published library template'));
    await screen.findByRole('option', { name: 'Reusable report' });
    await userEvent.selectOptions(screen.getByLabelText('Library template'), template.id);
    await screen.findByRole('option', { name: '1.0.0 · Reusable report' });
    await userEvent.selectOptions(screen.getByLabelText('Published template version'), published.id);
    fireEvent.change(screen.getByLabelText('Prompt'), { target: { value: 'Keep my work' } });
    vi.mocked(window.confirm).mockReturnValueOnce(false);
    await userEvent.click(screen.getByRole('button', { name: 'Copy version into declaration' }));
    expect(screen.getByLabelText('Prompt')).toHaveProperty('value', 'Keep my work');
    await userEvent.click(screen.getByRole('button', { name: 'Copy version into declaration' }));
    expect(screen.getByLabelText('Prompt')).toHaveProperty('value', published.draft.definition.prompt);
    expect(screen.getByRole('checkbox', { name: /required-tool/ })).toHaveProperty('disabled', true);
    fireEvent.change(screen.getByLabelText('Version'), { target: { value: '1.0.0' } });
    await act(async () => { client.setQueryData(queryKeys.agentCatalog(runtime.id), { ...catalog, compositions: [{ ...catalog.compositions[0]!, runtimeReleaseDigest: `sha256:${'b'.repeat(64)}` }] }); });
    expect(screen.getByLabelText('Prompt')).toHaveProperty('value', published.draft.definition.prompt);
    await waitFor(() => expect(screen.getByRole('button', { name: 'Publish version' })).toHaveProperty('disabled', true));
  });

  it('keeps the recovered declarative release pinned after definitive rejection without blocking installed mode', async () => {
    const agent = { id: '85000000-0000-4000-8000-000000000002', name: 'Recovered Agent', owner: 'team', createdAt: timestamp };
    const publish = vi.spyOn(platformClient, 'publishAgentVersion').mockRejectedValueOnce(new Error('Lost response')).mockRejectedValueOnce(new PlatformApiError(409, 'publication-catalog-stale'));
    const element = <ManagedPublicationDialog agents={[agent]} initialAgentId={agent.id} onClose={vi.fn()} />;
    const view = mount(element);
    await screen.findByRole('option', { name: 'installed-report' });
    await userEvent.selectOptions(screen.getByLabelText('Publication mode'), 'declarative');
    fireEvent.change(screen.getByLabelText('Prompt'), { target: { value: 'Recovered unsaved declaration' } });
    fireEvent.change(screen.getByLabelText('Version'), { target: { value: '1.0.0' } });
    await userEvent.click(screen.getByRole('button', { name: 'Publish version' }));
    await screen.findByRole('button', { name: 'Retry submission' });
    view.unmount();
    vi.mocked(platformClient.getAgentCatalog).mockResolvedValue({ ...catalog, compositions: [{ ...catalog.compositions[0]!, runtimeReleaseDigest: `sha256:${'b'.repeat(64)}` }] });
    mount(element);
    await userEvent.click(screen.getByRole('button', { name: 'Retry submission' }));
    await screen.findByText('The approved catalog changed. Refresh it and review the publication.');
    expect(publish.mock.calls[0]).toEqual(publish.mock.calls[1]);
    expect(screen.getByLabelText('Prompt')).toHaveProperty('value', 'Recovered unsaved declaration');
    expect(screen.getByLabelText('Prompt').closest('fieldset')).toHaveProperty('disabled', false);
    expect(screen.getByRole('button', { name: 'Publish version' })).toHaveProperty('disabled', true);
    await userEvent.selectOptions(screen.getByLabelText('Publication mode'), 'prebuilt');
    expect(screen.getByRole('button', { name: 'Publish version' })).toHaveProperty('disabled', false);
  });

  it('confirms only dirty declaration replacement and supports native Enter save', async () => {
    const save = vi.spyOn(platformClient, 'saveAgentTemplateDraft').mockResolvedValue(template);
    const saved = vi.fn();
    mount(<AgentTemplateEditor template={template} onClose={vi.fn()} onSaved={saved} />);
    fireEvent.change(screen.getByLabelText('Prompt'), { target: { value: 'Keep draft' } });
    await userEvent.click(screen.getByText('Start from installed defaults'));
    await userEvent.selectOptions(screen.getByLabelText('Runtime'), runtime.id);
    vi.mocked(window.confirm).mockReturnValueOnce(false);
    await userEvent.click(await screen.findByRole('button', { name: 'Copy installed defaults: installed-report' }));
    expect(screen.getByLabelText('Prompt')).toHaveProperty('value', 'Keep draft');
    await userEvent.click(screen.getByLabelText('Name'));
    await userEvent.keyboard('{Enter}');
    await waitFor(() => expect(saved).toHaveBeenCalled());
    expect(save).toHaveBeenCalledTimes(1);
    expect(save.mock.calls[0]?.[1].draft.definition.prompt).toBe('Keep draft');
  });

  it('publishes the copied version data independently of later mutable draft updates', async () => {
    const agent = { id: '85000000-0000-4000-8000-000000000003', name: 'Copied Agent', owner: 'team', createdAt: timestamp };
    const publish = vi.spyOn(platformClient, 'publishAgentVersion').mockResolvedValue({ id: published.id, agentId: agent.id, version: '1.0.0', digest, artifactUri: 'weaver-agent-data://sha256/example', manifest: {}, createdAt: timestamp });
    const { client } = mount(<ManagedPublicationDialog agents={[agent]} initialAgentId={agent.id} onClose={vi.fn()} />);
    await screen.findByRole('option', { name: 'installed-report' });
    await userEvent.selectOptions(screen.getByLabelText('Publication mode'), 'declarative');
    await userEvent.click(screen.getByText('Choose a published library template'));
    await screen.findByRole('option', { name: 'Reusable report' });
    await userEvent.selectOptions(screen.getByLabelText('Library template'), template.id);
    await screen.findByRole('option', { name: '1.0.0 · Reusable report' });
    await userEvent.selectOptions(screen.getByLabelText('Published template version'), published.id);
    await userEvent.click(screen.getByRole('button', { name: 'Copy version into declaration' }));
    await act(async () => { client.setQueryData(queryKeys.template(template.id), { ...template, draftRevision: 2, draft: { ...template.draft, definition: { ...template.draft.definition, prompt: 'Later edit' } } }); });
    fireEvent.change(screen.getByLabelText('Version'), { target: { value: '1.0.0' } });
    await userEvent.click(screen.getByRole('button', { name: 'Publish version' }));
    await waitFor(() => expect(publish).toHaveBeenCalledTimes(1));
    expect(publish.mock.calls[0]?.[1]).toEqual({ version: '1.0.0', source: { kind: 'declarative', runtimeId: runtime.id, compositionId: 'report/v1', runtimeReleaseDigest: digest, catalogDigest: digest, definition: published.draft.definition } });
  });
});
