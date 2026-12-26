# ADR-078 — Atomic batch payments and ledger feature activation

- **Status:** Accepted (2026-12-26, r11, by the maintainer). r4 and r5 record the maintainer's answers to Q1–Q4.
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

The body, in the strict contract CBOR subset, is:

```
transfer_batch_body = [1, payers, legs]                       ; 1 is the body version
payers     = [1*16 [account(28), authorizer]]                 ; distinct accounts
legs       = [2*64 [payer: uint, to(28), asset, amount]]      ; payer is an index into payers, from 0
authorizer = [0] / [1, grant_id(32)]                          ; owner or session, as in the envelope
```

`asset` and `amount` are encoded as in `transfer_body`. Payers are listed in the order in which the legs first use them,
and every payer is used by at least one leg, so one set of legs has one encoding.

One action covers swaps and payouts: a payout is a batch with one payer. A one-leg batch is refused, because it is a
`TRANSFER`.

*Rejected:* separate swap and multi-pay actions (two sets of rules for one effect); linking two separate intents (the
first would need pending state on the chain, and a timeout to undo it).

### D2. Every payer signs the same envelope

- There are at most **16** payers. Each signs with its **owner** key or with a **session** key, as the body states for
  it, and one batch can mix the two.
- `IntentEnvelopeV1` keeps its format. Its `accountId` and authorizer must equal those of the first payer. Its body
  limit rises from 4,096 to 8,192 bytes for `TRANSFER_BATCH` only.
- The message is a new kind of `payments_message_v1`. It carries the envelope **once**:

  ```
  [1, 3, envelope: bytes, [1*16 signature]]                   ; one per payer, in payer order
  signature = [0, protected: bytes .size (1..256), public_key(32), signature(64)]   ; owner
            / [1, signature(64)]                                                    ; session key
  ```

- **Owner entry.** The ledger rebuilds the CIP-8 `Sig_structure` from `protected` and the envelope, and applies the
  other rules of ADR-059 D13 §1: the protected header, the address on the domain's network, and the key matching its
  credential. That credential must be the payer's registered owner. The client takes these fields from the CIP-30
  result, after checking that the payload is the envelope and is not hashed.
- **Session entry.** The key of the grant named for that payer must sign the envelope bytes. The grant must be
  registered for that account, unexpired and list `TRANSFER_BATCH`.
- The envelope passes the same checks as any intent: domain (network, chain, genesis, application), expiry and maximum
  TTL.
- Entries are checked by position: entry *i* must verify for payer *i*. The same key may serve several payers, and
  identical signatures are allowed wherever each verifies for its own payer.
- A missing, extra, misordered or invalid signature, an entry whose type differs from the payer's authorizer, a body
  that does not decode, or a wrong `accountId` or authorizer means the batch **does not authenticate**. It writes
  nothing and does not use up the `IntentId`.
- `TRANSFER_BATCH` is valid only in kind 3, and kind 3 carries only `TRANSFER_BATCH`. Any other pairing **does not
  authenticate**. It must not be a business refusal: otherwise a holder of the first payer's signature could send it
  alone in kind 0 or 1 and use up the batch's id.

The authorizers are inside the signed bytes, so nobody can later replace a wallet signature by a session one or charge
another grant. Recipients that pay nothing do not sign, as today. Nobody, including the submitting node, can drop a
leg, change an amount or extend the expiry.

**Session grants.** `SESSION_ACTIONS` becomes `{TRANSFER, TRANSFER_BATCH}`. The owner must list `TRANSFER_BATCH` in the
grant, so an existing grant gains no power. Each leg paid by a session passes today's grant checks for its asset, with
`TRANSFER_BATCH` as the action, so a grant for batches alone is enough: amount per payment, cumulative amount,
recipients and expiry. A grant has one usage counter per asset, shared by single transfers and legs. The per-payment
limit applies to each leg, so the cumulative limit is what bounds a whole batch, and clients say so when the owner
creates the grant.

*Rejected:* a signature per leg, or a body per payer (either would let a part be taken out of its context); the full
CIP-30 result per payer (it repeats the envelope, so 64 legs and 16 payers would need about 146 KB).

### D3. Legs apply in order, all or none

Each leg runs every check of today's `transfer` (`AssetPaymentsKernel.java:555`): asset known and enabled, no
self-transfer, known recipient, the ADR-066 pause, hold, freeze and KYC rules, the session's limits, balance and
overflow. The two share one implementation, so a rule added to a transfer applies to a leg.

