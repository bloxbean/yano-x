# ADR-073 — Sticky view for the fixed leader-selection mode

- **Status:** Proposed (2026-12-12, r1). Design only; no production code.
- **Builds on:** core Yano ADR app-layer/005 (S1, the fixed sequencer), ADR app-layer/008.2 (§2.4: certified history is
  mode-independent; the certificate is the legitimacy proof), ADR app-layer/036 (certified view change), ADR-068 (a
  recovered prepared value keeps its block identity; finality certificate scheme 1), ADR-070 (compact proposals and
  need-full), #145 (a follower's view timer runs only while work is pending) and #155 (propose on commit).
- **Amends:** the fixed-mode leader rule described in `docs/APP_CHAIN_CONSENSUS_GUIDE.md` §6.1 and implemented in
  `leaderFor`. Nothing else in ADR-036 or ADR-068 changes, except D5 below (historical blocks are judged by their
  certificates, not by the leader rule), which applies ADR-008.2 §2.4 to the two places that still re-check the leader.
- **Base and evidence:** `origin/integ/payments-final` at `71bc60519`. Every path and line below was read at that
  commit. ADR-068 is read at `origin/design/adr-068-block-identity`.
- **Numbering note:** Yano X ADR files use up to 066 on `integ/payments-final`; 067–072 are open design PRs (#140,
  #146, #171, #178, #186, #192). 073 is unused in `adr/` on every remote branch, in every pull request title (open or
  closed) and in every remote branch name of both repositories (checked 2026-12-12).
- **Risk:** high. It changes which member leads a height in `fixed` mode, so it is consensus-changing and needs a
  stop-all upgrade. It changes no block header, block hash, value hash, vote, quorum certificate, finality
  certificate, timeout, NewView, consensus context, genesis, stored record, setting or wire message.

**Preview policy (maintainer instruction).** Yano X is in preview. This ADR changes the v1 consensus behaviour in
place. It adds no setting to turn the behaviour on or off, keeps no legacy leader rule, supports no mixed-version
operation and introduces no versioned leader derivation. The old fixed-mode rule is removed, not kept beside the new
one. Existing chains move to it with one stop-all upgrade (§9).

**Notation.** D1–D8 are decisions, I1–I10 invariants, T1–T12 tests, V1–V3 cluster drills, M0–M3 milestones,
Q1–Q5 questions. Cite them as 073-D2 and so on. `engine/` is
`framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/`, `api/` is
`framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/`. Unqualified line numbers are in
`engine/AppChainEngine.java`. `F` is the configured fixed proposer (`sequencer.proposer`), `M(h)` the sorted member
list in effect at height `h`, `n = |M(h)|`, `T` the base round timeout, and `K` the hand-back interval of D3.

## 1. Context

### 1.1 How the leader of `(height, view)` is chosen today

`leaderFor(height, view, parentHash)` (`:3795-3811`) sorts `group.membersAt(height)` and picks an initial index:

- `fixed`: the index of `config.proposerKeyHex()` in that list (`:3798-3800`); the engine throws if it is not a
  member.
- `rotating`: `blake2b256(consensusContext(height) ‖ parentHash)` mod `n` (`:3801-3808`).

It then returns `members[(initial + view mod n) mod n]` (`:3809-3810`). Custom sequencer modes are asked at view 0
through `SequencerMode.shouldProposeNow` / `checkProposal`; every view above 0 uses `leaderFor` for every mode
(`usesCustomSequencerMode`, `:3813-3815`).

`FixedSequencerMode` (`engine/FixedSequencerMode.java`) still answers `shouldProposeNow = self` and
`checkProposal = (proposer == F)`, but the engine never calls those methods for `fixed`: both call sites are guarded
by `usesCustomSequencerMode()` (`:1176-1178`, `:1341-1343`, `:2148-2150`, `:2509-2511`). The same holds for
`rotating`: its view-0 leader is the hash rule above, not the L1-slot window of
`framework/cardano/.../RotatingSequencerMode.java`, whose window rule now only feeds `status()`
(`currentProposer`, `:92`). `docs/APP_CHAIN_CONSENSUS_GUIDE.md` §6.2 describes the hash rule.

### 1.2 Where the leader is checked

The leader is not part of any signed digest. A vote signs `(phase, height, view, contextDigest, blockHash,
valueHash)` (`engine/CertifiedConsensusCodec.java:267-283`). The block hash covers the header, including `view` and
`proposer`, plus the justification digest (`api/codec/AppBlockCodec.java:44-50`, header fields `:223-236`). The leader
rule is a precondition that each member checks before it acts:

