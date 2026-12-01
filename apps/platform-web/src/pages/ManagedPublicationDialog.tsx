import { useEffect, useRef, useState, type FormEvent } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { AgentPublicationDefinitionSchema, CreateAgentPublicationRequestSchema } from '@ecochain/weaver-runtime-adapter-contracts';
import type { AgentDefinition, CreateAgentPublicationRequest } from '../api/contracts';
import { platformClient } from '../api/client';
import { declarativeInstalledAgents, supportsDeclaration } from '../api/composition-capabilities';
import { queryKeys } from '../api/query-keys';
import { useFrozenCommand } from '../api/frozen-command';
import { Dialog } from '../components/Dialog';
import { ErrorState, LoadingState } from '../components/States';
import { useNetworkOnline } from '../components/NetworkStatus';
import { runtimeActionQueryOptions, useActionableRuntimes } from '../components/RuntimeActionEligibility';
import { useI18n } from '../i18n';
import { PublishedTemplatePicker } from './PublishedTemplatePicker';

const emptySchema = JSON.stringify({ type: 'object', properties: {}, required: [], additionalProperties: false }, null, 2);

/** Advisory editor validation only; Java and Host remain the authoritative schema gates. */
export function validateBoundedSchema(value: unknown, depth = 0): asserts value is Record<string, unknown> {
  const invalid = (): never => { throw new Error('Use the supported bounded schema format.'); };
  if (depth > 16 || !value || typeof value !== 'object' || Array.isArray(value)) invalid();
  const schema = value as Record<string, unknown>;
  const type = schema.type;
  let keys: string[];
  if (type === 'object') {
    keys = ['type', 'properties', 'required', 'additionalProperties'];
    if (schema.additionalProperties !== false || !schema.properties || typeof schema.properties !== 'object' || Array.isArray(schema.properties) || !Array.isArray(schema.required)) invalid();
    const properties = schema.properties as Record<string, unknown>;
    const required = schema.required as unknown[];
    if (Object.keys(properties).length > 128 || required.length > 128 || new Set(required).size !== required.length || required.some((key) => typeof key !== 'string' || !Object.hasOwn(properties, key))) invalid();
    Object.values(properties).forEach((child) => validateBoundedSchema(child, depth + 1));
  } else if (type === 'array') {
    keys = ['type', 'items'];
    validateBoundedSchema(schema.items, depth + 1);
  } else if (['string', 'integer', 'boolean', 'null'].includes(String(type))) {
    keys = ['type', 'enum'];
    if (schema.enum !== undefined && (!Array.isArray(schema.enum) || schema.enum.length === 0 || schema.enum.length > 128 || new Set(schema.enum.map((item) => JSON.stringify(item))).size !== schema.enum.length || schema.enum.some((item) => type === 'null' ? item !== null : type === 'integer' ? !Number.isSafeInteger(item) : typeof item !== type))) invalid();
  } else return invalid();
  if (Object.keys(schema).some((key) => !keys.includes(key))) invalid();
}

