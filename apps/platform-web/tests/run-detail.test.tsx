import { describe, expect, it } from 'vitest';
import { StudioLinkSchema } from '@ecochain/weaver-runtime-adapter-contracts';
import { routePaths } from '../src/app/routes';
import { resolveStudioRoot } from '../src/pages/RunDetailPage';

describe('Run detail page contract', () => {
  it('keeps all MVP information architecture destinations reachable', () => {
    expect(routePaths).toEqual([
      '/templates',
      '/templates/:templateId',
      '/templates/:templateId/versions/:versionId',
      '/agents',
      '/deployments',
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
});