| Where | Check | Lines |
|---|---|---|
| Proposer tick and propose-on-commit | this member is `leaderFor(h, currentView)` | `:1176-1178`, `:1340-1344`, `:1375-1381` |
| Full proposal | `block.proposer == leaderFor(h, block.view)` | `:2160-2165` |
| Compact proposal (ADR-070) | `header.proposer == leaderFor(h, header.view)` | `:2519-2523` |
| Re-proposal (ADR-068 D3), step 2 | sender is `leaderFor(h, targetView)` | `:2999-3003` |
| Re-proposal, step 7 (origin header) | `validHistoricalJustification` | `:3060-3064` |
| Catch-up of a certified block | `validHistoricalJustification` | `:1060-1063` |
| #155 hold of a next-height proposal | `leadsHeldHeight` | `:3824-3838` |
| Status | `leader` field | `:892` |

`validHistoricalJustification` (`:3560-3589`) requires a view-0 block to have an empty justification and, for the
built-in modes, `proposer == leaderFor(h, 0)`; a block above view 0 must carry a valid NewView for its view and, for
the built-in modes, `proposer == leaderFor(h, view)`. The catch-up path states the opposite intent in its own comment
(`:1042-1044`): "Certified history is mode-independent (ADR 008.2 §2.4): the threshold cert is the legitimacy proof;
the proposer just has to be a member at that height."

### 1.3 The view clock

Every height starts at view 0 (`finishHeight`, `:4248`). A view ends with a quorum of timeout votes, assembled into a
NewView and installed by `installNewView` (`:3754-3778`), which persists `consensus_current_height/view/justification`
before it switches. A restart restores that view only for `tip + 1` (`:858-863`). The timeout of view `v` is
`T · 2^min(v, consensus.timeout-max-exponent)` (`currentRoundTimeoutMs`, `:3780-3785`), with `T` defaulting to
`max(5 · block.interval-ms, 10 000)` ms (`engine/AppLedgerRuntime.java:5405-5406`); with the default
`block.interval-ms = 2000` (`api/AppChainConfig.java:80`) that is 10 s.

Since #145 a follower's timer runs only while it has work: pooled messages, a lock, a peer's higher timeout, system
inputs or a compact round (`followerTimeoutTick`, `:1406-1433`). With only pooled work, it votes once the oldest
message the leader would propose has waited a full `T` (`pooledWorkOverdue`, `:1442-1467`). An idle chain never
changes view.

### 1.4 The problem

With `F` down, every height opens at view 0 with `F` as leader. The followers wait `T`, time out, install view 1, and
`members[idx(F) + 1]` proposes. The next height opens at view 0 with `F` again. Every height pays at least `T`.
With the defaults that is at least 10 s per block instead of about one `block.min-interval-ms` (2 s by default, down
to the round trip with `0`): roughly 5× to 30× fewer blocks while `F` is down (estimate from the defaults, not
measured; M0 measures it). Nothing recovers until `F` returns. `FixedSequencerMode`'s javadoc states the current
position: "liveness = ops runbook if the proposer dies" (`engine/FixedSequencerMode.java:13`).

The member that leads view 1 is the same at every height while `F` is down (`members[idx(F) + 1]`, if it is up). So
the chain already depends on one backup for every height; it only pays a timeout to reach it each time.

### 1.5 What members hold identically

After finality, every honest member holds the same block at each height: header, proposer and justification are in
the block hash, and ADR-068 keeps the origin header of a recovered value. The **finality certificate is not
identical**: each member finalizes with the commits it collected, and a scheme-1 certificate records the view it was
signed in, which can differ between members for the same block (ADR-068 §3.1). Node-local view state
(`consensus_current_view`) is per member and is reset each height. So a rule that every member must evaluate the
same way can use the parent block's header, the membership and configuration, and nothing else.

## 2. Goals and non-goals

Goals:

1. While `F` is down, the chain runs at normal speed under a backup, paying one view change when `F` fails, not one
   per height.
2. `F` resumes leadership by a deterministic, safe hand-back once it is back, without a down `F` being retried on
   every height and without flapping.
3. Every honest member derives the same leader for every `(h, v)` from finalized data, across restart, catch-up,
   snapshot restore and resync.
4. No new persisted state, header field, wire message or setting.

Non-goals: changing `rotating` or custom modes; censorship resistance (the fixed mode has none today, §7.4); a
proposer reassignment mechanism; the anchor leader role (`docs/APP_CHAIN_CONSENSUS_GUIDE.md` §6.4); mixed-version
operation.

## 3. Decision summary

