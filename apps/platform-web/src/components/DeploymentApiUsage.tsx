import { BindDeploymentInvocationKeyRequestSchema, DeploymentInvocationKeySchema } from '@ecochain/weaver-runtime-adapter-contracts';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useId, useRef, useState } from 'react';
import { platformClient } from '../api/client';
import type { BindDeploymentInvocationKeyRequest } from '../api/contracts';
import { useFrozenCommand } from '../api/frozen-command';
import { queryKeys } from '../api/query-keys';
import { useI18n } from '../i18n';
import { Dialog } from './Dialog';
import { useNetworkOnline } from './NetworkStatus';
import { ErrorState, LoadingState } from './States';

/** Examples contain only validated resource identifiers and explicit caller-owned variables. */
export function deploymentInvocationExample(deploymentId: string, invocationKey: string | null): string {
  DeploymentInvocationKeySchema.parse({ deploymentId, invocationKey });
  // Wrap the original bytes rather than parsing/reserializing and rounding JSON numbers.
  const prefix = invocationKey === null ? `{"deploymentId":"${deploymentId}","input":` : '{"input":';
  const wrapper = `(printf '%s' '${prefix}' && cat input.json && printf '%s\\n' '}') > request.json`;
  const path = invocationKey === null ? '/api/v1/runs' : `/api/v1/deployments/by-key/${encodeURIComponent(invocationKey)}/runs`;
  return `${wrapper} &&\n` + [
    'curl --fail-with-body --request POST',
    `  "${'${WEAVER_API_BASE_URL:?Set the Java API origin}'}${path}"`,
    '  --header "Authorization: Bearer ${WEAVER_USER_TOKEN:?Set the local user credential}"',
    '  --header "Idempotency-Key: ${WEAVER_IDEMPOTENCY_KEY:?Set and retain an operation key}"',
    "  --header 'Content-Type: application/json'",
    '  --data-binary @request.json',
  ].join(' \\\n');
}

export const deploymentRunPollExample = [
  'curl --fail-with-body',
  '  "${WEAVER_API_BASE_URL:?Set the Java API origin}/api/v1/runs/${WEAVER_RUN_ID:?Use the returned Run id}"',
  '  --header "Authorization: Bearer ${WEAVER_USER_TOKEN:?Set the local user credential}"',
].join(' \\\n');

function CopyExample({ label, value }: { readonly label: string; readonly value: string }): JSX.Element {
  const { t } = useI18n();
  const [status, setStatus] = useState<'idle' | 'copied' | 'failed'>('idle');
  const field = useRef<HTMLTextAreaElement>(null);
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
    <textarea ref={field} className="api-example__code mono" readOnly wrap="off" aria-label={label} value={value} rows={value.split('\n').length} />
    <p role="status" className="muted-copy">{status === 'copied' ? t('Copied to clipboard.') : status === 'failed' ? t('Copy unavailable. The text is selected; copy it manually.') : t('Copying an example never starts a Run.')}</p>
  </div>;
}

