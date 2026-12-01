import { describe, expect, it } from 'vitest';
import platformSchema from '../../../contracts/platform/schemas/platform-api.schema.json';
import runtimeSchema from '../../../contracts/platform/schemas/runtime-adapter.schema.json';

describe('wire type source alignment', () => {
  it('pins the platform definitions consumed by the thin Web client', () => {
    expect(platformSchema.$id).toBe('https://weaver.ecochain.dev/contracts/platform/v1/platform-api.schema.json');
    expect(Object.keys(platformSchema.$defs)).toEqual(expect.arrayContaining([
      'AgentDefinition',
      'AgentVersion',
      'Deployment',
      'Run',
      'StudioLink',
    ]));
    expect(platformSchema.$defs.Run.required).toEqual([
      'id',
      'deploymentRevisionId',
      'agentVersionId',
      'runtimeId',
      'status',
      'input',
      'createdAt',
      'updatedAt',
    ]);
  });

  it('pins the no-direct-navigation Studio contract used by the Run detail UI', () => {
    const studioVariants = runtimeSchema.$defs.StudioMetadata.oneOf;
    expect(studioVariants).toHaveLength(3);
    expect(studioVariants.map((variant) => variant.properties.sessionDeepLink.const))
      .toEqual(['none', 'none', 'weaver-v1']);
    expect(studioVariants[1]?.required).toEqual(['enabled', 'baseUrl', 'sessionDeepLink']);
    expect(platformSchema.$defs.StudioLink.oneOf[0]?.properties).toHaveProperty('directNavigation');
    expect(platformSchema.$defs.StudioLink.oneOf[1]?.properties.directNavigation.const).toBe(false);
  });
});
