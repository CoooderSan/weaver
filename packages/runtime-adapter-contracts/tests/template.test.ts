import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import Ajv2020Module from 'ajv/dist/2020.js';
import addFormatsModule from 'ajv-formats';
import { describe, expect, it } from 'vitest';
import { CreateAgentTemplateRequestSchema, SaveAgentTemplateDraftRequestSchema, AgentTemplateProblemSchema } from '../src/index.js';

const draft = { compositionId: 'fixture/v1', runtimeReleaseDigest: `sha256:${'a'.repeat(64)}`,
  definition: { prompt: 'Analyze 中文\u0000data', tools: ['read_value'], inputSchema: { type: 'object', properties: {}, required: [], additionalProperties: false }, outputSchema: { type: 'string' } } };

describe('template contracts', () => {
  it('aligns strict create and revisioned-save structural validation', async () => {
    const schema = JSON.parse(await readFile(resolve(import.meta.dirname, '../../../contracts/platform/schemas/platform-api.schema.json'), 'utf8')) as { $id: string };
    const ajv = new Ajv2020Module.default({ allErrors: true, strict: true });
    addFormatsModule.default(ajv); ajv.addSchema(schema);
    for (const [name, zod, extra] of [
      ['CreateAgentTemplateRequest', CreateAgentTemplateRequestSchema, {}],
      ['SaveAgentTemplateDraftRequest', SaveAgentTemplateDraftRequestSchema, { expectedRevision: 1 }],
    ] as const) {
      const validate = ajv.getSchema(`${schema.$id}#/$defs/${name}`);
      const valid = { name: '报告', description: 'English\n中文', draft, ...extra };
      expect(validate?.(valid)).toBe(true);
      expect(zod.safeParse(valid).success).toBe(true);
      for (const value of [{ ...valid, endpoint: 'http://untrusted' }, { ...valid, description: 'bad\u0000text' },
        { ...valid, draft: { ...draft, runtimeReleaseDigest: 'bad' } }, { ...valid, name: 'bad\n' }]) {
        expect(validate?.(value)).toBe(false);
        expect(zod.safeParse(value).success).toBe(false);
      }
    }
    expect(SaveAgentTemplateDraftRequestSchema.safeParse({ name: 'a', description: '', draft, expectedRevision: 0 }).success).toBe(false);
  });
  it('keeps diagnostics fixed and excludes Host response bodies', () => {
    const problem = { type: 'about:blank', title: 'Template failed', status: 409, code: 'template-revision-conflict' };
    expect(AgentTemplateProblemSchema.safeParse(problem).success).toBe(true);
    expect(AgentTemplateProblemSchema.safeParse({ ...problem, rawBody: 'secret' }).success).toBe(false);
  });
});