Legs run in listed order over one write buffer. A leg sees the earlier legs, so an amount received in leg 1 can be
spent in leg 2, and a session's usage counts from leg to leg. The first refused leg refuses the batch, and no leg
takes effect.

*Rejected:* netting the legs first. It would hide a leg whose sender lacks the balance, and the per-leg control checks
would have no clear order.

### D4. One expiry and one id for the batch

`notAfterMs` is in the envelope, so there is one expiry, signed by every payer and judged against the block timestamp.
No setting is added. The `IntentId` is the hash of the envelope, so it is the same for every signer, and the batch is
single-use as a whole.

The last signer can wait until the expiry before submitting, so it holds a free option on the price. Clients therefore
default a multi-payer batch to **5 minutes**, or half the chain's maximum TTL if that is shorter, and show the
time left.

**A wallet signature cannot be taken back alone before the expiry.** Moving the funds away is not a cancellation: the
batch executes if the account is funded again in time, even by an earlier leg. Clients must say so before signing. The
payer's authorization is judged at execution. A wallet signature does not authenticate while another credential owns the
account, but it is valid again if the account rotates back before the expiry. A session signature ends for good when its
grant expires or is revoked, and an owner rotation revokes every grant. A payer therefore signs a replacement only after
the expiry, or after its session signature has ended. Clients show the earliest of the envelope's and the grants'
expiries. A cancel intent is later work (D8).

### D5. Receipts keep their format

A batch emits one `ReceiptV1`, under its `IntentId`:

- `accountId` is always the first payer;
- accepted: the asset is empty and the amount is 0;
- a leg refused: that leg's asset and amount, and the reason `<CODE>#<n>`, where `n` is the leg's position from 1. For
  example, `UNKNOWN_RECIPIENT#7`;
- the whole batch refused before any leg (`EXIT_MODE`): the plain code, an empty asset and the amount 0.

The `IntentId` commits to the envelope, and so to every leg. The envelope and an `ACCEPTED` receipt with its proof
therefore prove each leg. Clients must show the legs from the envelope after checking its hash, never the zero amount.

As for a transfer, an authenticated batch that a business rule refuses is used up; the parties sign a new one.

*Rejected:* a leg list in the receipt. It would store again, for the full retention period, what the id commits to.

### D6. A block executes at most 5,000 batch legs *(replaced in r2)*

`block.max-messages` (default 5,000) bounds the work of a block, but it counts messages. A compact 64-leg
batch is about 4.5 KB, so a 4 MiB block could hold about 930 batches, or **59,000 transfers**. (Computed from the
encodings, before the per-message envelope.)

The ledger therefore has a budget of **5,000 batch legs per block**, a constant:

- Before it executes the block's messages, the ledger walks the intent topic's messages in block order, as
  `context.messages()` hands them over. Protected topics therefore need no special case.
- A kind-3 message counts the legs of its envelope, when that decodes with action `TRANSFER_BATCH` and a valid body
  under the rules active at this height. Otherwise it counts 0. The signatures and the state are never consulted, so
  the count depends only on the block. A batch that counts 0 cannot authenticate, so nothing executes uncounted.
- A batch that would take the sum above the budget is skipped, and its legs are not added. A later, smaller batch may
  still fit.
- A skipped batch changes no payment state, emits no payment receipt and does not use up its `IntentId`. While it still
  authenticates (D4), it can be submitted again, in a new member message and, on a protected topic, with a fresh topic
  proof.

**A client resubmits the same signed bytes, never a newly signed batch.** The skipped one can stay valid until its
expiry, so a replacement signed before then could execute as well and pay twice.

Only batches are ever skipped. With `block.max-messages = M`, a block performs at most `min(64 × M, M + 5,000)`
transfers: about twice today's bound at the default 5,000, but up to 64 times on a chain with a small `M`. The
skipped batches are chosen before any signature is checked. When a block is executed, no signature is checked for a
skipped batch, for a kind-3 message that counts 0, or for one whose entries do not match its payers in number and type.
Every payer has a leg, so the budget also bounds the signatures that batches add. (Admission checks each candidate's own
signatures once, as for every intent, before a member votes or proposes.) The rule lives in the ledger, so a later
change to it goes through D7.

