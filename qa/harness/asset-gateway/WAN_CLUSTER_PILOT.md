# The WAN cluster pilot (ADR-059 M4a)

`wan-cluster-pilot.sh` repeats the DevKit throughput pilot ([`DEVKIT_THROUGHPUT_PILOT.md`](DEVKIT_THROUGHPUT_PILOT.md))
on five members at two sites: two on this laptop and three on a remote VM. It is for QA only; every key is a fixed
public devnet key. It records three runs. The first (2026-12-02/03, build `01d26e3d1`) measured only
`member-retention`. The second (2026-12-03, build `96c765719`, see "Second run") repeated it on the integrated
build and added `published`, the VM-only comparison and an ordered-log baseline. **The second run moved the knee from
about 75/s to about 250/s**, and its sections supersede the first run's conclusions where they differ. The third
(2026-12-03, build `d836deec6`, see "Third run") measured PRs #134, #135 and #136: `member-retention` now holds
250/s and 200/s for 6 minutes without losing a payment, and spread ordered-log ingress is no longer capped at about
700/s. The fourth (2026-12-07/08, build `d16270f80`, see "Fourth run") finished `published`, repeated the 2026-11-25
cluster-B ordered-log steps, checked #134 and #136 under controlled conditions, measured payments with the proposer
on the VM (about 380/s) and looked for the cause of the latency bursts (block size, not GC or compaction).

## Summary (first run)

- **Sustained throughput: 74.7 payments/s for 6 minutes** (27,000 payments, every sampled payment `ACCEPTED`), with
  submit-to-final p50 4.5–4.6 s, p95 6.8–7.2 s and max 9.5–10.5 s. The same from both ingress nodes (laptop `b`, VM
  `d`). **The knee is about 75/s**, half of the laptop-only pilot's 150/s. At 50/s the block interval is already
  2.0 s and p50 2.6–2.7 s (laptop-only: 1.0 s and 1.0 s). At 100/s the backlog grows (p95 40–48 s). At 150/s blocks
  of 4,948 messages take 15 s each and the leader moves to the VM nodes, but **no payment was lost**.
- **"Stale sender-seq" drops: zero at every rate, including 100, 125 and 150/s**, on all five nodes. No `pool_full`,
  `bad_auth` or `not_member` drops either. In the laptop-only pilot, 5,844 payments were lost beyond the knee and 1
  below it (fixed by PR #131 and PR #114 on this build).
- **Why the block interval is 3.3 s at 75/s** (per-block breakdown below): about 45% is per-message execution done
  twice in series (on the proposer, then on the VM members that form the certificate); about 25% is the VM-to-laptop
  return path, which carries every relayed payment and queues the consensus votes behind it; about 15% is WAN transit;
  and about 15% is the wait from one commit to the next block. The laptop was very busy (1-minute load p50 29.5,
  max 142, on 16 cores), and that inflates the proposer's share.
- **Deposits**: L1 block to credited p50 5.9 s (p95 7.1 s); laptop-only 4.8 s. **Withdrawals**: reservation to `PAID`
  p50 71 s (28–214 s); laptop-only 26.7 s. The settlement owner is on the VM; 2 of its 12 `Settle` submissions missed
  their deadline and were rebuilt, and the vault's withdrawals queue behind them.
- **The WAN link itself is the first constraint.** From the VM to the laptop, one TCP flow sustains only about
  100–125 KB/s after its first few MB (the other way about 6 MB/s). With every node relaying every payment to every
  peer (ADR-060), one shared SSH connection for all node links stalled blocks for 5–13 s even at 50/s. The run uses
  one SSH connection per cross-site node pair (12 connections), which brought 50/s from p50 11 s to 2.7 s.

## What was run

| | |
|---|---|
| Build | Branch `perf/m4a-wan-cluster` at `01d26e3d1`: PR #130 (`feat/m4a-integ` `1da7024a2`) + PR #131 (`fix/local-submission-order` at `b6926efc1`, the head when the run started) + PR #114 (`perf/appmsg-gossip-throughput` `1c0e7bda7`, which contains PR #112), with the merge notes in the merge commit and two follow-up commits (gateway validators kept on julc pre20; two CBOR test fixtures). Every step below ran on this one build |
| ZIP | `yano-x-jvm-0.1.0-pre6.zip`, sha256 `a8150fd0d214fd34eb89ae0c0b2ff920188703fa9778aa7afc26af7cc4f07aa1`, built with `-PyanoVersion=0.1.0-pre23-gossip-SNAPSHOT -PyanoJvmDist=…/yano-0.1.0-pre23-gossip.zip -PuseMavenLocal=true` (Yaci `0.5.0-pre18-gossip-31cf9ff-SNAPSHOT`) |
| Load tool | `GatewayDevnet tp …` from this commit (adds `GW_TP_SENDER_OFFSET` and members D, E), report `throughput-pilot-report.py`, per-block breakdown `wan-block-breakdown.py` |
| Laptop | Apple M4 Max (16 cores), 128 GB, OpenJDK 25.0.2. Nodes `a`, `b`, DevKit and the local generator, beside a GitHub Actions runner job, IntelliJ and about 20 other JVMs: **1-minute load average p50 29.5, max 141.7** during the run (laptop-only pilot: 6–14). Nodes `-Xmx4g` |
| VM | `benchmark-vm`: 32 vCPU QEMU generic CPU, 62 GB (about 19 GB available), Corretto 25.0.5. Nodes `c`, `d`, `e` and the remote generator, under `/home/app/yano-x/m4a-wan/`; load average 7–10. Nodes `-Xmx3g` |
| Network | Laptop to VM through the jump host: RTT 330–440 ms (HTTP through the tunnel 0.35–0.44 s). VM to laptop, one TCP flow: about 6 MB/s for the first few MB, then about 100–125 KB/s; three parallel flows together about 1 MB/s. Laptop to VM: about 6 MB/s. Clocks within about 0.1 s (VM log times are UTC+1) |
| Tunnels | One SSH connection per cross-site node pair and direction (12): laptop node m dials VM node n on laptop port 13891+…, VM node n dials laptop node m on VM port 23870+…; one more for HTTP, DevKit's N2N (VM port 13890) and Yaci Store (VM port 7591). Not the shared control master: its VM-to-laptop throughput had dropped to about 100 KB/s |
| L1 | Yaci DevKit on the laptop (`bloxbean/yaci-cli:0.12.0`), 1 s slots, one block a second; the VM nodes started from a copy of node `a`'s synced L1 store |
| Chain | `wan-retention-1`: 5 members, **threshold 3**, proposer `a`. Block interval 1,000 ms, at most 5,000 messages a block. Script anchor v2 every block, anchor leader `a` (threshold co-signing). Stability depth 4. Dedicated ADA and USDM vaults (julc shards). `member-retention`, receipts 365 days. Roles: `a` proposes and anchors, `b` relays exits and takes the laptop half of the load, `c` owns settlement, `d` takes the VM half, `e` is a member |
| Load | Two generators at once, each at half the rate with 50 disjoint senders (`GW_TP_SENDER_OFFSET`): one on the laptop to `b`, one on the VM to `d`; receipts followed on the ingress node. 1,000 accounts, 100 funded senders, amount 1, ADA and USDM alternately, as in the laptop pilot |

```bash
H=qa/harness/asset-gateway/wan-cluster-pilot.sh
export CONFIG=retention DIST=<unpacked yano-x-jvm> RUN=<dir> GW=<gw launcher> VM_CP=<a control master>
$H vm-setup                       # the distribution and the tool to the VM, once per build
$H start && $H prepare && $H sample-start
$H ramp 50 75 100 125 150         # STEP_S=90
SUSTAIN_S=360 $H sustain 75
$H deposits; WD_LABEL=idle $H withdrawals
$H sample-stop; $H collect; $H stop; $H tunnels-down
PILOT_NODES="a b c d e gen gen-vm" PILOT_MEMBERS="b c d e" python3 qa/harness/asset-gateway/throughput-pilot-report.py $RUN
python3 qa/harness/asset-gateway/wan-block-breakdown.py $RUN ramp-50 ramp-75 ramp-100 ramp-150 sustain-75
```

The ramp was stopped after 150/s: the chain had degraded from 100/s on, and the remaining steps (175–250/s) would
only have lengthened the drain.

## Results, side by side with the laptop-only pilot

### 1. Payment throughput and submit-to-final latency

"Laptop" is the laptop-only pilot's (A) `retention` column (one machine, 3 members, threshold 2, PR #130 build
without #112/#114/#131). Ingress `b` is on the laptop, `d` on the VM; latency is measured by each site's own
generator.

| Offered | WAN finalized/s | WAN block interval | WAN p50 / p95 / max, ingress `b` | WAN p50 / p95 / max, ingress `d` | Laptop finalized/s | Laptop interval | Laptop p50 / p95 / max |
|---|---|---|---|---|---|---|---|
| 50 | 49.5 | 2.05 s | 2.7 / 4.0 / 5.5 | 2.6 / 3.9 / 5.3 | 48.8 | 0.99 s | 1.0 / 1.4 / 1.6 |
| 75 | 73.5 | 3.67 s | 5.4 / 7.8 / 9.5 | 4.7 / 7.5 / 9.2 | — | — | — |
| 100 | 72.6 (backlog) | 8.28 s | 25.1 / 47.7 / 50.9 | 18.7 / 39.4 / 44.1 | 99.8 | 1.12 s | 1.4 / 4.3 / 5.9 |
| 125 | 116.0 (backlog drain) | 16.9 s | 50.1 / 76.5 / 82.8 | 42.6 / 65.1 / 72.6 | 124.1 | 1.17 s | 1.5 / 3.2 / 4.6 |
| 150 | 97.0 | 14.8 s, blocks up to 4,948 | 67.3 / 133.9 / 138.7 | 57.1 / 132.9 / 141.5 | 149.2 | 1.82 s | 2.5 / 5.0 / 7.0 |
| **Sustained** | **74.7** at 75 for 360 s (27,000) | 3.27 s | **4.5 / 6.8 / 9.5** | **4.6 / 7.2 / 10.5** | **149.8** at 150 for 360 s | 2.05 s | 2.9 / 6.5 / 8.8 |

- Every sampled payment was `ACCEPTED` in every step (900–3,856 samples a step); every submission was answered 202.
- The REST call took p95 5–49 ms on `b` and 5–36 ms on `d`. Neither generator was ever back-pressured.
- At 100/s and above, view changes moved the leader to `c` or `d` for the largest blocks; at 75/s and below `a`
  proposed all but one or two blocks per step.

### 2. Drops (gossip counters and stale sender-seq)

| Step | "dropped: stale sender-seq" lines, a/b/c/d/e | `yano_appchain_messages_dropped_total` (pool_full, stale_seq, bad_auth, not_member) |
|---|---|---|
| 50, 75 (below the knee) | 0 / 0 / 0 / 0 / 0 | 0 on every node |
| 100, 125, 150 (above) | 0 / 0 / 0 / 0 / 0 | 0 on every node |
| sustained 75 | 0 / 0 / 0 / 0 / 0 | 0 on every node |

Each node had 4 app peers throughout. Proposals that "replay an already-finalized message identity" were still logged
and rejected, mostly a late leader's proposal for a height that another view had already committed; they caused
view changes but no loss.

### 3. Deposits (20, ADA and USDM)

| | WAN p50 / p95 / max | Laptop (A) p50 / p95 / max |
|---|---|---|
| Submit to L1 block | 0.8 / 1.2 / 1.7 s | 0.3 / 1.0 / 1.0 s |
| L1 block to credited | **5.9 / 7.1 / 7.5 s** | 4.8 / 5.4 / 6.1 s |
| Submit to credited | 6.7 / 7.7 / 8.3 s | 5.0 / 6.3 / 6.4 s |

All 20 were `CREDITED`. The extra second is the observation's block: the members observe the deposit at depth 4,
then the observation waits for an app block (about 2 s apart when idle on this cluster).

### 4. Withdrawals (10, ADA and USDM alternately, 15 s apart, idle chain)

| Stage, p50 / max | WAN | Laptop (A) idle |
|---|---|---|
| Reservation to the covering anchor confirmed | 6.1 / 11.1 s | 4.8 / 10.0 s |
| Anchor confirmed to `Settle` in an L1 block | 59.0 / 197.0 s | 15.9 / 19.9 s |
| **Reservation to `Settle` on L1** | **64.0 / 208.0 s** (min 22.0) | 21.5 / 21.9 s |
| `Settle` to `PAID` seen | 6.2 / 7.3 s | 5.2 / 5.9 s |
| Reservation to `PAID` | 71.3 / 213.5 s | 26.7 / 27.7 s |

All 10 were `PAID`. Anchors came every 10.0 s (p50, 2 blocks each), as in the laptop pilot. The difference is the
owner `c` on the VM: it submitted 12 `Settle` transactions for the 10 withdrawals, and 2 were not confirmed by their
deadline (`asset settlement batch failed: settlement transaction not confirmed by its deadline`), so each was
rebuilt about 30 s later, and the vault's later withdrawals waited behind them. The owner also waits about 7–12 s
after each submission before it sees the confirmation (its L1 view comes over the tunnel). Not investigated further.

### 5. Resources

| Node | CPU at 50 / 75 / 100 / 150 per s (cores) | Sustained 75: cores, heap max, RSS max |
|---|---|---|
| a (laptop, proposer) | 0.23 / 0.30 / 0.31 / 0.38 | 0.28, about 0.3–0.7 GB, 1.2 GB |
| b (laptop, ingress) | 0.36 / 0.47 / 0.77 / 0.77 | not reliable (below), up to 3.0 GB heap |
| c, e (VM members) | 0.34 / 0.36 / 0.43 / 0.41 | 0.76, 0.35 GB, 1.4 GB |
| d (VM, ingress) | 0.74 / 0.76 / 1.57 / 2.19 | 2.22, 0.57 GB, 1.9 GB |
| generators (laptop / VM) | 0.12–0.21 / 0.16–0.41 | 0.12 (VM) |

- Per 1,000 sustained payments: VM members about 8.7 CPU-s; `d` (members' work plus admission of half the load)
  about 25 CPU-s. The QEMU CPU makes the same work cost more CPU there than on the laptop.
- The laptop sampler is unreliable under the laptop's load: `jcmd GC.heap_info` sometimes took minutes, so some
  rows carry the loop's start time instead of the measurement time. The ramp-step figures above come from samples
  that bracket each step; the sustained-run figure for `b` is left out.
- App-chain disk after the run (about 70,000 payments): 2.4 GB per laptop node, 2.5 GB per VM node.

## Why latency climbs at 75/s: the per-block breakdown

`wan-block-breakdown.py` reads, for every block of a step, the certified block (proposer, view, certificate
signers) and every node's `Proposed`/`Prepared`/`App block committed` lines. "Proposer execution" is the block's
timestamp to the proposer's `Proposed` line; a member's execution is its `Prepared` time after the proposal (less
175 ms of one-way transit for a VM member). The certificate is complete when the proposer logs the commit.

| | 50/s | 75/s | sustained 75/s | 100/s | 150/s |
|---|---|---|---|---|---|
| Proposer (site) | a (laptop) 46 of 47 | a 26 of 27 | a 111 of 113 | a 8, d 2, c 1 | d 3, a 2, c 2 |
| Messages per block, p50 | 100 | 292 | 231 | 662 | 760 (to 4,948) |
| Wait, previous commit to the next block | 0.44 s | 0.62 s | 0.54 s | 0.72 s | — |
| Proposer execution, p50 | 0.25 s | 0.82 s | 0.58 s | 3.6 s | 7.4 s |
| VM members `Prepared` after the proposal | 0.55 s | 0.96 s | 1.00 s | 1.9 s | 1.9 s |
| VM members committed after the proposal | 0.60 s | 1.03 s | 1.10 s | 1.8 s | 2.1 s |
| **Proposer committed after the proposal** | 1.30 s | 2.19 s | 2.12 s | 4.0 s | 4.9 s |
| Certificate signers | a + two VM members (43 of 47) | a + two VM (26 of 27) | a + two VM (107 of 113) | a + two VM | mixed |

**(2) The certificate.** The VM members reach the threshold among themselves first: `c`, `d`, `e` and the proposal
give them 3 prepares and 3 commits, and they commit 1.0–1.1 s after the proposal at 75/s. The proposer `a` learns
of it 1.0 s later (2.1–2.2 s): its own prepares and commits from `c`, `d`, `e` travel the VM-to-laptop direction.
Laptop member `b` commits at the same moment as `a` (it waits for the same VM votes), so the certificate is almost
always `a` plus two VM members.

**(3) Execution per member** (blocks of about 150 and about 300–400 messages):

| Node | ~150 messages | ~300 messages (sustained 75/s) | per message |
|---|---|---|---|
| a, proposer (laptop) | 0.27–0.33 s | 0.74 s (max 1.6) | 2.5–3.6 ms; 4.5–8 ms at 100/s, 13–16 ms at 150/s |
| b, member (laptop) | 0.13–0.16 s | 0.38 s | 1.2–1.9 ms |
| c, d, e, members (VM) | 0.39–0.70 s | 0.93 s | 2.7–3.1 ms |
| d or c as proposer (VM, 100–150/s) | — | — | 4.2–4.5 ms, steady from 760 to 4,948 messages |

In 20 thread dumps of the engine thread during the sustained run, `a`'s was parked (waiting for votes or the tick)
in 15 and `d`'s in 17; the busy samples were MPF reads through RocksDB, Blake2b in MPF writes, the wallet Ed25519
check and payment CBOR decoding, the per-payment costs the laptop pilot found.

**(4) Gossip to the proposer.** Submit to the timestamp of the block that included the payment, sustained 75/s:
p50 1.65 s from laptop ingress `b`, 2.27 s from VM ingress `d` (max 4.9 and 5.8 s). Both include the wait for the
next block build; the VM path adds about 0.6 s (0.17 s transit plus queueing on the VM-to-laptop direction).

**(5) CPU.** No node is CPU-bound by its own use (section 5): `a` uses 0.3 cores, the VM members 0.4–0.8. But the
laptop's load average (p50 29.5, max 142 on 16 cores) means `a`'s engine thread waits for a core: the proposer's
per-message cost on the laptop (2.5–3.6 ms, up to 16 ms at 150/s) is above member `b`'s on the same laptop (1.2–1.9
ms) and grows with load, while the VM proposers stayed at 4.2–4.5 ms.

**What explains the interval growth.** At sustained 75/s the interval is 3.27 s:

| Part | Time | Share | Cause |
|---|---|---|---|
| Proposer execution | 0.58 s | 18% | payments ledger per-message cost, inflated by the busy laptop |
| VM members' execution (on the certificate's path) | about 0.83 s | 25% | the same per-message cost on the slower QEMU CPU |
| WAN transit (proposal out, votes back) | about 0.35 s | 11% | 330–440 ms RTT |
| VM-to-laptop excess (votes queued behind relayed payments) | about 0.84 s | 26% | the loss-limited VM uplink and full-mesh relay (gossip) |
| Commit to the next block | 0.54 s | 17% | the 1 s proposal tick |

