import { useEffect, useState, type FormEvent } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { AgentPublicationDefinitionSchema, CreateAgentTemplateRequestSchema } from '@ecochain/weaver-runtime-adapter-contracts';
import { platformClient } from '../api/client';
import { declarativeInstalledAgents, supportsDeclaration } from '../api/composition-capabilities';
import type { AgentTemplate, AgentTemplateDraft, CreateAgentTemplateRequest, CreateAgentTemplatePublicationRequest, SaveAgentTemplateDraftRequest } from '../api/contracts';
import { queryKeys } from '../api/query-keys';
import { useFrozenCommand } from '../api/frozen-command';
import { Dialog } from '../components/Dialog';
import { PageHeader } from '../components/PageHeader';
import { ErrorState, LoadingState } from '../components/States';
import { useNetworkOnline } from '../components/NetworkStatus';
import { runtimeActionQueryOptions, useActionableRuntimes } from '../components/RuntimeActionEligibility';
import { useI18n } from '../i18n';
import { validateBoundedSchema } from './ManagedPublicationDialog';

const blankSchema = { type: 'object', properties: {}, required: [], additionalProperties: false };

export function AgentTemplatesPage(): JSX.Element {
  const { t } = useI18n();
  const [cursor, setCursor] = useState<string>();
  const [creating, setCreating] = useState(false);
  const navigate = useNavigate();
  const query = useQuery({ queryKey: queryKeys.templatePage(cursor), queryFn: () => platformClient.listAgentTemplates(cursor) });
  return <section><PageHeader title={t('Templates')} description={t('Reusable declarations, immutable published versions. Templates do not deploy or run Agents.')} actions={<button className="button button--primary" onClick={() => setCreating(true)}>{t('New template')}</button>} />
    <p className="muted-copy">{t('Local platform users can manage templates. Production user and tenant permissions are not available yet. Do not enter credentials.')}</p>
    <section className="surface">{query.isPending ? <LoadingState /> : null}{query.isError ? <ErrorState error={query.error} retry={() => void query.refetch()} /> : null}
      {query.data?.items.length === 0 ? <p className="info-panel">{t('No templates yet. Create a draft to get started.')}</p> : null}
      {query.data?.items.map((item) => <Link className="resource-row" key={item.id} to={`/templates/${item.id}`}><span><strong>{item.name}</strong><small>{item.description}</small></span><span>{t('Draft revision')} {item.draftRevision} →</span></Link>)}
      <TemplatePagination cursor={cursor} nextCursor={query.data?.nextCursor} busy={query.isFetching || query.isError} onChange={setCursor} />
    </section>{creating ? <AgentTemplateEditor onClose={() => setCreating(false)} onSaved={(item) => navigate(`/templates/${item.id}`)} /> : null}
  </section>;
}

export function AgentTemplateDetailPage(): JSX.Element {
  const { templateId = '' } = useParams();
  return <TemplateDetail key={templateId} templateId={templateId} />;
}

function TemplateDetail({ templateId }: { readonly templateId: string }): JSX.Element {
  const { t, formatDate } = useI18n();
  const [editing, setEditing] = useState(false);
  const [publishing, setPublishing] = useState(false);
  const [cursor, setCursor] = useState<string>();
  const query = useQuery({ queryKey: queryKeys.template(templateId), queryFn: () => platformClient.getAgentTemplate(templateId) });
  const versions = useQuery({ queryKey: queryKeys.templateVersionPage(templateId, cursor), queryFn: () => platformClient.listAgentTemplateVersions(templateId, cursor) });
  if (query.isPending) return <LoadingState />;
  if (query.isError && !query.data) return <ErrorState error={query.error} retry={() => void query.refetch()} />;
  const item = query.data;
  return <section><PageHeader title={item.name} description={item.description} meta={<Link to="/templates">{t('← Templates')}</Link>} actions={<><button className="button button--ghost" disabled={editing || publishing || query.isFetching} onClick={() => void query.refetch()}>{t('Reload draft')}</button><button className="button button--secondary" onClick={() => setEditing(true)}>{t('Edit draft')}</button><button className="button button--primary" onClick={() => setPublishing(true)}>{t('Publish template version')}</button></>} />
    {query.isError ? <ErrorState error={query.error} retry={() => void query.refetch()} /> : null}
    <section className="surface info-panel"><h2>{t('Draft revision')} {item.draftRevision}</h2><TemplateDeclaration draft={item.draft} /></section>
    <section className="surface resource-detail-section"><div className="surface__bar"><strong>{t('Immutable versions')}</strong></div>
      {versions.isPending ? <LoadingState /> : null}{versions.isError ? <ErrorState error={versions.error} retry={() => void versions.refetch()} /> : null}
      {versions.data?.items.length === 0 ? <p className="info-panel">{t('No published versions. Save and publish a draft before using this template.')}</p> : null}
      {versions.data?.items.map((version) => <Link className="resource-row" key={version.id} to={`/templates/${templateId}/versions/${version.id}`}><span><strong>{version.name} / {version.version}</strong><small>{formatDate(version.createdAt)}</small></span><span>{t('Draft revision')} {version.draftRevision} →</span></Link>)}
      <TemplatePagination cursor={cursor} nextCursor={versions.data?.nextCursor} busy={versions.isFetching || versions.isError} onChange={setCursor} />
    </section>
    {editing ? <AgentTemplateEditor template={item} onClose={() => setEditing(false)} onSaved={() => setEditing(false)} /> : null}
    {publishing ? <TemplatePublication template={item} onClose={() => setPublishing(false)} /> : null}
  </section>;
}

