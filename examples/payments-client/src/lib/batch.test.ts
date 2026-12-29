import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import { RECEIPT_VECTORS } from '../test/receiptVectors';
import { batchLink, encodeBatchEnvelope, isComplete, openBatch, parseBatchLink, payerIndex, totalsOf } from './batch';
import { encode } from './cbor';
import { parseMessage } from './chain';
import { detachSignature } from './cose';
import { describeCode } from './errors';
import { decodeBatchBody, decodeMessage, GOVERNANCE_TOPIC, involves, receiptOutcome } from './explorer';
import { fromHex, toHex } from './hex';
import {
  batchBody, batchMessage, bodyFromJson, encodeEnvelope, intentId, ownerMessage, type Batch, type BatchSignature,
  type IntentDomain
} from './intents';
import { rowView } from './txrow';

/** The Java golden vectors: a swap signed by a wallet and a session key, with a third payment. */
const FILE = fileURLToPath(new URL(
  '../../../../ledgers/asset-payments/ledger/src/test/resources/asset-payments/intent-vectors-v1.json', import.meta.url));
const { domain, batch: vector } = JSON.parse(readFileSync(FILE, 'utf8')) as {
  domain: IntentDomain;
  batch: { request: { nonce: string; notAfterMs: number; body: Record<string, unknown> }; bodyHex: string;
    envelopeHex: string; intentId: string; coseSign1Hex: string; coseKeyHex: string; signatures: BatchSignature[];
    messageBodyHex: string };
};
const TOPIC = 'asset-payments.intents';
const PAGE = 'http://localhost/pay/index.html#/explorer';
const batch: Batch = decodeBatchBody(fromHex(vector.bodyHex));
const [alice, bob] = batch.payers.map((payer) => payer.accountId);
const carol = batch.legs[2].toAccount;
const shared = openBatch(fromHex(vector.envelopeHex), vector.signatures, domain);
const decode = (topic: string, body: Uint8Array) => decodeMessage(parseMessage({ height: 9, index: 0,
  messageId: 'ab'.repeat(32), topic, sender: 'cd'.repeat(32), senderSeq: 1, bodyHex: toHex(body) }), { intentTopic: TOPIC });

describe('batch bytes match the Java vectors', () => {
  it('encodes the body, envelope, intent id and message', () => {
    expect(toHex(bodyFromJson('TRANSFER_BATCH', vector.request.body))).toBe(vector.bodyHex);
    expect(toHex(batchBody(batch))).toBe(vector.bodyHex);
    const envelope = encodeBatchEnvelope(domain, batch, vector.request.nonce, vector.request.notAfterMs);
    expect(toHex(envelope)).toBe(vector.envelopeHex);
    expect(intentId(envelope)).toBe(vector.intentId);
    expect(toHex(batchMessage(envelope, vector.signatures))).toBe(vector.messageBodyHex);
  });

  it('takes the header, key and signature from a signData result', () => {
    expect(detachSignature(fromHex(vector.coseSign1Hex), fromHex(vector.coseKeyHex))).toEqual(vector.signatures[0]);
    expect(() => detachSignature(fromHex(vector.coseSign1Hex), fromHex('a0'))).toThrow(/no Ed25519/);
  });

  it('refuses what the ledger\'s codec refuses', () => {
    const [first, second] = batch.legs;
    expect(() => batchBody({ ...batch, legs: [first] })).toThrow(/2 to 64/);
    expect(() => batchBody({ ...batch, legs: [second, first] })).toThrow(/order/);
    expect(() => batchBody({ ...batch, legs: [first, first] })).toThrow(/every payer pays/);
    expect(() => batchBody({ payers: [batch.payers[0], batch.payers[0]], legs: [first, second] })).toThrow(/duplicate/);
    expect(() => batchBody({ ...batch, legs: [{ ...first, amount: 0n }, second] })).toThrow(/positive/);
  });
});

