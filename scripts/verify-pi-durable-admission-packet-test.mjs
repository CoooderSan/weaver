import assert from 'node:assert/strict';
import test from 'node:test';

import { packetDigest, verifyPacket } from './verify-pi-durable-admission-packet.mjs';

const base = {
  schemaVersion: 1,
  package: '@earendil-works/pi-durable',
  candidateVersion: '1.3.0',
  sourceCommit: 'a'.repeat(40),
  packageIntegrity: `sha512-${Buffer.alloc(64, 1).toString('base64')}`,
  closureDigest: `sha256:${'b'.repeat(64)}`,
  decision: 'pending-review',
  reviewers: [],
  signatures: [],
  openRisks: [],
  evidence: {},
};
const signed = (packet, extra) => ({ ...packet, ...extra });

test('a packet with no evidence and a matching digest verifies', async () => {
  const packet = signed(base, {});
  packet.packetDigest = packetDigest(packet);
  const result = await verifyPacket(packet);
  assert.deepEqual(result.problems, []);
  assert.equal(result.signatures, 0);
});

test('a tampered digest is reported', async () => {
  const packet = signed(base, { packetDigest: `sha256:${'0'.repeat(64)}` });
  const result = await verifyPacket(packet);
  assert.ok(result.problems.some((problem) => problem.includes('packetDigest mismatch')));
});

test('an unexpected package or version is reported', async () => {
  const packet = signed(base, { package: '@earendil-works/pi-ai', candidateVersion: '9.9.9' });
  packet.packetDigest = packetDigest(packet);
  const result = await verifyPacket(packet);
  assert.ok(result.problems.some((problem) => problem.includes('unexpected package')));
  assert.ok(result.problems.some((problem) => problem.includes('unexpected candidateVersion')));
});

test('a missing evidence file is reported', async () => {
  const packet = signed(base, {
    evidence: { sbom: { path: 'docs/does-not-exist.json', sha512: `sha512-${Buffer.alloc(64, 2).toString('base64')}` } },
  });
  packet.packetDigest = packetDigest(packet);
  const result = await verifyPacket(packet);
  assert.ok(result.problems.some((problem) => problem.includes('missing file')));
});

// Signature semantics live in the dedicated tests below; an opaque placeholder
// signature is no longer accepted.

// --- signature verification -------------------------------------------------

import { generateKeyPairSync, sign as edSign } from 'node:crypto';
import { mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const { publicKey, privateKey } = generateKeyPairSync('ed25519');
const policy = {
  reviewers: [{ name: 'reviewer-a', publicKey: publicKey.export({ type: 'spki', format: 'pem' }) }],
};

function signedPacket(overrides = {}) {
  const packet = { ...base, decision: 'approved', reviewers: ['reviewer-a'], signatures: [], ...overrides };
  packet.packetDigest = packetDigest(packet);
  packet.signatures = [{
    reviewer: 'reviewer-a',
    algorithm: 'ed25519',
    signature: edSign(null, Buffer.from(packet.packetDigest, 'utf8'), privateKey).toString('base64'),
  }];
  return packet;
}

test('a signature from a policy reviewer verifies', async () => {
  const result = await verifyPacket(signedPacket(), policy);
  assert.deepEqual(result.problems, []);
  assert.equal(result.decision, 'approved');
});

test('a signature from a reviewer the policy does not authorise is rejected', async () => {
  const result = await verifyPacket(signedPacket({ reviewers: ['reviewer-a'] }), { reviewers: [] });
  assert.ok(result.problems.some((problem) => problem.includes('authorises no key')));
});

test('a tampered payload breaks the signature check', async () => {
  const packet = signedPacket();
  packet.candidateVersion = '1.3.1';
  const result = await verifyPacket(packet, policy);
  assert.ok(result.problems.some((problem) => problem.includes('packetDigest mismatch')));
});

test('approved without any signature is rejected', async () => {
  const packet = { ...base, decision: 'approved' };
  packet.packetDigest = packetDigest(packet);
  const result = await verifyPacket(packet, policy);
  assert.ok(result.problems.some((problem) => problem.includes('no valid signature backs it')));
});

test('the signing tool refuses a reviewer the policy does not authorise', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'packet-sign-'));
  const keyPath = join(dir, 'key.pem');
  writeFileSync(keyPath, privateKey.export({ type: 'pkcs8', format: 'pem' }));
  const { execFileSync } = await import('node:child_process');
  let failed = false;
  try {
    execFileSync(process.execPath, ['scripts/sign-pi-durable-admission-packet.mjs', '--reviewer', 'nobody', '--private-key', keyPath], { stdio: 'pipe' });
  } catch (error) {
    failed = String(error.stderr ?? '') .includes('authorises no key');
  }
  rmSync(dir, { recursive: true, force: true });
  assert.ok(failed, 'the tool must refuse a reviewer without a policy key');
});
