# ADR-065 — Open asset vault: one genesis vault for any native token, credited only after a governed listing

- **Status:** Proposed (2026-11-29, r1).
- **Extends:** ADR-059 r24 (the Cardano asset gateway, custody profile `anchored-claim-vault-v1`, and
  the `asset-payments` ledger, PR #111) and ADR-061 r5 (CIP-113 custody, PR #115).
- **Issues:** [#110](https://github.com/bloxbean/yano-x/issues/110) (generic Cardano asset ingress
  and settlement), [#109](https://github.com/bloxbean/yano-x/issues/109) (multi-asset payments).
- **Evidence base:** Yano X PR #117 head `a51ef587` (branch `feat/cip113-custody`, the tip of the
  ADR-059 stack). Every Yano X path and line below was read at that commit. No new external
  specification is relied on; the Cardano limits used are the ones ADR-059 §4 already pins.
- **Related (Yano X):** ADR-059 (D4, D5, D6, D8, D8c, D8d, D8f, D8g, D11, D14), ADR-061 (D3, D14),
  app-layer/011 (plugin architecture).
- **Numbering note:** Yano X's own series ends at ADR-061, and core Yano uses 062–064, which Yano X
  documents cite (`AGENTS.md` cites core ADR-064). This ADR takes 065 so that no number names two
  documents.
- **Risk:** high. It adds a second custody script that holds many assets at one address, makes two
  ADR-059 records mutable, and adds a governed command that opens new custody lanes after genesis.

**Notation.** ADR-059 items are written `059-D8`, `059-V6`, `059-I25`; ADR-061 items `061-D3`. Plain
D1, V19 and I49 are this ADR's. Rule and invariant numbers continue the shared series (059: V1–V13,
I1–I33; 061: V14–V18, I34–I48), so each name means one thing across all three ADRs.

## 1. Context

### 1.1 The problem

A payments chain fixes its vault set at genesis (059-D5, "Vault set", r5). A chain started with ADA
and USDM can never hold a third token: there is no governed command that adds an asset
(`PaymentsGovernanceV1.java:26-28` lists `ASSET_STATUS`, `PAUSE`, `RESUME`; ADR-061 added
`ASSET_HOLD`, `ASSET_RESUME`, `ASSET_REWIRE`), and adding a vault would change the deposit
observer's settings. ADR-059 defers post-genesis vaults to M4b, which waits on framework addition 7
(observer profiles versioned by height and a journal profile transition).

The maintainer asked for a way to accept new native tokens after genesis without that framework
change, and decided its shape (2026-11-29):

1. **Open custody, governed credit.** One vault script, fixed at genesis, can hold any native token.
   The ledger credits a token only after governance has listed it. A token that is not listed never
   reaches a balance.
2. **Owner claims.** A deposit of a token that arrives before its listing is held. After the listing,
   the beneficiary's owner credits it with one signed command (`CLAIM_DEPOSIT`). Listing does not
   credit held deposits by itself. The owner can instead release a held deposit for refund.
3. **Two backends.** The new vault ships as a julc script and an Aiken script with the same
   parameters, redeemers and rules. The default is whichever applied script is smaller (Aiken is
   expected to be). Either can be selected. What a deployment pins is the compiled script.

### 1.2 Why one fixed address removes the blocker

The deposit observer is consensus code: its settings, including every vault address, feed
`consensusIdentity` (`AssetVaultDepositSettings.java:237-273`, `AssetVaultDepositObserver.java:77-80`).
Changing them changes `observerProfileDigest`, and the observation journal refuses to start
(059-D5). Per-asset vault addresses cannot be derived later from a template either: each vault's
script takes its own seeded shard thread policy id (`AssetVaultValidator.java:97`, 059-D4 step 4),
so every new asset would need its own shard bootstrap and a new address.

An open vault has one script hash and one address, both in the genesis settings. A token that is
listed later arrives at the same address, so the observer's settings never change. Listing is
ledger state, decided by governance, and the observer never needs to know about it.

### 1.3 What the current code assumes

These are the places where "one asset per vault script" is built in (all at `a51ef587`):

| Assumption | Where |
|---|---|
| The vault script's asset is a parameter. Payout, continuation, clean-value and input checks read it. | `AssetVaultValidator.java:75-77`, uses at `:299,412,435,773,822,825` |
| The pinned `VaultId` is computed once from those parameters and bound into every proved leaf. | `AssetVaultValidator.java:199`; leaf, sweep, deposit, exit-leaf and escape uses at `:290-300,511-515,616-627,662,675-677` |
| Lovelace-only accepted UTxOs (`FloorTopUpV1`, a drained continuation) are accepted for the vault. | `AssetVaultValidator.java:787-788`; `PayoutTxBuilder.java:507-516` |
| Settings: at most 16 vaults, ordinal 0, distinct addresses and distinct script hashes. | `AssetVaultDepositSettings.java:157-203`; `AssetPaymentsSettings.java:191-224` |
| `TRANSFER` finds an asset's vault as `vaultId(asset, 0)`. | `AssetPaymentsStateMachine.java:816` |
| Per-vault loops iterate the genesis vault list. | `AssetPaymentsStateMachine.java:300,964`; `PaymentsViewQueries.java:99,116` |
| The deposit claim carries no asset id; the summary is against the vault's asset. | `AssetDepositClaimV1.java:24-25`; observer `:135-138` |
| Deposit records are write-once. | 059-D8f ("Deposit records are written once and never change"); `DepositRecordV1.java:13` |
| Off-chain shard mirrors, assembly locks and queues are keyed per vault. | `AssetSettlementExecutor.java:500-518`, `OwnerAssembly.java:257-265`, `AssetPaymentsStateMachine.java:947-953` |

