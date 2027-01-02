import type { Info, PaymentsApi } from '../src/lib/api';
import { MAX_BLOCK_MESSAGES, type Block } from '../src/lib/chain';
import { contextOf, decodeMessage } from '../src/lib/explorer';
import { requestAsset } from '../src/lib/payrequest';
import { authenticateRoot, checkReceipt, receiptSource, type AnchorPins, type VerifiedCheck } from '../src/lib/receipts';
import { Book, type Transfer } from './book';

export function transfers(block: Block, info: Info): Transfer[] {
  if (block.chainId !== info.chainId || block.messages.length >= MAX_BLOCK_MESSAGES) {
    throw new Error('wrong chain or possibly truncated block');
  }
  const result: Transfer[] = [];
  for (const message of block.messages) {
    if (message.topic !== info.intentTopic) continue;
    if (message.malformed) throw new Error('incomplete message');
    const tx = decodeMessage(message, contextOf(info));
    if (tx.error || tx.action !== 'TRANSFER' || !tx.domain || !tx.intentId || !tx.asset || !tx.nonce
      || !tx.from || !tx.to || !tx.amount) continue;
    const domain = tx.domain;
    if ((Object.keys(domain) as (keyof typeof domain)[]).some(k => domain[k] !== info.intentDomain[k])) continue;
    result.push({ intent: tx.intentId, nonce: tx.nonce, payer: tx.from, recipient: tx.to,
      asset: requestAsset({ ...tx.asset, ada: !tx.asset.policyId }), amount: String(tx.amount),
      height: block.height, time: block.timestamp });
  }
  return result;
}

export function credit(book: Book, row: Transfer, verified: VerifiedCheck) {
  const { receipt, root, authority } = verified;
  if (receipt.intentId !== row.intent || receipt.action !== 'TRANSFER' || receipt.accountId !== row.payer
    || receipt.height !== BigInt(row.height) || receipt.amount !== BigInt(row.amount)
    || receipt.assetUnit !== row.asset.replace('.', '') || root.height < row.height) {
    throw new Error('receipt does not match the transfer');
  }
  book.resolve(row.intent, receipt.outcome === 'ACCEPTED', root.kind === 'anchored' && authority.source === 'l1');
}

export async function sync(book: Book, api: PaymentsApi, pins: AnchorPins, l1: string) {
  const info = await api.info();
  if (info.chainId !== pins.chainId || info.intentDomain.genesisId !== pins.genesisId
    || info.committed.height < book.height) throw new Error('wrong ledger or regressed tip');
  // Coverage is informational. A reported height never satisfies the anchored acceptance policy.
  const anchor = await api.anchorCommitment().catch(() => null);
  book.reportAnchor(anchor?.chainId === pins.chainId ? anchor.anchoredHeight : undefined);
  const end = Math.min(info.committed.height, book.height + 32);
  while (book.height < end) {
    const block = await api.block(book.height + 1);
    book.discover(block.height, transfers(block, info));
  }
  for (const row of book.pending()) {
    try {
      const view = await api.receipt(row.intent);
      if (!view.found) continue;
      const check = checkReceipt(row.intent, receiptSource(info), view);
      if (!check.ok) throw new Error('invalid proof');
      credit(book, row, await authenticateRoot(check, l1, pins));
    } catch { console.warn('Receipt still unresolved', row.intent); }
  }
}

// A claim can cover one invoice in this example. Link only a claim the node lists under this merchant account.
export async function payout(book: Book, api: PaymentsApi, id: string, claim: string) {
  const line = book.report().lines.find(i => i.id === id);
  if (!line) throw new Error('unknown invoice');
  const history = await api.withdrawals(line.merchant);
  const row = history.withdrawals.find(w => w.claimId === claim);
  if (!row?.asset || requestAsset(row.asset) !== line.asset) throw new Error('no matching merchant withdrawal yet');
  book.recordPayout(id, claim, row.amount, row.lifecycle, row.l1TxId);
  return { status: row.lifecycle, tx: row.l1TxId };
}