export function AgentTemplateVersionPage(): JSX.Element {
  const { t } = useI18n();
  const { templateId = '', versionId = '' } = useParams();
  const query = useQuery({ queryKey: queryKeys.templateVersion(templateId, versionId), queryFn: () => platformClient.getAgentTemplateVersion(templateId, versionId) });
  if (query.isPending) return <LoadingState />;
  if (query.isError) return <ErrorState error={query.error} retry={() => void query.refetch()} />;
  const item = query.data;
  return <section><PageHeader title={`${item.name} / ${item.version}`} description={t('This version is immutable. Copy it from the library picker when publishing a declarative Agent.')} meta={<Link to={`/templates/${templateId}`}>{t('← Template draft')}</Link>} />
    <section className="surface info-panel"><p>{item.description}</p><p>{t('Draft revision')} {item.draftRevision}</p><p className="mono">{item.digest}</p><TemplateDeclaration draft={item.draft} /><details><summary>{t('Technical details')}</summary><pre className="json-block">{JSON.stringify({ id: item.id, runtimeId: item.runtimeId, catalogDigest: item.catalogDigest, hostStateLineageId: item.hostStateLineageId, createdAt: item.createdAt }, null, 2)}</pre></details></section>
  </section>;
}

export function TemplateDeclaration({ draft }: { readonly draft: AgentTemplateDraft }): JSX.Element {
  const { t } = useI18n();
  return <div className="template-declaration"><dl><dt>{t('Composition')}</dt><dd>{draft.compositionId}</dd><dt>{t('Runtime release digest')}</dt><dd className="mono">{draft.runtimeReleaseDigest}</dd></dl><h3>{t('Prompt')}</h3><pre className="json-block">{draft.definition.prompt}</pre><h3>{t('Approved tools')}</h3><p>{draft.definition.tools.join(', ') || t('No tools required')}</p><details><summary>{t('Input schema')}</summary><pre className="json-block">{JSON.stringify(draft.definition.inputSchema, null, 2)}</pre></details><details><summary>{t('Output schema')}</summary><pre className="json-block">{JSON.stringify(draft.definition.outputSchema, null, 2)}</pre></details></div>;
}

export function TemplatePagination({ cursor, nextCursor, busy, onChange }: { readonly cursor: string | undefined; readonly nextCursor: string | null | undefined; readonly busy: boolean; readonly onChange: (cursor: string | undefined) => void }): JSX.Element {
  const { t } = useI18n();
  return <div className="pagination"><button type="button" className="button button--ghost" disabled={!cursor || busy} onClick={() => onChange(undefined)}>{t('First page')}</button><button type="button" className="button button--ghost" disabled={!nextCursor || busy} onClick={() => onChange(nextCursor ?? undefined)}>{t('Next page')}</button></div>;
}