| ID | Decision |
|---|---|
| D1 | The sticky state is a leader **key**: the proposer recorded in the parent block's header. No offset, no index, no node-local memory |
| D2 | The fixed-mode leader rule: `leader(h, v)` walks the sorted members from the sticky key `s`; at hand-back heights view 0 belongs to `F` and the walk from `s` starts at view 1 |
| D3 | Hand-back at heights `h ≡ 0 (mod K)`, `K = 1024`, a protocol constant |
| D4 | `s` falls back to `F` at height 1 and when the parent's proposer is not a member at `h` |
| D5 | Historical blocks (catch-up, re-proposal origin header) are judged by their certificate and justification evidence, not by the leader rule |
| D6 | The #155 hold judges a next-height proposal only against a parent header this member holds |
| D7 | The old fixed rule is removed; `FixedSequencerMode` keeps validation and status only; docs and status change |
| D8 | Scope: `fixed` mode only |

## 4. Decisions

### D1. What is sticky: the parent block's proposer key

**Decision.** For height `h ≥ 2`, the sticky leader is

```
s(h) = proposer(block(h − 1))     if that key is in M(h)
       F                          otherwise, and at h = 1          (D4)
```

`proposer` is the header field (`api/AppBlock.java`), not the certificate's view or signer set.

**Why it works.** While `F` is healthy, every block is proposed by `F`, so `s = F` and nothing changes (I4). When a
view change at height `H` elects `B` at view `v ≥ 1`, block `H` records `proposer = B`, so `s(H + 1) = B` and `B`
leads view 0 at `H + 1`. The state carries itself forward one block at a time, with no history walk.

**Alternatives considered.**

| Option | Deterministic from finalized data | Survives membership change | Extra state | Verdict |
|---|---|---|---|---|
| (a) parent's proposer key (chosen) | yes: header field in the block hash | yes: a key, not a position | none | chosen |
| (b) cumulative view offset, `offset(h+1) = offset(h) + view(h)` | yes, but needs every header since genesis, or a stored running value | no: an index means a different member after an add or remove | a stored offset or a history walk | rejected |
| (c) parent's header view only, `leader(h+1, 0) = M[idx(F) + view(h)]` | yes | no | none | rejected: it forgets the offset after one view-0 block, so the next height returns to `F` |
| (d) the view of the parent's finality certificate | **no**: certificate views differ between members (ADR-068 §3.1) | — | none | rejected: leader disagreement |
| (e) node-local "last installed view" or "last good leader" | **no**: lost on restart, absent after catch-up or snapshot | — | memory | rejected |
| (f) a new header field carrying the sticky leader | yes | yes | header change, `BLOCK_VERSION`, every verifier | rejected: the proposer field already carries it |

### D2. The fixed-mode leader rule

**Decision.** With `s = s(h)` from D1, `F` the configured proposer, and `handBack(h)` from D3:

```
if handBack(h) and s ≠ F:
    leader(h, 0) = F
    leader(h, v) = M(h)[(idx(s) + v − 1) mod n]       for v ≥ 1
else:
    leader(h, v) = M(h)[(idx(s) + v) mod n]           for v ≥ 0
```

