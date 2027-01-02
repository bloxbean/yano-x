import { createServer, type IncomingMessage } from 'node:http';
import { PaymentsApi } from '../src/lib/api';
import { Book, type Order } from './book';
import { payout, sync } from './reconcile';
import { page } from './page';

function required(name: string) {
  const value = process.env[name];
  if (!value) throw new Error('Set ' + name);
  return value;
}

async function parse(req: IncomingMessage) {
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const bytes of req) {
    size += bytes.length;
    if (size > 8192) throw new Error('request too large');
    chunks.push(bytes);
  }
  return JSON.parse(Buffer.concat(chunks).toString('utf8'));
}

const env = process.env;
const token = required('MERCHANT_TOKEN');
const wallet = new URL(required('WALLET_URL'));
const pins = { chainId: required('CHAIN_ID'), genesisId: required('GENESIS_ID'), threadUnit: env.THREAD_UNIT ?? '' };
const l1 = env.L1_API ?? '';
const webhook = env.WEBHOOK;
const secret = webhook ? required('WEBHOOK_SECRET') : '';
if (token.length < 32 || (webhook && secret.length < 32) || !['http:', 'https:'].includes(wallet.protocol)) {
  throw new Error('check wallet URL and use secrets with at least 32 characters');
}
const api = new PaymentsApi(required('NODE_API'), pins.chainId, env.NODE_API_KEY);
const info = await api.info();
if (info.chainId !== pins.chainId || info.intentDomain.genesisId !== pins.genesisId) throw new Error('wrong ledger');
const book = new Book(required('MERCHANT_FILE'), pins.chainId, pins.genesisId, info.committed.height);

async function poll() {
  try { book.expire(); await sync(book, api, pins, l1); }
  catch { console.warn('Checkout reconciliation stalled. Check node, chain and cursor.'); }
  setTimeout(poll, 3000);
}

async function dispatch(url: string) {
  try { await book.deliver(url, secret); }
  catch { console.warn('Cannot save webhook history. Delivery may repeat.'); }
  setTimeout(() => dispatch(url), 1000);
}

const server = createServer(async (req, res) => {
  res.setHeader('Cache-Control', 'no-store');
  res.setHeader('Referrer-Policy', 'no-referrer');
  res.setHeader('Content-Security-Policy', "default-src 'none'; style-src 'unsafe-inline'; img-src data:; frame-ancestors 'none'");
  res.setHeader('Content-Type', 'application/json');
  try {
    const route = req.url ?? '';
    const checkout = /^\/checkout\/([0-9a-f]{32})\/([a-zA-Z0-9_.-]{1,80})$/.exec(route);
    if (req.method === 'GET' && checkout) {
      const html = await page(book.checkout(checkout[1], wallet.href, checkout[2]));
      res.setHeader('Content-Type', 'text/html; charset=utf-8');
      res.end(html);
      return;
    }
    if (req.headers.authorization !== 'Bearer ' + token) {
      res.writeHead(401).end();
      return;
    }
    if (req.method === 'GET' && route === '/report') {
      res.end(JSON.stringify(book.report()));
      return;
    }
    if (req.method === 'POST') {
      const body = await parse(req);
      if (route === '/invoices') {
        if (body.policy === 'anchored' && (!l1 || !pins.threadUnit)) throw new Error('missing L1 configuration');
        const id = book.create(body as Order);
        res.end(JSON.stringify({ id, checkout: '/checkout/' + id + '/initial' }));
        return;
      }
      if (route === '/attempts') {
        const attempt = book.attempt(body.id, body.key, body.amount, body.refundOf);
        res.end(JSON.stringify({ ...attempt, checkout: '/checkout/' + body.id + '/' + attempt.key }));
        return;
      }
      if (route === '/payouts') {
        res.end(JSON.stringify(await payout(book, api, body.id, body.claim)));
        return;
      }
    }
    res.writeHead(404).end();
  } catch {
    res.writeHead(409).end(JSON.stringify({ error: 'Invalid request, conflicting terms or unavailable evidence' }));
  }
});

server.listen(Number(env.MERCHANT_PORT ?? 8787), '127.0.0.1', () => {
  void poll();
  if (webhook) void dispatch(webhook);
});