export function ManagedPublicationDialog({ agents, initialAgentId, onClose }: {
  readonly agents: readonly AgentDefinition[]; readonly initialAgentId: string; readonly onClose: () => void;
}): JSX.Element {
  const { t } = useI18n();
  const online = useNetworkOnline();
  const cache = useQueryClient();
  const command = useFrozenCommand<{ agentId: string; request: CreateAgentPublicationRequest }>('publication');
  const [agentId, setAgentId] = useState(command.snapshot?.agentId ?? (initialAgentId || agents[0]?.id || ''));
  const [mode, setMode] = useState<'prebuilt' | 'declarative'>(command.snapshot?.request.source.kind ?? 'prebuilt');
  const [version, setVersion] = useState(command.snapshot?.request.version ?? '');
  const [runtimeId, setRuntimeId] = useState(command.snapshot?.request.source.runtimeId ?? '');
  const [artifactId, setArtifactId] = useState(command.snapshot?.request.source.kind === 'prebuilt' ? command.snapshot.request.source.artifactId : '');
  const [compositionId, setCompositionId] = useState(command.snapshot?.request.source.kind === 'declarative' ? command.snapshot.request.source.compositionId : '');
  const [templateId, setTemplateId] = useState('');
  const initialDefinition = command.snapshot?.request.source.kind === 'declarative' ? command.snapshot.request.source.definition : undefined;
  const [prompt, setPrompt] = useState(initialDefinition?.prompt ?? '');
  const [tools, setTools] = useState<string[]>(initialDefinition?.tools ?? []);
  const [inputSchema, setInputSchema] = useState(initialDefinition ? JSON.stringify(initialDefinition.inputSchema, null, 2) : emptySchema);
  const [outputSchema, setOutputSchema] = useState(initialDefinition ? JSON.stringify(initialDefinition.outputSchema, null, 2) : emptySchema);
  const [validation, setValidation] = useState<Error | null>(null);
  const [declarationDirty, setDeclarationDirty] = useState(Boolean(initialDefinition));
  const [copiedTemplate, setCopiedTemplate] = useState<{ compositionId: string; runtimeReleaseDigest: string } | null>(command.snapshot?.request.source.kind === 'declarative' ? { compositionId: command.snapshot.request.source.compositionId, runtimeReleaseDigest: command.snapshot.request.source.runtimeReleaseDigest } : null);
  const seededComposition = useRef(initialDefinition ? `${runtimeId}:${compositionId}` : '');
  const runtimes = useQuery({ queryKey: queryKeys.runtimes, queryFn: () => platformClient.listRuntimes(), ...runtimeActionQueryOptions });
  const actionableRuntimes = useActionableRuntimes(runtimes);
  useEffect(() => {
    if (command.snapshot) return;
    setRuntimeId((current) => actionableRuntimes.some((runtime) => runtime.id === current) ? current : actionableRuntimes[0]?.id ?? '');
  }, [actionableRuntimes, command.snapshot]);
  const catalog = useQuery({ queryKey: queryKeys.agentCatalog(runtimeId), queryFn: () => platformClient.getAgentCatalog(runtimeId), enabled: Boolean(runtimeId), staleTime: 0 });
  const composition = catalog.data?.compositions.find((item) => item.compositionId === compositionId && supportsDeclaration(item));
  const copiedTemplateMismatch = copiedTemplate !== null && (copiedTemplate.compositionId !== composition?.compositionId || copiedTemplate.runtimeReleaseDigest !== composition?.runtimeReleaseDigest);
  const templates = catalog.data && composition ? declarativeInstalledAgents(catalog.data).filter((item) =>
    item.artifact.manifest.compositionId === composition.compositionId
    && item.artifact.manifest.runtimeReleaseDigest === composition.runtimeReleaseDigest) : [];
  const locked = command.snapshot !== undefined;
  // A matching operator-installed document supplies valid domain-specific defaults, never guessed business fields.
  useEffect(() => {
    if (!catalog.data || locked) return;
    setArtifactId((current) => catalog.data.prebuiltAgents.some((item) => item.artifactId === current) ? current : catalog.data.prebuiltAgents[0]?.artifactId ?? '');
    if (declarationDirty) return;
    const editable = catalog.data.compositions.filter(supportsDeclaration);
    setCompositionId((current) => editable.some((item) => item.compositionId === current) ? current : editable[0]?.compositionId ?? '');
  }, [catalog.data, locked, declarationDirty]);
  useEffect(() => {
    if (!composition || locked || declarationDirty || seededComposition.current === `${runtimeId}:${composition.compositionId}`) return;
    seededComposition.current = `${runtimeId}:${composition.compositionId}`;
    const template = catalog.data && declarativeInstalledAgents(catalog.data).find((item) =>
      item.artifact.manifest.compositionId === composition.compositionId
      && item.artifact.manifest.runtimeReleaseDigest === composition.runtimeReleaseDigest);
    setTemplateId(template?.artifactId ?? '');
    setTools([...composition.requiredTools]);
    if (template) {
      try {
        const document = JSON.parse(template.artifactDocumentCanonical) as Record<string, unknown>;
        const definition = AgentPublicationDefinitionSchema.parse({ prompt: document.prompt, tools: document.tools, inputSchema: document.inputSchema, outputSchema: document.outputSchema });
        setPrompt(definition.prompt); setTools(definition.tools); setInputSchema(JSON.stringify(definition.inputSchema, null, 2)); setOutputSchema(JSON.stringify(definition.outputSchema, null, 2));
      } catch { setValidation(new Error('The installed template is invalid. Refresh the catalog.')); }
    } else { setPrompt(''); setInputSchema(emptySchema); setOutputSchema(emptySchema); }
  }, [composition, catalog.data, locked, runtimeId, declarationDirty]);
  const mutation = useMutation({ mutationFn: (request: CreateAgentPublicationRequest) => command.execute({ agentId: agentId.trim(), request }, (frozen, key) => platformClient.publishAgentVersion(frozen.agentId, frozen.request, key)), onSuccess: async () => { await cache.invalidateQueries({ queryKey: queryKeys.agentVersions(agentId.trim()) }); onClose(); } });
  const close = (): void => { if (!mutation.isPending) onClose(); };
  function submit(event: FormEvent<HTMLFormElement>): void {
    event.preventDefault();
    if (!online || mutation.isPending) return;
    if (command.snapshot) { mutation.mutate(command.snapshot.request); return; }
    try {
      if (!catalog.data || catalog.isError || catalog.isFetching) throw new Error('Refresh the approved catalog before publishing.');
      let request: CreateAgentPublicationRequest;
      if (mode === 'prebuilt') request = { version: version.trim(), source: { kind: mode, runtimeId: runtimeId.trim(), artifactId: artifactId.trim(), catalogDigest: catalog.data.catalogDigest.trim() } };
      else {
        if (copiedTemplateMismatch) throw new Error('This Runtime does not provide the template’s exact release and composition.');
        if (!composition || !prompt.trim()) throw new Error('Select a composition and enter a prompt.');
        const input: unknown = JSON.parse(inputSchema); const output: unknown = JSON.parse(outputSchema);
        validateBoundedSchema(input); validateBoundedSchema(output);
        request = { version: version.trim(), source: { kind: mode, runtimeId: runtimeId.trim(), compositionId: compositionId.trim(), runtimeReleaseDigest: composition.runtimeReleaseDigest.trim(), catalogDigest: catalog.data.catalogDigest.trim(), definition: { prompt, tools: [...new Set([...tools, ...composition.requiredTools])].sort(), inputSchema: input, outputSchema: output } } };
      }
      if (!CreateAgentPublicationRequestSchema.safeParse(request).success) throw new Error('Check the version, source and declaration limits.');
      setValidation(null); mutation.mutate(request);
    } catch (error) { setValidation(error instanceof SyntaxError ? new Error('Use the supported bounded schema format.') : error as Error); }
  }
  return <Dialog title={t('Publish version')} eyebrow={t('Immutable Agent publication')} onClose={close}><form onSubmit={submit}>
    <p>{t('Choose installed capabilities or declare a new Agent. Publishing does not deploy or run it.')}</p>
    {locked ? <p role="status">{t('Outcome unknown. Fields are frozen; retry sends the exact same request and identity.')}</p> : null}
    <fieldset disabled={locked || mutation.isPending} className="onboarding-fields">
      <label className="field"><span>{t('Agent')}</span><select value={agentId} onChange={(event) => setAgentId(event.target.value)}>{agents.map((agent) => <option key={agent.id} value={agent.id}>{agent.name}</option>)}</select></label>
      <label className="field"><span>{t('Version')}</span><input value={version} maxLength={100} onChange={(event) => setVersion(event.target.value)} placeholder="1.0.0" /></label>
      <label className="field"><span>{t('Publication mode')}</span><select value={mode} onChange={(event) => setMode(event.target.value as 'prebuilt' | 'declarative')}><option value="prebuilt">{t('Installed Agent')}</option><option value="declarative">{t('Declarative Agent')}</option></select></label>
      <label className="field"><span>{t('Runtime')}</span><select value={runtimeId} onChange={(event) => { if (mode === 'declarative' && declarationDirty && !window.confirm(t('Replace the current declaration with this template?'))) return; setCopiedTemplate(null); setDeclarationDirty(false); setRuntimeId(event.target.value); setCompositionId(''); setArtifactId(''); }}><option value="">{t('Select an online Runtime')}</option>{(locked && runtimes.data?.items.find((item) => item.id === runtimeId) ? [runtimes.data.items.find((item) => item.id === runtimeId)!] : actionableRuntimes).map((runtime) => <option key={runtime.id} value={runtime.id}>{runtime.name}</option>)}</select></label>
      {mode === 'prebuilt' ? <label className="field"><span>{t('Installed artifact')}</span><select value={artifactId} onChange={(event) => setArtifactId(event.target.value)}>{catalog.data?.prebuiltAgents.map((artifact) => <option key={artifact.artifactId} value={artifact.artifactId}>{artifact.artifactId}</option>)}</select></label> : <>
        <label className="field"><span>{t('Composition')}</span><select value={compositionId} onChange={(event) => { if (declarationDirty && !window.confirm(t('Replace the current declaration with this template?'))) return; setCopiedTemplate(null); setDeclarationDirty(false); setCompositionId(event.target.value); }}>{catalog.data?.compositions.filter(supportsDeclaration).map((item) => <option key={item.compositionId} value={item.compositionId}>{item.compositionId}</option>)}</select></label>
        {catalog.data && !catalog.data.compositions.some(supportsDeclaration) ? <p role="status">{t('This Runtime provides fixed installed Agents only. Use Installed Agent mode; their presets cannot be edited here.')}</p> : null}
        {templates.length ? <label className="field"><span>{t('Template')}</span><select value={templateId} onChange={(event) => {
          const template = templates.find((item) => item.artifactId === event.target.value); if (!template) return;
          if (declarationDirty && !window.confirm(t('Replace the current declaration with this template?'))) return;
          setDeclarationDirty(false);
          setCopiedTemplate(null);
          try { const document = JSON.parse(template.artifactDocumentCanonical) as Record<string, unknown>; const definition = AgentPublicationDefinitionSchema.parse({ prompt: document.prompt, tools: document.tools, inputSchema: document.inputSchema, outputSchema: document.outputSchema }); setTemplateId(template.artifactId); setPrompt(definition.prompt); setTools(definition.tools); setInputSchema(JSON.stringify(definition.inputSchema, null, 2)); setOutputSchema(JSON.stringify(definition.outputSchema, null, 2)); } catch { setValidation(new Error('The installed template is invalid. Refresh the catalog.')); }
        }}>{templates.map((item) => <option key={item.artifactId} value={item.artifactId}>{item.artifactId}</option>)}</select></label> : null}
        <p className="muted-copy">{t('Templates fill prompt, tools and schemas. Required tools and composition-specific schema constraints remain enforced by the Runtime.')}</p>
        <PublishedTemplatePicker compositionId={composition?.compositionId} runtimeReleaseDigest={composition?.runtimeReleaseDigest} disabled={locked || mutation.isPending || catalog.isError || catalog.isFetching || !composition} onCopy={(selected) => { if (declarationDirty && !window.confirm(t('Replace the current declaration with this template?'))) return; const definition = selected.draft.definition; setCopiedTemplate({ compositionId: selected.draft.compositionId, runtimeReleaseDigest: selected.draft.runtimeReleaseDigest }); setPrompt(definition.prompt); setTools([...new Set([...definition.tools, ...(composition?.requiredTools ?? [])])].sort()); setInputSchema(JSON.stringify(definition.inputSchema, null, 2)); setOutputSchema(JSON.stringify(definition.outputSchema, null, 2)); setDeclarationDirty(true); setValidation(null); }} />
        {copiedTemplateMismatch ? <p role="status">{t('This Runtime does not provide the template’s exact release and composition.')}</p> : null}
        <fieldset disabled={!composition || locked || mutation.isPending} className="onboarding-fields">
        <label className="field"><span>{t('Prompt')}</span><textarea rows={6} maxLength={64000} value={prompt} onChange={(event) => { setDeclarationDirty(true); setPrompt(event.target.value); }} /></label>
        <fieldset><legend>{t('Approved tools')}</legend>{composition?.tools.length === 0 ? <p>{t('No tools required')}</p> : composition?.tools.map((tool) => <label className="tool-choice" key={tool}><input type="checkbox" checked={tools.includes(tool) || composition.requiredTools.includes(tool)} disabled={composition.requiredTools.includes(tool)} onChange={(event) => { setDeclarationDirty(true); setTools(event.target.checked ? [...tools, tool] : tools.filter((item) => item !== tool)); }} />{tool}{composition.requiredTools.includes(tool) ? ` · ${t('Required')}` : ''}</label>)}</fieldset>
        <p className="muted-copy">{t('Supported schema: object, array, string, integer, boolean, null and scalar enum. Objects require properties, required and additionalProperties: false. No code or external references.')}</p>
        <label className="field"><span>{t('Input schema')}</span><textarea rows={7} spellCheck={false} value={inputSchema} onChange={(event) => { setDeclarationDirty(true); setInputSchema(event.target.value); }} /></label>
        <label className="field"><span>{t('Output schema')}</span><textarea rows={7} spellCheck={false} value={outputSchema} onChange={(event) => { setDeclarationDirty(true); setOutputSchema(event.target.value); }} /></label>
        </fieldset>
      </>}
    </fieldset>
    {runtimes.isPending || (runtimeId && catalog.isPending) ? <LoadingState /> : null}
    {runtimes.isError ? <ErrorState error={runtimes.error} retry={() => void runtimes.refetch()} /> : null}
    {!locked && actionableRuntimes.length === 0 && !runtimes.isPending ? <p role="status">{t('No online Runtimes are available for this action.')}</p> : null}
    {catalog.isError ? <ErrorState error={catalog.error} retry={() => void catalog.refetch()} /> : null}
    {!locked && catalog.data ? <button type="button" className="button button--ghost" onClick={() => void catalog.refetch()}>{t('Refresh approved catalog')}</button> : null}
    {!catalog.isPending && !catalog.isError && mode === 'prebuilt' && catalog.data?.prebuiltAgents.length === 0 ? <p role="status">{t('No installed artifacts. Choose declarative mode or ask an operator to install a release.')}</p> : null}
    {validation ? <ErrorState error={validation} /> : null}{mutation.error ? <ErrorState error={mutation.error} /> : null}
    <div className="dialog__actions"><button type="button" className="button button--ghost" onClick={close} disabled={mutation.isPending}>{t('Cancel')}</button><button type="submit" data-initial-focus={locked ? 'true' : undefined} className="button button--primary" disabled={!online || mutation.isPending || (!locked && (!runtimeId || !catalog.data || catalog.isError || catalog.isFetching || !version.trim() || (mode === 'prebuilt' ? !artifactId : !composition || copiedTemplateMismatch)))}>{mutation.isPending ? t('Saving…') : locked ? t('Retry submission') : t('Publish version')}</button></div>
  </form></Dialog>;
}
