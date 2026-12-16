import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useId, useRef, useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { platformClient } from '../api/client';
import { queryKeys } from '../api/query-keys';
import { aliasError, invokerCallExample } from '../components/invoker-call-example';
import { Dialog } from '../components/Dialog';
import { PageHeader } from '../components/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '../components/States';
import { useNetworkOnline } from '../components/NetworkStatus';
import { useI18n } from '../i18n';

export function InvokersPage(): JSX.Element {
  const { t } = useI18n();
  const online = useNetworkOnline();
  const cache = useQueryClient();
  const [creating, setCreating] = useState(false);
  const [revealed, setRevealed] = useState<{ readonly id: string; readonly secret: string } | null>(null);
  const [bindError, setBindError] = useState<unknown>(null);
  const keys = useQuery({ queryKey: queryKeys.invokers, queryFn: () => platformClient.listInvokers() });
  const items = keys.data?.items ?? [];
  return <section>
    <PageHeader
      title={t('Call keys')}
      description={t('A call key is an alias, one current secret, and its Deployment grants.')}
      actions={<button className="button button--primary" type="button" onClick={() => setCreating(true)}>{t('Create call key')}</button>}
    />
    <p className="api-warning">{t('Local only. This page is not production key distribution.')}</p>
    {revealed ? <OneTimeSecret secret={revealed.secret} heading={t('New call key')} /> : null}
    {bindError ? <ErrorState error={bindError} /> : null}
    {revealed ? <p><Link to={`/invokers/${revealed.id}`}>{t('Open call key')}</Link></p> : null}
    {keys.isPending ? <LoadingState label={t('Loading call keys')} /> : null}
    {keys.isError ? <ErrorState error={keys.error} retry={() => void keys.refetch()} /> : null}
    {!keys.isPending && !keys.isError && items.length === 0 ? <div className="surface"><EmptyState eyebrow={t('Call keys')} title={t('No call keys yet')} description={t('Create an alias, then bind one or more Deployments.')} action={<button className="button button--secondary" type="button" onClick={() => setCreating(true)}>{t('Create call key')}</button>} /></div> : null}
    {items.length > 0 ? <div className="surface surface--table">
      <div className="surface__bar"><strong>{t('Call keys')}</strong><span>{items.length}</span></div>
      <div className="resource-row" aria-hidden="true"><span>{t('Alias')}</span><span>{t('Bound Deployment count')}</span></div>
      {items.map((item) => <Link className="resource-row" key={item.id} to={`/invokers/${item.id}`}><span><strong>{item.subject}</strong></span><span>{item.boundDeploymentCount}</span></Link>)}
    </div> : null}
    {creating ? <CreateCallKeyDialog online={online} onClose={() => setCreating(false)} onCreated={(created) => {
      setRevealed({ id: created.id, secret: created.secret });
      setBindError(created.bindError);
      setCreating(false);
      void cache.invalidateQueries({ queryKey: queryKeys.invokers });
    }} /> : null}
  </section>;
}

