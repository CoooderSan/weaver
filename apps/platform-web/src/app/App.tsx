import { QueryClientProvider } from '@tanstack/react-query';
import { Navigate, RouterProvider, createBrowserRouter } from 'react-router-dom';
import { AppShell } from '../components/AppShell';
import { AgentsPage, DeploymentsPage, RuntimesPage } from '../pages/ResourcePages';
import { RunDetailPage } from '../pages/RunDetailPage';
import { RunsPage } from '../pages/RunsPage';
import { ConversationDetailPage, ConversationsPage } from '../pages/ConversationsPage';
import { AgentDetailPage, DeploymentDetailPage, RuntimeDetailPage } from '../pages/ResourceDetailPages';
import { createQueryClient } from './query';
import { I18nProvider } from '../i18n';
import { AgentTemplatesPage, AgentTemplateDetailPage, AgentTemplateVersionPage } from '../pages/AgentTemplatePages';
import { InvokerDetailPage, InvokersPage } from '../pages/InvokerPages';

const router = createBrowserRouter([
  {
    path: '/',
    element: <AppShell />,
    children: [
      { index: true, element: <Navigate replace to="/runs" /> },
      { path: 'templates', element: <AgentTemplatesPage /> },
      { path: 'templates/:templateId', element: <AgentTemplateDetailPage /> },
      { path: 'templates/:templateId/versions/:versionId', element: <AgentTemplateVersionPage /> },
      { path: 'agents', element: <AgentsPage /> },
      { path: 'agents/:agentId', element: <AgentDetailPage /> },
      { path: 'deployments', element: <DeploymentsPage /> },
      { path: 'deployments/:deploymentId', element: <DeploymentDetailPage /> },
      { path: 'invokers', element: <InvokersPage /> },
      { path: 'invokers/:invokerId', element: <InvokerDetailPage /> },
      { path: 'runtimes', element: <RuntimesPage /> },
      { path: 'runtimes/:runtimeId', element: <RuntimeDetailPage /> },
      { path: 'conversations', element: <ConversationsPage /> },
      { path: 'conversations/:conversationId', element: <ConversationDetailPage /> },
      { path: 'runs', element: <RunsPage /> },
      { path: 'runs/:runId', element: <RunDetailPage /> },
      { path: '*', element: <Navigate replace to="/runs" /> },
    ],
  },
]);

const queryClient = createQueryClient();

export function App(): JSX.Element {
  return <I18nProvider><QueryClientProvider client={queryClient}><RouterProvider router={router} /></QueryClientProvider></I18nProvider>;
}
