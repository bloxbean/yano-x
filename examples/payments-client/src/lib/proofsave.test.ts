import { describe, expect, it } from 'vitest';
import { RECEIPT_VECTORS as V } from '../test/receiptVectors';
import type { AccountView, Info, WithdrawalView } from './api';
import { buildSavedProofs, depositShaped, envelopeMismatch, exitProofPlan, type ProofEnvelope, type SaveSources,
  type VaultOutput } from './proofsave';

const present = V.mpf.cases.filter((c) => c.valid && c.valueHex !== null);
const absent = V.mpf.cases.filter((c) => c.valid && c.valueHex === null);
const HOLDER = 'ab'.repeat(28);
const OTHER = 'cd'.repeat(28);
const VAULT = '11'.repeat(32);
const SECOND = '22'.repeat(32);
const LANE = '33'.repeat(32);
const TOKEN = `${'44'.repeat(28)}4e455754`;

/** A Constr 0 deposit datum [beneficiary, refund key, nonce], definite form. */
const deposit = (key: string) => `d8799f581c${key}581c${key}4100ff`;

const info = {
  chainId: 'payments-1', committed: { height: V.rootHeight, stateRoot: V.trustedRoot },
  vaults: [
    { vaultId: VAULT, kind: 'DEDICATED', address: 'addr_vault', asset: { unit: 'lovelace' } },
    { vaultId: SECOND, kind: 'DEDICATED', address: 'addr_second', asset: { unit: 'lovelace' } },
    { vaultId: LANE, kind: 'LANE', address: 'addr_open', asset: { unit: TOKEN } },
  ],
  openVault: { openVaultId: '55'.repeat(32), address: 'addr_open' },
} as unknown as Info;

function account(keys: string[], lanes: string[] = [VAULT]): AccountView {
  return { accountId: HOLDER, committed: info.committed, registered: true,
    balances: lanes.map((vaultId, i) => ({ vaultId, proof: { keyHex: keys[i], valueHex: null, height: 1,
      proofPath: '' } })) } as unknown as AccountView;
}

function claim(keys: string[], status = 'RESERVED'): WithdrawalView {
  return { claimId: '66'.repeat(32), vaultId: VAULT, status, asset: { unit: 'lovelace' },
    proofs: keys.map((keyHex) => ({ keyHex, valueHex: null, height: 1, proofPath: '' })) } as unknown as WithdrawalView;
}

const outputs = new Map<string, VaultOutput[]>([
  [VAULT, [
    { txId: '01'.repeat(32), index: 0, datumHex: deposit(OTHER), units: [] },
    { txId: '02'.repeat(32), index: 1, datumHex: 'd87a9f80ff', units: [] },
  ]],
  [SECOND, [
    { txId: '03'.repeat(32), index: 0, datumHex: deposit(HOLDER), units: [] },
    { txId: '04'.repeat(32), index: 0, datumHex: deposit(OTHER), units: [] },
  ]],
  ['open', [
    { txId: '05'.repeat(32), index: 2, datumHex: deposit(OTHER), units: [TOKEN] },
    { txId: '06'.repeat(32), index: 0, datumHex: deposit(OTHER), units: [] },
  ]],
]);

function envelope(c: (typeof V.mpf.cases)[number]): ProofEnvelope {
  return { key: c.keyHex, presence: c.valueHex === null ? 'ABSENT' : 'PRESENT', valueHex: c.valueHex,
    committedHeight: V.rootHeight, stateRoot: c.rootHex, proofWireHex: c.wireHex, profile: 'mpf-blake2b256-v1' };
}

function sources(overrides: Partial<SaveSources> = {}): SaveSources {
  const byKey = new Map(V.mpf.cases.filter((c) => c.valid).map((c) => [c.keyHex, envelope(c)]));
  let nextAbsent = 0;
  const depositKeys = new Map<string, string>();
  return {
    anchor: async () => ({ height: V.rootHeight, stateRoot: V.trustedRoot, transactionHash: V.anchorTx, l1Slot: 9 }),
    account: async () => account([present[0].keyHex], [VAULT]),
    withdrawals: async () => [claim([present[1].keyHex, present[2].keyHex])],
    depositKey: async (scope, txId, index) => {
      const id = `${scope}${txId}${index}`;
      if (!depositKeys.has(id)) depositKeys.set(id, absent[nextAbsent++].keyHex);
      return depositKeys.get(id)!;
    },
    outputsAt: async (address) => {
      const entry = [...outputs.entries()].find(([key]) => (key === 'open' ? 'addr_open'
        : info.vaults.find((v) => v.vaultId === key)?.address) === address);
      return entry ? entry[1] : [];
    },
    proof: async (keyHex) => {
      const found = byKey.get(keyHex);
      if (!found) throw new Error(`no proof of ${keyHex}`);
      return found;
    },
    now: () => 1_700_000_000_000,
    ...overrides,
  };
}