The applied token vault script is 15,452 bytes against the 15,500-byte guard
(`capabilities/asset-gateway-onchain/BUDGETS.md`, "Script sizes"; `GatewayBudgetTest.java:347-368`).
So the open vault must be a **new script**, not a mode of `AssetVaultValidator`. Changing the existing
script would also change every shipped native vault hash, which ADR-061 kept fixed (061-§2 lists
changes to the native vault and any shipped script hash as non-goals, and "vaults that hold several
assets" too, which this ADR now decides separately).

## 2. Goals and non-goals

**Goals**
- G1. A genesis may configure one **open vault**. After genesis, a threshold-governed
  `ASSET_REGISTER` lists a native token as a **lane** of that vault, with no observer, settings or
  framework change and no restart.
- G2. A listed lane behaves like a dedicated ADR-059 vault: deposits, min-ADA credit, transfers,
  withdrawals through `Settle` and `Exit`, governed status, reconciliation, and the escape hatch.
- G3. Custody of one lane can never pay a claim, exit or refund of another lane, or be moved into
  another lane.
- G4. A deposit of an unlisted token is held, then credited by its owner after a listing or released
  for refund. It is never lost and never credited twice.
- G5. Chains without an open vault are unaffected byte for byte: the same scripts, observer
  identity, settings digest and records.
- G6. Two backends (julc, Aiken) with identical verdicts; the smaller is the default.

**Non-goals**
- An ADA lane. ADA stays in its dedicated vault. A lovelace-only deposit to the open vault is never
  creditable (D7).
- CIP-113 programmable tokens. They cannot be paid to the open vault's enterprise address (061-§1.1)
  and keep ADR-061's custody.
- Changing `AssetVaultValidator`, the shard scripts, or any dedicated vault.
- Post-genesis **dedicated** vaults, and `MIGRATE` (059-M4b). Moving a lane to a dedicated vault
  later is Q4.
- Normal-mode refunds for dedicated vaults (059-Q3). Released deposits exist only in the open vault.
- Unlisting. A lane is wound down with `ASSET_STATUS` (`WIND_DOWN`, `RETIRED`), never deleted.

## 3. Threat model delta

The parties, secrets and trust boundaries of 059-§3 apply unchanged. This ADR adds:

| Threat | Who | Answer |
|---|---|---|
| Junk tokens sent to the open address | anyone | Each output costs its author at least the L1 min-ADA and yields one deposit record, exactly as junk sent to a dedicated vault does today. No balance is created. The per-account held-deposit index is bounded (D8). |
| A look-alike of a listed token | anyone | Identity is the `AssetId`, never the ticker (059-D3). `ASSET_REGISTER` refuses a ticker that equals an existing one, ignoring ASCII case (D6). Clients show the policy id and the listing source (D13). |
| A payout of lane A spending lane B's custody, or lane B's lovelace | relayer, any submitter | Every accepted UTxO names its lane in its datum and holds only that lane's asset and lovelace. A transaction acts on one lane (V19). |
| A refund that proves absence under the wrong `DepositId` | depositor | Refunds and sweeps derive the lane from the spent value, never from the redeemer (V20). |
| A held deposit that is both credited and refunded | depositor, owner | The record's two transitions are one-way and terminal, and an L1 outpoint is spent once (D10, I52). |
| A credit that the anchored root does not yet show, merged into custody before an exit freeze | owner node | A claimed record's height becomes the credit height, and members sign `Accept` only for records credited at or below the anchor height (D10). |
| A listing that collides with a dedicated vault | governance | Lane ids use ordinal 1, dedicated vaults ordinal 0, and `ASSET_REGISTER` refuses any asset already in the registry (I29 kept, D2). |
| A malicious listing (a worthless or hostile token) | colluding threshold | It affects only its own lane: no other lane's custody, balance or counter can change (I49). Listing is visible and governed like every other registry change. |
| Shard contention across lanes | anyone with a listed lane | All lanes share the open vault's 16 shards. Users can only create claims on listed lanes, and the executor serialises per shard (D12). |

The custody assumption (a threshold of members) is unchanged. `Settle` still proves nothing against
the root, so every lane rule that matters for `Settle` is enforced on chain where it can be (V19)
and in the members' body check for the rest (D12).

## 4. Pinned references

- ADR-059 r24 and ADR-061 r5, as on branch `feat/cip113-custody` at `a51ef587`.
- Cardano limits as pinned by 059-§4: maximum transaction size 16,384 bytes, maximum value size
  5,000 bytes, mainnet execution limits (16,500,000 memory, 10,000,000,000 CPU).
- Aiken v1.1.21, `aiken-lang/stdlib` v2.2.0 and `aiken-lang/merkle-patricia-forestry` v2.1.0, the
  toolchain the existing Aiken project pins (`capabilities/asset-gateway-onchain/aiken/aiken.toml`).

## 5. Decisions

### D1. One optional open vault per domain (decided by the maintainer)

- A genesis may configure **at most one** open vault, next to its dedicated vaults. A chain without
  one is unchanged (G5).
- The open vault has its own script, its own enterprise address, its own one-shot shard thread
  policy and its own 16 nullifier shards, bootstrapped and gated exactly as 059-D8c requires.
- The shard validator is unchanged: `AssetShardValidator(openShardThreadPolicyId,
  openVaultScriptHash)`, either 059-D8c backend.
- Derivation order (059-D4): steps 1–3 unchanged; step 4 adds the open vault's shard thread policy;
  step 5 the open vault's parameters (D3); step 6 its hash and enterprise address; step 7 its shard
  validator and address. The order stays acyclic.

### D2. Lanes and identifiers

- **Lane.** A lane is `(open vault, AssetId)` for a native asset (policy of 28 bytes). There is no
  ADA lane.
- **`laneId(asset) = VaultId(GatewayDomain, asset, 1)`**, the 059-D4 `VaultId` formula and tag with
  ordinal **1**. Dedicated vaults use ordinal 0, which settings enforce
  (`AssetVaultDepositSettings.java:163`, `AssetPaymentsSettings.java:216`). A lane id therefore never
  equals a dedicated vault id, even for the same asset. This matters: if a lane and a dedicated vault
  shared an id, one claim leaf would be provable against both scripts, whose nullifier sets are
  separate, and could be paid twice.
- **`OpenVaultId = blake2b-256("yano-asset-gateway-open-vault-v1\0" ‖ canonical CBOR [GatewayDomain])`.**
  It names outputs at the open address that do not carry exactly one native asset. It is never a
  registry entry and never holds a balance.
- **`laneOf(value)`**, used identically by the observer, the ledger, the builders and the scripts:
  - exactly one native asset `(p, n)` with `p` non-empty, any positive quantity: `laneId((p, n))`;
  - otherwise (lovelace only, or two or more native assets): `OpenVaultId`.
- `DepositId`, `ClaimId` and the exit-leaf and escape ids are the 059-D4 formulas with the lane id
  (or `OpenVaultId`) in the `VaultId` position. A lane therefore has the full ADR-059 identity of a
  vault.
- **I29 is kept:** across dedicated vaults and lanes, each `AssetId` has at most one registry entry.

### D3. The open vault script

- `OpenVaultValidator` (julc) and `open_vault.ak` (Aiken), with the same parameters in the same order
  and the same Data types. The parameters are `AssetVaultValidator`'s (059-D4 step 5,
  `AssetVaultValidator.java:73-120`) **without** `assetPolicyId`, `assetName` and `vaultOrdinal`.
  The lane ordinal 1 is a constant of the script.
