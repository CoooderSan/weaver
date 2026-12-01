import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState, type FormEvent } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { platformClient } from '../api/client';
import { queryKeys } from '../api/query-keys';
import { PageHeader } from '../components/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '../components/States';
import { StatusBadge } from '../components/StatusBadge';
import { useI18n } from '../i18n';

/**
 * Multi-turn conversations, which until now existed only as an API.
 *
 * A conversation freezes one deployment revision, so it starts from a deployment rather than from
 * an agent version: the console makes the same choice the API does.
 */
export function ConversationsPage(): JSX.Element {
  const { t } = useI18n();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [error, setError] = useState<string | null>(null);
  const deployments = useQuery({ queryKey: queryKeys.deployments, queryFn: () => platformClient.listDeployments() });
  const create = useMutation({
    mutationFn: (deploymentId: string) => platformClient.createConversation(
      { deploymentId }, crypto.randomUUID()),
    onSuccess: (conversation) => {
      void queryClient.invalidateQueries({ queryKey: queryKeys.deployments });
      navigate(`/conversations/${conversation.id}`);
    },
    onError: (failure: Error) => setError(failure.message),
  });

  const start = (event: FormEvent<HTMLFormElement>): void => {
    event.preventDefault();
    const field = new FormData(event.currentTarget).get('deploymentId');
    const deploymentId = typeof field === 'string' ? field : '';
    if (!deploymentId) { setError(t('Choose a deployment first.')); return; }
    setError(null);
    create.mutate(deploymentId);
  };

  return <section>
    <PageHeader title={t('Conversations')} description={t('Continue a deployment across turns; each turn is one Run and the runtime keeps the transcript.')} />
    <form className="surface surface--form" onSubmit={start}>
      <label className="field"><span>{t('Deployment')}</span>
        <select name="deploymentId" defaultValue="">
          <option value="">{t('Select a deployment')}</option>
          {(deployments.data?.items ?? []).map((deployment) => <option key={deployment.id} value={deployment.id}>{deployment.name}</option>)}
        </select>
      </label>
      <button className="button button--primary" type="submit" disabled={create.isPending}>{t('Start conversation')}</button>
    </form>
    {deployments.isPending ? <LoadingState label={t('Loading deployments')} /> : null}
    {deployments.isError ? <ErrorState error={deployments.error} retry={() => void deployments.refetch()} /> : null}
    {error ? <div role="alert" className="state-card state-card--error">{error}</div> : null}
    {deployments.data?.items.length === 0
      ? <EmptyState eyebrow={t('No deployments')} title={t('Create a deployment first')} description={t('A conversation is bound to one deployment revision.')} action={<Link className="button button--secondary" to="/deployments">{t('View deployments')}</Link>} />
      : null}
  </section>;
}

/** Turn states are the conversation vocabulary; badges speak the Run vocabulary. */
const TURN_STATUS: Record<string, 'queued' | 'running' | 'succeeded' | 'failed' | 'cancelled'> = {
  QUEUED: 'queued',
  RUNNING: 'running',
  DONE: 'succeeded',
  FAILED: 'failed',
  CANCELLED: 'cancelled',
};

const turnStatus = (state: string): 'queued' | 'running' | 'succeeded' | 'failed' | 'cancelled' =>
  TURN_STATUS[state] ?? 'queued';

export function ConversationDetailPage(): JSX.Element {
  const { conversationId = '' } = useParams();
  const { t, formatDate } = useI18n();
  const queryClient = useQueryClient();
  const [message, setMessage] = useState('');
  const [error, setError] = useState<string | null>(null);
  const conversation = useQuery({
    queryKey: queryKeys.conversation(conversationId),
    queryFn: () => platformClient.getConversation(conversationId),
    refetchInterval: 3_000,
  });
  const turns = useQuery({
    queryKey: queryKeys.conversationTurns(conversationId),
    queryFn: () => platformClient.listConversationTurns(conversationId),
    refetchInterval: 2_000,
  });
  const submit = useMutation({
    mutationFn: (text: string) => platformClient.submitConversationTurn(
      conversationId, { input: { message: text } }, crypto.randomUUID()),
    onSuccess: () => {
      setMessage('');
      void queryClient.invalidateQueries({ queryKey: queryKeys.conversationTurns(conversationId) });
    },
    onError: (failure: Error) => setError(failure.message),
  });
  const send = (event: FormEvent<HTMLFormElement>): void => {
    event.preventDefault();
    const text = message.trim();
    if (!text) return;
    setError(null);
    submit.mutate(text);
  };

  return <section>
    <PageHeader title={t('Conversation')} description={conversationId}
      actions={<Link className="button button--ghost" to="/conversations">{t('All conversations')}</Link>} />
    {conversation.isPending ? <LoadingState label={t('Loading conversation')} /> : null}
    {conversation.isError ? <ErrorState error={conversation.error} retry={() => void conversation.refetch()} /> : null}
    {conversation.data ? <div className="surface">
      <div className="surface__bar">
        <span className="badge">{conversation.data.status}</span>
        <span className="muted-copy">{t('Last active')}: {formatDate(conversation.data.lastActiveAt)}</span>
      </div>
    </div> : null}

    <div className="surface">
      <div className="surface__bar"><strong>{t('Turns')}</strong></div>
      {turns.isPending ? <LoadingState label={t('Loading turns')} /> : null}
      {turns.isError ? <ErrorState error={turns.error} retry={() => void turns.refetch()} /> : null}
      {turns.data?.items.length === 0 ? <EmptyState eyebrow={t('No turns yet')} title={t('Send the first message')} description={t('Each turn becomes a Run in this conversation.')} /> : null}
      {turns.data && turns.data.items.length > 0 ? <ol className="run-list">
        {turns.data.items.map((turn: { id: string; runId: string; seq: number; state: string; createdAt: string }) => <li key={turn.id}>
          <Link to={`/runs/${turn.runId}`}>{t('Turn')} {turn.seq}</Link>
          <StatusBadge status={turnStatus(turn.state)} />
          <span>{formatDate(turn.createdAt)}</span>
        </li>)}
      </ol> : null}
      <form onSubmit={send}>
        <label className="field"><span>{t('Next message')}</span>
          <textarea name="message" rows={3} value={message} onChange={(event) => setMessage(event.target.value)} />
        </label>
        <button className="button button--primary" type="submit" disabled={submit.isPending || conversation.data?.status === 'CLOSED'}>
          {t('Send turn')}
        </button>
      </form>
      {error ? <div role="alert" className="state-card state-card--error">{error}</div> : null}
    </div>
  </section>;
}
