import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { platformClient } from '../api/client';
import type { AgentTemplateVersion } from '../api/contracts';
import { queryKeys } from '../api/query-keys';
import { ErrorState, LoadingState } from '../components/States';
import { useI18n } from '../i18n';

/** Copies immutable data only. The caller retains the authoritative Runtime publication gate. */
export function PublishedTemplatePicker({ compositionId, runtimeReleaseDigest, disabled, onCopy }: { readonly compositionId: string | undefined; readonly runtimeReleaseDigest: string | undefined; readonly disabled: boolean; readonly onCopy: (version: AgentTemplateVersion) => void }): JSX.Element {
  const { t } = useI18n();
  const [open, setOpen] = useState(false);
  const [cursor, setCursor] = useState<string>();
  const [templateId, setTemplateId] = useState('');
  const [versionCursor, setVersionCursor] = useState<string>();
  const [versionId, setVersionId] = useState('');
  const templates = useQuery({ queryKey: queryKeys.templatePage(cursor), queryFn: () => platformClient.listAgentTemplates(cursor), enabled: open });
  const versions = useQuery({ queryKey: queryKeys.templateVersionPage(templateId, versionCursor), queryFn: () => platformClient.listAgentTemplateVersions(templateId, versionCursor), enabled: open && Boolean(templateId) });
  const selected = versions.data?.items.find((item) => item.id === versionId);
  const compatible = selected?.draft.compositionId === compositionId && selected?.draft.runtimeReleaseDigest === runtimeReleaseDigest;
  return <details onToggle={(event) => setOpen(event.currentTarget.open)}><summary>{t('Choose a published library template')}</summary>
    <p className="muted-copy">{t('Select an immutable version, then copy its declaration. Later template edits never change this Agent.')}</p>
    {open && templates.isPending ? <LoadingState /> : null}{templates.isError ? <ErrorState error={templates.error} retry={() => void templates.refetch()} /> : null}
    {templates.data?.items.length === 0 ? <p>{t('No templates yet. Create a draft to get started.')}</p> : null}
    <label className="field"><span>{t('Library template')}</span><select disabled={disabled || templates.isError} value={templateId} onChange={(event) => { setTemplateId(event.target.value); setVersionCursor(undefined); setVersionId(''); }}><option value="">{t('Select a template')}</option>{templates.data?.items.map((item) => <option key={item.id} value={item.id}>{item.name}</option>)}</select></label>
    <div className="pagination"><button type="button" className="button button--ghost" disabled={disabled || !cursor || templates.isFetching} onClick={() => { setCursor(undefined); setTemplateId(''); setVersionId(''); }}>{t('First page')}</button><button type="button" className="button button--ghost" disabled={disabled || !templates.data?.nextCursor || templates.isFetching || templates.isError} onClick={() => { setCursor(templates.data?.nextCursor ?? undefined); setTemplateId(''); setVersionId(''); }}>{t('Next page')}</button></div>
    {templateId ? <>
      {versions.isPending ? <LoadingState /> : null}{versions.isError ? <ErrorState error={versions.error} retry={() => void versions.refetch()} /> : null}
      {versions.data?.items.length === 0 ? <p>{t('No published versions. Save and publish a draft before using this template.')}</p> : null}
      <label className="field"><span>{t('Published template version')}</span><select disabled={disabled || versions.isError} value={versionId} onChange={(event) => setVersionId(event.target.value)}><option value="">{t('Select a version')}</option>{versions.data?.items.map((item) => <option key={item.id} value={item.id}>{item.version} · {item.name}</option>)}</select></label>
      <div className="pagination"><button type="button" className="button button--ghost" disabled={disabled || !versionCursor || versions.isFetching} onClick={() => { setVersionCursor(undefined); setVersionId(''); }}>{t('First page')}</button><button type="button" className="button button--ghost" disabled={disabled || !versions.data?.nextCursor || versions.isFetching || versions.isError} onClick={() => { setVersionCursor(versions.data?.nextCursor ?? undefined); setVersionId(''); }}>{t('Next page')}</button></div>
      {selected && !compatible ? <p role="status">{t('This Runtime does not provide the template’s exact release and composition.')}</p> : null}
      {selected ? <p className="mono">{selected.digest}</p> : null}
      <button type="button" className="button button--secondary" disabled={disabled || !selected || !compatible || versions.isFetching || versions.isError} onClick={() => { if (selected && compatible) onCopy(selected); }}>{t('Copy version into declaration')}</button>
    </> : null}
  </details>;
}
