import { describe, expect, it, vi } from 'vitest';
import {
  chooseAccount, claimDeposit, deposit, depositOutcome, heldFromLookup, heldNote, releaseDeposit, runIntent, scopesOf,
  transfer, unlistedTarget, withdraw, type FlowContext
} from './flows';
import type { PaymentsApi } from './lib/api';
import { bech32Encode } from './lib/bech32';
import { accountIdBech32 } from './lib/ids';
import type { ClientConfig } from './lib/config';
import { fromHex, toHex } from './lib/hex';
import { depositKeyHex } from './lib/explorer';
import { laneId } from './lib/lanes';
import { bodyFromJson, credentialFromAddress, encodeEnvelope, intentId, sessionMessage, type Action } from './lib/intents';
import { generateSessionKey, type StoredSession } from './lib/session';
import type { ConnectedWallet } from './lib/wallet';
import {
  ACCOUNT, ADA, HELD_NEWT, HELD_UNLISTED, INFO, NEWT, NEWT_LANE_ID, OPEN_ADDRESS, OPEN_DOMAIN_ID, OPEN_INFO,
  OPEN_VAULT_ID, USDM
} from './test/fixtures';

const RECIPIENT = 'ab'.repeat(28);
const OTHER_KEY = '0e'.repeat(28);
/** An enterprise address of another key: its account is the recipient's in these tests. */
const OTHER_ADDRESS = bech32Encode('addr_test', fromHex(`60${OTHER_KEY}`));
const OTHER_ACCOUNT = credentialFromAddress(fromHex(`60${OTHER_KEY}`)).accountId;

/** A node whose encoder agrees with this client, unless told otherwise; every account but `unregistered` exists. */
function fakeApi(overrides: { encode?: 'wrong'; prepare?: 'wrong'; unregistered?: string; rotated?: string } = {}) {
  const calls = { submit: vi.fn(async () => ({ messageId: 'm' })) };
  const api = {
    chainId: INFO.chainId,
    account: vi.fn(async (id: string) => ({ accountId: id, registered: id !== overrides.unregistered,
      owner: { credentialKind: 'PAYMENT_KEY', keyHash: id === overrides.rotated ? '99'.repeat(28) : OTHER_KEY },
      committed: { height: 7 } })),
    address: vi.fn(async (hex: string) => ({ accountId: credentialFromAddress(fromHex(hex)).accountId, networkMatches: true })),
    encodeIntent: async (request: { action: Action; accountId: string; authorizer: never; nonce: string;
      notAfterMs: number; body: Record<string, unknown> }) => {
      const envelope = encodeEnvelope({ domain: INFO.intentDomain, ...request, body: bodyFromJson(request.action, request.body) });
      if (overrides.encode === 'wrong') envelope[envelope.length - 1] ^= 1;
      return { envelopeHex: toHex(envelope), intentId: intentId(envelope) };
    },
    prepareMessage: async (request: { envelopeHex: string; signatureHex: string }) => {
      const body = sessionMessage(fromHex(request.envelopeHex), fromHex(request.signatureHex));
      if (overrides.prepare === 'wrong') body[0] ^= 1;
      return { topic: INFO.intentTopic, bodyHex: toHex(body), intentId: intentId(fromHex(request.envelopeHex)) };
    },
    submit: calls.submit,
  };
  return { api, calls };
}

function context(api: unknown, review = vi.fn(async () => {})): FlowContext {
  const credential = credentialFromAddress(fromHex(ACCOUNT.addressHex));
  const wallet = { key: 'test', name: 'Test', api: { signData: vi.fn() }, quirks: [],
    signingAddress: fromHex(ACCOUNT.addressHex), changeAddress: fromHex(ACCOUNT.addressHex) } as unknown as ConnectedWallet;
  return { config: { maxDepositFeeLovelace: '2000000' } as ClientConfig, api: api as FlowContext['api'], info: INFO,
    wallet, credential, account: credential, view: undefined, review };
}

async function session(): Promise<StoredSession> {
  const key = await generateSessionKey();
  return { id: 's', chainId: INFO.chainId, accountId: ACCOUNT.accountId, grantId: '77'.repeat(32),
    publicKeyHex: toHex(key.publicKey), privateKey: key.privateKey, notAfterMs: Date.now() + 60_000, createdAtMs: 0 };
}

const body = { asset: { policyId: '', assetName: '' }, toAccount: 'ab'.repeat(28), amount: '1000000' };

