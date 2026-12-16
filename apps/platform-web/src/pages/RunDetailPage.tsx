import { localizeError, useI18n, type Translate } from '../i18n';
import type { MessageKey } from '../i18n/catalog';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useState, type ReactNode } from 'react';
import { Link, useParams, useSearchParams } from 'react-router-dom';
import type { RunEvent, RunStatus, StudioLink } from '../api/contracts';
import { platformClient } from '../api/client';
import { queryKeys } from '../api/query-keys';
import { Icon } from '../components/Icons';
import { PageHeader } from '../components/PageHeader';
import { EmptyState, ErrorState, LoadingState } from '../components/States';
import { isTerminal, StatusBadge } from '../components/StatusBadge';
import { Dialog } from '../components/Dialog';

export function RunDetailPage(): JSX.Element {
  const { runId = '' } = useParams();
  const [params] = useSearchParams();
  return <RunDetailBody key={runId} runId={runId} returnTo={safeRunsReturn(params.get('returnTo'))} />;
}

export function safeRunsReturn(value: string | null): string {
  return value !== null && /^\/runs(?:\?[^#]*)?$/.test(value) && !value.includes('\\') ? value : '/runs';
}

export function RunDetailBody({ runId, returnTo = '/runs' }: { readonly runId: string; readonly returnTo?: string }): JSX.Element {
  const { t, formatDate } = useI18n();
  const [confirmCancel, setConfirmCancel] = useState(false);
  const queryClient = useQueryClient();
  const runQuery = useQuery({
    queryKey: queryKeys.run(runId),
    queryFn: () => platformClient.getRun(runId),
    enabled: runId !== '',
    refetchInterval: (query) => {
      const status = query.state.data?.status;
      return status !== undefined && isTerminal(status) ? false : 2_000;
    },
  });
  const eventsQuery = useQuery({
    // Separate terminal key ensures an older in-flight live request cannot satisfy the final read.
    queryKey: queryKeys.runEvents(runId, runQuery.data !== undefined && isTerminal(runQuery.data.status) ? 'terminal' : 'live'),
    queryFn: () => platformClient.listRunEvents(runId),
    enabled: runQuery.isSuccess,
    refetchInterval: runQuery.data !== undefined && isTerminal(runQuery.data.status) ? false : 2_000,
  });
  const lineage = useQuery({ queryKey: queryKeys.runLineage(runId), queryFn: () => platformClient.getRunLineage(runId), enabled: runQuery.isSuccess });
  const studioQuery = useQuery({
    queryKey: queryKeys.studioLink(runId),
    queryFn: () => platformClient.getStudioLink(runId),
    enabled: runQuery.isSuccess && runQuery.data.sessionId != null,
    staleTime: 0,
  });
  const cancelMutation = useMutation({
    mutationFn: () => platformClient.cancelRun(runId, 'Cancelled by user from Weaver Platform'),
    onSuccess: async () => {
      await queryClient.invalidateQueries({ queryKey: queryKeys.run(runId) });
      await queryClient.invalidateQueries({ queryKey: queryKeys.runs });
      setConfirmCancel(false);
    },
  });
  useEffect(() => {
    if (runQuery.data !== undefined && isTerminal(runQuery.data.status)) setConfirmCancel(false);
  }, [runQuery.data?.status]);

  if (runQuery.isPending) return <LoadingState label={t("Loading run")} />;
  if (runQuery.isError) return <ErrorState error={runQuery.error} retry={() => void runQuery.refetch()} />;

  const run = runQuery.data;
  const eventsConfirmed = eventsQuery.isSuccess;
  const events = eventsQuery.data?.events ?? [];
  const callChain = extractCallChainView(events);
  const caller = eventsConfirmed ? keyCaller(callChain) : null;
  const outcome = caller === null ? null : keyCallOutcome(callChain, run.status);
  const canCancel = !isTerminal(run.status);
  const studioObservationCurrent = studioQuery.isSuccess && studioQuery.error == null && !studioQuery.isFetching && !studioQuery.isPaused && !studioQuery.isRefetchError;
  const studioLinkAvailable = studioObservationCurrent && resolveStudioRoot(studioQuery.data, run.sessionId ?? undefined).url !== undefined;
  const studioButton = run.sessionId === null || run.sessionId === undefined
    ? <StudioButton link={studioQuery.data} />
    : <StudioButton link={studioQuery.data} sessionId={run.sessionId} />;
  return (
    <section>
      <PageHeader
        actions={studioLinkAvailable || canCancel ? (
          <>
            {studioLinkAvailable ? studioButton : null}
            {canCancel ? <button
              className="button button--danger"
              disabled={cancelMutation.isPending}
              onClick={() => setConfirmCancel(true)}
              type="button"
            >
              <Icon name="stop" /> {cancelMutation.isPending ? t("Cancelling…") : t("Cancel run")}
            </button> : null}
          </>
        ) : undefined}
        description={t("Platform lifecycle, normalized events, and the final Runtime result.")}
        meta={<><Link to={safeRunsReturn(returnTo)}>{t("Runs")}</Link><span>/</span><span className="mono">{shortId(run.id)}</span></>}
        title={t('Run {id}', { id: shortId(run.id) })}
      />
      {cancelMutation.isError ? <ErrorState error={cancelMutation.error} /> : null}
      {lineage.isError ? <ErrorState error={lineage.error} retry={() => void lineage.refetch()} /> : null}
      {lineage.data ? <div className="lineage"><Link to={`/agents/${lineage.data.agentId}`}>{lineage.data.agentName} / {lineage.data.version}</Link><span>→</span><Link to={`/deployments/${lineage.data.deploymentId}`}>{lineage.data.deploymentName} · {t('revision')} {lineage.data.revision}</Link><span>→</span><Link to={`/runtimes/${lineage.data.runtimeId}`}>{lineage.data.runtimeName}</Link></div> : null}
      {run.status === 'succeeded' ? (
        <div className="run-outcome run-outcome--succeeded" role="status">
          <span aria-hidden="true" className="run-outcome__mark">✓</span>
          <div>
            <strong>{t('Run completed successfully')}</strong>
            <p>{t('The Runtime reached a successful terminal state. Review events and connected systems for Agent outputs.')}</p>
          </div>
        </div>
      ) : null}
      <div className="run-summary">
        <SummaryCell label={t("Status")}>
          <span data-testid="run-status">
            {caller !== null && outcome !== null
              ? <KeyRunStatus outcome={outcome} runStatus={run.status} />
              : <StatusBadge status={run.status} />}
          </span>
        </SummaryCell>
        <SummaryCell label={t("Runtime")}><span>{lineage.data?.runtimeName ?? shortId(run.runtimeId)}</span></SummaryCell>
        <SummaryCell label={t("Agent version")}><span>{lineage.data?.version ?? shortId(run.agentVersionId)}</span></SummaryCell>
        <SummaryCell label={t("Updated")}><span>{formatDate(run.updatedAt)}</span></SummaryCell>
      </div>
      <div className="detail-layout">
        <div className="detail-main">
          <section className="surface detail-panel">
            <div className="surface__bar"><strong>{t("Event timeline")}</strong><span>{t("Normalized Runtime events")}</span></div>
            {eventsQuery.isPending ? <LoadingState label={t("Loading events")} /> : null}
            {eventsQuery.isError ? <>{isTerminal(run.status) ? <p className="info-panel" role="status">{t("Final event synchronization is pending. Retry to complete inspection.")}</p> : null}<ErrorState error={eventsQuery.error} retry={() => void eventsQuery.refetch()} /></> : null}
            {eventsQuery.data?.events.length === 0 ? (
              <EmptyState
                description={isTerminal(run.status) ? t("This Run finished without normalized Runtime events, for example cancellation before dispatch.") : t("The Runtime has not published any normalized events for this Run yet.")}
                eyebrow={isTerminal(run.status) ? t("No recorded events") : t("Waiting for Runtime")}
                title={isTerminal(run.status) ? t("No events recorded") : t("No events yet")}
              />
            ) : null}
            {eventsQuery.data?.events.length ? <EventTimeline events={eventsQuery.data.events} /> : null}
          </section>
          <section className="surface detail-panel">
            <div className="surface__bar"><strong>{t("Result")}</strong><span>{t("General outcome and Agent artifacts")}</span></div>
            <ExecutionEvidence events={eventsQuery.data?.events ?? []} result={run.result} />
            <OutlinePublication events={eventsQuery.data?.events ?? []} />
            {run.result ? <RunResultView result={run.result} /> : (
              <div className="pending-result"><div><strong>{isTerminal(run.status) ? t("No Runtime result") : t("Result pending")}</strong><p>{isTerminal(run.status) ? t("This Run finished without a Runtime result, for example cancellation before dispatch.") : t("The final outcome is published after the Runtime has flushed the durable Session.")}</p></div></div>
            )}
          </section>
        </div>
        <aside className="detail-side">
          <section className="surface info-panel">
            <h2>{t("Run identity")}</h2>
            <Definition label={t("Run ID")} value={run.id} />
            <Definition label={t("Deployment revision")} value={run.deploymentRevisionId} />
            <Definition label={t("Session ID")} value={run.sessionId ?? t("Not assigned")} muted={run.sessionId == null} />
            <Definition label={t("Created")} value={formatDate(run.createdAt)} />
          </section>
          {eventsConfirmed ? (caller === null || outcome === null ? (
            <CallChainPanel
              events={events}
              targetDeploymentId={lineage.data?.deploymentId}
              targetDeploymentName={lineage.data?.deploymentName}
            />
          ) : (
            <KeyCallPanel caller={caller} outcome={outcome} runStatus={run.status} />
          )) : null}
          <section className="surface info-panel studio-panel">
            <div className="studio-panel__title"><span className="studio-mark">RT</span><div><h2>{t("Runtime Studio")}</h2><p>{t("Low-level Session diagnostics")}</p></div></div>
            {studioQuery.isError ? <ErrorState error={studioQuery.error} retry={() => void studioQuery.refetch()} /> : run.sessionId == null ? <p className="studio-unavailable">{t("No Session assigned yet.")}</p> : <StudioAvailability link={studioQuery.data} loading={!studioObservationCurrent} sessionId={run.sessionId} />}
          </section>
          <section className="surface info-panel">
            <h2>{t("Input snapshot")}</h2>
            <pre className="json-block">{formatJson(run.input)}</pre>
          </section>
        </aside>
      </div>
      {confirmCancel ? <Dialog title={t("Cancel this run?")} onClose={() => setConfirmCancel(false)}><p>{t("Request cancellation of this execution. Completed Runs cannot be changed.")}</p>{cancelMutation.isError ? <ErrorState error={cancelMutation.error} /> : null}<div className="dialog__actions"><button className="button button--secondary" onClick={() => setConfirmCancel(false)}>{t("Keep running")}</button><button className="button button--danger" disabled={cancelMutation.isPending || isTerminal(run.status)} onClick={() => cancelMutation.mutate()}>{cancelMutation.isPending ? t("Cancelling…") : t("Confirm cancellation")}</button></div></Dialog> : null}
    </section>
  );
}

type JsonObject = Record<string, unknown>;

export type CallChainDenial = {
  readonly cursor: number;
  readonly sessionId: string;
  readonly toolName: string | null;
  readonly reason: string | null;
};

export type CallChainAction = {
  readonly cursor: number;
  readonly sessionId: string;
  readonly type: string;
  readonly toolName: string | null;
  readonly decision: string | null;
  readonly reason: string | null;
};

export type CallChainGrantGap = {
  readonly serverId: string | null;
  readonly missingFromEffective: readonly string[];
};

export type CallChainView = {
  readonly caller: JsonObject | null;
  readonly authorizationScope: JsonObject | null;
  readonly grantGaps: readonly CallChainGrantGap[];
  readonly actions: readonly CallChainAction[];
  readonly denials: readonly CallChainDenial[];
};

const CALL_ACTION_TYPES = new Set([
  'invocation.authorization.denied',
  'tool.call.completed',
  'tool.call.failed',
  'tool.authorization.denied',
]);

const INVOCATION_SCOPE_VERSION = 'weaver.invocation-authorization-scope.v1';
const TOOL_SCOPE_VERSION = 'weaver.tool-authorization-scope.v1';
const AUTH_DENY_REASONS = new Set(['missing-credential', 'invalid-credential', 'not-bound']);

export type KeyCaller = {
  readonly invokerId: string;
  readonly invokerSubject: string | null;
};

export type KeyCallOutcome = 'succeeded' | 'failed' | 'denied' | 'pending';

/**
 * 这把 Key 发起的 Run 才有调用方 ID。没有 ID 的 Run 仍走原来的调用链侧栏。
 *
 * @param view 从事件抽出的调用链
 * @returns 别名快照和 ID；不是 Key 发起时为 null
 */
export function keyCaller(view: CallChainView): KeyCaller | null {
  const id = view.caller?.invokerId;
  if (typeof id !== 'string' || id.length === 0) return null;
  const subject = view.caller?.invokerSubject;
  return { invokerId: id, invokerSubject: typeof subject === 'string' && subject.length > 0 ? subject : null };
}

/**
 * 鉴权拒绝是无权限。鉴权通过后，成功、失败（含取消）和尚未终态分开。
 * 工具 allowlist 拒绝不改变这三态。
 *
 * @param view 从事件抽出的调用链
 * @param runStatus 当前 Run 状态
 * @returns 三态或 pending；不是 Key 发起时为 null
 */
export function keyCallOutcome(view: CallChainView, runStatus: string): KeyCallOutcome | null {
  if (keyCaller(view) === null) return null;
  const decision = typeof view.authorizationScope?.decision === 'string' ? view.authorizationScope.decision : null;
  const reason = typeof view.authorizationScope?.reason === 'string' ? view.authorizationScope.reason : null;
  const invocationDenied = view.actions.some((action) => action.type === 'invocation.authorization.denied');
  if (decision === 'deny' || invocationDenied || (reason !== null && AUTH_DENY_REASONS.has(reason))) return 'denied';
  if (runStatus === 'succeeded') return 'succeeded';
  if (runStatus === 'failed' || runStatus === 'cancelled') return 'failed';
  return 'pending';
}

/**
 * 调用方位置只拼别名和 ID，不写产品标题。
 *
 * @param alias 当前别名；可空时只显示 ID
 * @param invokerId 调用方 ID
 * @returns 别名和 ID
 */
export function formatKeyCaller(alias: string | null, invokerId: string): string {
  const name = alias?.trim() ?? '';
  return name === '' ? invokerId : `${name} ${invokerId}`;
}

/**
 * 历史行和 Run 详情共用同一组文案。pending 显示 Run 自己的状态，不说成失败。
 *
 * @param outcome 三态或 pending
 * @param runStatus 当前 Run 状态
 * @returns catalog 键
 */
export function keyCallOutcomeMessage(outcome: KeyCallOutcome, runStatus: RunStatus): MessageKey {
  if (outcome === 'denied') return 'No access';
  if (outcome === 'succeeded') return 'succeeded';
  if (outcome === 'failed') return 'failed';
  return runStatus;
}

/**
 * 从同一条 Run 事件链读出 caller、授权范围、授权缺漏与调用动作（含外部拒绝）。
 * 只读事件 payload，不拼审计表；忽略密钥形字段。
 * 只有 Key 发起的 Run 丢掉 MCP tool-authorization-scope；非 Key Run 仍展示工具缺漏。
 *
 * @param events 已标准化的 Run 事件；可空数组
 * @returns caller / scope / grantGaps / actions / denials；缺字段时为 null 或空列表
 */
export function extractCallChainView(events: readonly RunEvent[]): CallChainView {
  const started = events.find((event) => event.type === 'run.started');
  const startedPayload = asObject(started?.payload);
  const caller = asObject(startedPayload?.caller);
  const authorizationScope = selectAuthorizationScope(startedPayload, caller);
  const actions = events
    .filter((event) => CALL_ACTION_TYPES.has(event.type))
    .map((event) => {
      const payload = asObject(event.payload);
      const matched = asObject(payload?.matched);
      return {
        cursor: event.cursor,
        sessionId: event.sessionId,
        type: event.type,
        toolName: typeof payload?.toolName === 'string' ? payload.toolName : null,
        decision: typeof payload?.decision === 'string' ? payload.decision : null,
        reason: typeof matched?.reason === 'string' ? matched.reason : null,
      };
    });
  return {
    caller: caller === null ? null : publicCaller(caller),
    authorizationScope,
    grantGaps: grantGapsFromScope(authorizationScope),
    actions,
    denials: actions
      .filter((action) => action.type === 'tool.authorization.denied'
        || action.type === 'invocation.authorization.denied')
      .map((action) => ({
        cursor: action.cursor,
        sessionId: action.sessionId,
        toolName: action.toolName,
        reason: action.reason,
      })),
  };
}

/**
 * Key 发起（caller.invokerId 非空）只保留 invocation scope。
 * 非 Key Run 保留事件上的范围，包括 weaver.tool-authorization-scope.v1。
 *
 * @param startedPayload run.started.payload；可空
 * @param caller run.started.payload.caller；可空
 * @returns 选中的授权范围；Key Run 没有 Deployment 范围时为 null
 */
function selectAuthorizationScope(startedPayload: JsonObject | null, caller: JsonObject | null): JsonObject | null {
  if (isKeyInitiatedCaller(caller)) {
    return invocationAuthorizationScope(startedPayload, caller);
  }
  const top = asObject(startedPayload?.authorizationScope);
  if (top !== null) {
    return top;
  }
  return asObject(caller?.authorization);
}

function isKeyInitiatedCaller(caller: JsonObject | null): boolean {
  return typeof caller?.invokerId === 'string' && caller.invokerId.length > 0;
}

/**
 * 调用 Key 的授权范围只看 Deployment 绑定，不读 MCP 工具 allowlist。
 *
 * @param startedPayload run.started.payload；可空
 * @param caller run.started.payload.caller；可空
 * @returns weaver.invocation-authorization-scope.v1；没有 Deployment 范围时为 null
 */
function invocationAuthorizationScope(startedPayload: JsonObject | null, caller: JsonObject | null): JsonObject | null {
  const top = asObject(startedPayload?.authorizationScope);
  if (isInvocationAuthorizationScope(top)) {
    return top;
  }
  const nested = asObject(caller?.authorization);
  return isInvocationAuthorizationScope(nested) ? nested : null;
}

function isInvocationAuthorizationScope(scope: JsonObject | null): boolean {
  return scope !== null && scope.schemaVersion === INVOCATION_SCOPE_VERSION;
}

/**
 * 从已选中的授权范围计算缺漏：Deployment 未绑定，以及 MCP 声明了但未生效的工具。
 * 不在这里按 schema 丢弃范围；Key / 非 Key 的取舍在 selectAuthorizationScope。
 *
 * @param scope 已选中的授权范围；可空
 * @returns Deployment 绑定缺漏与工具 allowlist 缺漏
 */
function grantGapsFromScope(scope: JsonObject | null): CallChainGrantGap[] {
  const gaps: CallChainGrantGap[] = [];
  const target = typeof scope?.targetDeploymentId === 'string' ? scope.targetDeploymentId : null;
  if (target !== null) {
    const bound = new Set(stringList(scope?.boundDeploymentIds));
    if (!bound.has(target)) {
      gaps.push({ serverId: target, missingFromEffective: [target] });
    }
  }
  const servers = scope?.mcpServers;
  if (!Array.isArray(servers)) {
    return gaps;
  }
  return gaps.concat(servers.flatMap((server) => {
    const record = asObject(server);
    const declared = stringList(record?.toolAllowlist);
    const effective = new Set(stringList(record?.effectiveToolAllowlist));
    const missingFromEffective = declared.filter((name) => !effective.has(name));
    if (missingFromEffective.length === 0) {
      return [];
    }
    return [{ serverId: typeof record?.id === 'string' ? record.id : null, missingFromEffective }];
  }));
}

/**
 * 把 JSON 字段收成字符串列表，忽略非字符串元素。
 *
 * @param value 期望是字符串数组；其他类型视为空
 * @returns 仅含字符串的列表
 */
function stringList(value: unknown): string[] {
  return Array.isArray(value) ? value.filter((entry): entry is string => typeof entry === 'string') : [];
}

function asObject(value: unknown): JsonObject | null {
  return value !== null && typeof value === 'object' && !Array.isArray(value) ? value as JsonObject : null;
}

/**
 * Key 发起的 Run 顶栏用三态，不用平台 run.status。
 * 无权限覆盖鉴权拒绝；失败只在鉴权通过之后；进行中沿用 Run 自己的状态。
 *
 * @param outcome 已判定的三态或 pending
 * @param runStatus 当前 Run 状态，仅 pending 时显示
 * @returns 顶栏状态
 */
function KeyRunStatus({ outcome, runStatus }: {
  readonly outcome: KeyCallOutcome;
  readonly runStatus: RunStatus;
}): JSX.Element {
  const { t } = useI18n();
  const tone = outcome === 'pending' ? runStatus : outcome;
  return (
    <span className={`status status--${tone}`}>
      <span aria-hidden="true" className="status__dot" />
      {t(keyCallOutcomeMessage(outcome, runStatus))}
    </span>
  );
}

function KeyCallPanel({ caller, outcome, runStatus }: {
  readonly caller: KeyCaller;
  readonly outcome: KeyCallOutcome;
  readonly runStatus: RunStatus;
}): JSX.Element {
  const { t } = useI18n();
  const current = useQuery({
    queryKey: queryKeys.invoker(caller.invokerId),
    queryFn: () => platformClient.getInvoker(caller.invokerId),
  });
  const alias = current.data?.subject ?? caller.invokerSubject;
  return (
    <section className="surface info-panel" data-testid="key-call-state" aria-label={t('Call outcome')}>
      <h2>{t('Call outcome')}</h2>
      <dl>
        <Definition label={t('Caller')} value={formatKeyCaller(alias, caller.invokerId)} wrap />
        <Definition label={t('Outcome')} value={t(keyCallOutcomeMessage(outcome, runStatus))} />
      </dl>
    </section>
  );
}

/**
 * 非 Key Run 的调用链。事件未确认不是 Key 发起之前不渲染。
 *
 * @param events 当前 Run 的事件列表
 * @returns 调用链侧栏
 */
function CallChainPanel({ events, targetDeploymentId, targetDeploymentName }: {
  readonly events: readonly RunEvent[];
  readonly targetDeploymentId: string | undefined;
  readonly targetDeploymentName: string | undefined;
}): JSX.Element {
  const { t } = useI18n();
  const chain = extractCallChainView(events);
  const keyInitiated = isKeyInitiatedCaller(chain.caller);
  const toolScope = chain.authorizationScope?.schemaVersion === TOOL_SCOPE_VERSION;
  const gapText = chain.grantGaps.length === 0
    ? t('No grant gaps on this chain')
    : chain.grantGaps
      .map((gap) => toolScope
        ? `${gap.serverId ?? '?'} · ${gap.missingFromEffective.join(', ')}`
        : `${t('Target is not bound to this call key')} · ${deploymentLabel(gap.serverId, targetDeploymentId, targetDeploymentName)}`)
      .join('\n');
  const actionText = chain.actions.length === 0
    ? t('None on this chain')
    : chain.actions
      .map((action) => {
        if (action.type === 'invocation.authorization.denied') {
          return callChainLine([t('Denied'), action.reason, action.decision]);
        }
        const subject = action.toolName ?? action.reason ?? action.type;
        return `${subject} · ${action.type} · ${action.decision ?? action.reason ?? '?'}`;
      })
      .join('\n');
  return (
    <section className="surface info-panel" data-testid="call-chain">
      <h2>{t('Call chain')}</h2>
      <p>{t(keyInitiated
        ? 'The caller is the call key. Authorization scope is its Deployment grants.'
        : 'Caller, authorization scope, call actions, and intercepts from this Run’s events.')}</p>
      <Definition label={t('Caller')} value={formatCallerText(chain.caller, t)} wrap />
      <Definition
        label={t('Authorization scope')}
        value={formatScopeText(chain.authorizationScope, t, targetDeploymentId, targetDeploymentName)}
        wrap
      />
      <Definition label={t('Grant gaps')} value={gapText} wrap />
      <Definition label={t('Call actions')} value={actionText} wrap />
    </section>
  );
}

/**
 * 展示用 caller：去掉任何像密钥的键名，避免控制台误显示凭据。
 *
 * @param caller run.started.payload.caller
 * @returns 不含 secret/token/password/credential 键的对象
 */
function publicCaller(caller: JsonObject): JsonObject {
  return Object.fromEntries(Object.entries(caller).filter(([key]) => !/secret|token|password|credential/i.test(key)));
}

function ExecutionEvidence({ events, result }: { readonly events: readonly RunEvent[]; readonly result: NonNullable<import('../api/contracts').Run['result']> | null | undefined }): JSX.Element | null {
  const { t } = useI18n();
  const capabilityEvents = events.filter((event) =>
    (event.type.startsWith('ops.') && event.type !== 'ops.outline.published')
    || event.type.includes('tool_execution')
    || event.type.startsWith('tool.'));
  const artifactCount = result?.artifacts.length ?? 0;
  if (events.length === 0 && result === null) return null;
  return (
    <div className="info-panel execution-evidence" role="status">
      <strong>{t('Execution evidence')}</strong>
      <p>{t('Durable facts observed for this Run; counts are read from the Platform API.')}</p>
      <dl>
        <Definition label={t('Normalized events')} value={String(events.length)} />
        <Definition label={t('Capability/tool events')} value={String(capabilityEvents.length)} />
        <Definition label={t('Durable artifacts')} value={String(artifactCount)} />
        <Definition label={t('Terminal result')} value={result?.outcome ?? t('Pending')} />
      </dl>
    </div>
  );
}

export function resolveStudioRoot(link: StudioLink | undefined, expectedSessionId?: string): { readonly url?: string; readonly reason?: string } {
  if (link === undefined) return { reason: 'Studio metadata is loading.' };
  if (!link.available) return { reason: link.reason ?? 'Studio access is disabled for this Runtime.' };
  if (expectedSessionId !== undefined && link.sessionId !== expectedSessionId) return { reason: 'Studio metadata does not match this Session.' };
  if (link.directNavigation !== false) {
    return { reason: 'This UI only supports the current Studio root navigation contract.' };
  }
  if (link.url === undefined) return { reason: 'The Platform API did not return an authorized Studio URL.' };
  try {
    const url = new URL(link.url);
    if (url.protocol !== 'http:' && url.protocol !== 'https:') {
      return { reason: 'The authorized Studio URL must use HTTP or HTTPS.' };
    }
    if (url.username || url.password || url.search || url.hash) return { reason: 'Studio root must not contain credentials, query parameters or a fragment.' };
    return { url: link.url };
  } catch {
    return { reason: 'The Platform API returned an invalid Studio URL.' };
  }
}

function StudioButton({ link, sessionId }: { readonly link: StudioLink | undefined; readonly sessionId?: string }): JSX.Element | null {
  const { t } = useI18n();
  const target = resolveStudioRoot(link, sessionId);
  if (target.url === undefined) return null;
  return <a className="button button--secondary" href={target.url} rel="noreferrer" target="_blank"><Icon name="external" /> {t("Open Runtime diagnostics")}</a>;
}

function StudioAvailability({ link, loading, sessionId }: { readonly link: StudioLink | undefined; readonly loading: boolean; readonly sessionId: string }): JSX.Element {
  const { t, locale } = useI18n();
  const target = resolveStudioRoot(link, sessionId);
  if (loading) return <p className="muted-copy">{t("Checking access policy…")}</p>;
  if (target.url === undefined) return <div className="studio-unavailable"><p>{localizeError(locale, target.reason ?? '') ?? t('Studio access is unavailable.')}</p>{target.reason && !localizeError(locale, target.reason) ? <details><summary>{t('Technical details')}</summary>{target.reason}</details> : null}</div>;
  return (
    <>
      <p>{t("Opens the trusted Studio root returned by the Platform API.")}</p>
      <p className="studio-note">{t("Direct per-Session navigation is not available in the pinned Runtime release. Use the Session ID above inside Runtime diagnostics.")}</p>
    </>
  );
}

function EventTimeline({ events }: { readonly events: readonly RunEvent[] }): JSX.Element {
  const { t, formatDate } = useI18n();
  return (
    <ol className="timeline">
      {events.map((event) => (
        <li key={event.cursor}>
          <span className="timeline__rail"><span /></span>
          <div className="timeline__body">
            <div className="timeline__heading"><strong>{humanize(event.type)}</strong><time dateTime={event.occurredAt}>{formatDate(event.occurredAt)}</time></div>
            <span className="timeline__meta">{t("cursor")} {event.cursor} · {t('session')} <span className="mono">{shortId(event.sessionId)}</span></span>
            <details className="event-inspector"><summary>{t("Inspect event #")}{event.cursor}</summary><pre className="json-block json-block--event">{formatJson(event)}</pre></details>
          </div>
        </li>
      ))}
    </ol>
  );
}

function OutlinePublication({ events }: { readonly events: readonly RunEvent[] }): JSX.Element | null {
  const { t } = useI18n();
  const publication = [...events].reverse().map(readOutlinePublication).find((value) => value !== undefined);
  if (publication === undefined) return null;
  return (
    <div className="info-panel outline-publication" role="status">
      <strong>{t('Verified Outline incident report')}</strong>
      <p>{t('The Runtime published this report and verified it with an Outline read-back before the Run settled.')}</p>
      <a href={publication.url} rel="noreferrer" target="_blank">{t('Open incident report')}<Icon name="external" /></a>
      <dl>
        <Definition label={t('Outline document ID')} value={publication.resourceId} />
        <Definition label={t('Report digest')} value={publication.reportDigest} />
      </dl>
    </div>
  );
}

function readOutlinePublication(event: RunEvent): { readonly url: string; readonly resourceId: string; readonly reportDigest: string } | undefined {
  if (event.type !== 'ops.outline.published') return undefined;
  const payload = event.payload;
  if (payload.schemaVersion !== 'weaver.development-pi-ops-outline-publication.v1'
    || typeof payload.reportDigest !== 'string' || !/^sha256:[a-f0-9]{64}$/u.test(payload.reportDigest)
    || payload.receipt === null || typeof payload.receipt !== 'object' || Array.isArray(payload.receipt)) return undefined;
  const receipt = payload.receipt as Record<string, unknown>;
  if (receipt.verified !== true || typeof receipt.resourceId !== 'string' || receipt.resourceId.length === 0
    || typeof receipt.resourceUrl !== 'string') return undefined;
  try {
    const url = new URL(receipt.resourceUrl);
    if (url.protocol !== 'https:' || url.username || url.password || url.hash) return undefined;
  } catch { return undefined; }
  return { url: receipt.resourceUrl, resourceId: receipt.resourceId, reportDigest: payload.reportDigest };
}

function RunResultView({ result }: { readonly result: NonNullable<import('../api/contracts').Run['result']> }): JSX.Element {
  const { t, formatDate } = useI18n();
  return (
    <div className="result-view">
      <div className="result-view__heading"><StatusBadge status={result.outcome} /><time dateTime={result.completedAt}>{formatDate(result.completedAt)}</time></div>
      {result.summary ? <p className="result-summary">{result.summary}</p> : null}
      {result.output !== undefined ? <pre className="json-block">{formatJson(result.output)}</pre> : null}
      {result.artifacts.length > 0 ? (
        <div className="artifact-list">
          <span className="eyebrow">{t("Artifacts")}</span>
          {result.artifacts.map((artifact) => <ArtifactReference artifact={artifact} key={`${artifact.name}:${artifact.uri}`} />)}
        </div>
      ) : null}
    </div>
  );
}

/**
 * Weaver-owned object receipts are durable evidence identifiers, not browser
 * URLs. Rendering them as anchors makes the page appear to offer a broken
 * download and hides the digest that proves which immutable object settled
 * with the Run. Keep external artifact URLs clickable while exposing the
 * provider-neutral receipt and digest as inspectable text.
 */
function ArtifactReference({ artifact }: { readonly artifact: NonNullable<import('../api/contracts').Run['result']>['artifacts'][number] }): JSX.Element {
  const { t } = useI18n();
  const isWeaverObject = artifact.uri.startsWith('weaver-object:');
  if (!isWeaverObject) {
    return <a href={artifact.uri} rel="noreferrer" target="_blank">{artifact.name}<Icon name="external" /></a>;
  }
  return (
    <div className="artifact-reference" data-artifact-uri={artifact.uri}>
      <span>{artifact.name}</span>
      <span className="muted-copy" title={artifact.uri}>{t('Durable receipt')}: <span className="mono">{artifact.digest ?? artifact.uri}</span></span>
    </div>
  );
}

function SummaryCell({ label, children }: { readonly label: string; readonly children: ReactNode }): JSX.Element {
  return <div><span>{label}</span><strong>{children}</strong></div>;
}

function Definition({ label, value, muted = false, wrap = false }: {
  readonly label: string;
  readonly value: string;
  readonly muted?: boolean;
  readonly wrap?: boolean;
}): JSX.Element {
  const classes = [muted ? 'muted-copy' : 'mono', wrap ? 'definition-value--wrap' : ''].filter(Boolean).join(' ');
  return <div className="definition"><dt>{label}</dt><dd className={classes} title={value}>{value}</dd></div>;
}

function callChainLine(parts: Array<string | null | undefined>): string {
  return parts
    .map((part) => (typeof part === 'string' ? part.trim() : ''))
    .filter((part) => part !== '')
    .join(' · ');
}

function formatCallerText(caller: JsonObject | null, t: Translate): string {
  if (caller === null) {
    return t('Not on events yet');
  }
  const subject = typeof caller.invokerSubject === 'string' ? caller.invokerSubject : null;
  const invokerId = typeof caller.invokerId === 'string' ? caller.invokerId : null;
  if (invokerId !== null) {
    return formatKeyCaller(subject, invokerId);
  }
  if (subject === null) {
    return t('Not on events yet');
  }
  return subject;
}

function formatScopeText(
  scope: JsonObject | null,
  t: Translate,
  targetDeploymentId?: string,
  targetDeploymentName?: string,
): string {
  if (scope === null) {
    return t('Not on events yet');
  }
  if (scope.schemaVersion === TOOL_SCOPE_VERSION) {
    return formatJson(scope);
  }
  if (!isInvocationAuthorizationScope(scope)) {
    return t('Not on events yet');
  }
  const bound = stringList(scope.boundDeploymentIds);
  const targetId = typeof scope.targetDeploymentId === 'string' ? scope.targetDeploymentId : null;
  const boundText = bound.length === 0
    ? t('None bound')
    : bound.map((id) => deploymentLabel(id, targetDeploymentId, targetDeploymentName)).join(', ');
  return [
    callChainLine([
      typeof scope.decision === 'string' ? scope.decision : null,
      typeof scope.reason === 'string' ? scope.reason : null,
    ]),
    `${t('Target deployment')} ${deploymentLabel(targetId, targetDeploymentId, targetDeploymentName)}`,
    `${t('Bound deployments')} ${boundText}`,
  ].filter((line) => line.trim() !== '').join('\n');
}

function deploymentLabel(
  deploymentId: string | null,
  targetDeploymentId?: string,
  targetDeploymentName?: string,
): string {
  if (deploymentId === null) {
    return '?';
  }
  if (targetDeploymentName && targetDeploymentId === deploymentId) {
    return `${targetDeploymentName} (${shortId(deploymentId)})`;
  }
  return shortId(deploymentId);
}

function shortId(value: string): string {
  return value.length > 12 ? `${value.slice(0, 8)}…${value.slice(-4)}` : value;
}

function formatJson(value: unknown): string {
  try {
    return JSON.stringify(value, null, 2) ?? 'null';
  } catch {
    return '[unserializable value]';
  }
}

function humanize(value: string): string {
  return value.replace(/[._-]+/g, ' ').replace(/\b\w/g, (letter) => letter.toUpperCase());
}
