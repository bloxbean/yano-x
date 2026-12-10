# WAN run 8 plan: ADR-069 V2, early announcement and member pre-execution (M3)

Status: **plan only. Nothing is built for the run, deployed or started.** The run needs the user's go-ahead, the VM
control master and the build decision under "Build". Run 7 (`../wan-run7/PLAN.md`, V1) comes first: M3's entry
condition is V1 with zero divergence in its qualification phase.

V2 (ADR-069 §9.2) measures M3 against M2: under `block.speculation=full` the leader announces N+1 before N commits
(after a durable publication record), and `full` members pre-execute it on their own prepared N and vote with that
execution once N commits, if its bytes and parent are exactly the serial inputs.

## The shadow rule (user's rule, binding)

**No throughput phase enables any shadow mode**: neither `block.speculation=shadow` (on any node) nor the ADR-067
block executor's shadow mode. `shadow` runs only in the qualification phase **Q3**, reported apart and never in a
throughput table, a ratio or a "last good step".

## Build

| | |
|---|---|
| Code | `feat/adr-069-m3` (local, not pushed), on `feat/adr-069-m2` (#176). Yano `0.1.0-pre22` |
| ZIP | `./gradlew :distribution:jvm:build verifyYanoXJvmDistribution -PyanoVersion=0.1.0-pre22`; sha256 in `zip.sha256` |
| Settings under test | `block.speculation` per node: `leader` (control) or `full`, with **one serial member per chain on `leader`** in every `full` phase (D10, Q6); `block.propose-on-commit=true`, `block.min-interval-ms=250` everywhere |

As in run 7, V2 is built from an integration branch with the parallel-exec line, so run 6's `PARALLEL_THREADS` hold
in every phase; the lane, for both the leader's build and the members' pre-execution, takes the plain serial path
and never the ADR-067 block executor (an explicit switch with its test on that branch).

## Pre-flight

1. **Backward-skew bound.** `full` refuses to start on a chain whose consensus profile sets
   `block-time.max-backward-skew-ms` above 0 (Q2). Record each chain's `blockMaxBackwardSkewMs` in `STATUS.md`; a
   chain with a bound runs only the `leader` control and is reported as such.
2. **Serial verifier.** In each `full` phase exactly the nodes in the table below run `leader`. Before the first
   step, every node's status `sequencer.speculation.mode` is recorded; `deploy8.sh` and `restart8.sh` refuse a
   `full` phase with no `leader` node.
3. **No outstanding records before a downgrade.** Before moving a node from `full` to `leader` (or to `off`, or to
   another build), its status `sequencer.speculation.publicationRecords` is `[]` (D6a rule 8); after the final stop,
   `appchain cutover downgrade-check --store <store>` exits 0 on every proposer.

## Layout (as run 7, new identities)

| Chain | Nodes | Proposer, threshold | Serial member (`leader` in `full` phases) | Ingress | Seed salt |
|---|---|---|---|---|---|
| `wan-vmprop3-8` | `c`, `d` (VM), `a` (laptop) | `c`, 2 | `a` | `d` | `0xe6` |
| `wan-vmprop5-8` | `c`, `d`, `e` (VM), `a`, `b` (laptop) | `c`, 3 | `a` | `d`, `e` | `0xe7` |
| `orders3-8` (ordered log) | `a`, `c`, `d` | `c`, 2 | `a` | VM | `0xe8` |

Everything else (ports, heap, pools, block limits, senders, drain rule, DevKit) as run 7, under VM root
`/home/app/yano-x/m4a-wan8` and laptop data `/Volumes/data2/yano-try/wan8/`.

## Harness changes (copy run 7's, then patch)

1. `wan-cluster-pilot.sh`: the speculation flag per node: `SPECULATION` for every node, overridden by
   `SPECULATION_PROPOSER` on the proposer and by `SPECULATION_SERIAL` on the nodes listed in `SERIAL_NODES`
   (`full`: `SPECULATION=full SERIAL_NODES=a`; Q3: `SPECULATION=shadow SPECULATION_PROPOSER=full SERIAL_NODES=a`).
2. `deploy8.sh` / `restart8.sh` (this directory): run 7's scripts with the per-node values; they refuse `shadow`
   outside Q3 and refuse `full` without a `leader` node in `SERIAL_NODES`.
3. `analyze8.py` (from `analyze7.py`), per step and node, from `sequencer.speculation`: `announced`,
   `announceRefused{reason}`, `published`, `discarded{record-*}` (D6a rule 5: an announced block that could not be
   published, each a lost view), `held.hit` / `held.miss`, `preExecution.{attempts, built, hit, miss, none,
   mismatch, barrier{reason}, execMs}`, `votes.buffered` / `votes.replayed`, `rootMismatches`,
   `serialVerifierAlerts`, `divergence`, `tripped`, and the member split `member.validationMs` /
   `member.executionMs` on `d`.
4. `bd8vm.sh` / `wan-block-breakdown.py`: per block on `c`, the `Announced speculative app block early` line (the
   early send) and the `Proposed the recorded speculative block` line (its publication at N's commit); on `d`, the
   prepare time of a block relative to its parent's commit, split into validation and (cached or serial) execution.

## Matrix

| Phase | Kind | `c` (proposer) | other members | serial member | Steps |
|---|---|---|---|---|---|
| `leader` | throughput, control | `leader` | `leader` | `leader` | step-up to failure, then 300 s sustained |
| `full` | throughput | `full` | `full` | `leader` | step-up to failure, then 300 s sustained, and 300 s at the `leader` sustained rate |
| `leaderb` | throughput, bracket | `leader` | `leader` | `leader` | one 90 s step at `leader`'s last good rate |
| `Q3` | **qualification, not throughput** | `full` | `shadow` | `leader` | one 400/s warm-up, 300 s at 0.8 × the `leader` sustained rate, one 90 s step at `full`'s last good rate |

Order on each payments chain: `leader` → `Q3` → `full` → `leaderb`, each by restart with parity recorded. Q3 runs
before `full` so a member divergence (a `shadow` member's pre-execution differing from its serial execution) or a
serial-verifier alert stops the run before the `full` phase.

- Step-up, sustained and warm-up rules as run 7; `leader` rates from run 7's `leader` knee downward, `full`
  continuing upward until failure.
- **Gateway chain, barred rate:** one `full` step on `wan-vmprop3-8` with run 6's deposit trickle; report the
  leader's `barrier{...}` and the members' `preExecution.barrier{...}` against `attempts`, for that step and for a
  step without deposits.
- **Ordered log:** `orders3-8` per phase `leader`, `full`, `leaderb`: 30 s and 90 s at 3,000/s, then 90 s at 4,000,
  5,000 and 6,000/s until finalized < 90 % or the pool saturates. Q3 runs once at 3,000/s, qualification only.
- **A member restart while it holds a pre-executed block** (T12 on the WAN): during the `full` sustained step on
  `wan-vmprop5-8`, restart `d` once (stop, start, catch up); report the step separately.
- JFR on `c` and `d` together during each throughput sustained step; record the lane thread `app-chain-exec-<chain>`
  on both (the leader's build on `c`, the members' pre-execution on `d`).

## Pass criteria (§9.2 V2)

- **Q3:** `divergence = 0`, `tripped = ""` and `serialVerifierAlerts = 0` on every node, with
  `preExecution.hit > 0` on the `shadow` members; every audit `FINAL`. One divergence or alert stops the run: keep
  the logs and status, do not start `full`.
- **Throughput:** the cache hit rate `preExecution.hit / (hit + miss + none + mismatch)` on the `full` members is at
  least 90 % of the blocks the leader's barrier lets through (plain blocks); `preExecution.mismatch = 0`;
  `serialVerifierAlerts = 0`. The gain of `full` over `leader` and `leaderb` is reported; there is no fixed
  threshold.
- All audits `FINAL`; drops only `pool_soft_limit`; one height, root and block hash on every node at every restart;
  no mismatch, fork or equivocation line; view changes counted, and every `discarded{record-*}` explained.
- At the end of each phase, `publicationRecords` is `[]` on `c`; `downgrade-check` exits 0 after the final stop.

## Report

The throughput section compares `leader`, `full` and `leaderb` only: last good step; sustained finalized/s at run
7's knee and at the new knee; p50 and p95; 429s; the cycle breakdown (B on the leader's lane; P split into the
members' validation and execution, with the execution share served from the cache; R; the overlap); the early-send
lead (announcement to N's commit); lane CPU on `c` and `d`; lane wait; held hits; buffered and replayed votes; the
announcements that could not be published (each a view); the barred rates. V3 (§9.2) reads the same data at the
`full` knee: the median of (cycle - max(B, P)) against the median cycle.

The **qualification** section, apart, reports Q3 per chain: blocks, pre-execution hits, divergence, alerts, trips,
barrier reasons and the restarts' parity. No Q3 figure appears in the throughput section.

## Before starting (needs the user)

1. Run 7 reported, with zero divergence in its Q.
2. The integration branch, its lane serial switch with its test, and the ZIP built and verified.
3. VM access (`~/.ssh/cm/bvm8`) and the go-ahead to deploy under `/home/app/yano-x/m4a-wan8`; check free disk.
4. Laptop load low; run 7's nodes stopped.

## Evidence

`/Users/satya/work/bloxbean/yano-x-drill-evidence/m4a/wan-cluster/run8/` as run 7, and an "Eighth run" section in
`WAN_CLUSTER_PILOT.md`, with the Q3 section apart.
