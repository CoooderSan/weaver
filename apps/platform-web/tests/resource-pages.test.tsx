// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { platformClient } from '../src/api/client';
import { AgentsPage, RuntimesPage, parseObject } from '../src/pages/ResourcePages';

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

describe('resource collection pages', () => {
  it('renders the Agent collection and creates a new Agent from the dialog', async () => {
    const listAgents = vi.spyOn(platformClient, 'listAgents')
      .mockResolvedValueOnce({ items: [] })
      .mockResolvedValue({
        items: [{
          id: '4c34b0ae-820d-4d9e-8a72-e6de87aa57c2',
          name: 'Support Agent',
          owner: 'platform-team',
          createdAt: '2026-09-04T03:00:00Z',
        }],
      });
    const createAgent = vi.spyOn(platformClient, 'createAgent').mockResolvedValue({
      id: '4c34b0ae-820d-4d9e-8a72-e6de87aa57c2',
      name: 'Support Agent',
      owner: 'platform-team',
      createdAt: '2026-09-04T03:00:00Z',
    });
    vi.spyOn(platformClient, 'listAgentVersions').mockResolvedValue({ items: [] });
    renderPage(<AgentsPage />);

    await screen.findByText('Create the Agent catalog');
    await userEvent.click(screen.getAllByRole('button', { name: /register agent/i })[0]!);
    await userEvent.type(screen.getByLabelText('Name'), 'Support Agent');
    await userEvent.type(screen.getByLabelText('Owner'), 'platform-team');
    await userEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Register agent' }));

    await waitFor(() => expect(createAgent).toHaveBeenCalledWith({ name: 'Support Agent', owner: 'platform-team' }));
    expect(await screen.findByText('Support Agent')).toBeTruthy();
    expect(listAgents).toHaveBeenCalledTimes(2);
  });

  it('shows an actionable validation error before registering an invalid Runtime', async () => {
    vi.spyOn(platformClient, 'listRuntimes').mockResolvedValue({ items: [] });
    const registerRuntime = vi.spyOn(platformClient, 'registerRuntime');
    renderPage(<RuntimesPage />);

    await screen.findByText('Connect Runtime execution capacity');
    await userEvent.click(screen.getAllByRole('button', { name: /register runtime/i })[0]!);
    await userEvent.type(screen.getByLabelText('Name'), 'Local Runtime');
    await userEvent.clear(screen.getByLabelText('Endpoint'));
    await userEvent.type(screen.getByLabelText('Endpoint'), 'not-a-url');
    await userEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Register runtime' }));

    expect((await screen.findByRole('alert')).textContent).toContain('Endpoint must be a valid absolute URL.');
    expect(registerRuntime).not.toHaveBeenCalled();
  });

  it('rejects invalid JSON and non-object form payloads', () => {
    expect(() => parseObject('{', 'Manifest')).toThrow('Manifest must be valid JSON.');
    expect(() => parseObject('[]', 'Configuration')).toThrow('Configuration must be a JSON object.');
    expect(parseObject('{"mode":"safe"}', 'Configuration')).toEqual({ mode: 'safe' });
  });
});

function renderPage(page: JSX.Element): void {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } });
  render(<QueryClientProvider client={queryClient}><MemoryRouter>{page}</MemoryRouter></QueryClientProvider>);
}
