# Exit app: web

The browser half of the exit app: a static Vite + React + TypeScript page that connects a CIP-30 wallet, shows the
deployment and the wallet's exits, asks an exit builder (`../builder`) for an unsigned transaction, **checks that
transaction itself**, and only then asks the wallet to sign it. The builder holds no keys and is not trusted for
value; any builder for the same deployment works. See `../README.md` for the trust model and hosting.

## Run

```bash
npm ci
EXIT_BUILDER_URL=http://localhost:8790 npm run dev   # http://localhost:5189, /api proxied to the builder
npm run build                                        # static files in dist/, host them anywhere
```

The page loads `exit-app.json` from its own origin:

```json
{ "builderUrl": "", "maxFeeLovelace": "10000000" }
```

- `builderUrl`: the builder's base URL; empty means this origin (`/api/...`). It can be changed with `?builder=<url>`
  or in the page (saved in this browser). The builder must allow CORS from the page's origin.
- `maxFeeLovelace`: the highest fee the page lets a wallet sign. Default 10 ADA; values above 25 ADA are clamped.

No analytics, fonts or scripts from other origins; no network name is hard-coded (the wallet must be on the
manifest's network id).

## What the check enforces

`src/lib/txcheck.ts` decodes the unsigned Conway transaction (`src/lib/txdecode.ts`) and refuses it unless every rule
holds. Its inputs are the transaction bytes, the wallet's own answers (every page of `getUtxos()` plus
`getCollateral()`, refetched just before the check, and its addresses), what the user chose (the exit card's amount,
the BALANCE_EXIT recipient, a forced request's fields) and the deployment manifest. The builder's `expected` payout
can only raise the bar.

| Rule | Refuses |
|---|---|
| 1 Wallet value | the wallet's net change (per asset, from inputs it reported) below payout − fee − request deposit − 5 ADA of min-UTxO supplements; any wallet token leaving |
| 2 Fee | a fee above the cap, or a fee that differs from the body's fee field |
| 3 Collateral | collateral the wallet did not report, a collateral return to another address, collateral at risk above 2 × the fee cap, collateral tokens not returned |
| 4 Payout | for EXIT_CLAIM, BALANCE_EXIT, REFUND_* and FORCED_BURN: no output paying a wallet address at least the card's amount (or `expected`, if higher); a payout to another address than the page chose |
| 5 Minting | any mint, except exactly one inbox token for FORCED_WITHDRAW / FORCED_RELEASE and only burns of inbox tokens for FORCED_BURN |
| 6 Signers | a required signer that is not one of the wallet's payment or stake keys |
| 7 Network, validity | a body network id or a wallet output on another network; no TTL or a TTL in the past |
| 8 Transaction id | an id that is not blake2b-256 of the body bytes |
| 9 Outputs | an output paying anything but an exact wallet address, the enterprise address of a wallet key, a CIP-113 smart-wallet address (programmable logic base + a wallet key) or a manifest script address |
| 10 Body | certificates, votes, proposals, treasury fields, an auxiliary data hash or data, unknown fields, an invalid flag, withdrawals other than from manifest script reward credentials, a builder witness set that already has keys 0, 1 or 2 |
| 11 Forced request | an inbox output that is not exactly one, not at the inbox address, without exactly one token, over 5 ADA, or whose datum differs from what was entered (posting time outside the validity window) |

After `signTx(tx, true)`, the page refuses signatures by keys other than those of the spent wallet inputs and the
required signers, adds only the wallet's vkey witnesses to the builder's witness set (its other entries are kept byte
for byte), recomputes the id, and submits with the wallet's `submitTx`, falling back to the builder's `/api/submit`.

## Tests

```bash
npm run check            # TypeScript
npm test                 # vitest: decoder, every check rule with negative cases, witness merge, components
npx playwright install chromium
npx playwright test      # e2e against a mocked builder and an injected fake CIP-30 wallet
```

The tests build their transactions with a small CBOR encoder (`src/test/cborenc.ts`); they do not depend on the
builder. The fake wallet has no key material: it returns a canned witness set.
