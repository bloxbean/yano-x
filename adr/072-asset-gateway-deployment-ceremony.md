# ADR-072 — Deploying the asset gateway with the app-ledger ceremony

- **Status:** Proposed (2026-12-11, r1). Design only; no implementation.
- **Extends:** ADR-059 (the Cardano asset gateway and the `asset-payments` ledger), ADR-065 (the open
  vault) and ADR-056 (simple app-chain setup: `new`, `request`, `seal`, `join`, `start`, `anchor`).
- **Amends:** ADR-056 D2 (how a payments chain's genesis id is computed, and that `join` re-derives
  the gateway values instead of trusting them), 059-D4 (who chooses the domain's genesis id) and
  065-§15 item 3 (dedicated vaults read the bootstrap and anchor gates).
- **Related PRs:** #180 (`feat/appchain-cli-payments-settings`, `a5cc9eb35`: seal places and checks a
  custom-plugin chain's settings), #191 (`docs/payments-chain-guide`, `b39c7ec99`: the payments chain
  guide that found the gap), #186 (ADR-071, `56a301a9a`: bounded live state; its M5 moves payments
  intents to a replay window).
- **Evidence base:** `origin/integ/payments-final` at `71bc60519`, which merges #180 into the
  payments stack. Every Yano X path and line below was read at that commit unless another commit is
  named. The guide check's logs (an agent following #191 on a three-member devnet with the
  `yano-x-jvm-0.1.0-pre6` distribution) are quoted in §1.1.
- **Numbering note:** Yano X uses 057–061 and 065–071 (067–071 are open PRs #140, #146, #171, #178
  and #186); core Yano uses 062–064. 072 is unused in `adr/` on every remote branch of both
  repositories, in every pull request title (open or closed) and in every remote branch name
  (checked 2026-12-11).
- **Preview rule:** Yano X has no production deployment. Formats change in place: no new version
  numbers, no compatibility path for hand-entered gateway settings (AGENTS.md). New chains only.
- **Stacking:** implementation starts after ADR-071 M5 has merged into the payments stack (§8, M0).
- **Risk:** high. It changes how a payments chain's genesis id is computed, adds a consensus credit
  gate to dedicated vaults, and adds operator commands that submit Cardano transactions that lock
  value in scripts.

**Notation.** `059-D8b`, `065-D6`, `056-D2` name items of those ADRs; plain D1, I66 are this ADR's.
Invariant numbers continue the shared gateway series (059: I1–I33, 061: I34–I48, 065: I49–I58,
066: I59–I65). No validator code changes: every script keeps its parameters and bytes.

## 1. Context

### 1.1 The problem

ADR-056 gave operators one ceremony for an app ledger, and #180 made `seal` place and check a
custom-plugin chain's settings, so an `asset-payments` ledger can now be set up with standard
commands. Its Cardano side cannot. The vault scripts, their nullifier shards, the exit-mode thread,
the forced-withdrawal inbox, the reference scripts and the settlement executor's pins are produced
only by QA tooling: `qa/harness/asset-gateway/GatewayDevnet.java` (`derive`, `publish-refs`,
`boot-shards`, `boot-exit`, `floor-topup`, state in `deploy.properties`) driven by
`qa/harness/asset-gateway/devkit-demo.sh`.

The #191 guide says so (`docs/appchain/deployment/payments-chain.md` at `b39c7ec99`, lines 15 and
326–333) and tells operators to rehearse with "any 32-byte hex id and any 28-byte script hash with
its matching test-network script address" (line 104). An agent followed it with three operators on a
devnet:

- `new`, `request` ×3, `seal`, `join` ×3 and `start` ×3 succeeded; `status` showed `members agree`,
  height 0 and `anchoring: not set up` (logs `01-new.log` to `06-status.log`).
- The draft carried a hand-chosen `domain.genesis-id` (`364a2208…`), vault script hash (`3f182fdf…`)
  and address. The sealed chain's genesis id was `bd50f98f…`; `payments/info` reported the intent
  domain's genesis id as the hand-chosen `364a2208…`, the vault as `ACTIVE` with
  `"depositsEnabled": true`, and `"withdrawalsEnabled": false` (`08-info.json`).
- In the payments client, the user registered (`register outcome ACCEPTED`). The deposit dialog then
  built an unsigned transaction paying 25 ADA to that vault address with the node's verdict
  `CREDITED at admission` (`partb/run1.log`, `partb/b3-deposit.png`). No script with that hash
  exists, so ADA sent there could never be spent. The agent did not sign.

So on a chain built with the standard tooling, users can register but cannot deposit, transfer or
withdraw, and the tooling offers a deposit that would lock funds.

### 1.2 The cycle, exactly

**What the gateway scripts are parameterized with.** `capabilities/asset-gateway-onchain/README.md`
lists every script's parameters; the ones that matter here:

| Script | Chain identity it pins | Seeded (one-shot) values it pins |
|---|---|---|
| `AssetVaultValidator` (`AssetVaultValidator.java:72-121`) | `gatewayDomainId`; the anchor identity: `anchorThreadPolicyId`, `anchorThreadAssetName`, `anchorScriptHash`, `chainGenesisId`, `applicationId`, `commitmentProfileId`, `formatFingerprint` | `shardThreadPolicyId`, `exitModeThreadPolicyId`, `exitModeScriptHash` |
| `ForcedInboxValidator` (`ForcedInboxValidator.java:47-68`) | `gatewayDomainId`, the anchor identity | `exitModeThreadPolicyId` |
| `ExitModeThreadValidator` (`ExitModeThreadValidator.java:46-73`) | the anchor identity | `exitModeThreadPolicyId`, `forcedInboxPolicyId` |
| `AssetShardValidator` (`AssetShardValidator.java:37-40`) | none | `shardThreadPolicyId`, `vaultScriptHash` |
| `AssetShardThreadPolicy`, `ExitModeThreadPolicy`, the anchor's `AnchorThreadPolicy` | none | a seed outpoint each |

