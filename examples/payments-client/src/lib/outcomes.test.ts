import { describe, expect, it } from 'vitest';
import { RECEIPT_VECTORS as V } from '../test/receiptVectors';
import { fromHex, toHex } from './hex';
import { blake2b256, verifyMpfExclusion, verifyMpfInclusion } from './mpf';
import { decodeOutcomeLeaf, decodeOutcomeRecord, heightOfRootKey, outcomeRootKey, verifyListPath,
  verifyOutcomeProof, type OutcomeProofView } from './outcomes';

const proofOf = (index: number) => V.receipts[index].response.proof as OutcomeProofView;

describe('outcome proofs (shared vectors with OutcomeProofVerifier)', () => {
  it('verifies every receipt the domain API proved, under the anchored root', () => {
    for (const entry of V.receipts) {
      const verdict = verifyOutcomeProof(entry.response.proof, { source: V.source, lookupKeyHex: entry.intentId },
        V.trustedRoot);
      expect(verdict.valid, verdict.valid ? '' : verdict.reason).toBe(true);
      if (verdict.valid) {
        expect(toHex(verdict.record.lookupKey)).toBe(entry.intentId);
        expect(toHex(verdict.record.body)).toBe(entry.bodyHex);
        expect(verdict.stateHeight).toBe(V.rootHeight);
      }
    }
  });

  it('agrees with the Java verifier on every mutation', () => {
    expect(V.mutations.length).toBeGreaterThan(20);
    for (const mutation of V.mutations) {
      const verdict = verifyOutcomeProof(mutation.proof, mutation.expected, mutation.trustedRoot);
      expect(verdict.valid, `${mutation.name}: ${verdict.valid ? 'accepted' : verdict.reason}`).toBe(mutation.valid);
    }
  });

  it('gives the Java reason for each binding refusal', () => {
    const byName = new Map(V.mutations.map((m) => [m.name, m]));
    for (const name of ['expected source', 'expected lookup key', 'expected height', 'expected ordinal',
      'trusted root', 'state key height', 'count', 'state proof wire', 'state height below the record']) {
      const mutation = byName.get(name)!;
      const verdict = verifyOutcomeProof(mutation.proof, mutation.expected, mutation.trustedRoot);
      expect(verdict.valid ? '' : verdict.reason, name).toBe(mutation.reason);
    }
  });

  it('accepts the inner-mismatch record generically (the receipt layer refuses it)', () => {
    const m = V.innerMismatch;
    expect(verifyOutcomeProof(m.proof, { source: V.source, lookupKeyHex: m.intentId }, m.trustedRoot).valid)
      .toBe(m.genericValid);
  });

  it('refuses malformed views without throwing', () => {
    const base = proofOf(4);
    const cases: unknown[] = [null, 7, {}, { ...base, merklePath: 'x' }, { ...base, stateHeight: '3' },
      { ...base, recordCborHex: 'zz' }, { ...base, merklePath: [{ side: 'UP', siblingHashHex: '' }] },
      { ...base, merklePath: [{ side: 'PASS_THROUGH', siblingHashHex: '00'.repeat(32) }] }];
    for (const proof of cases) {
      expect(verifyOutcomeProof(proof, { source: V.source, lookupKeyHex: V.receipts[4].intentId }, V.trustedRoot)
        .valid).toBe(false);
    }
    expect(verifyOutcomeProof(base, { source: V.source, lookupKeyHex: V.receipts[4].intentId }, V.trustedRoot,
      'jmt-blake2b256-v1').valid).toBe(false);
    expect(verifyOutcomeProof(base, { source: V.source, lookupKeyHex: V.receipts[4].intentId }, 'ab').valid)
      .toBe(false);
  });

  it('decodes records and leaves strictly', () => {
    const base = proofOf(2);
    const record = decodeOutcomeRecord(fromHex(base.recordCborHex));
    expect(record.source).toBe(V.source);
    expect(record.ordinal).toBe(2);
    expect(decodeOutcomeLeaf(fromHex(base.outcomeRootCborHex)).count).toBe(5);
    expect(() => decodeOutcomeRecord(fromHex(`${base.recordCborHex}00`))).toThrow();
    expect(heightOfRootKey(outcomeRootKey(7))).toBe(7);
    expect(toHex(outcomeRootKey(record.height))).toBe(base.stateKeyHex);
    expect(heightOfRootKey(fromHex(base.stateKeyHex).slice(1))).toBeNull();
  });

  it('checks the path shape for every ordinal of a five-record block', () => {
    for (let i = 0; i < 5; i++) {
      const proof = proofOf(i);
      const leaf = decodeOutcomeLeaf(fromHex(proof.outcomeRootCborHex));
      const path = proof.merklePath.map((s) => ({ side: s.side as 'LEFT', sibling: fromHex(s.siblingHashHex) }));
      const hash = blake2b256(fromHex(proof.recordCborHex));
      expect(verifyListPath(hash, i, 5, path, leaf.root)).toBe(true);
      expect(verifyListPath(hash, i, 6, path, leaf.root)).toBe(false);
      expect(verifyListPath(hash, (i + 1) % 5, 5, path, leaf.root)).toBe(false);
    }
  });
});

describe('MPF proofs', () => {
  it('agrees with AppChainProofVerifier on inclusion and absence proofs', () => {
    for (const c of V.mpf.cases) {
      const root = fromHex(c.rootHex);
      const valid = c.valueHex === null ? verifyMpfExclusion(root, fromHex(c.keyHex), fromHex(c.wireHex))
        : verifyMpfInclusion(root, fromHex(c.keyHex), fromHex(c.valueHex), fromHex(c.wireHex));
      expect(valid, c.name).toBe(c.valid);
    }
  });

  it('verifies the outcome leaf inclusion and refuses its absence', () => {
    const proof = proofOf(0);
    const root = fromHex(V.trustedRoot);
    const key = fromHex(proof.stateKeyHex);
    const value = fromHex(proof.outcomeRootCborHex);
    const wire = fromHex(proof.stateProofWireHex);
    expect(verifyMpfInclusion(root, key, value, wire)).toBe(true);
    expect(verifyMpfInclusion(root, key, value.slice(0, -1), wire)).toBe(false);
    expect(verifyMpfInclusion(root, outcomeRootKey(9), value, wire)).toBe(false);
    expect(verifyMpfExclusion(root, key, wire)).toBe(false);
    // Each byte of the wire matters, and nothing throws.
    for (let i = 0; i < wire.length; i++) {
      const bad = wire.slice();
      bad[i] ^= 0x40;
      expect(verifyMpfInclusion(root, key, value, bad)).toBe(false);
    }
  });
});
