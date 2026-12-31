import { createHmac } from 'node:crypto';
import { mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { expect, it, vi } from 'vitest';
import { INFO, DOMAIN } from '../src/test/fixtures';
import { parsePayRequest } from '../src/lib/payrequest';
import { encodeEnvelope, intentId, sessionMessage, transferBody } from '../src/lib/intents';
import { toHex } from '../src/lib/hex';
import type { Block } from '../src/lib/chain';
import type { VerifiedCheck } from '../src/lib/receipts';
import { Book, type Order, type Transfer } from './book';
import { credit, transfers } from './reconcile';
import { page } from './page';

const payer = '66'.repeat(28);
const merchant = '55'.repeat(28);
const wallet = 'https://wallet.example';
const order: Order = { merchant, reference: 'order-1', amount: '1000', policy: 'finalized',
  asset: 'lovelace', expires: Date.now() + 360000, feeBps: 100 };

function fixture(terms = order) {
  const path = join(mkdtempSync(join(tmpdir(), 'checkout-')), 'journal');
  const open = () => new Book(path, INFO.chainId, DOMAIN.genesisId, 0);
  const book = open();
  const id = book.create(terms);
  const request = parsePayRequest(book.checkout(id, wallet).link!, 0);
  const row: Transfer = { payer, recipient: merchant, nonce: request.checkout!, asset: 'lovelace',
    amount: '1000', intent: '11'.repeat(32), height: 1, time: terms.expires - 1000 };
  return { open, book, id, row, path };
}

it('recovers an invoice with a QR link and reconciles the signed nonce independently of the memo', async () => {
  const { book, open, id, row } = fixture();
  expect(open().create(order)).toBe(id);
  expect(() => book.create({ ...order, amount: '20' })).toThrow(/conflict/);
  expect(await page(book.checkout(id, wallet))).toContain('data:image/png');
  const envelope = encodeEnvelope({ domain: DOMAIN, action: 'TRANSFER', accountId: payer,
    authorizer: { kind: 'SESSION', grantId: '77'.repeat(32) }, nonce: row.nonce, notAfterMs: order.expires,
    body: transferBody({ policyId: '', assetName: '' }, merchant, 1000n) });
  const message = { topic: INFO.intentTopic, bodyHex: toHex(sessionMessage(envelope, new Uint8Array(64))) };
  const block = { chainId: INFO.chainId, height: 1, timestamp: row.time, messages: [message] } as Block;
  const decoded = transfers(block, INFO);
  expect(decoded).toEqual([{ ...row, intent: intentId(envelope) }]);
  expect(transfers(block, { ...INFO, intentDomain: { ...DOMAIN, networkMagic: 17 } })).toEqual([]);
  book.discover(1, decoded);
  expect(open().checkout(id, wallet)).toMatchObject({ link: null, status: 'confirming', paid: '0' });
  book.resolve(decoded[0].intent, true, false);
  expect(await page(open().checkout(id, wallet))).toContain('PAID');
  expect(() => book.discover(3, [])).toThrow(/gap/);
});

it('the same payment waits for independent L1 authentication only under anchored acceptance', () => {
  const { open, book, row, id, path } = fixture();
  // Fork the example's persisted invoice before discovery so both policies see identical signed bytes.
  const verified = { ok: true, proofValid: true, receipt: { intentId: row.intent, height: 1n, amount: 1000n,
    accountId: payer, action: 'TRANSFER', assetUnit: 'lovelace', outcome: 'ACCEPTED' },
    root: { height: 1, kind: 'anchored' }, authority: { source: 'node' } } as VerifiedCheck;
  const fork = JSON.parse(readFileSync(path, 'utf8'));
  fork.invoices[0].policy = 'anchored';
  writeFileSync(path + '.anchored', JSON.stringify(fork));
  const other = new Book(path + '.anchored', INFO.chainId, DOMAIN.genesisId, 0);
  book.discover(1, [row]);
  credit(book, row, verified);
  expect(open().checkout(id, wallet).paid).toBe('1000');
  other.discover(1, [row]);
  other.reportAnchor(0);
  expect(() => credit(other, { ...row, amount: '999' }, verified)).toThrow(/match/);
  credit(other, row, verified);
  expect(other.checkout(id, wallet)).toMatchObject({ paid: '0', finalized: 1, anchor: 0, gap: 1 });
  other.reportAnchor(1);
  credit(other, row, verified);
  expect(other.checkout(id, wallet)).toMatchObject({ paid: '0', gap: 0, verifiedAnchor: false });
  expect(other.report().deliveries.filter(e => JSON.parse(e.body).event === 'awaiting-anchor')).toHaveLength(1);
  credit(other, row, { ...verified, authority: { source: 'l1', text: 'checked' } });
  expect(other.checkout(id, wallet)).toMatchObject({ paid: '1000', verifiedAnchor: true });
});

it('separates replay, duplicate money, rejection, unmatched and expired receipts', () => {
  const { book, id, row } = fixture();
  const second = book.attempt(id, 'two', '10');
  const third = book.attempt(id, 'three', '10');
  const rows = [row, row, { ...row, intent: '22'.repeat(32) },
    { ...row, nonce: 'ff'.repeat(16), intent: '33'.repeat(32) },
    { ...row, nonce: second.nonce, time: order.expires, intent: '44'.repeat(32) },
    { ...row, nonce: third.nonce, intent: '55'.repeat(32) }];
  book.discover(1, rows);
  for (const item of rows) book.resolve(item.intent, item !== rows.at(-1), false);
  expect(book.report().entries.map(e => e.state)).toEqual(['paid', 'duplicate', 'unmatched', 'late', 'rejected']);
  expect(book.checkout(id, wallet).paid).toBe('1000');
});

it('balances split payments, excess, linked refunds, fees and payouts by merchant and asset', () => {
  const { book, id, row } = fixture();
  const id2 = book.create({ ...order, merchant: '44'.repeat(28), reference: 'order-2', feeBps: 500 });
  const pay = (t: Transfer) => { book.discover(t.height, [t]); book.resolve(t.intent, true, false); };
  pay({ ...row, amount: '300' });
  expect(book.checkout(id, wallet)).toMatchObject({ status: 'partial', outstanding: '700' });
  const extra = book.attempt(id, 'split', '900');
  expect(book.attempt(id, 'split', '900')).toEqual(extra);
  expect(() => book.attempt(id, 'split', '800')).toThrow(/conflict/);
  pay({ ...row, nonce: extra.nonce, amount: '900', height: 2, intent: '22'.repeat(32) });
  expect(book.checkout(id, wallet)).toMatchObject({ status: 'overpaid', excess: '200', outstanding: '0' });
  const refund = book.attempt(id, 'refund', '200', row.intent);
  expect(() => book.attempt(id, 'again', '200', row.intent)).toThrow(/exceeds/);
  expect(book.checkout(id, wallet, refund.key).to).toBe(payer);
  pay({ ...row, payer: merchant, recipient: payer, nonce: refund.nonce, amount: '200', height: 3,
    intent: '33'.repeat(32) });
  pay({ ...row, recipient: '44'.repeat(28), nonce: book.attempt(id2, 'initial', '1000').nonce, height: 4,
    intent: '44'.repeat(32) });
  book.recordPayout(id, 'aa'.repeat(32), '990', 'PAID', 'ff'.repeat(32));
  expect(() => book.recordPayout(id2, 'aa'.repeat(32), '990', 'PAID', null)).toThrow(/conflict/);
  const report = book.report();
  expect(report.merchants[merchant + '/lovelace']).toMatchObject({ paid: '1200', refunded: '200', fee: '10', net: '990' });
  expect(report.assets.lovelace).toMatchObject({ paid: '2200', fee: '60', net: '1940' });
  expect(report.payouts[0]).toMatchObject({ invoice: id, tx: 'ff'.repeat(32) });
});

it('notifies once on expiry, survives restart and closes the link', () => {
  const { book, id, open } = fixture();
  vi.useFakeTimers();
  try {
    vi.setSystemTime(order.expires);
    book.expire();
    open().expire();
    expect(open().checkout(id, wallet)).toMatchObject({ status: 'expired', link: null });
    expect(open().report().deliveries.map(e => JSON.parse(e.body).event)).toEqual(['created', 'expired']);
  } finally { vi.useRealTimers(); }
});

it('persists signed notifications and retries with an unchanged id across restart', async () => {
  const { book, open } = fixture();
  const send = vi.fn<typeof fetch>().mockRejectedValueOnce(new Error('timeout')).mockResolvedValue(new Response());
  const url = 'https://merchant.example/webhook';
  await book.deliver(url, 'secret', send, 1);
  const restored = open();
  await restored.deliver(url, 'secret', send, 999);
  await restored.deliver(url, 'secret', send, 1001);
  await restored.deliver(url, 'secret', send, 9999);
  expect(send).toHaveBeenCalledTimes(2);
  const first = send.mock.calls[0][1]!;
  expect(first.body).toBe(send.mock.calls[1][1]!.body);
  expect(JSON.parse(String(first.body)).id).toBeTruthy();
  expect(first.headers).toMatchObject({ 'X-Yano-Signature': createHmac('sha256', 'secret')
    .update(String(first.body)).digest('hex') });
  expect(open().report().deliveries[0].attempts.map(a => a.status)).toEqual([0, 200]);
});
