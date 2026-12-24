// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PlatformApiError, platformClient } from '../src/api/client';
import type { ConversationTurn } from '../src/api/contracts';
import { queryKeys } from '../src/api/query-keys';
import { ConversationDetailPage, ConversationsPage } from '../src/pages/ConversationsPage';

const CONVERSATION = {
  id: '11111111-1111-4111-8111-111111111111',
  deploymentId: '22222222-2222-4222-8222-222222222222',
  deploymentRevisionId: '33333333-3333-4333-8333-333333333333',
  agentVersionId: '44444444-4444-4444-8444-444444444444',
  runtimeId: '55555555-5555-4555-8555-555555555555',
  status: 'ACTIVE' as const,
  createdAt: '2026-10-22T00:00:00Z',
  lastActiveAt: '2026-10-22T00:00:00Z',
  idleTtlSeconds: 1800,
  idleTtlSource: 'WORKLOAD' as const,
};

const TURN: ConversationTurn = {
  id: '66666666-6666-4666-8666-666666666666',
  conversationId: CONVERSATION.id,
  seq: 1,
  runId: '77777777-7777-4777-8777-777777777777',
  requestId: 'r1',
  state: 'DONE',
  createdAt: CONVERSATION.createdAt,
};

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

/**
 * 在独立的查询缓存中挂载会话页面，避免用例间共享轮询结果
 * @param element 待展示的会话列表或详情页
 * @param path 初始路由，默认进入会话列表
 * @returns 当前页面使用的查询客户端，供用例控制轮询时序
 */
function renderPage(element: JSX.Element, path = '/conversations'): QueryClient {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={[path]}>
        <Routes>
          <Route path="/conversations" element={element} />
          <Route path="/conversations/:conversationId" element={element} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
  return client;
}

/** 挂载创建表单并选中同一部署，无入参，返回创建接口的调用记录 */
async function prepareCreation() {
  vi.spyOn(platformClient, 'listDeployments').mockResolvedValue({
    items: [{
      id: CONVERSATION.deploymentId, name: 'Support deployment',
      activeRevisionId: CONVERSATION.deploymentRevisionId, createdAt: CONVERSATION.createdAt,
    }],
  });
  const create = vi.spyOn(platformClient, 'createConversation').mockResolvedValue(CONVERSATION);
  renderPage(<ConversationsPage />);
  await screen.findByText('Support deployment');
  await userEvent.selectOptions(screen.getByLabelText('Deployment'), CONVERSATION.deploymentId);
  return create;
}

/** 打开空会话并填入首条消息，无入参，返回输入框、查询客户端和轮次接口的模拟对象 */
async function prepareMessage() {
  vi.spyOn(platformClient, 'getConversation').mockResolvedValue(CONVERSATION);
  const turns = vi.spyOn(platformClient, 'listConversationTurns').mockResolvedValue({ items: [] });
  const submit = vi.spyOn(platformClient, 'submitConversationTurn')
    .mockImplementation(async (_id, _body, requestId) => ({ ...TURN, requestId }));
  const client = renderPage(<ConversationDetailPage />, `/conversations/${CONVERSATION.id}`);
  await screen.findByText('Send the first message');
  const field = screen.getByLabelText('Next message');
  await userEvent.type(field, '继续');
  return { client, field, turns, submit };
}

/** 挂起一次消息提交，无入参，返回可按指定顺序成功或失败的请求 */
function pendingTurn() {
  let resolve!: (turn: ConversationTurn) => void;
  let reject!: (error: PlatformApiError) => void;
  const promise = new Promise<ConversationTurn>((accept, decline) => {
    resolve = accept;
    reject = decline;
  });
  return { promise, resolve, reject };
}

/**
 * 让轮询先于提交响应确认同一个请求
 * @param retry 是否先模拟原请求超时，再挂起重试请求
 * @returns 待完成的提交、已确认的轮次和表单上下文
 */
