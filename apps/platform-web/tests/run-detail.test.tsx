import { describe, expect, it } from 'vitest';
import { StudioLinkSchema } from '@ecochain/weaver-runtime-adapter-contracts';
import { routePaths } from '../src/app/routes';
import { keyCallOutcomeMessage } from '../src/components/KeyCallStatus';
import { extractCallChainView, keyCallOutcome, resolveStudioRoot } from '../src/pages/RunDetailPage';
import type { RunEvent } from '../src/api/contracts';

describe('Run detail page contract', () => {
  it('keeps all MVP information architecture destinations reachable', () => {
    expect(routePaths).toEqual([
      '/templates',
      '/templates/:templateId',
      '/templates/:templateId/versions/:versionId',
      '/agents',
      '/deployments',
      '/invokers',
      '/invokers/:invokerId',
      '/runtimes',
      '/runs',
      '/runs/:runId',
    ]);
  });

  it('opens only the API-authorized Studio root for the pinned Runtime contract', () => {
    const link = resolveStudioRoot({
      available: true,
      directNavigation: false,
      sessionId: 'session-42',
      url: 'https://studio.example.test/',
    });

    expect(link).toEqual({ url: 'https://studio.example.test/' });
    expect(link.url).not.toContain('session-42');
    expect(resolveStudioRoot({
      available: true,
      directNavigation: false,
      sessionId: 'another-session',
      url: 'https://studio.example.test/',
    }, 'session-42')).toEqual({ reason: 'Studio metadata does not match this Session.' });
  });

  it('does not claim direct Session navigation or accept executable URL schemes', () => {
    expect(StudioLinkSchema.safeParse({
      available: true,
      directNavigation: true,
      sessionId: 'session-42',
      url: 'https://studio.example.test/sessions/session-42',
    }).success).toBe(false);
    expect(resolveStudioRoot({
      available: true,
      directNavigation: false,
      sessionId: 'session-42',
      url: 'javascript:alert(1)',
    })).toEqual({ reason: 'The authorized Studio URL must use HTTP or HTTPS.' });
  });

  it('surfaces the Platform-provided unavailable reason', () => {
    expect(resolveStudioRoot({ available: false, reason: 'Studio disabled by environment policy.' }))
      .toEqual({ reason: 'Studio disabled by environment policy.' });
  });

  it('reads caller, scope, grant gaps and tool actions from a non-key Run', () => {
    const sessionId = 'pi-durable-10000000-0000-4000-8000-000000000091';
    const events: RunEvent[] = [
      {
        runId: '10000000-0000-4000-8000-000000000091',
        sessionId,
        cursor: 0,
        type: 'run.started',
        occurredAt: '2026-09-05T00:00:00Z',
        payload: {
          caller: {
            schemaVersion: 'weaver.run-caller.v1',
            actorSubject: 'local-developer',
            invokerSubject: 'billing-bot',
            entry: 'by-id',
            secret: 'must-not-surface',
          },
          authorizationScope: {
            schemaVersion: 'weaver.tool-authorization-scope.v1',
            mcpServers: [{
              id: 'fake',
              toolAllowlist: ['allowed_tool', 'shadow_tool'],
              effectiveToolAllowlist: ['allowed_tool'],
            }],
          },
        },
      },
      {
        runId: '10000000-0000-4000-8000-000000000091',
        sessionId,
        cursor: 1,
        type: 'tool.call.completed',
        occurredAt: '2026-09-05T00:00:01Z',
        payload: { toolName: 'allowed_tool', decision: 'allow', matched: { reason: 'allowlist-hit' } },
      },
      {
        runId: '10000000-0000-4000-8000-000000000091',
        sessionId,
        cursor: 2,
        type: 'invocation.authorization.denied',
        occurredAt: '2026-09-05T00:00:02Z',
        payload: { decision: 'deny', matched: { reason: 'not-bound' } },
      },
      {
        runId: '10000000-0000-4000-8000-000000000091',
        sessionId,
        cursor: 3,
        type: 'tool.authorization.denied',
        occurredAt: '2026-09-05T00:00:03Z',
        payload: { toolName: 'allowed_tool', decision: 'deny', matched: { reason: 'not-in-allowlist' } },
      },
    ];
    const view = extractCallChainView(events);
    expect(view.caller?.invokerSubject).toBe('billing-bot');
    expect(view.caller?.actorSubject).toBe('local-developer');
    expect(view.caller).not.toHaveProperty('secret');
    expect(view.caller).not.toHaveProperty('invokerId');
    expect(view.authorizationScope?.schemaVersion).toBe('weaver.tool-authorization-scope.v1');
    expect(view.grantGaps).toEqual([{ serverId: 'fake', missingFromEffective: ['shadow_tool'] }]);
    expect(view.actions.map((action) => action.type)).toEqual([
      'tool.call.completed',
      'invocation.authorization.denied',
      'tool.authorization.denied',
    ]);
    expect(view.denials.map((denial) => denial.reason)).toEqual(['not-bound', 'not-in-allowlist']);
  });

  it('drops MCP tool scope from a key-initiated Run', () => {
    const view = extractCallChainView([{
      runId: '10000000-0000-4000-8000-000000000094',
      sessionId: 'pi-durable-10000000-0000-4000-8000-000000000094',
      cursor: 0,
      type: 'run.started',
      occurredAt: '2026-09-05T00:00:00Z',
      payload: {
        caller: {
          schemaVersion: 'weaver.run-caller.v1',
          actorSubject: 'local-developer',
          invokerSubject: 'billing-bot',
          invokerId: '00000000-0000-4000-8000-0000000000bb',
          entry: 'by-id',
        },
        authorizationScope: {
          schemaVersion: 'weaver.tool-authorization-scope.v1',
          mcpServers: [{
            id: 'fake',
            toolAllowlist: ['allowed_tool', 'shadow_tool'],
            effectiveToolAllowlist: ['allowed_tool'],
          }],
        },
      },
    }]);
    expect(view.caller?.invokerId).toBe('00000000-0000-4000-8000-0000000000bb');
    expect(view.authorizationScope).toBeNull();
    expect(view.grantGaps).toEqual([]);
  });

  it('reads a rejected external invocation from the same Run events', () => {
    const runId = '10000000-0000-4000-8000-000000000092';
    const sessionId = `weaver-denied-${runId}`;
    const target = '10000000-0000-4000-8000-0000000000aa';
    const bound = '10000000-0000-4000-8000-0000000000bb';
    const events: RunEvent[] = [
      {
        runId,
        sessionId,
        cursor: 0,
        type: 'run.started',
        occurredAt: '2026-09-05T00:00:00Z',
        payload: {
          caller: {
            schemaVersion: 'weaver.run-caller.v1',
            actorSubject: 'local-developer',
            invokerSubject: 'billing-bot',
            invokerId: '00000000-0000-4000-8000-0000000000cc',
            entry: 'by-id',
          },
          authorizationScope: {
            schemaVersion: 'weaver.invocation-authorization-scope.v1',
            targetDeploymentId: target,
            reason: 'not-bound',
            boundDeploymentIds: [bound],
          },
        },
      },
      {
        runId,
        sessionId,
        cursor: 1,
        type: 'invocation.authorization.denied',
        occurredAt: '2026-09-05T00:00:00Z',
        payload: {
          schemaVersion: 'weaver.invocation-authorization.v1',
          decision: 'deny',
          matched: { reason: 'not-bound', targetDeploymentId: target, entry: 'by-id' },
        },
      },
    ];
    const view = extractCallChainView(events);
    expect(view.caller?.invokerSubject).toBe('billing-bot');
    expect(view.authorizationScope?.schemaVersion).toBe('weaver.invocation-authorization-scope.v1');
    expect(view.authorizationScope).not.toHaveProperty('mcpServers');
    expect(view.grantGaps).toEqual([{ serverId: target, missingFromEffective: [target] }]);
    expect(view.actions).toEqual([
      {
        cursor: 1,
        sessionId,
        type: 'invocation.authorization.denied',
        toolName: null,
        decision: 'deny',
        reason: 'not-bound',
      },
    ]);
    expect(view.denials.map((denial) => denial.reason)).toEqual(['not-bound']);
  });

  it('fills authorization scope from caller.authorization when the top-level field is absent', () => {
    const target = '10000000-0000-4000-8000-0000000000aa';
    const view = extractCallChainView([{
      runId: '10000000-0000-4000-8000-000000000093',
      sessionId: 'pi-durable-10000000-0000-4000-8000-000000000093',
      cursor: 0,
      type: 'run.started',
      occurredAt: '2026-09-05T00:00:00Z',
      payload: {
        caller: {
          schemaVersion: 'weaver.run-caller.v1',
          actorSubject: 'local-developer',
          invokerSubject: 'local-dev',
          entry: 'by-key',
          authorization: {
            schemaVersion: 'weaver.invocation-authorization-scope.v1',
            decision: 'allow',
            reason: 'bound',
            targetDeploymentId: target,
            boundDeploymentIds: [target],
          },
        },
      },
    }]);
    expect(view.caller?.invokerSubject).toBe('local-dev');
    expect(view.authorizationScope?.reason).toBe('bound');
    expect(view.grantGaps).toEqual([]);
  });

  it('maps a key-initiated run to succeeded, failed, denied, or pending', () => {
    const denied = extractCallChainView([{
      runId: '10000000-0000-4000-8000-000000000094',
      sessionId: 'weaver-denied-10000000-0000-4000-8000-000000000094',
      cursor: 0,
      type: 'run.started',
      occurredAt: '2026-09-05T00:00:00Z',
      payload: {
        caller: {
          invokerId: '00000000-0000-4000-8000-0000000000bb',
          invokerSubject: 'billing-bot',
          authorization: {
            schemaVersion: 'weaver.invocation-authorization-scope.v1',
            decision: 'deny',
            reason: 'invalid-credential',
            targetDeploymentId: '10000000-0000-4000-8000-0000000000aa',
            boundDeploymentIds: [],
          },
        },
      },
    }]);
    expect(keyCallOutcome(denied, 'failed')).toBe('denied');
    expect(keyCallOutcomeMessage('denied', 'failed')).toBe('No access');

    const allowed = extractCallChainView([{
      runId: '10000000-0000-4000-8000-000000000095',
      sessionId: 'session-95',
      cursor: 0,
      type: 'run.started',
      occurredAt: '2026-09-05T00:00:00Z',
      payload: {
        caller: {
          invokerId: '00000000-0000-4000-8000-0000000000bb',
          invokerSubject: 'billing-bot',
          authorization: {
            schemaVersion: 'weaver.invocation-authorization-scope.v1',
            decision: 'allow',
            reason: 'bound',
            targetDeploymentId: '10000000-0000-4000-8000-0000000000aa',
            boundDeploymentIds: ['10000000-0000-4000-8000-0000000000aa'],
          },
        },
      },
    }, {
      runId: '10000000-0000-4000-8000-000000000095',
      sessionId: 'session-95',
      cursor: 1,
      type: 'tool.authorization.denied',
      occurredAt: '2026-09-05T00:00:01Z',
      payload: { toolName: 'allowed_tool', decision: 'deny', matched: { reason: 'not-in-allowlist' } },
    }]);
    expect(keyCallOutcome(allowed, 'succeeded')).toBe('succeeded');
    expect(keyCallOutcome(allowed, 'failed')).toBe('failed');
    expect(keyCallOutcome(allowed, 'cancelled')).toBe('failed');
    expect(keyCallOutcome(allowed, 'running')).toBe('pending');
    expect(keyCallOutcomeMessage('pending', 'running')).toBe('running');
    expect(keyCallOutcomeMessage('succeeded', 'succeeded')).toBe('succeeded');
    expect(keyCallOutcomeMessage('failed', 'failed')).toBe('failed');

    const consoleRun = extractCallChainView([]);
    expect(keyCallOutcome(consoleRun, 'failed')).toBeNull();
  });
});