*Rejected:*
- *(r1's decision)* a weight per message in `block.max-messages`. It is a block-validity rule in the framework, which
  D7 cannot switch: a later build that decodes more batch forms would judge old blocks differently. It would also touch
  selection, catch-up, protected topics and every wrapper of a state machine.
- A smaller leg cap alone: even 8 legs allow several times the transfers of a full block today.

### D7. Later ledger rules are turned on at a governed height

The switch ships now, before anything needs it, because every node must already understand it (§1.3). It belongs to the
payments ledger. Other state machines and the framework are not affected.

**Order of a change.** It follows governed composite profiles (ADR app-layer/015): operators first install the new build
on every node, then members approve, and the rules change at an agreed height soon after. The upgrade time is therefore
before the approval, and the wait after it only has to be a short margin.

**Command.** `PaymentsGovernanceV1` gains action `[10, feature_id, height]`, `FEATURE_ACTIVATE`. `feature_id` is a
positive u32 and `height` a non-negative signed 64-bit integer. Height 0 withdraws a pending feature. It is approved by
the membership threshold like every other action.

**Setting.** `feature-governance.min-activation-lag` is the least number of blocks between the deciding block and the
height: default **20**, from 1 to 100,000, the default and range of the composite's `min-activation-lag`. It is a
consensus setting of the payments ledger, equal on every member and fixed at genesis like `max-intent-ttl-ms`. Members
can always choose a later height for a feature.

**State.** `ap/features` holds the list `[* [feature_id, height]]`, sorted by id, at most 64 entries. It is absent until
the first decision.

**Effect.** A feature is active in every block at or above its height. The rules in force are read once, at the start of
the block, and a decision only ever concerns later blocks, so no block changes rules midway.

**Applying the command.** It never depends on whether this build knows the feature, so every build records the same
bytes. It is decided against the latest staged list, so two decisions in one block both take effect. The checks run in
this order, and the first that fails is the refusal:

1. `ALREADY_ACTIVE`: the id is recorded at or below the deciding block's height. An active feature is never turned off;
   a correction is a new feature.
2. `NOT_PENDING`: `height` is 0 and the id is not recorded.
3. `NOT_LATER`: `height` is not 0, the id is recorded, and `height` is not above the recorded one.
4. `TOO_SOON`: the id is not recorded and `height` is below the deciding block's height + the minimum lag.
5. `TOO_MANY_FEATURES`: the id is not recorded and the list is full.

An accepted height 0 removes the pending entry, and the key itself when the list becomes empty, so the feature never
becomes active unless members approve it again with the full lag. This is also how a mistyped height is corrected. A
postponement and a withdrawal need no lag, so both work until the block before the height.

The decision record has no subject, and `from` and `to` are 0; the command bytes it holds carry the id and the height.
The lag counts from the last approval needed, so members propose a height with some room.

**A build that does not know an active feature stops executing.** At the top of `apply`, before any message, it throws
and logs the feature and the height itself, because the engine logs only the error type. It must not throw per message:
those paths turn an error into a dropped message, which would diverge. Startup refuses the same way when the next block
needs an unknown feature.

Such a node proposes no block, votes for none and commits none, so it cannot diverge. It may still sign timeouts, which
is harmless and helps the others move past its turns as leader; each such turn costs one round timeout. After an upgrade
it catches up normally.

**Protection against mistakes.** These are safeguards, not guarantees:

- The governance route, the only way to submit one, refuses an approval for a feature its build does not know, unless
  the operator confirms it. An approval therefore normally means that the member's node is ready. This check is outside
  the state machine and affects no other member.
- Membership or the threshold can change between the approval and the height. Status therefore lists the features the
  build knows and the recorded heights, and a node logs a warning when a recorded feature is unknown to its build.
  Operators check every member before the height, and postpone if too few are ready.
- Members on any build from this release on can approve a postponement or a withdrawal, with that confirmation, because
  recording the command needs no knowledge of the feature. They must do so before the height.

**Genesis.** `TRANSFER_BATCH` is part of the base rules and needs no activation. The release that brings the first
feature also adds a genesis setting that lists features active from height 1. That setting enters the settings digest
only when it is not empty, so existing chains keep their digest.

*Rejected:*
- *(r4's decision, never reviewed)* a date with 5 days' notice. It gave time to upgrade after the approval, but nodes
  are upgraded before it. It needed a rule to turn the date into a height, and it delayed urgent fixes.
- A separate readiness message from every member, as for composite profiles. One offline member could then block a
  feature. Here a threshold is enough: a node without the feature stops and catches up after its upgrade.
- One switch in the framework for every state machine: only payments needs it now. It can move there when a second one
  does.
- `ActivationSchedule` in configuration: nothing detects a member with a different height until roots differ, and the
  ledger refuses changed settings at startup.
- A version number instead of feature ids: it forces chains to take unrelated changes together and in order.
- Upgrading every node at once without a switch: a member that restarts late or early diverges.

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
| Cancel intent | a new action that marks an `IntentId` used, signed by one of its payers |
| More legs or payers, or another leg budget | new caps by height; more than 8,192 body bytes needs a new envelope limit |
| Withdrawal legs | a new body version |

Ledger features do not cover changes to blocks, votes or the framework. Those follow their own ADRs.

### D9. Standalone ledger only, for now

In a composite, admission rules see one `amount`, `asset` and `toAccount` per intent (ADR-066 D8). A rule such as
`facts.action != "TRANSFER" || facts.amount <= limit` would let every batch through. A payments component therefore does
not support `TRANSFER_BATCH`: its kernel refuses kind 3 at admission and authorization, writing nothing, and its domain
API neither lists nor encodes the action. A grant that lists it has no effect there. Composites need per-leg facts and
events first, which is a separate decision.

### D10. Clients and routes

- The domain API's `intents/encode` and `intents/message` routes also handle batches. `intents/message` accepts a
  partly signed batch and reports which payers have signed. Neither stores or submits anything.
- The payments client lets the first party build a batch, sign it and share it as a file or link. The other party sees
  every leg, with what it gives and gets, and signs. The last signer submits. This exchange is off the chain and is not
  consensus.
- A client must re-derive the legs from the envelope bytes it signs, not from text sent by the other party.
- The explorer shows a batch as one transaction with its legs, in the history of every account named in a leg.
- When a batch was skipped and later accepted, the explorer marks the earlier message "not executed; decided at height
  N" instead of reporting its later receipt as inconsistent.

## 3. Threat model

| Actor | Can | Cannot |
|---|---|---|
| Submitting node or member | delay or censor a batch | change, split, reorder or extend it |
| Payer | refuse to sign; submit late, within the expiry | take one leg only; replay it; take back a wallet signature before the expiry; an owner rotation only suspends it |
| Outsider with a partly signed batch | read it | submit it with effect |
| Recipient who pays nothing | receive an amount it did not ask for, as today | |
| Holder of a payer's session key | sign batches the grant allows, at any price within its limits | exceed the grant's limits, recipients or expiry; sign without `TRANSFER_BATCH` in the grant |
| Fewer than a threshold of members | propose a feature | activate one |

A partly signed batch reveals its terms to whoever holds it. Once submitted, its legs are as visible as any transfer.

## 4. Invariants

| ID | Invariant | Decisions |
|---|---|---|
| B1 | A batch changes balances only if, for every payer, the registered owner or the key of the grant named in the body signed the exact envelope bytes. | D2 |
| B2 | Either every leg takes effect or none does. | D3 |
| B3 | A batch preserves the total of every asset. | D3 |
| B4 | A leg passes only if the same transfer would pass on the state left by the earlier legs, under the same owner or a grant for both actions. | D2, D3 |
| B5 | A batch takes effect at most once, and never after `notAfterMs`. | D4 |
| B6 | An incomplete or altered batch writes nothing and does not use up its id. | D2 |
| B7 | A block executes at most 5,000 batch legs, and a batch skipped for this changes no payment state and stays usable. | D6 |
| B8 | Every build from this release on writes identical state for every `FEATURE_ACTIVATE` command. | D7 |
| B9 | A build that does not know an active feature votes for and commits no block at or above its height. | D7 |
| B10 | Below its height, a feature changes no state, outcome, receipt or block validity. | D7, D8 |

## 5. Compatibility

- New: message kind 3, action `TRANSFER_BATCH`, governance action 10, key `ap/features`, setting
  `feature-governance.min-activation-lag`. The framework does not change.
- Changed in place: the envelope's body limit for `TRANSFER_BATCH`, the actions a grant may list, and the settings
  digest, which now covers `feature-governance.min-activation-lag`.
- Unchanged: the formats of `IntentEnvelopeV1`, `TRANSFER`, session grants and `ReceiptV1`, the vault scripts and every
  L1 format. Exits and proofs of balances do not change.
- Members must not mix this release with an earlier one on one chain. As with other preview changes, chains are
  redeployed.

Representative message sizes, computed with the longest ids, assets and amounts and a typical wallet signature:

| Legs | Payers | Envelope body | Message, wallets | Message, session keys |
|---|---|---|---|---|
| one `TRANSFER` | 1 | | 563 bytes | |
| 2 | 2 | 282 bytes | 901 bytes | 791 bytes |
| 16 | 4 | 1,832 bytes | 2,799 bytes | 2,545 bytes |
| 64 | 1 | 6,822 bytes | 7,267 bytes | 7,229 bytes |
| 64 | 16 | 7,317 bytes | 10,372 bytes | 9,254 bytes |

The body column is for wallets; with 64 legs and 16 session payers the body is 7,861 bytes, the largest possible, so it
fits the 8,192-byte limit. Every size fits the default `max-message-bytes` of 65,536. A chain that lowers it may not
fit every batch: the host refuses a larger message at submission, and nothing is executed.

**Parallel execution (ADR-067).** `predictedKeys` covers every leg, and the batch's signatures join the block's
signature batch. Both are node-local. Batches touch more accounts, so they conflict and re-run more often.

## 6. Milestones

| ID | Content | Exit criteria |
|---|---|---|
| M1 | Codecs, multi-payer authorization, the shared leg rule, receipts, predicted keys | T1–T5 |
| M2 | The leg budget | T6 |
| M3 | `FEATURE_ACTIVATE`, the stop rule, status and the warning | T7, T8 |
| M4 | Routes, payments client, explorer, documentation | T9 |
| M5 | Cluster acceptance and measurement | T10, T11 |

M1–M3 ship in one release: neither the batch, the leg budget nor the switch can be added to a running chain safely.

## 7. Verification

- **T1** Codec vectors for the body, kind 3 and action 10, checked by a second encoder outside the Java code.
- **T2** Authorization: each signature missing, extra, invalid for its position, over other bytes, or by a former owner;
  an owner entry for a session payer and the reverse; a grant that is unknown, revoked, expired, of another account, or
  without `TRANSFER_BATCH`; a wrong network, chain, genesis or expiry; a batch envelope in kinds 0, 1 and 2, and another
  action in kind 3. Each writes nothing and leaves the id usable. One key that serves two payers is accepted. A grant
  revoked or an owner rotated after signing stops the batch. After a rotation from A to B and back to A, a wallet
  signature of A authenticates again and a session signature does not.
- **T3** Differential: a batch gives the balances and grant usage of its transfers run one by one, for random legs and
  mixed owner and session payers, with grants for both actions. A grant for `TRANSFER_BATCH` alone pays legs and no
  single transfer, and the reverse. Session limits are crossed by a single leg, by the sum of legs, and by a batch after
  single transfers in the same block.
- **T4** Refusal at the first, second, a middle and the last leg position, for every reason code, and `EXIT_MODE`: only
  the replay entry and the receipt remain.
- **T5** Serial and parallel execution give identical roots on blocks of conflicting batches and transfers.
- **T6** Leg budget: a block at the budget, one batch above it, and a smaller batch after a skipped one, in serial and
  parallel execution. Messages at the boundary whose envelope does not decode, or whose signatures are invalid. Skipped
  and zero-count batches add no signature checks. A skipped batch is resubmitted and succeeds, also on a protected topic
  with a fresh proof.
- **T7** Activation: every refusal, a postponement and a withdrawal inside the minimum lag, a new activation after a
  withdrawal, two decisions in one block, and an unknown feature, with golden bytes for each decision record. Two
  builds, one knowing a test feature and one not, have equal roots up to the height, live and on replay.
- **T8** At the height the older build commits and votes for nothing, live and after a restart, and logs the feature.
  The other members go on. After its upgrade it catches up to equal roots. A membership change before the height is
  included.
- **T9** A two-browser swap with CIP-30 wallets, and a payout signed by a session key, including expiry, a refused leg,
  and a batch that was skipped and then accepted.
- **T10** A multi-node cluster: equal height, root, profile and genesis; proofs, restart and catch-up with batches.
  A composite chain refuses a batch with no payment state, marker or payment receipt; its ordinary binding receipt
  records the rejection.
- **T11** Block time for blocks full of 64-leg batches, with one and with 16 payers, against blocks of transfers.

  Measured with `TransferBatchBlockBenchmark` (execution and commit on the real store, 16-core laptop under other load,
  medians of 3 × 5 blocks, new signatures, serial): 1,000 transfers 65 ms, 5,000 transfers 213 ms, 5,000 legs in
  one-payer batches 58 ms, and 5,000 legs in 16-payer batches 94 ms. A block full of batches costs less than one with as
  many transfers, so the budget of 5,000 stands.

## 8. Risks

- **Signing prompts.** CIP-30 wallets may show the payload as raw bytes, and hardware wallets may limit its size. M4
  tests real wallets at 64 legs. If one fails, clients use fewer legs; the consensus cap does not change.
- **Longer blocks.** D6 states the bound. T11 measures it before release; if a full block is too long for the round
  timeout, the budget is lowered.
- **Skipped batches.** On a chain at the leg budget, a client sees no receipt and must submit the same bytes again
  before the expiry.
- **Stolen session key.** It can now pay many recipients at once or agree to a bad swap. The grant's cumulative limit,
  recipients and expiry bound the loss, and the owner must opt in.
- **Activation without enough upgraded nodes.** The chain halts at the height rather than diverging. Finality resumes
  once a threshold has upgraded. The governance status and the log show it in advance.

## 9. Maintainer decisions

| ID | Question | Decision (2026-12-25) |
|---|---|---|
| Q1 | Caps per batch? | 64 legs and 16 payers |
| Q2 | Leg budget per block? | 5,000, unless T11 shows it is too slow |
| Q3 | Notice before a feature? | Aligned with composite profiles: at least 20 blocks by default, a setting of the payments ledger |
| Q4 | Session keys in the first version? | Yes |

## 10. Revision history

- **r1** (2026-12-25): initial version.
- **r2** (2026-12-25, responds to the Fable and Codex reviews of 6e574a86a): D6 is now a leg budget inside the ledger,
  not a block-validity weight; D2 names the envelope checks and makes a batch in another message kind unauthenticated;
  D4 withdraws the claim that moving funds voids a batch and bounds the client default by the chain's TTL; D5 names the
  refused leg and covers whole-batch refusals; D7 fixes the refusal order, the decision record, what a stopped node
  still does, and drops the claim of a guaranteed quorum; D9 covers the kernel and the domain API.
- **r3** (2026-12-25, responds to the second reviews, of ff49defcb; Fable approved it with notes): D6 defines the exact
  leg count, the retry rule and the general bound; D7 decides commands against the staged list and moves the
  unknown-feature check to the submission tools, so any member can approve a postponement; D4's client default suits
  short TTLs; D10 covers a skipped and later accepted batch; T10 allows a composite's binding receipt.
- **r4** (2026-12-25, after both reviews approved r3, 3c812d832): D1 and D2 raise the caps, carry the envelope once and
  let each payer sign with a wallet or a session key; D3 applies the grant's limits to each leg; D6 counts the legs of
  the one envelope; D7 activated a feature by date (withdrawn in r5).
- **r5** (2026-12-25, records the maintainer's decisions): D7 is again by height, now in the order of composite
  profiles (upgrade, approve, activate), with the setting `feature-governance.min-activation-lag`, default 20;
  postponements need no lag, and `TOO_FAR` is added. No question is open.
- **r6** (2026-12-25, responds to the reviews of 6ad04cb93): D2 names the action checked for legs and checks signatures
  by position; D4 says what ends a signature early; D6 chooses the skipped batches before any signature is checked; D7
  lets members withdraw a pending feature, which replaces `TOO_FAR`.
- **r7** (2026-12-25, responds to the reviews of 570e3bbae; Fable approved it): D2 and D4 correct the wording on shared
  keys and on rotating back to an earlier owner; D7 deletes the empty list.
- **r8** (2026-12-25, wording found while implementing M3; no rule changes): D7's protections name what exists. There is
  no payments CLI, and the ledger itself warns on every node instead of a gateway tool.
- **r9** (2026-12-25, responds to the implementation reviews of a9c78ad1e; no rule changes): D6 says that its promise
  about unchecked signatures is about executing a block, not about admission.
- **r10** (2026-12-26, responds to the implementation reviews of 8800a7697; no rule changes): §5 leaves a lowered message
  limit to the host's check at submission; T4 names the positions tested, since every leg runs the same code.
- **r11** (2026-12-26): accepted by the maintainer, with M1–M5 implemented; no other change.
