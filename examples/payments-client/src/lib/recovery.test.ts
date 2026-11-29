import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import { recover, recoveryText, type Guidance, type RecoveryInput } from './recovery';

/** The Java DepositRecovery's guidance for every case: the single source of truth for this mirror. */
const VECTORS = fileURLToPath(new URL(
  '../../../../ledgers/asset-payments/ledger/src/test/resources/asset-payments/recovery-vectors-v1.json',
  import.meta.url));
const vectors = JSON.parse(readFileSync(VECTORS, 'utf8')) as {
  cases: { name: string; input: RecoveryInput; guidance: Guidance }[];
};

describe('recovery guidance matches the Java DepositRecovery', () => {
  it('covers every case of the vectors', () => {
    expect(vectors.cases.length).toBeGreaterThanOrEqual(25);
  });

  for (const entry of vectors.cases) {
    it(entry.name, () => {
      expect(recover(entry.input)).toEqual(entry.guidance);
      const text = recoveryText(recover(entry.input));
      if (entry.input.frozen) expect(text ?? '').not.toMatch(/RELEASE_DEPOSIT|RefundReleased|CLAIM_DEPOSIT/);
      if (entry.input.dedicated) expect(text ?? '').not.toMatch(/RELEASE_DEPOSIT/);
    });
  }

  it('names the frozen-root condition when the record cannot establish it, without picking one', () => {
    const both = vectors.cases.find((entry) => entry.name === 'exit-claimed-after-root')!;
    expect(recoveryText(recover(both.input))).toMatch(
      /RefundUncredited.*if the frozen root records it uncredited.*RefundAbsent.*if the frozen root has no record/);
  });
});
