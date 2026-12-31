#!/usr/bin/env node
import { link, mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { MAX_BUNDLE_BYTES, packCodeArtifact, ReleaseError } from '../lib/index.js';

async function pack([project, entrypoint, compositionId, output, ...assets]) {
  if (!project || !entrypoint || !compositionId || !output) {
    throw new ReleaseError('usage: weaver-pack <project> <entrypoint> <compositionId> <outputDir> [asset...]');
  }
  const root = resolve(project);
  const include = ['package.json', ...assets];
  if (!assets.some(p => p === entrypoint || entrypoint.startsWith(p + '/'))) include.push(entrypoint);
  const { bytes, codeArtifact } = await packCodeArtifact({
    sourceRoot: root, rootPackage: root, lockfile: join(root, 'pnpm-lock.yaml'),
    workspacePackages: [{ directory: root, include }], compositionId, entrypoint,
  });
  const name = codeArtifact.digest.slice(7) + '.json';
  const dir = resolve(output);
  await mkdir(dir, { recursive: true });
  const tmp = await mkdtemp(join(dir, '.pack-'));
  try {
    const path = join(dir, name);
    const file = join(tmp, name);
    await writeFile(file, bytes, { flag: 'wx', mode: 0o444 });
    // No overwrites. Identical CI retries may safely reuse the exact output.
    try { await link(file, path); } catch (error) {
      if (error.code !== 'EEXIST') throw error;
      const existing = await readFile(path);
      if (existing.length > MAX_BUNDLE_BYTES || !bytes.equals(existing)) throw new ReleaseError('artifact-output-conflict');
    }
    console.log(JSON.stringify(codeArtifact));
  } finally {
    await rm(tmp, { recursive: true, force: true });
  }
}

try { await pack(process.argv.slice(2)); } catch (error) {
  console.error(error instanceof ReleaseError ? error.code : 'artifact-pack-failed');
  process.exitCode = 1;
}
