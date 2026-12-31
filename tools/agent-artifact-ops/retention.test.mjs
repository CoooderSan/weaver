import assert from 'node:assert/strict';
import test from 'node:test';
import { execFileSync } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { URL } from 'node:url';
import pg from 'pg';
import { plan, quarantine } from './retention.mjs';

const docker = (...args) => execFileSync('docker', args, { encoding: 'utf8', timeout: 60000 }).trim();
const sql = file => readFile(new URL('../../apps/platform-api/' + file, import.meta.url), 'utf8');
const digest = n => 'sha256:' + String(n).repeat(64);
const ref = n => 'example.invalid/runtime@' + digest(n);

test('PostgreSQL retention, local quarantine and manual image reissue', { timeout: 90000 }, async t => {
  const password = randomUUID();
  const id = docker('run', '--rm', '-d', '-p', '127.0.0.1::5432', '-e', 'POSTGRES_PASSWORD=' + password,
    '-e', 'POSTGRES_USER=weaver', 'postgres:16-alpine');
  assert.match(id, /^[a-f0-9]{64}$/);
  let connected;
  t.after(async () => {
    try { await connected?.end(); } finally { docker('stop', '--time', '1', id); }
  });
  let endpoint = '';
  for (let i = 0; i < 50 && !endpoint; i++) {
    endpoint = docker('port', id, '5432/tcp');
    if (!endpoint) await sleep(200);
  }
  assert.match(endpoint, /^127\.0\.0\.1:\d+$/);
  const db = new pg.Client({ host: '127.0.0.1', port: Number(endpoint.split(':')[1]),
    database: 'weaver', user: 'weaver', password });
  for (let i = 0; i < 50; i++) {
    try {
      docker('exec', id, 'pg_isready', '-h', '127.0.0.1', '-U', 'weaver');
      break;
    } catch { await sleep(200); }
  }
  await db.connect();
  connected = db;
  await db.query(await sql('src/main/resources/db/migration/V32__lockfile_state.sql'));
  await db.query(`
    CREATE TABLE agent_publication (agent_version_id int, runtime_id int, artifact_digest text);
    CREATE TABLE agent_artifact_document (digest text, document_canonical text);
    CREATE TABLE deployment_revision (id int, agent_version_id int);
    CREATE TABLE deployment (active_revision_id int);
    CREATE TABLE deployment_admission_bundle (agent_version_id int, revision_id int);
    CREATE TABLE deployment_admission_job (revision_id int, status text);
    CREATE TABLE conversation (agent_version_id int, status text);
    CREATE TABLE platform_run (id int, agent_version_id int, status text);
    CREATE TABLE runtime_execution_recovery (run_id int, terminal_signal text);
    INSERT INTO agent_publication VALUES (1,1,'a'), (2,2,'b');
    INSERT INTO conversation VALUES (2,'IDLE');
    INSERT INTO lock_version SELECT n, 'sha256:'||repeat(n::text,64),'lock-'||n,
      'example.invalid/runtime@sha256:'||repeat(n::text,64),now() FROM generate_series(1,5) n;
    INSERT INTO lock_state SELECT 1,state_digest,content,'ready',version,0,NULL,now() FROM lock_version WHERE version=5;
  `);
  const root = await mkdtemp(join(tmpdir(), 'weaver-retention-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const bytes = '{"fixture":true}';
  const sha = createHash('sha256').update(bytes).digest('hex');
  const bundle = 'sha256:' + sha;
  const file = join(root, sha + '.json');
  await writeFile(file, bytes);
  await writeFile(join(root, '.weaver-local-mirror'), 'exclusive-v1');
  await db.query("INSERT INTO agent_artifact_document VALUES ('a',$1),('b',$1)",
    [JSON.stringify({ codeArtifact: { digest: bundle } })]);
  const pins = join(root, 'pins.json');
  const save = approvals => writeFile(pins, JSON.stringify({ approvals, checkpoints: [], rollback: [], external: [] }));
  await save([digest(1)]);
  const inventory = await plan(db, pins);
  assert.deepEqual(inventory.map(row => row.action), ['RETAIN', 'RETAIN', 'RETAIN', 'RETAIN', 'REVIEW', 'RETAIN']);
  await assert.rejects(quarantine(db, root, bundle), /retained-or-unknown/);
  await db.query("UPDATE conversation SET status='CLOSED'");
  const racing = { async query(query) {
    if (query === 'BEGIN') await save([bundle]);
    return db.query(query);
  } };
  await assert.rejects(quarantine(racing, root, bundle), /references-changed/);
  await save([]);
  await writeFile(file, 'changed');
  await assert.rejects(quarantine(db, root, bundle), /unexpected-bytes/);
  await writeFile(file, bytes);
  assert.equal((await quarantine(db, root, bundle)).action, 'QUARANTINED');
  assert.equal(await readFile(file + '.quarantine', 'utf8'), bytes);
  await writeFile(pins, '{}');
  await assert.rejects(plan(db, pins), /incomplete-pins/);
  await save([]);

  const restore = await sql('ops/reissue-runtime-image.sql');
  function select(version, event, current, image) {
    return execFileSync('docker', ['exec', '-i', id, 'psql', '-X', '-U', 'weaver',
      '-v', 'expected_event=' + event, '-v', 'expected_version=' + current, '-v', 'target_version=' + version,
      '-v', 'verified_image_ref=' + image], { input: restore, stdio: ['pipe', 'pipe', 'pipe'] });
  }
  assert.throws(() => select(6, 0, 5, ref(6)), /no rows/);
  await db.query("UPDATE lock_state SET status='pending'");
  assert.throws(() => select(1, 0, 5, ref(1)), /target is not settled/);
  await db.query("UPDATE lock_state SET status='ready'");
  assert.throws(() => select(1, 0, 5, ref(2)), /verified image/);
  select(1, 0, 5, ref(1));
  select(1, 0, 5, ref(1));
  assert.throws(() => select(2, 0, 5, ref(2)), /release changed/);
  const events = (await db.query('SELECT event_type,payload FROM lock_event')).rows;
  assert.equal(events.length, 1);
  assert.equal(events[0].event_type, 'lock.updated');
  assert.equal(events[0].payload.imageRef, ref(1));
  assert.equal(events[0].payload.lockVersion, 1);
  assert.equal((await db.query('SELECT content FROM lock_state')).rows[0].content, 'lock-1');
  assert.equal((await db.query('SELECT * FROM lock_version')).rowCount, 5);
  assert.equal((await plan(db, pins)).at(-1).action, 'RETAIN');
  select(5, 1, 1, ref(5));
  assert.throws(() => select(2, 0, 5, ref(2)), /release changed/);
});