- Redeemers: `Settle`, `Exit`, `SweepExit`, `AcceptCosigned`, `AcceptProved`, `RefundAbsent`,
  `RefundUncredited`, `BalanceExit`, `Consolidate`, `Follow` as in `AssetVaultValidator`, plus
  `RefundReleased` (V22). The lane-scoped redeemers (V19) add one field, `lane: AssetId`.
- Every 059 rule (V1–V13) applies with two readings: "the vault's asset" means the transaction's
  lane asset, and "the pinned `VaultId`" means that lane's `laneId`. V19–V23 add to them.

### D4. Output shapes at the open address

| Output at the open address | Datum | Meaning |
|---|---|---|
| Deposit | `DepositDatumV1` (constructor 0, unchanged) | Its lane is `laneOf(value)`. Credit follows D7. |
| Lane continuation | `LaneContinuationV1(laneId, claimIds)`, constructor 4 | Accepted custody of `laneId` if its value is lane-clean. Created by `Settle`, `Exit`, `Accept`, `BalanceExit`, `Consolidate`. Anyone may donate one. |
| Lane top-up | `LaneTopUpV1(laneId)`, constructor 5 | Operational lovelace of `laneId`. Lovelace only. Never credited. |
| Anything else | none, a datum hash, any other datum, including `VaultContinuationV1` (1), `FloorTopUpV1` (2) and `MigrationInV1` (3) | Unattributed. Never accepted at the open vault. |

- **Lane-clean value:** lovelace, plus optionally a positive quantity of the lane asset, and nothing
  else.
- **Accepted custody of lane L:** a `LaneContinuationV1(L, _)` output with a lane-clean value for L,
  or a `LaneTopUpV1(L)` output holding lovelace alone.
- The lane is bound by the **datum**, not inferred from the value. A lane can hold zero tokens and
  still owe min-ADA credit (059-D11 credit-only withdrawals), so a lovelace-only continuation must
  still belong to exactly one lane. Without the binding, lovelace-only UTxOs would form one pool
  that any lane could drain with credit-only claims, and an exit-mode `Consolidate` could move it
  into one lane's token UTxO (§1.3).
- The disjointness rule of 059-V7 holds: a vault spend creates exactly one output at the open
  address, its continuation, so a deposit-shaped output never comes from a vault spend.

**Rules (on chain).**

- **V19 — one lane per transaction.** `Settle`, `Exit`, `AcceptCosigned`, `AcceptProved`,
  `Consolidate` and `BalanceExit` carry `lane`. The script requires a 28-byte policy, computes
  `laneId(lane)` and requires:
  - every spent open-vault input to be accepted custody of that lane (payout redeemers and
    `Consolidate`), or deposit-shaped with `laneOf(value) == laneId` (the `Accept` redeemers);
  - exactly one output at the open address, the continuation, with datum
    `LaneContinuationV1(laneId, ids)` and a lane-clean value;
  - every claim's `AssetValue` to be empty or exactly the lane asset;
  - every proved leaf to name `laneId` (059-V2 vault binding, I27).

  A transaction can therefore never take value from two lanes, and never put one lane's value into
  another lane's continuation.
- **V20 — value-derived lanes for refunds and sweeps.** `RefundAbsent`, `RefundUncredited`,
  `RefundReleased` and `SweepExit` take no lane from the redeemer. They compute the id from the one
  spent input as `laneOf(value)`. A redeemer-chosen lane would let a refunder prove the absence of
  `deposit/<DepositId>` under a lane where that id was never written, and refund a credited deposit.
