# Merchant checkout example

This single-process demo runs beside the reference wallet. The server has read access to a
trusted node and never holds payment keys. Use disposable development accounts. The journal
contains customer and transaction details. Run one writer per file on a private local filesystem.
The entire journal is copied on each update. Use transactional storage, a worker lease and
retention limits before considering a shared deployment.

## Start

Use Node 22.12+ in the payments-client directory. Run `npm ci` and `npm run dev` for the
wallet. In another terminal set these environment variables and run `npm run merchant`.

| Variable | Value |
|---|---|
| NODE_API | Full trusted API base such as http://127.0.0.1:7070/api/v1 |
| CHAIN_ID, GENESIS_ID | Pinned chain name and genesis hex from your deployment |
| WALLET_URL | Trusted wallet page such as http://localhost:5174/ |
| MERCHANT_FILE | Private absolute path in an existing directory outside the web root |
| MERCHANT_TOKEN | Independently generated admin bearer secret of at least 32 characters |
| L1_API, THREAD_UNIT | For anchored acceptance, independent L1 API base and pinned thread token unit |
| WEBHOOK, WEBHOOK_SECRET | Optional trusted HTTPS receiver and independent random signing secret of at least 32 characters |
| NODE_API_KEY, MERCHANT_PORT | Optional read key and local port override |

The server binds to 127.0.0.1 on port 8787. The QR encodes the wallet URL. For another device
use a reachable HTTPS wallet origin. Keep admin and report endpoints private. Treat the
opaque checkout URL as a bearer link. Do not put private customer data in the reference.

## Checkout

This TypeScript example runs on the merchant backend. Persist the order and reuse its exact
values on timeout. Treat HTTP 409 as a conflict or a request for investigation.

```ts
async function invoice(order: object) {
  const body = JSON.stringify(order);
  const submit = () => fetch('http://127.0.0.1:8787/invoices', {
    method: 'POST', signal: AbortSignal.timeout(5000), body,
    headers: { Authorization: 'Bearer ' + process.env.MERCHANT_TOKEN, 'Content-Type': 'application/json' }
  });
  const response = await submit().catch(() => submit());
  if (!response.ok) throw new Error('Checkout HTTP ' + response.status);
  return response.json() as Promise<{ id: string, checkout: string }>;
}

const order = { reference: 'coffee-203', merchant: merchantAccountHex, amount: '1200000',
  asset: 'lovelace', policy: 'anchored', feeBps: 75, expires: Date.now() + 600000 };
const { id, checkout } = await invoice(order);
```

Open the returned path on the merchant origin. Review the recipient, amount, signed reference and
expiry in the wallet. Cancel before signing to leave the invoice open. After signing, refresh the
checkout for the outcome. On timeout reopen the same request in the same browser profile and
account. Web Locks serialize attempts. Only the intent id, expiry and submission status are saved.
A missing response can require signing the same bytes again. Once submitted, a retry returns the
original intent. Different devices or cleared storage cannot share this protection. Check the report
before issuing a new attempt. A second accepted transfer using a consumed nonce is real money,
flagged for manual review. A replay of the same intent is counted once.

[reconcile.ts](reconcile.ts) uses the TypeScript client for checkout reconciliation and withdrawal
status. [MerchantCheckout.java](MerchantCheckout.java) shows the same HTTP checkout and retry,
payout lookups and independent proof checks with Java 25, Jackson 2, `yano-x-client`,
`yano-x-cardano-wallet-auth` and `yano-x-asset-payments-contracts` from the same build.
Pass the decoded original envelope and expected transfer, the nonce from the invoice attempt,
and a root whose authority satisfies your policy. An empty proof result remains unresolved.

## Evidence and operations

- The server starts scanning after the committed tip at first creation and resumes from its saved
  cursor. Use a node with retained blocks and outcome proofs. Monitor the report height. Regression
  stops scanning. A stale or unavailable node can delay reporting. The finalized block timestamp
  determines lateness. Both policies trust the configured node for block metadata and discovery.
- A signed single-transfer envelope binds the destination and the random 16-byte checkout nonce.
  The memo is unverified. Match the intent hash to a verified accepted receipt, its payer, asset,
  amount and block height. A batch does not qualify. The finalized policy trusts this node's root.
  The anchored policy also requires a matching thread output and datum from the configured L1 API.
  Checkout shows the reported anchor gap separately from recovery evidence and linked payouts.
  An anchor reported by the node alone leaves the transfer pending. Neither policy proves exit readiness.
- Admin `POST /attempts` takes `{id,key,amount}` for a new installment in base units. The same key
  returns the original nonce. A different amount conflicts. To refund, also send `refundOf` with
  the original paid intent id. The merchant must review and sign the reverse payment to that payer.
  Refund attempts reserve capacity even if abandoned. There is no automatic reversal.
- Admin `GET /report` exports JSON. Join entries and payouts to lines by invoice id. Gross receipts
  determine outstanding and excess. Refunds reduce net without reopening an invoice. Each fee is
  the floor of (paid minus refunded) times feeBps divided by 10,000. Totals are grouped by merchant
  and asset and separately by asset. These are accounting allocations. The example never moves fees
  or automatically withdraws funds. Resolve late, duplicate and unmatched transfers separately.
- Admin `POST /payouts` takes `{id,claim}`. Repeat to update status. The caller allocates one whole
  claim to one invoice. The service checks the merchant's withdrawal history, asset and net limit.
  Older claims can require several refreshes. Check the reported L1 transaction independently.
  A later refund after a withdrawal may require a separate merchant adjustment.
- The webhook signs the exact JSON bytes with HMAC-SHA256 in the hex `X-Yano-Signature` header.
  Compare in constant time before parsing, durably deduplicate by event id and respond with 2xx.
  Failed deliveries retry with exponential delay up to an hour. Events can arrive out of order.
  Use the report for current status and delivery attempts. One operator manages all merchants and
  the single webhook destination in this example.
- [recurring.ts](recurring.ts) shows a browser subscription. Call `subscribe` with one merchant,
  one vault, per-payment and cumulative display amounts, and a lifetime in minutes. Wait for the
  grant to commit. Use `renew` with the saved session and a fresh checkout link for each period.
  The wallet checks the active grant and the ledger enforces its limits. Call `unsubscribe` and
  wait for revocation to commit. There is no unattended server-side signing.

Run `npm test` and `npm run test:e2e:mocked` for accounting, retry, delayed anchor, QR and wallet
examples. The browser test uses a test wallet and a mocked node. It exercises the signed payload,
cancellation and reload. Its simulated receipt is separate from the pinned receipt proof vectors.
