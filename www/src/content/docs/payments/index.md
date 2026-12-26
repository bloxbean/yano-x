---
title: "Get started with a payments chain"
description: "A live payments chain with its Cardano gateway, and one customer's money that went from Cardano to the ledger and back."
editUrl: "https://github.com/bloxbean/yano-x/edit/main/docs/appchain/PAYMENTS_GETTING_STARTED.md"
---
- **Goal:** set up a payments chain with three members on one machine, and use
  it as a customer would: register, deposit ADA from Cardano, pay, pay several
  accounts at once, swap, and withdraw back to Cardano.
- **Before you start:** the extracted Yano X JVM distribution, Java 25, `curl`,
  `jq`, a running [Yaci DevKit](https://devkit.yaci.xyz) devnet, and about 6 GB
  of free memory. For the wallet app you also need a source checkout of the same
  release, Node 22 and npm.
- **Time:** about 30 minutes with a new DevKit devnet. The nodes first read
  DevKit's whole history; 600,000 blocks, about a week of one-second blocks, took
  about 15 minutes.
- **Outcome:** a live payments chain with its Cardano gateway, and one customer's
  money that went from Cardano to the ledger and back.

Everything here uses test ADA from DevKit. Yano is pre-release: read the
[production guide](/deployment/production/) before any real funds are involved.

## What a payments chain is

A payments chain is an [app ledger](/concepts/architecture/) that runs the
`asset-payments` state machine. Customers lock ADA or tokens in a **vault** on
Cardano, get the same balance on the ledger, pay each other there, and withdraw
to any Cardano address.

| Part | What it does |
|---|---|
| **Members** | The nodes that run the ledger. A threshold of them signs every block |
| **Vault** | A Cardano script that holds the customers' deposits, one per asset |
| **Gateway** | The vaults and the other scripts and transactions that connect the ledger to Cardano |
| **Anchor** | The ledger's state root, recorded on Cardano. Withdrawals are proved against it |
| **Account** | A customer's balance on the ledger, owned by the key in their own Cardano wallet |
| **Intent** | What a customer signs: register, pay, withdraw. The ledger answers with a **receipt** |

Every payment needs the customer's own signature, and every member checks it, so
no single operator can spend a customer's balance. A dishonest threshold of
members could, so the members should be independent of each other. If the
operators stop, customers take their funds out on Cardano with a proof; see
[exit without the operators](/deployment/payments-chain/#exit-without-the-operators).

## 1. Create the chain

You play all three operators, alice, bob and carol, in one terminal. Work in the
directory of the extracted distribution:

```bash
./yano.sh appchain new paydemo --network devkit --operators alice,bob,carol \
  --chain pay=custom-plugin --answer pay.stateMachine=asset-payments \
  --gateway pay.vaults=lovelace:ADA:6 \
  --gateway pay.exit-delay-ms=21600000 \
  --setting pay.anchor.every-blocks=1 --setting pay.anchor.max-interval-minutes=2 \
  --threshold majority --yes
```

This writes `paydemo.draft.yaml`: one chain named `pay`, two of three signatures
per block, and one vault for ADA. The `anchor.*` settings record every block on
Cardano, so that a withdrawal takes minutes; the defaults suit a public network.

Each operator makes a key and a public member card:

```bash
port=0
for op in alice bob carol; do
  ./yano.sh appchain request paydemo.draft.yaml --name $op --host 127.0.0.1 \
    --node-port $((13960 + port)) --http-port $((7660 + port)) \
    --node-dir yano-node-$op --no-wait --yes
  port=$((port + 1))
done
```

The lead, alice, pays a small transaction on Cardano that makes the gateway's
scripts unique. Then the draft is sealed:

```bash
./yano.sh appchain gateway prepare paydemo.draft.yaml --node-dir yano-node-alice --yes
./yano.sh appchain seal paydemo.draft.yaml
```

> **✓ You should see** `✓ Seed transaction … is stable`, then
> `✓ Sealed …/paydemo.chain` with the three members, the **chain fingerprint** and
> the vault's Cardano address. Nobody typed a script hash or an address: `seal`
> derives them.

## 2. Start the members

Each operator joins with the sealed file and starts their node:

```bash
for op in alice bob carol; do
  ./yano.sh appchain join paydemo.chain --node-dir yano-node-$op --yes
done
export JAVA_OPTS=-Xmx2g
for op in alice bob carol; do
  ./yano.sh appchain start --node-dir yano-node-$op --timeout 3600
done
```

Operators on separate machines compare the fingerprint on a call first and pass
it as `--expect-fingerprint`.

> **✓ You should see** `✓ Node alice is up at http://127.0.0.1:7660`, and the same
> for bob on 7661 and carol on 7662.

## 3. Connect it to Cardano

Alice records the ledger's root on Cardano and deploys the gateway. Every member
then checks the deployment for itself, on Cardano, through its own node:

```bash
./yano.sh appchain anchor paydemo --chain pay --node-dir yano-node-alice --yes
./yano.sh appchain gateway deploy paydemo --chain pay --node-dir yano-node-alice --yes
for op in alice bob carol; do
  ./yano.sh appchain gateway verify paydemo.pay.gateway.json --node-dir yano-node-$op --timeout 3600
done
```

> **✓ You should see** `✓ This node anchors pay (anchor thread confirmed)`,
> `✓ Deployed; wrote the deploy record ./paydemo.pay.gateway.json`, and for each
> member `✓ Every vault is ready on this node's ledger`.

While the nodes still read DevKit's history, `anchor` waits, and gives up after
about 10 minutes with a message that ends in `submits nothing`. Run it again until
it succeeds: it has paid nothing yet.

Two members take on a job: carol pays withdrawals, and bob pays the ones that
customers may claim by proof. The nodes read their roles when they start:

```bash
./yano.sh appchain gateway role owner paydemo --chain pay --node-dir yano-node-carol
./yano.sh appchain gateway role relayer paydemo --chain pay --node-dir yano-node-bob
for op in alice bob carol; do
  ./yano.sh appchain stop --node-dir yano-node-$op
  ./yano.sh appchain start --node-dir yano-node-$op --timeout 3600
done
./yano.sh appchain status paydemo --node-dir yano-node-alice --wait live --timeout 600
```

> **✓ You should see** `[Live]`, `members online 3/3`, `members agree`, and
> `gateway: ready` with the same manifest digest for all three.

The chain is ready for customers.

## 4. Open the wallet app

Customers never run a node. In a second terminal, start the payments client from
the source checkout, against alice's node:

```bash
cd examples/payments-client
npm ci --legacy-peer-deps
PAYMENTS_NODE_URL=http://127.0.0.1:7660 npm run dev
```

Open `http://localhost:5174/?devkit=http://localhost:10000/wallet-sdk.js` and
connect **Yaci DevKit**, a browser wallet with funded test accounts. Any CIP-30
wallet on the chain's network works too.

Before the wallet signs anything, the app shows what it means in plain words.

| Do this | What happens |
|---|---|
| **Register** | Your wallet signs; nothing is paid on Cardano. You get an account id such as `acct_test1…` |
| **Deposit** 100 ADA | Your wallet pays the vault on Cardano. The ledger credits you once the block is stable |
| **Send** 5 ADA | You pay another registered account, by its account id or its Cardano address. The receipt reads `ACCEPTED` |
| **Withdraw** 10 ADA | The ledger reserves the amount, carol's node pays it on Cardano, and the claim reads `PAID` |

To have someone to pay, make a second customer: select another account in
DevKit's wallet, open the app in a private window, connect and register.

### Pay several accounts at once

Choose **Batch** and add 2 to 64 payments. All of them are made, or none. When
they are all yours, you sign once: a payroll or a refund run is one signature.

### Swap

In **Batch**, add one payment from you to the other person, and one from them to
you, for example ADA against a token. Sign and send them the link. They see what
they give and what they get, sign, and the swap is done. Neither side can end up
having paid without being paid. Swapping two assets needs a chain with two
vaults; see [choose your own settings](#6-choose-your-own-settings).

A batch waits at most five minutes for its signatures. If the app offers
**Submit again**, use it instead of signing a new batch: it sends the same signed
batch, which can only be paid once.

### Pay without a wallet prompt

**Session** gives the browser a key of its own for small payments, within limits
that you set: the amount per payment, the total, and the time. It can never
withdraw. Tick the box for batches if it may sign those too, and choose
**Revoke** to end it early.

## 5. Use the API

The app uses only public routes that your own application can call. Reads need no
key:

```bash
PAY=http://127.0.0.1:7660/api/v1/plugins/org.yanoproject.x.asset-payments/chains/pay/payments
curl -fsS $PAY/info | jq '{chainId, status: .domainStatus.status, ready: .gateway.ready, vaults: [.vaults[] | {ticker, vaultId, status}]}'
```

Every member must report the same height and state root:

```bash
for port in 7660 7661 7662; do
  curl -fsS "http://127.0.0.1:$port/api/v1/app-chain/chains/pay/status" | jq -c '{tipHeight, stateRoot}'
done
```

Every customer action takes the same four steps:

1. `POST $PAY/intents/encode` with the action, for example `TRANSFER`, returns the
   exact bytes to sign.
2. The customer signs them: a wallet with CIP-30 `signData`, or a session key.
3. `POST $PAY/intents/message` checks the signature and returns the message.
4. `POST /api/v1/app-chain/chains/pay/messages` submits it.
   `GET $PAY/receipts/{intentId}` then returns the outcome, with a proof.

A `202` from step 4 means only that the node took the message. Wait for the
receipt before you treat a payment as made.

The [client's README](https://github.com/bloxbean/yano-x/blob/main/examples/payments-client/README.md#payments-domain-api)
lists every route. An application must also make the checks that the client makes
before it asks for a signature; they are listed there too.

## 6. Choose your own settings

These are part of the chain's identity. Choose them before `seal`, with
`--gateway pay.<field>=…` or `--setting pay.<name>=…` on `new`:

| Choice | Give at `new` | Default |
|---|---|---|
| Assets | `--gateway pay.vaults=lovelace:ADA:6,<policy id>.<asset name hex>:USDM:6` | none; at least one vault |
| How long until an unpaid withdrawal can be claimed by proof | `--gateway pay.exit-delay-ms=…` | 24 hours |
| How often the root goes to Cardano | `--setting pay.anchor.every-blocks=…` | every 10 blocks |
| Whether the state is published for exits without any node | `--setting pay.machines.asset-payments.data-availability.mode=…` | see [state publication](/payments/state-publication/) |
| Notice before a new ledger rule | `--setting pay.machines.asset-payments.feature-governance.min-activation-lag=…` | 20 blocks |

`seal` checks each choice, and refuses a value that is out of range. It does not
recognise a misspelled name under `machines.asset-payments.`, so check the
sealed file for the names you meant.

A node's own tuning, such as memory, cache and threads, is not part of the chain:
each operator sets it in `config/local.yaml` and may change it at any time. See
[sizing and performance](/deployment/sizing/).

## Stop, restart or remove it

```bash
for op in alice bob carol; do ./yano.sh appchain stop --node-dir yano-node-$op; done
```

`stop` keeps all data, and `start` continues where the chain stopped. To remove
this trial, stop the nodes and delete the three `yano-node-…` directories and the
`paydemo.*` files. The directories hold the operators' keys, so never do that on a
chain that holds funds.

## If something does not work

| You see | What to do |
|---|---|
| A command waits for a long time | The nodes are still reading DevKit's history. `status` shows how far they are |
| **Deposit** is not offered | The sheet says what it waits for. Usually the gateway is not verified on that node, or the node has not restarted since |
| A deposit is not credited | Wait for its Cardano block to become stable. The account must be registered |
| A receipt reads `REJECTED` | It names the reason, for example `INSUFFICIENT_BALANCE`. In a batch, `#2` means payment 2 |
| A withdrawal stays `RESERVED` | Its block is not on Cardano yet, or carol's node is stopped |

More cases are in the operators' guide,
[troubleshooting](/deployment/payments-chain/#troubleshooting).

## Where to go next

| You want to | Read |
|---|---|
| Understand each setup step, or set it up with real operators | [Run a payments chain](/deployment/payments-chain/) |
| Run it on preview, preprod or mainnet | [Payments gateway runbook](/deployment/payments-gateway-runbook/) |
| Know what load it takes and what nodes it needs | [Sizing and performance](/deployment/sizing/) |
| Let a token's issuer freeze accounts or require KYC | [Asset controls](/payments/asset-controls/) |
| Make exits work with every operator gone | [State publication](/payments/state-publication/) |
| Know what the rules are and why | ADR-059 and, for batches, ADR-078 |