`gatewayDomainId` is `GatewayIds.domainId(network id, magic, chain id, genesis id, application id,
profile id, version)` (059-D4), where the genesis id is the setting `domain.genesis-id`
(`AssetPaymentsSettings.java:516-521`, `DomainSettings.java`). `chainGenesisId` must be the genesis
id the anchor datum carries: the chain's **effective** state genesis id, "the configured
`state.genesis-id` with the framework's application profiles mixed in"
(`capabilities/asset-gateway-cardano/README.md`, "The anchor's genesis id"). The runtime folds
`withApplicationProfile` over the block-message-root configuration, the finalized-message index and,
when enabled, the snapshot identity (`AppLedgerRuntime.java:643-660, 753`).

**What goes into the genesis id.** For a chain whose machine does not derive its own id,
`seal` computes the configured id as
`SHA-256("yano-x-appchain-genesis-v1\0" ‖ invite ‖ 0 ‖ chainId ‖ 0 ‖ canonical({settings, composite}))`
over every sealed consensus setting of the chain except the genesis id itself
(`SealCommand.java:102-107`, `SealedApp.java:181-187`, `AppChainProjectResolver.java:771-799`,
056-D2). `machines.*` and `observers.*` are sealed as consensus settings
(`AppChainSealResolver.java:121-137`). An `asset-payments` chain's settings include
`machines.asset-payments.vaults.N.script-hash` and `.address`, and the deposit observer's copies of
them; the address must be the canonical enterprise script address of the hash
(`AssetVaultDepositSettings.java:41, 193`).

**The cycle.** vault hash → (vault parameters) → `chainGenesisId` = effective id → configured id →
sealed settings → vault hash. A hash cannot contain itself, so no value satisfies both. The domain
genesis id has the same shape if it is meant to be the chain's.

**A second ordering problem.** The vault pins `anchorThreadPolicyId`, which is
`AnchorThreadPolicy(seed)`. Under ADR-056 the anchor wallet is created by `appchain anchor`, after
`start` (`AnchorCommand.java:109-121`), and the node picks its seed at bootstrap
(`ScriptAnchorService.java:578`). The shard and exit-mode policies need seeds too. Seeds are UTxOs,
so the L1 must exist before the vault hash can be known. On `network: devnet` the L1 does not exist
until the lead's first `start` (056-D11, `Devnet.java:18-20`).

### 1.3 How the QA tooling avoids it

The harness never computes the genesis id from settings. Every node is started with a fixed
configured `state.genesis-id` (`m4-lib.sh:69`, `GatewayDevnet.java:128, 2022`), so the effective id
is known in advance. `devkit-demo.sh` pins it (`CHAIN_GENESIS`, line 39), derives the scripts from
it and fresh seeds (`gw derive`, line 142; `GatewayDevnet.java:810-…`), starts the nodes, and stops if
the node reports another effective id (lines 160–165). The seeds are funded before derivation
(`gw distribute`). That works for QA, but the genesis id then commits to none of the chain's
settings, which is the property 056-D2 added.

### 1.4 Other facts the design must respect

- **The one-shot policies do not pin where their tokens go.** `AssetShardThreadPolicy` and
  `ExitModeThreadPolicy` check the seed, the minted names and the datum, but "cannot pin the shard
  address" / "the thread address" (`AssetShardThreadPolicy.java:25`, `ExitModeThreadPolicy.java:21`).
  A deployer can mint them elsewhere; then no payout and no exit mode is possible for that vault.
  The `asset-shard-bootstrap-v1` observer checks the shards' placement, but for dedicated vaults the
  ledger does not read it: "The D8c shard-bootstrap gate and the D8b anchor gate are observed but not
  yet read by the payments ledger for dedicated vaults" (065-§15). Only the open vault gates credit
  on them (`AssetPaymentsStateMachine.java:1224-1240`). A dedicated vault's `depositsEnabled` is its
  registry status alone (`AssetPaymentsDomainApi.java:332`).
- **The launch rule (059-R5, I24).** The forced inbox's policy follows from the domain parameters, a
  request needs no anchor, and L1 delivery starts at a node's tip. A request minted before the
  chain follows L1 is never recorded; nodes that settle or anchor refuse to start while one exists
  before the first anchor, and the remedy is "redo the ceremony with fresh seed outpoints"
  (`capabilities/asset-gateway-cardano/README.md`, "The forced inbox at launch").
- **No post-genesis vaults yet.** Adding a vault changes the observers' consensus settings and waits
  on framework addition 7, observer profiles versioned by height (059 §7, M4b; 065-§1.2).
- **A pinned anchor identity already exists.** `anchor-profile.pinned.*` fixes thread policy, asset
  name, script hash, genesis id, application id, profile and fingerprint, and the node then
  bootstraps only from the wallet UTxO whose one-shot policy is the pinned one
  (`AnchorProfileSettings.java:38-44`, `ScriptAnchorService.java:568-600`, 059-D8b).
- **The derivations exist as pure code.** The support library derives the vault, the escape hatch,
  the open vault, CIP-113 custody and the shards from committed templates with no UPLC toolchain
  (`DedicatedVaultScripts`, `EscapeHatchScripts`, `OpenVaultBackend`, `ProgrammableBackend`,
  `ShardBackend`, `FlatTemplates` in `capabilities/asset-gateway-cardano-support`). The settling
  executor already refuses to start on a vault that is not the derived one
  (`AssetPaymentsSettings.java:745-795`), and the exit app's builder re-derives every pinned script
  from its manifest (`examples/exit-app/builder/.../ManifestDerivations.java`). The seeded policy
  derivations are still only in the harness (julc `applyParams`).
- **Seal already runs plugin code.** #180 constructs a custom-plugin chain's machine from the
  distribution's bundles at seal (`AppChainProjectResolver.java:254, 328-…`).
- **Exit timing.** The escape hatch's timeouts have script-enforced minimums (24 h heartbeat and
  forced deadline, 72 h maximum pause) and the exit delay is at least 6 h; DevKit runs on the wall
  clock and cannot advance time (`qa/harness/asset-gateway/DEVKIT_EXIT_MODE_DEMO.md`).

## 2. Goals and non-goals

**Goals**

