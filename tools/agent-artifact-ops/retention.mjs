#!/usr/bin/env node
/** Read-only by default. Quarantine is restricted to a marked, exclusive local mirror. */
import { createHash } from 'node:crypto';
import { lstat, mkdir, readFile, realpath, rename, rmdir } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { URL, pathToFileURL } from 'node:url';
import pg from 'pg';

const sql = name => readFile(new URL('../../apps/platform-api/ops/' + name + '.sql', import.meta.url), 'utf8');
const hash = bytes => 'sha256:' + createHash('sha256').update(bytes).digest('hex');
const sha = /^sha256:[0-9a-f]{64}$/;

function check(value, message) {
  if (!value) throw new Error(message);
}

async function readPins(path) {
  const pins = JSON.parse(await readFile(path, 'utf8'));
  const fields = ['approvals', 'checkpoints', 'rollback', 'external'];
  check(Object.keys(pins).length === fields.length && fields.every(key =>
    Array.isArray(pins[key]) && pins[key].every(id => typeof id === 'string' && sha.test(id))), 'incomplete-pins');
  return new Set(fields.flatMap(key => pins[key]));
}

async function inventory(client, pinsPath) {
  const pins = await readPins(pinsPath);
  const bundles = (await client.query(await sql('code-artifact-retention'))).rows;
  const history = (await client.query(await sql('runtime-image-history'))).rows;
  const rows = bundles.map(b => ({
    kind: 'bundle', digest: b.bundle,
    protected: b.recommendation !== 'REVIEW_EXTERNAL_PINS' || pins.has(b.bundle),
  }));
  for (const image of history) {
    rows.push({ kind: 'image', version: image.version, digest: image.digest,
      protected: image.protected_window !== false || image.protected_target !== false || pins.has(image.digest) });
  }
  // Shared digests cannot be collected if any owner still needs the bytes.
  const retained = new Set(rows.filter(row => row.protected).map(row => row.digest));
  return rows.map(({ kind, version, digest }) => {
    check(typeof digest === 'string' && sha.test(digest), 'invalid-inventory');
    return { kind, version, digest, action: retained.has(digest) ? 'RETAIN' : 'REVIEW' };
  });
}

async function transact(client, command, operation) {
  await client.query(command);
  try {
    const result = await operation();
    await client.query('COMMIT');
    return result;
  } catch (error) {
    await client.query('ROLLBACK');
    throw error;
  }
}

export function plan(client, pinsPath) {
  return transact(client, 'BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY', () => inventory(client, pinsPath));
}

function eligible(rows, digest) {
  return rows.some(row => row.kind === 'bundle' && row.digest === digest && row.action === 'REVIEW');
}

// No registry mutations or remote deletes. Operators share the mirror lock with
// pin writers and review old approvals, checkpoints and rollback windows first.
export async function quarantine(client, path, digest) {
  check(sha.test(digest), 'invalid-digest');
  const root = await realpath(path);
  const pins = join(root, 'pins.json');
  const guard = join(root, '.retention-lock');
  check((await readFile(join(root, '.weaver-local-mirror'), 'utf8')).trim() === 'exclusive-v1', 'unmarked-mirror');
  await mkdir(guard);
  try {
    check(eligible(await plan(client, pins), digest), 'retained-or-unknown');
    const name = digest.slice(7) + '.json';
    const source = join(root, name);
    const target = join(root, name + '.quarantine');
    const stat = await lstat(source);
    check(stat.isFile() && stat.nlink === 1 && stat.size <= 128 * 1024 * 1024, 'invalid-object');
    check(hash(await readFile(source)) === digest, 'unexpected-bytes');
    await lstat(target).then(() => { throw new Error('existing-quarantine'); }, error => {
      if (error.code !== 'ENOENT') throw error;
    });
    return await transact(client, 'BEGIN', async () => {
      // A short, bounded maintenance window. A competing write or release makes
      // this attempt fail rather than suppressing traffic to wait for a lock.
      await client.query("SET LOCAL lock_timeout = '1s'");
      await client.query('SELECT pg_advisory_xact_lock(32, 1)');
      await client.query(`LOCK TABLE agent_publication, agent_artifact_document, deployment,
        deployment_revision, deployment_admission_bundle, deployment_admission_job, conversation,
        platform_run, runtime_execution_recovery, lock_version, lock_state IN SHARE MODE NOWAIT`);
      check(eligible(await inventory(client, pins), digest), 'references-changed');
      const current = await lstat(source);
      check(current.ino === stat.ino && current.ctimeMs === stat.ctimeMs && current.size === stat.size, 'object-changed');
      await rename(source, target);
      return { digest, action: 'QUARANTINED' };
    });
  } finally {
    await rmdir(guard);
  }
}

async function main([command, path, digest, ...rest]) {
  check(rest.length === 0 && path && (command === 'plan' && !digest ||
    command === 'quarantine-local' && digest), 'usage');
  const client = new pg.Client({ connectionTimeoutMillis: 5000, statement_timeout: 10000 });
  await client.connect();
  try {
    const report = command === 'plan' ? await plan(client, path) : await quarantine(client, path, digest);
    console.log(JSON.stringify(report, null, 2));
  } finally {
    await client.end();
  }
}
if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  main(process.argv.slice(2)).catch(() => {
    console.error('Retention stopped. Check arguments, registry inventory, pins and database access. Inspect local quarantine before retrying.');
    process.exitCode = 1;
  });
}
