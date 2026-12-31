import { createHmac, randomBytes, randomUUID } from 'node:crypto';
import { closeSync, existsSync, fsyncSync, openSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { dirname } from 'node:path';
import { payRequestLink } from '../src/lib/payrequest';

export interface Order {
  reference: string;
  merchant: string;
  asset: string;
  amount: string;
  expires: number;
  policy: 'finalized' | 'anchored';
  feeBps: number;
}

interface Invoice extends Order {
  id: string;
  expired?: boolean;
  attempts: { key: string; nonce: string; amount: string; refundOf?: string }[];
}

export interface Transfer {
  intent: string;
  nonce: string;
  payer: string;
  recipient: string;
  asset: string;
  amount: string;
  height: number;
  time: number;
}

interface Entry extends Transfer {
  invoice?: string;
  refundOf?: string;
  state: 'pending' | 'rejected' | 'unmatched' | 'late' | 'paid' | 'refund' | 'duplicate';
  anchored: boolean;
  finalized?: boolean;
}

interface Notification {
  body: string;
  attempts: { time: number; status: number }[];
  next: number | null;
}

interface State {
  chain: string;
  genesis: string;
  reportedAnchor?: number;
  height: number;
  invoices: Invoice[];
  entries: Entry[];
  deliveries: Notification[];
  payouts: { invoice: string; claim: string; amount: string; status: string; tx: string | null }[];
}

const account = /^[a-f0-9]{56}$/;
const hash = /^[a-f0-9]{64}$/;
const tag = /^[A-Za-z0-9_.-]{1,80}$/;
const nonce = () => randomBytes(16).toString('hex');
const sum = (rows: { amount: string }[]) => rows.reduce((n, row) => n + BigInt(row.amount), 0n);
const positive = (amount: string) => typeof amount === 'string' && /^[1-9][0-9]{0,19}$/.test(amount)
  && BigInt(amount) < 2n ** 64n;

function balance(state: State, invoice: Invoice, now: number) {
  const rows = state.entries.filter(row => row.invoice === invoice.id);
  const paid = sum(rows.filter(row => row.state === 'paid'));
  const refunded = sum(rows.filter(row => row.state === 'refund'));
  const pending = sum(rows.filter(row => row.state === 'pending' && !row.refundOf));
  const due = BigInt(invoice.amount) - paid;
  const fee = (paid - refunded) * BigInt(invoice.feeBps) / 10000n;
  const status = due < 0n ? 'overpaid' : due === 0n ? 'paid' : now >= invoice.expires ? 'expired'
    : pending ? 'confirming' : paid ? 'partial' : 'open';
  return { status, paid: String(paid), refunded: String(refunded), outstanding: String(due > 0n ? due : 0n),
    excess: String(due < 0n ? -due : 0n), pending: String(pending), fee: String(fee),
    net: String(paid - refunded - fee) };
}

function notify(state: State, invoice: Invoice, event: string, intent?: string) {
  const payload = { id: randomUUID(), event, reference: invoice.reference, merchant: invoice.merchant,
    asset: invoice.asset, policy: invoice.policy, intent, ...balance(state, invoice, Date.now()) };
  state.deliveries.push({ body: JSON.stringify(payload), next: 0, attempts: [] });
}

function get(state: State, id: string) {
  const invoice = state.invoices.find(i => i.id === id);
  if (!invoice) throw new Error('unknown invoice');
  return invoice;
}

// One writer. Commit the cursor, transfers and outbox together before returning to the HTTP handler.
export class Book {
  private data: State;
  constructor(private readonly path: string, chain: string, genesis: string, start: number) {
    this.data = existsSync(path) ? JSON.parse(readFileSync(path, 'utf8'))
      : { chain, genesis, height: start, invoices: [], entries: [], deliveries: [], payouts: [] };
    if (this.data.chain !== chain || this.data.genesis !== genesis) throw new Error('wrong checkout ledger');
  }

  private update<T>(change: (draft: State) => T): T {
    const draft = structuredClone(this.data);
    const result = change(draft);
    const tmp = this.path + '.' + randomUUID();
    writeFileSync(tmp, JSON.stringify(draft), { mode: 0o600, flag: 'wx', flush: true });
    renameSync(tmp, this.path);
    const dir = openSync(dirname(this.path), 'r');
    try { fsyncSync(dir); } finally { closeSync(dir); }
    this.data = draft;
    return structuredClone(result);
  }

  expire(now = Date.now()) {
    const due = (i: Invoice) => !i.expired && i.expires <= now;
    if (!this.data.invoices.some(due)) return;
    this.update(state => {
      for (const invoice of state.invoices.filter(due)) {
        invoice.expired = true;
        if (balance(state, invoice, now).outstanding !== '0') notify(state, invoice, 'expired');
      }
    });
  }

  reportAnchor(height?: number) {
    if (height !== undefined && (!Number.isSafeInteger(height) || height < 0)) throw new Error('invalid anchor');
    if (height !== this.data.reportedAnchor) this.update(state => { state.reportedAnchor = height; });
  }

  get height() { return this.data.height; }

  create(order: Order) {
    const { reference, merchant, asset, amount, expires, policy, feeBps } = order;
    if (typeof reference !== 'string' || !tag.test(reference) || typeof merchant !== 'string' || !account.test(merchant)
      || typeof asset !== 'string' || !/^(lovelace|[a-f0-9]{56}\.([a-f0-9]{2}){0,32})$/.test(asset)
      || !positive(amount) || !Number.isSafeInteger(expires) || expires > 8.64e15
      || !['finalized', 'anchored'].includes(policy) || !Number.isInteger(feeBps) || feeBps < 0 || feeBps > 10000) {
      throw new Error('invalid invoice');
    }
    const terms = { reference, merchant, asset, amount, expires, policy, feeBps };
    const existing = this.data.invoices.find(i => i.reference === reference);
    if (existing) {
      if (Object.keys(terms).some(k => existing[k as keyof Order] !== terms[k as keyof Order])) {
        throw new Error('reference conflict');
      }
      return existing.id;
    }
    if (expires <= Date.now()) throw new Error('expired');
    return this.update(state => {
      const invoice = { ...terms, id: nonce(), attempts: [{ key: 'initial', nonce: nonce(), amount }] };
      state.invoices.push(invoice);
      notify(state, invoice, 'created');
      return invoice.id;
    });
  }

  attempt(id: string, key: string, amount: string, refundOf?: string) {
    if (typeof key !== 'string' || !tag.test(key) || !positive(amount)
      || (refundOf !== undefined && !hash.test(refundOf))) throw new Error('invalid attempt');
    return this.update(state => {
      const invoice = get(state, id);
      const existing = invoice.attempts.find(a => a.key === key);
      if (existing) {
        if (existing.amount !== amount || existing.refundOf !== refundOf) throw new Error('attempt conflict');
        return existing;
      }
      if (refundOf) {
        const payment = state.entries.find(e => e.invoice === id && e.intent === refundOf && e.state === 'paid');
        const reserved = sum(invoice.attempts.filter(a => a.refundOf === refundOf));
        if (!payment || reserved + BigInt(amount) > BigInt(payment.amount)) throw new Error('refund exceeds payment');
      } else if (Date.now() >= invoice.expires || balance(state, invoice, Date.now()).outstanding === '0') {
        throw new Error('closed invoice');
      }
      const attempt = { key, nonce: nonce(), amount, refundOf };
      invoice.attempts.push(attempt);
      return attempt;
    });
  }

  checkout(id: string, wallet: string, key = 'initial') {
    const invoice = get(this.data, id);
    const attempt = invoice.attempts.find(a => a.key === key);
    if (!attempt) throw new Error('unknown attempt');
    const { reference, merchant, asset, policy, expires } = invoice;
    const refund = this.data.entries.find(e => e.intent === attempt.refundOf);
    const totals = balance(this.data, invoice, Date.now());
    const observed = this.data.entries.find(e => e.invoice === id && e.nonce === attempt.nonce && e.state !== 'rejected');
    const finalized = observed?.finalized ? observed.height : undefined;
    const anchor = this.data.reportedAnchor;
    const gap = finalized !== undefined && anchor !== undefined ? Math.max(0, finalized - anchor) : undefined;
    const payouts = this.data.payouts.filter(p => p.invoice === id).map(({ status, tx }) => ({ status, tx }));
    const closed = observed || (!refund && (totals.outstanding === '0' || Date.now() >= expires));
    const to = refund?.payer ?? merchant;
    const link = closed ? null : payRequestLink(wallet, { chainId: this.data.chain, to, asset,
      amount: BigInt(attempt.amount), memo: reference, checkout: attempt.nonce, expires: refund ? undefined : expires });
    return { reference, to, asset, refund: !!refund, amount: attempt.amount, policy, expires, link, ...totals,
      transfer: observed?.state, intent: observed?.intent, finalized, anchor, gap, payouts,
      verifiedAnchor: observed?.anchored ?? false };
  }

  // A block is only a discovery hint. Credit requires a verified receipt for the decoded envelope.
  discover(height: number, transfers: Transfer[]) {
    this.update(state => {
      if (height !== state.height + 1) throw new Error('block gap');
      for (const row of transfers) {
        if (row.height !== height) throw new Error('wrong block');
        if (state.entries.some(e => e.intent === row.intent)) continue;
        const invoice = state.invoices.find(i => i.attempts.some(a => a.nonce === row.nonce));
        const attempt = invoice?.attempts.find(a => a.nonce === row.nonce);
        const refund = state.entries.find(e => e.intent === attempt?.refundOf);
        const match = invoice && row.asset === invoice.asset && (refund
          ? row.payer === invoice.merchant && row.recipient === refund.payer && row.amount === attempt?.amount
          : row.recipient === invoice.merchant);
        if (!match && !state.invoices.some(i => i.merchant === row.recipient)) continue;
        state.entries.push({ ...row, invoice: match ? invoice.id : undefined, state: 'pending',
          refundOf: match ? attempt?.refundOf : undefined, anchored: false });
      }
      state.height = height;
    });
  }

  pending() { return structuredClone(this.data.entries.filter(e => e.state === 'pending')); }

  resolve(intent: string, accepted: boolean, anchored: boolean) {
    const current = this.data.entries.find(e => e.intent === intent);
    if (!current || current.state !== 'pending') return;
    const wait = accepted && !anchored && current.invoice && get(this.data, current.invoice).policy === 'anchored';
    if (wait && current.finalized) return;
    this.update(state => {
      const row = state.entries.find(e => e.intent === intent)!;
      const invoice = state.invoices.find(i => i.id === row.invoice);
      row.finalized = true;
      if (invoice && wait) {
        notify(state, invoice, 'awaiting-anchor', intent);
        return;
      }
      if (!invoice) { row.state = accepted ? 'unmatched' : 'rejected'; return; }
      if (state.entries.some(e => e !== row && e.invoice === row.invoice && e.nonce === row.nonce
        && ['paid', 'late', 'refund'].includes(e.state))) row.state = accepted ? 'duplicate' : 'rejected';
      else if (!accepted) row.state = 'rejected';
      else row.state = row.refundOf ? 'refund' : row.time >= invoice.expires ? 'late' : 'paid';
      row.anchored = anchored;
      notify(state, invoice, row.state, intent);
    });
  }

  recordPayout(id: string, claim: string, amount: string, status: string, tx: string | null) {
    if (!hash.test(claim) || !positive(amount) || (tx !== null && !hash.test(tx))) throw new Error('invalid payout');
    this.update(state => {
      const invoice = get(state, id);
      const old = state.payouts.find(p => p.claim === claim);
      if (old && (old.invoice !== id || old.amount !== amount)) throw new Error('claim conflict');
      const other = sum(state.payouts.filter(p => p.invoice === id && p !== old));
      if (other + BigInt(amount) > BigInt(balance(state, invoice, Date.now()).net)) throw new Error('payout exceeds net');
      if (old) Object.assign(old, { status, tx });
      else state.payouts.push({ invoice: id, claim, amount, status, tx });
    });
  }

  report() {
    const { entries, invoices, payouts, deliveries, height, reportedAnchor } = this.data;
    const lines = invoices.map(i => ({ ...i, ...balance(this.data, i, Date.now()) }));
    function totals(merchant: boolean) {
      const groups = new Map<string, typeof lines>();
      for (const line of lines) {
        const key = merchant ? line.merchant + '/' + line.asset : line.asset;
        groups.set(key, [...groups.get(key) ?? [], line]);
      }
      return Object.fromEntries([...groups].map(([key, rows]) => [key, Object.fromEntries(
        (['paid','refunded','fee','net','outstanding','excess'] as const)
          .map(field => [field, String(rows.reduce((n, row) => n + BigInt(row[field]), 0n))]))]));
    }
    return structuredClone({ height, reportedAnchor, lines, entries, payouts, deliveries, merchants: totals(true), assets: totals(false) });
  }

  async deliver(url: string, secret: string, send = fetch, now = Date.now()) {
    const event = this.data.deliveries.find(e => e.next !== null && e.next <= now);
    if (!event) return;
    const signature = createHmac('sha256', secret).update(event.body).digest('hex');
    let status = 0;
    try {
      const res = await send(url, { method: 'POST', redirect: 'error', signal: AbortSignal.timeout(5000),
        body: event.body, headers: { 'Content-Type': 'application/json', 'X-Yano-Signature': signature } });
      status = res.status;
      await res.body?.cancel();
    } catch { /* transport failure, retry the same event */ }
    this.update(state => {
      const record = state.deliveries.find(e => e.body === event.body)!;
      record.attempts.push({ time: now, status });
      record.next = status >= 200 && status < 300 ? null : now + Math.min(3600000, 1000 * 2 ** (record.attempts.length - 1));
    });
  }
}