export function AgentTemplateEditor({ template, onClose, onSaved }: { readonly template?: AgentTemplate; readonly onClose: () => void; readonly onSaved: (item: AgentTemplate) => void }): JSX.Element {
  const { t } = useI18n();
  const online = useNetworkOnline();
  const cache = useQueryClient();
  const command = useFrozenCommand<CreateAgentTemplateRequest | SaveAgentTemplateDraftRequest>(`template-save:${template?.id ?? 'new'}`);
  const initial = command.snapshot ?? template;
  const [name, setName] = useState(initial?.name ?? '');
  const [description, setDescription] = useState(initial?.description ?? '');
  const [revision] = useState(command.snapshot && 'expectedRevision' in command.snapshot ? command.snapshot.expectedRevision : template?.draftRevision);
  const [compositionId, setCompositionId] = useState(initial?.draft.compositionId ?? '');
  const [release, setRelease] = useState(initial?.draft.runtimeReleaseDigest ?? '');
  const [prompt, setPrompt] = useState(initial?.draft.definition.prompt ?? '');
  const [tools, setTools] = useState(initial?.draft.definition.tools.join('\n') ?? '');
  const [input, setInput] = useState(JSON.stringify(initial?.draft.definition.inputSchema ?? blankSchema, null, 2));
  const [output, setOutput] = useState(JSON.stringify(initial?.draft.definition.outputSchema ?? blankSchema, null, 2));
  const [runtimeId, setRuntimeId] = useState('');
  const [validation, setValidation] = useState<Error | null>(null);
  const [dirty, setDirty] = useState(false);
  const [declarationDirty, setDeclarationDirty] = useState(false);
  const markDeclarationDirty = (): void => { setDirty(true); setDeclarationDirty(true); };
  const runtimes = useQuery({ queryKey: queryKeys.runtimes, queryFn: () => platformClient.listRuntimes(), ...runtimeActionQueryOptions });
  const actionableRuntimes = useActionableRuntimes(runtimes);
  useEffect(() => {
    setRuntimeId((current) => actionableRuntimes.some((runtime) => runtime.id === current) ? current : '');
  }, [actionableRuntimes]);
  const catalog = useQuery({ queryKey: queryKeys.agentCatalog(runtimeId), queryFn: () => platformClient.getAgentCatalog(runtimeId), enabled: Boolean(runtimeId) });
  const mutation = useMutation({ mutationFn: (request: CreateAgentTemplateRequest | SaveAgentTemplateDraftRequest) => command.execute(request, (frozen, key) => template ? platformClient.saveAgentTemplateDraft(template.id, frozen as SaveAgentTemplateDraftRequest, key) : platformClient.createAgentTemplate(frozen, key)), onSuccess: async (item) => { await Promise.all([cache.invalidateQueries({ queryKey: queryKeys.templates }), cache.invalidateQueries({ queryKey: queryKeys.template(item.id) })]); onSaved(item); } });
  const locked = command.snapshot !== undefined || mutation.isPending;
  const close = (): void => { if (!mutation.isPending && (!dirty || command.snapshot || window.confirm(t('Discard unsaved changes?')))) onClose(); };
  function submit(event: FormEvent<HTMLFormElement>): void {
    event.preventDefault();
    if (!online || mutation.isPending) return;
    if (command.snapshot) { mutation.mutate(command.snapshot); return; }
    try {
      const inputSchema: unknown = JSON.parse(input); const outputSchema: unknown = JSON.parse(output);
      validateBoundedSchema(inputSchema); validateBoundedSchema(outputSchema);
      const request = { name: name.trim(), description, draft: { compositionId: compositionId.trim(), runtimeReleaseDigest: release.trim(), definition: { prompt, tools: [...new Set(tools.split('\n').map((tool) => tool.trim()).filter(Boolean))].sort(), inputSchema, outputSchema } } };
      if (!CreateAgentTemplateRequestSchema.safeParse(request).success) throw new Error('Check the template name, declaration and release digest.');
      setValidation(null); mutation.mutate(revision ? { ...request, expectedRevision: revision } : request);
    } catch (error) { setValidation(error instanceof SyntaxError ? new Error('Use the supported bounded schema format.') : error as Error); }
  }
  return <Dialog title={t(template ? 'Edit draft' : 'New template')} onClose={close}><form onSubmit={submit}>
    <p>{t('Drafts can be saved without a live Runtime. Publication validates approved tools and schemas. Never store credentials in templates.')}</p>
    {command.snapshot ? <p role="status">{t('Outcome unknown. Fields are frozen; retry sends the exact same request and identity.')}</p> : null}
    <fieldset className="onboarding-fields" disabled={locked}>
      <label className="field"><span>{t('Name')}</span><input maxLength={160} value={name} onChange={(event) => { setDirty(true); setName(event.target.value); }} /></label>
      <label className="field"><span>{t('Description')}</span><textarea maxLength={4000} rows={2} value={description} onChange={(event) => { setDirty(true); setDescription(event.target.value); }} /></label>
      <details><summary>{t('Start from installed defaults')}</summary><label className="field"><span>{t('Runtime')}</span><select value={runtimeId} onChange={(event) => setRuntimeId(event.target.value)}><option value="">{t('Select an online Runtime')}</option>{actionableRuntimes.map((runtime) => <option key={runtime.id} value={runtime.id}>{runtime.name}</option>)}</select></label>
        {runtimeId && catalog.isPending ? <LoadingState /> : null}{runtimes.isError ? <ErrorState error={runtimes.error} retry={() => void runtimes.refetch()} /> : null}{catalog.isError ? <ErrorState error={catalog.error} retry={() => void catalog.refetch()} /> : null}
        {actionableRuntimes.length === 0 && !runtimes.isPending ? <p role="status">{t('No online Runtimes are available for this action.')}</p> : null}
        {(catalog.data ? declarativeInstalledAgents(catalog.data) : []).map((artifact) => <button type="button" className="button button--secondary" key={artifact.artifactId} disabled={catalog.isError || catalog.isFetching} onClick={() => {
          if (declarationDirty && !window.confirm(t('Replace the current declaration with this template?'))) return;
          try { const document = JSON.parse(artifact.artifactDocumentCanonical) as Record<string, unknown>; const definition = AgentPublicationDefinitionSchema.parse({ prompt: document.prompt, tools: document.tools, inputSchema: document.inputSchema, outputSchema: document.outputSchema }); setCompositionId(artifact.artifact.manifest.compositionId); setRelease(artifact.artifact.manifest.runtimeReleaseDigest); setPrompt(definition.prompt); setTools(definition.tools.join('\n')); setInput(JSON.stringify(definition.inputSchema, null, 2)); setOutput(JSON.stringify(definition.outputSchema, null, 2)); markDeclarationDirty(); } catch { setValidation(new Error('The installed template is invalid. Refresh the catalog.')); }
        }}>{t('Copy installed defaults')}: {artifact.artifactId}</button>)}
        {catalog.data && declarativeInstalledAgents(catalog.data).length === 0 ? <p>{t('No editable installed defaults. Fixed presets are published through Installed Agent mode, not the template editor.')}</p> : null}
      </details>
      <label className="field"><span>{t('Composition')}</span><input value={compositionId} maxLength={128} onChange={(event) => { markDeclarationDirty(); setCompositionId(event.target.value); }} /></label>
      <label className="field"><span>{t('Runtime release digest')}</span><input value={release} onChange={(event) => { markDeclarationDirty(); setRelease(event.target.value); }} placeholder="sha256:…" /></label>
      <label className="field"><span>{t('Prompt')}</span><textarea rows={6} maxLength={64000} value={prompt} onChange={(event) => { markDeclarationDirty(); setPrompt(event.target.value); }} /></label>
      <label className="field"><span>{t('Tool identifiers (one per line)')}</span><textarea rows={3} value={tools} onChange={(event) => { markDeclarationDirty(); setTools(event.target.value); }} /></label>
      <p className="muted-copy">{t('Supported schema: object, array, string, integer, boolean, null and scalar enum. Objects require properties, required and additionalProperties: false. No code or external references.')}</p>
      <label className="field"><span>{t('Input schema')}</span><textarea rows={7} spellCheck={false} value={input} onChange={(event) => { markDeclarationDirty(); setInput(event.target.value); }} /></label>
      <label className="field"><span>{t('Output schema')}</span><textarea rows={7} spellCheck={false} value={output} onChange={(event) => { markDeclarationDirty(); setOutput(event.target.value); }} /></label>
    </fieldset>
    {validation ? <ErrorState error={validation} /> : null}{mutation.error ? <ErrorState error={mutation.error} /> : null}
    <div className="dialog__actions"><button type="button" className="button button--ghost" disabled={mutation.isPending} onClick={close}>{t('Cancel')}</button><button type="submit" data-initial-focus={command.snapshot ? 'true' : undefined} className="button button--primary" disabled={!online || mutation.isPending}>{mutation.isPending ? t('Saving…') : command.snapshot ? t('Retry submission') : t('Save draft')}</button></div>
  </form></Dialog>;
}