export function InvokerDetailPage(): JSX.Element {
  const { t } = useI18n();
  const online = useNetworkOnline();
  const cache = useQueryClient();
  const { invokerId = '' } = useParams();
  const [renaming, setRenaming] = useState(false);
  const [binding, setBinding] = useState(false);
  const [confirmRotate, setConfirmRotate] = useState(false);
  const [unbindId, setUnbindId] = useState<string | null>(null);
  const [revealed, setRevealed] = useState<string | null>(null);
  const key = useQuery({ queryKey: queryKeys.invoker(invokerId), queryFn: () => platformClient.getInvoker(invokerId) });
  const deployments = useQuery({ queryKey: queryKeys.deployments, queryFn: () => platformClient.listDeployments() });
  useEffect(() => { setRevealed(null); }, [invokerId]);
  const refresh = async (): Promise<void> => {
    await cache.invalidateQueries({ queryKey: queryKeys.invoker(invokerId) });
    await cache.invalidateQueries({ queryKey: queryKeys.invokers });
  };
  const rotate = useMutation({
    mutationFn: () => platformClient.rotateInvokerCredential(invokerId),
    onSuccess: async (issued) => {
      setRevealed(issued.secret);
      setConfirmRotate(false);
      await refresh();
    },
  });
  const unbind = useMutation({
    mutationFn: (deploymentId: string) => platformClient.unbindInvokerDeployment(invokerId, deploymentId),
    onSuccess: async () => {
      setUnbindId(null);
      await refresh();
    },
  });
  if (key.isPending) return <LoadingState label={t('Loading call key')} />;
  if (key.isError) return <ErrorState error={key.error} retry={() => void key.refetch()} />;
  const names = new Map((deployments.data?.items ?? []).map((item) => [item.id, item.name]));
  return <section>
    <PageHeader
      title={key.data.subject}
      description={t('A call key is an alias, one current secret, and its Deployment grants.')}
      meta={<Link to="/invokers">{t('← Call keys')}</Link>}
      actions={<>
        <button className="button button--secondary" type="button" onClick={() => setRenaming(true)}>{t('Rename alias')}</button>
        <button className="button button--secondary" type="button" onClick={() => setBinding(true)}>{t('Bind')}</button>
        <button className="button button--primary" type="button" onClick={() => setConfirmRotate(true)}>{t('Regenerate')}</button>
      </>}
    />
    <p className="api-warning">{t('Local only. This page is not production key distribution.')}</p>
    <p className="muted-copy">{t('The current secret is not shown again.')}</p>
    {revealed ? <OneTimeSecret secret={revealed} heading={t('Regenerated key')} /> : null}
    {rotate.isError ? <ErrorState error={rotate.error} /> : null}
    <section className="surface info-panel" aria-label={t('Authorized Deployments')}>
      <h2>{t('Authorized Deployments')}</h2>
      {key.data.deploymentIds.length === 0 ? <p>{t('No Deployments bound. Every new call returns 403 until you bind one.')}</p> : null}
      {key.data.deploymentIds.map((deploymentId) => <div className="resource-row" key={deploymentId}>
        <span><strong>{names.get(deploymentId) ?? deploymentId}</strong><small className="mono">{deploymentId}</small></span>
        <button className="button button--secondary" type="button" onClick={() => setUnbindId(deploymentId)}>{t('Unbind')}</button>
      </div>)}
    </section>
    <section className="surface info-panel" aria-label={t('Integrator example')}>
      <h2>{t('Integrator example')}</h2>
      <p>{t('Call the invocations API with header X-Weaver-Invoker-Credential. Do not send the admin user token.')}</p>
      {key.data.deploymentIds.map((deploymentId) => <CopyBlock key={deploymentId} label={t('Create Run request')} value={invokerCallExample(deploymentId)} />)}
    </section>
    {renaming ? <RenameDialog subject={key.data.subject} pending={!online} onClose={() => setRenaming(false)} onSave={async (subject) => {
      await platformClient.renameInvoker(invokerId, { subject });
      setRenaming(false);
      await refresh();
    }} /> : null}
    {binding ? <BindDialog deploymentIds={key.data.deploymentIds} onClose={() => setBinding(false)} onBound={async () => { setBinding(false); await refresh(); }} invokerId={invokerId} /> : null}
    {confirmRotate ? <Dialog title={t('Confirm regenerate')} onClose={() => { if (!rotate.isPending) setConfirmRotate(false); }}>
      <p>{t('Regenerating issues a new secret and immediately revokes the previous one. The alias and bindings stay.')}</p>
      <div className="form-actions">
        <button className="button button--secondary" type="button" data-initial-focus="true" disabled={rotate.isPending} onClick={() => setConfirmRotate(false)}>{t('Cancel')}</button>
        <button className="button button--primary" type="button" disabled={rotate.isPending || !online} onClick={() => rotate.mutate()}>{rotate.isPending ? t('Saving…') : t('Regenerate')}</button>
      </div>
    </Dialog> : null}
    {unbindId ? <Dialog title={t('Confirm unbind')} onClose={() => { if (!unbind.isPending) setUnbindId(null); }}>
      <p>{t('Unbind removes this Deployment from the key. A Run already in progress continues. A new call returns 403.')}</p>
      <p className="mono">{names.get(unbindId) ?? unbindId}</p>
      {unbind.isError ? <ErrorState error={unbind.error} /> : null}
      <div className="form-actions">
        <button className="button button--secondary" type="button" data-initial-focus="true" disabled={unbind.isPending} onClick={() => setUnbindId(null)}>{t('Cancel')}</button>
        <button className="button button--primary" type="button" disabled={unbind.isPending || !online} onClick={() => unbind.mutate(unbindId)}>{unbind.isPending ? t('Saving…') : t('Unbind')}</button>
      </div>
    </Dialog> : null}
  </section>;
}

