#!/usr/bin/env node
/**
 * Verifies the pi-durable admission packet.
 *
 * The packet is tamper-evident: every evidence file is pinned by SRI and the
 * packet digest covers the canonical form of the rest. This verifier recomputes
 * both and reports the review state.
 *
 * It deliberately does NOT grant admission. A packet without signatures is a
 * pre-review packet; `--require-approval` turns that into a failure so a release
 * gate can demand a signed decision.
 */
import { createHash, createPublicKey, verify } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import process from 'node:process';

const PACKET = 'docs/pi-durable-admission-packet.json';
const POLICY = 'docs/pi-review-policy.json';
const SRI = /^sha512-[A-Za-z0-9+/]{86}==$/u;
const SHA256 = /^sha256:[a-f0-9]{64}$/u;

function canonicalJson(value) {
  if (value === null || typeof value !== 'object') return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(',')}]`;
  return `{${Object.entries(value).sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))
    .map(([key, entry]) => `${JSON.stringify(key)}:${canonicalJson(entry)}`).join(',')}}`;
}

export function packetDigest(packet) {
  const unsigned = { ...packet };
  delete unsigned.packetDigest;
  delete unsigned.signatures;
  return `sha256:${createHash('sha256').update(canonicalJson(unsigned)).digest('hex')}`;
}

async function sriOf(path) {
  const bytes = await readFile(path);
  return `sha512-${createHash('sha512').update(bytes).digest('base64')}`;
}

/** Ed25519 over the packet digest bytes; the digest already covers every other field. */
function verifySignature(packet, signature, publicKeyPem) {
  try {
    const key = createPublicKey(publicKeyPem);
    return verify(null, Buffer.from(packet.packetDigest, 'utf8'), key, Buffer.from(signature.signature ?? '', 'base64'));
  } catch {
    return false;
  }
}

export async function verifyPacket(packet, policy) {
  const problems = [];
  if (packet.schemaVersion !== 1) problems.push(`unsupported schemaVersion ${packet.schemaVersion}`);
  if (packet.package !== '@earendil-works/pi-durable') problems.push(`unexpected package ${packet.package}`);
  if (packet.candidateVersion !== '1.3.0') problems.push(`unexpected candidateVersion ${packet.candidateVersion}`);
  if (!/^[0-9a-f]{40}$/u.test(packet.sourceCommit ?? '')) problems.push('sourceCommit is not a 40-hex commit');
  if (!SRI.test(packet.packageIntegrity ?? '')) problems.push('packageIntegrity is not a sha512 SRI');
  if (!SHA256.test(packet.closureDigest ?? '')) problems.push('closureDigest is not a sha256 digest');

  for (const [name, entry] of Object.entries(packet.evidence ?? {})) {
    if (!SRI.test(entry.sha512 ?? '')) { problems.push(`evidence ${name}: not a sha512 SRI`); continue; }
    let actual;
    try {
      actual = await sriOf(entry.path);
    } catch {
      problems.push(`evidence ${name}: missing file ${entry.path}`);
      continue;
    }
    if (actual !== entry.sha512) problems.push(`evidence ${name}: digest mismatch (packet ${entry.sha512.slice(0, 16)}…, file ${actual.slice(0, 16)}…)`);
  }

  const computed = packetDigest(packet);
  if (computed !== packet.packetDigest) {
    problems.push(`packetDigest mismatch (packet ${String(packet.packetDigest).slice(0, 20)}…, computed ${computed.slice(0, 20)}…)`);
  }
  const signatures = Array.isArray(packet.signatures) ? packet.signatures : [];
  if (signatures.length > 0) {
    const keys = new Map((policy?.reviewers ?? []).map((entry) => [entry.name, entry.publicKey]));
    const seen = new Set();
    for (const signature of signatures) {
      const reviewer = signature.reviewer;
      if (!reviewer) { problems.push('signature without a reviewer name'); continue; }
      if (seen.has(reviewer)) { problems.push(`duplicate signature from ${reviewer}`); continue; }
      seen.add(reviewer);
      const publicKey = keys.get(reviewer);
      if (!publicKey) { problems.push(`signature from ${reviewer} but the review policy authorises no key for that name`); continue; }
      if (!verifySignature(packet, signature, publicKey)) problems.push(`signature from ${reviewer} does not verify`);
    }
    const reviewers = new Set(packet.reviewers ?? []);
    for (const reviewer of seen) if (!reviewers.has(reviewer)) problems.push(`signature from ${reviewer} is not listed in reviewers`);
  }
  const signed = signatures.length > 0 && !problems.some((problem) => problem.includes('signature'));
  if (packet.decision === 'approved' && !signed) problems.push('decision is approved but no valid signature backs it');
  return {
    problems,
    computedDigest: computed,
    decision: packet.decision,
    signatures: signatures.length,
    reviewers: Array.isArray(packet.reviewers) ? packet.reviewers.length : 0,
    openRisks: Array.isArray(packet.openRisks) ? packet.openRisks.length : 0,
  };
}

async function main(argv) {
  const requireApproval = argv.includes('--require-approval');
  const packet = JSON.parse(await readFile(PACKET, 'utf8'));
  let policy = { reviewers: [] };
  try { policy = JSON.parse(await readFile(POLICY, 'utf8')); } catch { /* a missing policy authorises nobody */ }
  const result = await verifyPacket(packet, policy);
  const approved = result.decision === 'approved' && result.signatures > 0;

  const report = {
    packet: PACKET,
    evidenceFiles: Object.keys(packet.evidence ?? {}).length,
    digest: result.computedDigest,
    decision: result.decision,
    signatures: result.signatures,
    reviewers: result.reviewers,
    openRisks: result.openRisks,
    problems: result.problems,
    admission: approved ? 'approved' : 'pending-review',
  };
  console.log(JSON.stringify(report, null, 2));

  if (result.problems.length > 0) {
    console.error(`packet verification failed: ${result.problems.length} problem(s)`);
    return 1;
  }
  if (requireApproval && !approved) {
    console.error('packet is not approved: a named reviewer must sign the decision');
    return 1;
  }
  return 0;
}

if (import.meta.url === `file://${process.argv[1]}`) {
  process.exit(await main(process.argv.slice(2)));
}