async function confirmByPolling(retry = false) {
  const { client, field, turns, submit } = await prepareMessage();
  const post = pendingTurn();
  // 迟到的 401 只可能拒绝重试，已入库的轮次来自之前超时的请求
  if (retry) {
    submit.mockRejectedValueOnce(new PlatformApiError(504, 'Timeout'));
    await userEvent.click(screen.getByRole('button', { name: 'Send turn' }));
  }
  submit.mockReturnValueOnce(post.promise);
  await userEvent.click(await screen.findByRole('button', { name: retry ? 'Retry sending' : 'Send turn' }));
  expect(field).toHaveProperty('disabled', true);
  const requestId = submit.mock.calls[0]![2];
  const confirmed = { ...TURN, requestId };
  // 走页面实际的查询函数，控制轮询先于 POST 返回，无需等待定时器
  turns.mockResolvedValue({ items: [confirmed] });
  await act(() => client.refetchQueries({ queryKey: queryKeys.conversationTurns(CONVERSATION.id) }));
  await screen.findByRole('link', { name: 'Turn 1' });
  await waitFor(() => expect(field).toHaveProperty('disabled', false));
  expect(field).toHaveProperty('value', '');
  return { client, field, submit, post, confirmed };
}

describe('conversation pages', () => {
  it('starts a conversation from a deployment', async () => {
    const create = await prepareCreation();
    await userEvent.click(screen.getByRole('button', { name: 'Start conversation' }));

    expect(create).toHaveBeenCalledWith({ deploymentId: CONVERSATION.deploymentId }, expect.any(String));
  });

  it('keeps the original creation request after a timeout and an unauthorized retry', async () => {
    const create = await prepareCreation();
    create.mockRejectedValueOnce(new PlatformApiError(504, 'Timeout'))
      .mockRejectedValueOnce(new PlatformApiError(401, 'Unauthorized'));
    const primary = screen.getByRole('button', { name: 'Start conversation' });
    await userEvent.click(primary);
    await userEvent.click(await screen.findByRole('button', { name: 'Retry creation' }));
    expect((await screen.findByRole('alert')).textContent).toContain('same account');
    // 同一身份恢复鉴权后再次点主按钮，不能把原请求当成新建
    await userEvent.click(primary);
    expect(create).toHaveBeenCalledTimes(3);
    expect(create.mock.calls[0]).toEqual([{ deploymentId: CONVERSATION.deploymentId }, expect.any(String)]);
    expect(create.mock.calls[1]).toEqual(create.mock.calls[0]);
    expect(create.mock.calls[2]).toEqual(create.mock.calls[0]);
  });

  it('releases a creation request rejected on the first attempt', async () => {
    const create = await prepareCreation();
    create.mockRejectedValueOnce(new PlatformApiError(401, 'Unauthorized'));
    await userEvent.click(screen.getByRole('button', { name: 'Start conversation' }));
    await screen.findByRole('alert');
    await userEvent.click(screen.getByRole('button', { name: 'Start conversation' }));
    expect(create).toHaveBeenCalledTimes(2);
    expect(create.mock.calls[1]![1]).not.toBe(create.mock.calls[0]![1]);
  });

  it('lists turns and submits the next one', async () => {
    vi.spyOn(platformClient, 'getConversation').mockResolvedValue(CONVERSATION);
    const turns = vi.spyOn(platformClient, 'listConversationTurns').mockResolvedValue({ items: [TURN] });
    const submit = vi.spyOn(platformClient, 'submitConversationTurn').mockResolvedValue(TURN);

    renderPage(<ConversationDetailPage />, `/conversations/${CONVERSATION.id}`);
    await screen.findByRole('link', { name: /Turn 1/ });
    expect(turns).toHaveBeenCalledWith(CONVERSATION.id);

    await userEvent.type(screen.getByLabelText('Next message'), 'hello again');
    await userEvent.click(screen.getByRole('button', { name: 'Send turn' }));

    expect(submit).toHaveBeenCalledWith(CONVERSATION.id, { input: { message: 'hello again' } }, expect.any(String));
  });

  it.each([401, 403])('keeps the same message and key when a retry returns %i', async (status) => {
    const { submit } = await prepareMessage();
    submit.mockRejectedValueOnce(new PlatformApiError(504, 'Timeout'))
      .mockRejectedValueOnce(new PlatformApiError(status, 'Access denied'));
    const primary = screen.getByRole('button', { name: 'Send turn' });
    await userEvent.click(primary);
    await userEvent.click(await screen.findByRole('button', { name: 'Retry sending' }));
    expect((await screen.findByRole('alert')).textContent).toContain(status === 401 ? 'same account' : 'permission');
    await userEvent.click(primary);
    expect(submit).toHaveBeenCalledTimes(3);
    expect(submit.mock.calls[0]).toEqual([CONVERSATION.id, { input: { message: '继续' } }, expect.any(String)]);
    expect(submit.mock.calls[1]).toEqual(submit.mock.calls[0]);
    expect(submit.mock.calls[2]).toEqual(submit.mock.calls[0]);
  });

  it('keeps waiting when polling returns a different request', async () => {
    const { client, field, turns, submit } = await prepareMessage();
    const post = pendingTurn();
    submit.mockReturnValueOnce(post.promise);
    await userEvent.click(screen.getByRole('button', { name: 'Send turn' }));
    turns.mockResolvedValue({ items: [TURN] });
    await act(() => client.refetchQueries({ queryKey: queryKeys.conversationTurns(CONVERSATION.id) }));
    await screen.findByRole('link', { name: 'Turn 1' });
    expect(field).toHaveProperty('disabled', true);
    expect(field).toHaveProperty('value', '继续');
    await act(async () => post.resolve({ ...TURN, seq: 2, requestId: submit.mock.calls[0]![2] }));
    await waitFor(() => expect(field).toHaveProperty('disabled', false));
    expect(field).toHaveProperty('value', '');
  });

  it.each([202, 504, 401])('preserves a new draft when the confirmed POST later returns %i', async (status) => {
    const { client, field, post, confirmed } = await confirmByPolling(status === 401);
    await userEvent.type(field, '下一条草稿');
    await act(async () => {
      if (status === 202) post.resolve(confirmed);
      else post.reject(new PlatformApiError(status, 'Late failure'));
    });
    // 等旧请求真正结束，避免在迟到的成功或失败回调执行前误判
    await waitFor(() => expect(client.isMutating()).toBe(0));
    expect(field).toHaveProperty('value', '下一条草稿');
    expect(field).toHaveProperty('disabled', false);
    expect(screen.queryByRole('alert')).toBeNull();
    expect(screen.getByRole('button', { name: 'Send turn' })).toHaveProperty('disabled', false);
  });

  it('keeps a second identical message pending when the previous POST finishes', async () => {
    const { client, field, submit, post, confirmed } = await confirmByPolling();
    const next = pendingTurn();
    submit.mockReturnValueOnce(next.promise);
    await userEvent.type(field, '继续');
    await userEvent.click(screen.getByRole('button', { name: 'Send turn' }));
    expect(submit).toHaveBeenCalledTimes(2);
    expect(submit.mock.calls[1]![1]).toEqual(submit.mock.calls[0]![1]);
    const nextKey = submit.mock.calls[1]![2];
    expect(nextKey).not.toBe(confirmed.requestId);
    await act(async () => post.resolve(confirmed));
    await waitFor(() => expect(client.isMutating()).toBe(1));
    expect(field).toHaveProperty('disabled', true);
    expect(field).toHaveProperty('value', '继续');
    await act(async () => next.resolve({ ...TURN, seq: 2, requestId: nextKey }));
    await waitFor(() => expect(field).toHaveProperty('disabled', false));
    expect(field).toHaveProperty('value', '');
  });

  it('uses a fresh key for an explicit resend of the same unconfirmed text', async () => {
    const { submit } = await prepareMessage();
    submit.mockRejectedValueOnce(new PlatformApiError(504, 'Timeout'));
    await userEvent.click(screen.getByRole('button', { name: 'Send turn' }));
    await userEvent.click(await screen.findByRole('button', { name: 'Send as new message' }));
    expect(submit).toHaveBeenCalledTimes(2);
    expect(submit.mock.calls[1]![1]).toEqual(submit.mock.calls[0]![1]);
    expect(submit.mock.calls[1]![2]).not.toBe(submit.mock.calls[0]![2]);
  });

  it('refuses to send once the conversation is closed', async () => {
    vi.spyOn(platformClient, 'getConversation').mockResolvedValue({ ...CONVERSATION, status: 'CLOSED' });
    const submit = vi.spyOn(platformClient, 'submitConversationTurn').mockResolvedValue({} as never);
    vi.spyOn(platformClient, 'listConversationTurns').mockResolvedValue({ items: [] } as never);

    renderPage(<ConversationDetailPage />, `/conversations/${CONVERSATION.id}`);
    await screen.findByText('Send the first message');

    const send = screen.getByRole('button', { name: 'Send turn' }) as HTMLButtonElement;
    expect(send.disabled).toBe(true);
    expect(submit).not.toHaveBeenCalled();
  });
});