- **V21 — no foreign shapes.** The open vault never accepts `VaultContinuationV1`, `FloorTopUpV1` or
  `MigrationInV1` custody, and never creates them.
- **V22 — `RefundReleased` (`NORMAL`).** One deposit-shaped input and nothing else from the vault:
  - an inclusion proof, under the referenced anchor's root (059-V1), of `deposit/<DepositId>` with
    status `UNCREDITED` **and** reason `RELEASED`, where `DepositId` uses `laneOf(value)` (V20);
  - output 0 pays the input's exact value to `DepositDatumV1.refundAddress`;
  - `refundKeyHash` is in `extraSignatories`;
  - no other script input, no shard input, no output with the vault's payment credential.

  It needs no exit delay, no status leaf and no nullifier: the record is terminal (D10) and the L1
  outpoint is spent once. In `EXIT` the existing `RefundUncredited` covers released deposits,
  because their status is `UNCREDITED`.
- **V23 — floor per lane.** The 059-V6 floor (`out` lovelace ≥ `continuationFloor`) applies to each
  lane's continuation. Each lane's floor is that lane's operational lovelace, funded by
  `LaneTopUpV1(laneId)` outputs (D12).

### D5. The deposit observer

- The `asset-vault-deposit-v1` observer takes an optional `open-vault` block: the open vault's script
  hash, address, shard thread policy and backend. The block is part of `consensusIdentity`. When it is
  absent, the identity bytes are exactly today's (G5).
- Listing a lane never changes the observer's settings. The observer does not know which lanes are
  listed.
- For each phase-2-valid output at the open address, the observer emits one observation with the
  new claim schema `OpenDepositClaimV1`. The v1 claim stays byte for byte for dedicated vaults, as
  061-D6 kept it for CIP-113. The new claim carries:
  - `DepositId` and the id `laneOf(value)` (a lane id or `OpenVaultId`);
  - the sole native asset `(policy, name)`, or none;
  - the outpoint and the shape (D4);
  - the decoded beneficiary, or a `MALFORMED` reason;
  - the bounded value summary: the sole asset's quantity, lovelace, the native asset count, and
    `blake2b-256` of the full value CBOR.
- A lane continuation or lane top-up with a clean value is custody and is not emitted as a deposit,
  as for dedicated vaults (`AssetVaultDepositObserver`, `:136-138`).
- The shard-bootstrap observer (`asset-shard-bootstrap-v1`) covers the open vault's shards, once.

### D6. Governed listing: `ASSET_REGISTER` (decided by the maintainer)

- **Command.** Governed action 6 of `PaymentsGovernanceV1`: `[6, asset, ticker, decimals]`. It rides
  the governance topic and the threshold rules of D14 like every other governed command. It fits
  `MAX_COMMAND_BYTES` (256).
- **Applied only if all hold:**
  1. the genesis configured an open vault;
  2. `asset` has a 28-byte policy (no ADA);
  3. the asset index has no entry for `asset` (I29): no dedicated vault and no lane holds it;
  4. the lane count is below `open-vault.max-lanes`;
  5. the asset's policy is not the policy of any registry entry with CIP-113 custody (061-D1);
  6. `ticker` is 1–16 printable ASCII characters and equals no existing entry's ticker, ignoring
     ASCII case; `decimals` is 0–19;
  7. the domain status is not `HALTED`.

  Otherwise the command is decided as **refused**, with the reason in its `DecisionV1` history
  record, and nothing else changes.
- **Effect.** It writes one registry entry: `RegistryEntryV1(laneId, asset, openVaultScriptHash,
  openVaultAddress, ACTIVE, activeFromSlot = 0, addedAtHeight = height, ticker, decimals)`, with
  no custody field. It appends `laneId` to the lane index and writes the asset index entry.
- **Never changes an existing entry.** Lane identity is the asset itself. There is no command that
  rebinds a lane's asset, script or address, and no unlisting. Status changes use the existing
  `ASSET_STATUS`, `ASSET_HOLD` and `ASSET_RESUME`.
- **Genesis lanes.** The genesis may list initial lanes (`open-vault.lanes.N.asset`, `ticker`,
  `decimals`, `status`). The same checks apply at genesis validation.
- **New state** (all in the authenticated root):
  - `ap/asset/<AssetId CBOR>` → `VaultId`, for every registry entry, dedicated or lane. `TRANSFER`
    and every lookup by asset use it, replacing `vaultId(asset, 0)`
    (`AssetPaymentsStateMachine.java:816`).
  - `ap/lanes` → the ordered list of listed lane ids, bounded by `max-lanes`. Every per-vault loop
    (settlement flushes, backlog, views) iterates the dedicated vaults and then this list.
- **Bounds.** `open-vault.max-lanes` is a genesis setting, default 64, at most 256.

### D7. Deposits at the open vault

`DepositAdmission` gains an open-vault path. For an output at the open address with id
`laneOf(value)`:

