import { expect, it, vi } from 'vitest';
import { encode } from './cbor';
import { fromHex, toHex } from './hex';
import { keyHex, LocalKeys } from './keys';
import { buildSavedProofs, type SaveSources } from './proofsave';
import type { Info } from './api';

// Isolate the scanner from MPF encoding. The Java scenario suite verifies real inclusion/absence envelopes.
vi.mock('./mpf', () => ({ verifyMpfInclusion: () => true, verifyMpfExclusion: () => true }));

it('finds a different account’s payout to this recipient at the oldest of 257 entries after reload', async () => {
  const vault = '11'.repeat(32);
  const holder = { accountId: 'aa'.repeat(28), keyHashes: ['22'.repeat(28)] };
  const values = new Map<string, string>();
  values.set(keyHex(LocalKeys.claimSequence()), toHex(encode([257])));
  const id = (n: number) => n.toString(16).padStart(64, '0');
  for (let i = 0; i < 257; i++) {
    const recipient = fromHex('60' + (i ? '33' : '22').repeat(28));
    values.set(keyHex(LocalKeys.claimIndex(i)), id(i));
    values.set(keyHex(LocalKeys.claimLeaf(id(i))), toHex(encode([1, fromHex(id(i)), fromHex(vault), 0,
      [5], 0, recipient, 9, 10])));
  }
  values.set(keyHex(LocalKeys.claimStatus(id(0))), toHex(encode([1, fromHex(id(0)), 0, 9, new Uint8Array(0), 0])));
  const info = { chainId: 'pay', vaults: [{ vaultId: vault, asset: { unit: 'lovelace' } }],
    intentDomain: { addressNetworkId: 0, genesisId: id(200) } } as unknown as Info;
  const sources: SaveSources = {
    target: async () => ({ height: 10, stateRoot: id(99), frozen: true }),
    account: async () => null,
    outputsAt: async () => ({ outputs: [], complete: true }),
    proof: async key => ({ key, presence: values.has(key) ? 'PRESENT' : 'ABSENT', valueHex: values.get(key),
      proofWireHex: '00', committedHeight: 10, stateRoot: id(99) }),
    now: () => 0,
  };
  const first = await buildSavedProofs(info, holder, sources);
  expect(first).toMatchObject({ complete: false, claims: {}, scan: { start: '1' } });
  const next = await buildSavedProofs(info, holder, sources, { previous: JSON.parse(JSON.stringify(first)) });
  expect(next?.complete).toBe(true);
  expect(next?.claims).toEqual({ [id(0)]: 'lovelace' });
});
