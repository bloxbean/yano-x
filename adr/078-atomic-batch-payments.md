# ADR-078 — Atomic batch payments and ledger feature activation

- **Status:** Proposed (r4, 2026-12-25; r4 records the maintainer's answers to Q1–Q4). Design only; no implementation.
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
grant, so an existing grant gains no power. Each leg paid by a session passes today's grant checks for its asset:
amount per payment, cumulative amount, recipients and expiry. A grant has one usage counter per asset, shared by
single transfers and legs. The per-payment limit applies to each leg, so the cumulative limit is what bounds a whole
batch, and clients say so when the owner creates the grant.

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

**A signature cannot be withdrawn before the expiry.** Moving the funds away is not a cancellation: the batch executes
if the account is funded again in time, even by an earlier leg. Clients must say so before signing. A cancel intent is
later work (D8).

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
- A skipped batch changes no payment state, emits no payment receipt and does not use up its `IntentId`. It can be
  submitted again until it expires, in a new member message and, on a protected topic, with a fresh topic proof.

**A client resubmits the same signed bytes, never a newly signed batch.** The skipped one stays valid until its expiry,
so a replacement signed before then could execute as well and pay twice.

Only batches are ever skipped. With `block.max-messages = M`, a block performs at most `min(64 × M, M + 5,000)`
transfers: about twice today's bound at the default 5,000, but up to 64 times on a chain with a small `M`. Every payer
has a leg, so the budget also bounds the signatures that batches add. The rule lives in the ledger, so a later change to
it goes through D7.

*Rejected:*
- *(r1's decision)* a weight per message in `block.max-messages`. It is a block-validity rule in the framework, which
  D7 cannot switch: a later build that decodes more batch forms would judge old blocks differently. It would also touch
  selection, catch-up, protected topics and every wrapper of a state machine.
- A smaller leg cap alone: even 8 legs allow several times the transfers of a full block today.

### D7. Later ledger rules are turned on at a governed date

The switch ships now, before anything needs it, because every node must already understand it (§1.3). It belongs to the
payments ledger. Other state machines and the framework are not affected.

**Command.** `PaymentsGovernanceV1` gains action `[10, feature_id, not_before_ms]`, `FEATURE_ACTIVATE`. `feature_id` is
a positive u32 and `not_before_ms` a positive signed 64-bit integer, in Unix milliseconds. It is approved by the
membership threshold like every other action.

**Setting.** `feature-notice-ms` is the minimum notice: default **432,000,000 (5 days)**, from 1 to 7,776,000,000 (90
days). It is a consensus setting of the payments ledger, equal on every member and fixed at genesis like
`max-intent-ttl-ms`. Test chains can use a short one.

**State.** `ap/features` holds the list `[* [feature_id, not_before_ms, active_from]]`, sorted by id, at most 64
entries. `active_from` is a block height, 0 while the feature is pending. The list is absent until the first decision.

**From date to height.** At the start of each block, before any message, the ledger sets `active_from` to the block's
height + 1 for every pending feature whose `not_before_ms` is at or below the block's timestamp. A feature is active in
every block at or above its `active_from`. So:

- the first block at or after the date fixes the height, and the rules change with the next block;
- every member picks the same height, live and on replay, because it depends only on the block and the state;
- the time is reliable enough. A block's timestamp never precedes its parent's (`engine/AppChainEngine.java:2310`), and
  voters refuse one that leads their own clock by more than `block-time.max-forward-skew-ms`, 5 seconds by default
  (`:2318`). So a switch can come early only by that much. A slow proposer or a quiet chain can delay it, for all
  members together;
- everything else is decided by height: admission by the candidate height, and startup by the next height;
- a chain with no traffic makes no block, and switches once traffic resumes.

**Applying the command.** It never depends on whether this build knows the feature, so every build records the same
bytes. It is decided against the latest staged list, so two decisions in one block both take effect. The checks run in
this order, with the deciding block's timestamp, and the first that fails is the refusal:

1. `ALREADY_ACTIVE`: the id has an `active_from`. A feature is never turned off; a correction is a new feature.
2. `NOT_LATER`: the id is pending and `not_before_ms` is not above the recorded one. A pending feature can only be
   postponed.
3. `TOO_SOON`: the id is new and `not_before_ms` is below the timestamp + `feature-notice-ms`. A postponement needs no
   new notice, so members can still postpone on the last day.
4. `TOO_FAR`: `not_before_ms` is above the timestamp + 365 days. This catches a mistyped date, which could otherwise
   never be brought forward.
5. `TOO_MANY_FEATURES`: the id is new and the list is full.

The decision record has no subject, and `from` and `to` are 0; the command bytes it holds carry the id and the date.
The notice counts from the last approval needed, so members propose a date with some room.

**A build that does not know an active feature stops executing.** At the top of `apply`, before any message, it throws
and logs the feature and the height itself, because the engine logs only the error type. It must not throw per message:
those paths turn an error into a dropped message, which would diverge. Startup refuses the same way when the next block
needs an unknown feature. The block that sets `active_from` still runs under the old rules, so every build executes it.

Such a node proposes no block, votes for none and commits none, so it cannot diverge. It may still sign timeouts, which
is harmless and helps the others move past its turns as leader; each such turn costs one round timeout. After an upgrade
it catches up normally.

**Protection against mistakes.** These are safeguards, not guarantees:

- The governance route and the CLI refuse to submit an approval for a feature their build does not know, unless the
  operator confirms it. This check is outside the state machine and affects no other member.
- Membership or the threshold can change between the approval and the date. Status therefore lists the features the
  build knows and the recorded dates and heights, and the doctor warns when a recorded feature is unknown to its node.
  Operators check every member before the date, and postpone if too few are ready.
- Members on any build from this release on can approve a postponement, with that confirmation, because recording the
  command needs no knowledge of the feature. They must do so before the date.

**Genesis.** `TRANSFER_BATCH` is part of the base rules and needs no activation. The release that brings the first
feature also adds a genesis setting that lists features active from height 1. That setting enters the settings digest
only when it is not empty, so existing chains keep their digest.

*Rejected:*
- *(r3's decision)* a height with a notice of 100 blocks. Blocks are made only when there are messages, so 100 blocks
  can be two minutes or weeks. Operators need a predictable time to upgrade.
- Comparing the date with each block's timestamp wherever a rule is used: admission and startup do not know the next
  block's timestamp.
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
| Payer | refuse to sign; submit late, within the expiry | take one leg only; replay it; withdraw a signature before the expiry |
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
| B4 | A leg passes only if the same transfer would pass on the state left by the earlier legs, under the same owner or grant. | D2, D3 |
| B5 | A batch takes effect at most once, and never after `notAfterMs`. | D4 |
| B6 | An incomplete or altered batch writes nothing and does not use up its id. | D2 |
| B7 | A block executes at most 5,000 batch legs, and a batch skipped for this changes no payment state and stays usable. | D6 |
| B8 | Every build from this release on writes identical state for every `FEATURE_ACTIVATE` command and the same `active_from` for every feature. | D7 |
| B9 | A build that does not know an active feature votes for and commits no block at or above its `active_from`. | D7 |
| B10 | Below its `active_from`, a feature changes no state, outcome, receipt or block validity. | D7, D8 |

## 5. Compatibility

- New: message kind 3, action `TRANSFER_BATCH`, governance action 10, key `ap/features`, setting `feature-notice-ms`.
  The framework does not change.
- Changed in place: the envelope's body limit for `TRANSFER_BATCH`, the actions a grant may list, and the settings
  digest, which now covers `feature-notice-ms`.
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
fit every batch, so clients check the total first.

**Parallel execution (ADR-067).** `predictedKeys` covers every leg, and the batch's signatures join the block's
signature batch. Both are node-local. Batches touch more accounts, so they conflict and re-run more often.

## 6. Milestones

| ID | Content | Exit criteria |
|---|---|---|
| M1 | Codecs, multi-payer authorization, the shared leg rule, receipts, predicted keys | T1–T5 |
| M2 | The leg budget | T6 |
| M3 | `FEATURE_ACTIVATE`, the stop rule, status and doctor | T7, T8 |
| M4 | Routes, payments client, explorer, documentation | T9 |
| M5 | Cluster acceptance and measurement | T10, T11 |

M1–M3 ship in one release: neither the batch, the leg budget nor the switch can be added to a running chain safely.

## 7. Verification

- **T1** Codec vectors for the body, kind 3 and action 10, checked by a second encoder outside the Java code.
- **T2** Authorization: each signature missing, extra, repeated, swapped, over other bytes, or by a former owner; an
  owner entry for a session payer and the reverse; a grant that is unknown, revoked, expired, of another account, or
  without `TRANSFER_BATCH`; a wrong network, chain, genesis or expiry; a batch envelope in kinds 0, 1 and 2, and another
  action in kind
  3. Each writes nothing and leaves the id usable.
- **T3** Differential: a batch gives the balances and grant usage of its transfers run one by one, for random legs and
  mixed owner and session payers. Session limits are crossed by a single leg, by the sum of legs, and by a batch after
  single transfers in the same block.
- **T4** Refusal at every leg position, for every reason code, and `EXIT_MODE`: only the replay entry and the receipt
  remain.
- **T5** Serial and parallel execution give identical roots on blocks of conflicting batches and transfers.
- **T6** Leg budget: a block at the budget, one batch above it, and a smaller batch after a skipped one, in serial and
  parallel execution. Messages at the boundary whose envelope does not decode, or whose signatures are
  invalid. A skipped batch is resubmitted and succeeds, also on a protected topic with a fresh proof.
- **T7** Activation: every refusal, a postponement inside the notice period, two decisions in one block, and an unknown
  feature, with golden bytes for each decision record. Blocks just before, at and after the date, several blocks with
  one timestamp, and a decision in the block that fixes the height. Two builds, one knowing a test feature and one not,
  have equal roots through that block, live and on replay.
- **T8** At `active_from` the older build commits and votes for nothing, live and after a restart, and logs the feature.
  The other members go on. After its upgrade it catches up to equal roots. A membership change before the date is
  included.
- **T9** A two-browser swap with CIP-30 wallets, and a payout signed by a session key, including expiry, a refused leg,
  and a batch that was skipped and then accepted.
- **T10** A multi-node cluster: equal height, root, profile and genesis; proofs, restart and catch-up with batches.
  A composite chain refuses a batch with no payment state, marker or payment receipt; its ordinary binding receipt
  records the rejection.
- **T11** Block time for blocks full of 64-leg batches, with one and with 16 payers, against blocks of transfers.

## 8. Risks

- **Signing prompts.** CIP-30 wallets may show the payload as raw bytes, and hardware wallets may limit its size. M4
  tests real wallets at 64 legs. If one fails, clients use fewer legs; the consensus cap does not change.
- **Longer blocks.** D6 states the bound. T11 measures it before release; if a full block is too long for the round
  timeout, the budget is lowered.
- **Skipped batches.** On a chain at the leg budget, a client sees no receipt and must submit the same bytes again
  before the expiry.
- **Stolen session key.** It can now pay many recipients at once or agree to a bad swap. The grant's cumulative limit,
  recipients and expiry bound the loss, and the owner must opt in.
- **Urgent rule fixes.** They also wait for the notice period. Members can stop the chain meanwhile, and a chain that
  needs faster fixes chooses a shorter notice at genesis.
- **Activation without enough upgraded nodes.** The chain halts at `active_from` rather than diverging. Finality resumes
  once a threshold has upgraded. The doctor shows it in advance.

## 9. Maintainer decisions

| ID | Question | State |
|---|---|---|
| Q1 | Caps per batch? | Decided 2026-12-25: 64 legs. 16 payers is proposed, to confirm |
| Q2 | Leg budget per block? | Decided: 5,000, unless T11 shows it is too slow |
| Q3 | Notice before a feature? | Decided: a rule of the payments ledger only. Time instead of blocks, and the 5-day default, are proposed, to confirm |
| Q4 | Session keys in the first version? | Decided: yes |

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
- **r4** (2026-12-25, records the maintainer's answers after both reviews approved r3, 3c812d832): D1 and D2 raise the
  caps, carry the envelope once and let each payer sign with a wallet or a session key; D3 applies the grant's limits to
  each leg; D6 counts the legs of the one envelope; D7 replaces the height in the command by a date and the setting
  `feature-notice-ms`, fixes the height on the chain, and adds `TOO_FAR`.
