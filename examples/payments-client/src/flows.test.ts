import { describe, expect, it, vi } from 'vitest';
import {
  builtNotes, builtOutcome, checkedHeld, checkVerdict, chooseAccount, claimDeposit, deposit, findDeposit, readDeposit,
  releaseDeposit, runIntent,
  scopesOf, transfer, unlistedTarget, Unverified, validateRead, verifiedReceipt, withdraw, type FlowContext
} from './flows';
import { encode } from './lib/cbor';
import { describeCode } from './lib/errors';
import { receiptKeyHex } from './lib/explorer';
import { EXPIRY_GRACE_MS, intentState } from './state';
import { ApiError, type AssetInstructions, type DepositLookup, type PaymentsApi } from './lib/api';
import { bech32Encode } from './lib/bech32';
import { accountIdBech32 } from './lib/ids';
import type { ClientConfig } from './lib/config';
import { fromHex, toHex } from './lib/hex';
import { laneId } from './lib/lanes';
import { bodyFromJson, credentialFromAddress, encodeEnvelope, intentId, sessionMessage, type Action } from './lib/intents';
import { generateSessionKey, type StoredSession } from './lib/session';
import type { ConnectedWallet } from './lib/wallet';
import {
  ACCOUNT, ADA, HELD_NEWT, HELD_UNLISTED, INFO, NEWT, NEWT_LANE_ID, OPEN_ADDRESS, OPEN_DOMAIN_ID, OPEN_INFO,
  OPEN_VAULT_ID, proofEndpoint, provenRecord, USDM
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

  it('targets an unlisted wallet token at the open vault under its recomputed lane id', () => {
    const token = { policyId: 'e1'.repeat(28), assetName: '4e455754' };
    // NEWT is listed in OPEN_INFO; an unlisted token is any other.
    expect(() => unlistedTarget(OPEN_INFO, token)).toThrow(/in the registry/);
    const other = { policyId: 'e3'.repeat(28), assetName: '4f4e45' };
    const target = unlistedTarget(OPEN_INFO, other);
    expect(target.address).toBe(OPEN_ADDRESS);
    expect(target.kind).toBe('LANE');
    expect(target.status).toBe('UNLISTED');
    expect(() => unlistedTarget(INFO, other)).toThrow(/no open vault/);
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
    const right = { unsignedTxCborHex: '80', transactionId: '00', fee: '0', outputIndex: 0, depositId: '00',
      quantity: '25', outputLovelace: '0', resolution: 'UNLISTED', outcome: 'HELD', held: true,
      vaultId: unlistedTarget(OPEN_INFO, other).vaultId };
    build.mockImplementation(async () => right);
    await expect(deposit(ctx, { vaultId: '', amount: '25', lovelace: '1500000', asset: other }))
      .rejects.toThrow(/refusing to sign the deposit/);
    expect(ctx.review).not.toHaveBeenCalled();
    // W61: an outcome the builder cannot give, or a contradictory one, stops the flow before review or signing.
    for (const bad of [{ outcome: 'NEVER_CREDITED', held: false }, { outcome: 'CREDITED_IF_FITS', held: false },
      { outcome: 'HELD', held: false }, { outcome: 'CREDITED', held: true }, { outcome: undefined, held: undefined },
      { outcome: 'MAYBE', held: false }, { resolution: 'LANE' }, { resolution: 'DEDICATED' }]) {
      build.mockImplementation(async () => ({ ...right, ...bad }) as typeof right);
      await expect(deposit(ctx, { vaultId: '', amount: '25', lovelace: '1500000', asset: other }))
        .rejects.toThrow(/not one this client can sign for|for a UNLISTED target/);
    }
    expect(ctx.review).not.toHaveBeenCalled();
  });

  it('accepts a claim\'s receipt only as its own: key, decoded intent and action, verified (W63)', async () => {
    const intent = '5a'.repeat(32);
    const other = '5b'.repeat(32);
    const receiptValue = (id: string, action: string, outcome = 0) => toHex(encode([1, fromHex(id),
      fromHex(ACCOUNT.accountId), action, [], 0, outcome, '', 9]));
    const view = (id: string, valueHex: string | null, extra: Record<string, unknown> = {}) => ({
      intentId: intent, committed: { height: 9, stateRoot: '3c'.repeat(32) }, found: valueHex !== null,
      proof: { keyHex: receiptKeyHex(id), valueHex, height: 9, proofPath: '' },
      ...(valueHex ? { receipt: { accountId: ACCOUNT.accountId, action: 'CLAIM_DEPOSIT', amount: '0',
        outcome: 'ACCEPTED', reason: '', height: 9 } } : {}), ...extra });
    const node = (answer: unknown, refuse = false) => ({ receipt: vi.fn(async () => answer),
      proof: vi.fn(proofEndpoint(refuse)) }) as unknown as PaymentsApi;
    const good = view(intent, receiptValue(intent, 'CLAIM_DEPOSIT'));
    const accepted = await verifiedReceipt(node(good), intent, 'CLAIM_DEPOSIT');
    expect(accepted.receipt?.outcome).toBe('ACCEPTED');
    expect(accepted.receipt?.height).toBe(9);
    expect((await verifiedReceipt(node(view(intent, null)), intent, 'CLAIM_DEPOSIT')).found).toBe(false);
    // A29: "no receipt" only as a verified absence.
    await expect(verifiedReceipt(node(view(intent, null), true), intent, 'CLAIM_DEPOSIT'))
      .rejects.toBeInstanceOf(Unverified);
    for (const [answer, refuse] of [
      [view(other, receiptValue(other, 'CLAIM_DEPOSIT')), false],
      [view(intent, receiptValue(other, 'CLAIM_DEPOSIT')), false],
      [view(intent, receiptValue(intent, 'RELEASE_DEPOSIT')), false],
      [view(intent, receiptValue(intent, 'CLAIM_DEPOSIT', 1)), false],
      [{ ...good, proof: { ...good.proof, height: 8 } }, false],
      [{ ...good, intentId: other }, false],
      [{ ...view(intent, null), receipt: good.receipt }, false],
      [good, true],
    ] as const) {
      await expect(verifiedReceipt(node(answer, refuse), intent, 'CLAIM_DEPOSIT')).rejects.toBeInstanceOf(Unverified);
    }
  });

  it('states reasons as facts: no claim, release or refund advice in a reason\'s text (W64)', () => {
    for (const code of ['PENDING_LISTING', 'RELEASED', 'NOT_A_TOKEN', 'DEDICATED_ASSET', 'LANE_NOT_LISTED',
      'LANE_NOT_FUNDED', 'NEVER_CREDITED', 'MIXED_ASSETS', 'UNKNOWN_BENEFICIARY']) {
      expect(describeCode(code)).toBeTruthy();
      expect(describeCode(code)).not.toMatch(/\b(claim|release it|refund|top it up|must)\b/i);
    }
  });

  it('takes only the amount-aware builder\'s exact CREDITED as credited at admission, and HELD as held (W61)', () => {
    const dedicated = USDM;
    expect(builtOutcome({ outcome: 'CREDITED', held: false, resolution: 'DEDICATED' }, dedicated)).toBe('CREDITED');
    expect(() => builtOutcome({ outcome: 'HELD', held: true, resolution: 'DEDICATED' }, dedicated)).toThrow();
    expect(() => builtOutcome({ outcome: 'CREDITED_IF_FITS', held: false, resolution: 'DEDICATED' }, dedicated))
      .toThrow();
    expect(builtOutcome({ outcome: 'HELD', held: true, resolution: 'LANE' }, NEWT)).toBe('HELD');
    expect(builtOutcome({ outcome: 'CREDITED', held: false, resolution: 'LANE' }, NEWT)).toBe('CREDITED');
    expect(() => builtOutcome({ outcome: 'CREDITED', held: false, resolution: 'UNLISTED' }, NEWT)).toThrow();
    expect(builtNotes({ outcome: 'HELD', held: true })[0][1]).not.toMatch(/claim|release|refund/i);
  });

  it('looks a deposit up under its dedicated vault and then its lane, or OpenVaultId for no single token', () => {
    expect(scopesOf(OPEN_INFO, { policyId: 'e1'.repeat(28), assetName: '4e455754' })).toEqual([NEWT_LANE_ID]);
    expect(scopesOf(OPEN_INFO, null)).toEqual([OPEN_VAULT_ID]);
    // W4: a dedicated asset sent to the open address is recorded under its lane id (DEDICATED_ASSET).
    const usdm = { policyId: USDM.asset.policyId, assetName: USDM.asset.assetName };
    expect(scopesOf(OPEN_INFO, usdm)).toEqual([USDM.vaultId, laneId(OPEN_DOMAIN_ID, usdm)]);
    expect(scopesOf({ ...OPEN_INFO, openVault: null }, usdm)).toEqual([USDM.vaultId]);
  });

  const outpoint = { txId: 'c1'.repeat(32), outputIndex: 0 };
  const newt = { policyId: 'e1'.repeat(28), assetName: '4e455754' };
  const request = { scope: NEWT_LANE_ID, ...outpoint, asset: newt };
  const at = { height: 7, stateRoot: '3c'.repeat(32) };
  const good: DepositLookup = { found: true, depositId: HELD_NEWT.depositId, deposit: HELD_NEWT.deposit!,
    scope: { vaultId: NEWT_LANE_ID, kind: 'LANE' }, claim: HELD_NEWT.claim, release: HELD_NEWT.release,
    proof: HELD_NEWT.proof, recovery: HELD_NEWT.recovery, committed: at };
  const proving = (refuse = false) => ({ proof: vi.fn(proofEndpoint(refuse)) }) as unknown as PaymentsApi;

  it('accepts a record only once its inclusion proof verifies at the answer\'s committed point (W46, W47)',
    async () => {
      const api = proving();
      const read = await validateRead(api, OPEN_INFO, request, good);
      expect(read.kind).toBe('record');
      const held = read.kind === 'record' ? read.held : null;
      expect(held?.listed).toBe(true);
      expect(held?.lane?.ticker).toBe('NEWT');
      expect(held?.deposit?.registeredQuantity).toBe('1250');
      expect(held?.deposit?.slot).toBe(1000);
      expect(held?.recovery?.options[0].action).toBe('CLAIM_DEPOSIT');
      // The proof was checked automatically, for this key and value at this height and root.
      expect((api.proof as ReturnType<typeof vi.fn>).mock.calls[0][0]).toEqual({ keyHex: HELD_NEWT.proof.keyHex,
        valueHex: HELD_NEWT.proof.valueHex, height: 7, stateRoot: at.stateRoot });
      // A verifier that refuses, or a proof at another height than the answer's point: not shown.
      await expect(validateRead(proving(true), OPEN_INFO, request, good)).rejects.toBeInstanceOf(Unverified);
      await expect(validateRead(api, OPEN_INFO, request, { ...good, committed: { ...at, height: 8 } }))
        .rejects.toBeInstanceOf(Unverified);
    });

  it('shows only the decoded record, bound to the request: id, vault, outpoint, shape and slot (W11, W35, W46)',
    async () => {
      const api = proving();
      const released = provenRecord(HELD_NEWT.depositId, NEWT_LANE_ID, 0, 'UNCREDITED', 'RELEASED', '1250');
      const truncated = { ...HELD_NEWT.proof, valueHex: HELD_NEWT.proof.valueHex!.slice(0, -2) };
      for (const [bad, req] of [
        [good, { ...request, outputIndex: 1 }],
        [{ ...good, depositId: 'ab'.repeat(32) }, request],
        [good, { ...request, scope: OPEN_VAULT_ID }],
        [{ ...good, scope: { vaultId: OPEN_VAULT_ID, kind: 'OPEN_VAULT' as const } }, request],
        [{ ...good, deposit: { ...HELD_NEWT.deposit!, vaultId: undefined } }, request],
        [{ ...good, deposit: { ...HELD_NEWT.deposit!, reason: 'RELEASED' } }, request],
        [{ ...good, deposit: { ...HELD_NEWT.deposit!, slot: 1001 } }, request],
        [{ ...good, deposit: { ...HELD_NEWT.deposit!, shape: 'CONTINUATION' } }, request],
        [{ ...good, deposit: { ...HELD_NEWT.deposit!, registeredQuantity: '9999' } }, request],
        [{ ...good, proof: released.proof }, request],
        [{ ...good, proof: truncated }, request],
        [{ ...good, proof: { ...HELD_NEWT.proof, valueHex: null } }, request],
        [{ ...good, proof: { ...HELD_NEWT.proof, valueHex: 'bb' } }, request],
        [{ ...good, proof: { ...HELD_NEWT.proof, keyHex: 'aa' } }, request],
        [{ ...good, committed: undefined }, request],
        // W49: the lane under this scope is another token than the one entered.
        [good, { ...request, asset: { policyId: 'e3'.repeat(28), assetName: '' } }],
      ] as const) {
        await expect(validateRead(api, OPEN_INFO, req, bad as DepositLookup)).rejects.toBeInstanceOf(Unverified);
      }
    });

  it('decodes a record\'s shape and refuses a record that is not a deposit output', async () => {
    // The same record with shape LANE_CONTINUATION (5) instead of DEPOSIT (0): slot 1000, height 9, then the shape.
    const record = provenRecord(HELD_NEWT.depositId, NEWT_LANE_ID, 0, 'UNCREDITED', 'PENDING_LISTING', '1250');
    const hex = record.proof.valueHex;
    const at = hex.indexOf('1903e80900');
    expect(at).toBeGreaterThan(0);
    const continuation = hex.slice(0, at) + '1903e80905' + hex.slice(at + 10);
    await expect(validateRead(proving(), OPEN_INFO, request, { ...good,
      deposit: { ...HELD_NEWT.deposit!, shape: 'LANE_CONTINUATION' },
      proof: { ...HELD_NEWT.proof, valueHex: continuation } })).rejects.toThrow(/not the record of this output/);
  });

  it('counts a negative answer as a miss only with a verified exclusion proof of this key at the info\'s point '
    + '(W36, W46, W55, W56)', async () => {
    const api = proving();
    const miss = { found: false, scope: { vaultId: NEWT_LANE_ID, kind: 'LANE' as const },
      depositId: HELD_NEWT.depositId, committed: at,
      proof: { keyHex: HELD_NEWT.proof.keyHex, valueHex: null, height: 7, proofPath: '' } };
    expect((await validateRead(api, OPEN_INFO, request, miss)).kind).toBe('miss');
    for (const bad of [{ ...miss, deposit: HELD_NEWT.deposit }, { ...miss, proof: { ...miss.proof, valueHex: 'bb' } },
      { ...miss, proof: { ...miss.proof, keyHex: 'aa'.repeat(32) } }, { ...miss, depositId: 'ab'.repeat(32) },
      { ...miss, found: true }, { ...miss, committed: undefined }, { ...miss, proof: undefined },
      { ...miss, proof: { ...miss.proof, height: 6 } },
      // Older than the chain info shown, or another root at its height: not a miss there.
      { ...miss, committed: { height: 6, stateRoot: '3d'.repeat(32) }, proof: { ...miss.proof, height: 6 } },
      { ...miss, committed: { ...at, stateRoot: '3d'.repeat(32) } }]) {
      await expect(validateRead(api, OPEN_INFO, request, bad as DepositLookup)).rejects.toBeInstanceOf(Unverified);
    }
    await expect(validateRead(proving(true), OPEN_INFO, request, miss)).rejects.toBeInstanceOf(Unverified);
    // A30: a proved miss after the info's point holds too.
    const later = { height: 8, stateRoot: '3d'.repeat(32) };
    expect(await validateRead(api, OPEN_INFO, request, { ...miss, committed: later,
      proof: { ...miss.proof, height: 8 } })).toEqual({ kind: 'miss', committed: later });
    const body = { scope: { vaultId: NEWT_LANE_ID }, depositId: HELD_NEWT.depositId, committed: at,
      proof: miss.proof };
    expect(await validateRead(api, OPEN_INFO, request, 'not-found', body)).toEqual({ kind: 'miss', committed: at });
    for (const bad of [{ ...body, depositId: 'ab'.repeat(32) }, { ...body, proof: undefined },
      { ...body, committed: undefined }, { ...body, proof: { ...miss.proof, valueHex: 'bb' } }]) {
      await expect(validateRead(api, OPEN_INFO, request, 'not-found', bad)).rejects.toBeInstanceOf(Unverified);
    }
  });

  it('forwards the entered unit on every read and scans scopes until a record, stopping at anything unverified '
    + '(W36, W50)', async () => {
    const deposit = vi.fn(async (scope: string, _txId?: string, _index?: number, _unit?: string) => {
      if (scope === USDM.vaultId) {
        const id = (await import('./lib/lanes')).depositId(scope, outpoint.txId, 0);
        throw new ApiError(404, 'UNKNOWN_VAULT', 'no', { scope: { vaultId: scope }, depositId: id, committed: at,
          proof: { keyHex: (await import('./lib/explorer')).depositKeyHex(id), valueHex: null, height: 7,
            proofPath: '' } });
      }
      return { ...good, scope: { vaultId: scope, kind: 'LANE' as const } };
    });
    const api = { ...proving(), deposit } as unknown as PaymentsApi;
    const usdm = { policyId: USDM.asset.policyId, assetName: USDM.asset.assetName };
    const lane = laneId(OPEN_DOMAIN_ID, usdm);
    // The lane read answers NEWT's record: bound to another scope, so unverified, never a miss.
    await expect(findDeposit(api, OPEN_INFO, [USDM.vaultId, lane], outpoint.txId, 0, usdm))
      .rejects.toBeInstanceOf(Unverified);
    expect(deposit.mock.calls.map((call) => call[3])).toEqual([USDM.asset.policyId + USDM.asset.assetName,
      USDM.asset.policyId + USDM.asset.assetName]);
    deposit.mockClear();
    expect((await readDeposit(api, OPEN_INFO, request)).kind).toBe('record');
    expect(deposit.mock.calls[0]).toEqual([NEWT_LANE_ID, outpoint.txId, 0, 'e1'.repeat(28) + '4e455754']);
    // A failed read is an error, never a miss (A22).
    deposit.mockRejectedValueOnce(new Error('connection reset'));
    await expect(readDeposit(api, OPEN_INFO, request)).rejects.toThrow('connection reset');
  });

  it('checks a held-index entry against its proof and refuses a lane object the chain info does not show (W49)', () => {
    expect(checkedHeld(OPEN_INFO, HELD_NEWT)?.deposit?.status).toBe('UNCREDITED');
    expect(checkedHeld(OPEN_INFO, HELD_NEWT)?.lane?.ticker).toBe('NEWT');
    expect(checkedHeld(OPEN_INFO, { ...HELD_NEWT, deposit: { ...HELD_NEWT.deposit!, status: 'CREDITED' } }))
      .toBeNull();
    expect(checkedHeld(OPEN_INFO, { ...HELD_NEWT, lane: { ...HELD_NEWT.lane!, ticker: 'FAKE' } })).toBeNull();
    expect(checkedHeld(OPEN_INFO, { ...HELD_NEWT, lane: { ...HELD_NEWT.lane!, decimals: 6 } })).toBeNull();
    expect(checkedHeld(OPEN_INFO, { ...HELD_UNLISTED, lane: HELD_NEWT.lane })).toBeNull();
    // An unlisted entry whose token the chain info now lists under its lane id takes the info's lane.
    expect(checkedHeld(OPEN_INFO, { ...HELD_NEWT, lane: null, listed: false })?.lane?.ticker).toBe('NEWT');
  });

  it('accepts a deposit verdict only for the target asked, at the chain info\'s point, with a known outcome (W54)',
    () => {
      const instructions = { vaultId: NEWT_LANE_ID, resolution: 'LANE', outcome: 'CREDITED_IF_FITS', held: false,
        committed: OPEN_INFO.committed, warnings: [], datumHex: '', vaultAddress: '' } as AssetInstructions;
      expect(checkVerdict({ instructions }, NEWT_LANE_ID, OPEN_INFO)).toEqual({ instructions });
      for (const bad of [{ ...instructions, vaultId: OPEN_VAULT_ID }, { ...instructions, outcome: 'MAYBE' },
        { ...instructions, resolution: 'ELSEWHERE' }, { ...instructions, held: true },
        { ...instructions, committed: { ...OPEN_INFO.committed, height: 6 } },
        { ...instructions, committed: undefined }]) {
        expect(() => checkVerdict({ instructions: bad as AssetInstructions }, NEWT_LANE_ID, OPEN_INFO))
          .toThrow(Unverified);
      }
      const refusal = (code: string, extra: Record<string, unknown> = {}) => ({ refused: new ApiError(409, code, 'no',
        { error: code, vaultId: NEWT_LANE_ID, committed: OPEN_INFO.committed, ...extra }) });
      expect('refused' in checkVerdict(refusal('NEVER_CREDITED'), NEWT_LANE_ID, OPEN_INFO)).toBe(true);
      expect(() => checkVerdict(refusal('SOMETHING_ELSE'), NEWT_LANE_ID, OPEN_INFO)).toThrow(Unverified);
      expect(() => checkVerdict(refusal('NEVER_CREDITED', { vaultId: OPEN_VAULT_ID }), NEWT_LANE_ID, OPEN_INFO))
        .toThrow(Unverified);
      expect(() => checkVerdict(refusal('EXIT_MODE', { committed: undefined }), NEWT_LANE_ID, OPEN_INFO))
        .toThrow(Unverified);
    });

  it('refuses to build an open-vault deposit whose refund address the vault cannot pay',
    async () => {
      const build = vi.fn();
      const ctx = open({ buildDeposit: build });
      const other = { policyId: 'e3'.repeat(28), assetName: '4f4e45' };
      const mainnet = { ...ctx, wallet: { ...ctx.wallet, changeAddress: fromHex('61' + OTHER_KEY) } };
      await expect(deposit(mainnet, { vaultId: '', amount: '1', lovelace: '0', asset: other }))
        .rejects.toThrow(/cannot refund to this wallet/);
      expect(build).not.toHaveBeenCalled();
    });
});

