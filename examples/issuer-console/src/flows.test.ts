import { describe, expect, it, vi } from 'vitest';
import {
  accountStatus, assembleAndSubmit, compose, composeProblem, forcedTransferProblem, maxValidityMs, resolveAccount
} from './flows';
import { fromHex, toHex } from './lib/hex';
import { accountIdBech32 } from './lib/ids';
import { decodeBody, encodeBody, encodeCommand, ISSUER_TOPIC, type IssuerAction } from './lib/issuer';
import { issuerReceiptKeyHex, receiptState } from './lib/receipt';
import { addSignatures, thresholdProgress } from './lib/signing';
import { CONTROLS, INFO, USDM, W1, W2 } from './test/fixtures';
import { signDataWith } from './test/testWallet';
import { V } from './test/vectors';

const A = '11'.repeat(28);
const freeze: IssuerAction = { type: 'FREEZE_ACCOUNT', account: A, reasonHash: V.reasonHash };

/** A node whose encoder agrees with the console unless told otherwise. */
function node(wrong?: 'encode' | 'assemble') {
  return {
    encode: vi.fn(async (request: { vaultId: string; commandId: string; notAfterMs: number }) => {
      const action = freeze;
      const hex = toHex(encodeBody({ domainId: V.domainId, vaultId: request.vaultId, action,
        commandId: request.commandId, notAfterMs: BigInt(request.notAfterMs) }));
      return { vaultId: request.vaultId, commandId: request.commandId, action: {},
        bodyHex: wrong === 'encode' ? hex.slice(0, -2) + '00' : hex };
    }),
    assemble: vi.fn(async (request: { bodyHex: string; signatures: { coseSign1Hex: string; coseKeyHex: string }[] }) => {
      const keys = [W1.keyHash, W2.keyHash];
      const message = toHex(encodeCommand(fromHex(request.bodyHex), request.signatures.map((entry, i) =>
        ({ keyHash: keys[i], ...entry }))));
      return { topic: ISSUER_TOPIC, bodyHex: wrong === 'assemble' ? message + '00' : message, vaultId: V.vaultId,
        commandId: decodeBody(fromHex(request.bodyHex)).commandId, signers: keys, notAfterMs: 0 };
    }),
    submit: vi.fn(async () => ({ messageId: 'ab'.repeat(32) })),
  };
}

describe('composing a command', () => {
  it('encodes here, cross-checks the node, and binds a fresh command id and an expiry within the TTL', async () => {
    const api = node();
    const request = await compose(api, INFO, { vault: USDM, action: freeze, validityMs: 300_000,
      reasonText: 'case 42', shareReason: false }, 1_000_000);
    const body = decodeBody(fromHex(request.bodyHex));
    expect(body).toMatchObject({ domainId: V.domainId, vaultId: V.vaultId, notAfterMs: 1_300_000n, action: freeze });
    expect(request.commandId).toMatch(/^[0-9a-f]{64}$/);
    expect(api.encode.mock.calls[0][0]).toMatchObject({ commandId: request.commandId, notAfterMs: 1_300_000 });
    expect(request.reasonText).toBeUndefined();
    const again = await compose(api, INFO, { vault: USDM, action: freeze, validityMs: 300_000 });
    expect(again.commandId).not.toBe(request.commandId);
  });

  it('refuses to sign what the node encodes differently, or a validity beyond the TTL', async () => {
    await expect(compose(node('encode'), INFO, { vault: USDM, action: freeze, validityMs: 300_000 }))
      .rejects.toThrow(/encodes this command differently/);
    await expect(compose(node(), INFO, { vault: USDM, action: freeze, validityMs: 600_000 }))
      .rejects.toThrow(/validity/);
    expect(maxValidityMs(INFO)).toBe(570_000);
  });

  it('refuses, before signing, what the ledger would refuse for certain', () => {
    const relaxed = { ...USDM, controls: { ...CONTROLS, powers: ['FREEZE'] } };
    expect(composeProblem(INFO, relaxed, { type: 'PAUSE_TRANSFERS', paused: true, reasonHash: V.reasonHash }))
      .toMatch(/ISSUER_POWER_ABSENT/);
    expect(composeProblem(INFO, relaxed, { type: 'SET_ROLE', role: 'PAUSER', holder: null }))
      .toMatch(/ISSUER_POWER_ABSENT/);
    expect(composeProblem(INFO, USDM, { type: 'ROTATE_ADMIN', newAdmin: { threshold: 1, keys: [A] } }))
      .toMatch(/THRESHOLD_TOO_LOW/);
    expect(composeProblem(INFO, USDM, { type: 'SET_ROLE', role: 'FORCED_TRANSFER', holder: { threshold: 1,
      keys: [A] } })).toMatch(/THRESHOLD_TOO_LOW/);
    expect(composeProblem(INFO, relaxed, { type: 'ROTATE_ADMIN', newAdmin: { threshold: 1, keys: [A] } })).toBeNull();
    expect(composeProblem({ ...INFO, exitMode: { frozen: true } }, USDM, freeze)).toMatch(/EXIT_MODE/);
    expect(composeProblem(INFO, { ...USDM, controls: undefined }, freeze)).toMatch(/NO_CONTROLS/);
    expect(composeProblem(INFO, USDM, { type: 'FORCED_TRANSFER', from: A, to: A, amount: 1n,
      reasonHash: V.reasonHash })).toMatch(/SELF_TRANSFER/);
  });
});