export function DeploymentApiUsage({ deploymentId }: { readonly deploymentId: string }): JSX.Element {
  const { t } = useI18n();
  const online = useNetworkOnline();
  const cache = useQueryClient();
  const inputId = useId();
  const helpId = useId();
  const frozen = useFrozenCommand<BindDeploymentInvocationKeyRequest>(`invocation-key:${deploymentId}`);
  const [draft, setDraft] = useState('');
  const [confirming, setConfirming] = useState(false);
  const [invalid, setInvalid] = useState(false);
  const [mode, setMode] = useState<'key' | 'uuid'>('key');
  const binding = useQuery({ queryKey: queryKeys.deploymentInvocationKey(deploymentId), queryFn: () => platformClient.getDeploymentInvocationKey(deploymentId), staleTime: 0 });
  const mutation = useMutation({
    mutationFn: (request: BindDeploymentInvocationKeyRequest) => frozen.execute(request, (payload) => platformClient.bindDeploymentInvocationKey(deploymentId, payload)),
    onSuccess: async (result) => {
      cache.setQueryData(queryKeys.deploymentInvocationKey(deploymentId), result);
      setConfirming(false);
      await cache.invalidateQueries({ queryKey: queryKeys.deploymentInvocationKey(deploymentId) });
    },
    onError: () => { setConfirming(false); },
  });
  const intendedKey = frozen.snapshot?.invocationKey ?? draft;
  const key = binding.data?.invocationKey ?? null;
  const unavailable = !online || binding.isPaused;
  const readReady = binding.isSuccess && !binding.isFetching && !unavailable;
  const exampleKey = mode === 'key' ? key : null;
  const review = (): void => {
    if (!BindDeploymentInvocationKeyRequestSchema.safeParse({ invocationKey: intendedKey }).success) { setInvalid(true); return; }
    setInvalid(false);
    setConfirming(true);
  };
  return <section className="surface info-panel deployment-api" aria-label={t('API usage')}>
    <h2>{t('API usage')}</h2>
    <p>{t('Call this Deployment from your business backend. The invocation key is optional and is not a credential.')}</p>
    {binding.isPending && !unavailable ? <LoadingState label={t('Loading invocation key')} /> : null}
    {unavailable ? <p role="status">{t('Invocation key updates paused. Reconnect to read the current binding.')}</p> : null}
    {binding.isError ? <ErrorState error={binding.error} retry={() => void binding.refetch()} /> : null}
    {key !== null ? <>
      <CopyExample label={t('Invocation key')} value={key} />
      <p className="muted-copy">{t('This key is permanently bound to this Deployment. It cannot be renamed, removed or redirected.')}</p>
    </> : null}
    {key === null && (readReady || frozen.snapshot) ? <div className="invocation-key-form">
      <label htmlFor={inputId}>{t('Invocation key (optional)')}</label>
      <input id={inputId} aria-describedby={helpId} aria-invalid={invalid} autoCapitalize="none" autoCorrect="off" spellCheck={false} value={intendedKey} disabled={Boolean(frozen.snapshot) || mutation.isPending || !readReady} onChange={(event) => { setDraft(event.target.value); setInvalid(false); }} />
      <p id={helpId} className="muted-copy">{t('Use 3–64 lowercase ASCII letters, digits or hyphens, starting with a letter. No spaces or normalization.')}</p>
      <p>{t('Unique in this Weaver instance. Once bound, the key cannot be changed or reused for another Deployment.')}</p>
      {invalid ? <p role="alert">{t('Enter a valid invocation key before continuing.')}</p> : null}
      {frozen.snapshot ? <p role="status">{t('Binding outcome unknown. The intended key is frozen; retry sends the exact same binding.')}</p> : null}
      <button type="button" className="button button--primary" disabled={mutation.isPending || unavailable || (!readReady && !frozen.snapshot)} onClick={review}>{mutation.isPending ? t('Saving…') : frozen.snapshot ? t('Retry binding') : t('Review binding')}</button>
    </div> : null}
    {mutation.isError ? <><ErrorState error={mutation.error} /><button type="button" className="button button--secondary" disabled={binding.isFetching || unavailable} onClick={() => void binding.refetch()}>{t('Refresh binding')}</button></> : null}
    <p className="api-warning">{t('Binding a key does not make a Deployment ready. The admission status above still controls new Runs; legacy Runtime checks remain unchanged.')}</p>
    <h3>{t('Development integration')}</h3>
    <p>{t('These examples target the Java API directly. Set WEAVER_API_BASE_URL to its origin without a trailing slash or /api/v1. The browser development proxy is not the external API address.')}</p>
    <p>{t('Provide WEAVER_USER_TOKEN only in your backend environment. Local platform-role authentication is not production user or tenant authorization. No caller token is forwarded to MCP.')}</p>
    <p>{t('Prepare input.json with exactly one JSON value matching this Agent’s input schema. Use a POSIX shell and curl. Empty input is not valid for every Agent. The command wraps the original bytes in request.json without rounding numbers; the API validates JSON.')}</p>
    <p>{t('Set WEAVER_IDEMPOTENCY_KEY once per intended business operation (1–255 nonblank characters). Keep the same identity, Deployment and input on timeout or retry, even when switching between UUID and key routes. Use a new key only for a new operation.')}</p>
    {key !== null ? <div className="api-example__heading" role="group" aria-label={t('Invocation method')}>
      <button type="button" className="button button--secondary" aria-pressed={mode === 'key'} onClick={() => setMode('key')}>{t('By invocation key')}</button>
      <button type="button" className="button button--secondary" aria-pressed={mode === 'uuid'} onClick={() => setMode('uuid')}>{t('By Deployment UUID')}</button>
    </div> : <p className="muted-copy">{t('No confirmed key available. UUID invocation remains supported.')}</p>}
    <CopyExample key={exampleKey ?? 'uuid'} label={t('Create Run request')} value={deploymentInvocationExample(deploymentId, exampleKey)} />
    <p>{t('Creation returns 201 for a new Run or 200 for an identical replay. Save the response id as WEAVER_RUN_ID; it is not the Deployment ID.')}</p>
    <CopyExample label={t('Query Run status and result')} value={deploymentRunPollExample} />
    <p>{t('Poll this GET using the returned Run id until succeeded, failed or cancelled. The result is in the Run response; do not POST again to poll. A changed input or target with the same operation key returns 409.')}</p>
    {confirming ? <Dialog title={t('Confirm permanent binding')} onClose={() => { if (!mutation.isPending) setConfirming(false); }}>
      <p>{t('This action is permanent. It binds the following key to this Deployment and does not start a Run.')}</p>
      <dl><dt>{t('Invocation key')}</dt><dd className="mono">{intendedKey}</dd><dt>{t('Deployment ID')}</dt><dd className="mono">{deploymentId}</dd></dl>
      <div className="form-actions"><button type="button" className="button button--secondary" data-initial-focus="true" disabled={mutation.isPending} onClick={() => setConfirming(false)}>{t('Cancel')}</button><button type="button" className="button button--primary" disabled={mutation.isPending || unavailable} onClick={() => mutation.mutate({ invocationKey: intendedKey })}>{mutation.isPending ? t('Saving…') : t('Bind permanently')}</button></div>
    </Dialog> : null}
  </section>;
}
