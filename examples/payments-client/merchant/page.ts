import QRCode from 'qrcode';
import type { Book } from './book';

const escape = (text: string) => text.replaceAll('&', '&amp;').replaceAll('<', '&lt;')
  .replaceAll('>', '&gt;').replaceAll('"', '&quot;');

export async function page(order: ReturnType<Book['checkout']>) {
  const link = order.link;
  const qr = link ? await QRCode.toDataURL(link, { width: 320, margin: 4 }) : '';
  return `<!doctype html><html lang="en"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Checkout · ${escape(order.reference)}</title>
<style>
body{font:16px/1.55 system-ui;background:#eef3ef;color:#19362f;margin:0}
main{max-width:32rem;margin:5vh auto;padding:2rem;background:white;border-radius:1.5rem;overflow-wrap:anywhere}
p{color:#445c57}h1{font-size:1.65rem;margin:.25rem 0}a{display:block;border-radius:.75rem;text-align:center;
padding:.8rem;color:white;background:#125a49;text-decoration:none}img{display:block;max-width:100%;margin:auto}
strong{color:#125a49}small{letter-spacing:.08em;text-transform:uppercase}
</style><main>
<small>${order.refund ? 'Refund for invoice' : 'Invoice'} ${escape(order.reference)} · ${order.policy} policy</small>
<h1>${order.refund ? 'Refund · ' + order.amount : order.status.toUpperCase() + ' · ' + order.outstanding + ' due'}</h1>
<p>Asset <b>${escape(order.asset)}</b> · base units<br>Paid ${order.paid} · Refunded ${order.refunded}
<br>Awaiting confirmation ${order.pending} · Excess ${order.excess}</p>
<strong>Recipient</strong><p>${escape(order.to)}</p>
${link ? `<a href="${escape(link)}" target="_blank" rel="noopener noreferrer">Review ${order.amount} in wallet</a>
<img src="${qr}" alt="Scan this request in the payments wallet">
<p>Check the recipient and amount. Cancel in the wallet before signing to leave the invoice open.
If submission times out, reopen this link in the same browser and account.</p>` : ''}
${order.intent ? `<p>Transfer ${order.transfer}<br>${escape(order.intent)}</p>` : ''}
<p>Submission ${order.intent ? 'observed' : 'not observed'} · Finalized height ${order.finalized ?? 'unverified'}
<br>Reported anchor ${order.anchor ?? 'unknown'} · Gap ${order.gap ?? 'unknown'}
<br>Receipt root on L1 ${order.verifiedAnchor ? 'verified' : 'unverified'}
<br>Recovery evidence unverified. Export wallet proofs separately.</p>
<p>Invoice withdrawals ${order.payouts.map(p => escape(p.status + (p.tx ? ' · ' + p.tx : ''))).join('<br>') || 'none linked'}.
Confirm any payout independently on L1.</p>
<p>Expires ${new Date(order.expires).toISOString()}. Reload for updates before paying again.</p>
<a href="">Refresh payment status</a></main></html>`;
}
