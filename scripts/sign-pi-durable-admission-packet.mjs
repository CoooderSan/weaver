#!/usr/bin/env node
/**
 * Signs the pi-durable admission packet as a named reviewer.
 *
 * Run by the reviewer, not by the pipeline:
 *
 *   node scripts/sign-pi-durable-admission-packet.mjs \
 *     --reviewer "alice" --private-key ~/.keys/alice.pem --approve
 *
 * The review policy (docs/pi-review-policy.json) must already carry that
 * reviewer's public key; the verifier refuses a signature it cannot resolve.
 * The packet digest covers everything except the digest and the signatures, so
 * signing does not change what was reviewed.
 */
import { createHash, createPrivateKey, sign } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';
import process from 'node:process';

const PACKET = 'docs/pi-durable-admission-packet.json';
const POLICY = 'docs/pi-review-policy.json';

function canonicalJson(value) {
  if (value === null || typeof value !== 'object') return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(',')}]`;
  return `{${Object.entries(value).sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))
    .map(([key, entry]) => `${JSON.stringify(key)}:${canonicalJson(entry)}`).join(',')}}`;
}

function argument(name) {
  const index = process.argv.indexOf(`--${name}`);
  return index === -1 ? undefined : process.argv[index + 1];
}

const reviewer = argument('reviewer');
const privateKeyPath = argument('private-key');
const approve = process.argv.includes('--approve');
if (!reviewer || !privateKeyPath) {
  console.error('usage: --reviewer <name> --private-key <path> [--approve]');
  process.exit(2);
}

const policy = JSON.parse(await readFile(POLICY, 'utf8'));
const authorised = (policy.reviewers ?? []).some((entry) => entry.name === reviewer);
if (!authorised) {
  console.error(`the review policy authorises no key for "${reviewer}"; add {name, publicKey} there first`);
  process.exit(1);
}

const packet = JSON.parse(await readFile(PACKET, 'utf8'));
const unsigned = { ...packet };
delete unsigned.packetDigest;
delete unsigned.signatures;
const digest = `sha256:${createHash('sha256').update(canonicalJson(unsigned)).digest('hex')}`;
if (digest !== packet.packetDigest) {
  console.error(`packet changed since it was built: digest is ${digest}, packet says ${packet.packetDigest}`);
  process.exit(1);
}

const key = createPrivateKey(await readFile(privateKeyPath));
const signature = sign(null, Buffer.from(digest, 'utf8'), key).toString('base64');

packet.signatures = [...(packet.signatures ?? []).filter((entry) => entry.reviewer !== reviewer), {
  reviewer,
  algorithm: 'ed25519',
  signature,
  signedDigest: digest,
}];
packet.reviewers = [...new Set([...(packet.reviewers ?? []), reviewer])];
if (approve) packet.decision = 'approved';

await writeFile(PACKET, `${JSON.stringify(packet, null, 2)}\n`);
console.log(JSON.stringify({ packet: PACKET, reviewer, digest, decision: packet.decision, signatures: packet.signatures.length }, null, 2));
