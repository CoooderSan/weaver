// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { platformClient } from '../src/api/client';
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

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

function renderPage(element: JSX.Element, path = '/conversations'): void {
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
}

describe('conversation pages', () => {
  it('starts a conversation from a deployment', async () => {
    vi.spyOn(platformClient, 'listDeployments').mockResolvedValue({
      items: [{ id: CONVERSATION.deploymentId, name: 'Support deployment', activeRevisionId: null, createdAt: '2026-10-22T00:00:00Z' }],
    } as never);
    const create = vi.spyOn(platformClient, 'createConversation').mockResolvedValue(CONVERSATION);

    renderPage(<ConversationsPage />);
    await screen.findByText('Support deployment');
    await userEvent.selectOptions(screen.getByLabelText('Deployment'), CONVERSATION.deploymentId);
    await userEvent.click(screen.getByRole('button', { name: 'Start conversation' }));

    expect(create).toHaveBeenCalledWith({ deploymentId: CONVERSATION.deploymentId }, expect.any(String));
  });

  it('lists turns and submits the next one', async () => {
    vi.spyOn(platformClient, 'getConversation').mockResolvedValue(CONVERSATION);
    const turns = vi.spyOn(platformClient, 'listConversationTurns').mockResolvedValue({
      items: [{
        id: '66666666-6666-4666-8666-666666666666',
        conversationId: CONVERSATION.id,
        seq: 1,
        runId: '77777777-7777-4777-8777-777777777777',
        requestId: 'r1',
        state: 'DONE',
        createdAt: '2026-10-22T00:00:00Z',
      }],
    } as never);
    const submit = vi.spyOn(platformClient, 'submitConversationTurn').mockResolvedValue({} as never);

    renderPage(<ConversationDetailPage />, `/conversations/${CONVERSATION.id}`);
    await screen.findByRole('link', { name: /Turn 1/ });
    expect(turns).toHaveBeenCalledWith(CONVERSATION.id);

    await userEvent.type(screen.getByLabelText('Next message'), 'hello again');
    await userEvent.click(screen.getByRole('button', { name: 'Send turn' }));

    expect(submit).toHaveBeenCalledWith(CONVERSATION.id, { input: { message: 'hello again' } }, expect.any(String));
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