function OneTimeSecret({ secret, heading }: { readonly secret: string; readonly heading: string }): JSX.Element {
  const { t } = useI18n();
  return <section className="surface info-panel" aria-label={heading}>
    <h2>{heading}</h2>
    <p className="api-warning">{t('The secret is shown only once. It cannot be shown again after you leave this page.')}</p>
    <CopyBlock label={t('Call key')} value={secret} />
  </section>;
}

function CopyBlock({ label, value }: { readonly label: string; readonly value: string }): JSX.Element {
  const { t } = useI18n();
  const field = useRef<HTMLTextAreaElement>(null);
  const [status, setStatus] = useState<'idle' | 'copied' | 'failed'>('idle');
  const copy = async (): Promise<void> => {
    try {
      await navigator.clipboard.writeText(value);
      setStatus('copied');
    } catch {
      setStatus('failed');
      field.current?.focus();
      field.current?.select();
    }
  };
  return <div className="api-example">
    <div className="api-example__heading"><strong>{label}</strong><button className="button button--secondary" type="button" aria-label={t('Copy {label}', { label })} onClick={() => void copy()}>{t('Copy')}</button></div>
    <textarea ref={field} className="api-example__code mono" readOnly wrap="off" aria-label={label} value={value} rows={Math.min(12, value.split('\n').length)} />
    <p role="status" className="muted-copy">{status === 'copied' ? t('Copied to clipboard.') : status === 'failed' ? t('Copy unavailable. The text is selected; copy it manually.') : t('Copy the secret before leaving. It is not stored in the browser.')}</p>
  </div>;
}

function CreateCallKeyDialog({ online, onClose, onCreated }: {
  readonly online: boolean;
  readonly onClose: () => void;
  readonly onCreated: (created: { readonly id: string; readonly secret: string; readonly bindError: unknown }) => void;
}): JSX.Element {
  const { t } = useI18n();
  const aliasId = useId();
  const [alias, setAlias] = useState('');
  const [selected, setSelected] = useState<readonly string[]>([]);
  const [invalid, setInvalid] = useState<'empty' | 'invalid' | null>(null);
  const deployments = useQuery({ queryKey: queryKeys.deployments, queryFn: () => platformClient.listDeployments() });
  const create = useMutation({
    mutationFn: async () => {
      const created = await platformClient.createInvoker({ subject: alias });
      const issued = await platformClient.issueInvokerCredential(created.id);
      let bindFailure: unknown = null;
      for (const deploymentId of selected) {
        try {
          await platformClient.bindInvokerDeployment(created.id, deploymentId);
        } catch (error) {
          bindFailure = error;
          break;
        }
      }
      return { id: created.id, secret: issued.secret, bindError: bindFailure };
    },
    onSuccess: (created) => onCreated(created),
  });
  const submit = (): void => {
    const problem = aliasError(alias);
    setInvalid(problem);
    if (problem || create.isPending) return;
    create.mutate();
  };
  return <Dialog title={t('Create call key')} onClose={() => { if (!create.isPending) onClose(); }}>
    <label htmlFor={aliasId}>{t('Alias')}</label>
    <input id={aliasId} value={alias} autoComplete="off" aria-invalid={invalid !== null} onChange={(event) => { setAlias(event.target.value); setInvalid(null); }} />
    {invalid === 'empty' ? <p role="alert">{t('Alias is required.')}</p> : null}
    {invalid === 'invalid' ? <p role="alert">{t('Alias must be 1–128 characters and must not contain control characters.')}</p> : null}
    <fieldset>
      <legend>{t('Deployments to bind now')}</legend>
      <p className="muted-copy">{t('Leave every Deployment unchecked to bind later. With no binding, every new call returns 403.')}</p>
      {deployments.isPending ? <LoadingState label={t('Loading deployments')} /> : null}
      {deployments.isError ? <ErrorState error={deployments.error} retry={() => void deployments.refetch()} /> : null}
      {(deployments.data?.items ?? []).map((deployment) => <label key={deployment.id}><input type="checkbox" checked={selected.includes(deployment.id)} onChange={(event) => {
        setSelected((current) => event.target.checked ? [...current, deployment.id] : current.filter((id) => id !== deployment.id));
      }} /> {deployment.name}</label>)}
    </fieldset>
    {create.isError ? <ErrorState error={create.error} /> : null}
    <div className="form-actions">
      <button className="button button--secondary" type="button" disabled={create.isPending} onClick={onClose}>{t('Cancel')}</button>
      <button className="button button--primary" type="button" disabled={create.isPending || !online} onClick={submit}>{create.isPending ? t('Saving…') : t('Create call key')}</button>
    </div>
  </Dialog>;
}

