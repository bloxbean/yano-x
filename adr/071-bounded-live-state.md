# ADR-071 — Bounded live state: current state in the MPF, history proven from blocks

- **Status:** Proposed (2026-12-11, r1). Design only; no implementation.
- **Builds on:** ADR app-layer/037 (the per-block message-root entry, `finalized-block-messages-v1`, and the
  optional finalized-message index), ADR app-layer/025 (the MPF commitment), ADR-059 D14 r28 and §7 framework
  addition 15 (outcome records and per-block outcome roots), ADR-066 D3 (issuer single-use markers), ADR app-layer/008.1
  (sender-seq replay floor).
- **Amends:** ADR-059 addition 15 (where the outcome root lives and how long it lives, D2) and app-layer/037 §12.4
  (the finalized-message index is removed, not just non-default, D4).
- **Base:** PR #184, `feat/adr-070-compact-proposals-v2` at `2303d7c5a`, which sits on PR #182 and PR #173 and
  carries the asset gateway, the `asset-payments` ledger and the composite-payments framework. Every path and line
  below was read at that commit unless another commit is named. `origin/main` is at `00274933b`.
- **Numbering note:** Yano X uses 057–061 and 065–070 (067–070 are open PRs #140, #146, #171 and #178); core Yano
  uses 062–064. 071 is unused in `adr/` on every remote branch, in every pull request (open or closed), in every
  remote branch name, and in the core Yano `adr/` directory (checked 2026-12-11).
- **Preview rule:** Yano X has no production deployment. Every format here changes **in place** at version 1: no
  new version numbers, no compatibility shims, no dual paths (AGENTS.md: "Remove obsolete adapters ... do not
  preserve accidental compatibility"). New chains only; existing development chains are regenerated (§7).
- **Risk:** high. It changes a block-validity rule (D5), the value of a consensus-written key (D1), what stock
  machines commit to state, proof bundles and on-chain verifiers.

**Notation.** D1–D13 are decisions, I1–I13 invariants, T1–T20 tests, M0–M6 milestones, Q1–Q12 open questions.
`api/` is `framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/`, `core/` is
`framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/`, `ap/` (as a path) is
`ledgers/asset-payments/`. "Entry" means the per-block entry at `blockKey(H)` (D1). "Event-bounded" means a key
count that grows with the number of messages ever processed; "entity-bounded" means it grows with the number of live
accounts, assets, documents or other entities.

## 1. Context

### 1.1 The target and what run 7 shows

The target workload is 250 million payments a month: about 96 per second on average, 3 billion a year. IoT
telemetry and digital product passports have the same shape: many small events against a much smaller set of
entities.

The maintainer reports these figures from run 7 (WAN cluster, payments). They are **not** in
`yano-x-drill-evidence/m4a/wan-cluster/run7/` at the time of writing (that directory holds `overload-evidence/`,
`stall-evidence/` and `stall2-evidence/` only), so they are recorded as reported; T1 reproduces them.

| Item | Reported value |
|---|---|
| Disk per payment per node | about 6.2 KB, with proof pruning off and every trie version and block body kept |
| JFR during large blocks | state-root computation 27% of engine time (Blake2b 19%); state reads 10% |
| Per-message execution cost | 0.22 → 0.28 ms over 1.4 M payments at steady load; 0.7–0.9 ms in blocks of 3,000–4,000 messages |

Two separate costs are visible. Disk per payment is dominated by retained trie versions (every update rewrites the
nodes on its path, and none are pruned). CPU per message rises because the live trie grows: deeper paths mean more
hashing per update and more node reads per lookup (§9). Proof pruning addresses the first. Only a bounded live state
addresses the second.

### 1.2 What already exists

**The per-block entry.** `api/transition/FinalizedBlockMessageRootIndex.java` writes one key per block:

- key `blockKey(H) = sha256("~yano/finalized-block-messages/v1/" ‖ "block/" ‖ u64be(H))` (`:107-112`, namespace
  `:28`);
- value `cbor[1, H, messagesRoot, messageCount]` (`BlockRecord.canonicalBytes`, `:78-85`);
- plus a config key `sha256(namespace ‖ "config")` written at height 1 (`:32`).

`FinalizedBlockMessageRootIndexedStateMachine` wraps the application machine and writes the entry after the
machine's `apply` (`apply`, `:148-160`; `index`, `:175`). It is enabled by default (`ENABLED_SETTING` default
`"true"`, `:53`). The runtime
wraps every machine with it (`core/AppLedgerRuntime.java:731-735` and again at `:749-753`;
`maybeFinalizedBlockMessageRootIndexed`, `:1194`).

**The message tree.** `api/codec/AppBlockCodec.messagesRoot` (`:90-111`) is a binary blake2b-256 Merkle tree over
the ordered message ids; an odd level duplicates its last node; an empty block gives 32 zero bytes. The header
commits it, and `blockHash` hashes the canonical header (`:44`).

**The on-chain verifier.** `sdk/proof-onchain/.../BlockMessageRootAnchorValidator.java` authenticates the anchored
state root (`MpfAnchorLib.acceptedAnchor`) and calls `BlockMessageRootOnChainVerifier.verifyAtRoot`
(`BlockMessageRootOnChainVerifier.java:27-63`): it checks the MPF inclusion of the block record under that root,
decodes the value, binds `expectedHeight` and `messageCount` to it, and folds the message id through the sibling
path with the duplicate-last rule. The redeemer supplies `expectedBlockKey`, which is compared with the proof's key
(`:29-31`).

**The SDK verifier.** `sdk/client/.../MessageProofVerifier.java` derives the block key from the inclusion proof's
height (`:35`), and treats the per-message record (`stateRecordProof`, `:48`) as optional: acceptance needs only the
inclusion proof, the bound block record or a certificate (`:58-83` on `main`).

**The finalized-message index (FMI).** `api/transition/FinalizedMessageIndex.java`: one MPF key per message,
`sha256("~yano/finalized-message/v1/" ‖ messageId)` (`:26`, `:126`), value `[1, height, index, topic, sender]`,
plus a tip key. Writers:

- `core/OrderedLogStateMachine.java:44`, `:75` (all messages, intrinsic);
- `api/transition/OrderedLogKernel.java:35-36` (the composite ordered-log component);
- `state-machines/zk/.../ZkGateStateMachine.java:78-81` (each verified message);
- the optional wrapper `FinalizedMessageIndexedStateMachine` (off by default, `:52`), wired at
  `core/AppLedgerRuntime.java:733` and `:1179`.

**Per-block outcome roots (on this base).** ADR-059 addition 15 is implemented here:

- a machine emits `TransitionPlan.Outcome(lookupKey, body)` (`api/transition/TransitionPlan.java:100`);
- `core/OutcomeKernel.finish` (`:87-105`) builds the list root over `OutcomeRecordV1` hashes
  (`[height, ordinal, source, lookupKey, body]`, `api/outcomes/OutcomeRecordV1.java:52`) and writes
  `~ox/root/<u64be H>` → `OutcomeRootV1 [root, count, blockTimeMs]` (`:98`; `api/outcomes/OutcomeKeys.java:47`,
  `:61-66`), only for a block with outcomes;
- the tree is `api/effects/ListCommitment` with domain `"yano:ox:list-root:v1"` (`OutcomeKeys.java:50`): an odd
  node passes through (no duplication) and the root is bound to the count, `blake2b-256(domain ‖ u32 count ‖ raw)`
  (`ListCommitment.java:18-21`, `:253-256`);
- record bodies live in the node-local column family `app_outcomes` (`core/AppLedgerStore.java:102`);
- with a finite `receipts.retention`, `~ox/queue/<seq>` and `~ox/queue-meta` drive deletion of old roots, at most
  64 per block (`OutcomeKernel.java:157-189`, `OutcomeKeys.MAX_PRUNED_PER_BLOCK`, `:42`);
- verifiers: `framework/proof-verifier/.../OutcomeProofVerifier.java`, `examples/payments-client/src/lib/outcomes.ts`;
  REST route `outcomes/{source}/{lookupKeyHex}/proof` (`framework/rest/.../AppChainResource.java:321`).

So the framework already has "prove a per-event fact without a per-event key". Payments uses it for receipts
(ADR-059 D14 r28, `adr/059-...md:2292`). No on-chain verifier reads `~ox` today.

**Replay protection today.** Three mechanisms exist, at three layers:

1. **Envelope ids, node-local.** The block-validity check rejects a block containing a message id that is already
   finalized: `ledger.messageHeight(id).isPresent()` (`core/AppChainEngine.java:4494-4497`), backed by the
   node-local column family `app_msgs` (id → height, `core/AppLedgerStore.java:74`, `:1063`). It grows with every
   message and is never pruned.
2. **Envelope expiry, wall clock.** A fresh proposal is rejected if a message `isExpired(now)` with
   `now = System.currentTimeMillis()/1000` (`AppChainEngine.java:2210-2214`); in yaci-core
   `0.5.0-pre16-f57fc88-SNAPSHOT` `isExpired(now)` is `expiresAt > 0 && now > expiresAt` (bytecode checked), so
   `expiresAt = 0` never expires. A re-proposal and catch-up do not apply it. Ingress caps `expiresAt` at
   `now + max-ttl-seconds` (`core/AppLedgerManager.java:203-206`; default 3,600 s, `AppChainConfig.java:78`).
   Framework-durable inputs use `expiresAt = Long.MAX_VALUE` (`core/AppLedgerRuntime.java:2101`,
   `framework/cardano/.../AppChainSubsystem.java:359`, `:515`).
3. **Sender sequence numbers.** The envelope sender is a **member key**, not an end user. The replay floor is the
   highest finalized `senderSeq` per sender (and per observation topic domain), stored node-locally in `app_meta`
   (`AppLedgerStore.java:1011-1060`). Admission drops `seq <= floor` (`core/AppLedgerRuntime.java:1884-1890`); with
   `message.enforce-sender-seq` (default `false`, `AppChainPropertyKeys.java:101`), a block whose per-sender seqs
   are not strictly increasing above the floor is invalid (`AppChainEngine.verifySenderSeqs`, `:4852`). It is a
   high-water mark, not a gap-free counter.

Application-level replay (a user-signed intent re-wrapped in a new envelope, hence a new message id) is each
machine's job. Payments does it with TTL markers (below); AuthenticatedMap with per-message receipts and consumption
keys; role workflows with per-message command results.

### 1.3 Survey: per-event MPF writes at `2303d7c5a`

In scope (first-release machines):

| Machine | Event-bounded MPF keys | Role | Bounded today? |
|---|---|---|---|
| OrderedLog (`core/OrderedLogStateMachine.java`, `api/transition/OrderedLogKernel.java`) | FMI record per message | finality record | no |
| AuthenticatedMap (`state-machines/stdlib/.../AuthenticatedMapStateMachine.java:253`, `:294`) | `receiptKey(msgId)` for every message, including rejected (`stdlib-contracts/.../AuthenticatedMapContract.java:241`) | receipt **and** replay guard (`:254`) | no |
| AuthenticatedMap with role authorization (`AuthenticatedMapDirectAuthorizer.java:83-133`) | `directConsumptionKey(actor, authId)` (`AuthenticatedMapContract.java:247`); `approvalConsumptionKey(proposalId)` (`:263`) | single use of a signed authorization / approval | no; direct authorizations carry `deadlineHeight` (`capabilities/role-workflow/.../RoleAuthorizationCapability.java:52-54`) |
| Role workflow and domain actor registry (`capabilities/role-workflow/.../DomainActorRegistryComponent.java:177-187`, `GovernedRoleApprovalWorkflow.java:100-101`) | `r/c/<msgId>` command result (`role-workflow-contracts/.../RoleWorkflowKeys.java:79-83`) | result **and** replay guard | no |
| Role workflow | `…/r/<rev>` revision keys (`RoleWorkflowKeys.java:13-43`) | governed record history | grows with governance changes (low rate) |
| Composite event bindings (`composition/runtime/.../bindings/EventBindingWorkflow.java:400`, `:629`) | binding receipt at `workflowStateKey("event-bindings", sourceMsgId)` (`CompositeStateMachine.java:781`) | receipt **and** idempotency guard | no |
| `asset-payments` (`ap/ledger/.../AssetPaymentsKernel.java`, `AssetPaymentsStateMachine.java`) | see below | | partly |

`asset-payments` (key builders in `ap/contracts/.../AssetPaymentsContract.java`, prefix `ap/` at `:157`; gateway
library keys in `capabilities/asset-gateway-contracts/.../PayoutConfirmation.java:69-80` and
`DepositAdmission.java:41`):

| Key | Written per | Deleted? | Role |
|---|---|---|---|
| `used/<IntentId>` (`:182`), `used-queue/<u64>` (`:186`), `used-queue-meta` (`:190`) | intent (accepted or refused) | yes, FIFO after `notAfterMs` + skew, budget `max(64, 2 × messages)` (`:134`; `AssetPaymentsStateMachine.java:528-530`, `:705`) | replay guard |
| `issuer-used/…` (`:325`), `issuer-used-queue/…` (`:329`), `-meta` (`:333`) | issuer command | yes, same rule (`AssetPaymentsStateMachine.java:733`) | replay guard |
| `issuer-receipt/<vault><cmd>` (`:337`), `issuer-receipt-index/…` (`:378`), `-seq` (`:374`) | issuer command | never (`AssetPaymentsStateMachine.java:788`, `:827`) | receipt; also checked as a replay guard (`:460`, `:778`) |
| `intent-claim/<IntentId>` (`:212`) | withdrawal intent | never (`AssetPaymentsKernel.java:687`) | receipt → claim link |
| `claim/`, `claim-status/`, `payout/`, `escape/` (`PayoutConfirmation.java:77-80`) | withdrawal / payout / escape | never | `claim/` **proved on-chain** |
| `deposit/<DepositId>` (`DepositAdmission.java:41`) | deposit | never | exactly-once credit; **proved on-chain** |
| `claim-index/<u64>` (`:220`), `claim-seq` (`:216`) | withdrawal | never (`AssetPaymentsStateMachine.java:1483`) | dense index for settlement queries |
| `gov-history/<u64>` (`:248`) | governance decision | never (`PaymentsGovernance.java:187`) | history |
| `forced-transfer/<u64>` (`:386`) | forced transfer | never | history |
| `frozen-index/…`, `kyc-verifier-index/…` (`:349-370`) | freeze / verifier listing | never | dense index |
| `receipt/<IntentId>` (`:203`) | — | not written on this base | retired by ADR-059 r28 |

An accepted transfer therefore writes its entity keys (exit leaves `x/…`, counters) plus three replay keys
(`used/`, `used-queue/`, `used-queue-meta`), and a later block deletes two. The receipt costs no MPF key. The keys
the gateway validators prove (`claim/`, `deposit/`, `x/`, `domain-status`, `forced/`;
`capabilities/asset-gateway-onchain/.../AssetVaultValidator.java`, `ExitModeThreadValidator.java`,
`ForcedInboxValidator.java`) are entities or low-rate lifecycle records, not per-payment keys.

Entity-bounded, no change needed: KvRegistry (`KvRegistryContract.put/delete`), Balances (`BalancesContract.accountKey`,
`:40`), DocTrail (`DocTrailContract.entityKey`, `:40`; the head is `[count, headHash]`, a hash chain, `:47-52`),
Approvals (`ApprovalsContract.itemKey`, `ae/s/`, `ae/p/`, `:58-60`; one item per proposal). All are affected by D1–D5
only through the framework.

Checked briefly:

- **Evidence registry** (`products/evidence/registry/.../EvidenceRegistryStateMachine.java:243-255`): a head per
  evidence id and a record per business version. Versions are low-rate document revisions the product certifies;
  kept as entities (Q7). It is affected through the role workflow (`r/c/`) and D1–D5.
- **Cardano history** (`products/cardano-history/runtime/.../CardanoHistoryStateMachines.java`): a composite of the
  epoch machines, which grow per L1 epoch by design. Affected only through D1–D5.

**Out of scope — experimental, not refactored by this ADR.** The EUTXO and EUTXO-ZK ledgers (`ledgers/eutxo`,
`ledgers/eutxo-zk`) and ZkGate (`state-machines/zk`). Their per-event growth remains (EUTXO `a/`, `summary/*`,
`t/`, `validity/transition/*`; ZkGate's FMI records). ZkGate keeps `FinalizedMessageIndex` as its private record
(D4). ZkMembership nullifiers are permanent entities and stay.

## 2. Goals and non-goals

**Goals.**

1. Live MPF size is `O(entities + replay window + blocks)`, independent of the total number of events (I7), for every
   in-scope machine.
2. Every per-event fact that is provable today stays provable, off-chain and on Cardano, from the per-block entry
   plus a Merkle path (§5).
3. One MPF, Cardano-verifiable, as today. No MMR, no second tree.
4. Replay protection that is deterministic, consensus-safe and bounded (D5, D6).
5. Clear storage tiers: what every node keeps, what a pruned node may drop, what an archive keeps (D9).

**Non-goals.**

- MPF engine performance (caching, batched hashing, parallel flush). Related follow-up (D13).
- The experimental machines listed in §1.3.
- Changing the message tree rule or the block header (Q3).
- Historical **absence** proofs for messages ("X was never finalized") (Q4).

## 3. Threat model and trust assumptions

- **Members** are permissioned and known by Ed25519 key; up to `f` may be Byzantine (ADR-036 threshold). A faulty
  member may try to include a replayed envelope, an expired envelope, or a re-wrapped user intent.
- **Clients and end users** are untrusted. They sign intents or authorizations inside message bodies and may replay
  them in new envelopes.
- **Verifiers** (off-chain clients and Cardano validators) trust only an anchored or certified state root and the
  chain identity `(commitment-profile, format-fingerprint, genesis-id)`.
- **Trust roots are unchanged.** blake2b-256 over canonical CBOR for message ids, block hashes, list roots and MPF
  nodes; SHA-256 for the reserved entry key; Ed25519 for envelopes and certificates.
- **Determinism is the safety property.** Every expiry and pruning decision depends only on the block header
  (height, timestamp) and committed state, never on a wall clock (I6). Block timestamps never decrease
  (`AppChainEngine.java:2179`) and lead a voter's clock by at most the profile skew (`maxForwardSkewMs`, `:97`).
- **Funds and exits.** Keys that a Cardano exit or withdrawal validator proves stay in state until the L1 event that
  retires them is final (I9). This ADR deletes none of them.
- **Nothing here is secret.** Outcome bodies and message ids are already served to anyone who may query the chain.

## 4. Decisions

### D1. The per-block entry is the message-finality proof for every chain

- The entry at `blockKey(H)` is written for **every** block of **every** chain. The settings
  `machines.finalized-block-message-root.enabled`, `.max-messages-per-block` and `.retention-profile` are removed
  (they exist only to switch it off or bound it below the framework limit). The config key `CONFIG_KEY` is removed;
  the capability manifest still declares the subject.
- The key derivation is unchanged: `sha256("~yano/finalized-block-messages/v1/" ‖ "block/" ‖ u64be(H))`.
- The value changes **in place**, still with schema version 1:

  ```
  entry(H) = cbor[1, messagesRoot, messageCount, outcomesRoot, outcomeCount, parentBlockHash, parentStateRoot]
  ```

  `messagesRoot` and `messageCount` as today; `outcomesRoot`/`outcomeCount` per D2; `parentBlockHash` and
  `parentStateRoot` per D3. The height leaves the value: the key already binds it, and every verifier derives the key
  from the height (I11). (Q2 records the alternative of keeping it.)
- Every verifier derives the key from the height. The off-chain `MessageProofVerifier` already does (`:35`). The
  on-chain `BlockMessageRootOnChainVerifier` stops taking a key from the redeemer and computes
  `sha2_256(prefix ‖ integerToByteString(BE, 8, H))`, with the constant prefix as a script constant. Both builtins
  are in the pinned julc stdlib `0.1.0-pre20` (`Builtins.sha2_256(byte[])`,
  `Builtins.integerToByteString(boolean, long, long)`, checked in the jar).
- The entry is never modified or deleted (I1). It is the only per-block MPF key a chain needs for history (D9).

Rejected: keeping the entry optional (a chain without it can prove old messages only through a header chain or a
certificate, which app-layer/037 §12.5 already found impractical on-chain); one entry per N blocks (fewer keys, but a
proof would need a second Merkle level and the entry could no longer carry per-block outcome and parent fields).

### D2. The per-block entry carries the outcome root: the framework's per-block application facts

- `outcomesRoot` is ADR-059 addition 15's list root over the block's `OutcomeRecordV1` hashes, unchanged
  (`ListCommitment`, domain `"yano:ox:list-root:v1"`, pass-through odd nodes, count-bound). An empty block or a block
  with no outcomes has `outcomeCount = 0` and `outcomesRoot` = 32 zero bytes (the `ListCommitment` empty value).
- `~ox/root/<H>`, `~ox/queue/<seq>` and `~ox/queue-meta` are removed. The root is part of the permanent entry, so
  there is nothing to expire in state. `receipts.retention` stops being a genesis constant; record-body retention
  becomes a node-local tier policy (D9). The `~ox/` reserved prefix stays reserved.
- This is the one framework mechanism for "event X happened with outcome Y" (Q-C, §5). A machine emits
  `TransitionPlan.Outcome(lookupKey, body)`; it writes no per-event key. Composite components emit with their own
  `source` id, as today.
- The proof of an outcome is: the record, its `ListCommitment` path to `entry(H).outcomesRoot`, and an MPF proof of
  `entry(H)` under a trusted root. A new on-chain library, `BlockOutcomeOnChainVerifier`, verifies it (D11).

Rejected: a separate per-block key for outcomes (a second MPF proof for every outcome claim, and a second key per
block); outcomes in the block header (a header format change and a vote-path change for a fact that only execution
produces).

### D3. The entry links each block to its parent: a historical-state accumulator

- `parentBlockHash` = header(H).`prevHash` = `blockHash(H−1)`. `parentStateRoot` = header(H−1).`stateRoot`, the
  root the block's execution starts from. For H = 1 they are the genesis values the header already uses.
- With them, `entry(H+1)` proven under any later trusted root authenticates `stateRoot(H)` and `blockHash(H)`. A
  verifier can then prove any key's value **at height H** with a second MPF proof under `stateRoot(H)` (Q-A, §5),
  on-chain included, without a header chain and without a certificate for H.
- Both fields are computed by every member during execution; they are as trustworthy as the root that proves the
  entry.

Rejected: proving historical state through the header chain (`O(A − H)` headers to the anchored height A; off-chain
only); through a certificate for H (needs the membership at H, which rotation changes; not practical on-chain); a
block-hash MMR or a second accumulator tree (excluded by the maintainer).

### D4. The finalized-message index is removed

- `FinalizedMessageIndexedStateMachine` and its three settings (`machines.finalized-message-index.*`) are deleted,
  with its wiring in `core/AppLedgerRuntime.java` (`:642` identity, `:733`, `:751`, `:1179-1192`).
- `OrderedLogStateMachine` and `OrderedLogKernel` write no per-message key. The ordered log's state is its tip; each
  message's finality is the entry plus the message path, and its content is the block. The `ordered-log` event the
  kernel emits is unchanged.
- `MessageProofPackageV1` drops `stateRecordProof`; `MessageProofVerifier` drops the `directRecorded` result;
  `ProofSubjects.finalizedMessage` (`sdk/client/.../ProofSubjects.java:29-47`) and
  `FinalizedMessageProofSubjectProvider` leave the framework API. `AppLedgerRuntime`'s message-proof path
  (`:3086`) stops building a direct proof.
- **ZkGate is experimental and not refactored.** `FinalizedMessageIndex` moves into `state-machines/zk` as ZkGate's
  private record, with its proof subject. ZkGate's per-message growth remains. When ZkGate is refactored, its
  "verified" meaning becomes an outcome record (`source = zk-gate`, `lookupKey = messageId`) under D2; this ADR does
  not do that.

### D5. Envelope expiry is a block-validity rule; the envelope-id set is bounded

- **Rule E1.** For every message in block H on a non-durable topic: `expiresAt > 0` and
  `expiresAt × 1000 ≥ H.timestamp` and `expiresAt × 1000 ≤ H.timestamp + max-ttl-seconds × 1000`. A block that
  breaks it is invalid. The rule reads only the header timestamp, so it is identical for a fresh proposal, a
  re-proposed prepared value (ADR-068 keeps the original timestamp), catch-up and replay.
- **Durable topics** are the framework inputs that use `expiresAt = Long.MAX_VALUE` today: L1 observations
  (`~l1/*`, identity derived from the observation bytes) and the generic observation result and tick inputs, which
  have their own sender-seq domains (`AppLedgerStore.senderSeqDomain`). They keep their current replay domains. M3's
  entry gate lists the exact set from the code.
- **Rule E2.** The duplicate-id check (`AppChainEngine.java:4494`) looks up non-durable ids only among blocks whose
  timestamp is at least `H.timestamp − max-ttl-seconds × 1000 − maxForwardSkewMs`. A non-durable id older than that
  cannot appear again, because E1 rejects it as expired. The node-local `app_msgs` index keeps non-durable ids for
  that window, plus durable ids forever (low rate). The id → height lookup for proofs moves to the tier stores (D9).
- The wall-clock `isExpired(now)` check at proposal time stays as a vote filter; it is no longer the safety rule.
- `max-ttl-seconds` becomes part of the consensus profile (it bounds E1), as `enforce-sender-seq` is today.

### D6. A framework replay window for application replay ids

Machines whose replay guard is a per-message or per-intent record use one framework primitive instead of their own
markers and queues.

- **Window.** Declared by a machine or composite component at genesis: a `windowId` (namespaced by component), an
  expiry domain (`TIME_MS` against `block.timestamp`, or `HEIGHT` against `block.height`), and a bound `maxSpan`
  (ms or blocks).
- **Keys** under the reserved prefix `~rw/`:
  - marker `~rw/<windowId>/m/<id32>` → `cbor[expiry]`;
  - bucket `~rw/<windowId>/b/<u64be insertHeight>` → `cbor[maxExpiry, [id32 …]]`, one per block that inserted at
    least one id;
  - meta `~rw/<windowId>/meta` → `cbor[headHeight, headOffset, tailHeight]`.
- **Insert(id, expiry)** in a transition: the caller has already refused `expiry < now` (TIME: `now =
  block.timestamp`; HEIGHT: `now = H`) and `expiry > now + maxSpan`. Present marker → the machine refuses the replay.
  Otherwise the marker is written and the id is appended to this block's bucket.
- **Sweep** at the start of each block, before any machine reads the window: walk buckets from the head while
  `bucket.maxExpiry + margin < now` (TIME: `margin = maxForwardSkewMs`; HEIGHT: `margin = 0`), deleting markers,
  with a per-block budget of `max(64, 2 × messages in the block)` deletions (ADR-059 r28's rule) and a resumable
  offset inside a bucket.
- **Cost.** Per id: one put, one delete. Per block and window: one bucket write and one meta write. Today's payments
  markers cost three puts and two deletes per intent (§1.3).
- **Safety.** A marker is deleted only after every later block refuses its id as expired, because the caller's
  expiry check runs on the same header fields and timestamps never decrease (I5).

Rejected: per-machine queues (today's payments code; three keys per id); a single-key Bloom filter (not exact; false
positives refuse honest intents).

### D7. Sender sequence numbers are not the application replay pattern

`enforce-sender-seq` stays as it is. It is not adopted as the bounded replay pattern because:

- the envelope sender is a member node, so it does not identify the end user who signed an intent;
- its floor is a high-water mark, so out-of-order finality of one node's messages drops the earlier ones
  (`AppChainEngine.java:960-975` on `main`), which concurrent clients would see as lost intents;
- its floor lives in node-local `app_meta`, not in the MPF, so a machine cannot prove it.

A machine whose users act strictly sequentially may still keep a **per-account nonce** as part of the account entity
(entity-bounded: one key per account). That is allowed and needs no framework support. The default for intents
signed by end users is D6 with `TIME_MS` expiry.

### D8. Events leave state; indexes leave consensus

- Per-event receipts, results and histories become outcome records (D2): bodies in the node-local outcome store,
  roots in the entry.
- Dense sequence indexes (`…-index/<u64>`, `…-seq`) that exist only for listing and paging become **derived
  off-chain indexes**, built from blocks and outcome records, never read by `apply` or by a validity rule (I8).
- A derived index answers "where is X" (height, ordinal); the proof is always the entry plus a Merkle path. A
  derived index is never a source of truth, and never sits below L1 `chainstate` (AGENTS.md).
- Low-rate governed records (role revisions, approval items, approval consumptions, evidence versions) stay in state
  as entities. They are not on the high-volume path.

### D9. Storage tiers

**Always kept by every node (the floor).** These keep every proof that was ever issued verifiable and let any node
issue new proofs for recent history:

- the live MPF at the tip, including every per-block entry (`O(blocks)` small keys);
- every block header and finality certificate (the header chain and catch-up need them);
- the outcome store and message-id lists for the node's retention window.

**Tiers** (a node-local profile, `yano.app-chain.storage.tier`, default `full`; it never enters consensus identity,
like `state.proof-pruning.*`, `core/StateProofPruningSettings.java:23-27`):

| Tier | Trie versions | Block bodies | Message ids per block | Outcome bodies |
|---|---|---|---|---|
| `archive` | all | all | all | all |
| `full` (default) | window (`state.proof-pruning.retain-heights`, default 10,000) | window (`retention.keep-blocks`) | all | window |
| `pruned` | window | window | window | window |

- `full` keeps message ids forever because Q-B (did X happen) is the most common history query and ids are small
  compared with bodies (estimate: about 32 bytes per id plus framing; about 100 GB a year at 3 B messages).
- An archive is what makes "nothing is lost" hold for bodies (I10). Every chain should run at least one; whether
  that is a requirement or operator policy is Q8.
- A pruned node rebuilds older state by replaying from a snapshot (`AppLedgerStore.createSnapshot`) with bodies
  from an archive. Replay is deterministic, so it reproduces the same roots and outcome records.
- Body pruning (`AppLedgerStore.pruneBodiesBelow`, `:955`) already keeps ids, header fields and certificates; it is
  reused unchanged.

### D10. Per-machine changes

§6 is the table. The pattern for every in-scope machine: entity keys stay; replay ids move to D6; receipts, results
and histories move to D2; dense indexes move to D8 off-chain indexes.

### D11. SDK and on-chain changes, aligned per milestone

- `BlockMessageRootOnChainVerifier`: derives the key from the height (D1), decodes the new value, and folds the
  message path as today. `BlockMessageRootAnchorValidator` keeps its parameters; the claim loses `expectedBlockKey`.
- New `BlockOutcomeOnChainVerifier` (same module): MPF inclusion of `entry(H)` + `ListCommitment` path verification
  (pass-through steps, domain and count binding) to `outcomesRoot`, then the record's `source` and `lookupKey`
  compared with script parameters or the redeemer as the calling validator requires.
- New `HistoricalStateOnChainVerifier`: MPF inclusion of `entry(H+1)` under the anchored root, then MPF inclusion
  (or absence) of a key under `entry(H+1).parentStateRoot`.
- Off-chain: `MessageProofVerifier`, `MessageProofPackageV1`, `PortableProofBundle`, `ProofSubjects`,
  `OutcomeProofVerifier`, `AuthenticatedMapProofBundle`, the console verifiers
  (`framework/rest/console/src/lib/appchain/verification.ts`, `capabilities.ts`) and the payments client
  (`examples/payments-client/src/lib/outcomes.ts`) change with the same milestone as the format they verify.
- The asset-gateway validators do **not** change: every key they prove stays in state (§1.3, I9).

### D12. Migration: in place, new chains only

No version bump, no shim, no dual reader. Existing development chains, goldens, Studio fixtures, compiled validator
hashes and recorded vectors are regenerated in the milestone that changes them. The retained local deployment
(`devnet-cluster-x`) is not touched by this ADR; regenerating it needs the user's explicit authorization (AGENTS.md).

### D13. MPF performance is a related follow-up

Bounding the live state caps depth and working set; it does not make each update cheaper. Node caching, batched
hashing of shared upper nodes, and parallel flush (ADR-067 M1b, PR #143) are separate work. M0 measures them on the
same large-state fixture so the two can be compared.

## 5. History queries after this change

**Invariant first (I10).** Blocks remain the authoritative record. Every fact that leaves the live MPF is either in
a block (messages), reproducible by deterministic replay of blocks (state at H, outcome records), or committed by a
permanent per-block entry (roots). Nothing is lost; it is moved to blocks, archives and derived indexes.

### Q-A. "What was account A's balance at block H?"

**Proof chain.**

1. A trusted root at height A ≥ H+1: an L1 anchor (the datum carries `height`, `blockHash`, `stateRoot`;
   `framework/cardano/.../AnchorDatumCodec.java:14-47`) or a certified header.
2. MPF proof of `entry(H+1)` under that root (key derived from H+1) → `parentStateRoot = stateRoot(H)`.
3. MPF proof of A's key under `stateRoot(H)`.

If H = A, step 2 is skipped: the anchor holds `stateRoot(A)`. Without D3, step 2 would be the header chain from H
to A (off-chain only) or a certificate for H checked against the membership at H.

**Who can answer.** Step 3 needs trie version H: an `archive` node always; a `full` or `pruned` node only inside its
`retain-heights` window; outside it, any node after replaying from a snapshot at or below H. Step 2 needs only the
tip trie (entries are permanent), so every node can serve it.

**On Cardano.** `HistoricalStateOnChainVerifier` (D11): the anchor reference input as `MpfAnchorLib` does today,
two MPF inclusion proofs, one CBOR decode. T14 measures the budget.

### Q-B. "Did message X happen, and at which block and position?"

**Proof chain.** The message id; height H and position i (from the node's id index); the sibling path to
`messagesRoot` (duplicate-last rule, `AppBlockCodec.java:90-111`); MPF proof of `entry(H)` under a trusted root;
`messageCount` from the entry bounds i and the path length.

**Who can answer.** Any node that holds block H's message ids: `full` and `archive` always, `pruned` inside its
window. A proof already issued stays valid forever against the anchor it names, because the entry is permanent.

**On Cardano.** `BlockMessageRootAnchorValidator` as today, with the key derived from the height (D1, D11).

### Q-C. "What was the outcome of payment or event X?"

**Proof chain.** The `OutcomeRecordV1` (height, ordinal, source, lookupKey, body); its `ListCommitment` path to
`entry(H).outcomesRoot` (count from the entry); MPF proof of `entry(H)` under a trusted root. The verifier checks
`source` and `lookupKey` (for payments: `IntentId`), as ADR-059 r28's outcome-proof contract already requires.

**Already provided for payments?** Yes, except where the root lives: payments emits each `ReceiptV1` as an outcome
(`AssetPaymentsKernel.java:316-320`) and the client verifies it against `~ox/root/<H>` today. D2 moves the root into
the entry; the record, path and lookup are unchanged.

**Who can answer.** Nodes holding the outcome body for H: `archive`, and `full`/`pruned` inside their window. An
archive or a replaying node can regenerate any record by re-executing block H on state H−1.

**On Cardano.** `BlockOutcomeOnChainVerifier` (D11). No validator needs it in the first release; it exists so a
contract can act on an application fact.

### Node tiers and queries

| Query | `archive` | `full` | `pruned` |
|---|---|---|---|
| Current state (any key) | yes | yes | yes |
| Q-A state at H | any H | H in window, else replay | H in window, else replay |
| Q-B message X | any | any | H in window |
| Q-C outcome of X | any | H in window | H in window |
| Re-verify a saved proof | yes (no node needed) | yes | yes |

## 6. Per-machine changes

| Machine | Per-event keys that go | Bounded replacement | Affected tools, SDK, on-chain |
|---|---|---|---|
| OrderedLog (standalone and kernel) | FMI record and tip writes | entry + message path (Q-B); tip only | `MessageProofVerifier`, `MessageProofPackageV1`, `ProofSubjects`, console `verification.ts`, showcase catalog and `showcase.sh`, devtools `ObservationQualificationConfig` / `ObservationQualificationMembership`, Studio fixtures |
| AuthenticatedMap | `receiptKey(msgId)` | receipt as outcome record (`source = authenticated-map`, `lookupKey = msgId`); replay guard is D5 (the envelope id cannot finalize twice) | `AuthenticatedMapProofBundle` (receipt fact → outcome proof), `AuthenticatedMapDomainApi` receipt query, console panels, Studio fixtures |
| AuthenticatedMap with direct authorizations | `directConsumptionKey(actor, authId)` | D6 window, `HEIGHT` domain, expiry = `deadlineHeight`; the `DirectConsumptionV1` fact becomes an outcome record | `AuthenticatedMapProofBundle` direct-consumption fact, `AuthenticatedMapAuthorizationCli` |
| AuthenticatedMap approvals | none (`approvalConsumptionKey` stays: one per approval proposal, governance rate) | — | — |
| Role workflow, domain actor registry | `r/c/<msgId>` | result as outcome record; replay guard is D5 | `RoleApprovalsDomainApi`, `RoleProofSubjectProviders`, evidence role presets |
| Role workflow revisions | none (`…/r/<rev>` stay: governance rate) | — | — |
| Composite event bindings | binding receipt at `workflowStateKey("event-bindings", sourceMsgId)` | `BindingReceiptV1` as outcome record (`source = composite.event-bindings`); idempotency is D5 | `CompositeStateMachine` binding-receipt queries (`:753-782`), Studio binding fixtures, `CompositeOutcomePins` |
| `asset-payments` intents | `used/`, `used-queue/`, `used-queue-meta` | D6 window, `TIME_MS`, expiry = `notAfterMs`, `maxSpan = max-intent-ttl-ms` | `AssetPaymentsDomainApi` replay/intent views, payments client, gateway QA harness (`qa/harness/asset-gateway/GatewayDevnet.java`, `publication-drills.sh`) |
| `asset-payments` issuer commands | `issuer-used*`, `issuer-receipt/`, `issuer-receipt-index/`, `-seq` | D6 window for the replay guard; `IssuerReceiptV1` as outcome record; index → off-chain | issuer console in the payments client, `AssetPaymentsDomainApi` issuer views |
| `asset-payments` histories | `gov-history/`, `forced-transfer/` (+ seqs) | outcome records | `ControlViews.java:142`, `AssetPaymentsDomainApi.java:1749` proof views |
| `asset-payments` indexes | `claim-index/`, `frozen-index/`, `kyc-verifier-index/` (+ seqs) | off-chain derived indexes; `SettlementQueries.CLAIM_BY_SEQUENCE` (`AssetPaymentsStateMachine.java:2175`) reads the derived index | settlement relayer, `DataAvailability.java` change sets |
| `asset-payments` receipts | none (already outcomes) | root moves into the entry (D2); `receipts.retention` becomes tier policy | `OutcomeProofVerifier`, payments client `outcomes.ts`, REST outcome route |
| `asset-payments` kept | `x/`, `c/`, `claim/`, `claim-status/`, `payout/`, `escape/`, `deposit/`, `intent-claim/`, `forced/`, controls, grants | — (entities or low-rate lifecycle; on-chain proved keys stay, I9) | gateway validators unchanged |
| KvRegistry, Balances, DocTrail, Approvals | none | — | regenerated goldens only |
| EUTXO, EUTXO-ZK, ZkGate | **experimental, not refactored; per-event growth remains** | — | — |

Framework-wide (every chain): D1–D3 entry, D5 validity rule, D9 tiers. Tools: REST (`AppChainResource` outcome and
message-proof routes), the generic console, the appchain CLI (`NewCommand`/`SealCommand` chain settings: removed
`machines.finalized-*` keys, the `max-ttl-seconds` profile entry, the storage tier), devtools, Studio fixtures
(`tooling/studio/src/test/fixtures`, `StudioFixturesIT`), the showcase scripts and catalog, and the docs that name
the removed settings (`docs/appchain/PROOF_LAB.md`, `docs/appchain/state-machines/ordered-log.md`,
`docs/site/concepts-state-and-proofs.md`, showcase docs).

## 7. Compatibility and migration

- **Wire and storage formats changed in place:** the entry value (D1–D3); the removal of `~ox/root`, `~ox/queue*`,
  FMI keys, the listed per-machine keys; new `~rw/` keys; the block-validity rule E1/E2 (D5); `MessageProofPackageV1`,
  `AuthenticatedMapProofBundle` and outcome-proof shapes; the on-chain claim of `BlockMessageRootAnchorValidator`.
- **Unchanged:** block header and hash, `messagesRoot`, state-root algorithm, votes, certificates, anchor datum,
  genesis identity rules, asset-gateway validators, the `OutcomeRecordV1` and `ListCommitment` formats.
- **Chain identity.** The format fingerprint changes with the new formats, as any format change does; no version
  number is added. A node of the new build therefore refuses a database written by an old build
  (`AppLedgerStore.verifyRetainedStateIdentity`, `:586`): a stale chain fails at start, not mid-run.
- **Settings removed:** `machines.finalized-block-message-root.*`, `machines.finalized-message-index.*`,
  `receipts.retention` (genesis). **Added:** `yano.app-chain.storage.tier` (node-local), `max-ttl-seconds` in the
  consensus profile, D6 window declarations (genesis, derived from machine settings such as
  `max-intent-ttl-ms`).
- **Migration:** new chains only. Development chains, goldens, fixtures and compiled script hashes are regenerated
  per milestone (D12).

## 8. Invariants

| ID | Invariant | Constrains |
|---|---|---|
| I1 | Every finalized block H ≥ 1 has exactly one entry at `blockKey(H)`, written while executing H, never changed or deleted. | D1 |
| I2 | `entry(H).messagesRoot`/`messageCount` equal header H's `messagesRoot` and message count; `outcomesRoot`/`outcomeCount` equal the `ListCommitment` over H's outcome records in ordinal order. | D1, D2 |
| I3 | `entry(H).parentBlockHash = header(H).prevHash` and `entry(H).parentStateRoot = header(H−1).stateRoot`. | D3 |
| I4 | No in-scope machine writes an MPF key per message other than an entity update or a D6 marker. | D4, D6, D8, D10 |
| I5 | An id accepted into a D6 window at block H is refused in every later block, by marker presence while the marker exists and by the caller's expiry check after it is deleted. | D6 |
| I6 | Every expiry, sweep and validity decision uses only header fields and committed state; never a wall clock. | D5, D6 |
| I7 | Live MPF key count is bounded by `entities + Σ windows + blocks`; at a constant event rate it is flat in the number of events. | all |
| I8 | Derived indexes and the outcome body store are never read by `apply`, admission or a validity rule, and are rebuildable from blocks. | D8, D9 |
| I9 | A key proved by a Cardano exit or withdrawal validator is deleted only after the L1 event that retires it is final. This ADR deletes none. | D10, D11 |
| I10 | Blocks are the authoritative record: every removed per-event fact is in a block, reproducible by replay, or committed by an entry. | D8, D9 |
| I11 | Every verifier, on-chain included, derives the entry key from the height; no verifier accepts a key from its input. | D1, D11 |
| I12 | A non-durable envelope in block H satisfies E1; no non-durable id appears in two finalized blocks. | D5 |
| I13 | Replay from genesis or a snapshot reproduces every state root, entry and outcome record bit for bit. | D2, D5, D6, D9 |

## 9. MPF cost

**Model (estimate).** In an MPF the key is hashed to a 64-nibble path and each branch node commits to its 16 children
through a 4-level binary Merkle tree. One update therefore recomputes, per level on its path, about 4 sibling-pair
hashes plus the node hash, and one leaf hash. With N live keys the path depth is about `log16 N`:

| Live keys N | Depth ≈ log16 N | Blake2b per isolated update (≈ 5 per level + 2) |
|---|---|---|
| 10^6 | 5 | ≈ 27 |
| 10^8 | 6.6 | ≈ 35 |
| 10^9 | 7.5 | ≈ 40 |
| 3 × 10^9 (one year of per-event keys) | 7.9 | ≈ 42 |

These are estimates from the scheme, not measurements of the pinned CCL `0.8.0-pre7` MPF; M0 measures them. Within a
block, updates share upper levels, so the per-update cost falls as blocks grow; reads walk the same depth through
RocksDB, and the cache-miss rate rises with N (run 7: state reads 10%).

**What bounding changes.** Hash count per update grows only logarithmically, so the CPU gain from bounding is
moderate (≈ 40 → ≈ 30 hashes per update at payments scale, estimate). The larger gains are:

- **fewer updates per event:** payments drops from three replay puts and two later deletes to one put and one
  delete; AuthenticatedMap drops its receipt put; role workflows drop their result put;
- **a working set that fits in cache:** a bounded trie keeps upper levels and hot accounts resident, where an
  ever-growing trie does not;
- **disk:** with proof pruning on (D9), retained versions are bounded by the window, so disk per payment stops
  accumulating.

**Per-block entry cost.** One update per block (blocks are built only when there are messages,
`AppChainEngine.java:1228-1230`). At one block per second that is about 31.5 M entries a year, about 1% of the
3 B per-event keys it replaces (estimate).

## 10. Verification

Independent evidence only: no expected value is derived from the code under test.

**Unit and component.**

- **T1** Run-7 reproduction: disk per payment, JFR split and per-message cost on today's code (baseline for M0).
- **T2** Entry value vectors: hand-built CBOR for a 1-, 2-, 3- and 4,096-message block with and without outcomes,
  computed by an independent script (Python `hashlib.blake2b` / `sha256`), checked against the Java encoder and the
  julc verifier.
- **T3** I2/I3 property test over random blocks: entry fields equal header fields and the independent list root.
- **T4** On-chain key derivation: `sha2_256(prefix ‖ u64be(H))` in Plutus equals the Java key for H = 1, 2^32,
  2^63−1;
  a claim with any other key fails.
- **T5** Outcome path on-chain: pass-through steps, count binding, domain binding; negative: wrong count, wrong
  domain, swapped sides, record with wrong `source`.
- **T6** Historical state on-chain: balance at H via `entry(H+1)`; negative: `entry(H)` used instead of `entry(H+1)`,
  wrong height.
- **T7** E1 boundaries: `expiresAt × 1000 = timestamp` accepted, one ms earlier rejected; `expiresAt = 0` rejected on
  a non-durable topic; `expiresAt` beyond the TTL bound rejected; durable topics exempt.
- **T8** E2: a replayed id inside the window is rejected; outside it E1 rejects it; a re-proposed prepared value and
  catch-up apply the same rule.
- **T9** D6 window: replay inside the window refused; deletion only after `maxExpiry + margin < now`; budget and
  resumable offset; HEIGHT domain at `deadlineHeight` boundary; equal behaviour across a composite's components.
- **T10** Per machine: the removed keys are never written (state-diff assertion) and every former receipt is provable
  as an outcome.

**Cluster and durability.**

- **T11** Multi-node cluster: identical height, root, profile, genesis and capability-manifest digest; finality
  certificates; message, outcome and historical-state proofs from every node.
- **T12** Restart, catch-up, rollback and replay from a snapshot: root parity, identical outcome records, identical
  window contents (I13).
- **T13** Tiers: a `pruned` node refuses an out-of-window Q-A/Q-C with a typed `STATE_PRUNED`/`PRUNED` answer;
  `archive` answers; a replaying node regenerates the same record.
- **T14** On-chain budgets for D11's three verifiers under the protocol-parameter limits current at test time.

**Large state.**

- **T15** Prefill fixture: 100 M and 500 M MPF entries loaded directly into RocksDB (accounts with realistic key
  distribution), then 1 M payments: per-update hash count, ns per update, read latency, disk, compaction, cache hit
  rate; with and without D6 (M0, then M6).
- **T16** Bounded-growth run: payments at 96/s for a simulated month (250 M payments) on 1 M accounts; live key count
  flat after the first window (I7); disk flat with proof pruning on.
- **T17** Burst: 5,000-message blocks for 10 minutes; window backlog drains within `maxSpan + skew` after the burst.
- **T18** WAN run comparable to run 7, before and after.
- **T19** Showcase script and distribution contracts; `verifyArtifactInventory`, `verifyJvmOnlyBuild`.
- **T20** Packaged smoke test of the built ZIP (`.agents/skills/smoke-yano-x-release/scripts/smoke_release_zip.sh`).

## 11. Milestones

Each milestone is a PR stacked on this ADR's branch, in order, and changes the format together with **every** reader
of it (SDK, on-chain, client, console, CLI, devtools, Studio fixtures, docs), so no milestone leaves a tool reading a
format that no longer exists.

| ID | Scope | Entry gate | Exit criteria |
|---|---|---|---|
| M0 | Measurement: T1 baseline, the T15 prefill fixture and harness, MPF cost counters. No behaviour change. | ADR accepted | T1 and T15 baseline recorded with commands and commits |
| M1 | Entry v1 in place (D1–D3), outcome root folded in (D2), `~ox/root`/`~ox/queue` and `receipts.retention` removed; `BlockMessageRootOnChainVerifier` derives the key; new `BlockOutcomeOnChainVerifier` and `HistoricalStateOnChainVerifier`; `MessageProofVerifier`, `OutcomeProofVerifier`, `PortableProofBundle`, payments client `outcomes.ts`, console, REST, CLI settings, showcase, Studio fixtures regenerated | M0 | T2–T6, T11 (proofs), T14; I1–I3, I11 |
| M2 | FMI removed (D4) from OrderedLog, `OrderedLogKernel`, the wrapper and the runtime; `MessageProofPackageV1`, `ProofSubjects`, console, devtools `ObservationQualification*`, showcase catalog, docs; FMI moved into `state-machines/zk` for ZkGate | M1 | T10 (ordered log), T11; I4 for the ordered log |
| M3 | Envelope rules E1/E2 (D5) with `max-ttl-seconds` in the consensus profile; bounded `app_msgs`; the D6 window primitive with its sweep | M1; the durable-topic list written from the code | T7–T9, T12; I5, I6, I12 |
| M4 | Stdlib and composition: AuthenticatedMap (receipt → outcome, direct consumption → window), role workflow and domain actor registry (`r/c/` → outcome), composite event bindings (receipt → outcome); `AuthenticatedMapProofBundle`, domain APIs, `AuthenticatedMapAuthorizationCli`, console panels, Studio fixtures, evidence presets | M3 | T10 per machine, T11, T12; I4 |
| M5 | `asset-payments`: intents and issuer commands on D6; issuer receipts, `gov-history`, `forced-transfer` → outcomes; dense indexes → off-chain derived indexes; domain API, settlement queries, `DataAvailability` change sets, payments client and issuer console, gateway QA harness | M3, M4 | T10 (payments), T11, T12, T16, T17; I4, I8, I9 |
| M6 | Storage tiers (D9): `storage.tier` profile, coordinated proof and body pruning, outcome-store retention, id-index retention, replay-from-snapshot tool, typed tier answers on the history routes; then qualification | M5 | T13, T15 after, T16, T18–T20; I7, I10, I13 |

Every milestone runs `test`, `verifyArtifactInventory` and `verifyJvmOnlyBuild`; M1, M4, M5 and M6 also run the
showcase contracts and `integrationTest`; M1 and M3 run `cryptoTest`.

## 12. Risks

- **E1 rejects honest messages** if a client's clock or TTL choice is off. Mitigation: ingress already refuses
  `expiresAt` beyond the TTL bound; M3 adds an admission refusal of `expiresAt × 1000 < tip timestamp`, so a client
  learns at submission, not after a silent drop; T7. E1's upper bound is relative to the block timestamp, so a
  message stamped at exactly `now + max-ttl-seconds` by a node whose clock leads the proposer's could fail it; the
  default TTL (600 s, `AppChainConfig.java:79`) is far below the 3,600 s bound, and M3 makes ingress cap at the bound
  minus `maxForwardSkewMs`.
- **Sweep backlog under sustained overload.** The budget is twice the block's message count, so the backlog drains
  once the rate falls; replay safety never depends on the sweep (I5). T17.
- **Losing history if no archive exists.** Bodies and old trie versions outside every node's window are gone. Q8.
- **Proof-serving cost moves to archives.** Old Q-A answers need an archive or a replay. Documented in the tier table.
- **Order of landing with the open payments and composite PRs.** Mitigated by stacking on #184 (base) and changing
  each reader in the same milestone.
- **Plutus budget for two MPF proofs** (Q-A on-chain). T14; if it exceeds limits, Q-A on-chain is limited to
  heights near the anchor and documented.

## 13. Related findings (out of scope)

- `app_msgs` grows per message on every node today (§1.2); D5 bounds it for non-durable ids.
- The effects kernel writes `~fx/root/<H>` and `~fx/results/<H>` per block with effects and, in `per-effect` mode,
  `~fx/done/<idHash>` per effect (`api/effects/FxKeys.java:31-49`). Folding them into the entry is Q10.
- The two Merkle rules differ: `messagesRoot` duplicates the last node; `ListCommitment` passes it through and binds
  the count. The entry binds `messageCount`, and the on-chain verifier checks it. Q3.
- `asset-payments` deposits, claims, payouts and escapes are never pruned (ADR-059: "not pruned in this revision").
  Their rate is the withdrawal and deposit rate, not the payment rate. Q6.

## 14. Open questions

- **Q1. Sequencing with ADR-059's open PRs.** This ADR stacks on #184. If #130 or #170 change outcome code before
  M1, M1 rebases on them. Lean: no action needed beyond stacking.
- **Q2. Keep the height in the entry value?** (a) Remove (D1): one less field, key derivation everywhere. (b) Keep:
  a decoded value is self-describing. Lean (a); every verifier must derive the key anyway (I11).
- **Q3. Unify `messagesRoot` with `ListCommitment`?** It changes the header and vote path. Lean: no; the entry's
  count binding covers the ambiguity.
- **Q4. Historical absence of a message.** With FMI gone, "X was never finalized" is not provable. Lean: accept; a
  machine that needs absence keeps an entity or a D6 marker for it.
- **Q5. Default tier.** `full` (ids forever) or `pruned`? Lean `full`; Q-B is the common query.
- **Q6. Lifecycle pruning of withdrawal and deposit records** (payments `claim/`, `deposit/`, `payout/`, `escape/`).
  Needs a review of each gateway validator's double-payout protection. Lean: a later ADR.
- **Q7. Evidence registry versions.** Keep per-version records (lean; low rate, they are the product's entities) or
  move older versions to outcomes.
- **Q8. Archive requirement.** Make "at least one archive" a chain requirement checked at seal time, or operator
  policy with a health metric? Lean: operator policy plus a status warning.
- **Q9. D6 for HEIGHT windows across governed lifetime changes.** If `maximumAuthorizationLifetimeBlocks` is raised
  by governance, `maxSpan` must follow. Lean: the window bound is the policy's maximum at genesis, and governance may
  only lower it.
- **Q10. Fold `~fx/root`, `~fx/results` into the entry?** Lean: a later ADR, after effects volume is measured.
- **Q11. Validators compiled before M1.** `BlockMessageRootAnchorValidator` scripts compiled with the old claim
  (with `expectedBlockKey`) exist only on development chains; they are recompiled, with no compatibility path. Lean:
  no action.
- **Q12. Per-account nonces in `asset-payments`.** Intents are concurrent (random nonce, TTL), so D6 stays the
  default. Lean: no nonce option in this ADR.

## 15. Pinned references

- Yano X `feat/adr-070-compact-proposals-v2` at `2303d7c5a` (all paths unless stated); `origin/main` at `00274933b`
  (lines marked "on `main`").
- yaci-core `0.5.0-pre16-f57fc88-SNAPSHOT` (`gradle/libs.versions.toml`): `AppMessage.isExpired(long)` read from the
  jar's bytecode.
- julc stdlib `0.1.0-pre20` (`gradle/libs.versions.toml`): `Builtins.sha2_256(byte[])`,
  `Builtins.integerToByteString(boolean, long, long)` present in the jar.
- cardano-client-lib `0.8.0-pre7` (MPF implementation, `com.bloxbean.cardano.vds.mpf`).
- ADR-059 `adr/059-cardano-asset-gateway-and-multi-asset-payments.md` at the base commit, D14 r28 (line 2292) and §7
  addition 15.
- ADR app-layer/037 §2.4, §12.4, §12.5.
- Run-7 evidence directory `yano-x-drill-evidence/m4a/wan-cluster/run7/` (the figures in §1.1 are reported, not
  there).

## Revision history

- **r1** (2026-12-11): initial proposal.
