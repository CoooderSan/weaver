import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { deploymentInvocationExample, deploymentRunPollExample } from '../src/components/DeploymentApiUsage';

const deploymentId = '00000000-0000-4000-8000-000000000001';

describe('copyable POSIX invocation examples (curl stub, no network)', () => {
  it('preserves exact large numbers, decimal bytes, null and hostile business strings for both wrappers', () => {
    const directory = mkdtempSync(join(tmpdir(), 'weaver-invocation-snippet-'));
    try {
      for (const input of ['{"id":9007199254740993,"quantity":2.1000000000000000001,"text":"$(exit 1); \\n danger"}', 'null', 'false']) {
        writeFileSync(join(directory, 'input.json'), input);
        for (const key of [null, 'stock-report-test']) {
          const example = deploymentInvocationExample(deploymentId, key);
          const observed = execFileSync('sh', ['-c', `curl() { cat request.json; }\n${example}`], { cwd: directory, encoding: 'utf8', env: { ...process.env, WEAVER_API_BASE_URL: 'https://example.invalid', WEAVER_USER_TOKEN: 'synthetic-placeholder', WEAVER_IDEMPOTENCY_KEY: 'stable-operation' } });
          const expected = key === null ? `{"deploymentId":"${deploymentId}","input":${input}}\n` : `{"input":${input}}\n`;
          expect(observed).toBe(expected);
          expect(readFileSync(join(directory, 'request.json'), 'utf8')).toBe(expected);
        }
      }
    } finally { rmSync(directory, { recursive: true, force: true }); }
  });

  it('rejects shell-bearing identifiers and emits polling only through the existing GET endpoint', () => {
    expect(() => deploymentInvocationExample("id';exit 1", null)).toThrow();
    expect(() => deploymentInvocationExample(deploymentId, 'bad;exit-1')).toThrow();
    expect(deploymentRunPollExample).toContain('/api/v1/runs/${WEAVER_RUN_ID:');
    expect(deploymentRunPollExample).not.toContain('/result');
    expect(deploymentRunPollExample).not.toContain('POST');
  });

  it('does not call curl when input.json is missing', () => {
    const directory = mkdtempSync(join(tmpdir(), 'weaver-invocation-snippet-'));
    try {
      expect(() => execFileSync('sh', ['-c', `curl() { printf unexpected-curl; }\n${deploymentInvocationExample(deploymentId, null)}`], { cwd: directory, stdio: 'pipe' })).toThrow();
    } finally { rmSync(directory, { recursive: true, force: true }); }
  });
});
