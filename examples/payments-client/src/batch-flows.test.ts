import { describe, expect, it, vi } from 'vitest';
import { buildBatch, signBatch, submitBatch, trackedBatch, type BatchLegInput, type FlowContext } from './flows';
import type { Info } from './lib/api';
import { fromHex, toHex } from './lib/hex';
import {
  batchMessage, bodyFromJson, credentialFromAddress, encodeEnvelope, intentId, type Batch, type BatchSignature
} from './lib/intents';
import { encodeBatchEnvelope } from './lib/batch';
import { generateSessionKey, type StoredSession } from './lib/session';
import { ACCOUNT, ADA, INFO } from './test/fixtures';

const RECIPIENT = 'ab'.repeat(28);
const OTHER = 'cd'.repeat(28);
const legs: BatchLegInput[] = [1, 2].map((n) => ({ from: '', to: RECIPIENT, vaultId: ADA.vaultId, amount: String(n) }));

/** A node that agrees with this client's encoder, reports the given validity and answers submissions as told. */
function node(options: { validUntilMs?: number; refuse?: string; info?: Info } = {}) {
  const info = options.info ?? INFO;
  const submit = vi.fn(async (_topic: string, _body: string) => ({ messageId: 'm' }));
  const committed = INFO.committed;
  const api = {
    chainId: info.chainId, submit,
    account: async (id: string) => ({ accountId: id, registered: true, committed }),
    accountControls: async (id: string) => ({ chainId: info.chainId, accountId: id, committed, held: false, hold: null,
      assets: [] }),
    accountKyc: async (id: string) => ({ accountId: id, committed, assets: [] }),
    encodeIntent: async (request: { nonce: string; notAfterMs: number; body: Record<string, unknown> }) => {
      const { payers } = request.body as unknown as Batch;
      const envelope = encodeEnvelope({ domain: info.intentDomain, action: 'TRANSFER_BATCH', ...payers[0],
        nonce: request.nonce, notAfterMs: request.notAfterMs, body: bodyFromJson('TRANSFER_BATCH', request.body) });
      return { envelopeHex: toHex(envelope), intentId: intentId(envelope) };
    },
    prepareBatch: vi.fn(async (request: { envelopeHex: string; signatures: (BatchSignature | null)[] }) => {
      if (options.refuse) throw new Error(options.refuse);
      const envelope = fromHex(request.envelopeHex);
      const complete = request.signatures.every((entry) => entry);
      return { topic: INFO.intentTopic, intentId: intentId(envelope), complete,
        validUntilMs: options.validUntilMs ?? Number.MAX_SAFE_INTEGER,
        ...(complete ? { bodyHex: toHex(batchMessage(envelope, request.signatures as BatchSignature[])) } : {}) };
    })
  };
  const credential = credentialFromAddress(fromHex(ACCOUNT.addressHex));
  const signData = vi.fn();
  const review = vi.fn(async () => {});
  const ctx = { config: {}, api, info, credential, account: credential, view: undefined, review,
    wallet: { api: { signData }, signingAddress: fromHex(ACCOUNT.addressHex) } } as unknown as FlowContext;
  return { ctx, submit, signData, review };
}

async function session(): Promise<StoredSession> {
  const key = await generateSessionKey();
  return { id: 's', chainId: INFO.chainId, accountId: ACCOUNT.accountId, grantId: '77'.repeat(32), notAfterMs: 0,
    publicKeyHex: toHex(key.publicKey), privateKey: key.privateKey, createdAtMs: 0 };
}

describe('batches', () => {
  it('submits the same bytes when the first answer is lost', async () => {
    const { ctx, submit } = node();
    const key = await session();
    const signed = await signBatch(ctx, await buildBatch(ctx, legs, key), key);
    submit.mockRejectedValueOnce(new Error('connection reset'));
    await expect(submitBatch(ctx, signed)).rejects.toThrow('connection reset');
    await submitBatch(ctx, signed);
    expect(submit).toHaveBeenCalledTimes(2);
    expect(submit.mock.calls[1]).toEqual(submit.mock.calls[0]);
  });

  it('follows a batch until its session ends, not until its own later expiry', async () => {
    const validUntilMs = Date.now() + 60_000;
    const { ctx } = node({ validUntilMs });
    const key = await session();
    const signed = await signBatch(ctx, await buildBatch(ctx, legs, key), key);
    expect(signed.notAfterMs).toBeGreaterThan(validUntilMs);
    vi.stubGlobal('window', { location: { href: 'http://localhost/' } });
    expect(trackedBatch(ctx, signed, true).notAfterMs).toBe(validUntilMs);
    vi.unstubAllGlobals();
  });

  it('asks for no signature when the ones collected so far do not count', async () => {
    const { ctx, review, signData } = node({ refuse: 'payer 0: not the owner' });
    await expect(signBatch(ctx, await buildBatch(ctx, legs))).rejects.toThrow('payer 0');
    expect(review).not.toHaveBeenCalled();
    expect(signData).not.toHaveBeenCalled();
  });

  it.each([10_000, 60_000, 90_000, 600_000])('stays within a maximum lifetime of %i ms', async (maxIntentTtlMs) => {
    const { ctx } = node({ info: { ...INFO, maxIntentTtlMs } });
    const swap = [legs[0], { ...legs[1], from: OTHER }];
    for (const inputs of [legs, swap]) {
      const start = Date.now();
      const built = await buildBatch(ctx, inputs);
      expect(built.notAfterMs - Date.now()).toBeLessThanOrEqual(Math.min(300_000, maxIntentTtlMs));
      expect(built.notAfterMs).toBeGreaterThan(start);
    }
  });

  it('encodes the largest batch, 64 payments by 16 wallets, whose message is over 8 KiB', () => {
    const batch: Batch = {
      payers: Array.from({ length: 16 }, (_, i) => ({ accountId: (i + 16).toString(16).repeat(28),
        authorizer: { kind: 'OWNER' } })),
      legs: Array.from({ length: 64 }, (_, i) => ({ payer: i % 16, toAccount: RECIPIENT, amount: 1_000_000n,
        asset: { policyId: '11'.repeat(28), assetName: '22'.repeat(32) } }))
    };
    const envelope = encodeBatchEnvelope(INFO.intentDomain, batch, '00'.repeat(16), Date.now());
    const signatures = batch.payers.map((): BatchSignature => ({ kind: 'OWNER', protectedHex: '00'.repeat(41),
      publicKeyHex: '00'.repeat(32), signatureHex: '00'.repeat(64) }));
    expect(batchMessage(envelope, signatures).length).toBeGreaterThan(8_192);
  });
});
