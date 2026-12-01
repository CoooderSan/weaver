#!/usr/bin/env node
/**
 * Builds docs/pi-durable-admission-packet.json from the reconnaissance record.
 *
 * The packet is generated, never hand-edited: every evidence digest is recomputed
 * from the file on disk, and the packet digest is computed last.
 */
import { createHash } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';

const RECON = 'docs/pi-durable-reconnaissance.json';
const PACKET = 'docs/pi-durable-admission-packet.json';

function canonicalJson(value) {
  if (value === null || typeof value !== 'object') return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(',')}]`;
  return `{${Object.entries(value).sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))
    .map(([key, entry]) => `${JSON.stringify(key)}:${canonicalJson(entry)}`).join(',')}}`;
}
const digestOf = (bytes) => `sha512-${createHash('sha512').update(bytes).digest('base64')}`;

const recon = JSON.parse(await readFile(RECON, 'utf8'));
const lock = JSON.parse(await readFile('tools/pi-durable-host-admission/package-lock.json', 'utf8'));
const root = lock.packages['node_modules/@earendil-works/pi-durable'];

const evidence = [];
for (const entry of recon.evidence) {
  const bytes = await readFile(entry.path);
  const actual = digestOf(bytes);
  if (entry.sha512 && entry.sha512 !== actual) {
    throw new Error(`reconnaissance digest for ${entry.name} is stale: run the source command again`);
  }
  evidence.push({ name: entry.name, path: entry.path, sha512: actual, sourceUrl: entry.sourceUrl });
}

const closure = JSON.parse(await readFile('docs/pi-durable-reconnaissance/dependency-closure.json', 'utf8'));
// The lockfile is the closure definition: digest its bytes so a changed closure is visible.
const closureDigest = `sha256:${createHash('sha256').update(await readFile('tools/pi-durable-host-admission/package-lock.json')).digest('hex')}`;

const packet = {
  schemaVersion: 1,
  purpose:
    'Pre-review admission packet for the pi-durable execution surface. It proves evidence integrity; it does not grant admission. A named reviewer must sign the decision.',
  package: '@earendil-works/pi-durable',
  candidateVersion: root.version,
  sourceCommit: '71023aec1546d6d677a65669c5665c0927ce0dd0',
  packageIntegrity: root.integrity,
  closureDigest,
  closurePackages: closure.total ?? null,
  decision: 'pending-review',
  reviewers: [],
  signatures: [],
  openRisks: recon.blockers,
  evidence,
};
// The digest covers the packet without the digest and the signatures, matching the verifier.
const unsigned = { ...packet };
delete unsigned.packetDigest;
delete unsigned.signatures;
packet.packetDigest = `sha256:${createHash('sha256').update(canonicalJson(unsigned)).digest('hex')}`;

await writeFile(PACKET, `${JSON.stringify(packet, null, 2)}\n`);
console.log(JSON.stringify({ packet: PACKET, evidence: evidence.length, digest: packet.packetDigest, risks: packet.openRisks.length }, null, 2));