| Case | Record |
|---|---|
| Deposit-shaped, beneficiary decoded, one native asset, lane listed, deposits enabled, not held | `CREDITED`, exactly as 059-D6 (the lovelace becomes the min-ADA credit of the lane) |
| Same, lane listed but deposits paused or held | `UNCREDITED(DEPOSITS_PAUSED)` or `UNCREDITED(ASSET_HELD)`, as today |
| Same, lane **not listed** | `UNCREDITED(PENDING_LISTING)`, a **held** deposit (new reason 16) |
| Deposit-shaped, beneficiary decoded, lovelace only | `UNCREDITED(NOT_A_TOKEN)` under `OpenVaultId` (new reason 18) |
| Deposit-shaped, beneficiary decoded, two or more native assets | `UNCREDITED(MIXED_ASSETS)` under `OpenVaultId` |
| Deposit-shaped, malformed datum | as today: malformed, unattributed, governed sweep |
| Lane top-up, lane listed | `OPERATIONAL` for that lane's floor |
| Anything else | `UNATTRIBUTED`, as today |

- A held deposit is unattributed custody in the counters (059-D15). It is not a liability of any
  lane, because it has not been credited.
- Every held deposit is appended to the beneficiary's held index `ap/held/<AccountId>`, at most 32
  entries. Beyond that the deposit is still recorded and still claimable by id; it is only missing
  from the index. Claiming or releasing removes its entry.

### D8. `CLAIM_DEPOSIT` (decided by the maintainer)

- **Command.** A user command, owner-signed (059-D13), never carried by a session grant:
  `CLAIM_DEPOSIT(depositId)`.
- **Applied only if all hold:**
  - `deposit/<depositId>` exists with status `UNCREDITED` and reason `PENDING_LISTING`;
  - its beneficiary is the signer's account;
  - its `vaultId` is a listed lane with deposits enabled and not held;
  - the credit passes the same per-vault counter checks as a deposit credit (`refuseCredit`).
- **Effect**, in one transition:
  - the record is rewritten with status `CREDITED`, reason `NONE`, `credited_amount =
    registered_quantity`, `credited_lovelace = lovelace`, and `height` = **the claim's height**;
  - the account is credited exactly as 059-D6 would have credited the deposit (amount and min-ADA
    credit of that lane);
  - the held-index entry is removed.
- Listing does not credit held deposits by itself (maintainer decision). The client offers one
  click per held deposit (D13).

### D9. `RELEASE_DEPOSIT`

- **Command.** Owner-signed, never by session: `RELEASE_DEPOSIT(depositId)`.
- **Applied only if all hold:** the record exists with status `UNCREDITED`, its id is a lane id or
  `OpenVaultId` (an open-vault record), its beneficiary is the signer's account, and its reason is one
  of `PENDING_LISTING`, `NOT_A_TOKEN`, `MIXED_ASSETS`, `DEPOSITS_PAUSED` or `ASSET_HELD`.
- **Effect:** the reason becomes `RELEASED` (new reason 17), the status stays `UNCREDITED`, `height`
  becomes the release height, and the held-index entry is removed.
- The refund itself is an L1 transaction with `RefundReleased` (V22), signed by the deposit's
  `refundKeyHash`, once an anchor covers the release. It pays the datum's refund address, which the
  depositor fixed when depositing; the beneficiary cannot redirect it.

### D10. Amendment to 059-D6 and 059-D8f: two one-way record transitions

ADR-059 says deposit records are written once and never change. For open-vault records only, this
ADR allows exactly two transitions, both terminal:

| From | To | By |
|---|---|---|
| `UNCREDITED(PENDING_LISTING)` | `CREDITED` | `CLAIM_DEPOSIT` |
| `UNCREDITED(r)`, `r` releasable (D9) | `UNCREDITED(RELEASED)` | `RELEASE_DEPOSIT` |

No other transition exists: `CREDITED` and `UNCREDITED(RELEASED)` never change, and
`UNCREDITED(PENDING_LISTING)` can take only one of the two. Dedicated-vault records stay
write-once.

**Why this cannot pay twice.** Each L1 path that spends a deposit outpoint checks one record value:

