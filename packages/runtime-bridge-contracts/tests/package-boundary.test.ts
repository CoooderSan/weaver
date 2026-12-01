import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';

import { describe, expect, it } from 'vitest';

describe('runtime bridge package boundary', () => {
  it('has no provider runtime dependency', async () => {
    const packageRoot = resolve(import.meta.dirname, '..');
    const packageJson = JSON.parse(await readFile(resolve(packageRoot, 'package.json'), 'utf8')) as {
      dependencies?: Record<string, string>;
      devDependencies?: Record<string, string>;
      files?: string[];
      private?: boolean;
    };
    expect(packageJson.dependencies).toEqual({
      // Workspace protocol: pnpm rewrites it to the package version on publish.
      '@ecochain/weaver-runtime-adapter-contracts': 'workspace:*',
      zod: '4.4.3',
    });
    expect(packageJson.files).toEqual(['lib']);
    expect(packageJson.private).toBe(false);
    expect(Object.keys(packageJson.devDependencies ?? {})).toEqual(['vitest']);

    const source = await readFile(resolve(packageRoot, 'src/index.ts'), 'utf8');
    expect(source).not.toMatch(/@earendil-works\//u);
  });
});
