import assert from 'node:assert/strict';
import test from 'node:test';
import {
  createProviderNeutralEchoAgent,
  publishProviderNeutralAgent,
} from '../lib/index.js';

const runtimeReleaseDigest = `sha256:${'a'.repeat(64)}`;

test('publishes a provider-neutral Agent definition as one immutable data artifact', () => {
  const definition = createProviderNeutralEchoAgent(runtimeReleaseDigest);
  const publication = publishProviderNeutralAgent(definition);

  assert.equal(publication.document.kind, 'agent-data');
  assert.equal(publication.document.compositionId, 'provider-neutral/echo/v1');
  assert.deepEqual(publication.document.tools, ['read_value']);
  assert.ok(publication.documentCanonical.includes('provider-neutral/echo/v1'));
  assert.equal(publication.documentDigest, publication.artifact.digest);
  assert.equal(publication.artifact.uri, `weaver-agent-data:${publication.documentDigest}`);
  assert.deepEqual(publication.definition, {
    prompt: publication.document.prompt,
    tools: publication.document.tools,
    inputSchema: publication.document.inputSchema,
    outputSchema: publication.document.outputSchema,
  });
  assert.throws(() => publication.document.tools.push('unapproved_tool'), TypeError);
  assert.deepEqual(publication.artifact.manifest, {
    schemaVersion: 1,
    kind: 'agent-data',
    runtimeReleaseDigest,
    compositionId: 'provider-neutral/echo/v1',
  });
});

test('rejects provider-specific executable fields instead of creating a second Agent protocol', () => {
  const definition = createProviderNeutralEchoAgent(runtimeReleaseDigest);
  assert.throws(() => publishProviderNeutralAgent({
    ...definition,
    modulePath: './agent.js',
  }), { message: 'invalid-fields' });
});
