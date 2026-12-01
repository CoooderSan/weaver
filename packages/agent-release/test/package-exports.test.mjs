import assert from 'node:assert/strict';
import { access } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { prepareInstalledClosure } from '@ecochain/weaver-agent-release';
import { prepareInstalledClosure as internalPrepareInstalledClosure } from '../lib/closure.js';

test('package root exposes installed closure preparation', () => {
  assert.equal(prepareInstalledClosure, internalPrepareInstalledClosure);
});

test('package export exposes the operator-owned bootstrap subpath', async () => {
  const bootstrap = import.meta.resolve('@ecochain/weaver-agent-release/bootstrap/host.mjs');
  assert.match(bootstrap, /\/bootstrap\/host\.mjs$/);
  await access(fileURLToPath(bootstrap));
});
