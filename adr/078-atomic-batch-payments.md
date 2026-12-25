# ADR-078 — Atomic batch payments and ledger feature activation

- **Status:** Proposed (r1, 2026-12-25). Design only; no implementation.
- **Builds on:** ADR-059 (D13 authorization, D14 ledger and receipts), ADR-066 (D4–D6 controls, D8 composite
  component), ADR-067 (parallel execution), ADR-071 (D6 replay window), ADR app-layer/010.1 (height-gated changes).
- **Amends:** ADR-059's non-goal "swaps, issuance or lending". Settling a swap that the parties already agreed becomes
  a goal of the payments ledger. Order matching, price discovery, issuance and lending stay non-goals.
- **Base:** `origin/main` at `5eb828f14`. Every path and line below was read there.
- **Risk:** high. It adds a user action that moves funds, a multi-party signature rule and a consensus switch.

**Preview policy.** Yano X is in preview, so this ADR changes the v1 formats in place and keeps no mixed-version path
for its own release. From this release on, later ledger changes use the switch of D7.

**Notation.** `ledger/` is `ledgers/asset-payments/ledger/src/main/java/org/yanoproject/x/assetpayments/ledger/`,
`contracts/` is `ledgers/asset-payments/contracts/src/main/java/org/yanoproject/x/assetpayments/contracts/`, and
`engine/` is `framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/`.

## 1. Context

### 1.1 The need

A `TRANSFER` moves one asset from one account to another. Two cases need several transfers that all happen or none do:

- **Swap.** X pays 100 ABC to Y, and Y pays 50 ADA to X. With two separate transfers, one party pays first and carries
  the risk that the other never does.
- **Payout.** One payer pays many recipients, for example a payroll. Today that is one signature and one message each.

A payment plus a fee, or a settlement among three parties, is the same shape.

### 1.2 What the ledger already gives

- Each intent is decided in a write buffer that is dropped whole on any refusal
  (`ledger/AssetPaymentsKernel.java:300`, `decideIntent`), so several transfers in one intent are atomic already.
- `ROTATE_OWNER` is one envelope signed by two credentials, so a multi-signature intent has a precedent
  (`WalletAuthorizer.authorizeRotation`).
- The signed envelope carries `notAfterMs`, bounded by `max-intent-ttl-ms` (default 600,000), and the replay window
  makes an `IntentId` single-use.

What is missing is authorization: an envelope names one account, and one owner or session signs for it.

### 1.3 Why later changes can split a chain

Nodes must compute the same state root for every block. A node that ignores a message and a node that executes it
diverge, and the chain stalls. Today three things stand in the way of adding a rule to a running payments chain:

- An unknown message kind or action writes nothing (`AssetPaymentsStateMachine.java:1580`, `decideIntent`), while a
  newer build would execute it.
- An unknown governance action is `MALFORMED` and writes nothing (`PaymentsGovernance.java:131`), while a newer build
  would store a proposal. So a switch added later cannot turn itself on safely.
- The settings digest is written at genesis and a restart with other settings is refused
  (`AssetPaymentsStateMachine.java:372-376`), so a new setting cannot carry the switch either.

The framework's `ActivationSchedule` reads heights from each node's configuration. The status route shows them so that
operators can compare members by eye; nothing on the chain agrees them.

## 2. Decisions

### D1. One new intent, `TRANSFER_BATCH`

The body is `[1, legs]`, with `legs = [2*16 [from(28), to(28), asset, amount]]`, in the strict contract CBOR subset.
`asset` and `amount` are encoded as in `transfer_body`. The leading `1` is the body version.

One action covers swaps and payouts: a payout is a batch with one payer. A one-leg batch is refused, because it is a
`TRANSFER`.

*Rejected:* separate swap and multi-pay actions (two sets of rules for one effect); linking two separate intents (the
first would need pending state on the chain, and a timeout to undo it).

### D2. Every payer signs the same envelope

- The payers are the distinct `from` accounts, in the order in which they first appear. There are at most **4**.
- `IntentEnvelopeV1` is unchanged. Its `accountId` must be the first payer, and its authorizer must be the owner.
- The message is a new kind of `payments_message_v1`: `[1, 3, [1*4 [cose_sign1, cose_key]]]`, with exactly one entry
  per payer, in payer order. Each part keeps the 16 KiB limit.
- Every entry must verify under the ADR-059 D13 §1 profile. Every payload must be byte-identical to the first, and the
  signer of entry *i* must be the registered owner of payer *i*.