function TemplatePublication({ template, onClose }: { readonly template: AgentTemplate; readonly onClose: () => void }): JSX.Element {
  const { t } = useI18n();
  const online = useNetworkOnline();
  const cache = useQueryClient();
  const command = useFrozenCommand<CreateAgentTemplatePublicationRequest>(`template-publish:${template.id}`);
  const [runtimeId, setRuntimeId] = useState(command.snapshot?.runtimeId ?? '');
  const [version, setVersion] = useState(command.snapshot?.version ?? '');
  const [revision] = useState(command.snapshot?.expectedRevision ?? template.draftRevision);
  const runtimes = useQuery({ queryKey: queryKeys.runtimes, queryFn: () => platformClient.listRuntimes(), ...runtimeActionQueryOptions });
  const actionableRuntimes = useActionableRuntimes(runtimes);
  useEffect(() => {
    if (command.snapshot) return;
    setRuntimeId((current) => actionableRuntimes.some((runtime) => runtime.id === current) ? current : '');
  }, [actionableRuntimes, command.snapshot]);
  const catalog = useQuery({ queryKey: queryKeys.agentCatalog(runtimeId), queryFn: () => platformClient.getAgentCatalog(runtimeId), enabled: Boolean(runtimeId), staleTime: 0 });
  const compatible = catalog.data?.compositions.some((item) => supportsDeclaration(item) && item.compositionId === template.draft.compositionId && item.runtimeReleaseDigest === template.draft.runtimeReleaseDigest);
  const mutation = useMutation({ mutationFn: (input: CreateAgentTemplatePublicationRequest) => command.execute(input, (frozen, key) => platformClient.publishAgentTemplate(template.id, frozen, key)), onSuccess: async () => { await cache.invalidateQueries({ queryKey: queryKeys.templateVersions(template.id) }); onClose(); } });
  const close = (): void => { if (!mutation.isPending) onClose(); };
  return <Dialog title={t('Publish template version')} onClose={close}><form onSubmit={(event) => { event.preventDefault(); if (!online || mutation.isPending) return; if (command.snapshot) mutation.mutate(command.snapshot); else if (compatible && catalog.data && !catalog.isError && !catalog.isFetching && version.trim()) mutation.mutate({ expectedRevision: revision, version: version.trim(), runtimeId: runtimeId.trim(), catalogDigest: catalog.data.catalogDigest.trim() }); }}>
    <p>{t('Publication freezes the saved draft. It does not deploy an Agent or grant execution readiness.')}</p><p>{t('Draft revision')} {revision}</p>
    {command.snapshot ? <p role="status">{t('Outcome unknown. Fields are frozen; retry sends the exact same request and identity.')}</p> : null}
    <fieldset className="onboarding-fields" disabled={Boolean(command.snapshot) || mutation.isPending}>
      <label className="field"><span>{t('Version')}</span><input maxLength={100} value={version} onChange={(event) => setVersion(event.target.value)} /></label>
      <label className="field"><span>{t('Runtime')}</span><select value={runtimeId} onChange={(event) => setRuntimeId(event.target.value)}><option value="">{t('Select an online Runtime')}</option>{(command.snapshot && runtimes.data?.items.find((item) => item.id === runtimeId) ? [runtimes.data.items.find((item) => item.id === runtimeId)!] : actionableRuntimes).map((runtime) => <option key={runtime.id} value={runtime.id}>{runtime.name}</option>)}</select></label>
    </fieldset>
    {runtimes.isPending || (runtimeId && catalog.isPending) ? <LoadingState /> : null}{runtimes.isError ? <ErrorState error={runtimes.error} retry={() => void runtimes.refetch()} /> : null}{catalog.isError ? <ErrorState error={catalog.error} retry={() => void catalog.refetch()} /> : null}
    {!command.snapshot && actionableRuntimes.length === 0 && !runtimes.isPending ? <p role="status">{t('No online Runtimes are available for this action.')}</p> : null}
    {catalog.data && !compatible ? <p role="status">{t('This Runtime does not provide the template’s exact release and composition.')}</p> : null}
    {runtimeId && !command.snapshot ? <button type="button" className="button button--ghost" onClick={() => void catalog.refetch()}>{t('Refresh approved catalog')}</button> : null}
    {mutation.error ? <ErrorState error={mutation.error} /> : null}
    <div className="dialog__actions"><button type="button" className="button button--ghost" disabled={mutation.isPending} onClick={close}>{t('Cancel')}</button><button type="submit" data-initial-focus={command.snapshot ? 'true' : undefined} className="button button--primary" disabled={!online || mutation.isPending || (!command.snapshot && (!compatible || catalog.isError || catalog.isFetching || !version.trim()))}>{mutation.isPending ? t('Saving…') : command.snapshot ? t('Retry submission') : t('Publish template version')}</button></div>
  </form></Dialog>;
}