describe('assembling and submitting', () => {
  async function ready() {
    const api = node();
    let request = await compose(api, INFO, { vault: USDM, action: freeze, validityMs: 300_000 });
    const body = fromHex(request.bodyHex);
    const entries = await Promise.all([W1, W2].map(async (key) => {
      const result = await signDataWith(key, body);
      return { keyHash: key.keyHash, coseSign1Hex: result.signature, coseKeyHex: result.key };
    }));
    request = (await addSignatures(request, entries)).request;
    return { api, request, progress: thresholdProgress(freeze, CONTROLS, [W1.keyHash, W2.keyHash]) };
  }

  it('submits the message the node assembled when it equals the local assembly', async () => {
    const { api, request, progress } = await ready();
    const submitted = await assembleAndSubmit(api, request, progress);
    expect(api.submit).toHaveBeenCalledWith(ISSUER_TOPIC, submitted.messageHex);
    expect(submitted.messageId).toBe('ab'.repeat(32));
  });

  it('refuses a differing assembly, a missing threshold and an expired command', async () => {
    const { request, progress } = await ready();
    const wrong = node('assemble');
    await expect(assembleAndSubmit(wrong, request, progress)).rejects.toThrow(/different message/);
    expect(wrong.submit).not.toHaveBeenCalled();
    await expect(assembleAndSubmit(node(), request, thresholdProgress(freeze, CONTROLS, [W1.keyHash])))
      .rejects.toThrow(/threshold/);
    await expect(assembleAndSubmit(node(), request, progress, request.notAfterMs + 1)).rejects.toThrow(/expired/);
  });
});

describe('the receipt and the accounts', () => {
  const view = (valueHex: string | null, key = issuerReceiptKeyHex(V.vaultId, V.commandId)) => ({ vaultId: V.vaultId,
    commandId: V.commandId, committed: { height: 9, stateRoot: '' }, found: !!valueHex,
    proof: { keyHex: key, valueHex, height: 9, proofPath: '' } });

  it('reads the outcome from the proven issuer receipt, and no receipt as final only after expiry', () => {
    expect(receiptState(view(V.issuerReceipt), V.vaultId, V.commandId, 0, 0))
      .toEqual({ state: 'rejected', code: 'RECIPIENT_FROZEN', height: 43 });
    expect(receiptState(view(V.issuerReceiptAccepted), V.vaultId, V.commandId, 0, 0))
      .toEqual({ state: 'accepted', height: 44 });
    expect(receiptState(view(null), V.vaultId, V.commandId, 1_000, 1_000).state).toBe('pending');
    expect(receiptState(view(null), V.vaultId, V.commandId, 1_000, 40_000).state).toBe('none');
    expect(receiptState(view(V.issuerReceipt, 'aa'), V.vaultId, V.commandId, 0, 0).state).toBe('inconsistent');
  });

  it('resolves an account id or an address, and pre-checks a forced transfer\'s accounts', () => {
    expect(resolveAccount(accountIdBech32(A, 0), 0)).toEqual({ accountId: A });
    expect(resolveAccount(A, 0)).toEqual({ accountId: A });
    expect(() => resolveAccount(accountIdBech32(A, 1), 0)).toThrow(/mainnet/);
    const from = accountStatus(V.vaultId, { accountId: A, committed: INFO.committed, registered: true,
      balances: [{ vaultId: V.vaultId, available: '100', decimals: 6, ticker: 'USDM' }] }, undefined);
    const to = (flags: { held?: boolean; frozen?: boolean }, registered = true) => accountStatus(V.vaultId,
      { accountId: A, committed: INFO.committed, registered, balances: [] },
      { accountId: A, committed: INFO.committed, held: !!flags.held, hold: null, assets: [{ vaultId: V.vaultId,
        ticker: 'USDM', frozen: !!flags.frozen, freeze: null, issuerPaused: false, canSend: true, canReceive: true }] });
    expect(forcedTransferProblem(50n, from, to({}))).toBeNull();
    expect(forcedTransferProblem(101n, from, to({}))).toBe('INSUFFICIENT_BALANCE');
    expect(forcedTransferProblem(1n, from, to({ frozen: true }))).toBe('RECIPIENT_FROZEN');
    expect(forcedTransferProblem(1n, from, to({ held: true }))).toBe('RECIPIENT_HELD');
    expect(forcedTransferProblem(1n, from, to({}, false))).toBe('UNKNOWN_RECIPIENT');
  });
});