describe('the intent pipeline', () => {
  it('refuses to show or sign an intent the node encodes differently', async () => {
    const { api, calls } = fakeApi({ encode: 'wrong' });
    const ctx = context(api);
    await expect(transfer(ctx, { vaultId: ADA.vaultId, to: 'ab'.repeat(28), amount: '1' }))
      .rejects.toThrow(/encodes this intent differently/);
    expect(ctx.review).not.toHaveBeenCalled();
    expect(ctx.wallet.api.signData).not.toHaveBeenCalled();
    expect(calls.submit).not.toHaveBeenCalled();
  });

  it('pays with a session key without a review or a wallet prompt', async () => {
    const { api, calls } = fakeApi();
    const ctx = context(api);
    const submitted = await runIntent(ctx, 'TRANSFER', body, [], await session());
    expect(ctx.review).not.toHaveBeenCalled();
    expect(ctx.wallet.api.signData).not.toHaveBeenCalled();
    expect(calls.submit).toHaveBeenCalledWith(INFO.intentTopic, expect.stringMatching(/^[0-9a-f]+$/));
    expect(submitted.intentId).toMatch(/^[0-9a-f]{64}$/);
  });

  it('refuses to submit a prepared message that is not the signed intent', async () => {
    const { api, calls } = fakeApi({ prepare: 'wrong' });
    await expect(runIntent(context(api), 'TRANSFER', body, [], await session())).rejects.toThrow(/differs/);
    expect(calls.submit).not.toHaveBeenCalled();
  });

  it('stops at the review when the user cancels, before the wallet signs', async () => {
    const { api, calls } = fakeApi();
    const ctx = context(api, vi.fn(async () => { throw new Error('cancelled'); }));
    await expect(transfer(ctx, { vaultId: ADA.vaultId, to: 'ab'.repeat(28), amount: '2.5' })).rejects.toThrow('cancelled');
    const request = (ctx.review as ReturnType<typeof vi.fn>).mock.calls[0][0];
    expect(request.fields).toContainEqual(['Amount (base units)', '2500000']);
    expect(request.fields).toContainEqual(['To account', accountIdBech32(RECIPIENT, 0)]);
    expect(request.fields).toContainEqual(['To account (hex)', RECIPIENT]);
    expect(request.fields).toContainEqual(['Account', accountIdBech32(ACCOUNT.accountId, 0)]);
    expect(request.fields).toContainEqual(['Genesis id', INFO.intentDomain.genesisId]);
    expect(ctx.wallet.api.signData).not.toHaveBeenCalled();
    expect(calls.submit).not.toHaveBeenCalled();
  });

  it('pays an address\'s account, showing the address and the account (bech32 and hex) in the review', async () => {
    const { api } = fakeApi();
    const ctx = context(api, vi.fn(async () => { throw new Error('cancelled'); }));
    await expect(transfer(ctx, { vaultId: ADA.vaultId, to: OTHER_ADDRESS, amount: '1' })).rejects.toThrow('cancelled');
    const request = (ctx.review as ReturnType<typeof vi.fn>).mock.calls[0][0];
    expect(request.fields).toContainEqual(['To address (as entered)', OTHER_ADDRESS]);
    expect(request.fields).toContainEqual(['To account', accountIdBech32(OTHER_ACCOUNT, 0)]);
    expect(request.fields).toContainEqual(['To account (hex)', OTHER_ACCOUNT]);
    // The signed body names the account by its 28 bytes.
    expect(request.bytesHex).toContain(`581c${OTHER_ACCOUNT}`);
  });

  it('refuses an unregistered recipient, a rotated-away address and another network before anything is encoded', async () => {
    for (const [overrides, to, reason] of [
      [{ unregistered: RECIPIENT }, accountIdBech32(RECIPIENT, 0), /not registered/],
      [{ rotated: OTHER_ACCOUNT }, OTHER_ADDRESS, /no longer owns/],
      [{}, accountIdBech32(RECIPIENT, 1), /mainnet account id; this ledger is on testnet/],
      [{}, `${accountIdBech32(RECIPIENT, 0).slice(0, -1)}q`, /bad checksum/],
      [{}, accountIdBech32(ACCOUNT.accountId, 0), /cannot send to itself/],
    ] as const) {
      const { api, calls } = fakeApi(overrides);
      const encode = vi.spyOn(api, 'encodeIntent');
      const ctx = context(api);
      await expect(transfer(ctx, { vaultId: ADA.vaultId, to, amount: '1' })).rejects.toThrow(reason);
      expect(encode).not.toHaveBeenCalled();
      expect(ctx.review).not.toHaveBeenCalled();
      expect(calls.submit).not.toHaveBeenCalled();
    }
  });

  it('refuses a withdrawal to an address of the other network', async () => {
    const { api } = fakeApi();
    const mainnet = bech32Encode('addr', fromHex(`61${OTHER_KEY}`));
    await expect(withdraw(context(api), { vaultId: ADA.vaultId, amount: '5', all: false, lovelace: '0', to: mainnet },
      undefined)).rejects.toThrow('This is a mainnet address; this ledger is on testnet.');
  });

  it('refuses a token withdrawal whose min-ADA would leave it payable only by Exit', async () => {
    const { api } = fakeApi();
    const to = bech32Encode('addr_test', fromHex(`60${OTHER_KEY}`));
    const input = (lovelace: string) => ({ vaultId: USDM.vaultId, amount: '5', all: false, lovelace, to });
    const review = () => vi.fn(async () => { throw new Error('reviewed'); });
    const below = context(api, review());
    await expect(withdraw(below, input('1299999'), undefined))
      .rejects.toThrow('a USDM withdrawal needs at least 1.3 ADA of min-ADA credit');
    expect(below.review).not.toHaveBeenCalled();
    // At the threshold the withdrawal goes on to the review step.
    await expect(withdraw(context(api, review()), input('1300000'), undefined)).rejects.toThrow('reviewed');
    // A node that does not report the threshold leaves the check to the ledger.
    const older = { ...context(api, review()), info: { ...INFO, minQueuedVaultLovelace: undefined } };
    await expect(withdraw(older, input('0'), undefined)).rejects.toThrow('reviewed');
  });

  it('acts for another account given by its bech32 or hex id, on this network only', async () => {
    const credential = credentialFromAddress(fromHex(ACCOUNT.addressHex));
    const api = { account: vi.fn(async () => ({ registered: true, owner: { credentialKind: 'PAYMENT_KEY',
      keyHash: ACCOUNT.keyHash } })) } as unknown as PaymentsApi;
    expect((await chooseAccount(api, credential, accountIdBech32(RECIPIENT, 0), 0)).accountId).toBe(RECIPIENT);
    expect((await chooseAccount(api, credential, RECIPIENT, 0)).accountId).toBe(RECIPIENT);
    await expect(chooseAccount(api, credential, accountIdBech32(RECIPIENT, 1), 0)).rejects.toThrow(/mainnet account id/);
  });

  it('refuses to act for an account another credential owns', async () => {
    const { api } = fakeApi();
    const ctx = { ...context(api), view: { registered: true, owner: { credentialKind: 'PAYMENT_KEY', keyHash: '00'.repeat(28) } } } as FlowContext;
    await expect(runIntent(ctx, 'TRANSFER', body, [])).rejects.toThrow(/does not own/);
  });
});

