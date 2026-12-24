import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useState, type FormEvent } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { platformClient } from '../api/client';
import type { ConversationTurn, CreateConversationRequest } from '../api/contracts';
import { isAccessDenied, useFrozenCommand } from '../api/frozen-command';
import { queryKeys } from '../api/query-keys';
import { PageHeader } from '../components/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '../components/States';
import { StatusBadge } from '../components/StatusBadge';
import { useI18n } from '../i18n';

/**
 * 让表单默认操作安全重试，只有内容变化或用户明确另发时才替换待确认请求
 * @param event 当前表单的提交事件，键盘提交时可能没有触发按钮
 * @param canRetry 当前输入与上一次未确认的请求是否一致
 * @returns 复用原请求或主动发起新请求的意图
 */
function submissionIntent(event: FormEvent<HTMLFormElement>, canRetry: boolean): 'resume' | 'new' {
  const { submitter } = event.nativeEvent as SubmitEvent;
  return canRetry && submitter?.getAttribute('value') !== 'new' ? 'resume' : 'new';
}

/**
 * 提示用户恢复原身份或权限，避免未确认请求的重试提示掩盖鉴权失败
 * @param props 当前提交错误和是否仍有未确认的请求，尚无错误时 error 为空
 * @returns 鉴权提示或明确拒绝的错误，普通超时只展示表单已有的重试提示
 */
function SubmissionError({ error, unconfirmed }: { error: Error | null; unconfirmed: boolean }): JSX.Element | null {
  const { t } = useI18n();
  if (!error) return null;
  let message = error.message;
  if (isAccessDenied(error)) {
    message = error.status === 401
      ? t('Sign in again with the same account before retrying.')
      : t('You do not have permission to submit this request.');
  } else if (unconfirmed) {
    return null;
  }
  return <div role="alert" className="state-card state-card--error">{message}</div>;
}

/**
 * 从部署创建会话，响应丢失时允许找回同一次创建结果
 * @returns 无需传参，返回部署选择及会话创建表单
 */
export function ConversationsPage(): JSX.Element {
  const { t } = useI18n();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const command = useFrozenCommand<CreateConversationRequest>('conversation-create');
  const [deploymentId, setDeploymentId] = useState(command.snapshot?.deploymentId ?? '');
  const canRetry = command.snapshot?.deploymentId === deploymentId;
  const deployments = useQuery({ queryKey: queryKeys.deployments, queryFn: () => platformClient.listDeployments() });
  const create = useMutation({
    // 离线时也先保存本次提交，避免网络恢复后旧请求与用户的重试分别创建会话
    networkMode: 'always',
    mutationFn: (intent: 'resume' | 'new') => command.execute(
      { deploymentId }, platformClient.createConversation, intent),
    onSuccess: () => { void queryClient.invalidateQueries({ queryKey: queryKeys.deployments }); },
  });

  /**
   * 提交当前选择，切换部署后不能沿用旧请求的身份
   * @param event 创建表单的提交事件
   * @returns 无返回值，创建成功后进入会话详情
   */
  const start = (event: FormEvent<HTMLFormElement>): void => {
    event.preventDefault();
    if (!deploymentId || create.isPending) return;
    // 仅在当前表单仍挂载时跳转，避免延迟返回的请求将用户带离其他页面
    create.mutate(submissionIntent(event, canRetry), {
      onSuccess: conversation => navigate(`/conversations/${conversation.id}`),
    });
  };

  return <section>
    <PageHeader title={t('Conversations')} description={t('Continue a deployment across turns; each turn is one Run and the runtime keeps the transcript.')} />
    <form className="surface surface--form" onSubmit={start}>
      <label className="field"><span>{t('Deployment')}</span>
        <select name="deploymentId" disabled={create.isPending} value={deploymentId} onChange={event => setDeploymentId(event.target.value)}>
          <option value="">{t('Select a deployment')}</option>
          {(deployments.data?.items ?? []).map((deployment) => <option key={deployment.id} value={deployment.id}>{deployment.name}</option>)}
        </select>
      </label>
      {command.snapshot && !create.isPending && <p role="status" className="muted-copy">
        {canRetry ? t('Creation unconfirmed. Retry to recover the same conversation.') : t('Changing the deployment starts a new conversation.')}
      </p>}
      <div className="form-actions">
        <button className="button button--primary" type="submit" disabled={create.isPending || !deploymentId}>
          {create.isPending ? t('Submitting…') : canRetry ? t('Retry creation') : t('Start conversation')}
        </button>
        {canRetry && !create.isPending && <button type="submit" value="new" className="button button--secondary">
          {t('Start another conversation')}
        </button>}
      </div>
    </form>
    {deployments.isPending ? <LoadingState label={t('Loading deployments')} /> : null}
    {deployments.isError ? <ErrorState error={deployments.error} retry={() => void deployments.refetch()} /> : null}
    <SubmissionError error={create.error} unconfirmed={command.snapshot !== undefined} />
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

/**
 * 读取路由中的会话及轮次，为每个会话独立维护输入和重试状态
 * @returns 无需传参，返回当前会话的详情页面
 */
export function ConversationDetailPage(): JSX.Element {
  const { conversationId = '' } = useParams();
  const { t, formatDate } = useI18n();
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
        {turns.data.items.map(turn => <li key={turn.id}>
          <Link to={`/runs/${turn.runId}`}>{t('Turn')} {turn.seq}</Link>
          <StatusBadge status={turnStatus(turn.state)} />
          <span>{formatDate(turn.createdAt)}</span>
        </li>)}
      </ol> : null}
      <TurnForm key={conversationId} conversationId={conversationId} turns={turns.data?.items ?? []}
        closed={conversation.data?.status === 'CLOSED'} />
    </div>
  </section>;
}