describe('intent state from its verified receipt read (A29)', () => {
  const item = { intentId: '5a'.repeat(32), action: 'CLAIM_DEPOSIT' as const, title: 't', fields: [],
    notAfterMs: 1_000, kind: 'intent' as const, id: 'i', createdAtMs: 0 };
  const absence = { intentId: item.intentId, committed: { height: 9, stateRoot: '3c'.repeat(32) }, found: false,
    proof: { keyHex: receiptKeyHex(item.intentId), valueHex: null, height: 9, proofPath: '' } };
  const late = 1_000 + EXPIRY_GRACE_MS + 1;

  it('is expired only on a verified absence read after expiry and grace; a failed check is unavailable', () => {
    expect(intentState(item, { data: absence, dataUpdatedAt: late }, late + 1).state).toBe('expired');
    // An absence read before the deadline proves nothing about after it.
    expect(intentState(item, { data: absence, dataUpdatedAt: 500 }, late + 1).state).toBe('pending');
    // Nothing verified yet, or the check failing: never expired.
    expect(intentState(item, {}, late + 1).state).toBe('pending');
    expect(intentState(item, { isError: true }, late + 1).state).toBe('unavailable');
    expect(intentState(item, { data: absence, isError: true, dataUpdatedAt: late }, late + 1).state)
      .toBe('unavailable');
  });
});