1. Operators deploy, verify and run a payments chain's Cardano gateway with standard `yano.sh
   appchain` commands, multi-party, on DevKit, a devnet, preview, preprod and mainnet.
2. The genesis id keeps committing to everything consensus depends on (056-D2).
3. Nothing derivable is typed by hand, and every operator checks every derived value independently
   before joining.
4. Funds are never locked: the ledger never credits, and the client never offers, a deposit to a
   vault that cannot pay out or exit.
5. Users and third parties discover the vaults and the deployment from the node and can re-derive
   every script themselves.
6. Every step is safe to repeat and to interrupt.

**Non-goals**

- Any validator change, or a new custody profile.
- Post-genesis vaults (059 M4b) and vault migration.
- CIP-113 vaults and issuer controls through the ceremony (Q6). The plan format leaves room for them.
- Sending any transaction to preview, preprod or mainnet as part of this ADR. Public-network steps
  are design; a rehearsal needs the maintainer's authorization.

## 3. Threat model and trust assumptions

**Parties**

| Party | Trusted for | Not trusted for |
|---|---|---|
| Coordinator (runs `new` and `seal`) | liveness of the ceremony | any sealed value: operators re-derive (D4) |
| Deployer (one operator; runs `gateway prepare` and `gateway deploy`, first anchor leader) | paying for and submitting the bootstrap transactions | where tokens go, which scripts are published: every operator and the ledger verify (D4, D6) |
| Operators (members) | a threshold of them, as in 059 §3 (`FEDERATED_COSIGNED_WITH_ESCAPE_HATCH`) | |
| L1 API used before start (Blockfrost-compatible) | nothing for safety; a lie only makes a step fail or stall | |
| Node serving `payments/info` and the deployment manifest to users | nothing: registry and readiness come with state proofs; the manifest is pinned by digest and re-derivable | |
| Users | their own keys | |

**Secrets:** member keys, the anchor wallet, the deployer wallet (`secrets/gateway.key`), fee
wallets of the settlement owner and relayers. All stay in node directories; none is sealed, printed
or sent.

**Attacks and where they stop**

1. The coordinator seals a vault address of a script it controls, or alters any derived value. Every
   `join` re-derives and refuses (I68). The fingerprint alone does not catch it: it only shows that
   everyone has the same file.
2. The coordinator seals unsafe plan parameters (short timeouts, a different deployer). The
   scripts enforce their bounds; `join` shows the gateway summary and every operator confirms it on
   the call where they compare fingerprints (D5).
3. The deployer mints shard or exit-mode tokens to an address of its own, or never deploys. The
   ledger's readiness gate never opens (I71), `gateway verify` fails, and no user is offered a
   deposit. Liveness only; the remedy is a new ceremony (D9).
4. The deployer spends a seed elsewhere. As 3.
5. An insider mints a forced request before the nodes follow L1 (059-R5). The existing start check
   refuses; the remedy is a new ceremony with fresh seeds (D9).
6. A node serves a false vault address or manifest to users. The client checks the registry entry's
   state proof (as today) and the readiness record's proof (D8); the exit app pins the manifest
   digest and re-derives every script.
7. Someone removes the reference scripts. Exits need them (an applied vault is 15,452 bytes, near the
   16,384-byte transaction limit, `BUDGETS.md`), so on public networks they sit at an unspendable
   address (D5, Q1).

**Assumption:** a deposit sent to a vault address outside the client before readiness is recorded
uncredited (D6). It is recoverable once the gateway is ready (exit mode's `RefundUncredited`, or a
governed sweep when one exists), and lost only if the gateway is never deployed (§11, R1).

## 4. Pinned references

Internal only; no external specification is relied on.

- ADR-059 at `71bc60519`: D4 (identifiers and the acyclic derivation order), D8b (pinned anchor
  identity and the deposit gate), D8c (nullifier layout and the bootstrap gate), D8g (escape hatch,
  R1–R5, §8 timeouts), D14 (the ledger's settings), §7 framework addition 7.
- ADR-065 at `71bc60519`: D5 (observers), D6 (the open vault's credit gate), §15.
- ADR-056 at `71bc60519`: D2, D10, D11, D12.
- ADR-071 at `56a301a9a` (PR #186): §11 M5.
- Costs use the repository's own figures: applied script sizes from
  `capabilities/asset-gateway-onchain/BUDGETS.md` ("Script sizes"), the 4,310 lovelace-per-byte
  figure used by `AssetPaymentsSettings` and the reference-output sizing of `GatewayDevnet.publishRefs`
  (`(bytes + 400) × 4,310 + 1,000,000` lovelace). They are estimates, not measured on a public network.

## 5. Decisions

### D1. The genesis id commits to the gateway's inputs, not to the values derived from them

The cycle is broken by moving the line between what is chosen and what is derived:

- A **gateway plan** (D2) holds every input of the derivation: the assets, the seeds, the timeouts,
  the backend and the other script parameters a deployment chooses.
- The **derived values** are a pure function `Derive(G_eff, plan, S)` of the effective genesis id,
  the plan and the chain's other sealed settings, over the templates of the sealed plugin bundles:
  the domain id and `domain.genesis-id`, every policy id, script hash and address, and the gateway
  blocks of the ledger, the observers, the pinned anchor and the executor (D3 lists them).
- The configured genesis id is computed exactly as 056-D2 says, over the sealed settings **with the
  plan and without the derived keys**: `G_cfg = SHA-256(domain ‖ invite ‖ 0 ‖ chainId ‖ 0 ‖
  canonical({settings \ derived, composite}))`. `G_eff = Effective(G_cfg, S)` is the runtime's fold
  (§1.2), extracted into one shared function. Then `seal` computes `Derive(G_eff, plan, S)` and writes
  the derived keys into the sealed settings. The fingerprint covers them.

The genesis id therefore still commits to everything: the derived values are a function of what it
covers, so two chains with the same genesis id have the same gateway. The domain's genesis id is
always `G_eff` (amends 059-D4's "genesis id" to mean the chain's effective one), so the domain id, the
anchor datum and the vault parameters agree by construction.

Seeds are inputs, so they must exist before `seal`: D2 creates them in one transaction with
`gateway prepare`, before sealing. This is the "pre-genesis domain id" option done so that the id is
the chain's own: the vault's `chainGenesisId` must equal the anchor datum's genesis id, which is
`G_eff`, so any separate pre-genesis id would have to be the chain's genesis id anyway.

*Rejected:* a fixed configured id like the harness's (commits to nothing); a two-phase seal (either the
second phase changes the id, which is this decision, or the id does not cover the gateway); a governed
post-genesis binding (needs framework addition 7, which 059 and 065 deferred); a thread token in place
of the genesis id (a script change, and the token's policy is seeded too, so seeds would still be
needed before the vault hash). §14 has the full comparison.

### D2. The gateway plan, and one seed transaction

A payments chain's draft gets a `gateway:` block. Everything in it is chosen; nothing derived may
appear in the draft (`seal` refuses a draft that sets a derived key, I67). Illustrative shape:

```yaml
chains:
  - id: pay
    recipe: custom-plugin
    answers: {stateMachine: asset-payments}
    gateway:
      deployer: alice                 # the operator who prepares and deploys; first anchor leader
      seed-tx: 5f3c…e1                # written by `gateway prepare`; do not edit
      shard-backend: julc             # julc | aiken
      vaults:                         # dedicated vaults, in order
        - {asset: lovelace, ticker: ADA, decimals: 6}
        - {asset: <policy id>.<asset name hex>, ticker: USDM, decimals: 6}
      open-vault: {backend: aiken}    # optional (ADR-065); its genesis lanes as today
      escape-hatch: {heartbeat-timeout-ms: 259200000, forced-deadline-ms: 259200000,
                     max-pause-ms: 604800000}
      exit-delay-ms: 86400000
