import { useMutation, useQuery, useQueryClient, type QueryClient } from '@tanstack/react-query';
import { useEffect, useId, useRef, useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { platformClient } from '../api/client';
import type { Invoker } from '../api/contracts';
import { queryKeys } from '../api/query-keys';
import { aliasError, invokerCallExample } from '../components/invoker-call-example';
import { Dialog } from '../components/Dialog';
import { KeyCallStatus } from '../components/KeyCallStatus';
import { PageHeader } from '../components/PageHeader';
import { ErrorState, LoadingState } from '../components/States';
import { useNetworkOnline } from '../components/NetworkStatus';
import { useI18n } from '../i18n';
import './invoker-pages.css';

export function InvokersPage(): JSX.Element {
  const { t } = useI18n();
  const online = useNetworkOnline();
  const cache = useQueryClient();
  const [creating, setCreating] = useState(false);
  const [revealed, setRevealed] = useState<{ readonly id: string; readonly secret: string } | null>(null);
  const binding = useMutation({
    mutationFn: ({ id, targets }: { id: string; targets: readonly string[] }) => bindDeployments(cache, id, targets),
  });
  const keys = useQuery({ queryKey: queryKeys.invokers, queryFn: () => platformClient.listInvokers() });
  const items = keys.data?.items ?? [];
  return <section className="invoker-page">
    <PageHeader
      title={t('Call keys')}
      description={t('A call key is an alias, one current secret, and its Deployment grants.')}
      actions={<button className="button button--primary" type="button" onClick={() => setCreating(true)}>{t('Create call key')}</button>}
    />
    <p className="invoker-page__notice">{t('Local only. This page is not production key distribution.')}</p>
    {revealed ? <OneTimeSecret secret={revealed.secret} heading={t('New call key')} invokerId={revealed.id} /> : null}
    {binding.data ? <BindingRecovery result={binding.data} onRetry={() => {
      if (binding.variables) binding.mutate({ id: binding.variables.id, targets: binding.data.remaining });
    }} pending={binding.isPending || !online} showGrants /> : null}
    <div className="surface invoker-table-panel">
      <table className="invoker-table invoker-table--keys" aria-label={t('Call keys')}>
        <thead><tr><th scope="col">{t('Alias')}</th><th scope="col">{t('Status')}</th><th scope="col">{t('Bound Deployment count')}</th></tr></thead>
        <tbody>
          {items.map((item) => <tr className="invoker-table__linked-row" key={item.id}>
            <th scope="row"><Link className="invoker-table__link" to={`/invokers/${item.id}`}>{item.subject}</Link></th>
            <td><KeyState status={item.status} /></td>
            <td>{item.boundDeploymentCount}</td>
          </tr>)}
          {keys.isPending || keys.isError || items.length === 0 ? <tr><td className="invoker-table__state" colSpan={3}>
            {keys.isPending ? <LoadingState label={t('Loading call keys')} /> : keys.isError
              ? <ErrorState error={keys.error} retry={() => void keys.refetch()} />
              : <div className="invoker-empty"><strong>{t('No call keys yet')}</strong><p>{t('Create an alias, then bind one or more Deployments.')}</p></div>}
          </td></tr> : null}
        </tbody>
      </table>
    </div>
    {creating ? <CreateCallKeyDialog online={online} onClose={() => setCreating(false)} onCreated={(created) => {
      setRevealed({ id: created.id, secret: created.secret });
      binding.reset();
      if (created.selected.length > 0) binding.mutate({ id: created.id, targets: created.selected });
      setCreating(false);
      void cache.invalidateQueries({ queryKey: queryKeys.invokers });
    }} /> : null}
  </section>;
}

export function InvokerDetailPage(): JSX.Element {
  const { t, formatDate } = useI18n();
  const online = useNetworkOnline();
  const cache = useQueryClient();
  const navigate = useNavigate();
  const { invokerId = '' } = useParams();
  const [renaming, setRenaming] = useState(false);
  const [binding, setBinding] = useState(false);
  const [confirmRotate, setConfirmRotate] = useState(false);
  const [confirmDisable, setConfirmDisable] = useState(false);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [unbindId, setUnbindId] = useState<string | null>(null);
  const [revealed, setRevealed] = useState<{ id: string; secret: string } | null>(null);
  const key = useQuery({ queryKey: queryKeys.invoker(invokerId), queryFn: () => platformClient.getInvoker(invokerId) });
  const history = useQuery({ queryKey: queryKeys.invokerRuns(invokerId), queryFn: () => platformClient.listInvokerRuns(invokerId) });
  const deployments = useQuery({ queryKey: queryKeys.deployments, queryFn: () => platformClient.listDeployments() });
  useEffect(() => { setRevealed(null); }, [invokerId]);
  const refresh = async (): Promise<void> => {
    await cache.invalidateQueries({ queryKey: queryKeys.invoker(invokerId) });
    await cache.invalidateQueries({ queryKey: queryKeys.invokers });
  };
  const rotate = useMutation({
    mutationFn: () => platformClient.rotateInvokerCredential(invokerId),
    onSuccess: async (issued) => {
      setRevealed({ id: issued.invokerId, secret: issued.secret });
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
  const disable = useMutation({
    mutationFn: () => platformClient.disableInvoker(invokerId),
    onSuccess: async () => {
      setConfirmDisable(false);
      await refresh();
    },
  });
  const enable = useMutation({
    mutationFn: () => platformClient.enableInvoker(invokerId),
    onSuccess: async () => { await refresh(); },
  });
  const remove = useMutation({
    mutationFn: () => platformClient.deleteInvoker(invokerId),
    onSuccess: async () => {
      setConfirmDelete(false);
      await cache.invalidateQueries({ queryKey: queryKeys.invokers });
      await navigate('/invokers');
    },
  });
  const disabled = key.data?.status === 'disabled';

  const names = new Map((deployments.data?.items ?? []).map((item) => [item.id, item.name]));
  return <section className="invoker-page">
    <PageHeader
      title={key.data?.subject ?? t('Call key')}
      description={t('Local only. This page is not production key distribution.')}
      meta={<Link to="/invokers">{t('← Call keys')}</Link>}
      actions={key.data ? <>
        <button className="button button--secondary" type="button" onClick={() => setRenaming(true)}>{t('Rename alias')}</button>
        {disabled
          ? <button className="button button--primary" type="button" disabled={enable.isPending || !online} onClick={() => enable.mutate()}>{enable.isPending ? t('Saving…') : t('Enable')}</button>
          : <button className="button button--secondary" type="button" onClick={() => setConfirmDisable(true)}>{t('Disable')}</button>}
        <button className="button button--danger" type="button" onClick={() => setConfirmDelete(true)}>{t('Delete')}</button>
      </> : null}
    />
    {revealed?.id === invokerId ? <OneTimeSecret secret={revealed.secret} heading={t('Regenerated key')} /> : null}
    {key.isPending ? <LoadingState label={t('Loading call key')} /> : null}
    {key.isError ? <ErrorState error={key.error} retry={() => void key.refetch()} /> : null}
    {key.data ? <>
    {enable.isError ? <ErrorState error={enable.error} /> : null}
    <KeyState status={key.data.status} />
    <div className="invoker-settings">
      <section className="surface" aria-label={t('Authorized Deployments')}>
        <div className="invoker-panel__header">
          <h2>{t('Authorized Deployments')}</h2>
          <button className="button button--primary" type="button" onClick={() => setBinding(true)}>{t('Bind')}</button>
        </div>
        {key.data.deploymentIds.length === 0 ? <p className="invoker-panel__body">{t('No Deployments bound. Every new call returns 403 until you bind one.')}</p> : <ul className="invoker-grants">
          {key.data.deploymentIds.map((deploymentId) => <li key={deploymentId}>
            <span className="invoker-identity">
              <strong>{names.get(deploymentId) ?? deploymentId}</strong>
              {names.has(deploymentId) ? <small className="mono">{deploymentId}</small> : null}
            </span>
            <button className="button button--secondary" type="button" onClick={() => setUnbindId(deploymentId)}>{t('Unbind')}</button>
          </li>)}
        </ul>}
      </section>
      <section className="surface" aria-label={t('Credential')}>
        <div className="invoker-panel__header">
          <h2>{t('Credential')}</h2>
          <button className="button button--secondary" type="button" disabled={disabled} onClick={() => setConfirmRotate(true)}>{t('Regenerate')}</button>
        </div>
        <div className="invoker-panel__body">
          {disabled ? <p>{t('Enable this key before regenerating. The current secret stays until then.')}</p> : null}
          {key.data.currentSecretHint ? <>
            <code className="mono invoker-secret-hint">{key.data.currentSecretHint}</code>
            <p>{t('Only the last four characters of the current secret are shown. The full secret appears once when issued.')}</p>
          </> : <p>{t('The current secret is not shown again.')}</p>}
        </div>
      </section>
    </div>
    <section className="surface invoker-table-panel" aria-label={t('Call history')}>
      <div className="invoker-panel__header"><h2>{t('Call history')}</h2></div>
      <table className="invoker-table invoker-table--history" aria-label={t('Call history')}>
        <thead><tr><th scope="col">{t('Time')}</th><th scope="col">{t('Deployment')}</th><th scope="col">{t('Outcome')}</th></tr></thead>
        <tbody>
          {history.data?.items.map((item) => <tr className="invoker-table__linked-row" key={item.runId}>
            <td id={`call-time-${item.runId}`}><time dateTime={item.createdAt}>{formatDate(item.createdAt)}</time></td>
            <th scope="row"><span className="invoker-identity">
              <Link className="invoker-table__link" to={`/runs/${item.runId}`} aria-describedby={`call-time-${item.runId} call-outcome-${item.runId}`}>{item.deploymentName}</Link>
              <small className="mono">{item.deploymentId}</small>
            </span></th>
            <td id={`call-outcome-${item.runId}`}><KeyCallStatus outcome={item.outcome} runStatus={item.runStatus} /></td>
          </tr>)}
          {history.isPending || history.isError || history.data?.items.length === 0 ? <tr><td className="invoker-table__state" colSpan={3}>
            {history.isPending ? <LoadingState label={t('Loading call history')} /> : history.isError
              ? <ErrorState error={history.error} retry={() => void history.refetch()} />
              : <div className="invoker-empty">{t('No calls from this key yet')}</div>}
          </td></tr> : null}
        </tbody>
      </table>
    </section>
    <section className="surface" aria-label={t('Integrator example')}>
      <div className="invoker-panel__header"><h2>{t('Integrator example')}</h2></div>
      <div className="invoker-panel__body">
        <p>{t('Call the invocations API with header X-Weaver-Invoker-Credential. Do not send the admin user token.')}</p>
        {key.data.deploymentIds.map((deploymentId) => (
          <CopyBlock key={deploymentId} label={t('Create Run request')} name={names.get(deploymentId) ?? deploymentId} value={invokerCallExample(deploymentId)} />
        ))}
      </div>
    </section>
    {renaming ? <RenameDialog subject={key.data.subject} pending={!online} onClose={() => setRenaming(false)} onSave={async (subject) => {
      await platformClient.renameInvoker(invokerId, { subject });
      setRenaming(false);
      await refresh();
    }} /> : null}
    {binding ? <BindDialog deploymentIds={key.data.deploymentIds} onClose={() => setBinding(false)} invokerId={invokerId} /> : null}
    {confirmRotate ? <Dialog className="invoker-dialog" title={t('Confirm regenerate')} onClose={() => { if (!rotate.isPending) setConfirmRotate(false); }}>
      <p>{t('Regenerating issues a new secret and immediately revokes the previous one. The alias and bindings stay.')}</p>
      {rotate.isError ? <ErrorState error={rotate.error} /> : null}
      <div className="dialog__actions">
        <button className="button button--secondary" type="button" data-initial-focus="true" disabled={rotate.isPending} onClick={() => setConfirmRotate(false)}>{t('Cancel')}</button>
        <button className="button button--danger" type="button" disabled={rotate.isPending || !online} onClick={() => rotate.mutate()}>{rotate.isPending ? t('Saving…') : t('Regenerate')}</button>
      </div>
    </Dialog> : null}
    {confirmDisable ? <Dialog className="invoker-dialog" title={t('Confirm disable')} onClose={() => { if (!disable.isPending) setConfirmDisable(false); }}>
      <p>{t('Disabling keeps this key in the list. The current secret cannot start a new call until you enable it. Bindings, history, and in-flight Runs stay.')}</p>
      {disable.isError ? <ErrorState error={disable.error} /> : null}
      <div className="dialog__actions">
        <button className="button button--secondary" type="button" data-initial-focus="true" disabled={disable.isPending} onClick={() => setConfirmDisable(false)}>{t('Cancel')}</button>
        <button className="button button--danger" type="button" disabled={disable.isPending || !online} onClick={() => disable.mutate()}>{disable.isPending ? t('Saving…') : t('Disable')}</button>
      </div>
    </Dialog> : null}
    {confirmDelete ? <Dialog className="invoker-dialog" title={t('Confirm delete')} onClose={() => { if (!remove.isPending) setConfirmDelete(false); }}>
      <p>{t('Deleting removes this key from the list and invalidates the current secret immediately. Bindings are removed. In-flight Runs continue. This cannot be undone.')}</p>
      {remove.isError ? <ErrorState error={remove.error} /> : null}
      <div className="dialog__actions">
        <button className="button button--secondary" type="button" data-initial-focus="true" disabled={remove.isPending} onClick={() => setConfirmDelete(false)}>{t('Cancel')}</button>
        <button className="button button--danger" type="button" disabled={remove.isPending || !online} onClick={() => remove.mutate()}>{remove.isPending ? t('Saving…') : t('Delete')}</button>
      </div>
    </Dialog> : null}
    {unbindId ? <Dialog className="invoker-dialog" title={t('Confirm unbind')} onClose={() => { if (!unbind.isPending) setUnbindId(null); }}>
      <p>{t('Unbind removes this Deployment from the key. A Run already in progress continues. A new call returns 403.')}</p>
      <p className="invoker-dialog__target">{names.get(unbindId) ?? unbindId}</p>
      {unbind.isError ? <ErrorState error={unbind.error} /> : null}
      <div className="dialog__actions">
        <button className="button button--secondary" type="button" data-initial-focus="true" disabled={unbind.isPending} onClick={() => setUnbindId(null)}>{t('Cancel')}</button>
        <button className="button button--danger" type="button" disabled={unbind.isPending || !online} onClick={() => unbind.mutate(unbindId)}>{unbind.isPending ? t('Saving…') : t('Unbind')}</button>
      </div>
    </Dialog> : null}
    </> : null}
  </section>;
}

function KeyState({ status }: { readonly status: 'enabled' | 'disabled' }): JSX.Element {
  const { t } = useI18n();
  const disabled = status === 'disabled';
  return <span className={`status invoker-key-status ${disabled ? 'status--denied' : 'status--succeeded'}`}>
    <span aria-hidden="true" className="status__dot" />
    {t(disabled ? 'Disabled' : 'Enabled')}
  </span>;
}

function OneTimeSecret({ secret, heading, invokerId }: { readonly secret: string; readonly heading: string; readonly invokerId?: string }): JSX.Element {
  const { t } = useI18n();
  const panel = useRef<HTMLElement>(null);
  useEffect(() => { panel.current?.focus(); }, [secret]);
  return <section ref={panel} tabIndex={-1} className="surface invoker-secret" aria-label={heading}>
    <div className="invoker-panel__header"><h2>{heading}</h2></div>
    <div className="invoker-panel__body">
      <p>{t('The secret is shown only once. It cannot be shown again after you leave this page.')}</p>
      <CopyBlock label={t('Call key')} value={secret} secret />
      {invokerId ? <Link className="button button--secondary" to={`/invokers/${invokerId}`}>{t('Open call key')}</Link> : null}
    </div>
  </section>;
}

function CopyBlock({ label, name, value, secret = false }: { readonly label: string; readonly name?: string; readonly value: string; readonly secret?: boolean }): JSX.Element {
  const { t } = useI18n();
  const field = useRef<HTMLTextAreaElement>(null);
  const [status, setStatus] = useState<'idle' | 'copied' | 'failed'>('idle');
  useEffect(() => { setStatus('idle'); }, [value]);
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
    <div className="api-example__heading">
      <span className="invoker-identity"><strong>{label}</strong>{name ? <small>{name}</small> : null}</span>
      <button className="button button--secondary" type="button" aria-label={t('Copy {label}', { label })} onClick={() => void copy()}>{t('Copy')}</button>
    </div>
    <textarea ref={field} className="api-example__code mono" readOnly wrap="off" aria-label={label} value={value} rows={Math.min(12, value.split('\n').length)} />
    <p role="status" className="muted-copy">{status === 'copied' ? t('Copied to clipboard.') : status === 'failed' ? t('Copy unavailable. The text is selected; copy it manually.') : secret ? t('Copy the secret before leaving. It is not stored in the browser.') : ''}</p>
  </div>;
}

function AliasField({ value, invalid, onChange, disabled = false }: {
  readonly value: string;
  readonly disabled?: boolean;
  readonly invalid: ReturnType<typeof aliasError>;
  readonly onChange: (value: string) => void;
}): JSX.Element {
  const { t } = useI18n();
  const inputId = useId();
  const errorId = useId();
  return <div className="field invoker-alias">
    <label htmlFor={inputId}>{t('Alias')}</label>
    <input id={inputId} value={value} disabled={disabled} autoComplete="off" aria-invalid={invalid !== null} aria-describedby={invalid ? errorId : undefined} onChange={(event) => onChange(event.target.value)} />
    {invalid ? <p className="inline-error" id={errorId} role="alert">
      {invalid === 'empty' ? t('Alias is required.') : t('Alias must be 1–128 characters and must not contain control characters.')}
    </p> : null}
  </div>;
}

function DeploymentOptions({ items, selected, onChange }: {
  readonly items: readonly { readonly id: string; readonly name: string }[];
  readonly selected: readonly string[];
  readonly onChange: (ids: readonly string[]) => void;
}): JSX.Element | null {
  if (items.length === 0) return null;
  return <div className="invoker-options">
    {items.map(({ id, name }) => <label key={id}>
      <input type="checkbox" checked={selected.includes(id)} onChange={(event) => {
        onChange(event.target.checked ? [...selected, id] : selected.filter((selectedId) => selectedId !== id));
      }} />
      <span>{name}</span>
    </label>)}
  </div>;
}

function CreateCallKeyDialog({ online, onClose, onCreated }: {
  readonly online: boolean;
  readonly onClose: () => void;
  readonly onCreated: (created: { readonly id: string; readonly secret: string; readonly selected: readonly string[] }) => void;
}): JSX.Element {
  const { t } = useI18n();
  const cache = useQueryClient();
  const [createdId, setCreatedId] = useState<string | null>(null);
  const [alias, setAlias] = useState('');
  const [selected, setSelected] = useState<readonly string[]>([]);
  const [invalid, setInvalid] = useState<'empty' | 'invalid' | null>(null);
  const deployments = useQuery({ queryKey: queryKeys.deployments, queryFn: () => platformClient.listDeployments() });
  const create = useMutation({
    mutationFn: async () => {
      let id = createdId;
      if (id === null) {
        const created = await platformClient.createInvoker({ subject: alias });
        id = created.id;
        setCreatedId(id);
        void cache.invalidateQueries({ queryKey: queryKeys.invokers });
      }
      const issued = await platformClient.issueInvokerCredential(id);
      return { id, secret: issued.secret, selected };
    },
    onSuccess: (created) => onCreated(created),
  });
  const submit = (): void => {
    const problem = aliasError(alias);
    setInvalid(problem);
    if (problem || create.isPending || !online) return;
    create.mutate();
  };
  return <Dialog className="invoker-dialog" title={t('Create call key')} onClose={() => { if (!create.isPending) onClose(); }}>
    <form onSubmit={(event) => { event.preventDefault(); submit(); }}>
      <AliasField value={alias} invalid={invalid} disabled={createdId !== null || create.isPending} onChange={(value) => { setAlias(value); setInvalid(null); }} />
      <fieldset disabled={create.isPending}>
        <legend>{t('Deployments to bind now')}</legend>
        <p className="muted-copy">{t('Leave every Deployment unchecked to bind later. With no binding, every new call returns 403.')}</p>
        {deployments.isPending ? <LoadingState label={t('Loading deployments')} /> : null}
        {deployments.isError ? <ErrorState error={deployments.error} retry={() => void deployments.refetch()} /> : null}
        <DeploymentOptions items={deployments.data?.items ?? []} selected={selected} onChange={setSelected} />
      </fieldset>
      {createdId ? <p role="status">{create.isPending ? t('Call key created. Issuing its secret…') : t('Call key created. Retry issuing its secret.')}</p> : null}
      {create.isError ? <ErrorState error={create.error} /> : null}
      {createdId && create.isError ? <Link to={`/invokers/${createdId}`}>{t('Open call key')}</Link> : null}
      <div className="dialog__actions">
        <button className="button button--secondary" type="button" disabled={create.isPending} onClick={onClose}>{t('Cancel')}</button>
        <button className="button button--primary" type="submit" disabled={create.isPending || !online}>{create.isPending ? t('Saving…') : createdId ? t('Retry issuance') : t('Create call key')}</button>
      </div>
    </form>
  </Dialog>;
}

function RenameDialog({ subject, pending, onClose, onSave }: {
  readonly subject: string;
  readonly pending: boolean;
  readonly onClose: () => void;
  readonly onSave: (subject: string) => Promise<void>;
}): JSX.Element {
  const { t } = useI18n();
  const [alias, setAlias] = useState(subject);
  const [invalid, setInvalid] = useState<'empty' | 'invalid' | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [saving, setSaving] = useState(false);
  const save = async (): Promise<void> => {
    const problem = aliasError(alias);
    setInvalid(problem);
    if (problem || saving || pending) return;
    setSaving(true);
    try {
      await onSave(alias);
    } catch (failure) {
      setError(failure);
      setSaving(false);
    }
  };
  return <Dialog className="invoker-dialog" title={t('Rename alias')} onClose={() => { if (!saving) onClose(); }}>
    <form onSubmit={(event) => { event.preventDefault(); void save(); }}>
      <AliasField value={alias} invalid={invalid} onChange={(value) => { setAlias(value); setInvalid(null); }} />
      {error ? <ErrorState error={error} /> : null}
      <div className="dialog__actions">
        <button className="button button--secondary" type="button" disabled={saving} onClick={onClose}>{t('Cancel')}</button>
        <button className="button button--primary" type="submit" disabled={saving || pending}>{saving ? t('Saving…') : t('Save alias')}</button>
      </div>
    </form>
  </Dialog>;
}

interface BindingResult {
  readonly remaining: readonly string[];
  readonly deploymentIds: readonly string[];
  readonly refreshError: unknown;
}

async function bindDeployments(cache: QueryClient, invokerId: string, targets: readonly string[]): Promise<BindingResult> {
  const queryKey = queryKeys.invoker(invokerId);
  let current = cache.getQueryData<Invoker>(queryKey);
  const failed: string[] = [];
  for (const deploymentId of targets) {
    try {
      current = await platformClient.bindInvokerDeployment(invokerId, deploymentId);
      cache.setQueryData(queryKey, current);
    } catch {
      failed.push(deploymentId);
    }
  }

  let refreshError: unknown = null;
  try {
    current = await platformClient.getInvoker(invokerId);
    cache.setQueryData(queryKey, current);
  } catch (error) {
    refreshError = error;
  }
  void cache.invalidateQueries({ queryKey: queryKeys.invokers });
  const deploymentIds = current?.deploymentIds ?? [];
  return {
    remaining: (refreshError ? failed : targets).filter((id) => !deploymentIds.includes(id)),
    deploymentIds,
    refreshError,
  };
}

function BindingRecovery({ result, pending, onRetry, showGrants = false }: {
  readonly result: BindingResult;
  readonly pending: boolean;
  readonly onRetry?: () => void;
  readonly showGrants?: boolean;
}): JSX.Element | null {
  const { t } = useI18n();
  const deployments = useQuery({ queryKey: queryKeys.deployments, queryFn: () => platformClient.listDeployments() });
  if (result.remaining.length === 0 && !result.refreshError) return null;
  const names = new Map((deployments.data?.items ?? []).map(({ id, name }) => [id, name]));
  return <div className="invoker-panel__body">
    {showGrants ? <>
      <strong>{t('Authorized Deployments')}</strong>
      <ul>{result.deploymentIds.map((id) => <li key={id}>{names.get(id) ?? id}</li>)}</ul>
    </> : null}
    {result.remaining.length > 0 ? <>
      <p role="alert">{t('Some bindings failed. You can retry.')}</p>
      <ul>{result.remaining.map((id) => <li key={id}>{names.get(id) ?? id}</li>)}</ul>
    </> : null}
    {result.refreshError ? <ErrorState error={result.refreshError} /> : null}
    {onRetry ? <button className="button button--secondary" type="button" disabled={pending} onClick={onRetry}>{t('Retry')}</button> : null}
  </div>;
}

function BindDialog({ invokerId, deploymentIds, onClose }: {
  readonly invokerId: string;
  readonly deploymentIds: readonly string[];
  readonly onClose: () => void;
}): JSX.Element {
  const { t } = useI18n();
  const online = useNetworkOnline();
  const cache = useQueryClient();
  const deployments = useQuery({ queryKey: queryKeys.deployments, queryFn: () => platformClient.listDeployments() });
  const [selected, setSelected] = useState<readonly string[]>([]);
  const available = (deployments.data?.items ?? []).filter((item) => !deploymentIds.includes(item.id));
  const bind = useMutation({
    mutationFn: () => bindDeployments(cache, invokerId, selected.filter((id) => !deploymentIds.includes(id))),
    onSuccess: (result) => {
      setSelected(result.remaining);
      if (result.remaining.length === 0 && !result.refreshError) onClose();
    },
  });
  return <Dialog className="invoker-dialog" title={t('Bind')} onClose={() => { if (!bind.isPending) onClose(); }}>
    {deployments.isPending ? <LoadingState label={t('Loading deployments')} /> : null}
    {deployments.isError ? <ErrorState error={deployments.error} retry={() => void deployments.refetch()} /> : null}
    {available.length === 0 && deployments.isSuccess ? <p>{t('Every Deployment is already bound.')}</p> : null}
    <fieldset disabled={bind.isPending}>
      <DeploymentOptions items={available} selected={selected} onChange={setSelected} />
    </fieldset>
    {bind.data ? <BindingRecovery result={bind.data} pending={bind.isPending} /> : null}
    <div className="dialog__actions">
      <button className="button button--secondary" type="button" data-initial-focus="true" disabled={bind.isPending} onClick={onClose}>{t('Cancel')}</button>
      <button className="button button--primary" type="button" disabled={bind.isPending || !online || (selected.length === 0 && !bind.data?.refreshError)} onClick={() => bind.mutate()}>{bind.isPending ? t('Saving…') : bind.data ? t('Retry') : t('Bind')}</button>
    </div>
  </Dialog>;
}