- A missing, extra, repeated or misordered signature, a body that does not decode, or a wrong `accountId` means the
  batch **does not authenticate**. It writes nothing and does not use up the `IntentId`.
- `TRANSFER_BATCH` is valid only in kind 3, and kind 3 carries only `TRANSFER_BATCH`.

Recipients that pay nothing do not sign, as today. Nobody, including the submitting node, can drop a leg, change an
amount or extend the expiry.

Session keys cannot sign a batch. `SESSION_ACTIONS` stays `{TRANSFER}`, so no existing grant gains a power.

*Rejected:* a signature per leg, or a body per payer (either would let a part be taken out of its context).

### D3. Legs apply in order, all or none

Each leg runs every check of today's `transfer` (`AssetPaymentsKernel.java:555`): asset known and enabled, no
self-transfer, known recipient, the ADR-066 pause, hold, freeze and KYC rules, balance and overflow. The two share one
implementation, so a rule added to a transfer applies to a leg.

Legs run in listed order over one write buffer. A leg sees the earlier legs, so an amount received in leg 1 can be
spent in leg 2. The first refused leg refuses the batch, and no leg takes effect.

*Rejected:* netting the legs first. It would hide a leg whose sender lacks the balance, and the per-leg control checks
would have no clear order.

### D4. One expiry and one id for the batch

`notAfterMs` is in the envelope, so there is one expiry, signed by every payer and judged against the block timestamp.
No setting is added. The `IntentId` is the hash of the envelope, so it is the same for every signer, and the batch is
single-use as a whole.

The last signer can wait until the expiry before submitting, so it holds a free option on the price. Clients therefore
default a multi-payer batch to **5 minutes** and show the time left. A payer can already void a batch it signed by
moving the funds elsewhere; a cancel intent is later work (D8).

### D5. Receipts keep their format

A batch emits one `ReceiptV1`, under its `IntentId`:

- accepted: `accountId` is the first payer, the asset is empty and the amount is 0;
- refused by a business rule: the asset and amount of the refused leg, with that leg's reason code.

The `IntentId` commits to the envelope, and so to every leg. The envelope and an `ACCEPTED` receipt with its proof
therefore prove each leg. Clients must show the legs from the envelope after checking its hash, never the zero amount.

As for a transfer, an authenticated batch that a business rule refuses is used up; the parties sign a new one.

*Rejected:* a leg list in the receipt. It would store again, for the full retention period, what the id commits to.

### D6. A batch counts as its legs in the block limit

`block.max-messages` (default 5,000) bounds the work of a block, but it counts messages. With 16 legs, the smallest
batch is 1,365 bytes, so a 4 MiB block could hold about 3,000 batches, or **49,000 transfers**. (Computed from the
encodings, before the per-message envelope.)

`AppStateMachine` gains `int messageWeight(AppMessage message)`, default 1. It is a pure function of the topic and body
and is in `1..64`. The payments ledger returns the number of legs of a decodable kind-3 body, and 1 otherwise. It
verifies nothing.

- A block is valid only if the sum of its weights is at most `block.max-messages`. The check sits beside today's count
  check (`engine/AppChainEngine.java:4804`) and applies to proposals and catch-up alike.
- The proposer selects by the same sum, and `block.proposer-max-messages` caps the same sum. A message that does not
  fit stays in the pool.
- A machine that does not override the method behaves as today.
- A composite returns 1 for every message in this version, since D9 keeps batches out of composites.

This must ship with batches: adding a block-validity rule later would itself be a consensus change, and one outside the
ledger's switch (D7).

*Rejected:* relying on the byte limit (the numbers above); a cap inside `apply` (it would refuse valid, signed batches
because of their position in a block).

### D7. Later ledger rules are turned on by a governed height

The switch ships now, before anything needs it, because every node must already understand it (§1.3).

**Command.** `PaymentsGovernanceV1` gains action `[10, feature_id, height]`, `FEATURE_ACTIVATE`. `feature_id` is a
positive u32 and `height` a positive u64. It is approved by the membership threshold like every other action.

**State.** `ap/features` holds the sorted list `[* [feature_id, height]]`, at most 64 entries. It is absent until the
first decision.

**Applying the command.** It never depends on whether this build knows the feature, so every build records the same
bytes:

- `height` must be at least the deciding block's height + 100, else `TOO_SOON`.
- A new id is recorded. A full list refuses with `TOO_MANY_FEATURES`.
- An id that is not yet active can be moved to a **later** height, never an earlier one (`NOT_LATER`). This is how
  members postpone a feature after finding a defect.