```

- The plan's script parameters (continuation floor, batch caps, exit-delay bounds, mint window,
  anchor validity window) default to the profile's values, as `GatewayDevnet.derive` uses them
  today; a plan may set them within the scripts' bounds.
- **One seed transaction.** `gateway prepare` (D5) builds one transaction whose outputs are the seeds,
  in a fixed role order: output 0, the anchor thread, paid to the deployer's anchor wallet; output 1,
  the exit-mode thread; then one shard set per dedicated vault in vault order; then the open vault's
  shard set; each paid to the deployer wallet. The plan records only the transaction id; the roles
  follow from the plan. A one-shot policy needs a distinct seed per policy, and one transaction gives
  them all with one confirmation.
- **Sealed form.** `seal` writes the plan into the chain's sealed settings under a `gateway.`
  namespace that the gateway plugin declares as a consensus extension namespace, so the existing
  genesis-id input covers it with no new field. ADR-061 and ADR-066 fields (CIP-113 vaults, controls,
  component id) have reserved places; only the component id is supported in this ADR (Q6, Q7).

### D3. One derivation, used by seal, join, the node, verify, the exit app and QA

- `GatewayDerivation` in `capabilities/asset-gateway-cardano-support` (a pure library) takes
  `(G_eff, plan, S)` and returns every derived value in 059-D4's order: seeds → domain → escape hatch
  (exit-mode policy, inbox, exit-mode validator) → per vault `VaultId`, shard policy, vault, shard →
  open vault → anchor identity. It adds the seeded-policy derivations the support library lacks today,
  from the same committed templates.
- It also returns the **expansion**: the derived settings in their places:
  - `machines.asset-payments.*`: `domain.*`, `vaults.N.*`, `open-vault.*`, `forced.*`, observer ids;
  - `observers.<id>.*` of `asset-vault-deposit-v1`, `asset-vault-payout-v1`, `asset-anchor-v1`,
    `asset-shard-bootstrap-v1`, `asset-exit-mode-v1` and `asset-forced-withdrawal-v1`;
  - `anchor.mode = script` and `anchor-profile.pinned.*`;
  - the executor's non-secret pins as node-local settings (`effects.executors.asset-settlement.*`
    without `owner`, fee wallets or other keys; D5 sets those per node).

  The set of keys the expansion writes is **the derived set**. Settings the draft may still set (for
  example `machines.asset-payments.max-intent-ttl-ms`) are outside it.
- Seal reaches it through the plugin catalog, as #180 reaches the machine: the gateway bundle
  contributes a seal-time derivation, and `AppChainSealResolver` asks every selected bundle for one.
  The generic seal code knows nothing about payments (AGENTS.md: optional behavior crosses the plugin
  catalog).
- `Effective(G_cfg, S)` moves out of `AppLedgerRuntime` into one function that the runtime and seal
  share. Seal computes it twice, with and without the derived keys, and refuses if they differ (I66).
- `GatewayDevnet derive` and the exit app's manifest checks call the same library; the harness keeps
  only user-side drill commands (M4).

### D4. Four independent checks of the derived values

| Where | What it recomputes | On mismatch |
|---|---|---|
| `seal` | `G_cfg`, `G_eff`, `Derive`; that no draft key is derived; the plan's bounds | refuses to seal |
| `join` (every operator, offline) | the same, from the sealed file and its own distribution's bundles (whose digests `join` already checks, 056-D2) | refuses to join |
| node start | the gateway bundle recomputes `Derive` from the runtime's `G_eff` and the sealed plan and compares every derived key; the ledger checks `domain.genesis-id = G_eff` against its context's identity | refuses to start |
| `gateway verify` (every operator, against its own node's L1 view) | the L1 state: D5 | reports, and `status` shows the gateway not ready |

`join` re-deriving amends 056-D2's "join never re-resolves": it does not re-resolve anything, it
checks a pure function and refuses; with identical bundles it cannot interpret the file differently.

### D5. The ceremony: commands, who signs, who pays

A new verb group, `yano.sh appchain gateway`, plus small changes to `new`, `seal`, `join` and
`anchor`. Full sequence for three operators, alice (lead and deployer), bob and carol:

| # | Who | Command | What it does |
|---|---|---|---|
| 1 | coordinator | `new paydemo --network devkit --operators alice,bob,carol --chain pay=custom-plugin --answer pay.stateMachine=asset-payments --gateway pay.deployer=alice --gateway pay.vaults=lovelace:ADA:6` | writes the draft with the `gateway:` block |
| 2 | each operator | `request paydemo.draft.yaml` | unchanged |
| 3 | deployer | `gateway prepare paydemo.draft.yaml [--chain pay] [--l1 <url>]` | creates `secrets/gateway.key` and the anchor wallet if absent; shows both addresses and the cost; funds them (DevKit and devnet faucets) or waits for funds; builds, signs and submits the seed transaction; waits for the network's stability depth; writes `seed-tx` into the draft |
| 4 | coordinator | `seal paydemo.draft.yaml` | D1, D4; prints the gateway summary (assets, vault addresses, deployer, seed transaction, timeouts) after the fingerprint |
| 5 | each operator | `join paydemo.chain --expect-fingerprint …` | D4; on the call, operators also read out the gateway summary's vault address and deployer |
| 6 | each operator | `start` | unchanged; nodes follow L1 from now on (the launch rule's precondition) |
| 7 | deployer | `anchor paydemo --chain pay` | the existing step; with a sealed gateway the node has the pinned identity, so its bootstrap consumes seed output 0 only; refuses on any node other than the deployer's until the thread exists |
| 8 | deployer | `gateway deploy paydemo --chain pay` | mints the exit-mode thread and each shard set, publishes the reference scripts, pays each vault's floor top-up, each step only after checking L1 (D9); writes the public deploy record `paydemo.pay.gateway.json` (seed, bootstrap and reference-script outpoints) |
| 9 | each operator | `gateway verify paydemo.pay.gateway.json` | checks with its own node: every seed spent by its role's transaction; 16 shard tokens per vault at the derived shard address with the empty-root datum; the exit-mode thread at the exit-mode address with `NORMAL`; the anchor thread pinned and advanced; each reference output holds exactly the derived script bytes at the expected address; the floor top-ups; then waits for the ledger's readiness (D6); imports the record and prints the manifest digest |
| 10 | operators | `gateway role owner` (one operator), `gateway role relayer` (one or more) | writes the executor role into `config/local.yaml`, creates the fee wallet in `secrets/`, funds it (DevKit, devnet) or waits; every member co-signs by default |
| 11 | anyone | `status` | adds `gateway: ready` (from committed facts), the manifest digest to compare, and the roles |
| 12 | anyone | `gateway manifest paydemo --chain pay` | writes the `yano-x-exit-manifest/v1` for the exit app (the node serves the same, D8) |

**Who signs and who pays**

| Step | Signs | Pays (estimates, §4) |
|---|---|---|
| seed transaction | deployer wallet | fee; the seeds' ADA carries into the mints |
| anchor bootstrap and advances | anchor wallet; advances co-signed by a threshold (059-D8b) | anchor fees (056-D10) |
| exit-mode and shard mints | deployer wallet (seed holder) | per vault 16 shard outputs (the harness uses 2 ADA each) plus fees; the thread outputs stay locked for the deployment's life |
| reference scripts | deployer wallet | about 69 ADA for a 15,452-byte vault and 22 ADA for a 4,562-byte shard, locked for the deployment's life (on public networks, at an unspendable address, Q1) |
| floor top-ups | deployer wallet | each vault's continuation floor (2 ADA in the harness), which becomes vault custody |
| `Settle`, `Accept` | owner's fee wallet; `Settle` co-signed by a threshold of members | fees, min-ADA supplements per its settings |
| relayed `Exit`, proved `Accept` | relayer's fee wallet | fees |

No L1 step needs a threshold of operators: the one-shot policies make a single deployer safe, and
what it could get wrong is caught by D4 and D6. Members sign only what they sign today (anchor
advances, `Settle`, `Accept`).

**Networks**

| | DevKit | devnet (lead-produced) | preview, preprod | mainnet |
|---|---|---|---|---|
| L1 before seal | exists | created by a new pre-seal `devnet start` on the lead (M5, Q3) | exists | exists |
| `network:` value | `devkit` (new): members are L1 clients of DevKit's node, as `devkit-demo.sh`'s `l1_args` | `devnet` | `preview`, `preprod` | `mainnet` |
| Funding | DevKit's faucet, automatic | the lead's devnet faucet, automatic | operator wallets | operator wallets |
| L1 API before start (`prepare`, `join --check-seeds`) | DevKit's Yaci Store | the lead's node | `--l1 <url>`: the operator's own Yano node in L1-only mode, or a provider (Q5) | as preprod |
| Stability depth sealed | 2 (056 devnet rule) | 2 | 36 (#180's public-network default) | 36 |
| Confirmations | `--yes` allowed | `--yes` allowed | each paying step shows the cost and asks; `--yes` allowed in scripts | each paying step needs the operator to type the network name; never implied by `--yes` |
| Reference-script address | deployer key allowed | deployer key allowed | unspendable (Q1) | unspendable |
| Exit drills | wall clock (≥ 6 h exit delay, ≥ 24 h triggers) | time advance (`/api/v1/devnet/time/advance`) | wall clock | none |

DevKit's genesis files and slot zero are read from DevKit itself (its container or admin API, as
`devkit-demo.sh`'s `genesis()` does; the exact source is settled in M3). `try` gets the gateway on
its own devnet in M5.

### D6. A readiness gate for every vault, in consensus

A vault is **ready** when the ledger has committed all of:

1. the 059-D8b anchor gate: a stable `asset-anchor-v1` bootstrap and the first verified advance with
   the initial members;
2. a `VERIFIED` `asset-shard-bootstrap-v1` observation of the vault's 16 shards (the open vault's
   already counts, 065-D6);
3. the exit-mode thread's placement: a new fact from `asset-exit-mode-v1` that the thread token's
   first output is at the derived exit-mode address with datum `NORMAL`. Without it no exit mode is
   possible, so a vault that credits before it could lock funds.

Until then:

- `payments/info` reports the vault with `depositsEnabled: false` and the gateway with
  `ready: false` and the unmet facts; the deposit builder (`deposits/build`) refuses.
- A deposit observed at a dedicated vault is recorded `UNCREDITED` with the unmet gate as its reason
  (`NOT_ANCHORED`, `NOT_BOOTSTRAPPED`, `EXIT_THREAD_NOT_PLACED`). It leaves as any uncredited
  dedicated-vault deposit does: a governed sweep, or `RefundUncredited` in exit mode
  (`DepositRecovery.java:25-26`). The open vault keeps 065-D6 unchanged.

This closes 065-§15 item 3 for dedicated vaults. It is a consensus change, made in place under the
preview rule; it is not tied to the CLI, so harness-built chains get it too. A dedicated vault's floor
top-up stays outside the gate (unlike the open vault's lane floor, 065-D6): a missing top-up delays
payouts but never locks funds, anyone can add it, and `gateway verify` reports it.

### D7. DevKit as a network, and the devnet's L1 before seal

- `network: devkit` joins `Names.NETWORKS` (`Names.java:10`). DevKit's node address and admin URL are
  node-local (each operator's `request` records how it reaches DevKit; the defaults are DevKit's).
  The sealed file records DevKit's L1 genesis id, as for public networks.
- For `network: devnet` with a gateway, the lead runs `yano.sh appchain devnet start
  <draft>` before `gateway prepare`: its node starts as the devnet block producer with no app chain
  (`devkit-demo.sh`'s phase 0), so the devnet genesis exists before seal and its id is sealed. Other
  nodes download it as today (056-D11). This is M5 (Q3).

### D8. What users and clients get

- **Discovery stays `payments/info`.** It already lists each vault's address, script hash and the
  registry entry's state proof. It gains a `gateway` section: `ready`, the readiness facts with the
  state proof of their record, and the deployment manifest's digest and path.
- **The deployment manifest** (`yano-x-exit-manifest/v1`, the format the exit app reads) is served
  at a new domain route `payments/deployment`. The node builds it from its sealed plan, the derived
  values and the reference-script outpoints that `gateway verify` imported. It holds no secret.
  Operators compare its digest in `status`.
- **The payments client** offers a deposit only for a vault whose `depositsEnabled` is true and whose
  readiness record verifies; it shows the manifest digest and links the exit app with that digest as
  `manifestPin`. It never asks the user to trust an unproved address.
- **Third parties** re-derive every script from the manifest (the exit app's builder does at startup)
  and can recompute `G_cfg` and `G_eff` from the sealed file if the operators publish it; the
  manifest names the sealed fingerprint.

### D9. Idempotency and recovery

- **Every step reads L1 first.** `prepare` reuses a seed transaction that is already in the draft and
  on L1; `deploy` skips a mint whose policy already has tokens, a reference script already present,
  a top-up already made. A one-shot mint cannot happen twice: its seed is gone.
- **A journal** in the deployer's node directory (`gateway/<app>/<chain>.journal.json`) records each
  submitted transaction and its TTL; a re-run waits for an unresolved submission until the L1 tip is
  past its TTL, never submitting over it (as the executor's pending-TTL files do).
- **Seeds are reserved.** No CLI wallet operation selects a seed output as an input, and the deployer
  wallet holds nothing else (I74).
- **What forces a new ceremony** (a new draft or reseal, with fresh seeds; nothing is deleted):

| Failure | Before `seal` | After `seal`, before `start` | After `start`, before ready |
|---|---|---|---|
| a seed spent by anything but its role's transaction | `prepare` again | reseal with a new `prepare` | new ceremony; the gate never opens |
| tokens minted to a wrong address | — | — | new ceremony; the gate never opens |
| the 059-R5 start check fires | — | — | new ceremony with fresh seeds |
| deployer key lost | `prepare` with a new deployer | reseal | new ceremony unless every seed is already spent correctly |
| a reference script or top-up missing | — | — | `deploy` again (anyone may publish; no seed involved) |

After the gateway is ready, nothing in this ADR forces a new ceremony.

### D10. The QA harness moves onto the ceremony

`devkit-demo.sh` becomes a script of standard commands (`new` … `gateway role`) on `network:
devkit`. `GatewayDevnet` keeps the user-side commands it drills (deposits, transfers, exits, forced
requests, publication) and reads the deployment from the node's manifest instead of
`deploy.properties`; `derive`, `distribute`, `publish-refs`, `boot-shards`, `boot-exit` and
`floor-topup` are removed. The exit-mode drills keep their time-advanced devnet until M5 runs them
on `network: devnet`.

### D11. Interaction with ADR-071

ADR-071 M5 moves `asset-payments` intents onto its replay-window helper and changes the domain API's
intent views, the payments client and the gateway QA harness (071 §11). This ADR changes the same
client, domain API and harness, and the intent domain's genesis id (D1). Implementation starts after
071 M5 has merged, so the payments vectors and fixtures are regenerated once, and so D10 rewrites the
harness 071 M5 leaves. Nothing here depends on 071's storage tiers; exits keep needing proofs at the
latest L1-stable anchor height (059-D8b), which 071 D9 keeps.

## 6. Invariants

| ID | Invariant | Decisions |
|---|---|---|
| I66 | No derived key is an input of `G_cfg` or of `Effective`. Computing `G_eff` with and without the derived keys gives the same value. | D1, D3 |
| I67 | No derived value is authored: `seal` refuses a draft that sets any key of the derived set, or `state.genesis-id`. | D1, D2 |
| I68 | A sealed file whose derived values are not `Derive(G_eff, plan, S)` over the sealed bundles is refused by `seal`, by every `join` and by every node start. | D3, D4 |
| I69 | The gateway's genesis ids agree: `domain.genesis-id` = the anchor datum's genesis id = every script's `chainGenesisId` = the node's effective id. | D1, D4 |
| I70 | `Derive` is deterministic and offline: the same inputs and bundles give the same bytes on every machine; it reads no clock, network or environment. | D3 |
| I71 | No vault credits a deposit before it is ready (D6), and `payments/info` reports `depositsEnabled: false` until then. | D6, D8 |
| I72 | The client never builds a deposit to a vault whose readiness record does not verify against a root it checked. | D8 |
| I73 | From readiness on, every credited deposit has a way out that needs no operator: pinned anchor, placed shards, placed exit-mode thread, the forced inbox, permanent reference scripts (on public networks) and a published manifest. | D5, D6, D8 |
| I74 | A seed output is spent only by its role's bootstrap transaction; no tooling selects it for anything else. | D2, D9 |
| I75 | Re-running any gateway step after an interruption never mints twice, never pays twice for a confirmed step and never submits while an earlier submission is unresolved before its TTL. | D9 |
| I76 | No step submits a preprod or mainnet transaction without the operator's explicit confirmation of the network and the cost; on mainnet `--yes` does not imply it. | D5 |
| I77 | A new seed set gives a new `G_cfg`: two deployments never share a genesis id. | D1, D2 |

## 7. Compatibility and migration

- **Genesis id.** Payments chains sealed with a gateway get a different `G_cfg` than the same draft
  would before (the plan is in, the derived keys are out). Chains without a gateway keep 056-D2
  exactly.
- **Drafts.** Hand-entered `domain.genesis-id`, `vaults.N.script-hash`, `vaults.N.address` and the
  observers' copies are refused (I67). The #191 guide's rehearsal path is removed, not kept (preview
  rule); a rehearsal uses DevKit or `try`.
- **Ledger.** D6 changes dedicated vaults' credit rule and adds a reason code and an observation fact:
  new chains only, in place.
- **Observer identity.** `asset-exit-mode-v1` gains the placement fact, which changes its consensus
  identity bytes: new chains only.
- **Sealed file.** `yano-appchain-chain-v1` keeps its shape; the plan is ordinary chain settings
  under `gateway.`. `Names.NETWORKS` gains `devkit`.
- **Harness chains.** `devkit-demo.sh` deployments are regenerated by M4; retained harness state is
  QA output and is not migrated.
- **Artifacts.** If M1 or M3 adds a module, `config/artifacts-v1.json` and its verification tests
  change with it (AGENTS.md).

## 8. Milestones

| Milestone | Scope | Entry gates | Exit criteria |
|---|---|---|---|
| M0 | Nothing but the base | This ADR accepted; ADR-071 M5 merged into the payments stack | The branch for M1 is cut from that merge |
| M1 | `GatewayDerivation` (D3) with the seeded policies; the plan format (D2); the shared `Effective`; seal's catalog contribution, the genesis-id rule and I67; `join`'s re-derivation; the node-start check | M0 | T1–T4; `test`, `verifyArtifactInventory`, `verifyJvmOnlyBuild`; I66–I70, I77 |
| M2 | D6: the readiness gate for dedicated vaults, the exit-mode placement fact, the reason codes and recovery vectors; D8's `gateway` section and `payments/deployment` | M1 | T5, T6, T12; I71, I73; three-node devnet: identical height, root, genesis and capability digest; restart and catch-up |
| M3 | `network: devkit` (D7); `gateway prepare`, `deploy`, `verify`, `role`, `manifest` (D5); `anchor` with the pinned identity; journal and recovery (D9) | M2 | T7–T9; T10 without the exit soak; I74–I76 |
| M4 | Payments client and exit app (D8); docs: `payments-chain.md` replaces "Not a CLI step yet" with the ceremony; QA harness on the ceremony (D10); release-QA test `appchain-payments-gateway` | M3 | T10 in full (incl. T11's soak run once), T13, T14; smoke of the built ZIP |
| M5 | `devnet start` before seal and the gateway on `network: devnet` and `try` (D7); the exit-mode drills on standard commands with time advance; the preview/preprod rehearsal runbook and mainnet gates (design; running them needs the maintainer's authorization) | M4 | T11's devnet drill; runbook reviewed |

## 9. Verification and test plan

Values in vectors come from an independent path, never from the code under test.

- **T1 Derivation vectors.** For a fixed set of plans (ADA only; ADA and a token; with the open vault;
  julc and Aiken shards; a composite component id), every policy id, script hash and address computed
  two ways: by julc `applyParams` over the committed templates (today's `GatewayDevnet.derive` path)
  and by `GatewayDerivation`'s flat-template application. Ids (`GatewayDomain`, `VaultId`,
  `OpenVaultId`) are checked by the existing independent script
  `capabilities/asset-gateway-contracts/scripts/verify-asset-gateway-vectors.py`.
- **T2 Acyclicity (I66, I67, I77).** Changing any derived key leaves `G_cfg` and `G_eff` unchanged;
  changing any plan key or the seed transaction changes `G_cfg`; a draft with any derived key or
  `state.genesis-id` is refused.
- **T3 Malicious coordinator (I68).** For each derived key, a sealed file with that value replaced
  (and its fingerprint recomputed) is refused by `join` and by node start; a vault address of another
  script is refused.
- **T4 Identity agreement (I69).** On a started chain: `domain.genesis-id`, the anchor datum's genesis
  id, the vault parameters' `chainGenesisId` and `GET …/state/identity` are equal.
- **T5 Readiness gate (I71).** A deposit before each gate fact is `UNCREDITED` with that reason; after
  all three, `CREDITED`; `payments/info` and `deposits/build` agree; recovery guidance vectors cover
  the new reasons.
- **T6 Placement negatives.** Shards minted to a key address, the exit-mode thread minted to a key
  address or with another datum: the gate stays closed and `gateway verify` names the fault.
- **T7 Idempotency (I75).** Kill `prepare` and `deploy` after each submission and after each
  confirmation; re-run; the L1 state equals an uninterrupted run, with no second mint and no duplicate
  reference outputs.
- **T8 Recovery.** Each row of D9's table, on DevKit: the tool's message names the remedy, and no
  state is deleted.
- **T9 Launch rule.** A forced request minted between `seal` and `start` makes the settling and
  anchoring nodes refuse to start (existing check); a fresh ceremony then starts.
- **T10 End-to-end on DevKit, standard commands only.** Three operators on one machine, Yaci DevKit
  running:
  1. `new` with `--network devkit` and `--gateway` for ADA and one token vault; `request` ×3.
  2. `gateway prepare` (alice); `seal`; `join` ×3 with `--expect-fingerprint`; `start` ×3.
  3. `anchor` (alice); `gateway deploy` (alice); `gateway verify` (bob, carol, alice);
     `gateway role owner` (carol), `gateway role relayer` (bob); `status --wait` shows `gateway: ready`
     on every member, the same manifest digest, height, root, genesis id and capability digest.
  4. Payments client (`PAYMENTS_NODE_URL` = a member) with DevKit's browser wallet: register;
     deposit ADA and the token; both `CREDITED`; `Accept` moves them into custody.
  5. Transfer to a second registered account; balances and proofs verify.
  6. Withdraw; the claim is reserved, settled by carol's owner with a threshold co-sign, observed
     `PAID`; the L1 payout is in the user's wallet.
  7. Exit: a second withdrawal is left unsettled (owner stopped); after the exit delay the claim is
     `EXIT_ELIGIBLE` and the user pays it out with the exit app pinned to the node's manifest digest,
     with no operator action. On DevKit this waits the 6-hour minimum (T11).
  8. Restart every member; catch-up; the gateway stays ready; a second deposit credits.
- **T11 Exit timing.** DevKit cannot advance time, so step 7 is a soak run (nightly, Q8). The
  exit-mode triggers (stale anchor, censored request, prolonged pause) and `BalanceExit` from a frozen
  snapshot run on `network: devnet` with time advance in M5, on the same standard commands.
- **T12 Multi-node.** As AGENTS.md requires for runtime changes: identical height, root, profile,
  genesis and capability-manifest digest; finality certificates; proof retrieval; restart and
  catch-up; anchor state.
- **T13 Docs executed.** An agent follows the rewritten `payments-chain.md` from a clean distribution
  on DevKit, as the #191 check did, and reaches step 6 of T10.
- **T14 Release QA.** `qa/release-qa.sh --only appchain-payments-gateway` runs T10 steps 1–6 and 8
  against the integrated distribution jar.

## 10. Consequences

- Operators get one ceremony for the ledger and its gateway; QA stops being the only way to deploy.
- `seal` needs the seed transaction, so the deployer acts before sealing, and a gateway chain needs
  its L1 before seal (on a devnet, M5).
- Every operator checks the gateway itself at `join` and `gateway verify`; the fingerprint call gains
  one line.
- Dedicated vaults stop crediting before their gateway is deployed, closing the hole the guide check
  found.
- The harness and the CLI share one derivation, so they cannot drift.
- The deployer is a single point of liveness until readiness, never of safety.

## 11. Risks

| ID | Risk | Mitigation |
|---|---|---|
| R1 | A deposit sent outside the client to a vault that never becomes ready is lost. | D6 and D8 keep the client and the node from offering it; `deploy` right after `anchor`; the address is only in `payments/info` with `depositsEnabled: false` until ready. |
| R2 | The reference scripts lock tens of ADA each for the deployment's life (§4 estimates). | Shown before every paying step; Q1. |
| R3 | Public-network `prepare` needs an L1 view before the operator's node has synced. | `--l1` with any Blockfrost-compatible API; the API is not trusted for safety (§3); Q5. |
| R4 | A deployer that stalls holds up launch. | Any operator can be named deployer in a new draft; D9's table. |
| R5 | D6 changes a consensus rule on the payments stack. | In place under the preview rule; T5, T12. |
| R6 | DevKit exit tests take hours. | T11 splits the soak from the per-PR gate. |

## 12. Production and audit gates

In addition to 059-§12 (the contracts are not audited and must not hold material funds):

1. T1–T14 pass on the release candidate.
2. A preprod rehearsal of the full ceremony with three operators on separate machines, authorized by
   the maintainer, before any mainnet use.
3. The mainnet confirmation rule (I76) reviewed.
4. The deployment manifest and the sealed file are published together before users are invited.

## 13. Open questions

- **Q1. Where do reference scripts live?** (a) An unspendable script address: permanent, its ADA
  locked for good. (b) The deployer's key: reclaimable, but removable, and exits need them.
  *Lean:* (a) on preview, preprod and mainnet; (b) allowed on DevKit and devnet.
- **Q2. Gate pre-ready deposits in consensus, or only in the client?** (a) D6 as written. (b) Leave
  the ledger alone and only hide the deposit in the client and the domain API. *Lean:* (a): the guide
  check shows the node itself built a deposit to an unusable vault, and (b) leaves any other client
  exposed.
- **Q3. A gateway on the lead-produced devnet.** (a) `devnet start` before seal (D7). (b) Gateways
  only on DevKit and public networks. *Lean:* (a), in M5; DevKit first.
- **Q4. Who may be the deployer?** (a) Any operator, default the lead. (b) Only the lead. *Lean:* (a);
  on a devnet it must be the lead, who alone holds the Cardano wallet view (056-D11).
- **Q5. L1 access before start on public networks.** (a) The operator's own Yano node in L1-only
  mode. (b) Any Blockfrost-compatible provider. *Lean:* accept both through one `--l1` URL and
  recommend (a); `gateway verify` always uses the operator's own node.
- **Q6. CIP-113 vaults and issuer controls (ADR-061, ADR-066) in the plan.** *Lean:* a follow-up;
  the plan reserves their fields and `seal` refuses them until then.
- **Q7. Composite chains (066-D8).** The derivation takes the component id (it only changes the key
  layout). *Lean:* supported in M1's derivation; the composite draft in M4.
- **Q8. The 6-hour exit soak on DevKit.** *Lean:* nightly and before a release, not per PR.
- **Q9. Should `seal` check the seeds on L1?** *Lean:* no: `seal` stays offline; `prepare` and
  `join --check-seeds` do it.

## 14. Alternatives considered

| Option | What it does | Why not |
|---|---|---|
| **A. Inputs in, derived out (chosen, D1)** | The genesis id commits to the plan and seeds; derived values are a checked function of it | Needs seeds before seal, which every option needs anyway (row D) |
| B. Fixed configured genesis id (the harness) | Choose `state.genesis-id` freely, derive scripts from it | The id commits to no setting: loses 056-D2's property, and two chains can share an id |
| C. Two-phase seal | Seal the ledger, then seal the gateway as an amendment | If the amendment changes the id, it is A with an extra step; if not, the id does not cover the gateway and the observers' settings (consensus) are unbound by it |
| D. Thread token instead of the genesis id | Scripts pin a one-shot token, not `chainGenesisId` | Changes every validator and its audited bytes; the token's policy is seeded, so seeds are still needed before the vault hash; the anchor's identity binding is what the genesis id gives |
| E. Governed post-genesis binding | Start without vaults; bind them by a threshold vote | Observers pin vaults in their consensus identity; changing them needs framework addition 7 (059 M4b), which 059 and 065 deferred |
| F. Fixpoint search | Find settings whose hash yields themselves | Not possible for a cryptographic hash |

## 15. Related findings (out of scope)

- The #191 guide's rehearsal instructions make a vault with no script `ACTIVE` and creditable; D6 and
  I67 remove the path, and M4 rewrites the guide.
- `join` checks the fingerprint but recomputes nothing for any chain; D4 adds re-derivation for the
  gateway only. Re-deriving the genesis id of every chain at `join` would be a cheap general check.
- The guide check's client logged a 404 and two 409 responses before registering
  (`partb/run1.log`); not investigated here.
- 065-§15's other items (transfer-received tokens carry no min-ADA credit; no ledger path creates
  governed sweep claims; dedicated vaults' exact-merge exposure) remain. The missing sweep path makes
  pre-ready uncredited deposits recoverable only in exit mode until it exists.
- DevKit cannot advance time, which keeps exit drills on the private devnet (T11).

## Revision history

- **r1** (2026-12-11): initial proposal.