/**
 * 按会话隔离消息草稿，区分重试上一轮与主动发送下一轮
 * @param props 当前会话的非空 ID、已读取的轮次及是否关闭
 * @returns 消息输入和提交结果提示
 */
function TurnForm({ conversationId, turns, closed }: {
  conversationId: string;
  turns: readonly ConversationTurn[];
  closed: boolean;
}): JSX.Element {
  const { t } = useI18n();
  const queryClient = useQueryClient();
  const command = useFrozenCommand<{ input: { message: string } }>(`conversation-turn:${conversationId}`);
  const [message, setMessage] = useState(command.snapshot?.input.message ?? '');
  const text = message.trim();
  const canRetry = command.snapshot?.input.message === text;
  const submit = useMutation({
    // 不让请求在离线队列里等待，先分配本轮幂等键，再由用户决定是否重试
    networkMode: 'always',
    mutationFn: (intent: 'resume' | 'new') => command.execute(
      { input: { message: text } },
      (request, key) => platformClient.submitConversationTurn(conversationId, request, key),
      intent,
    ),
    /** 提交成功后刷新对应会话的轮次，不读取响应内容，无返回值 */
    onSuccess: () => { void queryClient.invalidateQueries({ queryKey: queryKeys.conversationTurns(conversationId) }); },
  });

  // 相同 requestId 足以确认受理，即使原 POST 还在等待响应
  const received = command.requestId !== undefined && turns.some(turn => turn.requestId === command.requestId);
  /** 轮询先确认时解除表单对旧请求的订阅，仅清空已发送的内容，无入参和清理函数 */
  useEffect(() => {
    if (!received) return;
    command.confirm();
    submit.reset();
    if (canRetry) setMessage('');
  }, [received, submit, command, canRetry]);

  /**
   * 仅在用户选择重试且原始报文未改变时复用幂等键
   * @param event 消息表单的提交事件
   * @returns 无返回值，提交结果由轮次列表展示
   */
  const send = (event: FormEvent<HTMLFormElement>): void => {
    event.preventDefault();
    if (!text || closed || submit.isPending || received) return;
    // reset 会解除本次 mutate 的回调，但不会取消请求或 useMutation 的全局回调
    submit.mutate(submissionIntent(event, canRetry), {
      /** 仅当前表单仍在等待本次提交时清空草稿，无需读取响应，无返回值 */
      onSuccess: () => setMessage(''),
    });
  };

  return <form onSubmit={send}>
    <label className="field"><span>{t('Next message')}</span>
      <textarea name="message" rows={3} value={message} disabled={submit.isPending || closed}
        onChange={event => setMessage(event.target.value)} />
    </label>
    {command.snapshot && !received && !submit.isPending && !closed && <p role="status" className="muted-copy">
      {canRetry ? t('Delivery unconfirmed. Retry to avoid a duplicate turn.') : t('Edited text will be sent as a new turn.')}
    </p>}
    <div className="form-actions">
      <button className="button button--primary" type="submit" disabled={submit.isPending || closed || !text || received}>
        {submit.isPending ? t('Submitting…') : canRetry ? t('Retry sending') : t('Send turn')}
      </button>
      {canRetry && !received && !submit.isPending && !closed && <button className="button button--secondary" type="submit" value="new">
        {t('Send as new message')}
      </button>}
    </div>
    <SubmissionError error={submit.error} unconfirmed={command.snapshot !== undefined} />
  </form>;
}