- An id that is already active is refused with `ALREADY_ACTIVE`. A feature is never turned off; a correction is a new
  feature.

**Effect.** A feature is active in every block at or above its height. The list is read once at the start of the block.
Since a decision lies at least 100 blocks ahead, no block changes rules midway.

**A build that does not know an active feature stops.** Before it executes anything in such a block it fails the block
with an error naming the feature. It does the same at startup when the next block needs one. It then votes for nothing
and commits nothing, so it cannot diverge. After an upgrade it catches up normally.

**Protection against mistakes.** A node refuses to submit its own approval for a feature its build does not know
(`UNKNOWN_FEATURE`, in the local submission check). So the approvals come from nodes that run the new code, and there
are at least a threshold of them, which is also what finality needs. Status lists the features the build knows and the
recorded heights. The doctor warns when a recorded feature is unknown to its node.

**Genesis.** `TRANSFER_BATCH` is part of the base rules and needs no activation. The release that brings the first
feature also adds a genesis setting that lists features active from height 1. That setting enters the settings digest
only when it is not empty, so existing chains keep their digest.

*Rejected:*
- `ActivationSchedule` in configuration: nothing detects a member with a different height until roots differ, and the
  ledger refuses changed settings at startup.
- A version number instead of feature ids: it forces chains to take unrelated changes together and in order.
- Upgrading every node at once without a height: a member that restarts late or early diverges.

### D8. Rules for every later ledger change

- **E1.** Bytes that are refused or ignored today stay so below the activation height. New behaviour takes a new
  message kind, action, body version or governance code, or an explicit height check.
- **E2.** Existing encodings and ids never change meaning. An `IntentId` signed for the old rules keeps its meaning.
- **E3.** A changed rule keeps both versions in the code, chosen by the block's height, so replay from genesis gives
  the same roots.
- **E4.** Every feature ships with a replay test: the old history on the new build gives identical roots, and a chain
  that crosses the height agrees on every member.

Admission uses the candidate height, so a node does not accept a message whose rule is not active yet.

| Likely later feature | How it is added |
|---|---|
| Session keys in batches | a new message kind that names each payer's grant; grants need a new action name |
| Cancel intent | a new action that marks an `IntentId` used, signed by one of its payers |
| More legs or payers | new caps by height; more than 4,096 body bytes needs a new envelope limit |
| Withdrawal legs | a new body version |

Ledger features do not cover changes to blocks, votes or the framework. Those follow their own ADRs.

### D9. Standalone ledger only, for now

In a composite, admission rules see one `amount`, `asset` and `toAccount` per intent (ADR-066 D8). A rule such as
`facts.action != "TRANSFER" || facts.amount <= limit` would let every batch through. A payments component therefore
does not support `TRANSFER_BATCH`, and treats it as any other unsupported action. Composites need per-leg facts and
events first, which is a separate decision.

### D10. Clients and routes

- The domain API's `intents/encode` and `intents/message` routes also handle batches. `intents/message` accepts a
  partly signed batch and reports which payers have signed. Neither stores or submits anything.
- The payments client lets the first party build a batch, sign it and share it as a file or link. The other party sees
  every leg, with what it gives and gets, and signs. The last signer submits. This exchange is off the chain and is not
  consensus.
- A client must re-derive the legs from the envelope bytes it signs, not from text sent by the other party.
- The explorer shows a batch as one transaction with its legs, in the history of every account named in a leg.

## 3. Threat model

| Actor | Can | Cannot |
|---|---|---|
| Submitting node or member | delay or censor a batch | change, split, reorder or extend it |
| Payer | refuse to sign; submit late, within the expiry; void it by moving funds | take one leg only; replay it |
| Outsider with a partly signed batch | read it | submit it with effect |
| Recipient who pays nothing | receive an amount it did not ask for, as today | |
| Fewer than a threshold of members | propose a feature | activate one |

A partly signed batch reveals its terms to whoever holds it. Once submitted, its legs are as visible as any transfer.

## 4. Invariants

| ID | Invariant | Decisions |
|---|---|---|
| B1 | A batch changes balances only if every distinct payer's registered owner signed the exact envelope bytes. | D2 |
| B2 | Either every leg takes effect or none does. | D3 |
| B3 | A batch preserves the total of every asset. | D3 |
| B4 | A leg passes only if the same transfer would pass on the state left by the earlier legs, with an owner's signature. | D3 |
| B5 | A batch takes effect at most once, and never after `notAfterMs`. | D4 |
| B6 | An incomplete or altered batch writes nothing and does not use up its id. | D2 |
| B7 | The weights of a block's messages sum to at most `block.max-messages`. | D6 |
| B8 | Every build from this release on writes identical state for every `FEATURE_ACTIVATE` command. | D7 |
| B9 | A build that does not know an active feature commits no block that needs it. | D7 |
| B10 | Below its height, a feature changes no state, outcome or receipt. | D7, D8 |