So the growth is mainly the **per-message execution of the payments ledger, paid twice in series** (proposer, then
the members whose votes form the certificate), at about 2.5–3 ms a message against well under 1 ms for the
ordered-log/balances chains of the 2026-11-25 study; plus a **fixed WAN cost of 1–1.5 s a block** (transit and the
VM-to-laptop queue). Both grow per block, and a longer interval means larger blocks, so the interval feeds itself
above about 75/s. **The busy laptop is a contributor, not the cause**: it inflates the proposer's part, but the VM
members, which are not busy, take as long, and they are on the certificate's path whichever site proposes. The
comparison with the proposer and both ingress nodes on the VM (`CONFIG=vmonly`, added to the harness) would show how
much of the WAN part goes away; it did not run (below).

## Bottlenecks and problems found

1. **The VM uplink and full-mesh relay** (WAN). One flow from the VM sustains about 100–125 KB/s; every member
   relays every payment to every peer, so each VM node sends each payment to both laptop nodes, and consensus votes
   queue behind them. Evidence: the download tests in "What was run" and three 30 s smoke steps at 50/s
   (`retention/smoke*-tunnel-setup`): with every link on the shared control master, p50 16.6–43.0 s by ingress and VM votes reaching
   the proposer 5–13 s late; with one SSH connection per node, p50 10.4–11.2 s, the proposer committing 4–8 s after
   its proposal while the VM members had committed within 0.6–1.0 s; with one connection per node pair, p50
   3.1–3.7 s (and 2.6–2.7 s with the proposer committing 1.3 s after its proposal in the 90 s step).
2. **Per-message execution of the payments ledger** (performance), serial on the proposer and again on the members:
   2.5–4.5 ms a message (section "Why latency climbs").
3. **Leadership drifts after a slow round** (latency). When `a`'s round times out (2 of 3 prepares in time), a view
   change hands the height to a VM node; the next height starts at view 0 again with `a`. During the deploy and at
   100/s and above, several heights went through views 1–5. On a WAN, the 10 s round timeout and the proposer's slow
   return path make this more frequent than on one machine.
4. **Withdrawals from a remote owner** (latency): `Settle` deadlines missed twice in 12 and a serial queue per vault
   (section 4).
5. **The shared SSH control master**: its VM-to-laptop throughput had dropped to about 100 KB/s even without this
   run's tunnels; the run used its own connections.

## What did not run (first run)

Both items below ran in the second run, on the integrated build that resolved the conflict.

- **`published` mode** (file stores `lap`, `vm` and `mirror`, `min-retrievable` 2, K = 1000) is implemented in
  `wan-cluster-pilot.sh` but was not measured. The final PR #131 head (`108187b71`, four commits after `b6926efc1`,
  including a peer-link deadlock fix) was to be merged and the cluster redeployed before any further ramp; the
  merge conflicts in `AppPeerClient` with PR #114's peer-link changes (the replay queue: #114's `LinkedHashSet` with
  byte accounting and newest-first priority replay, against #131's `Deque` with an `unoffered` FIFO and retry
  scheduling), and it was not resolved by guessing. `pr131-final-conflict.diff` in the evidence directory holds the
  conflicting hunks.
