import assert from 'node:assert/strict';
import test from 'node:test';
import {
  loadProviderNeutralAgentPlugin,
  MAX_JSON_BYTES,
  resolveProviderNeutralAgentBinding,
} from './provider-neutral-agent-development.mjs';

const digest = `sha256:${'a'.repeat(64)}`;
const otherDigest = `sha256:${'b'.repeat(64)}`;

function environment(overrides = {}) {
  return {
    WEAVER_PI_AGENT_PLUGIN_MODULE: './agents/diagnostic.mjs',
    WEAVER_PI_AGENT_PLUGIN_EXPORT: 'plugin',
    WEAVER_PI_AGENT_RUNTIME_RELEASE_DIGEST: digest,
    WEAVER_PI_AGENT_COMPOSITION_ID: 'agent/diagnostic/v1',
    WEAVER_PI_AGENT_CAPABILITIES_JSON: JSON.stringify([
      { kind: 'tool', id: 'host/signal', digest, operations: ['read'] },
      { kind: 'tool', id: 'host/result', digest, operations: ['finalize'] },
    ]),
    ...overrides,
  };
}

function plugin(overrides = {}) {
  const document = {
    kind: 'agent-data',
    runtimeReleaseDigest: digest,
    compositionId: 'agent/diagnostic/v1',
    tools: ['read_signal', 'agent_result'],
    ...overrides.document,
  };
  return {
    publication: { document },
    capabilities: [
      { name: 'read_signal', capabilityId: 'host/signal' },
      { name: 'agent_result', capabilityId: 'host/result' },
    ],
    ...overrides,
  };
}

test('requires an explicitly injected plugin module path', () => {
  assert.throws(
    () => resolveProviderNeutralAgentBinding({}),
    /WEAVER_PI_AGENT_PLUGIN_MODULE is required/u,
  );
});

test('resolves and freezes bounded capability registrations', () => {
  const binding = resolveProviderNeutralAgentBinding(environment());
  assert.equal(binding.modulePath.endsWith('/agents/diagnostic.mjs'), true);
  assert.equal(binding.exportName, 'plugin');
  assert.equal(binding.runtimeReleaseDigest, digest);
  assert.deepEqual(binding.capabilities[0], {
    kind: 'tool', id: 'host/signal', digest, operations: ['read'],
  });
  assert.ok(Object.isFrozen(binding));
  assert.ok(Object.isFrozen(binding.capabilities));
  assert.throws(() => binding.capabilities.push({}), TypeError);
});

test('rejects unknown, duplicate and oversized capability metadata', () => {
  assert.throws(() => resolveProviderNeutralAgentBinding(environment({
    WEAVER_PI_AGENT_CAPABILITIES_JSON: JSON.stringify([{ kind: 'tool', id: 'host/x', digest, operations: ['read'], extra: true }]),
  })), /unsupported fields/u);
  const duplicate = { kind: 'tool', id: 'host/x', digest, operations: ['read'] };
  assert.throws(() => resolveProviderNeutralAgentBinding(environment({
    WEAVER_PI_AGENT_CAPABILITIES_JSON: JSON.stringify([duplicate, duplicate]),
  })), /duplicated/u);
  assert.throws(() => resolveProviderNeutralAgentBinding(environment({
    WEAVER_PI_AGENT_CAPABILITIES_JSON: JSON.stringify('x'.repeat(MAX_JSON_BYTES)),
  })), /bounded input limit/u);
});

test('loads a published plugin only when runtime, composition and host capabilities match', async () => {
  const binding = resolveProviderNeutralAgentBinding(environment());
  const loaded = await loadProviderNeutralAgentPlugin(binding, async (specifier) => {
    assert.match(specifier, /^file:\/\//u);
    return { plugin: plugin() };
  });
  assert.deepEqual(loaded.plugin.publication.document.tools, ['read_signal', 'agent_result']);
  assert.equal(loaded.binding, binding);
});

test('rejects runtime or composition mismatches and unadmitted declarations', async () => {
  const binding = resolveProviderNeutralAgentBinding(environment());
  await assert.rejects(
    () => loadProviderNeutralAgentPlugin(binding, async () => ({ plugin: plugin({ document: { runtimeReleaseDigest: otherDigest } }) })),
    /runtime release digest does not match/u,
  );
  await assert.rejects(
    () => loadProviderNeutralAgentPlugin(binding, async () => ({ plugin: plugin({ document: { compositionId: 'agent/other/v1' } }) })),
    /composition id does not match/u,
  );
  await assert.rejects(
    () => loadProviderNeutralAgentPlugin(binding, async () => ({ plugin: plugin({ capabilities: [{ name: 'read_signal', capabilityId: 'host/unknown' }, { name: 'agent_result', capabilityId: 'host/result' }] }) })),
    /not admitted/u,
  );
});

test('rejects plugin declarations that do not exactly match its published tools', async () => {
  const binding = resolveProviderNeutralAgentBinding(environment());
  await assert.rejects(
    () => loadProviderNeutralAgentPlugin(binding, async () => ({ plugin: plugin({ capabilities: [{ name: 'read_signal', capabilityId: 'host/signal' }] }) })),
    /missing from plugin capabilities/u,
  );
  await assert.rejects(
    () => loadProviderNeutralAgentPlugin(binding, async () => ({ plugin: plugin({ capabilities: [{ name: 'read_signal', capabilityId: 'host/signal' }, { name: 'agent_result', capabilityId: 'host/result' }, { name: 'extra', capabilityId: 'host/signal' }] }) })),
    /outside its published tool list/u,
  );
});