describe('a batch passed between its payers', () => {
  it('survives the link, complete or partly signed', () => {
    const link = batchLink(PAGE, shared);
    expect(link).toMatch(/^http:\/\/localhost\/pay\/index\.html#\/batch\?v=1&d=[A-Za-z0-9_-]+$/);
    expect(parseBatchLink(` ${link}\n`, domain)).toEqual(shared);
    expect(isComplete(shared)).toBe(true);
    const partly = { ...shared, signatures: [vector.signatures[0], null] };
    expect(parseBatchLink(batchLink(PAGE, partly), domain)).toEqual(partly);
    expect(isComplete(partly)).toBe(false);
  });

  it('refuses another chain, damaged links, wrong signature lists and other bytes than it shows', () => {
    expect(() => parseBatchLink(batchLink(PAGE, shared), { ...domain, genesisId: 'aa'.repeat(32) })).toThrow(/for chain/);
    expect(() => parseBatchLink('https://example.org/#/pay?v=1', domain)).toThrow(/not a batch/);
    expect(() => parseBatchLink(batchLink(PAGE, shared).slice(0, -9), domain)).toThrow(/damaged/);
    expect(() => parseBatchLink(batchLink(PAGE, { ...shared, signatures: [null] }), domain)).toThrow(/do not match/);
    const swapped = [...vector.signatures].reverse();
    expect(() => parseBatchLink(batchLink(PAGE, { ...shared, signatures: swapped }), domain)).toThrow(/do not match/);
    // An envelope that names another account than the first payer is not a batch the ledger accepts.
    const other = encodeEnvelope({ domain, action: 'TRANSFER_BATCH', accountId: bob, authorizer: { kind: 'OWNER' },
      nonce: vector.request.nonce, notAfterMs: vector.request.notAfterMs, body: fromHex(vector.bodyHex) });
    expect(() => openBatch(other, [null, null], domain)).toThrow(/form the ledger accepts/);
  });

  it('says what each account gives and gets', () => {
    const [usdm, ada] = [batch.legs[0].asset, batch.legs[1].asset];
    expect(totalsOf(batch, alice)).toEqual([{ asset: usdm, gives: 5_000_000n, gets: 0n },
      { asset: ada, gives: 1n, gets: 18446744073709551615n }]);
    expect(totalsOf(batch, carol)).toEqual([{ asset: ada, gives: 0n, gets: 1n }]);
    expect(totalsOf(batch, 'ee'.repeat(28))).toEqual([]);
    expect([payerIndex(batch, bob), payerIndex(batch, carol)]).toEqual([1, -1]);
  });
});

describe('batches in the explorer', () => {
  it('decodes a batch as one transaction in the history of every account it names', () => {
    const tx = decode(TOPIC, fromHex(vector.messageBodyHex));
    expect(tx).toMatchObject({ kind: 'batch', intentId: vector.intentId, from: alice, batch });
    expect(tx.error).toBeUndefined();
    expect([alice, bob, carol, 'ee'.repeat(28)].map((id) => involves(tx, id))).toEqual([true, true, true, false]);
    expect(rowView(tx, [])).toMatchObject({ title: 'Batch payment', to: { text: '3 payments' }, extra: 'with 1 more payer' });
  });

  it('does not show a batch in another message kind, or with signatures that do not fit, as one', () => {
    expect(decode(TOPIC, ownerMessage(fromHex(vector.coseSign1Hex), fromHex(vector.coseKeyHex))))
      .toMatchObject({ kind: 'unknown', error: 'a batch is signed only in message kind 3' });
    expect(decode(TOPIC, batchMessage(fromHex(vector.envelopeHex), [vector.signatures[0]])))
      .toMatchObject({ kind: 'unknown', error: 'the signatures do not match the payers' });
  });

  it('marks a copy decided in a later block as not executed, for a batch only (ADR-078 D10)', () => {
    const { intentId: id, receipt, response } = RECEIPT_VECTORS.receipts[0];
    const earlier = receiptOutcome(id, receipt.height - 1, response, RECEIPT_VECTORS.source, true);
    expect(earlier.state).toBe('skipped');
    expect(earlier.text).toContain(`Not executed; decided at height ${receipt.height}.`);
    expect(receiptOutcome(id, receipt.height - 1, response, RECEIPT_VECTORS.source).state).toBe('inconsistent');
    expect(receiptOutcome(id, receipt.height, response, RECEIPT_VECTORS.source, true).state).not.toBe('skipped');
  });

  it('names the refused payment, and reads a feature activation', () => {
    expect(describeCode('UNKNOWN_RECIPIENT#7')).toMatch(/^Payment 7 was refused, so nothing in the batch was paid\. .*not registered/);
    const tx = decode(GOVERNANCE_TOPIC, encode([1, 3, [10, 7, 500]]));
    expect(tx.governance).toEqual({ sequence: 3n, command: 'FEATURE_ACTIVATE', featureId: 7n, height: 500n });
    expect(rowView(tx, []).to?.text).toBe('feature 7 from height 500');
  });
});
