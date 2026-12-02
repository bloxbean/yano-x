import { describe, expect, it } from 'vitest';
import { RECEIPT_VECTORS as V } from '../test/receiptVectors';
import { ApiError, type ReceiptView } from './api';
import { fromHex } from './hex';
import { checkReceipt, decodeReceiptBody, notIndexedText, receiptBundle, receiptErrorText, receiptSource,
  rootText, verifyReceiptBundle, type ReceiptProofBundle } from './receipts';

const clone = <T>(value: T): T => JSON.parse(JSON.stringify(value)) as T;
const entry = (i: number) => V.receipts[i];
const flipLast = (hex: string): string =>
  hex.slice(0, -2) + (parseInt(hex.slice(-2), 16) ^ 1).toString(16).padStart(2, '0');

describe('receipts (ADR-059 D14)', () => {
  it('shows the verified body of every receipt, anchored, never claiming an L1 check', () => {
    for (const e of V.receipts) {
      const check = checkReceipt(e.intentId, V.source, e.response);
      expect(check.ok, check.text).toBe(true);
      if (!check.ok) continue;
      expect(check.receipt.intentId).toBe(e.receipt.intentId);
      expect(check.receipt.outcome).toBe(e.receipt.outcome);
      expect(check.receipt.reason).toBe(e.receipt.reason);
      expect(check.receipt.amount.toString()).toBe(e.receipt.amount);
      expect(check.receipt.assetUnit).toBe(e.receipt.assetUnit);
      expect(check.receipt.height).toBe(e.receipt.height);
      expect(check.root.kind).toBe('anchored');
      expect(check.l1Checked).toBe(false);
      expect(rootText(check.root)).toMatch(/does not read L1/);
    }
    expect(V.receipts.some((e) => e.receipt.outcome === 'REJECTED')).toBe(true);
  });

  it('binds the expected source from the chain, not the answer', () => {
    expect(receiptSource({})).toBe('asset-payments');
    expect(receiptSource({ componentId: 'payments' })).toBe('payments');
    const e = entry(0);
    expect(checkReceipt(e.intentId, 'payments', e.response).ok).toBe(false);
    const relabelled = clone(e.response);
    relabelled.source = 'payments';
    expect(checkReceipt(e.intentId, 'payments', relabelled).ok).toBe(false);
  });

  it('refuses another intent, a disagreeing view, and a root the answer does not name', () => {
    const e = entry(1);
    expect(checkReceipt(entry(2).intentId, V.source, e.response).text).toMatch(/another intent/);
    const shown = clone(e.response);
    shown.receipt!.outcome = 'REJECTED';
    shown.receipt!.reason = 'INSUFFICIENT_BALANCE';
    expect(checkReceipt(e.intentId, V.source, shown).text).toMatch(/disagree/);
    const moved = clone(e.response);
    moved.root!.stateRoot = 'ff'.repeat(32);
    moved.root!.anchor!.stateRoot = 'ff'.repeat(32);
    expect(checkReceipt(e.intentId, V.source, moved).ok).toBe(false);
    const anchor = clone(e.response);
    anchor.root!.anchor!.stateRoot = 'ee'.repeat(32);
    expect(checkReceipt(e.intentId, V.source, anchor).text).toMatch(/anchor reference/);
    const committed = clone(e.response);
    committed.root = { kind: 'committed', label: 'committed, not anchored', height: committed.root!.height,
      stateRoot: committed.root!.stateRoot };
    const relabel = checkReceipt(e.intentId, V.source, committed);
    expect(relabel.ok && relabel.root.kind).toBe('committed');
    expect(relabel.ok && rootText(relabel.root)).toMatch(/committed, not anchored/);
  });

  it('refuses each tampered proof field', () => {
    const e = entry(4);
    for (const change of [
      (p: NonNullable<ReceiptView['proof']>) => { p.count += 1; },
      (p: NonNullable<ReceiptView['proof']>) => { p.recordCborHex = flipLast(p.recordCborHex); },
      (p: NonNullable<ReceiptView['proof']>) => { p.stateProofWireHex = flipLast(p.stateProofWireHex); },
      (p: NonNullable<ReceiptView['proof']>) => { p.merklePath = p.merklePath.slice(1); },
    ]) {
      const view = clone(e.response);
      change(view.proof!);
      expect(checkReceipt(e.intentId, V.source, view).ok).toBe(false);
    }
  });

  it('refuses a record whose inner intent differs from its lookup key', () => {
    const m = V.innerMismatch;
    const view = { intentId: m.intentId, found: true, source: V.source, committed: { height: 4,
      stateRoot: m.trustedRoot }, root: { kind: 'committed', label: '', height: m.proof.stateHeight,
      stateRoot: m.trustedRoot }, proof: m.proof } as ReceiptView;
    const check = checkReceipt(m.intentId, V.source, view);
    expect(check.ok).toBe(false);
    expect(check.text).toMatch(/another intent's receipt/);
  });

  it('decodes the ReceiptV1 body strictly', () => {
    const body = decodeReceiptBody(fromHex(entry(5).bodyHex));
    expect(body.outcome).toBe('REJECTED');
    expect(body.reason).not.toBe('');
    expect(() => decodeReceiptBody(fromHex(`${entry(5).bodyHex}00`))).toThrow();
  });

  it('explains NOT_INDEXED and the error statuses', () => {
    expect(V.notIndexed.status).toBe('NOT_INDEXED');
    expect(notIndexedText(V.notIndexed)).toMatch(/not proof that none exists/);
    expect(notIndexedText(V.notIndexed)).toMatch(/not executed/);
    expect(notIndexedText({ ...V.notIndexed, used: true })).toMatch(/was decided/);
    for (const code of ['PRUNED', 'STATE_PRUNED', 'NO_ROOT', 'NOT_IN_ROOT', 'INTEGRITY']) {
      expect(receiptErrorText(new ApiError(code === 'INTEGRITY' ? 500 : 410, code, 'x'))).toMatch(new RegExp(`^${code}`));
    }
    expect(receiptErrorText(new Error('down'))).toMatch(/down/);
  });

  it('saves a proof that verifies against its own anchor, and nothing else', () => {
    const e = entry(3);
    const check = checkReceipt(e.intentId, V.source, e.response);
    if (!check.ok) throw new Error(check.text);
    const bundle: ReceiptProofBundle = JSON.parse(JSON.stringify(receiptBundle(V.chainId, V.source, e.response,
      check)));
    expect(JSON.stringify(bundle)).not.toMatch(/seed|signingKey|apiKey|privateKey/i);
    const again = verifyReceiptBundle(bundle, { chainId: V.chainId, source: V.source });
    expect(again.ok, again.text).toBe(true);
    expect(again.ok && again.receipt.outcome).toBe('ACCEPTED');
    expect(verifyReceiptBundle(bundle, { chainId: 'other' }).ok).toBe(false);
    expect(verifyReceiptBundle({ ...bundle, proof: { ...bundle.proof, ordinal: bundle.proof.ordinal + 1 } }).ok)
      .toBe(false);
    expect(verifyReceiptBundle({ ...bundle, intentId: entry(2).intentId }).ok).toBe(false);
    expect(verifyReceiptBundle({ ...bundle, root: { ...bundle.root, stateRoot: '00'.repeat(32) } }).ok).toBe(false);
    expect(verifyReceiptBundle({ format: 'other' }).ok).toBe(false);
  });
});
