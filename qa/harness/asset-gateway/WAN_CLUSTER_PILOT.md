# The WAN cluster pilot (ADR-059 M4a)

`wan-cluster-pilot.sh` repeats the DevKit throughput pilot ([`DEVKIT_THROUGHPUT_PILOT.md`](DEVKIT_THROUGHPUT_PILOT.md))
on five members at two sites: two on this laptop and three on a remote VM. It is for QA only; every key is a fixed
public devnet key. This file records the first run (2026-12-02/03). Only the `member-retention` configuration was
measured. The `published` run and the comparison with the proposer and ingress on the VM did not run; see "What did
not run".

## Summary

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

## What did not run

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