function RenameDialog({ subject, pending, onClose, onSave }: {
  readonly subject: string;
  readonly pending: boolean;
  readonly onClose: () => void;
  readonly onSave: (subject: string) => Promise<void>;
}): JSX.Element {
  const { t } = useI18n();
  const inputId = useId();
  const [alias, setAlias] = useState(subject);
  const [invalid, setInvalid] = useState<'empty' | 'invalid' | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [saving, setSaving] = useState(false);
  const save = async (): Promise<void> => {
    const problem = aliasError(alias);
    setInvalid(problem);
    if (problem) return;
    setSaving(true);
    try {
      await onSave(alias);
    } catch (failure) {
      setError(failure);
      setSaving(false);
    }
  };
  return <Dialog title={t('Rename alias')} onClose={() => { if (!saving) onClose(); }}>
    <label htmlFor={inputId}>{t('Alias')}</label>
    <input id={inputId} value={alias} autoComplete="off" aria-invalid={invalid !== null} onChange={(event) => { setAlias(event.target.value); setInvalid(null); }} />
    {invalid === 'empty' ? <p role="alert">{t('Alias is required.')}</p> : null}
    {invalid === 'invalid' ? <p role="alert">{t('Alias must be 1–128 characters and must not contain control characters.')}</p> : null}
    {error ? <ErrorState error={error} /> : null}
    <div className="form-actions">
      <button className="button button--secondary" type="button" disabled={saving} onClick={onClose}>{t('Cancel')}</button>
      <button className="button button--primary" type="button" disabled={saving || pending} onClick={() => void save()}>{saving ? t('Saving…') : t('Save alias')}</button>
    </div>
  </Dialog>;
}

function BindDialog({ invokerId, deploymentIds, onClose, onBound }: {
  readonly invokerId: string;
  readonly deploymentIds: readonly string[];
  readonly onClose: () => void;
  readonly onBound: () => Promise<void>;
}): JSX.Element {
  const { t } = useI18n();
  const online = useNetworkOnline();
  const deployments = useQuery({ queryKey: queryKeys.deployments, queryFn: () => platformClient.listDeployments() });
  const [selected, setSelected] = useState<readonly string[]>([]);
  const [error, setError] = useState<unknown>(null);
  const [saving, setSaving] = useState(false);
  const available = (deployments.data?.items ?? []).filter((item) => !deploymentIds.includes(item.id));
  const save = async (): Promise<void> => {
    setSaving(true);
    try {
      for (const deploymentId of selected) {
        await platformClient.bindInvokerDeployment(invokerId, deploymentId);
      }
      await onBound();
    } catch (failure) {
      setError(failure);
      setSaving(false);
    }
  };
  return <Dialog title={t('Bind')} onClose={() => { if (!saving) onClose(); }}>
    {deployments.isPending ? <LoadingState label={t('Loading deployments')} /> : null}
    {deployments.isError ? <ErrorState error={deployments.error} retry={() => void deployments.refetch()} /> : null}
    {available.length === 0 && !deployments.isPending ? <p>{t('Every Deployment is already bound.')}</p> : null}
    {available.map((deployment) => <label key={deployment.id}><input type="checkbox" checked={selected.includes(deployment.id)} onChange={(event) => {
      setSelected((current) => event.target.checked ? [...current, deployment.id] : current.filter((id) => id !== deployment.id));
    }} /> {deployment.name}</label>)}
    {error ? <ErrorState error={error} /> : null}
    <div className="form-actions">
      <button className="button button--secondary" type="button" data-initial-focus="true" disabled={saving} onClick={onClose}>{t('Cancel')}</button>
      <button className="button button--primary" type="button" disabled={saving || !online || selected.length === 0} onClick={() => void save()}>{saving ? t('Saving…') : t('Bind')}</button>
    </div>
  </Dialog>;
}
