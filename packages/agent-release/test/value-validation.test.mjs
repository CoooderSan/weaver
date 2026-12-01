import assert from 'node:assert/strict';
import test from 'node:test';
import { agentDocumentDigest, canonicalAgentDocument, canonicalData, createAgentValueValidation, sha256 } from '../lib/index.js';

const objectSchema = (properties, required = Object.keys(properties)) => ({
  type: 'object', properties, required, additionalProperties: false,
});
const approval = {
  runtimeReleaseDigest: sha256('fixture-only-code'), compositionId: 'fixture/v1', tools: [], requiredTools: [],
};
const document = (schema) => ({
  schemaVersion: 1, kind: 'agent-data', runtimeReleaseDigest: approval.runtimeReleaseDigest,
  compositionId: approval.compositionId, prompt: 'Explain approved facts', tools: [], inputSchema: schema, outputSchema: schema,
});
const validation = (schema) => {
  const doc = document(schema);
  return createAgentValueValidation(canonicalAgentDocument(doc), agentDocumentDigest(doc), approval);
};

test('approved schema enforces nested required fields, types, arrays and scalar enums without coercion', () => {
  const check = validation(objectSchema({ language: { type: 'string', enum: ['en', 'zh-CN'] },
    lines: { type: 'array', items: objectSchema({ id: { type: 'string' }, quantity: { type: 'integer' },
      valid: { type: 'boolean' }, missing: { type: 'null' } }) }, optional: { type: 'string' } }, ['language', 'lines']));
  const good = { language: 'zh-CN', lines: [{ id: '9223372036854775807', quantity: 1, valid: true, missing: null }] };
  assert.deepEqual(check.input(good), good);
  assert.deepEqual(check.output(good), good);
  for (const bad of [null, [], {}, { ...good, language: 'fr' }, { ...good, extra: true },
    { ...good, lines: {} }, { ...good, lines: [{ ...good.lines[0], quantity: '1' }] },
    { ...good, lines: [{ ...good.lines[0], valid: 1 }] }, { ...good, lines: [{ ...good.lines[0], extra: true }] },
    { ...good, optional: null }, { ...good, lines: [{ id: '1' }] }]) {
    assert.throws(() => check.input(bad), { message: 'agent-input-schema-mismatch' });
    assert.throws(() => check.output(bad), { message: 'agent-output-schema-mismatch' });
  }
});

test('schemas and returned values do not retain caller-owned mutable references', () => {
  const schema = objectSchema({ text: { type: 'string' } });
  const check = validation(schema);
  schema.properties.text.type = 'boolean';
  const value = { text: 'original' };
  const detached = check.input(value);
  detached.text = 'returned copy';
  assert.equal(value.text, 'original');
  assert.deepEqual(check.input(value), value);
  assert.throws(() => check.input({ text: true }));
});

test('input/output schema versions retain distinct behavior with one unchanged code release', () => {
  const first = validation(objectSchema({ text: { type: 'string' } }));
  const second = validation(objectSchema({ count: { type: 'integer' } }));
  assert.deepEqual(first.input({ text: 'v1' }), { text: 'v1' });
  assert.deepEqual(second.input({ count: 2 }), { count: 2 });
  assert.throws(() => first.input({ count: 2 }));
  assert.throws(() => second.input({ text: 'v1' }));
});

test('only exact approved documents can create enforcement; invalid declarations fail closed', () => {
  const doc = document({ type: 'string' });
  const text = canonicalAgentDocument(doc);
  assert.throws(() => createAgentValueValidation(text, sha256('wrong'), approval), { message: 'agent-digest-mismatch' });
  assert.throws(() => createAgentValueValidation(text, agentDocumentDigest(doc), { ...approval, tools: ['other'], requiredTools: ['other'] }),
    { message: 'tool-capability-mismatch' });
  assert.throws(() => validation({ type: 'string', pattern: '.*' }), { message: 'unsupported-schema-keyword' });
  assert.throws(() => validation({ $ref: 'https://example.invalid/schema' }));
});

test('enforcement preserves canonical bounds and never runs getters or exposes values in errors', () => {
  const check = validation(objectSchema({ secret: { type: 'integer' } }));
  let getters = 0;
  const accessor = { get secret() { getters++; return 1; } };
  for (const value of [accessor, { secret: -0 }, { secret: Infinity }, { secret: 1.5 }, { secret: 9007199254740992 }]) {
    assert.throws(() => check.input(value));
  }
  assert.equal(getters, 0);
  assert.throws(() => check.input({ secret: 'private-token-marker' }), { message: 'agent-input-schema-mismatch' });
  assert.throws(() => validation({ type: 'string' }).input('a'.repeat(4 * 1024 * 1024 + 1)));
});

test('prototype-looking property names are ordinary own JSON fields, not inherited defaults', () => {
  const schema = objectSchema(JSON.parse('{"__proto__":{"type":"string"},"constructor":{"type":"integer"}}'));
  const check = validation(schema);
  const good = JSON.parse('{"__proto__":"value","constructor":1}');
  assert.deepEqual(check.input(good), good);
  assert.throws(() => check.input({ constructor: 1 }));
  assert.throws(() => check.input({}));
});

test('custom array prototypes cannot execute getters or fabricate values through inherited map', () => {
  let hits = 0;
  const prototype = Object.create(Array.prototype, {
    map: { get() { hits++; return () => ['7']; } },
  });
  const value = Object.setPrototypeOf([], prototype);
  const check = validation({ type: 'array', items: { type: 'integer' } });
  assert.throws(() => canonicalData(value), { message: 'invalid-array' });
  assert.throws(() => check.input(value), { message: 'invalid-array' });
  assert.equal(hits, 0);
  assert.equal(value.length, 0);
  assert.deepEqual(check.input([7]), [7]);
});