describe('exit proof saving (ADR-059 D8g §7, design §2.1)', () => {
  it('recognises deposit-shaped datums (Plutus constructor 0)', () => {
    expect(depositShaped(deposit(HOLDER))).toBe(true);
    expect(depositShaped('d87980')).toBe(true);
    expect(depositShaped('d8668200 80'.replace(' ', ''))).toBe(true);
    expect(depositShaped('d87a80')).toBe(false);
    expect(depositShaped('d8668201 80'.replace(' ', ''))).toBe(false);
    expect(depositShaped(null)).toBe(false);
    expect(depositShaped('zz')).toBe(false);
  });

  it('names exit leaves, reserved claims, every deposit at a held vault and deposits refundable to the holder', () => {
    const plan = exitProofPlan({ info, accounts: [account(['aa', 'bb'], [VAULT, LANE])], keyHashes: [HOLDER],
      reserved: [claim(['c1', 'c2']), claim(['d1'], 'PAID')], outputs });
    expect(plan.keys.map((k) => k.keyHex)).toEqual(['aa', 'bb', 'c1', 'c2']);
    expect(plan.keys[2].claim).toEqual({ claimId: '66'.repeat(32), unit: 'lovelace' });
    const deposits = plan.deposits.map((d) => `${d.scope.slice(0, 2)}:${d.txId.slice(0, 2)}`);
    // VAULT is held: another user's deposit too (R17), not the continuation. SECOND is not held: only the holder's
    // own refundable deposit (R12). The open vault: the held lane's deposit, not another token's.
    expect(deposits).toEqual(['11:01', '22:03', '55:05']);
  });

  it('saves only proofs that verify under the anchor, in the exit app\'s snapshot format', async () => {
    const saved = await buildSavedProofs(info, [HOLDER], [HOLDER], sources());
    expect(saved).not.toBeNull();
    expect(saved!).toMatchObject({ version: 1, mode: 'ANCHORED', height: V.rootHeight, stateRoot: V.trustedRoot,
      source: 'payments-client', requests: {} });
    for (const [key, envelope] of Object.entries(saved!.proofs)) {
      expect(envelope.key).toBe(key);
      expect(['PRESENT', 'ABSENT']).toContain(envelope.presence);
    }
    // The held vault's other-user deposit and the holder's refundable deposit elsewhere, both unrecorded here.
    expect(Object.values(saved!.proofs).filter((e) => e.presence === 'ABSENT').length).toBe(2);
    expect(Object.values(saved!.proofs).filter((e) => e.presence === 'PRESENT').length).toBe(3);
    expect(saved!.claims).toEqual({ ['66'.repeat(32)]: 'lovelace' });
    expect(JSON.stringify(saved)).not.toMatch(/seed|privateKey|signingKey|apiKey/i);
  });

  it('saves nothing when one proof fails, and nothing before the first anchor', async () => {
    const tampered = sources({ proof: async (keyHex) => {
      const c = V.mpf.cases.find((entry) => entry.valid && entry.keyHex === keyHex)!;
      return { ...envelope(c), proofWireHex: c.wireHex.slice(0, -2) };
    } });
    await expect(buildSavedProofs(info, [HOLDER], [HOLDER], tampered)).rejects.toThrow(/nothing was saved/);
    expect(await buildSavedProofs(info, [HOLDER], [HOLDER], sources({ anchor: async () => null }))).toBeNull();
  });

  it('binds each envelope to its key, the anchored height and root', () => {
    const anchor = { height: V.rootHeight, stateRoot: V.trustedRoot };
    const good = envelope(present[0]);
    expect(envelopeMismatch(good, present[0].keyHex, anchor)).toBeNull();
    expect(envelopeMismatch(good, present[1].keyHex, anchor)).toMatch(/another key/);
    expect(envelopeMismatch({ ...good, committedHeight: 1 }, good.key, anchor)).toMatch(/height/);
    expect(envelopeMismatch({ ...good, stateRoot: '00'.repeat(32) }, good.key, anchor)).toMatch(/another root/);
    expect(envelopeMismatch({ ...good, presence: 'ABSENT' }, good.key, anchor)).toMatch(/absence proof fails/);
    expect(envelopeMismatch(envelope(absent[0]), absent[0].keyHex, anchor)).toBeNull();
    expect(envelopeMismatch({ ...envelope(absent[0]), presence: 'PRESENT', valueHex: '01' }, absent[0].keyHex, anchor))
      .toMatch(/inclusion proof fails/);
  });
});
