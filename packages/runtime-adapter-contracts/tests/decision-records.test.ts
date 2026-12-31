import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
// 根工程采用 NodeNext 解析，使用具名导出避免把模块命名空间当作构造器
import { Ajv2020 } from 'ajv/dist/2020.js';
import { describe, expect, it } from 'vitest';
import { parse } from 'yaml';

const root = resolve(import.meta.dirname, '../../../contracts/platform');
const api = parse(readFileSync(resolve(root, 'openapi.yaml'), 'utf8'));
const schema = JSON.parse(readFileSync(resolve(root, 'schemas/decision-records.schema.json'), 'utf8'));
const ajv = new Ajv2020({ strict: false });
ajv.addSchema(schema, 'record');
const valid = (type: string, value: unknown) => ajv.validate('record#/$defs/' + type, value);
const path = '/api/v1/decision-records';

describe('decision record contract', () => {
  it('keeps the control-plane identity boundary and exposes no execute operation', () => {
    expect(api.security).toEqual([{ userIdentity: [] }]);
    expect(api.paths[path].post.operationId).toBe('createDecisionRecord');
    expect(api.paths[path].get.operationId).toBe('findDecisionRecords');
    expect(api.paths[path + '/{recordId}'].get.operationId).toBe('getDecisionRecord');
    expect(api.paths[path + '/{recordId}/events'].post.operationId).toBe('appendDecisionRecordEvent');
    expect(api.paths[path].get.parameters.map((p: { name: string }) => p.name)).toEqual([
      'calculationId', 'candidateId', 'modelVersion', 'recommended', 'adopted',
    ]);
    expect(api.paths['/api/v1/runs'].post.operationId).toBe('createRun');
    for (const item of Object.keys(api.paths).filter(p => p.startsWith(path))) {
      for (const method of ['get', 'post']) {
        const operation = api.paths[item][method];
        if (!operation) continue;
        expect(operation.security).toBeUndefined();
        for (const status of [401, 403]) expect(operation.responses[status]).toBeDefined();
      }
    }
  });

  it('publishes a separate body-free index with strict pagination and payload-free entries', () => {
    const index = api.paths[path + '/index/entries'].get;
    expect(index.operationId).toBe('listDecisionRecordIndexEntries');
    expect(index.requestBody).toBeUndefined();
    expect(index.parameters.map((p: { name: string }) => p.name)).toEqual(['limit', 'after', 'evidenceKey']);
    const limit = index.parameters[0].schema;
    expect(limit.default).toBe('20');
    for (const size of ['1', '20', '99', '100']) expect(ajv.validate(limit, size)).toBe(true);
    for (const size of [20, '', '0', '01', '+1', '1.5', '101']) expect(ajv.validate(limit, size)).toBe(false);
    expect(index.responses[200].content['application/json'].schema.$ref)
      .toBe('./schemas/decision-records.schema.json#/$defs/DecisionRecordIndexPage');
    const entry = { id: 'index', eventCount: 0, reportCount: 0, adoptionCount: 0,
      actualCount: 0, correctionCount: 0, evidenceCount: 0 };
    const page = { items: [entry], hasMore: false };
    expect(valid('DecisionRecordIndexPage', page)).toBe(true);
    expect(valid('DecisionRecordIndexPage', { items: [], hasMore: false })).toBe(true);
    for (const invalid of [
      { items: [entry] }, { ...page, after: 'index' }, { ...page, hasMore: 'false' },
      { ...page, items: [{ ...entry, input: 'hidden' }] }, { ...page, items: [{ id: 'index' }] },
      { ...page, items: [{ ...entry, eventCount: -1 }] }, { ...page, items: Array(101).fill(entry) },
    ]) expect(valid('DecisionRecordIndexPage', invalid)).toBe(false);
  });

  it('allows independent decisions and rejects caller-selected identity and unknown fields', () => {
    const input = { id: 'D', input: 'frozen inputs' };
    expect(valid('CreateDecisionRecord', input)).toBe(true);
    expect(valid('CreateDecisionRecord', { ...input, businessSystemId: 'other' })).toBe(false);
    expect(valid('CreateDecisionRecord', { ...input, id: '' })).toBe(false);
    expect(valid('CreateDecisionRecord', { ...input, id: 'A\u2028B' })).toBe(false);
    expect(valid('CreateDecisionRecord', { ...input, id: 'A\u2029B' })).toBe(false);
    expect(valid('CreateDecisionRecord', { ...input, id: 'A-B._~' })).toBe(true);
    expect(valid('DecisionRecord', { ...input, events: [], selectionStatus: 'NONE',
      effectiveSelectionId: null, candidatesWithoutOriginal: [] })).toBe(true);
    expect(valid('DecisionRecord', { ...input, events: [], selectionStatus: 'CONFLICT',
      effectiveSelectionId: 'ambiguous', candidatesWithoutOriginal: [] })).toBe(false);
  });

  it('checks every event variant and keeps the candidate reference indivisible', () => {
    const candidate = { calculationId: 'R2', candidateId: 'B', modelVersion: 'v2' };
    const events = [
      { key: 'report', kind: 'report', payload: { calculationId: 'R2', modelVersion: 'v2',
        source: { content: 'complete report' },
        candidates: [{ candidateId: 'B', prediction: 'opaque', recommended: false }] } },
      { key: 'selected', kind: 'adoption', payload: { decision: 'use B', candidate } },
      { key: 'actual', kind: 'actual', payload: { adoptionKey: 'selected', result: 'first' } },
      { key: 'amended', kind: 'correction', payload: { correctsKey: 'actual', result: 'corrected' } },
      { key: 'basis', kind: 'evidence', payload: { referenceKey: 'selected', content: 'basis' } },
    ];
    for (const event of events) {
      expect(valid('RecordEvent', event), event.kind).toBe(true);
      expect(valid('RecordEvent', { ...event, kind: 'other' })).toBe(false);
    }
    expect(valid('RecordEvent', { key: 'ambiguous', kind: 'adoption',
      payload: { decision: 'use B', candidate: { candidateId: 'B' } } })).toBe(false);
  });
});
