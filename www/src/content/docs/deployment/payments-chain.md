---
title: "Run a payments chain"
description: "A live payments chain whose members agree, its settings in the right files, and a map of the user flows."
editUrl: "https://github.com/bloxbean/yano-x/edit/main/docs/appchain/deployment/payments-chain.md"
---
- **Goal:** set up an `asset-payments` app ledger with other operators, check
  that every member agrees, and see what users do with it: register, deposit
  from Cardano, pay, and withdraw.
- **Before you start:** read [set up an application](/deployment/configure/); this page
  uses the same ceremony (`new`, `request`, `seal`, `join`, `start`) and only
  adds what a payments chain needs. Every operator needs the same extracted
  Yano X JVM release, Java 25, `curl` and `jq`. For Part B you also need a
  source checkout of the same release (the payments client is not in the
  distribution), Node 22 and npm.
- **Outcome:** a live payments chain whose members agree, its settings in the
  right files, and a map of the user flows.

> **What works today.** The CLI sets up the ledger, but not its Cardano
> gateway (the vault scripts and settlement), which is still deployed by QA
> tooling. On the chain you build in Part A, users can **register** and
> nothing more: a deposit needs a deployed vault on L1, a transfer needs a
> balance, and withdrawals are off. For the whole user flow today, use the
> [DevKit gateway demo](#the-whole-user-flow-today-the-devkit-gateway-demo).

Yano is pre-release. The payments ledger and its Cardano gateway are under
active development; read the [production guide](/deployment/production/)
before any real funds are involved.

## What you build

<!-- illustration: payments-topology -->
- **Three members**, a threshold of 2: every block needs two signatures.
- **Member A** proposes blocks and anchors the ledger's root on Cardano.
- **Member B** also relays exits: it pays claims that became eligible for an
  exit by proof.
- **Member C** also owns settlement: it builds the `Accept` and `Settle`
  transactions and collects the other members' signatures.
- **Cardano L1** holds the vault scripts with the users' deposits, the anchor
  thread and the forced-withdrawal inbox.
- **Users** sign every action in their own Cardano wallet, through the
  payments client. The **exit app** gets their funds out with no operator.
- **Independent stores** (optional) hold published state in the `published`
  data-availability mode.
<!-- /illustration -->

The ledger itself is the first part, and the CLI sets it up. The Cardano side
(the vault scripts, the anchor thread, settlement and exit relaying) is the
second; see [the Cardano gateway](#the-cardano-gateway-not-a-cli-step-yet)
for what to use for it today.

## Part A: operators

<!-- illustration: payments-setup -->
1. **New.** The coordinator creates a draft with one `custom-plugin` chain that
   runs `asset-payments`, with the machine's settings and its deposit observer.
2. **Request.** Each operator makes a key and a member card.
3. **Seal.** The coordinator seals. `seal` checks every setting and puts it in
   its place: consensus settings in the genesis, node-local settings in every
   node's starting configuration. It refuses a setting it does not know.
4. **Join.** Everyone compares the fingerprint and key ids, then joins.
5. **Tune.** Optionally, each operator tunes their own node in
   `config/local.yaml`.
6. **Start.** Each operator starts their node; on a devnet the lead first.
7. **Status.** `status` shows the chain live, with every member in agreement.
<!-- /illustration -->

The commands below are a devnet with alice, bob and carol on one machine,
each with their own node directory (`yano-node-alice`, `yano-node-bob`,
`yano-node-carol`), node ports 13960–13962 and HTTP ports 7660–7662. On
separate machines each operator uses their own host name, the default ports
and the default node directory, `yano-node`.

### 1. Choose the settings

An `asset-payments` chain is a `custom-plugin` chain whose state machine is
`asset-payments`. Its settings are consensus settings: every member runs the
same values, and they are fixed at seal.

| Setting (under `machines.asset-payments.`) | Required | What it is |
|---|---|---|
| `domain.address-network-id` | yes | `0` for a test network, `1` for mainnet |
| `domain.network-magic` | yes | The Cardano network magic |
| `domain.genesis-id` | yes | The intent domain's genesis id, 32 bytes as hex. With a gateway, the value the vault scripts are built with (below) |
| `deposit-observer-id` | yes | The id of the deposit observer below |
| `vaults.N.asset`, `vaults.N.script-hash`, `vaults.N.address` | yes, per vault | The fixed vault set, numbered from 0: the asset (`lovelace`, or policy id and asset name), the vault script's hash and its address |
| `vaults.N.ticker`, `vaults.N.decimals` | no | Display only |
| `data-availability.mode` | no | `member-retention` (default), `published` or `none`. It cannot change after genesis; see [state publication](https://github.com/bloxbean/yano-x/blob/main/docs/appchain/STATE_PUBLICATION.md) |
| `exit-delay-ms`, `payout-observer-id`, `forced.*`, `exit-mode-observer-id`, `open-vault.*` | no | Settlement, exits and the open vault; a full gateway deployment needs them |

The ledger credits deposits that an **L1 observer** reports. Configure one of
type `asset-vault-deposit-v1` under `observers.<id>.`, with the same `domain.*`
values as the ledger, the chain id as `domain.chain-id`, and the same vaults.
The ledger refuses to start if the observer describes a different domain or
vault set.

**Where the vault values come from.** `<domain-genesis-id>`,
`<vault-script-hash>` and `<vault-address>` in the draft below describe the
Cardano gateway:

- `vaults.N.address` must be the canonical enterprise script address of
  `vaults.N.script-hash` on the chain's network (bech32 `addr_test1w…` on a
  test network, `addr1w…` on mainnet); the deposit observer refuses any other
  address.
- With a deployed gateway, the deployment derives all three. In the DevKit
  gateway demo they are in `$RUN/gw/deploy.properties` as `chain-genesis-id`,
  `vault.N.script-hash` and `vault.N.address`.
- To rehearse the ceremony without a gateway, any 32-byte hex id and any
  28-byte script hash with its matching test-network script address let the
  chain start and register accounts.

> **Warning.** ADA sent to a made-up script address can never be spent: no
> script with that hash exists to unlock it. Never deposit to a rehearsal
> vault address, on any network.

The settings for the users' side of a full deployment, such as the payments
domain API, are in the
[payments client's README](https://github.com/bloxbean/yano-x/blob/main/examples/payments-client/README.md#payments-domain-api).

### 2. The coordinator creates the draft

Give every setting with `--setting <chain>.<key>=<value>`. The shell variables
only shorten the lines:

```bash
M=pay.machines.asset-payments.
O=pay.observers.deposits.
./yano.sh appchain new paydemo --network devnet --operators alice,bob,carol \
  --chain pay=custom-plugin --answer pay.stateMachine=asset-payments \
  --setting ${M}domain.address-network-id=0 --setting ${M}domain.network-magic=42 \
  --setting ${M}domain.genesis-id=<domain-genesis-id> \
  --setting ${M}deposit-observer-id=deposits \
  --setting ${M}vaults.0.asset=lovelace \
  --setting ${M}vaults.0.script-hash=<vault-script-hash> \
  --setting ${M}vaults.0.address=<vault-address> \
  --setting ${M}vaults.0.ticker=ADA --setting ${M}vaults.0.decimals=6 \
  --setting ${O}type=asset-vault-deposit-v1 \
  --setting ${O}domain.address-network-id=0 --setting ${O}domain.network-magic=42 \
  --setting ${O}domain.chain-id=pay --setting ${O}domain.genesis-id=<domain-genesis-id> \
  --setting ${O}vaults.0.asset=lovelace \
  --setting ${O}vaults.0.script-hash=<vault-script-hash> \
  --setting ${O}vaults.0.address=<vault-address> \
  --setting pay.block.interval-ms=1000 \
  --setting pay.block.min-interval-ms=0 \
  --setting pay.block.proposer-max-messages=3000 \
  --yes
```

> **✓ You should see** `✓ Wrote ./paydemo.draft.yaml`, then `3 operators, 2
> signatures per block`.

The last two settings are node-local tuning. A draft may carry them: `seal`
gives them to every node as its starting value, and each operator may change
them later on their own node. On a devnet, a chain with an L1 observer gets
`l1.stability-depth: 2` unless the draft sets one; on the public networks
`seal` uses 36. `machines.asset-payments.min-stability-depth` (default 1) must
not exceed it.

### 3. Each operator makes a key and a member card

```bash
./yano.sh appchain request paydemo.draft.yaml --name alice --host 127.0.0.1 \
  --node-port 13960 --http-port 7660 --node-dir yano-node-alice --yes
./yano.sh appchain request paydemo.draft.yaml --name bob --host 127.0.0.1 \
  --node-port 13961 --http-port 7661 --node-dir yano-node-bob --yes
./yano.sh appchain request paydemo.draft.yaml --name carol --host 127.0.0.1 \
  --node-port 13962 --http-port 7662 --node-dir yano-node-carol --yes
```

Each operator sends their `<name>.member` card to the coordinator. A node
directory belongs to one operator: `request` refuses a directory that already
uses another operator's name. The private key stays in the node directory's
`secrets/`.

### 4. The coordinator seals

With every card beside the draft:

```bash
./yano.sh appchain seal paydemo.draft.yaml
```

> **✓ You should see**
>
> ```text
> ✓ Sealed …/paydemo.chain
>   chain pay            custom-plugin          genesis cd99adc61ddb8980…
>   chain fingerprint a6eb-e2c2-a892-48ed-a1b5-2ad3-41b4-6a02
> ```

`seal` checks the name of every setting against the configuration reference
and places it:

| Kind of setting | Example | Where `seal` and `join` put it |
|---|---|---|
| Consensus | `machines.asset-payments.*`, `observers.*`, `block.interval-ms`, `l1.stability-depth` | Sealed in the genesis; `join` writes it to `config/consensus.yaml` |
| Node-local | `block.min-interval-ms`, `block.proposer-max-messages`, `state.mpf-node-cache.max-bytes` | Each node's starting value, in `config/node.yaml` |
| Whole node | `execution.parallel.*` | Refused: each operator sets it in `config/local.yaml` |
| Connector or secret | `effects.executors.*`, any key or seed | Refused: an operator's own, in `config/local.yaml` or the environment |
| Unknown | a typo, or a removed setting | Refused: no node would read it. `seal` suggests the nearest setting when one is close |

A refusal names the chain and the setting, for example
`Chain pay: setting <key> is not a setting of this distribution, so no node
would read it`. Fix the draft and seal again; the operators' cards stay valid.

`machines.asset-payments.*` and `observers.*` are a plugin's own namespaces:
`seal` seals them as given and does not check the keys or values inside them.
The `asset-payments` plugin checks them when the node starts, and refuses to
start on a missing or invalid setting. Rehearse a new set of settings with
`./yano.sh appchain try` (same `--chain`, `--answer` and `--setting` values)
before the real ceremony.

### 5. Compare, then join

On a call, the coordinator reads out the chain fingerprint and each operator
their key id. Then each operator joins, in a script with the compared
fingerprint:

```bash
for op in alice bob carol; do
  ./yano.sh appchain join paydemo.chain \
    --expect-fingerprint a6eb-e2c2-a892-48ed-a1b5-2ad3-41b4-6a02 \
    --node-dir yano-node-$op --yes
done
```

On separate machines each operator runs only their own `join`.

> **✓ You should see** `✓ Joined paydemo (a6eb-e2c2-…) in …/yano-node-alice`,
> and the same for bob and carol.

`join` writes the node's configuration:

| File | What it holds | Who changes it |
|---|---|---|
| `config/consensus.yaml` | The sealed settings, exactly | Nobody; `join` again |
| `config/node.yaml` | Ports, peers, storage paths, the L1 network identity for observers, and the node-local settings from the draft | Nobody; `join` again |
| `config/local.yaml` | This operator's own settings. It wins over `node.yaml`; `start` refuses it if it changes a sealed setting | The operator |

### 6. Tune your own node (optional)

Tuning goes in `config/local.yaml`. Whole-node settings sit directly under
`yano.app-chain`; a chain's own sit under its item of `yano.app-chain.chains`
(the first chain is the first item). For example, parallel execution on this
node, and a larger node cache for the `pay` chain:

```yaml
yano:
  app-chain:
    execution:
      parallel:
        threads: 4
    chains:
      - state:
          mpf-node-cache:
            max-bytes: 536870912
```

Members may use different values; a change takes effect at the next `start`.
Every key, its default and when to change it are in the
[node-local tuning table](https://github.com/bloxbean/yano-x/blob/main/docs/APP_CHAIN_USER_GUIDE.md#71-node-local-tuning).
For measured throughput and node sizes, see
[sizing and performance](/deployment/sizing/). Set the JVM heap explicitly, for example
`JAVA_OPTS=-Xmx2g`; `start` sets none.

### 7. Start, and check

Each operator starts their node; on a devnet, the lead (alice) first:

```bash
./yano.sh appchain start --node-dir yano-node-alice --timeout 240
./yano.sh appchain start --node-dir yano-node-bob --timeout 240
./yano.sh appchain start --node-dir yano-node-carol --timeout 240
```

> **✓ You should see** `✓ Created this application's Cardano devnet (you are the
> lead)` and `✓ Node alice is up at http://127.0.0.1:7660`; on bob's and
> carol's nodes, `✓ Downloaded the devnet genesis from the lead (alice)`.

Wait until the application is live:

```bash
./yano.sh appchain status paydemo --node-dir yano-node-alice --wait live --timeout 300
```

> **✓ You should see**
>
> ```text
> paydemo  chain fingerprint a6eb-e2c2-a892-48ed-a1b5-2ad3-41b4-6a02
>   Draft ─ Members ─ Sealed ─ Starting ─ [Live]
>   members online 3/3
>   chain pay            height 0      members agree  members 3, 2 signatures  anchoring: not set up
> ```

Check that every member has the same height and state root, through each
member's own node:

```bash
for port in 7660 7661 7662; do
  curl -fsS "http://127.0.0.1:$port/api/v1/app-chain/chains/pay/status" \
    | jq -c '{tipHeight, stateRoot, poolSize}'
done
```

> **✓ You should see** the same `tipHeight` and `stateRoot` on every line.

Read the ledger's own view of its settings, vaults and data-availability mode
from the payments domain API:

```bash
curl -fsS http://127.0.0.1:7660/api/v1/plugins/org.yanoproject.x.asset-payments/chains/pay/payments/info | jq .
```

**Which calls need the API key.** A node set up with `join` has an API key
(`<node-dir>/secrets/api.key`) but leaves broad API authentication off. Reads,
such as the chain status and the payments domain API, and message submissions
are then public, and the node ignores the `X-API-Key` header on them.
Privileged operations, such as the admin API (pause, resume, force-anchor,
members) and the effect operations, need the node's full key in `X-API-Key`.
Read it without printing it: `API_KEY=$(cat yano-node-alice/secrets/api.key)`.
With `yano.app-chain.api.auth.enabled: true` every call needs a key (user
guide §12).

A chain made this way records deposits only at the configured vault
addresses, and cannot pay withdrawals until the Cardano gateway is deployed
(next section).

### The Cardano gateway: not a CLI step yet

> **Not a CLI step yet.** `yano.sh appchain` does not deploy the gateway: the
> vault scripts, their reference scripts, the nullifier shard threads, the
> exit-mode thread, the forced-withdrawal inbox, script anchoring and the
> settlement executor. A CLI step is planned as a follow-up.

The reason is an ordering problem. The vault and exit scripts are built with
the chain's genesis identity, and the chain's genesis settings name the vault
script hashes, so the two must be derived together and published to L1 in a
fixed order. The QA tooling does this today; the operator CLI does not yet.

What to use today:

- **To see the whole lifecycle** (register, deposit, pay, withdraw to `PAID`):
  the [DevKit gateway demo](https://github.com/bloxbean/yano-x/blob/main/qa/harness/asset-gateway/DEVKIT_DEMO.md),
  `qa/harness/asset-gateway/devkit-demo.sh`; see
  [the whole user flow today](#the-whole-user-flow-today-the-devkit-gateway-demo).
  It deploys every script on a Yaci DevKit devnet and starts three members in
  the topology above. It is for QA and demonstrations only: every key in it
  is a fixed, public devnet key.
- **To learn the settings** of settlement, `Accept`, exit relaying and the
  forced inbox: the
  [asset gateway plugin README](https://github.com/bloxbean/yano-x/blob/main/capabilities/asset-gateway-cardano/README.md).
- **For the exit drills** (stale anchor, censored request, prolonged pause):
  [the exit-mode demo](https://github.com/bloxbean/yano-x/blob/main/qa/harness/asset-gateway/DEVKIT_EXIT_MODE_DEMO.md).

## Part B: users

> **On the chain from Part A, only Register works.** A deposit needs a
> deployed gateway vault on L1, which is still harness-only; a transfer then
> needs a balance; and withdrawals are off. For the whole flow (deposit,
> transfer, withdraw or exit), use
> [the DevKit gateway demo](#the-whole-user-flow-today-the-devkit-gateway-demo).

Users never run a node. They use a Cardano wallet that supports CIP-30
`signData` and the
[payments reference client](https://github.com/bloxbean/yano-x/blob/main/examples/payments-client/README.md), a
web app that talks to one member's node. Run it from a source checkout of the
same release (Node 22 and npm) against a member's HTTP port:

```bash
cd examples/payments-client
npm ci --legacy-peer-deps
PAYMENTS_NODE_URL=http://127.0.0.1:7660 npm run dev   # http://localhost:5174
```

The dev server exits if port 5174 is already in use; choose another with
`PAYMENTS_CLIENT_PORT`, for example `PAYMENTS_CLIENT_PORT=5175`.

The wallet must be on the chain's Cardano network: the client refuses a
wallet whose network id differs from `domain.address-network-id`. Registering
needs only a `signData` signature, so on a test network any CIP-30 wallet on
network id 0 can register, including DevKit's browser wallet
(`?devkit=http://localhost:10000/wallet-sdk.js` on the dev server's URL).

### The whole user flow today: the DevKit gateway demo

The [DevKit gateway demo](https://github.com/bloxbean/yano-x/blob/main/qa/harness/asset-gateway/DEVKIT_DEMO.md)
deploys the vault scripts, threads and settlement on a running Yaci DevKit
and starts three members on fixed ports: HTTP 7480–7482 and node-to-node
13750–13752. From a source checkout, with an unpacked distribution:

```bash
export DIST=<unpacked yano-x-jvm directory> RUN=/tmp/gw-demo
qa/harness/asset-gateway/devkit-demo.sh start
cd examples/payments-client
PAYMENTS_NODE_URL=http://localhost:7480 PAYMENTS_CLIENT_PORT=5185 npm run dev -- --strictPort
```

Open `http://localhost:5185/?devkit=http://localhost:10000/wallet-sdk.js`,
connect DevKit's wallet, and follow the steps below. The demo is for QA and
demonstrations only: every key in it is a fixed, public devnet key.

<!-- illustration: payments-deposit -->
1. **Register.** Connect the wallet and register. The wallet signs a register
   intent; there is no L1 transaction and no fee. The account id comes from
   the wallet's key.
2. **Build.** For a deposit, the client fetches the vault address and datum
   and an unsigned transaction built from the wallet's own UTxOs, and checks
   that transaction itself before anything is signed.
3. **Sign and submit.** The wallet signs and submits the deposit to Cardano.
4. **Observe.** Once the L1 block is stable, the deposit observation goes into
   an app block, and every member checks it against its own L1 view.
5. **Credited.** The deposit's record reads `CREDITED` and the balance is
   available, with a proof.
6. **Transfer.** To pay another account, the wallet signs a transfer intent.
   Once final, the receipt reads `ACCEPTED`, or `REJECTED` with a reason.
<!-- /illustration -->

### Register an account

Connect the wallet and choose **Register**. The wallet shows a `signData`
payload; the client's review sheet shows what it means. The account id, such
as `acct_test1…`, is fixed at registration and is not an L1 address. Anyone
can pay it by the account id or by any address of the same key.

### Deposit from Cardano

Choose **Deposit**, the asset and the amount. The client reads
`deposit-instructions` and `deposits/build` from the domain API, decodes the
transaction, and refuses it unless it pays exactly the vault it read at
startup, with the datum it computed and change back to the wallet. The wallet
signs (`signTx`) and submits it. The **Activity** card follows the deposit to
`CREDITED`. On the DevKit demo that takes a few seconds after its L1 block.

### Transfer

Choose **Send**, give the recipient's account id or address and the amount,
check the review and sign. The receipt is `ACCEPTED` once the block is final.
A **session key** lets the browser pay small amounts within limits you set,
without a wallet prompt; it can never withdraw.

### Withdraw

<!-- illustration: payments-withdrawal -->
1. **Request.** The wallet signs a withdraw intent for an amount and a Cardano
   address.
2. **Reserve.** The ledger reserves the amount and records a claim,
   `RESERVED`, which joins a settlement batch (`SETTLING`).
3. **Settle.** Once the reserving block is anchored, the settlement owner
   builds a `Settle` transaction; every member checks it before it co-signs.
4. **Paid.** The payout observer sees the payout on L1, and the claim becomes
   `PAID` with the L1 transaction id.
<!-- /illustration -->

Choose **Withdraw**, the amount and the destination address. The tracker shows
`RESERVED`, `SETTLING` and `PAID`, with a link to the L1 payout. On the DevKit
demo a withdrawal is paid 30 to 50 seconds after it is signed. A token
withdrawal too small to pay its own minimum ADA is refused before signing, and
an existing one is shown as **Payable by exit**.

### Exit without the operators

A user never depends on the operators to get funds out:

- **A claim that is not settled** stays `RESERVED` in the anchored state. After
  the exit delay (`exit-delay-ms`, 24 hours by default, between 6 hours and 30
  days), anyone can pay it by proof with an `Exit` transaction, which the vault
  script checks on chain. A member running the exit relayer does this
  automatically.
- **If the operators stop**, a user posts a forced withdrawal request to the
  inbox on L1. If the ledger does not record it by its deadline (72 hours by
  default), or the anchor goes stale past its heartbeat timeout, or the ledger
  stays paused too long, anyone can put the deployment into **exit mode** on
  L1. The last anchored root is frozen, and each user withdraws their balance
  by proof against it, signing with their own key.

The [exit app](https://github.com/bloxbean/yano-x/blob/main/examples/exit-app/README.md) builds these transactions
from L1 and from proofs: proofs the payments client saved in the browser
(on by default), proofs served by any node that still runs, or, in the
`published` mode, proofs rebuilt from the
[published state](https://github.com/bloxbean/yano-x/blob/main/docs/appchain/STATE_PUBLICATION.md). It holds no key; the user's wallet
signs.

## Troubleshooting

| You see | What it means and what to do |
|---|---|
| `Chain pay: setting … is not a setting of this distribution` from `seal` | A typo or a removed setting. Fix it in the draft (`seal` suggests the nearest setting when one is close) and seal again. |
| `Chain pay: setting … belongs to the whole node, not one chain` | A whole-node setting such as `execution.parallel.*`. Remove it from the draft; each operator sets it in `config/local.yaml`. |
| The node does not start, and `logs/node.log` names a `machines.asset-payments.*` or `observers.*` setting | `seal` does not check values inside these namespaces. Fix the value in the draft and seal a new application; the observer must describe exactly the ledger's domain and vault set. |
| `config/local.yaml changes sealed consensus settings: …` from `start` | Your local file sets a sealed setting, such as a `machines.asset-payments.*` key. Remove it. |
| Members show different heights or roots | Compare `status` on every member. A member with different plugins or settings cannot agree; install the sealed release and `join` again. |
| A deposit stays uncredited | The L1 block is not stable yet, the account was not registered, or the deposit did not pay a configured vault with the exact datum. The deposit's record (`vaults/{vaultId}/deposits/{txId}/{index}`) says which. |
| A withdrawal stays `RESERVED` | No settlement runs on this chain: the gateway is not deployed (see above), or its reserving block is not anchored yet. |

**Next:** [sizing and performance](/deployment/sizing/), the
[production guide](/deployment/production/), and
[asset controls](https://github.com/bloxbean/yano-x/blob/main/docs/appchain/ASSET_CONTROLS.md) for issuer-controlled tokens.