| Path | Requires | Under |
|---|---|---|
| `AcceptCosigned` | `CREDITED` at or below the anchor height (members' check) | live state |
| `AcceptProved` | `CREDITED` | an anchor root, or `frozenRoot` |
| `RefundReleased` | `UNCREDITED(RELEASED)` | an anchor root |
| `RefundUncredited` (`EXIT`) | `UNCREDITED(_)` | `frozenRoot` |
| `RefundAbsent` (`EXIT`) | absent | `frozenRoot` |

- `CREDITED` and `UNCREDITED(RELEASED)` are terminal and exclusive. So for any two roots of the same
  chain, a proof of one excludes a proof of the other: no deposit is both accepted into custody and
  refunded through `RefundReleased`.
- In `EXIT`, every proof uses `frozenRoot`, where the record has one value. If it is `CREDITED`,
  the credit is inside an exit leaf or claim, and the refunds fail. If it is `UNCREDITED`, no exit
  leaf includes it, and only the refunds can spend it.
- Whatever the proofs, the outpoint is spent at most once on L1.
- **The credit height.** `CLAIM_DEPOSIT` sets the record's `height` to the claim's height. Members
  sign `AcceptCosigned` only for records `CREDITED` at or below the referenced anchor's height
  (059-D8f). Without the rewrite, a deposit observed long ago but claimed after the anchor would
  look anchored. Members could then merge it into custody while the anchored root still shows it
  held. An exit frozen at that root would find no deposit UTxO to refund, and no exit leaf with the
  credit: the depositor would lose it.

### D11. Sweeps at the open vault

- `SweepExit` works as in 059-D8d, with the id from `laneOf(value)` (V20). The ledger does not
  create sweep claims today, so this changes no behaviour in v1.
- Constraint on any future ledger that creates governed sweeps: it must refuse a sweep of an
  open-vault outpoint whose record is `CREDITED`, `UNCREDITED(PENDING_LISTING)` or
  `UNCREDITED(RELEASED)`. Otherwise a sweep could race a claim or a refund (I52).

### D12. Off-chain settlement

- **Lanes come from committed state.** The executor, acceptor, exit relayer, reconciliation and
  payout observer read the listed lanes from the committed registry (`SettlementQueries.REGISTRY`,
  `AssetPaymentsStateMachine.java:1104`). Their per-lane pins (`VaultPins`) are derived at runtime:
  the open vault's pins with the lane asset and `laneId`. Node settings list only the open vault.
- **One executor scope per open vault** (`asset-settlement/<OpenVaultId>`). Batches are per
  `(lane, shard)`. Because the lanes share shard UTxOs, the executor serialises submissions per
  shard, not per lane.
- **Shard mirrors are per shard set.** The mirror of an open-vault shard is the union of the paid
  ids of every lane. A per-lane mirror would build wrong exclusion proofs and roots.
- **Ledger queues** are keyed `(laneId, shard)`. The flush iterates dedicated vaults and then
  `ap/lanes`.
- **Body check** (059-D8h): the lane comes from the redeemer. A member requires every input,
  continuation and claim to agree with it (V19), resolves every input, and refuses any open-vault
  input that is not accepted custody of that lane.
- **Acceptor:** `Accept` batches only deposits of one lane.
- **Floor:** after a listing, the owner funds the lane's floor with one `LaneTopUpV1(laneId)` output
  of at least `continuationFloor` from its fee wallet before the first `Settle`. It is operational
  ADA, recoverable only by `SWEEP_OPERATIONAL`.
- **Reconciliation** (059-D15) runs per lane over accepted custody of the lane, plus one open-vault
  bucket for held, released and unattributed outputs.
- **Payout observer:** payouts are confirmed by claim id, as today. For the open vault it reads the
  lane from the continuation datum.

### D13. Domain API and client

- `info` lists dedicated vaults and lanes. Each entry gains `kind` (`DEDICATED` or `LANE`) and
  `listing` (`GENESIS`, or `GOVERNED` with its height). An `openVault` block gives the address,
  `OpenVaultId`, `maxLanes` and the lane count.
- Deposit instructions by asset: for a listed lane they are a normal deposit to the open address;
  for an unlisted token the response says the deposit will be held until governance lists the
  token, and can be released for refund.
- The account view lists held deposits from `ap/held/<AccountId>`, with **Claim** (when the lane is
  listed and enabled) and **Release** actions.
- The client shows the policy id and the listing source next to every ticker, and never identifies a
  lane by ticker alone.

### D14. Script size and budget

- **Gate.** Each backend's applied open-vault script must be at most 15,500 bytes (the guard of
  `GatewayBudgetTest`), and the `Settle` and `Exit` batch sizes of 059-D8 must still fit, measured on
  the same 20,000-leaf state trie. `BUDGETS.md` records both backends.
- **Fallback if a backend does not fit.** Move the `EXIT`-only redeemers (`RefundAbsent`,
  `RefundUncredited`, `BalanceExit`, `Consolidate`) into an exit delegate: a withdraw-zero script
  that the spend script requires, as ADR-061's `ProgrammableVaultExitDelegate` does. 059-V8's "no
  withdrawals" then becomes "exactly that delegate's zero withdrawal". This is decided at OV2 by
  measurement, and is a backend-neutral layout change.

### D15. Two backends; the smaller one is the default (decided by the maintainer)

- `open-vault-backend: aiken | julc` is a genesis setting and part of the pinned script identity,
  like 059-D8c's `shard-backend`. A node whose pinned open-vault hash is not the selected backend's
  script for its parameters fails startup.
- **Default:** whichever backend's applied script is smaller, measured at OV2 and recorded in
  `BUDGETS.md`. Aiken is expected to be smaller. Both stay selectable.
- **What ships is the compiled script.** As today, the build never runs the Aiken compiler: the
  blueprint `aiken/plutus.json` and the `META-INF/plutus/*.plutus.json` envelopes are the artifacts.
  A build check proves each envelope equals its blueprint validator, and `verifyAikenShard` (with the
  pinned toolchain) proves the blueprint is reproducible.
- The Aiken script reuses the project's Yano X libraries (`yano_x/codec`, `gateway_tx`, `anchor`,
  `state_proof`, `shard`) and MPF verification behind Yano X's own proof-shape checks, as the shard
  and the CIP-113 scripts do.
- **Differential suite.** Both backends run the same transaction corpus, positive and negative, and
  must return identical verdicts (I53).

### D16. Exit mode per lane

- `BalanceExit` carries the lane and proves `ExitLeafV1(holderKeyHash, laneId, amount,
  vaultLovelace)` at `exitKeyPrefix ‖ laneId ‖ holderId`. Its escape nullifier is
  `blake2b-256("escape\0" ‖ laneId ‖ holderId)`, so one balance exits once per lane.
- `Consolidate` merges accepted custody of one lane only.
- `RefundUncredited` and `RefundAbsent` use the value-derived id (V20), so held, released, mixed and
  lovelace-only deposits are refundable in `EXIT`.
- **Solvency (059-I25) per lane.** The custody of lane L at the exit point is its accepted custody
  (D4) plus every `CREDITED` but unaccepted deposit UTxO with `laneOf(value) = L`. Datum binding and
  V19 make these sets disjoint across lanes, and no transaction moves value between them. So
  059-D8g §6's argument holds lane by lane. Held, released and unattributed outputs are outside
  every lane's equation.