describe('held deposits (ADR-065 D8, D9, D13)', () => {
  const cancelled = () => vi.fn(async () => { throw new Error('cancelled'); });
  const open = (api: unknown, review = cancelled()): FlowContext => ({ ...context(api, review), info: OPEN_INFO });

  it('claims a held deposit with one owner signature through the review, naming the deposit and its lane', async () => {
    const { api, calls } = fakeApi();
    const encode = vi.spyOn(api, 'encodeIntent');
    const ctx = open(api);
    await expect(claimDeposit(ctx, HELD_NEWT)).rejects.toThrow('cancelled');
    expect(encode.mock.calls[0][0]).toMatchObject({ action: 'CLAIM_DEPOSIT', body: { depositId: HELD_NEWT.depositId },
      authorizer: { kind: 'OWNER' } });
    const request = (ctx.review as ReturnType<typeof vi.fn>).mock.calls[0][0];
    expect(request.title).toBe('Claim held deposit');
    expect(request.fields).toContainEqual(['Deposit', '12.5 NEWT (policy e1e1e1…e1e1e1, governed @12)']);
    expect(request.fields).toContainEqual(['Asset id', `${'e1'.repeat(28)}.4e455754`]);
    expect(request.fields).toContainEqual(['Listing', 'open-vault lane, listed by governance at height 12']);
    expect(request.fields).toContainEqual(['Lane id', NEWT_LANE_ID]);
    expect(request.fields).toContainEqual(['Deposit id', HELD_NEWT.depositId]);
    expect(request.fields).toContainEqual(['L1 output', `${'c1'.repeat(32)}#0`]);
    expect(request.bytesHex).toContain('815820' + HELD_NEWT.depositId);
    expect(calls.submit).not.toHaveBeenCalled();
  });

  it('refuses a claim the ledger would reject, in exit mode, or under a lane id that is not the token\'s', async () => {
    for (const [ctxInfo, held, reason] of [
      [OPEN_INFO, HELD_UNLISTED, /LANE_NOT_LISTED/],
      [{ ...OPEN_INFO, exitMode: { frozen: true, proof: NEWT.proof } }, HELD_NEWT, /exit mode/],
      [OPEN_INFO, { ...HELD_NEWT, laneId: 'ab'.repeat(32) }, /lane id that is not this token/],
      // W1: the id signed must be the id of the output reviewed, and a record must be known.
      [OPEN_INFO, { ...HELD_NEWT, depositId: 'ab'.repeat(32) }, /not the id of the output shown/],
      [OPEN_INFO, { ...HELD_NEWT, deposit: { ...HELD_NEWT.deposit!, outputIndex: 3 } }, /not the id of the output/],
      [OPEN_INFO, { ...HELD_NEWT, deposit: null }, /record is not known/],
    ] as const) {
      const { api, calls } = fakeApi();
      const encode = vi.spyOn(api, 'encodeIntent');
      const ctx = { ...open(api), info: ctxInfo };
      await expect(claimDeposit(ctx, held)).rejects.toThrow(reason);
      expect(encode).not.toHaveBeenCalled();
      expect(ctx.review).not.toHaveBeenCalled();
      expect(calls.submit).not.toHaveBeenCalled();
    }
  });

  it('releases an unlisted token\'s deposit and shows the L1 refund as the next step', async () => {
    const { api } = fakeApi();
    const encode = vi.spyOn(api, 'encodeIntent');
    const ctx = open(api);
    await expect(releaseDeposit(ctx, HELD_UNLISTED)).rejects.toThrow('cancelled');
    expect(encode.mock.calls[0][0]).toMatchObject({ action: 'RELEASE_DEPOSIT', body: { depositId: HELD_UNLISTED.depositId } });
    const fields = (ctx.review as ReturnType<typeof vi.fn>).mock.calls[0][0].fields as [string, string][];
    expect(fields).toContainEqual(['Deposit', '25 base units of an unlisted token']);
    expect(fields).toContainEqual(['Listing', 'not listed']);
    expect(fields.find(([label]) => label === 'Next step')?.[1]).toMatch(/RefundReleased.*refund key/);
    await expect(releaseDeposit(ctx, { ...HELD_UNLISTED, release: { possible: false, blockedBy: ['NOT_RELEASABLE'] } }))
      .rejects.toThrow(/NOT_RELEASABLE/);
  });

  it('targets an unlisted wallet token at the open vault under its recomputed lane id, and says it is held', () => {
    const token = { policyId: 'e1'.repeat(28), assetName: '4e455754' };
    // NEWT is listed in OPEN_INFO; an unlisted token is any other.
    expect(() => unlistedTarget(OPEN_INFO, token)).toThrow(/in the registry/);
    const other = { policyId: 'e3'.repeat(28), assetName: '4f4e45' };
    const target = unlistedTarget(OPEN_INFO, other);
    expect(target.address).toBe(OPEN_ADDRESS);
    expect(target.kind).toBe('LANE');
    expect(target.status).toBe('UNLISTED');
    expect(heldNote(target)[0][1]).toMatch(/not listed: the deposit is held until governance lists it/);
    expect(() => unlistedTarget(INFO, other)).toThrow(/no open vault/);
    expect(heldNote(NEWT)).toEqual([]);
    expect(heldNote({ ...NEWT, creditBlockedBy: ['LANE_NOT_FUNDED'] })[0][1]).toMatch(/LANE_NOT_FUNDED/);
    expect(heldNote(USDM)).toEqual([]);
  });

  it('builds an unlisted token\'s deposit by asset and refuses one the node built for another lane', async () => {
    const other = { policyId: 'e3'.repeat(28), assetName: '4f4e45' };
    const build = vi.fn(async (request: Record<string, unknown>) => ({ unsignedTxCborHex: '80', transactionId: '00',
      fee: '0', outputIndex: 0, depositId: '00', quantity: '25', outputLovelace: '0', resolution: 'UNLISTED',
      vaultId: request.asset ? 'ab'.repeat(32) : '' }));
    const ctx = open({ buildDeposit: build });
    (ctx.wallet.api as unknown as { getUtxos: () => Promise<string[]> }).getUtxos = async () => ['00'];
    await expect(deposit(ctx, { vaultId: '', amount: '25', lovelace: '1500000', asset: other }))
      .rejects.toThrow(/built a deposit for .* rather than/);
    expect(build.mock.calls[0][0]).toMatchObject({ asset: other, quantity: '25', lovelace: '1500000' });
    expect(build.mock.calls[0][0]).not.toHaveProperty('vaultId');
    // With the right lane id the client goes on to decode the transaction itself (here: refuses the bogus bytes).
    build.mockImplementation(async () => ({ unsignedTxCborHex: '80', transactionId: '00', fee: '0', outputIndex: 0,
      depositId: '00', quantity: '25', outputLovelace: '0', resolution: 'UNLISTED',
      vaultId: unlistedTarget(OPEN_INFO, other).vaultId }));
    await expect(deposit(ctx, { vaultId: '', amount: '25', lovelace: '1500000', asset: other }))
      .rejects.toThrow(/refusing to sign the deposit/);
    expect(ctx.review).not.toHaveBeenCalled();
  });

  it('looks a deposit up under its dedicated vault and then its lane, or OpenVaultId for no single token', () => {
    expect(scopesOf(OPEN_INFO, { policyId: 'e1'.repeat(28), assetName: '4e455754' })).toEqual([NEWT_LANE_ID]);
    expect(scopesOf(OPEN_INFO, null)).toEqual([OPEN_VAULT_ID]);
    // W4: a dedicated asset sent to the open address is recorded under its lane id (DEDICATED_ASSET).
    const usdm = { policyId: USDM.asset.policyId, assetName: USDM.asset.assetName };
    expect(scopesOf(OPEN_INFO, usdm)).toEqual([USDM.vaultId, laneId(OPEN_DOMAIN_ID, usdm)]);
    expect(scopesOf({ ...OPEN_INFO, openVault: null }, usdm)).toEqual([USDM.vaultId]);
  });

  it('shows a looked-up record only when it is exactly the output entered, under the scope asked (W11, W27)', () => {
    const proofOf = { keyHex: depositKeyHex(HELD_NEWT.depositId), valueHex: 'bb', height: 9, proofPath: '' };
    const lookup = { found: true, depositId: HELD_NEWT.depositId, deposit: HELD_NEWT.deposit!,
      scope: { vaultId: NEWT_LANE_ID, kind: 'LANE' as const }, claim: HELD_NEWT.claim, release: HELD_NEWT.release,
      proof: proofOf, committed: { height: 9, stateRoot: '3d'.repeat(32) } };
    const outpoint = { txId: 'c1'.repeat(32), outputIndex: 0 };
    const newt = { policyId: 'e1'.repeat(28), assetName: '4e455754' };
    const held = heldFromLookup(OPEN_INFO, lookup, newt, outpoint, NEWT_LANE_ID);
    expect(held?.listed).toBe(true);
    expect(held?.lane?.ticker).toBe('NEWT');
    expect(held?.asset.unit).toBe('e1'.repeat(28) + '4e455754');
    expect(held?.scopeKind).toBe('LANE');
    expect(held?.committed?.height).toBe(9);
    // Anything not bound to the request is not shown: no throw, no partial render.
    for (const [bad, scope, entered] of [
      [lookup, NEWT_LANE_ID, { ...outpoint, outputIndex: 1 }],
      [{ ...lookup, depositId: 'ab'.repeat(32) }, NEWT_LANE_ID, outpoint],
      [lookup, OPEN_VAULT_ID, outpoint],
      [{ ...lookup, scope: { vaultId: OPEN_VAULT_ID, kind: 'OPEN_VAULT' as const } }, NEWT_LANE_ID, outpoint],
      [{ ...lookup, deposit: { ...HELD_NEWT.deposit!, vaultId: OPEN_VAULT_ID } }, NEWT_LANE_ID, outpoint],
      [{ ...lookup, deposit: { ...HELD_NEWT.deposit!, vaultId: undefined } }, NEWT_LANE_ID, outpoint],
      [{ ...lookup, proof: { ...proofOf, valueHex: null } }, NEWT_LANE_ID, outpoint],
      [{ ...lookup, proof: { ...proofOf, keyHex: 'aa' } }, NEWT_LANE_ID, outpoint],
    ] as const) {
      expect(heldFromLookup(OPEN_INFO, bad, newt, entered, scope)).toBeNull();
    }
    // The entered asset is kept: a lane of another token under the scope is refused, never adopted.
    expect(heldFromLookup(OPEN_INFO, lookup, { policyId: 'e3'.repeat(28), assetName: '' }, outpoint, NEWT_LANE_ID))
      .toBeNull();
    expect(heldFromLookup(OPEN_INFO, { found: true, depositId: HELD_NEWT.depositId }, newt, outpoint, NEWT_LANE_ID))
      .toBeNull();
  });

  it('says an unlisted token can never be claimed when every lane is taken (W16)', () => {
    const full = { ...OPEN_INFO, openVault: { ...OPEN_INFO.openVault!, laneCount: 64, maxLanes: 64 } };
    const target = unlistedTarget(full, { policyId: 'e3'.repeat(28), assetName: '' });
    expect(depositOutcome(full, target)).toEqual({ kind: 'NEVER', reasons: ['LANES_FULL'] });
    expect(heldNote(target, full)[0][1]).toMatch(/never claimed, on this chain/);
  });

  it('classifies a deposit as credited, held and claimable later, or never credited (W7)', () => {
    expect(depositOutcome(OPEN_INFO, USDM).kind).toBe('CREDITED');
    expect(depositOutcome(OPEN_INFO, NEWT).kind).toBe('CREDITED');
    expect(depositOutcome(OPEN_INFO, { ...NEWT, creditable: false, creditBlockedBy: ['NOT_ANCHORED'] }))
      .toEqual({ kind: 'HELD', reasons: ['NOT_ANCHORED'] });
    expect(depositOutcome(OPEN_INFO, { ...NEWT, creditable: false, creditBlockedBy: ['DEPOSITS_PAUSED'] }).kind)
      .toBe('NEVER');
    expect(depositOutcome(OPEN_INFO, unlistedTarget(OPEN_INFO, { policyId: 'e3'.repeat(28), assetName: '' })).kind)
      .toBe('HELD');
    // A CIP-113 policy can never be listed: an unlisted token under it is never credited.
    const cip113 = { ...OPEN_INFO, vaults: [...OPEN_INFO.vaults, { ...USDM, vaultId: '09'.repeat(32),
      asset: { policyId: 'e4'.repeat(28), assetName: '01', unit: 'e4'.repeat(28) + '01', ada: false },
      trustLabels: ['FEDERATED_COSIGNED_WITH_ESCAPE_HATCH', 'ISSUER_CONTROLLED'] }] };
    const sibling = unlistedTarget(cip113, { policyId: 'e4'.repeat(28), assetName: '02' });
    expect(depositOutcome(cip113, sibling)).toEqual({ kind: 'NEVER', reasons: ['CIP113_POLICY'] });
    expect(heldNote(sibling, cip113)[0][0]).toBe('Never credited');
    expect(depositOutcome({ ...OPEN_INFO, exitMode: { frozen: true, proof: NEWT.proof } }, USDM).kind).toBe('NEVER');
  });

  it('refuses to build an open-vault deposit whose refund address the vault cannot pay, or that is never credited',
    async () => {
      const build = vi.fn();
      const ctx = open({ buildDeposit: build });
      const other = { policyId: 'e3'.repeat(28), assetName: '4f4e45' };
      const mainnet = { ...ctx, wallet: { ...ctx.wallet, changeAddress: fromHex('61' + OTHER_KEY) } };
      await expect(deposit(mainnet, { vaultId: '', amount: '1', lovelace: '0', asset: other }))
        .rejects.toThrow(/cannot refund to this wallet/);
      const paused = { ...ctx, info: { ...OPEN_INFO, vaults: [{ ...NEWT, creditable: false,
        creditBlockedBy: ['DEPOSITS_PAUSED'] }] } };
      await expect(deposit(paused, { vaultId: NEWT.vaultId, amount: '1', lovelace: '0' }))
        .rejects.toThrow(/never credit this deposit/);
      expect(build).not.toHaveBeenCalled();
    });
});
