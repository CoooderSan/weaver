import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { parse as parseYaml } from 'yaml';

type Definition = {
  $comment?: string;
  required?: string[];
  properties?: Record<string, unknown>;
  enum?: string[];
};

async function schema(name: 'runtime-adapter' | 'platform-api') {
  return JSON.parse(await readFile(resolve(
    import.meta.dirname, `../../../contracts/platform/schemas/${name}.schema.json`,
  ), 'utf8')) as { $defs: Record<string, Definition> };
}

describe('Pi migration contract annotations', () => {
  it('classifies session correlation without changing the v1 callback shape', async () => {
    const source = await schema('runtime-adapter');
    for (const name of ['RunAccepted', 'RunStatusReport', 'RunEvent', 'RunResult']) {
      const definition = source.$defs[name];
      expect(definition?.$comment, name).toMatch(/correlation/i);
      expect(definition?.required, name).toContain('sessionId');
      expect(definition?.properties, name).not.toHaveProperty('workerExecutionId');
    }
  });

  it('documents Studio as optional compatibility UI rather than execution capability', async () => {
    const runtime = await schema('runtime-adapter');
    const platform = await schema('platform-api');
    expect(runtime.$defs.StudioMetadata?.$comment).toMatch(/not a Runtime execution contract/);
    expect(platform.$defs.StudioLink?.$comment).toMatch(/not part of the Run execution contract/);

    const openapi = parseYaml(await readFile(resolve(
      import.meta.dirname, '../../../contracts/platform/openapi.yaml',
    ), 'utf8')) as { paths: Record<string, { get?: { description?: string } }> };
    expect(openapi.paths['/api/v1/runs/{runId}/studio-link']?.get?.description)
      .toMatch(/Pi Runtime may report it unavailable/);
  });
});