- **The comparison run** with the proposer and both ingress nodes on the VM (`CONFIG=vmonly`, a new chain since the
  proposer key is bound into the chain's consensus profile), for the same reason.
- 175, 200 and 250/s: stopped after 150/s (degraded from 100/s).

## Raw data

Everything is in `/Users/satya/work/bloxbean/yano-x-drill-evidence/m4a/wan-cluster/`:

| Path | Contents |
|---|---|
| `retention/pilot/` | `steps.jsonl` (one line per step, latency by ingress), `load-*.json` and `gen-*-{b,d}.json` (generators), `samples-*-{b,d}.jsonl`, `blocks-*.jsonl`, `resources.tsv` (laptop and VM rows), `laptop-loadavg.txt`, `metrics-<step>-{before,after}-<node>.tsv` and `stale-seq.tsv` (drops), `deposits.jsonl`, `withdrawals-idle.jsonl`, `report.json`, `block-breakdown.json`, `engine-<node>.log` (the consensus lines the breakdown reads), `jstack/` (20 dumps each of `a` and `d` during the sustained run) |
| `retention/smoke*-tunnel-setup/` | the 30 s smoke steps at 50/s: `smoke` on the shared control master, `smoke2` with one SSH connection per node, `smoke3` with one per node pair |
| `retention/node-*.log.gz`, `node-*.args` | node logs and arguments (signing keys redacted) |
| `console/` | the console output of each command and the ZIP build log |
| `zip.sha256`, `pr131-final-conflict.diff` | the ZIP checksum and the unresolved merge conflict |

## Second run (2026-12-03): the integrated build

### Summary of the second run

- **The knee moved from about 75/s to about 250/s.** At 250/s the cluster finalized 245.8/s in `member-retention`
  and 240.4/s in `published`, with blocks every 2.2–2.5 s and p50 3.1–3.7 s. At 300/s both degrade (block interval
  4.7–4.9 s, p50 7–9 s). Up to 200/s, p50 is 1.4–2.7 s; the first run's was 2.6 s at 50/s and 5.4 s at 75/s.
- **Sustained runs.**
  - `published` held **149.3/s for 6 minutes** (54,000 payments, all `ACCEPTED`), p50 3.3–3.4 s, p95 7.7–8.1 s.
  - `member-retention` did not hold 250 or 200/s for 6 minutes, although the 90 s steps did. Each sustained
    attempt went into 5,000-message blocks within the first 20 s, with view changes. The cause is the proposer's
    block build, which slowed to 2–6 ms a message while the members validated the same blocks at about 0.5 ms; a
    restart of the proposer did not clear it (see "Problems found").
- **Per-message execution fell 3–4×.** Payments now take 0.5–0.8 ms per message on the proposer and 1.3–1.9 ms on
  the VM members; in the first run they took 2.5–3.6 and 2.7–4.5 ms. The wallet Ed25519 speed-up is the main change.
  The ordered log on the same cluster takes about 0.05 ms on the proposer and 0.14–0.18 ms on the VM members, so a
  payment still costs **about 10–15× an ordered-log message**.
- **Ordered-log baseline: no platform regression.** VM ingress at 1,000 and 2,000 msg/s finalized 962 and 1,901
  msg/s with nothing lost; the 2026-11-25 cluster B gave 984 and 1,969. Spread ingress at 300 msg/s lost **0** of
  9,000 (the study lost 1,946). The payments limit is the ledger's per-message cost, not the platform.
- **Stale sender-seq drops below the knee: 1, not 0.** One payment that VM ingress `d` accepted at 175/s in
  `member-retention` was never finalized (details below). `published` had 0 at every rate. Above the knee
  (`member-retention` 350/s and the sustained attempts; ordered log at 3,000/s and the 90 s 2,000/s steps), full pools
  drop relayed copies (`pool_full`), and the later sender-seqs then drop the earlier ones as stale: accepted
  messages are lost.
- **The VM-only comparison:** with the proposer and both ingress nodes on the VM, blocks come every 1.0 s and p50 is 0.6–1.0 s up to 175/s, against 1.4–2.5 s across the WAN. But the knee is lower, about 200/s: the VM proposer executes a payment at about 1.4–1.7 ms, twice the laptop proposer's 0.6–0.8 ms. Both laptop nodes also wedged at height 15 during the prepare step and never caught up, even after a restart (see "Problems found").

### What was run

| | |
|---|---|
| Build | Branch `perf/m4a-wan-cluster` at `96c765719`: PR #130 (with the composite Seal determinism fix), the final PR #131 reconciled with PR #114 (ordinary messages held back in seq order, priority topics bypass), the gateway validators on julc 0.1.0-pre22 (new script hashes), and the wallet Ed25519 speed-up (one pinned verifier and a parallel per-block pre-pass). Every run in this section used this one build |
| ZIP | `yano-x-jvm-0.1.0-pre6.zip`, sha256 `45f4a1f1eff386cce43e023b973565e970bb4ac0aeca2a8e1f71e6210c3da910`; Yano `0.1.0-pre23-gossip-SNAPSHOT`, Yaci PR #263 at `31cf9ff` |
| Chains | Fresh deployments and bootstraps on DevKit: `wan-retention-2` (seed salt 0x76), `wan-published-2` (0x77), `wan-vmonly-2` (0x78), and the ordered-log chain `orders` (0x79). Same shape as the first run: 5 members, threshold 3, 1 s blocks, at most 5,000 messages, pool 10,000 (payments) or 50,000 (`orders`), dedicated ADA and USDM vaults, anchor leader `a` |
| Laptop | As before; 1-minute load average p50 8.3 (max 27) in `member-retention`, 4.2 (max 6.4) in `published` and 5.5 (max 11) in the ordered-log runs: much quieter than the first run (p50 29.5, max 142) |
| VM | As before; about 12 GB available at the start (the other services' JVMs had grown), so the VM nodes ran with `-Xmx2g` (first run `-Xmx3g`); RSS peaked at 3.5 GB (`d`, overload) |
| Tunnels | One SSH connection per cross-site node pair, as in the first run |
| `published` stores | `lap` and `mirror` on the laptop, `vm` on the VM, `min-retrievable` 2, K = 1000. The first layout (only `lap` on the laptop) could not publish: the leader must reach `min-retrievable` from its own writes before the co-sign round, and the members mirror only what they verify, so the leader now writes two stores and the VM members mirror into `vm` (45 MB, 59 change sets) |
| Harness changes | `CONFIG=orders` and `orders-init`/`orders-load` (the 2026-11-25 `LoadGen.java`), `CONFIG=vmonly`, per-ingress generators (`INGRESS`), the sampler's laptop load rows and a 5 s cap on `jcmd`, and a fix for the first push of the pending-TTL files |

### Payments results

| Offered | `member-retention` finalized/s, interval | p50 / p95 / max (s), `b` / `d` | `published` finalized/s, interval | p50 / p95 / max (s), `b` / `d` | First run (retention) finalized/s, p50 |
|---|---|---|---|---|---|
| 50 | 49.1, 1.14 s | 1.6 / 2.5 / 3.1, 1.6 / 2.6 / 3.2 | 49.1, 1.12 s | 1.6 / 2.6 / 3.1, 1.4 / 2.6 / 3.1 | 49.5, 2.7 |
| 75 | 74.3, 1.17 s | 1.6 / 2.9 / 3.3, 1.6 / 2.7 / 3.2 | 73.9, 1.13 s | 1.6 / 2.7 / 3.2, 1.6 / 2.6 / 3.1 | 73.5, 5.4 |
| 100 | 98.9, 1.05 s | 1.4 / 2.1 / 3.3, 1.4 / 2.1 / 3.5 | 98.4, 1.27 s | 1.6 / 2.9 / 3.3, 1.6 / 2.8 / 3.5 | 72.6 (backlog), 25 |
| 125 | 123.8, 1.43 s | 1.9 / 3.3 / 3.8, 1.8 / 3.2 / 3.7 | 123.1, 1.12 s | 1.6 / 2.7 / 3.3, 1.6 / 2.8 / 3.5 | 116 (drain), 50 |
| 150 | 148.1, 1.99 s | 2.4 / 3.3 / 3.9, 2.4 / 3.4 / 4.1 | 147.8, 1.66 s | 2.0 / 3.3 / 3.5, 2.0 / 3.3 / 3.7 | 97, 67 |
| 175 | 172.5, 1.99 s | 2.5 / 3.3 / 3.9, 2.4 / 3.5 / 3.7 | 170.0, 2.01 s | 2.5 / 3.5 / 3.7, 2.4 / 3.4 / 3.9 | — |
| 200 | 196.8, 2.08 s | 2.7 / 4.1 / 5.6, 2.7 / 4.3 / 6.1 | 197.4, 2.10 s | 2.7 / 4.1 / 5.6, 2.7 / 4.3 / 5.7 | — |
| 250 | **245.8**, 2.23 s | 3.1 / 5.1 / 5.8, 3.3 / 5.3 / 5.9 | **240.4**, 2.50 s | 3.5 / 5.4 / 7.0, 3.7 / 5.8 / 7.0 | — |
| 300 | 275.3, 4.87 s (blocks to 2,419) | 8.6 / 14.8 / 16.7, 9.2 / 15.4 / 17.4 | 295.6, 4.71 s (blocks to 3,926) | 7.0 / 17.3 / 21.3, 7.7 / 18.7 / 24.1 | — |
| 350 | 87.5 (collapse), 13,447 answered 429 | 102 / 179 / 182, 23 / 127 / 130 | — | — | — |
| Sustained | 250 and 200: collapsed (below) | — | **149.3 for 360 s** (54,000), 2.48 s | **3.3 / 7.7 / 11.3, 3.4 / 8.1 / 11.4** | 74.7 at 75, p50 4.5 |

Every sampled payment was `ACCEPTED` in every ramp step up to 300/s. The 74 samples that timed out at 350/s were
all final later.

**Deposits** (20 each): L1 block to credited p50 6.0 / 6.0 s (p95 7.0 / 6.9 s) in `member-retention` / `published`,
as in the first run (5.9 s). **Withdrawals** (10 each, all `PAID`):

| Stage, p50 / max | `member-retention` | `published` | First run (retention) |
|---|---|---|---|
| Reservation to the covering anchor confirmed | 6.7 / 11.7 s | 27.1 / 41.5 s | 6.1 / 11.1 s |
| Anchor confirmed to `Settle` in an L1 block | 112 / 196 s | 16.9 / 21.9 s | 59 / 197 s |
| Reservation to `PAID` | 128 / 214 s (min 28) | **48.4 / 68.2 s** | 71 / 214 s |

In `member-retention`, one `Settle` that owner `c` submitted (10:34:13) was never included in an L1 block; the
executor gave up only at its 180 s inclusion timeout (`inclusion-timeout-ms=180000`), and the vault's next
withdrawals waited behind it. The first run had two such misses. `published` had none and matches the laptop
pilot's (B) withdrawal times (46.9 s).

**Publication** (`published`; 59 change sets, all on both laptop stores and mirrored to `vm`):

| Measure | WAN run 2 | Laptop pilot (B) |
|---|---|---|
| Change set per anchor | p50 701 KB, p95 1.9 MB, max 3.3 MB; p50 10,458 entries | p50 669 KB, p95 1.29 MB |
| Leader export / write and read-back | p50 317 ms, p95 1,481 ms / p50 5 ms | p50 597 ms / 22 ms |
| Member verification (export plus read-back) | p50 1,185 ms, p95 13.6 s, max 32.5 s; VM members' export p50 1.3 s (max 30 s), laptop member `b` 0.3 s (max 2.8 s) | p50 1,071 ms, p95 3,394 ms |
| Anchor cadence | every 30.0 s (p50), 11 blocks | every 30.0 s |
| Checkpoint | none: the chain reached height 734, below K = 1000 | at height 1009 |
| Store sizes | `lap` 46.7 MB, `mirror` 46.7 MB, `vm` 45 MB | 67.3 MB per store |

### Drops (stale sender-seq, `pool_full`)

| Run, steps | Stale sender-seq lines a / b / c / d / e | `pool_full` drops | Accepted but never finalized |
|---|---|---|---|
| `member-retention` 50–150, 250, 300 | 0 | 0 | 0 |
| `member-retention` 175–200 | 1 message (dropped on a, b, c, e) | 0 | **1** (ingress `d`) |
| `member-retention` 350 | 0 / 1 / 0 / 0 / 0 | 6,480–46,173 per node over 350 and the sustained attempts (the ingress counts include the 429 answers) | 1,630 of `d`'s and 2 of `b`'s accepted payments, over 350/s and the sustained attempts |
| `member-retention` sustained 250 | 1 / 2 / 70 / 0 / 144 | | |
| `published`, every step and the sustained run | 0 | 0 | 0 |
| VM-only (`vmonly`) | 0 on every node | 5–99 k a step on the wedged laptop nodes (their pools are full); 0 on c, d, e up to 250/s, 825 and 917 on d and e at 300/s | not counted (no stale drops)

The loss below the knee: message `bd55c0c6…` from ingress `d` with sender-seq …777811 is missing from block 408
(10:06:37, the 175/s step), which carries `d`'s …777810 and …777812. Later, four nodes dropped it as stale when
peers re-offered it. It never reached the proposer before …777812 did. Every member relays every message, so `d`'s
messages reach the proposer by several paths, and the per-link FIFO of PR #131 cannot order them across paths.
That is the likely cause; it was not confirmed with packet-level evidence. Above the knee the mechanism is the
known one: a full pool on a member drops a relayed copy (`pool_full`), and the next block's later sender-seq makes
the gap permanent.

### Per-block breakdown

Proposer `a` (laptop) built nearly every block below the knee (one view change per step).

| | Retention 50/s | Retention 200/s | Retention 250/s | Published 200/s | Published 250/s | Published sustained 150/s |
|---|---|---|---|---|---|---|
| Messages per block, p50 | 51 | 398 | 499 | 401 | 533 | 303 |
| Wait, previous commit to the next block | 0.19 s | 0.56 s | 0.32 s | 0.62 s | 0.50 s | 0.46 s |
| Proposer execution | 0.03 s | 0.29 s | 0.39 s | 0.21 s | 0.28 s | 0.27 s |
| VM members `Prepared` after the proposal | 0.44 s | 0.86 s | 1.14 s | 0.94 s | 1.55 s | 1.10 s |
| VM members committed after the proposal | 0.47 s | 0.95 s | 1.23 s | 1.03 s | 1.69 s | 1.16 s |
| Proposer committed after the proposal | 0.85 s | 1.19 s | 1.44 s | 1.19 s | 1.76 s | 1.37 s |
| Submit to the including block, ingress `b` / `d` | 0.58 / 0.96 s | 1.05 / 1.32 s | 1.14 / 1.40 s | 1.06 / 1.27 s | 1.28 / 1.56 s | 1.24 / 1.54 s |

Execution per message (a remote member's `Prepared` time after the proposal, less 175 ms of transit):

| | Proposer `a` | Member `b` (laptop) | Members `c`, `d`, `e` (VM) |
|---|---|---|---|
| Payments, run 2 (blocks of 400–530) | 0.5–0.8 ms | 0.35–0.57 ms | 1.3–1.9 ms |
| Payments, run 1 (blocks of about 300) | 2.5–3.6 ms | 1.2–1.9 ms | 2.7–3.1 ms |
| Ordered log, run 2 (blocks of about 4,000) | 0.05 ms | 0.04 ms | 0.14–0.18 ms |

**What the interval is made of at 250/s in `member-retention`** (2.23 s): about 0.3 s waiting for the next tick,
0.4 s proposer execution, about 0.2 s transit out, about 1.0 s VM member execution, and 0.2 s for the VM votes to
reach the proposer. The VM members' execution is now the largest part: they are on the certificate's path (the
certificate is the proposer and two VM members), and the QEMU CPU executes a payment about 2.5–3.5× slower than the
laptop. The VM-to-laptop queueing that cost about 0.8 s a block in the first run is down to about 0.2 s at 250/s:
less gossip per payment-second and the reconciled #131/#114 links.

**CPU per node** (`member-retention`, 250/s): `a` 0.33 cores (1.8 CPU-s per 1,000 payments), `b` 0.41 (2.2),
`c`/`e` 0.69–0.76 (3.5–3.9), `d` 0.96 (4.9, ingress); generators 0.15 (laptop) and 0.30 (VM). `published` at 250/s:
`a` 0.29, `b` 0.33, VM members 0.87–1.09 cores. No node is CPU-bound; the engine threads were parked in 17 and
18 of 20 thread dumps of `a` and `d` at 250/s.

### Ordered-log baseline

The 2026-11-25 perf template exactly: chain `orders` (audit-log recipe: `ordered-log`, fixed sequencer), 1 s blocks,
at most 5,000 messages, pool 50,000; node-signed 128-byte messages over REST from the study's `LoadGen.java`
(concurrency 128, sample 50); 30 s steps, plus 90 s steps at 2,000. It is a separate orders-only deployment on the
same five hosts (the same ports range, tunnels and threshold 3), run with no payments load.

| Ingress, offered | Accepted (202) | Finalized/s | Lost | Stale drops added | Block interval | msgs/block | p50 / p90 / p99 submit to block | 2026-11-25 |
|---|---|---|---|---|---|---|---|---|
| VM (c, d, e), 1,000 | 30,000 | 962 | 0 | 0 | 1.36 s | 1,250 | 0.99 / 2.05 / 2.42 s | B: 984; C: 993 |
| VM, 2,000 | 60,000 | 1,901 | 0 | 0 | 1.97 s | 3,529 | 1.30 / 2.14 / 2.43 s | B: 1,969; C: 1,986 |
| VM, 3,000 | 90,000 | 841 (collapse) | 8,894 | 6.0–8.9 k per node | 6.0 s | 4,771 | 29.6 / 61.8 / 68.8 s | B: 2,953; C: 2,483 (a repeat collapsed, about 24 k lost) |
| VM, 2,000 for 90 s | 101,113 (78,888 got 429) | 709 | 8,512 | 3.9–6.8 k | 6.5 s | 4,410 | 56 / 74 / 76 s | — |
| all 5 (3/5 VM, 2/5 laptop), 300 | 9,000 | 282–298 | **0** | **0** | 2.0 s | about 530 | 1.06–1.39 / 1.8–2.2 s | B, spread: 1,946 of 9,000 lost |
| all 5, 1,000 | 30,000 | 716 | 0 | 0 | 6.0 s | 3,750 | 7.3–8.5 / 13.7–14.1 s | — |
| all 5, 2,000 | 60,000 | 693 | 0 | 0 | 7.2 s | 4,615 | 24.7–29.2 / 49.5–52.3 s | — |
| all 5, 2,000 for 90 s | 91,542 (88,458 got 429) | 470–584 | about 13.7 k | 0.6–12.9 k | 7.7–9.8 s | about 4,300 | 64–81 / 83–91 s | — |

- **No platform regression.** VM ingress matches the study up to 2,000 msg/s; spread ingress no longer loses
  messages below saturation (#114 and #131). The cluster differs from the study's: 5 members with threshold 3, a
  proposer on the laptop (each certificate needs a VM vote over the WAN, so a round is about 0.9–1.5 s against
  0.5 s), and loss-limited VM-to-laptop flows. It saturates near 2,000 msg/s for 90 s, where cluster C held 2,483
  for 30 s.
- **Above saturation messages are still lost** (`pool_full` drops of relayed copies, then stale sender-seq), as in
  the study's repeat cluster C run.
- **When the proposer also takes REST ingress, its block build slows about 20–30×**: 0.9–1.6 ms a message (547 ms
  for 608; 7.1 s for 4,484) against 0.05 ms with VM-only ingress, while laptop member `b`, which also takes
  ingress, stays at 0.04–0.05 ms. That caps spread ingress at about 700 msg/s. The sustained payments collapses show
  the same proposer-only slowdown (below). Not root-caused.

### VM-only comparison (`CONFIG=vmonly`: proposer `c`, ingress `d` and `e`, `member-retention`)

| Offered | Finalized/s | Block interval | Largest block | p50 / p95 / max (s), `d` / `e` | Same rate across the WAN (`member-retention`, run 2), p50 |
|---|---|---|---|---|---|
| 50 | 49.6 | 1.00 s | 50 | 0.61 / 1.02 / 1.04, 0.62 / 1.02 / 1.05 | 1.6 s |
| 75 | 74.7 | 1.00 s | 76 | 0.82 / 1.23 / 1.24, 0.82 / 1.23 / 1.24 | 1.6 s |
| 100 | 99.2 | 1.00 s | 101 | 0.82 / 1.22 / 1.24, 0.82 / 1.22 / 1.24 | 1.4 s |
| 125 | 123.6 | 1.00 s | 127 | 1.01 / 1.42 / 1.44, 0.82 / 1.42 / 1.64 | 1.8–1.9 s |
| 150 | 149.3 | 1.00 s | 151 | 0.82 / 1.42 / 1.64, 1.02 / 1.42 / 1.63 | 2.4 s |
| 175 | 173.6 | 1.00 s | 176 | 1.02 / 1.62 / 1.83, 1.03 / 1.62 / 1.83 | 2.4–2.5 s |
| 200 | 198.7 | 1.25 s | 401 | 1.42 / 3.26 / 3.88, 1.42 / 3.26 / 3.88 | 2.7 s |
| 250 | 231.2 | 2.24 s | 2,003 | 3.27 / 13.7 / 16.5, 3.28 / 13.9 / 16.7 | 3.1–3.3 s |
| 300 | 225.7 (collapse) | 11.5 s | 5,000 | 30.4 / 102 / 104, 30.2 / 101 / 106 | 8.6–9.2 s |

The 350/s step was stopped. Every sampled payment was `ACCEPTED` up to 250/s; at 300/s 843 of 900 samples were final
within 180 s.

Per-block breakdown (proposer `c`, certificate always `c`, `d`, `e`):

| | 50/s | 150/s | 200/s | 250/s |
|---|---|---|---|---|
| Messages per block, p50 | 50 | 150 | 200 | 500 |
| Wait, previous commit to the next block | 0.87 s | 0.63 s | 0.48 s | 0.60 s |
| Proposer `c` execution | 0.06 s | 0.19 s | 0.37 s | 0.71 s |
| Members `d`, `e` `Prepared` after the proposal | 0.05 s | 0.13 s | 0.28 s | 0.49 s |
| Proposer committed after the proposal | 0.07 s | 0.18 s | 0.34 s | 0.60 s |

- **The WAN costs about 0.5–1 s of latency a payment**: below the knee the certificate comes 0.07–0.6 s after the
  proposal on the VM, against 0.85–1.44 s across the WAN, and the blocks keep to the 1 s tick.
- **But the throughput knee is lower on the VM** (about 200/s against about 250/s), because the VM proposer
  executes a payment in about 1.4–1.7 ms (0.71 s for 500 messages) and the members validate in about 1.0–1.1 ms,
  against 0.6–0.8 ms for the laptop proposer. Placing the proposer on the faster host is worth more than removing
  the WAN round trip.
- CPU at 250/s: `c` 0.87 cores (4.1 CPU-s per 1,000 payments), `d` 1.27 and `e` 1.41 (ingress, 6.0–6.6), the VM
  generator 0.33; the wedged laptop nodes 0.27 each.
- No deposits or withdrawals were measured on this chain: its anchor leader `a` was wedged at height 15, so no
  anchor covered a reservation.


### Problems found in the second run

1. **The proposer's block build slows down under sustained load** (performance, not root-caused). In each
   `member-retention` sustained attempt the proposer `a` built blocks at 2.2 ms (sustained 250) and then 6.4 ms a
   message (sustained 200: 324 messages in 2.07 s), while member `b` validated the same blocks at 0.48 ms; the
   ramp steps before them built at 0.6–0.8 ms. Blocks grew past the 10 s round, the members changed views, and the
   chain ran 5,000-message blocks with 429s until the load stopped. Restarting `a` did not help (the third attempt
   built at 6.4 ms a message from its first block). The ordered log shows the same proposer-only slowdown when the
   proposer takes REST ingress. Candidates: the proposer's admission of its pool for the block (topic rules and the
   kernel's intent checks against a state of about 450,000 payments), or the pre-pass futures it waits on while
   gossip verification fills the same executor. A profile of the proposer during a sustained run is the next step.
2. **Accepted payments are lost** above the knee (`pool_full` of relayed copies, then stale sender-seq: 1,632 in
   `member-retention`), and **one below it** (`d`, 175/s), probably by multi-path relay overtaking.
3. **A remote owner's `Settle` can miss L1 and stall a vault for 180 s** (`inclusion-timeout-ms`), once in
   `member-retention` (twice in the first run). Not investigated.
4. **Remote member verification of a change set** takes up to 30 s on the VM (export), against 3 s on the laptop.
5. **A minority of members can wedge for good** (liveness). In `vmonly`, while the prepare step funded the senders
   (12:20), the two laptop members prepared a view-1 block at height 16 that the VM members did not commit. They then
   logged "Cert notice for height 16 but no matching pending round (catch-up arrives in M4)" for every later block,
   stayed at height 15 for the whole run (the VM members reached 688), and stayed there after a restart ("Locked
   proposal at height 16 has expired — partial round cannot be re-gossiped"). The VM trio still met threshold 3, but
   with no spare vote, and the anchor leader `a` was among the wedged nodes. Under the 300/s overload the trio then
   timed out rounds with "1 of 3 prepares" and nearly stopped. A member that falls behind a committed height has no
   catch-up in this build.
6. **`published` needs the leader to write `min-retrievable` stores itself**: with only one store on the leader's
   site, no change set was ever published (`read back from 1 of 2 required stores`), so the store layout was changed.

### Evidence (second run)

`/Users/satya/work/bloxbean/yano-x-drill-evidence/m4a/wan-cluster/run2/`: `retention/`, `published/`, `vmonly/`
and `orders/` each hold `pilot/` (steps, generator outputs, samples, blocks, metrics and stale counts per step,
`resources.tsv` with the laptop's load rows, `report.json`, `block-breakdown.json`, `engine-<node>.log`) and the
node logs and arguments (signing keys redacted). Also: `retention/pilot/sustain-200-first/` (the first 200/s
attempt), `retention/pilot/finalized-seqs.txt` (every finalized sender-seq, for the loss analysis),
`retention/pilot/jstack/`, `orders/LoadGen.java`, `orders/pilot/orders-<step>-{vm,lap}.txt` (the LoadGen output),
`console/`, and `zip.sha256`.

## Third run (2026-12-03): catch-up rotation, the in-memory prune watermark, accepted messages kept in play

### Summary of the third run

- **`member-retention` holds 250/s and 200/s for 6 minutes.** Sustained 250/s finalized **243.1/s** (run 2: 143/s,
  collapsed within about 20 s); sustained 200/s finalized **196.0/s** (run 2: 108/s, then 69.6/s after a restart).
  Latency is not flat: the chain alternates between about 400-message blocks every 2 s and short bursts of
  3,000–4,200-message blocks, so p50 is 11.5–16 s and p95 30–35 s (run 2: p50 34–88 s). The local soft limit
  answered 2,197 and 1,007 submissions with 429 (0.8 % and 1.4 %); the full-pool 429 was never returned.
- **No accepted payment or message was lost.** Every 202 was audited on its ingress node with `GET messages/{id}`:
  all 318,546 accepted payments in `member-retention` (10 ramp steps and both sustained runs) and all 78,750 in the
  valid `published` steps are `FINAL`. No message was re-sequenced or dropped as stale. The ordered log finalized
  every accepted message in every step, including those that lost 8,500–13,700 in run 2. `stale_seq`, `pool_full`,
  `stale_purged`, `own_orphaned`, `own_dropped_stale` and `own_expired` were 0 on all five nodes in every step.
- **The proposer-only slowdown is gone (#135).** Proposer `a` builds payments at 0.53–0.80 ms a message (p50) in every
  step, including both sustained runs; in run 2 it was 2.2–6.4 ms in the sustained attempts. With ordered-log ingress
  on all five nodes, the proposer builds at 0.058–0.065 ms a message; in run 2 it was 0.9–1.6 ms.
- **The ramp knee moved past 300/s.** At 300/s the chain finalized 294.9/s (run 2: 275.3/s) with p50 4.7–4.8 s (run 2:
  8.6–9.2 s). At 350/s it finalized 344.2/s with no 429 (run 2: 87.5/s and 13,447 answered 429), p50 11.8–12.8 s.
- **Ordered log:** VM ingress at 3,000/s finalized 2,414/s with nothing lost (run 2: collapse to 841/s, 8,894 lost).
  Spread ingress at 1,000 and 2,000/s finalized 964–995/s and 1,559–1,614/s (run 2: 716 and 693/s).
- **The laptop pair caught up after a partition (#134).** In `published` the laptop went to sleep (lid closed, on
  battery) at 19:20:19, which cut both laptop nodes off for about 70 minutes while the VM trio kept committing. After
  the tunnels were restored, `a` and `b` applied the missing certified blocks by catch-up and all five nodes stopped
  at the same height (550). The same sleep invalidated `published` from 250/s on; see "What did not run".
- **The remaining limit is the VM members' execution under backlog.** It is about 1.5–1.9 ms a payment in the ramp
  steps and 2.5–2.9 ms (p50, up to 8 ms) during the large-block bursts of the sustained runs. The certificate then
  waits for one VM vote, while laptop member `b` validates the same blocks at 0.5–0.6 ms.

### What was run (third run)

| | |
|---|---|
| Build | Branch `perf/m4a-wan-cluster` at `d836deec6`: run 2's build plus PR #134 (catch-up rotates peers), PR #135 (MPF proof-prune watermark from memory) and PR #136 (202-accepted messages kept in play: 429 at 75 % pool use for local submissions, stale purge at commit, own orphans re-sequenced under a new id, per-sender ordering lock on inbound messages, the new drop reasons and counters, `GET messages/{id}` with `RESEQUENCED`/410) |
| ZIP | `yano-x-jvm-0.1.0-pre6.zip`, sha256 `c6c942cdf59ea2eaa4e0731ae996d858c5d5eabd5cfa0e9c9d34199cc123ea50`, built with `-PyanoVersion=0.1.0-pre23-gossip-SNAPSHOT -PyanoJvmDist=…/yano-0.1.0-pre23-gossip.zip -PuseMavenLocal=true` (Yaci `0.5.0-pre18-gossip-31cf9ff-SNAPSHOT`) |
| Chains | New deployments on DevKit: `wan-retention-3` (seed salt 0x80), `wan-published-3` (0x81), and `orders` (0x83). The shape is the same as run 2: 5 members, threshold 3, 1 s blocks, at most 5,000 messages, pool 10,000 (payments) or 50,000 (`orders`) |
| Hosts | The same laptop and VM as run 2, with VM nodes at `-Xmx2g`. Laptop 1-minute load average p50 3.7 (max 12.4) in `member-retention` and 2.5 (max 5.3) in the ordered-log runs. Laptop nodes `a` and `b` started from a copy of run 2's synced L1 store, and the VM nodes from `a`'s copy as before |
| Harness changes | `tp load` writes every 202 (message id, intent id, submit time) to `accepted-<label>-<node>.tsv`. A new `tp audit` asks the ingress node for each id: `GET messages/{id}`, with a fallback to the intent's receipt when the node no longer tracks the id. `load_step` runs it after every step (`audit.tsv`; skipped with `NO_AUDIT`). `drops` also records `messages_resequenced_total` and `own_pending`. `RAMP_GAP_S` sets the idle time between ramp steps. `wan-block-breakdown.py` reports per-message execution by node (`perMessageMs`). `throughput-pilot-report.py` reports the re-sequencing counter and the audits |

### Payments, `member-retention`: run 3 against run 2

| Offered | Run 3 finalized/s, interval (largest block) | Run 3 p50 / p95 (s), `b` / `d` | Run 2 finalized/s, interval | Run 2 p50 / p95 (s), `b` / `d` |
|---|---|---|---|---|
| 50 | 49.2, 1.05 s | 1.4 / 2.1, 1.4 / 2.0 | 49.1, 1.14 s | 1.6 / 2.5, 1.6 / 2.6 |
| 75 | 73.8, 1.10 s | 1.4 / 2.4, 1.4 / 2.4 | 74.3, 1.17 s | 1.6 / 2.9, 1.6 / 2.7 |
| 100 | 98.5, 1.28 s | 1.6 / 2.9, 1.6 / 2.8 | 98.9, 1.05 s | 1.4 / 2.1, 1.4 / 2.1 |
| 125 | 123.2, 1.30 s | 1.6 / 3.1, 1.8 / 3.0 | 123.8, 1.43 s | 1.9 / 3.3, 1.8 / 3.2 |
| 150 | 147.6, 1.57 s | 2.0 / 3.1, 2.0 / 3.3 | 148.1, 1.99 s | 2.4 / 3.3, 2.4 / 3.4 |
| 175 | 171.5, 1.98 s | 2.4 / 3.3, 2.4 / 3.4 | 172.5, 1.99 s | 2.5 / 3.3, 2.4 / 3.5 |
| 200 | 197.1, 1.99 s | 2.5 / 3.5, 2.5 / 3.5 | 196.8, 2.08 s | 2.7 / 4.1, 2.7 / 4.3 |
| 250 | 243.9, 2.01 s | 2.7 / 3.7, 2.9 / 3.7 | 245.8, 2.23 s | 3.1 / 5.1, 3.3 / 5.3 |
| 300 | **294.9**, 3.07 s (1,540) | **4.7 / 8.2, 4.8 / 8.5** | 275.3, 4.87 s (2,419) | 8.6 / 14.8, 9.2 / 15.4 |
| 350 | **344.2**, 7.39 s (3,511), no 429 | 11.8 / 16.8, 12.8 / 18.2 | 87.5 (collapse), 13,447 answered 429 | 102 / 179, 23 / 127 |
| **Sustained 250, 360 s** | **243.1**, 6.79 s (4,245); 2,197 soft-limit 429 | 14.8 / 29.8, 16.1 / 31.4 | 143.0, 13.5 s; 31,668 full-pool 429 | 34 / 139, 37 / 162 |
| **Sustained 200, 360 s** | **196.0**, 5.27 s (4,209); 1,007 soft-limit 429 | 11.5 / 33.0, 12.3 / 35.2 | 108.0, 20.0 s; 27,705 full-pool 429 (69.6 after a restart) | 83 / 117, 88 / 111 |

Every sampled payment was `ACCEPTED` in every step (900–3,600 samples a step); none timed out. The REST call stayed
at p95 1–4 ms.

**What the sustained runs look like.** Both start with blocks of about 400 messages every 2 s. Then one slower
block makes the next one larger, and the larger block runs slower per message on the VM members. During those
bursts, blocks reach 3,000–4,200 messages and commit 10–14 s after their proposal. The chain then drains back to
400-message blocks. Sustained 200 spent about half of its 6 minutes in the steady state (blocks of 391–413 messages,
the proposer committing 1.0–1.3 s after each proposal). There was no view change during either run, apart from the
one per step that run 2 also had.

### Accepted messages, 429s and drops

| Run, steps | 202 accepted | Audit: final / not final (`DROPPED_STALE`) | 429 soft limit / full pool | `stale_seq` / `pool_full` / `stale_purged` / `own_orphaned` / `resequenced` / `own_dropped_stale` / `own_expired` (all nodes) | Stale sender-seq log lines |
|---|---|---|---|---|---|
| `member-retention` ramp 50–350 | 159,750 | 159,750 / **0** | 0 / 0 | 0 / 0 / 0 / 0 / 0 / 0 / 0 | 0 |
| `member-retention` sustained 250 | 87,803 | 87,803 / **0** | 2,197 / 0 | 0 / 0 / 0 / 0 / 0 / 0 / 0 | 0 |
| `member-retention` sustained 200 | 70,993 | 70,993 / **0** | 1,007 / 0 | 0 / 0 / 0 / 0 / 0 / 0 / 0 | 0 |
| `published` ramp 50–200 | 78,750 | 78,750 / **0** | 0 / 0 | 0 / 0 / 0 / 0 / 0 / 0 / 0 | 0 |
| Ordered log, all 8 steps | 611,220 | every one finalized (counted from the blocks) | 27,754 / 0 (spread 2,000/s for 90 s) | 0 / 0 / 0 / 0 / 0 / 0 / 0 | 0 |

- In run 2, 1,632 accepted payments were lost in `member-retention` above the knee and 1 below it; the ordered log
  lost 8,512–13,700 a step above saturation. In run 3, no accepted message was lost at any rate.
- The **soft limit** is what keeps the pools usable. The ingress nodes answer local submissions with 429 at 7,500 of
  10,000, so relayed copies always have room: `pool_full` stayed at 0 everywhere, where run 2 had 6–46 k per node.
  The ordered log at spread 2,000/s for 90 s was refused 27,754 times (15 %), all at the soft limit, on every node.
  In run 2 the same step answered 88,458 times with a full-pool 429 and still lost about 13.7 k.
- **Re-sequencing never triggered.** With the per-sender ordering lock, no node finalized a later own message before
  an earlier one, so `own_orphaned`, `resequenced` and `own_dropped_stale` stayed at 0. The re-sequencing path is
  therefore not exercised by this run. `own_pending` was 0 on every node once each step drained.

### Execution per message and the per-block breakdown

Per-message times are from `wan-block-breakdown.py`'s `perMessageMs`: blocks of at least 50 messages (500 for the
ordered log), p50. For a member, this is its `Prepared` time after the proposal, less 175 ms of transit for a VM
member.

| | Proposer `a` | Member `b` (laptop) | Members `c`, `d`, `e` (VM) |
|---|---|---|---|
| Payments, run 3 ramp 150–350 | 0.53–0.77 ms | 0.34–0.58 ms | 1.5–2.1 ms |
| Payments, run 3 sustained 250 / 200 | **0.80 / 0.68 ms** (max 2.4 / 1.7) | 0.57 / 0.51 ms | 2.8–2.9 / 2.5–2.6 ms (max 8.3) |
| Payments, run 2 ramp (blocks of 400–530) | 0.5–0.8 ms | 0.35–0.57 ms | 1.3–1.9 ms |
| Payments, run 2 sustained attempts | 2.2–6.4 ms | 0.48 ms | — |
| Ordered log, run 3 VM ingress | 0.045–0.057 ms | 0.034–0.044 ms | 0.19–0.33 ms |
| Ordered log, run 3 spread ingress | **0.058–0.065 ms** | 0.046–0.052 ms | 0.36–0.50 ms |
| Ordered log, run 2 spread ingress | 0.9–1.6 ms | 0.04–0.05 ms | — |

| `member-retention` | 50/s | 200/s | 250/s | 300/s | Sustained 250/s | Sustained 200/s |
|---|---|---|---|---|---|---|
| Messages per block, p50 | 50 | 397 | 501 | 893 | 1,254 | 417 |
| Wait, previous commit to the next block | 0.19 s | 0.65 s | 0.39 s | 0.34 s | 0.43 s | 0.57 s |
| Proposer execution | 0.03 s | 0.22 s | 0.33 s | 0.67 s | 0.96 s | 0.36 s |
| VM members `Prepared` after the proposal | 0.41 s | 0.82 s | 0.98 s | 1.62 s | 3.40 s | 1.23 s |
| VM members committed after the proposal | 0.43 s | 0.91 s | 1.10 s | 1.77 s | 3.68 s | 1.31 s |
| Proposer committed after the proposal | 0.82 s | 1.14 s | 1.24 s | 1.98 s | 3.83 s | 1.69 s |
| Run 2, proposer committed after the proposal | 0.85 s | 1.19 s | 1.44 s | — | — | — |

- Every step had one view change, and `d` proposed one block a step; `a` proposed the rest.
- Certificates now often carry laptop member `b` (`a,b,d` in 22 of 56 sustained-250 blocks), because `b` validates
  about 5× faster than a VM member. Every certificate still needs one VM vote, since `a` and `b` make only 2 of 3.
- In bursts, all three nodes slow down per message at once (proposer 0.95, `b` 0.84 and VM members 3.1 ms on a
  3,291-message block). Ramp-350 blocks of the same size ran at 0.66, 0.47 and 1.4–2.2 ms. The cause was not
  determined; GC on the 2 GB VM heaps and store compaction (12 GB of app-chain data per node by the end) are
  candidates.

### Ordered log: run 3 against run 2

| Ingress, offered | Accepted (202) | Finalized/s | Lost | Block interval | p50 / p90 / p99 submit to block (s) | Run 2: finalized/s, lost, p50 |
|---|---|---|---|---|---|---|
| VM, 1,000 | 30,000 | 987.5 | 0 | 1.38 s | 0.99 / 1.98 / 2.36 | 962, 0, 0.99 |
| VM, 2,000 | 60,000 | 2,016.5 | 0 | 1.98 s | 1.27 / 2.10 / 2.37 | 1,901, 0, 1.30 |
| VM, 3,000 | 89,973 | **2,413.6** | **0** | 2.07 s | 5.16 / 7.75 / 8.83 | 841 (collapse), 8,894, 29.6 |
| VM, 2,000 for 90 s | 180,000 (no 429) | **1,728.2** | **0** | 2.81 s | 4.64 / 13.1 / 16.2 | 709, 8,512 (78,888 got 429), 56 |
| all 5, 300 | 9,000 | 287.3 | 0 | 1.36 s | 0.70–1.11 / 1.87–3.28 | 282–298, 0, 1.06–1.39 |
| all 5, 1,000 | 30,001 | **964–995** | 0 | 1.94 s | 1.01–1.28 / 1.83–2.08 | 716, 0, 7.3–8.5 |
| all 5, 2,000 | 60,000 | **1,559–1,614** | 0 | 2.96 s | 5.67–6.39 / 8.49–8.93 | 693, 0, 24.7–29.2 |
| all 5, 2,000 for 90 s | 152,246 (27,754 got the soft-limit 429) | 1,331–1,350 | **0** | 3.69 s | 15.6–17.2 / 27.1–27.7 | 470–584, about 13.7 k (88,458 got 429), 64–81 |

Ranges are the two `LoadGen` instances (VM and laptop share of the rate). CPU at VM 2,000/s: `a` 0.58, `b` 0.56 and
`c`–`e` 3.0–3.1 cores. At spread 2,000/s: `a` 0.53, `b` 0.53 and `c`–`e` 2.3–2.5.

### Payments, `published` (steps 50–200 only)

| Offered | Run 3 finalized/s, interval | Run 3 p50 / p95 (s), `b` / `d` | Run 2 finalized/s, interval | Run 2 p50 / p95 (s), `b` / `d` |
|---|---|---|---|---|
| 50 | 49.2, 1.01 s | 1.4 / 1.8, 1.4 / 1.8 | 49.1, 1.12 s | 1.6 / 2.6, 1.4 / 2.6 |
| 75 | 73.9, 1.06 s | 1.4 / 2.1, 1.4 / 2.0 | 73.9, 1.13 s | 1.6 / 2.7, 1.6 / 2.6 |
| 100 | 98.5, 1.08 s | 1.4 / 2.4, 1.6 / 2.4 | 98.4, 1.27 s | 1.6 / 2.9, 1.6 / 2.8 |
| 125 | 123.1, 1.30 s | 1.7 / 2.9, 1.6 / 3.0 | 123.1, 1.12 s | 1.6 / 2.7, 1.6 / 2.8 |
| 150 | 145.8, 1.36 s | 1.8 / 3.1, 1.8 / 3.2 | 147.8, 1.66 s | 2.0 / 3.3, 2.0 / 3.3 |
| 175 | 172.4, 1.95 s | 2.5 / 3.5, 2.6 / 3.6 | 170.0, 2.01 s | 2.5 / 3.5, 2.4 / 3.4 |
| 200 | 197.1, 2.00 s | 2.6 / 3.5, 2.6 / 3.7 | 197.4, 2.10 s | 2.7 / 4.1, 2.7 / 4.3 |

Below the knee, `published` behaves as in run 2. The fixes matter only under backlog.

### CPU per node (cores)

| Step | a | b | c | d (ingress) | e | Run 2, same step: a / b / c, e / d |
|---|---|---|---|---|---|---|
| `member-retention` 250 | 0.30 | 0.35 | 0.78 | 0.85 | 0.74 | 0.33 / 0.41 / 0.69–0.76 / 0.96 |
| `member-retention` 350 | 0.61 | 1.35 | 1.14 | 3.11 | 1.14 | — |
| Sustained 250 | 0.48 | 1.15 | 1.05 | 2.45 | 1.04 | — |
| Sustained 200 | 0.33 | 1.01 | 0.92 | 2.24 | 0.91 | — |
| `published` 200 | 0.27 | 0.29 | 0.72 | 0.93 | 0.70 | — |

No node is CPU-bound. Ingress `d` takes the most CPU (admission plus relaying), and `b`'s CPU triples under
backlog. App-chain disk after `member-retention` (about 320,000 payments) was 12 GB per node, about 37 KB a payment.

### Problems found in the third run

1. **Sustained latency still degrades in bursts** (performance). Throughput holds at 250/s and 200/s, but p95 is
   30–35 s. In the bursts, VM member execution rises from about 1.6 to about 3 ms a payment (up to 8 ms), and every
   node slows per message at once. The cause is not known yet; the next step is GC logs and store statistics on a VM
   member during a sustained run.
2. **An accepted id with no status while it was still pending.** During the laptop's sleep, `b` answered 404 with no
   `status` for 3,644 ids it had accepted in `published` 250/s, while its `own_pending` gauge read 2,557. The
   partition and sleep make this inconclusive. All five nodes later converged at the same height, but whether those
   payments were finalized was not audited before the nodes were stopped. It should be checked under a controlled
   partition.
3. **The laptop must stay awake.** A closed lid on battery put it into clamshell sleep, which dropped every SSH
   tunnel. Run the pilot on AC power with sleep disabled, or with the proposer site on a server.

### What did not run (third run)

The laptop went into clamshell sleep on battery at 19:20:19, during `published` 250/s, and stayed asleep. All its
SSH connections (the tunnels and the control master) dropped, and the laptop nodes and generator ran only during
short dark-wake windows.

- **`published` 250 and 300/s and the sustained 200 and 250/s.** The 250/s step is invalid: the VM trio carried the
  chain without the laptop pair, and `b`'s generator froze. The run was stopped there.
- **The VM-only (`vmonly`) wedge check.** The script is ready (`console/vmonly-run.sh`: 60 s steps with 15 s idle
  gaps and a 5 s height tracker of all five nodes), but it needs the laptop pair awake. The unplanned partition in
  `published` gave some evidence instead: after about 70 minutes cut off, the laptop pair caught up to the VM trio
  (62 and 59 catch-up log lines on `a` and `b`), where run 2's minority stayed wedged.

### Evidence (third run)

`/Users/satya/work/bloxbean/yano-x-drill-evidence/m4a/wan-cluster/run3/`. `retention/`, `published/` and `orders/` each
hold:

- `pilot/`: steps, generator outputs, samples, blocks, metrics before and after each step, `stale-seq.tsv`,
  `resources.tsv` with the laptop's load rows, `engine-<node>.log`, `block-breakdown.json` (`retention`, `orders`),
  `run3-table.txt` (per-step summary), `audit.tsv` with `audit-<step>-<node>.json(l)` and the gzipped
  `accepted-<step>-<node>.tsv` (every 202);
- `member-keys.txt`;
- the node logs (gzipped) and arguments, with signing keys redacted.

Also: `orders/LoadGen.java`, `orders/pilot/orders-<step>-{vm,lap}.txt`, `console/` (console output and the run
scripts) and `zip.sha256`.

## Fourth run (2026-12-07/08): the remaining steps, the ordered-log comparison, #134, #136, VM-proposer payments

### Summary of the fourth run

- **No accepted message was lost.** Every 202 was audited with `GET messages/{id}` on its ingress node (all steps except
  the first, 300/s, step of each VM-proposer chain): 731,108 accepted payments across `published`, `member-retention`,
  the two controlled partitions, the VM-only batches and the VM-proposer step-ups, all `FINAL`. `stale_seq`,
  `pool_full`, `stale_purged`, `own_orphaned`, `own_dropped_stale`, `own_expired` and `messages_resequenced_total`
  stayed at 0 on every node that could be read; the only drops were `pool_soft_limit` (the 429 answers). Every
  ordered-log step finalized 100 % of its 202s.
- **#134 (stuck minority): no wedge.** On a fresh `vmonly` chain (proposer `c`, ingress `d` and `e`), ten batches
  with 12–15 s idle gaps left laptop nodes `a` and `b` at most 12.6 s behind the highest node (during `prepare`, where
  run 2 wedged), and all five nodes ended at height 64 with the same state root, anchored to 64.
- **#136 (status of accepted ids): no bare 404.** In two controlled partitions (laptop node `b` alone, and the whole
  laptop site), `b` answered 404 with `status: PENDING` for every id it had accepted and not yet finalized (18,956
  answers during the cuts), never a bare 404, and every id reached `FINAL` after the heal. Run 3's 3,644 bare 404s
  came with the machine asleep; they did not reproduce without the sleep.
- **Cluster-B-style ordered log: the study's numbers hold for 30 s steps.** 3 nodes (2 VM, 1 laptop, proposer on the
  VM, threshold 2): 1,014 and 3,037 msg/s at 1,000 and 3,000 offered for 30 s with p50 0.49 s (study: 984 / 1,969 /
  2,953, p50 0.49 s); the 30 s step at 2,000 lost 20 s to an idle-gap view change. For 90 s, 1,000 and 2,000 msg/s
  hold (999 and 1,999, p50 0.5 s, p95 0.95 s);
  3,000 held on a fresh chain (2,997, p50 0.49 s) and saturated at about 2,540 msg/s on the chain that had run the
  other steps. **But the laptop follower does not keep up** at 1,000 msg/s and above: it fell 14–90 blocks behind and
  catches up 50 blocks at a time over the VM-to-laptop link (about 100 KB/s per flow).
- **Proposer location (5 nodes, ordered log at 3,000/s):** with the proposer on the VM, 2,524 msg/s for 30 s (p50
  3.9 s) and 2,644 msg/s for 90 s (p50 2.7 s, no 429); run 3 with the proposer on the laptop: 2,414 msg/s for 30 s
  (p50 5.2 s). The 3-node layout with the VM proposer held 3,000/s with p50 0.49 s, so node count and the 5-node
  threshold, not proposer location, are what cost the most.
- **VM-proposer payments ceiling: 400/s offered, 378–396/s finalized.** 3 nodes: 378/s at 400 (p95 9.7 s for VM
  ingress), 385/s at 500 with 6,787 soft-limit 429s; 5 nodes: 396/s at 400 (p50 3.3 s), 370/s at 500 with 7,625
  429s. Sustained 320/s for 5 minutes held on both (318.6/s and 317.6/s, all 96,000 `FINAL` each, drained in
  3–5 s). Run 3's laptop proposer reached 344/s at 350 offered on 5 nodes. The VM proposer builds a
  payment in 1.1–1.4 ms (laptop proposer: 0.5–0.8 ms), but the certificate forms on the VM without a WAN round.
- **`published` 250 and 300/s and the sustained runs (left over from run 3):** 221 and 288/s in the 90 s steps
  (p50 5.6–6.5 s); sustained 200/s held (197.8/s, all 72,000 `FINAL`, p50 6.8–7.1 s, p95 21–24 s); sustained 250/s did
  not (212/s, 5,000-message blocks every 11.7 s, 10,267 soft-limit 429s, p50 21–50 s), with no accepted payment lost.
- **Latency bursts: not GC, not compaction.** On VM member `d`, the slowest quarter of blocks spent 4–7 % of their
  execution in GC pauses (longest pause 30 ms; 54 ms in `published`) and ran no slower when a store compaction overlapped them; the VM was 88 %
  idle. A 4 GB heap instead of 2 GB changed nothing. What tracks the slowdown is block size: a payment costs
  0.84–0.90 ms in blocks of 500–1,000 and 1.2–1.3 ms in blocks above 2,000, so a slow block makes the next block
  larger and slower.
- **New problems.** (1) After an idle gap longer than the 10 s round timeout, the next height moves to view 1, so the
  first block after idle comes from the view-1 leader (laptop node `b` on `vmonly`) or after a 10–13 s stall; in the
  ordered log the configured proposer did not propose for 13 s after load resumed. (2) The VM-to-laptop path is the
  limit for laptop followers and for the laptop proposer's certificate (the VM members commit 0.8–1.8 s after the
  proposal, the laptop proposer 0.4–1.7 s later still). (3) The app-chain store keeps its write-ahead logs: on VM member `d`, 3.6 GB of WAL
  files beside 3.0 GB of tables, because one column family is flushed often and the others rarely. (4) The
  `member-retention` ramp ran with the laptop at a 1-minute load average of about 16 (unrelated jobs), and was stopped
  after 175/s; it is not comparable with run 3.

### What was run (fourth run)

| | |
|---|---|
| Build | Branch `perf/m4a-wan-cluster` at `d16270f80`: run 3's build plus PR #137 (committed heights' consensus records deleted from `app_meta`). Every run in this section used this one build |
| ZIP | `yano-x-jvm-0.1.0-pre6.zip`, sha256 `52cd01b47deeb6f1dc9284cca8d48698b9b96b2e815ff2e1833670db1e1e930f`, built as in run 3 (`:distribution:jvm:yanoXJvmDistZip -PyanoVersion=0.1.0-pre23-gossip-SNAPSHOT -PyanoJvmDist=…/yano-0.1.0-pre23-gossip.zip -PuseMavenLocal=true`) |
| L1 | Yaci DevKit as before, on a fresh devnet (its slot zero is 2026-12-07 13:16:41 UTC). DevKit's indexer was not usable for this run, so an L1-only Yano node on the laptop (HTTP 7598) served the harness's L1 queries (`DEVKIT_STORE`, `DEVKIT_STORE_PORT`), and every node started from a synced copy as before |
| Chains | New deployments: `wan-published-4` (seed salt 0xa1), `wan-retention-4` (0xa2), `wan-vmonly-4` (0xa3), `wan-vmprop3-4` (0xa6), `wan-vmprop5-4` (0xa7); ordered-log `orders` on 3 nodes (0xa4, twice: `orders3` and the fresh repeat `orders3b`) and on 5 nodes (0xa5). Payments chains as before: 1 s blocks, at most 5,000 messages, pool 10,000, `member-retention` unless named `published` |
| Hosts | The same laptop and VM, VM nodes `-Xmx2g`, every node with `-Xlog:gc*`. Laptop 1-minute load average p50 5.7 in `published` and 16.1 in `member-retention` (other jobs on the laptop). RTT through the jump host 0.33–0.41 s with spikes to 0.7–1.4 s; one VM-to-laptop flow 8 MB in 77 s (about 104 KB/s) |
| Harness changes | `LOCAL_NODES`/`REMOTE_NODES` (3-node layouts), `RUN_TAG`, `GC_LOG=1`, `AB_RELAY=1` with `partition`/`heal` (a controlled partition: the node's SSH tunnels closed and the a–b link through a local relay stopped; `PARTITION_KEEP_RELAY=1` cuts the whole laptop site), `LG_CONC`, `DEVKIT_STORE_PORT`, remote metrics read on the VM, tunnel retries, `INGRESS_OVERRIDE`/`THRESHOLD` on `vmonly` for the VM-proposer layouts, and `GW_TP_LIVE_ACCEPTED=1` (`tp load` appends each 202 as it arrives, so the partition test can poll the ids) |

### Payments, `published`: the steps run 3 could not finish

| Offered | Run 4 finalized/s, interval (largest block) | Run 4 p50 / p95 (s), `b` / `d` | Run 3 | Run 2 |
|---|---|---|---|---|
| 200 (first step on the chain) | 197.1, 2.91 s (1,384) | 4.0 / 9.4, 3.4 / 10.3 | 197.1, 2.00 s; 2.6 / 3.5, 2.6 / 3.7 | 197.4, 2.10 s; 2.7 / 4.1 |
| 250 | 221.4, 3.94 s (1,808) | 6.5 / 12.3, 5.6 / 13.1 | not run (laptop asleep) | 240.4, 2.50 s; 3.5 / 5.4 |
| 300 | 288.1, 3.22 s (2,364) | 5.7 / 12.5, 6.3 / 13.1 | not run | 295.6, 4.71 s; 7.0 / 17.3 |
| **Sustained 200, 360 s** | **197.8**, 4.52 s (4,288); no 429 | 7.1 / 24.3, 6.8 / 20.8 (max 34 s) | not run | — |
| **Sustained 250, 360 s** | **212.3**, 11.7 s (5,000); 10,267 soft-limit 429s (11.4 %) | 49.7 / 94.6, 20.9 / 36.1 | not run | — |

- Every 202 was `FINAL` in every step (79,733 in sustained 250, 72,000 in sustained 200). The only drops were
  `pool_soft_limit`, 8,148 on `b` in sustained 250.
- 31 change sets were published (p50 1.3 MB, max 7.3 MB); 18 co-sign rounds timed out below threshold and were
  retried.
- **Where the time goes** (from the node logs; the certified-block breakdown needs a running node): the VM members
  commit 0.8–1.8 s after the proposal and the laptop proposer `a` 1.6–3.5 s after it, so 0.4–1.7 s a block is the
  VM-to-laptop return of the votes (run 3: 0.1–0.4 s). Execution per payment matches run 3: `a` 0.40–0.68 ms, `b`
  0.25–0.52 ms, VM members `c`, `e` 1.1–1.6 ms.

### Payments, `member-retention` (stopped after 175/s)

This chain carried the partition tests and a ramp from 50/s. The ramp ran with the laptop's load average at 16 (p50;
an unrelated indexer and VM were busy), and was stopped after the 175/s step; the sustained 250/s run and its capture
moved to the VM-proposer chain below.

| Offered | Finalized/s, interval (largest block) | p50 / p95 (s), `b` / `d` | Run 3 |
|---|---|---|---|
| 50 | 48.5, 2.16 s (181) | 2.9 / 5.1, 2.6 / 5.3 | 49.2, 1.05 s; 1.4 / 2.1 |
| 75 | 73.6, 1.96 s (188) | 2.6 / 3.5, 2.4 / 3.6 | 73.8, 1.10 s; 1.4 / 2.4 |
| 100 | 94.1, 2.88 s (571) | 4.1 / 9.4, 3.5 / 8.4 | 98.5, 1.28 s; 1.6 / 2.9 |
| 125 | 117.7, 5.15 s (1,250) | 9.2 / 14.4, 7.0 / 13.6 | 123.2, 1.30 s; 1.6 / 3.1 |
| 150 | 123.4, 5.30 s (2,567) | 26.3 / 40.9, 10.4 / 22.4 | 147.6, 1.57 s; 2.0 / 3.1 |
| 175 | 173.1, 3.57 s (2,298) | 5.3 / 8.0, 4.6 / 7.4 | 171.5, 1.98 s; 2.4 / 3.3 |

Per-message execution matched run 3 (`a` 0.58–1.13 ms, `b` 0.39–0.88 ms, VM members 1.4–3.6 ms), but the proposer
committed 0.8–1.3 s after the VM members did (run 3: 0.2–0.4 s): the votes' return to the busy laptop, as in
`published`. All 60,750 accepted payments were `FINAL`.

### #136: the status of accepted ids under a controlled partition

`b` took 20/s and `d` 20/s for 180 s; at +30 s `b` was cut off for 74 s (its six SSH tunnels closed and the a–b relay
stopped; the tunnels took about 30 s more to come back), or, in the second test, both laptop nodes were cut off from
the VM site for 72 s (a–b kept). Every id `b` answered 202 for was asked on `b` every 4 s until it was final.

| | `b` alone | the laptop site (`a` and `b`) |
|---|---|---|
| 202s on `b` / on `d` | 3,600 / 3,600 | 3,600 / 3,600 |
| Answers during the cut: 404 `PENDING` / 200 | 9,558 / 294 | 9,398 / 353 |
| **Bare 404 (no `status`)** | **0** | **0** |
| `RESEQUENCED` / 410 `DROPPED_STALE` | 0 / 0 | 0 / 0 |
| Audit after the heal | all 7,200 `FINAL` | all 7,200 `FINAL` |
| `b` `own_pending` max | 2,329 | 2,088 |
| `own_orphaned` / `resequenced` / `own_expired` / `own_dropped_stale` | 0 / 0 / 0 / 0 | 0 / 0 / 0 / 0 |
| Heights | `b` stayed at 77 while the others reached 125; 129 on all five 17 s after the tunnels returned | the VM trio went from 164 to 170 in the cut (the proposer was on the laptop); all five at 189 with one root after |

Verdict: the bare 404s of run 3 do not come from a partition. During the cut `b` keeps every accepted id in its
own-pending set and answers `PENDING`; after the heal, catch-up and relay finalize them. The sleep case (process
frozen, clock jump, then expiry or a generation restart) is the remaining candidate and was not reproduced here.

### #134: the VM-only stuck-node check

`vmonly` (proposer `c`, ingress `d` and `e`, threshold 3), a fresh chain. Heights of all five nodes every 2 s from
the start, through `prepare` (where run 2 wedged) and ten batches: 5 s at 60/s and 3 s at 100/s alternately, each
followed by 12–15 s idle.

| | Run 4 | Run 2 |
|---|---|---|
| Laptop nodes `a`, `b` behind the highest node, max | 12.6 s (height 17, during `prepare`) | wedged at height 15 for good |
| End | all five at height 64, root `d003726e…`, anchored to 64 | `a`, `b` at 15, the VM trio at 688 |
| Batches: 3,000 accepted | all `FINAL` | — |
| Submit to final, p50 per batch | 1.7–6.3 s | 0.6–1.0 s (continuous load) |

Verdict: no stuck node. The latency of the batches shows the idle-gap problem: during each idle gap the height went
to view 1, whose leader is laptop node `b`, so the first block of every batch was proposed across the WAN (17 view
changes in 9 minutes; with no load at all the views escalated to 4 within about 2.5 minutes, with growing
timeouts).

### Ordered log: the cluster-B comparison

Cluster B of the 2026-11-25 study: 2 VM nodes and 1 laptop node, the proposer on the VM, threshold 2 of 3 (majority),
VM ingress (`LoadGen.java`, concurrency 64, 128-byte node-signed messages). Run 4 used the same layout (`c` and `d`
on the VM, proposer `c`, `a` on the laptop) on its own fresh chain.

| Offered (VM ingress) | 30 s: finalized/s, p50 / p95 | 90 s: finalized/s, p50 / p95, 429s | Study, cluster B (30 s) |
|---|---|---|---|
| 1,000 | **1,013.7**, 0.49 / 0.94 s | 998.7, 0.50 / 0.95 s, 0 | 984 (p50 0.49 s) |
| 2,000 | 2,947.5 over 19 s, 15.5 / 18.6 s (a 20 s stall, 4,666 429s) | **1,999.4**, 0.51 / 0.96 s, 0 | 1,969 |
| 3,000 | **3,037.3**, 0.49 / 0.94 s | 2,539.1, 8.2 / 13.1 s, 13,502; on a fresh chain (`orders3b`): **2,996.6**, 0.49 / 0.95 s, 0 | 2,953 |
| 4,000 | 2,528.0, 8.4 / 13.4 s, 13,753 (saturated) | — | 2,525 (cluster A) |

- Every accepted message was finalized (100 % in all 11 steps). The only drops were `pool_soft_limit`.
- The 2,000/s 30 s step lost its first 20 s to the idle-gap view change (below): the configured proposer `c` did not
  propose for 13 s after the load started, and view 1 was installed 46 s after the previous commit.
- **The laptop follower falls behind.** At 1,000 msg/s and above, `a` received proposals tens of seconds late and
  caught up in batches of 50 blocks; it was 14 blocks behind at 1,000/s, 90 behind after 4,000/s, and still 50 behind
  4 minutes later. The study reported that its laptop follower kept up. The proposals for 1,000 msg/s need about
  0.3 MB/s on the VM-to-laptop link, which carries about 0.1 MB/s per flow.

**Proposer location on 5 nodes** (threshold 3, VM ingress on `c`, `d`, `e`, concurrency 128, fresh chain):

| 3,000/s | Run 4, proposer `c` (VM) | Run 3, proposer `a` (laptop) | Run 2, proposer `a` |
|---|---|---|---|
| 30 s | 2,523.8/s, p50 3.9 s, p95 6.8 s, interval 1.98 s | 2,413.6/s, p50 5.2 s, p90 7.8 s, interval 2.07 s | 841/s (collapse) |
| 90 s | 2,644.3/s, p50 2.7 s, p95 10.9 s, no 429 | — | — |

Moving the proposer to the VM gives about 5 % more throughput and 1–2 s lower p50 on 5 nodes; the 3-node layout with
the same VM proposer and threshold 2 holds 3,000/s at p50 0.49 s. With 5 nodes the certificate needs all three VM
members, and the 30 s step on a fresh chain starts with the cold-start blocks. Both laptop nodes ended 67 blocks
behind (22 against 89).

### VM-proposer payments

The payments chain on the cluster-B layout: `c` (proposer) and `d` on the VM, `a` on the laptop, threshold 2, so the
certificate forms on the VM. `member-retention`, a fresh chain `wan-vmprop3-4`; half of the load to `a` (laptop) and
half to `d` (VM), as in the retention runs. 90 s steps from 300/s, stopping at the first step whose finalized rate
fell more than 10 % below the offered rate or whose backlog took more than 30 s to drain; then 300 s at 80 % of the
ceiling. Latency is measured where the payment was submitted; the laptop figures include `a`'s lag in applying the
blocks it receives over the VM-to-laptop link, so the VM ingress figures are the chain's.

| Offered | 202 / 429 | Finalized/s | Interval (largest block) | Proposer `c` per payment | p50 / p95, VM `d` | p50 / p95, laptop `a` | Drained after |
|---|---|---|---|---|---|---|---|
| 300 | 27,000 / 0 | 293.7 | 1.26 s (2,870) | 1.06 ms | 1.2 / 6.9 s | 18.6 / 34.6 s | 16 s |
| **400** | 36,000 / 0 | **378.1** | 2.44 s (2,848) | 1.20 ms | 4.1 / 9.7 s | 18.4 / 27.1 s | 15 s |
| 500 (failed) | 38,213 / 6,787 | 385.2 (77 %) | 6.38 s (4,101) | 1.38 ms | 15.0 / 21.2 s | 15.6 / 22.0 s | 14 s |
| **Sustained 320, 300 s** | 96,000 / 0 | **318.6** | 3.09 s (3,253) | 1.32 ms | 4.7 / 14.5 s | 9.5 / 16.9 s | 5 s |
| Sustained 320, 4 GB heaps | 94,137 / 1,863 | 312.2 | 3.99 s (4,055) | — | 8.3 / 23.2 s | 18.4 / 32.2 s | — |

- **Ceiling: 400/s offered, about 380/s finalized**; 500/s finalized 385/s with soft-limit 429s. The 202 audits of
  400/s, 500/s and both sustained runs: every 202 `FINAL` (36,000; 38,213; 96,000; 94,137). The drop counters stayed
  at 0 apart from `pool_soft_limit` (4,249 on `a`, 2,538 on `d`, the 500/s 429s); all three nodes ended at height 248
  with one root.
- **Against run 3's laptop proposer** (5 nodes, threshold 3): 294.9/s at 300 (p50 4.7–4.8 s), 344.2/s at 350 and
  243.1/s sustained at 250. The VM proposer pays 1.1–1.4 ms a payment against 0.5–0.8 ms on the laptop, but needs no
  WAN round for its certificate (the proposer commits 0.16–0.67 s after its proposal at 300–400/s and in the
  sustained run), so the 3-node VM layout reaches about 10 % more and holds 320/s for 5 minutes with p50 4.7 s.
- **5 nodes** (`wan-vmprop5-4`: `c` proposer, `d`, `e` on the VM, `a`, `b` on the laptop, threshold 3, so the
  certificate is the three VM members; half the load to `b`, half to `d`, as in the retention runs):

| Offered | 202 / 429 | Finalized/s | Interval (largest block) | Proposer `c` per payment | p50 / p95, VM `d` | p50 / p95, laptop `b` | Drained after |
|---|---|---|---|---|---|---|---|
| 300 | 27,000 / 0 | 296.4 | 1.00 s (363) | 1.04 ms | 1.2 / 1.6 s | 2.4 / 5.3 s | 3 s |
| **400** | 36,000 / 0 | **395.6** | 2.36 s (1,252) | 1.20 ms | 3.3 / 5.5 s | 4.1 / 6.2 s | 5 s |
| 500 (failed) | 37,375 / 7,625 | 369.6 (74 %) | 6.70 s (4,099) | 1.39 ms | 15.6 / 21.4 s | 16.3 / 21.8 s | 13 s |
| **Sustained 320, 300 s** | 96,000 / 0 | **317.6** | 3.55 s (3,768) | 1.35 ms | 7.5 / 16.9 s | 8.5 / 18.9 s | 3 s |

  Every 202 of 400/s, 500/s and the sustained run was `FINAL`; drops only `pool_soft_limit` (4,460 on `b`, 3,165 on
  `d`); all five ended at height 252 with one root. The VM members commit 0.27–0.78 s after the proposal below the
  ceiling and the laptop members 1.0–1.5 s after it; the laptop members validate at 1.2–1.8 ms a payment here (the
  laptop was busy), the VM members at 0.6–0.9 ms. With the certificate formed on the VM, the 5-node chain reaches the
  same ceiling as the 3-node one, and its latency at 300–400/s is lower than with a laptop proposer (run 3: p50
  2.7–4.8 s at 250–300/s).

### The latency bursts: GC, compaction and block size

During the sustained 320/s run (and again with 4 GB heaps) the capture recorded, every second, `jstat -gcutil` of
`c` and `d`, `vmstat` and `iostat` on the VM, the GC logs (`-Xlog:gc*`) and the RocksDB `LOG` of each VM node.
`correlate.py` (evidence `console/`) takes each block's window on member `d`, from the proposal to `d`'s `Prepared`,
and sums the GC pauses, store flushes and compactions and the host CPU inside it.

| Member `d`, blocks of | 500–1,000 | 1,000–2,000 | over 2,000 |
|---|---|---|---|
| Execution per payment, 2 GB heap | 0.84 ms | 1.14 ms | 1.22 ms |
| Execution per payment, 4 GB heap | 0.90 ms | 1.01 ms | 1.29 ms |
| Share of the window in GC pauses (2 GB / 4 GB) | 1.4 % / 0.8 % | 3.7 % / 2.8 % | 7.4 % / 4.8 % |

- **Compaction is not it:** blocks that overlapped a compaction ran at 0.975 ms a payment, the others at 0.997 ms
  (4 GB: 1.02 and 1.04 ms). There were 57 flushes and compactions in the 5 minutes.
- **GC is busy but not the cause:** on the 2 GB heap `d` ran about 5 young collections and one concurrent cycle a
  second, with the old generation at 74 % (p50, up to 100 %), yet the longest pause was 30 ms (54 ms in `published`)
  and pauses took at most 7 % of the slow blocks. Doubling the heap did not change the throughput or the bursts.
- **The host is idle:** 6–12 % user CPU of 32 vCPUs, no I/O wait, steal under 1 %.
- **Block size is what tracks the slowdown:** per payment, a block above 2,000 messages costs about 45 % more on the
  member than one of 500–1,000. The same holds in `published` sustained 250 (VM members 1.15–1.58 ms in the faster
  blocks, 2.5–3.2 ms in the slowest quarter). Since a slow block lets the pool grow and makes the next block larger,
  the bursts feed themselves; the per-block costs that grow with the block (state reads and writes, the MPF update,
  the receipts) are the next thing to profile.
- Store sizes on `d` after about 300,000 payments: 3.6 GB of write-ahead log files beside 3.0 GB of table files.

### Problems found in the fourth run

1. **The first block after an idle gap waits for a view change** (latency). When a height sees no message for longer
   than the round timeout (10 s), the members time out the view; when load resumes, the first block comes from the next
   view's leader (laptop `b` on `vmonly`, so across the WAN) or only after the view change completes (13 s in the
   ordered log, where the configured proposer `c` did not propose after load resumed). With no load the views escalate
   (view 4 after about 2.5 minutes, with growing timeouts). This is the "one view change per step" of runs 2 and 3.
2. **The VM-to-laptop path limits laptop members** (latency, liveness of followers). It carries about 0.1 MB/s per
   flow; the laptop proposer learns of its certificate 0.4–1.7 s after the VM members, and laptop followers of a VM
   proposer fall behind at 1,000 ordered-log msg/s or about 300 payments/s and catch up in 50-block batches.
3. **Per-payment execution grows with block size** (performance): see the bursts above.
4. **The app-chain store keeps its write-ahead logs** (disk): `max_total_wal_size` is 0, `mpf_nodes` flushes often
   and the other column families rarely, so the WAL files are never released (3.6 GB against 3.0 GB of tables on `d`;
   6.5 of 12 GB in run 3). Limiting the total WAL size in the store options should release them.
5. **`published` sustained 250/s does not hold** across the WAN today (212/s, 11 % 429s); sustained 200/s does.
6. **The harness**: `env -i` loses the SSH agent, so tunnels silently failed once and the VM nodes gave up on L1
   (fixed by passing `SSH_AUTH_SOCK` and retrying tunnels); the jump host refuses bursts of new SSH connections.

### What did not run (fourth run)

- The `member-retention` steps 200–350/s and its sustained 250/s run, because of the laptop's load (above). The
  burst capture ran on the VM-proposer chain instead.
- The certified-block breakdown (`wan-block-breakdown.py`) for `published`: the nodes had been stopped. The per-block
  figures above come from the node logs.
- `published` on the VM-proposer layout (optional; not run).

### Evidence (fourth run)

`/Users/satya/work/bloxbean/yano-x-drill-evidence/m4a/wan-cluster/run4/`: `published/`, `retention/` (with
`pilot/part-b/` and `pilot/part-site/`: `status-b.jsonl` with every answer, `counters.tsv`, `cut-at`, `heal-at`,
audits), `vmonly/` (`pilot/heights.tsv`, batches, audit, tips), `orders3/`, `orders3b/`, `orders5/` (LoadGen output per
step, blocks, metrics), `vmprop3/` and `vmprop5/` (`pilot/` with `stepup.txt`, `pool.tsv`, `capture-sustain-320/` and
`capture-sustain-320-heap4g/`, `correlate-sustain-320.json`, `block-breakdown.json`; `pilot-4g/`), each with node logs
(gzipped), arguments (signing keys redacted), GC logs and `member-keys.txt`; `console/` (console output, the run
scripts, `status-poller.py`, `correlate.py`, `analyze.py`, `LoadGen.java`) and `zip.sha256`.
