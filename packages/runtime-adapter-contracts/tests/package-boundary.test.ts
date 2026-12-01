import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';

import { describe, expect, it } from 'vitest';

describe('runtime adapter package boundary', () => {
  it('publishes only the compiled lib surface', async () => {
    const packageRoot = resolve(import.meta.dirname, '..');
    const packageJson = JSON.parse(await readFile(resolve(packageRoot, 'package.json'), 'utf8')) as {
      files?: string[];
      private?: boolean;
      exports?: Record<string, unknown>;
      dependencies?: Record<string, string>;
    };

    expect(packageJson.private).toBe(false);
    expect(packageJson.files).toEqual(['lib']);
    expect(packageJson.exports).toEqual({
      '.': {
        types: './lib/index.d.ts',
        default: './lib/index.js',
      },
    });
    expect(packageJson.dependencies).toEqual({ zod: '4.4.3' });
  });
});