## 5. Compatibility

- New: message kind 3, action `TRANSFER_BATCH`, governance action 10, key `ap/features`, `messageWeight`.
- Unchanged: `IntentEnvelopeV1`, `TRANSFER`, session grants, `ReceiptV1`, the settings digest, the vault scripts and
  every L1 format. Exits and proofs of balances do not change.
- Members must not mix this release with an earlier one on one chain. As with other preview changes, chains are
  redeployed.

Computed message sizes with worst-case ids, assets and amounts:

| Legs | Payers | Envelope body | Message |
|---|---|---|---|
| one `TRANSFER` | 1 | | 563 bytes |
| 2 | 2 | 273 bytes | 1,476 bytes |
| 16 | 1 | 2,163 bytes | 2,630 bytes |
| 16 | 4 | 2,163 bytes | 10,508 bytes |

16 legs fit the 4,096-byte body limit; 32 do not (4,324 bytes). All fit the default `max-message-bytes` of 65,536.

**Parallel execution (ADR-067).** `predictedKeys` covers every leg, and the batch's signatures join the block's
signature batch. Both are node-local. Batches touch more accounts, so they conflict and re-run more often.

## 6. Milestones

| ID | Content | Exit criteria |
|---|---|---|
| M1 | Codecs, multi-payer authorization, the shared leg rule, receipts, predicted keys | T1–T5 |
| M2 | `messageWeight` in the framework and the payments ledger | T6 |
| M3 | `FEATURE_ACTIVATE`, the stop rule, status and doctor | T7, T8 |
| M4 | Routes, payments client, explorer, documentation | T9 |
| M5 | Cluster acceptance and measurement | T10, T11 |

M1–M3 ship in one release: neither the batch, the weight rule nor the switch can be added to a running chain safely.

## 7. Verification

- **T1** Codec vectors for the body, kind 3 and action 10, checked by a second encoder outside the Java code.
- **T2** Authorization: each signature missing, extra, repeated, swapped, over other bytes, by a former owner, or by a
  session. Each writes nothing.
- **T3** Differential: a batch gives the balances of its transfers run one by one, for random legs.
- **T4** Refusal at every leg position, for every reason code: only the replay entry and the receipt remain.
- **T5** Serial and parallel execution give identical roots on blocks of conflicting batches and transfers.
- **T6** Weight: a block at the limit is accepted and one above is refused, in proposal and catch-up; other machines
  accept the same blocks as before.
- **T7** Activation: too soon, move later, move earlier, already active, full list, unknown feature. Two builds, one
  knowing a test feature and one not, have equal roots up to the height.
- **T8** At the height the older build stops with the named error, and catches up to equal roots after its upgrade.
- **T9** A two-browser swap with CIP-30 wallets, including expiry and a refused leg.
- **T10** A multi-node cluster: equal height, root, profile and genesis; proofs, restart and catch-up with batches.
- **T11** Block time for blocks full of 16-leg batches against blocks of transfers with the same weight.

## 8. Risks

- **Signing prompts.** CIP-30 wallets may show the payload as raw bytes, and hardware wallets may limit its size. M4
  tests real wallets at 16 legs. If one fails, clients use fewer legs; the consensus cap does not change.
- **Cost per weight.** A leg is assumed to cost at most a transfer. T11 checks it before release.
- **Activation without enough upgraded nodes.** The chain halts at the height rather than diverging. Finality resumes
  once a threshold has upgraded. The submission check and the doctor make this unlikely.

## 9. Open questions

| ID | Question | Lean |
|---|---|---|
| Q1 | Are 16 legs and 4 payers the right first caps? | Yes; larger payouts use several batches |
| Q2 | Is the weight rule (D6) worth a framework method, or should the leg cap be smaller instead? | Weight rule: a cap of 8 still allows several times the transfers of a full block today |
| Q3 | Is 100 blocks enough notice for an activation? | Yes as a floor; operators choose the real height |
| Q4 | Should session keys sign batches in the first version, for automated payouts? | No; add them as the first feature |

## 10. Revision history

- **r1** (2026-12-25): initial version.