`leaderFor(height, view, parentHash)` becomes `leaderFor(height, view, parent)`, where `parent` is the parent block's
header (`tipBlock()`, `:3641-3648`, or the open round's block for the #155 hold, D6). The `rotating` branch keeps its
seed (`parent.blockHash`). The function stays pure: same inputs, same answer, on every member.

At a hand-back height, view 1 goes back to `s`, not to `F + 1`. A failed hand-back therefore costs exactly one
round timeout `T`; it does not walk through the members between `F` and `s`, which may also be down (with the plain
walk from `F`, `k` down members between `F` and `s` would cost `T · (2^(k+1) − 1)` at every hand-back).

With `s = F` the rule is exactly today's: `M[(idx(F) + v) mod n]` (I4). Rejected: special-casing only view 0 and
leaving views ≥ 1 on the walk from `F`. That puts the backup chain back on the members after `F`, which are the ones
that already failed, and breaks the "one view change per failure" goal.

### D3. Hand-back: a fixed height lattice

**Decision.** `handBack(h) = (h mod K == 0)`, with `K = 1024` a protocol constant in the engine. At those heights
`F` leads view 0 (D2). If `F` is up and caught up, it proposes, block `h` records `proposer = F`, and `s(h + 1) = F`:
the chain is back on `F` with no extra view change. If `F` is still down, the height pays one `T` and continues under
`s` from view 1.

**Cost.** While `F` is down, the overhead is one `T` per `K` heights. At 2 s blocks that is 10 s every ~34 min
(~0.5 %); at 0.3 s blocks, 10 s every ~5 min (~3 %) (estimates from the defaults; M0/M1 measure them). The hand-back
delay after `F` returns is at most `K` heights with work: about 34 min at 2 s blocks, longer on a lightly loaded
chain. An idle chain neither advances heights nor pays the cost.

**Anti-flapping.** Leadership moves away from `F` only through a quorum-certified view change, and moves back only at
a lattice height. So `F` gains leadership at most once per `K` heights, and a flaky `F` costs at most one view change
per `K` heights beyond its actual failures. A down `F` is never retried at a non-lattice height (I6).

**Alternatives considered.**

| Option | Verdict |
|---|---|
| (a) height lattice `h mod K == 0` (chosen) | No state, no history, cannot be steered: heights advance by one per block |
| (b) after `N` blocks since the sticky period began | Needs the start height: a stored value, a header field or a history walk. Rejected |
| (c) at an L1 slot or epoch boundary | `l1Slot` is 0 in the standalone operating profile (`api/AppLedgerOperatingProfile.java:48-58` rejects L1 settings there), and the fixed mode is valid in that profile. Rejected |
| (d) at a block-timestamp period boundary | The proposer sets the timestamp. The backward-skew bound is off by default (`api/AppChainConsensusProfile.java` javadoc), so a backup could keep every timestamp inside one period and never reach a hand-back. Rejected |
| (e) an explicit "resume" message from `F`, included by the sticky leader | Zero overhead while `F` is down and fast hand-back, but a new reserved topic, admission and validation rules, and the sticky leader must include it. Deferred (Q2) |
| (f) a governance message (operator reassigns the leader) | `sequencer.proposer` is configuration, not governed state; governance covers membership only. Out of scope |
| (g) no hand-back (`F` leads again only when the walk wraps round) | The maintainer requires a hand-back. Rejected |
| (h) exponential back-off of hand-back attempts | Needs the count of failed attempts: state or a history walk. Rejected for now |

`K` is a constant, not a setting: the maintainer instruction allows a setting only for a genuine per-chain policy
choice. Whether the hand-back delay is such a choice is Q1.

### D4. Fallbacks

- **Height 1** has no parent: `s(1) = F`.
- **The parent's proposer is not a member at `h`** (a governed removal of that member takes effect at `h`):
  `s(h) = F`. `F` is always a member: config validation requires it (`framework/config/.../AppChainConfigSemantics.java:27-31`),
  a governed removal of `F` is void (`engine/GovernedMembership.java:388-389`), an admin removal is refused
  (`engine/AppLedgerRuntime.java:4293-4296`), and `leaderFor` already throws otherwise (`:3800`).
- A membership **add** or a removal of another member changes `M(h)` and `n`, so the walk from `s` visits a different
  order; `s` itself stays the same member because it is a key.

### D5. Historical blocks are judged by their certificate, not by the leader rule

**Decision.** `validHistoricalJustification` keeps its evidence checks (an empty justification at view 0; at view
`> 0`, a canonical NewView for exactly `(h, view, context)` with valid evidence) and stops comparing the proposer with
`leaderFor`. Both callers already require the proposer to be a member at `h` (`:1045-1049`, `:3060`). This applies to
the two historical callers only: catch-up (`:1060`) and the re-proposal origin header (`:3060`). Every live check in
§1.2 keeps the leader rule.

**Why.**

1. **It is redundant under the fault model.** A finality certificate (catch-up) or a prepared QC (re-proposal) holds
   at least `threshold` signatures of members at `h`. `ConsensusQuorum` requires `2·threshold − n > f`
   (`api/consensus/ConsensusQuorum.java:17-19`), so `threshold > f` and every certificate includes an honest member.
   That member checked the leader live before voting. A quorum of colluding signers, beyond the fault model, can
   already sign any header with any `proposer` value, because the proposer field is attested only by the certificate
   signers, not by the proposer's own signature. The historical check adds no protection in either case.
2. **It keeps history rule-independent.** Without D5, an existing fixed-mode chain whose history contains a view
   change followed by an `F`-led block would fail catch-up from genesis under the new rule (block `H + 1` proposed by
   `F` at view 0, where the new rule expects `B`). Keeping both rules would be a versioned leader derivation, which the
   preview policy excludes.
3. **It removes a stall across the upgrade.** A value prepared under the old rule at `tip + 1` when the members stop
   must be re-proposed after the upgrade (ADR-068 D3). Step 7 would judge its origin header by the new rule; if they
   differ, every honest member rejects the only value the NewView allows, and the height never finalizes.
4. It matches the stated intent: ADR-008.2 §2.4 and the catch-up comment (`:1042-1044`), and what ADR-068 already
   does for a custom mode's view 0 ("the block's recorded origin proposer is authoritative").

**Alternative rejected.** Keep the historical leader check under the new rule and require existing chains to restart
from a snapshot. It breaks catch-up from genesis for any member that needs it, leaves the upgrade stall of point 3,
and protects nothing (point 1).

### D6. The #155 hold

`leadsHeldHeight` (`:3824-3838`) judges a proposal for `tip + 2` before `tip + 1` commits. Under D2 the expected
leader of `tip + 2` depends on the proposer of block `tip + 1`. **Decision:** the hold judges the proposal with the
open round's block as parent when `pendingRound` exists and its hash equals the proposal's `prevHash` (the existing
condition at `:3828-3831`); with no such round it does not hold the proposal. The envelope is still deferred
(`:2117`, `:2459`), and the leader re-gossips its locked proposal on its tick (`:1168-1170`). This is a latency
fallback in a rare case (the member committed `tip + 1` without its round, for example by catch-up), never a
correctness change: the full checks run when the height opens.

### D7. Remove the old rule

- `leaderFor`'s fixed branch is replaced, not kept beside the new one.
- `FixedSequencerMode` keeps `id`, `init` (validates `sequencer.proposer`) and `status`. Its `shouldProposeNow` and
  `checkProposal`, which encode "only `F` proposes" and which the engine never calls, stop answering: they fail if
  called (Q4 covers the SPI shape). Its javadoc no longer says "liveness = ops runbook".
- Status (`sequencerStatus`, `:884-898`) keeps `leader` and adds `configuredProposer` (`F`), `stickyLeader` (`s` at
  `tip + 1`) and `nextHandBackHeight`. `FixedSequencerMode.status()`'s `proposer` field is renamed to
  `configuredProposer` so it is not read as the current leader.
- The engine comment at `:1396` ("the first block after an idle gap comes from the configured leader") becomes "from
  the view-0 leader".
- `docs/APP_CHAIN_CONSENSUS_GUIDE.md` §4.1 item 2 (`:151`) and §6.1 (`:274-279`) describe D1–D4; the operator guide
  gets a short "fixed proposer down" section (what the status fields show, when hand-back happens).

### D8. Scope: fixed mode only

`rotating` derives a fresh view-0 leader per height from the context and parent hash (§1.1). A down member there
leads about `1/n` of the heights and costs one timeout on each; a sticky rule would replace rotation with a stable
leader, which defeats the reason to choose that mode. Skipping down members in `rotating` would need liveness facts
in committed state, a separate design. Custom modes decide view 0 themselves. So this ADR changes `fixed` only; D5
applies to every mode because it removes a check, not because it changes a rule.

## 5. Invariants

- **I1 Determinism (D1, D2, D3, D4).** `leader(h, v)` in fixed mode is a pure function of `F`, `M(h)`, the proposer
  field of block `h − 1`, `h`, `v` and `K`. It reads no certificate, clock, L1 view, metadata key or in-memory state.
- **I2 Agreement (D1, D2).** Two honest members holding the same block at `h − 1` compute the same leader for every
  `(h, v)`.
- **I3 Coverage (D2).** For every `h`, the leaders of views `0 … n` (hand-back height with `s ≠ F`) or `0 … n − 1`
  (otherwise) include every member of `M(h)`.
- **I4 Healthy `F` is unchanged (D2).** If block `h − 1` was proposed by `F`, `leader(h, v) = M(h)[(idx(F) + v) mod n]`
  for every `v`: today's rule.
- **I5 Hand-back (D3).** At every height with `h mod K == 0`, `leader(h, 0) = F`.
- **I6 No per-height retry (D2, D3).** At a height with `h mod K ≠ 0` and `s ≠ F`, `F` is not the view-0 leader.
- **I7 Safety does not depend on the leader rule (D2, D5).** The leader rule is not an input to any vote digest,
  block hash, value hash, certificate or consensus context. A disagreement about the leader can stall a height; it
  cannot finalize two blocks at one height.
- **I8 History (D5).** A catch-up block or a re-proposal origin header is accepted or refused independently of the
  leader rule; it is still refused without a valid certificate (or prepared QC), a valid view-`> 0` justification, or
  a proposer that is a member at `h`.
- **I9 No new state (D1, D3, D7).** No new metadata key, header field, wire message, consensus-profile field or setting.
- **I10 Fallback (D4).** `s(1) = F`; if the parent's proposer is not in `M(h)`, `s(h) = F`.

## 6. Safety argument

**Agreement on the leader.** The inputs of I1 are identical on every honest member that holds block `h − 1`: the
block is finalized and its header (with `proposer`) is in its hash, so finality safety makes it identical; ADR-068
keeps the origin header of a recovered value; `M(h)` is already derived identically (it is in the consensus context
digest, `:395-410`); `F` and `K` are configuration and a constant. A member that does not yet hold block `h − 1` is
not at height `h`: it defers proposals for `h` (`:2110-2118`) and catches up first.

**No fork.** Safety comes from one vote per phase per `(h, v)`, durable vote locks, prepared-value carry-over
(ADR-068 D3) and quorum intersection in an honest member. None of these reads the leader rule (I7). An honest member
votes only for a proposal from the leader it computes, so even a (hypothetical) leader disagreement could only leave a
view without a quorum; the view then times out.

**Restart.** The rule reads only the tip block (`tipBlock()`, which already must exist: catch-up and selection use it,
`:1036`, `:1447`) and the restored view (`:858-863`). Nothing new is persisted, so nothing new can be lost.

**Catch-up.** A member catching up applies certified blocks in order, each judged by D5 without the leader rule. When
it reaches the tip, it computes `s` from the tip header like everyone else.

**Snapshot restore and resync.** A checkpoint snapshot must contain the block at its tip height
(`engine/AppLedgerStore.java:960-965` refuses one without it), and the resync sidecar carries the view state keys
(`engine/ResyncSidecar.java:69`). The restored member computes `s` from the restored tip block.

**ADR-068 recovered values.** A recovered value keeps its origin header: origin view `v0` and origin proposer `P`.
Its re-proposer must be `leader(h, targetView)` under D2, computed from the same parent on every member (`:2999-3003`).
After it finalizes, `s(h + 1) = P`, the origin proposer, not the re-proposer, because certificate views differ between
members (§1.5). If `P` crashed after preparing, `h + 1` costs one extra timeout before a live member proposes a fresh
block at view 1 and becomes `s`. This is bounded and deterministic.

**Compact proposals and need-full (ADR-070).** A compact proposal is checked against the same `leaderFor`
(`:2519-2523`). A need-full is answered only by the member that proposed that `(height, view, blockHash)` and still
holds it in its open round or vote lock (`handleNeedFull`, `:2830-2856`; `fullBytesProposedHere`, `:2862-`); no leader
computation is involved, so D2 changes nothing there.

**Propose-on-commit (#155).** After committing `h − 1`, a member runs `proposeAfterCommit(h)` only if it is
`localLeader(h)` (`:1375-1381`). Under D2 that is `s`, the member that just proposed `h − 1`, so the steady state under
a backup is the same as under `F`.

## 7. Liveness

### 7.1 Steady state

Assume partial synchrony after GST and at least `threshold` honest, connected members (`threshold ≤ n − f`,
`ConsensusQuorum.java:20-23`). At any height, the views walk through all members (I3) with growing timeouts, so an
up member leads within at most `n + 1` views, as today. Once an up member `L` finalizes a fresh block at `h`,
`s(h + 1) = L`, and `L` leads every following height at view 0 until it fails or a hand-back height passes to `F`.

### 7.2 Cost of failures

| Event | Today | With this ADR |
|---|---|---|
| `F` down for `D` heights | ≥ `T` per height | one `T` at the failure, plus one `T` per hand-back height |
| Backup `s` fails while `F` is down | — (`F + 1` is the backup every height) | one `T`; the next member after `s` becomes `s` |
| `F` and the `k` members after it down | `T·(2^(k+1) − 1)` per height (capped exponent) | that cost once, then one `T` per hand-back height |
| `F` comes back | at once | at the next hand-back height (≤ `K` heights) |
| `F` flaky | ≥ `T` per height it is down | ≤ one extra view change per `K` heights |
| Recovered value whose origin proposer crashed | — | one extra `T` at the next height (§6) |

### 7.3 Partitions

A side without a quorum cannot form a NewView and cannot finalize, as today. After the partition heals, members on
the same tip compute the same leader; a member behind catches up through certified blocks (D5) first. A partition that
isolates `s` is a failure of `s` (one view change). A partition that isolates `F` at a hand-back height costs one `T`.

### 7.4 A faulty backup

The fixed mode trusts its leader for liveness and offers no censorship resistance: a proposer that produces a block
within `T` resets the followers' timers (`heightStartedAt` per height, `:1425-1427`). With `F` down, the old rule
already made `M[idx(F) + 1]` the leader of every height (§1.4), so a faulty backup already had that role. Under this
ADR the backup that holds the role is whichever member won the last view change, and it loses the role at the next
hand-back height if `F` is up. It cannot gain the role without a quorum of honest timeouts, and it cannot propose at
view 0 of a hand-back height (I5).

### 7.5 An `F` that is up but behind

An `F` that is catching up at a hand-back height cannot propose there; the height pays one `T`, and `F` gets the next
hand-back.

## 8. Governance and configuration

- **Membership changes.** Handled by D4: a key, not an index; fallback to `F` if `s` leaves.
- **Removing `F`.** Remains void (governed) and refused (admin) (D4). This ADR does not change that.
- **Changing `sequencer.proposer`.** Configuration, not governed state; changing it is a stop-all change today and
  remains one. After the change, `s` follows the chain's last proposer until the next hand-back height, when the new
  `F` takes view 0.
- **Threshold changes.** No interaction: the leader rule does not read the threshold.

## 9. Compatibility and upgrade

- **Consensus-changing:** yes. Members on different leader rules disagree on leaders after a view change. That stalls,
  it does not fork (I7), but mixed versions are not supported.
- **Upgrade:** stop every member, install the new build, start every member. No store migration, no cutover marker, no
  tool. A value prepared at `tip + 1` when the members stopped is recovered by the normal ADR-068 path; D5 makes its
  origin header acceptable whichever rule led it, and the re-proposer is chosen by the new rule on every member.
- **Unchanged:** block format and `BLOCK_VERSION`, block hash, value hash, votes, QCs, finality certificates (both
  schemes), timeouts, NewView, consensus context digest, consensus profile, genesis, stored records, REST block and
  certificate JSON, SDK, proofs, anchors.
- **Changed:** the status map (D7, new fields; `proposer` renamed in the fixed mode's status), the consensus guide and
  the operator guide.
- **New chains:** start on the new rule.

## 10. Verification

All tests are new unless stated. Expected values come from the rule as written in D2–D4 (a table computed by hand in
the test), never from `leaderFor` itself.

- **T1 Rule table.** Pure unit tests of the derivation: `h = 1`; `s = F`; `s ≠ F` at a non-hand-back height (views 0, 1,
  `n − 1`, `n`, wrap-around); a hand-back height with `s ≠ F` (views 0, 1, 2, `n`); `s ∉ M(h)`; `n = 1`; `n = 2`; an
  add that shifts indices; `K` boundaries (`K − 1`, `K`, `K + 1`, `2K`). I1, I3–I6, I10.
- **T2 Mutation tests.** Each mutant below is applied through a test-only seam and must make at least one test fail:
  (a) `s` from the finality certificate's view; (b) `s` as a stored index instead of a key; (c) no hand-back; (d)
  `F` leads every view of a hand-back height; (e) view 1 at a hand-back height walks from `F`; (f) hand-back on
  `(h − 1) mod K`; (g) `s` from node-local last installed view; (h) fallback to `M[0]` instead of `F`; (i) the
  historical leader check kept (D5); (j) the #155 hold judging with the seed parent hash instead of the parent header.
- **T3 Long outage, throughput.** In-process cluster (M0 extends `EngineCluster` to `n` members and to stopping and
  restarting one): 4 members, threshold 3, and 3 members, threshold 2. Continuous load; stop `F` at `h0` for at least
  `3K` heights. Assert: exactly one view change at `h0`, one per hand-back height, none elsewhere; every member reports
  the same `leader` at every height. Record blocks per minute healthy, with `F` down on the base commit (M0) and with
  `F` down on the new rule.
- **T4 Hand-back.** Restart `F` mid-outage. It catches up, follows `s`, and proposes at view 0 at the next hand-back
  height; no view change at that height; `s = F` afterwards. Variant: `F` behind at the hand-back height (one `T`, §7.5).
- **T5 Cascades.** Stop `s` while `F` is down (one view change, new `s`); stop `k = 2` consecutive members after `F`
  (the cost is paid once, §7.2); bring them back (no change until they win a view change or the hand-back).
- **T6 Restart, catch-up, snapshot, resync.** Restart a follower and `s` mid-outage (view state restored, same leader);
  a member that lags across a sticky period and a hand-back height catches up and then votes; a checkpoint snapshot
  restore and a resync sidecar restore compute the same `s`.
- **T7 ADR-068.** Prepared value from `s` at view 0, `s` crashes, re-proposed at view 1 by `leader(h, 1)`; finalizes;
  `s(h + 1)` is the origin proposer; one extra `T`; a re-proposal from a member that is not `leader(h, targetView)` is
  rejected.
- **T8 ADR-070 and #155.** Compact proposals from `s` are accepted, from `F` at a non-hand-back height rejected;
  need-full is answered by `s`; the hold keeps the sticky leader's next-height proposal when the parent round is open,
  and does not hold it without one (D6); propose-on-commit runs on `s`.
- **T9 Governance.** A governed removal of `s` taking effect at `h` gives `leader(h, 0) = F`; a governed add keeps `s`;
  a governed removal of `F` stays void.
- **T10 Adversarial.** A view-0 proposal from `F` at a non-hand-back height with `s ≠ F` is rejected; one from `s` at
  view 0 of a hand-back height is rejected; a view-`> 0` block without a valid NewView is refused live and in catch-up
  (existing tests stay green).
- **T11 History across the upgrade.** A store produced by the base build containing a fixed-mode view change followed
  by `F`-led blocks: a fresh member on the new build catches up from genesis (D5); a value prepared on the base build
  at `tip + 1` finalizes after the stop-all upgrade; an uncertified block or a non-member proposer is still refused.
- **T12 Idle.** With `F` down and the chain idle, no member times out; the first work after the gap is proposed by `s`
  at view 0 (or by `F` at a hand-back height).

Cluster drills (real nodes):

- **V1 DevKit cluster.** Four nodes on devnet (the `appchain-cluster` QA setup extended to four members), continuous
  load, `F` stopped for at least one hour: blocks per minute before, during and after; view changes per hand-back
  height; restart `F` and observe hand-back; restart a lagging member during the outage.
- **V2 Stop-all upgrade rehearsal.** An existing chain built on the base commit with a fixed-mode view change in its
  history is stopped, upgraded and restarted; a new member catches up from genesis.
- **V3 WAN.** The multi-VM WAN cluster with `F` down for at least two hours under the payments load: throughput against
  the healthy baseline, hand-back after `F` returns, a lagging member restarted mid-outage.

## 11. Milestones

- **M0 Harness and baseline.** Entry: this ADR accepted. Work: extend `EngineCluster` (or `ThreeMemberEngineHarness`)
  to `n` members with stop and restart of one member and a blocks-per-minute meter; run T3's outage on the base commit.
  Exit: the "today" column of §7.2 measured and recorded in this ADR.
- **M1 Rule, history check, cleanup.** Entry: M0. Work: D1–D7 in the engine, `FixedSequencerMode`, status, the
  consensus and operator guides. Exit: T1–T12 green; existing engine, catch-up, ADR-068 and ADR-070 suites green;
  I1–I10 each named by at least one test.
- **M2 DevKit drills.** Entry: M1. Exit: V1 and V2 pass; numbers recorded.
- **M3 WAN drill.** Entry: M2. Exit: V3 passes; numbers recorded; status moves to Accepted on the maintainer's call.

## 12. Consequences

- A fixed-mode chain survives a long outage of `F` at close to normal speed, and returns to `F` without operator
  action.
- `F` is the preferred leader, not the only one. Operators read `stickyLeader` to see who leads.
- Historical blocks are judged by certificates only, in every mode (D5). This removes one redundant check and one
  source of rule-version dependence.
- The engine owns the leader rule for both built-in modes; the built-in sequencer classes stop pretending to decide it.

## 13. Risks

- **R1 Mixed versions stall.** A member left on the old build after the upgrade disagrees about leaders after a view
  change. Mitigation: stop-all procedure (§9), V2.
- **R2 Hand-back delay.** On a slow chain `F` may wait hours for a hand-back height. Mitigation: none needed for
  correctness; Q1 and Q2 cover a shorter path.
- **R3 Repeated recovered values from one origin proposer.** If `s` keeps preparing at view 0 and failing to commit,
  each height pays a timeout and `s` stays sticky through ADR-068's origin header. The old rule has the same per-height
  cost with `F` in that state, so this is no worse than today; T7 covers the single case.
- **R4 Status consumers.** Tools that read the fixed mode's `proposer` status field as "the leader" must read `leader`.

## 14. Open questions

- **Q1 `K` and its form.** A constant `K = 1024` (lean), another value (256 trades ~4× the outage overhead for ~4×
  faster hand-back), or a per-chain consensus-profile setting if the maintainer treats the hand-back delay as chain
  policy. A setting would be committed in the consensus profile, not a node-local option.
- **Q2 An explicit resume.** Add later a signed `F` resume message that ends the sticky period at the next height
  (D3 option (e)), keeping the lattice as the fallback. Lean: not now; revisit after V3 if hand-back delay matters.
- **Q3 D5 scope.** Remove the historical leader check for every built-in mode (lean, because it is redundant in all of
  them and the same function serves all), or only for `fixed`.
- **Q4 SPI shape.** Make `shouldProposeNow` / `checkProposal` custom-only (default methods that fail, overridden by
  custom modes) so the built-in classes do not implement them (lean), or keep the SPI and have the built-in classes
  fail if called. Both remove the stale "only `F` proposes" answer.
- **Q5 Rotating.** Confirm that `rotating` stays per-height (D8).

## 15. Related findings (out of scope)

- `RotatingSequencerMode`'s L1-window rule is not used by the engine; its `status()` reports a `currentProposer` from
  the window rule that can differ from the engine's `leader` (`framework/cardano/.../RotatingSequencerMode.java:86-93`,
  `:884-898`). `AppLedgerOperatingProfile` rejects `rotating` in the standalone profile citing the L1 slot clock
  (`api/AppLedgerOperatingProfile.java:54-56`), although the engine's rotating rule does not read L1.
- `sequencer.mode` and `sequencer.proposer` are not in the consensus profile or the consensus context digest, so a
  member configured with a different `F` is not refused at startup; it disagrees on leaders (a stall, not a fork).
  Binding them into the consensus profile is a separate change.
- The anchor leader is a separate fixed role (`docs/APP_CHAIN_CONSENSUS_GUIDE.md` §6.4). If it runs on the same node
  as `F`, anchoring stops while `F` is down; this ADR does not change that.

## Revision history

- r1 (2026-12-12): initial version.
