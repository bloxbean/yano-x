import { describe, expect, it } from 'vitest';
import { cbor } from '../test/cborenc';
import { TX_A, WALLET_ADDR } from '../test/txfixture';
import { fromHex, toHex } from './hex';
import { allUtxos, type Cip30Api } from './wallet';

const utxoAt = (i: number) => toHex(cbor([[fromHex(TX_A), i], [WALLET_ADDR, 1_000_000]]));

function api(total: number, unpaged: number, paginates: boolean): Cip30Api {
  const all = Array.from({ length: total }, (_, i) => utxoAt(i));
  return {
    getUtxos: async (_amount, paginate) => {
      if (!paginate) return all.slice(0, unpaged);
      if (!paginates) throw new Error('pagination unsupported');
      return all.slice(paginate.page * paginate.limit, (paginate.page + 1) * paginate.limit);
    }
  } as Cip30Api;
}

describe('reading the wallet\'s UTxOs (A8)', () => {
  it('reads every page when the unpaged answer is truncated', async () => {
    expect(await allUtxos(api(120, 50, true))).toHaveLength(120);
  });

  it('falls back to the unpaged answer when the wallet does not paginate', async () => {
    expect(await allUtxos(api(30, 30, false))).toHaveLength(30);
  });
});
