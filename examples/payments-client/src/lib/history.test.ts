import { describe, expect, it } from 'vitest';
import { WithdrawalHistory, type WithdrawalView } from './api';

const claim = (sequence: number, lifecycle = 'PAID') =>
  ({ sequence, claimId: String(sequence), lifecycle }) as WithdrawalView;

describe('withdrawal history', () => {
  it('follows an empty 2048-claim page and refreshes the older reservation beyond the newest 20', async () => {
    const history = new WithdrawalHistory();
    const head = Array.from({ length: 20 }, (_, i) => claim(2070 - i));
    const page = async (cursor: number | null) => cursor === null ? { withdrawals: head, nextBefore: 2051 }
      : cursor === 2051 ? { withdrawals: [], nextBefore: 3 } : { withdrawals: [claim(2, 'RESERVED')], nextBefore: null };
    const first = await history.refresh(page, async () => ({}));
    expect(first.withdrawals).toHaveLength(21);
    expect(first.incomplete).toBe(false);
    const failed = await history.refresh(page, async () => { throw new Error('offline'); });
    expect(failed.incomplete).toBe(true);
    expect(failed.withdrawals.at(-1)?.lifecycle).toBe('RESERVED');
    const resolved = await history.refresh(page, async id => ({ withdrawal: claim(Number(id)) }));
    expect(resolved.withdrawals.at(-1)?.lifecycle).toBe('PAID');
    expect(resolved.incomplete).toBe(false);
  });

  it('continues past the per-poll budget even if every page is empty', async () => {
    const history = new WithdrawalHistory();
    const page = async (cursor: number | null) => ({ withdrawals: [], claimsScanned: 2048,
      nextBefore: (cursor ?? 40960) - 2048 || null });
    expect((await history.refresh(page, async () => ({}))).incomplete).toBe(true);
    expect((await history.refresh(page, async () => ({}))).incomplete).toBe(false);
  });

  it('bounds non-advancing cursors', async () => {
    const history = new WithdrawalHistory();
    expect((await history.refresh(async () => ({ withdrawals: [], nextBefore: 7 }), async () => ({})))
      .incomplete).toBe(true);
  });
});
