# WAN run 7 plan: ADR-069 V1, leader speculation (M2)

Status: **plan only. Nothing is built for the run, deployed or started.** The run needs the user's go-ahead, the VM
control master and the build decision under "Build".

V1 (ADR-069 §9.2) measures M2: the leader builds N+1 on its execution lane while N is voted, and publishes it at N's
commit when it is still exact. Members are unchanged. V2, M3's `full` phase, is planned in `../wan-run8/PLAN.md` and
runs after this run.

## The shadow rule (user's rule, binding)

**No throughput phase enables any shadow mode**: neither `block.speculation=shadow` nor the ADR-067 block executor's
shadow mode. A shadow mode executes every block twice and would bias every throughput number.

`shadow` runs only in its own **qualification phase Q**, reported in its own section and never in a throughput table,
a ratio or a "last good step". Q answers one question: does the lane ever diverge from serial execution?

ADR-069 §9.2 lists `shadow` among V1's phases; this plan moves it into Q and keeps it out of the comparison. §8's
order (shadow on all nodes before leader) still holds: Q runs before the `leader` phase on every chain.

## Build

| | |
|---|---|
| Code | `feat/adr-069-m2` (local, not pushed), on `feat/adr-069-m1` (#175). Yano `0.1.0-pre22` |
| ZIP | `./gradlew :distribution:jvm:build verifyYanoXJvmDistribution -PyanoVersion=0.1.0-pre22`; record its sha256 in `zip.sha256` |
| Settings under test | `yano.app-chain.block.speculation` = `off`, `shadow` (Q only) or `leader` (node-local, restart-required); `block.propose-on-commit=true` and `block.min-interval-ms=250` in every phase (run 6's `on250`, which speculation needs to overlap anything, D2) |

**Prerequisite: the V1 integration branch (decided).** V1 is built from an integration branch that the coordinator
creates: `feat/adr-069-m2` plus the parallel-exec line (#168, #169, #170, #172), so V1 keeps run 6's
`PARALLEL_THREADS` (8 on 3 nodes; 5 on the VM, 4 on the laptop on 5 nodes) in every phase, as §9.2 assumes. On that
branch the speculative lane needs an **explicit serial switch, with a test**: the lane's execution passes the plain
serial path (`ExecutionPath.SERIAL` or equivalent) and never engages the ADR-067 block executor, while
engine-thread executions keep the configured executor mode. Record the branch head and the ZIP's sha256 in
`STATUS.md` before the first deployment.

The ADR-067 executor mode (`execution.parallel.mode`) is `off` or `on` in every throughput phase, the same in `off`,
`leader` and `offb`, and **never `shadow`** outside Q; `deploy7.sh` and `restart7.sh` refuse it.

## Pre-flight: the backward-skew bound

Record each chain's consensus profile `blockMaxBackwardSkewMs` (status `consensusProfile`) in `STATUS.md`. Under
`leader`, a speculative child is discarded when its timestamp is more than **half** that bound old at publication
(Q2). With a small bound, for example 1,000 ms, the age-out discards most children at run-6 cycle times (a 0.8-2 s
cycle stamps the child at the start of the parent's prepare), so the `leader` phase measures little speculation.
Say so in the report when it applies, and report `discarded{age-out}` against `built` for every step.

## Layout (as run 6, new identities)

| Chain | Nodes | Proposer, threshold | Ingress | Seed salt |
|---|---|---|---|---|
| `wan-vmprop3-7` | `c`, `d` (VM), `a` (laptop) | `c`, 2 | `d` | `0xd6` |
| `wan-vmprop5-7` | `c`, `d`, `e` (VM), `a`, `b` (laptop) | `c`, 3 | `d`, `e` | `0xd7` |
| `orders3-7` (ordered log) | `a`, `c`, `d` | `c`, 2 | VM | `0xd8` |

Ports, `-Xmx2g`, `GC_LOG=1`, pool 10,000, at most 5,000 messages a block, 100 senders, `LG_CONC=128`, VM-only
ingress and the drain rule (ingress nodes and `c`) as run 6. VM root `/home/app/yano-x/m4a-wan7`, control master
`~/.ssh/cm/bvm7`, laptop data `/Volumes/data2/yano-try/wan7/`. The current Yaci DevKit, not reset.

## Harness changes (copy run 6's, then patch)

Copy `qa/harness/asset-gateway/wan-run6/*` and `qa/harness/asset-gateway/wan-cluster-pilot.sh` from the local branch
`perf/m4a-wan-cluster-run6` (`0f9cc2f71`) to `/Volumes/data2/yano-try/wan7/` (`*6*` names become `*7*`, `wan6` paths
`wan7`). Then:

1. `wan-cluster-pilot.sh`, next to the `propose-on-commit` line (run 6: line 288):
   `[ -n "${SPECULATION:-}" ] && echo "-D$1.block.speculation=$SPECULATION"`.
2. `deploy7.sh` and `restart7.sh` (in this directory) take the speculation value as a sixth argument and grep it with
   the other settings, so each phase's arguments are checked before its first step. Both refuse `shadow` (for
   `block.speculation`, and `PARALLEL_MODE=shadow` for `execution.parallel.mode`) outside phase Q. If the harness
   passes the executor mode under another variable, map it to `PARALLEL_MODE` there.
3. `pstat` already saves every node's `/status` per step; the speculation counters are in
   `sequencer.speculation`. Add to `analyze6.py` (as `analyze7.py`) per step and phase, from the before/after status
   pair: `attempts`, `built`, `hits`, `published`, `divergence`, `barrier{reason}`, `discarded{reason}`,
   `laneExecMs`, `laneWaitMs`, and the member split `member.validationMs` / `member.executionMs` /
   `member.proposalsJudged` on `d`. `discarded{age-out}` is reported per step beside `built` (see the pre-flight).
4. `bd7vm.sh` / `wan-block-breakdown.py`: on `c`, the `Published speculative app block` line gives per block the
   build's start (`startedMsAgo` before publication), `laneExecMs` and `laneWaitMs`. With speculation, "build" is no
   longer between the timestamp and the `Proposed` line: report B as `laneExecMs`, the overlap as
   `min(B, the parent's prepareQuorum + commit)`, and the serial remainder as before.

## Matrix

| Phase | Kind | `SPECULATION` | Steps |
|---|---|---|---|
| `Q` | **qualification, not throughput** | `shadow` | one 400/s warm-up, 300 s at 0.8 × run 6's `on250` sustained rate, then one 90 s step at run 6's `on250` last good step |
| `off` | throughput, control | `off` | step-up to failure, then 300 s sustained |
| `leader` | throughput | `leader` | step-up to failure, then 300 s sustained, and 300 s at the `off` sustained rate |
| `offb` | throughput, bracket | `off` | one 90 s step at `off`'s last good rate |

Order on each payments chain: `Q` → `off` → `leader` → `offb`, each by restart (`restart7.sh`), parity recorded at
every restart. Q runs first so a divergence stops the run before any `leader` phase (§8), and its state growth lands
before the control.

- Step-up rule, rates and sustained rule as run 6: 90 s steps; a step fails when finalized/s < 90 % of offered or the
  drain takes more than 30 s; one halfway step; first step after each restart is a 400/s warm-up, left out.
  `off` rates from run 6's `on250`: 800 1000 1200 1400 1600 1800 2000 2400; `leader` continues 2800 3200 3600 4000
  until failure. Sustained: 0.95 × the highest step with ≥ 98 % finalized and no 429, rounded down to 20; and on
  `leader` also at the `off` sustained rate.
- **Gateway chain, barred rate (Q4):** during one `leader` step on `wan-vmprop3-7`, run the deposit trickle of run 6's
  gateway drill (`m4-deposits.sh`, one deposit every 5 s). Report `barrier{observation-inputs, effects,
  observation-records, system-work}` against `attempts` for that step and for a step without deposits.
- **Ordered log:** `orders3-7` per phase `Q`, `off`, `leader`, `offb`: 30 s and 90 s at 3,000/s, then 90 s at
  4,000, 5,000, 6,000/s until finalized < 90 % or the pool saturates. Q's numbers again are qualification only.
- JFR on `c` and `d` together during each throughput sustained step (`jfr7.sh`, with `jdk.CPUTimeSample` as run 6's
  ruling asks); record the lane thread `app-chain-exec-<chain>` beside the engine thread.

## Pass criteria (§9.2 V1)

- **Q:** `divergence = 0` and `tripped = ""` on every node of every chain, with `hits > 0`; every audit `FINAL`. One
  divergence stops the run: keep the node's logs and status, do not start `leader`.
- **Throughput:** `leader`'s last good step ≥ ×1.25 against **both** `off` and `offb` on each payments chain.
- All audits `FINAL`; drops only `pool_soft_limit`; one height, root and block hash on every node at every restart;
  no mismatch, fork or equivocation line; view changes counted.
- At the end of each phase, `sequencer.speculation.publicationRecords` is `[]` on `c`, and
  `appchain cutover downgrade-check --store <c's store>` exits 0 after the final stop.

## Report

The throughput section compares `off`, `leader` and `offb` only: last good step; sustained finalized/s at run 6's
1,140 (3 nodes) / 960 (5 nodes) and at the new knee; p50 and p95; 429s; the cycle breakdown (B on the lane, P split
into the members' validation and execution, R, and the overlap); engine and lane CPU; lane wait; the barred rate by
reason on the gateway chain. Gains against run 6 and against this run's control, because state size drifts across
phases (run-6 problem 2).

The **qualification** section, apart, reports Q per chain: blocks, hits, divergence, trips, barrier and discard
reasons, and the restarts' parity. No Q figure appears in the throughput section.

## Before starting (needs the user)

1. The integration branch above, its lane serial switch with its test, and the ZIP built and verified.
2. VM access: `ssh -fN -o ControlMaster=yes -o ControlPath=~/.ssh/cm/bvm7 -o ControlPersist=yes benchmark-vm`.
3. Go-ahead to deploy under `/home/app/yano-x/m4a-wan7` (new directory; nothing else on the VM is touched); check the
   VM's free disk first.
4. Laptop load low; run 6's nodes stopped.

## Commands (sketch; one foreground command under 10 minutes)

```bash
W=/Volumes/data2/yano-try/wan7; cd $W
source env-vmprop3.sh && bash $H vm-setup > console/vm-setup.log 2>&1
# Q: qualification (shadow), then the throughput phases
caffeinate -dimsu bash deploy7.sh vmprop3 Q 8 true 250 shadow > console/vmprop3-deploy.log 2>&1
caffeinate -dimsu bash step7.sh vmprop3 Q 400 >> console/vmprop3-Q.log 2>&1
nohup caffeinate -dimsu bash sustain7.sh vmprop3 Q <0.8 x run-6 on250 sustained> 300 > console/vmprop3-Q-sustain.log 2>&1 &
caffeinate -dimsu bash restart7.sh vmprop3 Q off 8 true 250 off > console/vmprop3-restart-off.log 2>&1
#   steps 400 (warm-up) 800 1000 ... until FAILED; sustained; bd7vm.sh vmprop3 off ...
caffeinate -dimsu bash restart7.sh vmprop3 off leader 8 true 250 leader > console/vmprop3-restart-leader.log 2>&1
#   steps 400 (warm-up) 800 1000 ... until FAILED; sustained (knee and off's rate); deposit trickle step; bd7vm.sh ...
caffeinate -dimsu bash restart7.sh vmprop3 leader offb 8 true 250 off > console/vmprop3-restart-offb.log 2>&1
#   one step at off's last good rate; stop; downgrade-check on c's store; evidence7.sh vmprop3
# 5 nodes: the same with PARALLEL_THREADS 5 (VM) / 4 (laptop: PARALLEL_THREADS_A=4 PARALLEL_THREADS_B=4)
# ordered log: orders-run7.sh with SPECULATION exported per phase (Q shadow, off, leader, offb off)
```

## Evidence

`/Users/satya/work/bloxbean/yano-x-drill-evidence/m4a/wan-cluster/run7/` (as run 6: pilot data per phase, node logs
gzipped, arguments with signing and API keys redacted, GC logs, parity, JFR), the console logs and scripts,
`zip.sha256`, and a "Seventh run" section in `WAN_CLUSTER_PILOT.md`, with the Q section apart.