- **Mass exit.** All lanes share 16 shards, so exit throughput across the open vault is one shard
  spend per shard per block for all lanes together. Dedicated vaults keep their own 16.

### D17. Trust label

Lanes carry the domain's trust label (`FEDERATED_COSIGNED_WITH_ESCAPE_HATCH`). The registry entry's
listing source (`GENESIS`, or `GOVERNED` at a height) is display data. It never enters arithmetic or
identity.

## 6. Invariants

| ID | Invariant | Decisions |
|---|---|---|
| I49 | No open-vault transaction moves value from one lane's custody to another lane, or pays a claim, exit leaf or refund of one lane from another lane's custody. | D4, V19, V20 |
| I50 | Lane ids, dedicated vault ids and `OpenVaultId` are pairwise distinct, and each `AssetId` has at most one registry entry (I29 kept). | D2, D6 |
| I51 | Listing never changes the observer's settings, the consensus identity, or any existing registry entry. | D5, D6 |
| I52 | An open-vault deposit is credited at most once, refunded at most once, and never both. `CREDITED` and `UNCREDITED(RELEASED)` are terminal; only `UNCREDITED(PENDING_LISTING)` can become `CREDITED`. | D8, D9, D10, D11 |
| I53 | The julc and Aiken open-vault backends accept and reject exactly the same transactions. | D15 |
| I54 | A held deposit is never a liability of any lane, and is refundable in `EXIT` from its own UTxO. | D7, D16 |
| I55 | A chain without an open vault has byte-identical scripts, observer identity, settings digest and records to one built before this ADR. | D1, D5 |
| I56 | A record credited by `CLAIM_DEPOSIT` carries the claim's height, so no co-signed `Accept` merges a deposit that the referenced anchor does not show as credited. | D10 |

## 7. Compatibility

- **Chains without an open vault:** no change (I55).
- **Wire and records:**
  - new constructors `LaneContinuationV1` (4) and `LaneTopUpV1` (5);
  - new claim schema `OpenDepositClaimV1`;
  - new deposit reasons `PENDING_LISTING` (16), `RELEASED` (17) and `NOT_A_TOKEN` (18);
  - new governed action 6 and user commands `CLAIM_DEPOSIT` and `RELEASE_DEPOSIT`;
  - new state keys `ap/asset/`, `ap/lanes` and `ap/held/`;
  - `info` fields `kind`, `listing` and `openVault`.

  The CDDL files and golden vectors grow additively.
- **`TRANSFER` by asset** now resolves through `ap/asset/`. For existing chains that index is
  written at genesis from the dedicated vaults, so the result is the same vault. The app-chain
  feature has not had a public release (`AGENTS.md`), so the asset-payments genesis format changes
  without a migration path; chains created on the M4 branch are recreated.
- **Settings:** the "distinct script hashes" check (`AssetPaymentsSettings.java:205-207`) applies to
  dedicated vaults. Lanes share the open vault's hash by design.

## 8. Milestones

| ID | Scope | Entry | Exit criteria |
|---|---|---|---|
| OV1 | Contracts and ledger: ids and `laneOf`, new datums and reasons, `OpenDepositClaimV1`, open-vault admission, `ASSET_REGISTER`, `CLAIM_DEPOSIT`, `RELEASE_DEPOSIT`, the three indexes, `TRANSFER` by index, genesis settings. | ADR accepted | Unit tests for every D6–D10 rule and refusal. Golden vectors for `laneId` and `OpenVaultId` computed by an independent implementation. Replay and root parity on two nodes. I50–I52, I55, I56. |
| OV2 | On chain: `OpenVaultValidator` and `open_vault.ak`, conformance per redeemer, the negative suite (§10), the differential suite, budgets, and the backend default. | OV1 codecs | Every §10 on-chain case passes on both backends with identical verdicts. Applied sizes and batch budgets recorded. D14 layout decided. I49, I53. |
| OV3 | Off chain: the observer's `open-vault` block, shard bootstrap, executor, builders, body check, acceptor, exit relayer, reconciliation, payout observer. | OV2 scripts | Unit tests per component. A two-lane `PayoutWorld` test with shared shards. |
| OV4 | Domain API and reference client. | OV1 | API tests. Client tests for held deposits, claim, release and listing display. |
| OV5 | Devnet. | OV3, OV4 | On Yaci DevKit with three nodes: genesis with ADA and USDM vaults plus an open vault; mint a new token after genesis; deposit it (held); list it by threshold; claim; transfer; withdraw to `PAID` through `Settle`; release and refund another deposit; one `Exit`; restart; identical roots on all nodes. Exit mode (`BalanceExit` of a lane, `RefundUncredited` of a held deposit) runs in a separate drill. |

## 9. Consequences

**Positive**
- New native tokens can be listed on a running chain by governance, with no restart, no observer
  change and no framework addition 7.
- Users never lose a deposit of an unlisted token: it is held, then credited or refunded.
- Dedicated vaults are untouched, so ADA and existing tokens keep their audited scripts and their
  own shards.

**Negative**
- A second custody script to review and audit, in two backends.
- All lanes share 16 shards, so lane throughput and mass-exit parallelism are lower than with
  dedicated vaults.
- Each listing needs an operator-funded floor top-up before its first `Settle`.
- Deposit records are no longer write-once in the open vault. D10 bounds this to two terminal
  transitions.
- Held deposits use ledger state until they are claimed or released, as unattributed outputs already
  do.

## 10. Verification

**Independent evidence.** `laneId` and `OpenVaultId` vectors are computed with an implementation
outside the code under test (for example Python `hashlib.blake2b` with `cbor2` canonical encoding).
The differential suite compares the two backends on every transaction below. Nothing is checked
against values the code under test produced.

**On-chain negative cases** (each must fail on both backends):
1. A `Settle` naming lane A that spends a lane-B continuation, a lane-B top-up, or a lovelace-only
   lane-B continuation.
2. A continuation whose datum names another lane, or whose value carries a second asset.
3. A payout claim whose `AssetValue` is another asset, or whose leaf names another lane.
4. `VaultContinuationV1`, `FloorTopUpV1` or `MigrationInV1` custody at the open address.
5. A `RefundAbsent` whose deposit holds one asset, proving absence under `OpenVaultId` (or the
   reverse); a `RefundUncredited` of a credited deposit.
6. `RefundReleased` with a `PENDING_LISTING` or `CREDITED` record, with a record of another
   `DepositId`, without the refund key, with a second script input, or with a changed value.
7. `AcceptProved` of a held deposit (its record is not `CREDITED`), or mixing two lanes' deposits.
8. An exit-mode `Consolidate` across lanes; a `BalanceExit` for lane A against lane B custody.
9. A lane asset with an empty policy (an ADA lane).
10. A lane id built with ordinal 0, which equals a dedicated vault's id.

**Ledger cases:**
- `ASSET_REGISTER` refusals: no open vault, ADA, duplicate asset (dedicated or lane), cap reached,
  CIP-113 policy, ticker clash (ignoring case), bad decimals, `HALTED`. Each refusal leaves the
  root unchanged except the decision record.
- `CLAIM_DEPOSIT`: success; lane not listed; lane paused or held; wrong signer; session-signed;
  after `RELEASE_DEPOSIT`; twice; the record's height becomes the claim height.
- `RELEASE_DEPOSIT`: each releasable reason; after `CLAIM_DEPOSIT`; twice; a dedicated-vault record.
- The held index at 32 entries; claim by id beyond the index.
- `TRANSFER` resolved through `ap/asset/` for a dedicated vault and for a lane.
- Replay, rollback, restart and root parity across nodes.

**Off chain:** two lanes settling on the same shard one after another; union shard mirror;
body-check refusals for each V19 breach; reconciliation of a two-lane open vault with held and
unattributed outputs.

## 11. Risks

| Risk | Mitigation |
|---|---|
| The julc script exceeds the size guard. | D14 delegate layout; Aiken default if smaller (D15). |
| A lane rule missed in the members' body check (`Settle` proves nothing). | V19 is on chain; the body check is small and gets its own review (059-§12). |
| Shared-shard contention slows payouts for popular lanes. | Executor serialises per shard; a busy token can later move to a dedicated vault (Q4). |
| The two backends diverge. | Differential suite (I53) in every build. |
| Governance lists a look-alike. | Ticker uniqueness, policy id display, governed history (D6, D13). |

## 12. Production and audit gates (in addition to 059-§12)

- An independent review of both open-vault backends against V19–V23 and D16.
- The differential suite and the §10 negative suite pass on the shipped envelopes.
- OV5 passes on a three-node devnet, including the exit drill.

## 13. Open questions

| ID | Question | Options | Lean |
|---|---|---|---|
| Q1 | Default and cap of `max-lanes`. | (a) 64 / 256; (b) 16 / 64. | (a): the lane index is one bounded list. |
| Q2 | Should dedicated vaults get `RELEASE_DEPOSIT` too (059-Q3)? | (a) later, with a dedicated-vault script change; (b) now. | (a): it would change shipped script hashes. |
| Q3 | Is ticker uniqueness enough against look-alikes? | (a) yes, plus policy display; (b) also pin an off-chain metadata hash in the listing. | (a) for v1. |
| Q4 | Can a busy lane move to a dedicated vault? | (a) through `MIGRATE` when 059-M4b lands; (b) never. | (a). |
| Q5 | Is `ASSET_REGISTER` allowed while `PAUSED`? | (a) yes (it moves no funds); (b) only `ACTIVE`. | (a). |

## 14. Alternatives considered

- **A literal wildcard: credit any token on first deposit.** Rejected by the maintainer: junk and
  look-alike tokens would become balances, and nothing would screen a hostile token.
- **Post-genesis dedicated vaults (059-M4b).** Kept for `MIGRATE`, but it needs framework
  addition 7 and a shard bootstrap per asset.
- **Deriving per-asset vault addresses from a template.** Not possible: each vault takes its own
  seeded shard policy id, so addresses cannot be derived, and every asset would need a bootstrap.
- **One open vault with the lane taken from the value only.** Rejected: lovelace-only custody would
  form a pool shared by all lanes (§1.3, D4).
- **Crediting held deposits automatically on listing.** Rejected by the maintainer: the work per
  listing would be unbounded, or capped, and the cap could be filled by spam.
- **An ADA lane.** Rejected: it would change the ADA-vault value rules (`vaultLovelace = 0`) and make
  lovelace-only outputs ambiguous.
- **Making `AssetVaultValidator` lane-aware.** Rejected: it has 48 bytes of headroom, and any change
  alters every shipped native vault hash.

## 15. Related findings (out of scope)

- Tokens received by transfer carry no min-ADA credit (059-Q19). Lanes inherit the same gap.
- No ledger path creates governed sweep claims yet (D11).
- The D8c shard-bootstrap gate is observed but not yet read by the payments ledger.

## Revision history

- r1 (2026-11-29): initial draft. The maintainer decided open custody with governed listing, owner
  claims for held deposits, and two backends with the smaller as the default.
