# ADR-073 V1: fixed-proposer outage on DevKit

Script: `qa/adr073/drill/v1-fixed-proposer-outage.sh`, report `qa/adr073/drill/v1-report.py`. Run 2026-12-12,
10:00-11:48 local time, on one laptop (Apple M4 Max, OpenJDK 25.0.2) with other JVMs running (load average about 4 at
the start). L1: Yaci DevKit `bloxbean/yaci-cli:0.12.0`, already running and only read (the drill copies its genesis
files and follows it as an L1 client; it was not reset).

| | |
|---|---|
| Build | #204 head `2f97afd33`, `yano-x-jvm-0.1.0-pre6.zip` sha256 prefix `1f8b20791261dbb9`; Yano `0.1.0-pre23-gossip-SNAPSHOT` |
| Chain | `adr073-v1`, fixed mode, 4 members, threshold 3, block interval 1,000 ms, default round timeout (10 s), hand-back interval K = 1024 |
| Members | fixed public test keys; sorted order d `6e7a1cdd`, b `8139770e`, a `8a88e3dd` (F), c `ca93ac17` |
| Ports | HTTP 7600-7603, N2N 13900-13903 |
| Load | one message every 0.2 s, round-robin over the live members' REST APIs (about 3.3-4.4 messages/s) |
| Schedule | 10 min healthy; stop F (node a) for 65 min; at 30 min stop member d for 30 s and restart it; restart F; wait for the next hand-back height; 10 min more |

## Result

The chain kept its healthy rate with F down: **55.9 blocks/min over the 65.2-minute outage against 56.1 healthy**,
with every block of the outage after the first view change proposed by c, the sticky leader. F took leadership back
at view 0 at the first hand-back height after it returned (5120), with no view change. All four members ended at
height 5715 with the same state root (`final-tips.txt`).

| Window | Minutes | Blocks | Blocks/min | Messages | Proposers | Heights with a view > 0 |
|---|---:|---:|---:|---:|---|---:|
| healthy, F up | 10.0 | 560 | 56.1 | 2506 | 8a88e3dd:560 | 0 |
| F down, before the lagging restart | 29.0 | 1626 | 56.0 | 5663 | ca93ac17:1626 | 2 |
| F down, lagging member stopped and back | 5.0 | 240 | 47.8 | 947 | ca93ac17:240 | 1 |
| F down, after the lagging restart | 30.2 | 1732 | 57.4 | 6113 | ca93ac17:1732 | 2 |
| F down, whole outage | 65.2 | 3644 | 55.9 | 12916 | ca93ac17:3643, 8a88e3dd:1 | 6 |
| F back, until the hand-back | 16.6 | 939 | 56.7 | 4410 | ca93ac17:910, 8a88e3dd:29 | 0 |
| after the hand-back | 10.0 | 567 | 56.5 | 2614 | 8a88e3dd:567 | 0 |

(The "F down, before the lagging restart" row starts 60 s after F stopped, so its view changes are 1024 and 2048; the
567 view change counts in the whole-outage row. The windows overlap and are not meant to sum.)

## Every height with a view > 0

| Height | Time from F stop (s) | View | Proposer | Gap after the previous block | Cause |
|---:|---:|---:|---|---:|---|
| 567 | 13 | 1 | c | 12.4 s | F stopped: the one view change of the outage |
| 1024 | 496 | 1 | c | 12.1 s | hand-back height, F down |
| 2048 | 1595 | 1 | c | 12.1 s | hand-back height, F down |
| 2239 | 1803 | 1 | c (origin) | 52.3 s before 2240 | quorum lost while member d restarted |
| 3072 | 2725 | 1 | c | 12.0 s | hand-back height, F down |
| 4096 | 3796 | 1 | c | 12.1 s | hand-back height, F down |

Every other height of the run is view 0. Each hand-back height while F was down cost one round timeout (about 12 s
from the previous block), as ADR-073 §7.2 expects: F leads view 0 there, and c, the sticky leader, leads view 1.

### The two view changes away from hand-back heights

**567, F stops.** `phases.txt` records `stop-F` at 1797041752 (tip 565). F's last block, 566, has the timestamp
1797041752480: F built it in the half second before it shut down, and it committed (this is the one F block in
the outage window of the table). F led view 0 of 567, so the round timed out; the members certified view 1, whose
leader in P(567) = [a, c, d, b] is c. Block 567 (40 messages, the backlog of the timeout) is 12.4 s after 566. From
568 on, c is the recorded proposer of each parent and leads view 0 of every height: there is no further view change
until the next hand-back height, 1024. This is the single view change the ADR expects when F fails.

**2239, the lagging-member restart.** With F down, b, c and d are exactly the threshold of 3, so stopping d stops
commits until it returns. `phases.txt` records the stop of d at 1797043554 (tip 2238) and d ready at 1797043595.
Node d's log after its restart shows the round:

```
10:46:35 Prepared app block: height=2239, view=0, hash=18f70d26…
10:46:46 App-chain round at height 2239 view 0 timed out (3 of 3 prepares)
10:46:46 Installed certified app-chain view 1 at height 2239; leader=6e7a1cdd…
10:46:47 Re-proposed prepared app block: height=2239, view=1, origin view=0, hash=18f70d26…
10:46:47 App block committed: height=2239, hash=18f70d26…
```

c proposed 2239 at view 0 just as d stopped; the round could not finish without d, and by the time d was back and
prepared it, the view-0 round had timed out. The view-1 leader, d, re-proposed the same block (same hash, origin
proposer c, origin view 0, ADR-068), so 2239 keeps c as its proposer and its view-0 timestamp (1.0 s after 2238); the
stall appears as the 52.3 s gap before 2240. c stayed the sticky leader. This view change comes from the lost quorum,
not from the leader rule.

## F's return and the hand-back

F restarted at 1797045665 (tip 4209) and caught up to the chain at about height 4614, roughly 425 s later
(`samples.txt` of the run). While it caught up it logged many `Cert notice for height … but no matching pending
round` warnings, which are harmless. It proposed nothing before the hand-back: between its restart and height 5119
every block is by c at view 0.

The 29 F blocks in the "F back, until the hand-back" row are heights **5120-5148**, all after the hand-back
(`blocks.txt`): 5120 is the hand-back height (5 × 1024), F proposed it at view 0, 0.3 s after 5119, with no view
change, and F is the recorded proposer of every block from 5120 to the end of the run (5715). The window closes at the
`after` phase (tip 5148), which the drill marks once the tip has passed 5140.

## Other observations

- Outside the view changes, the gap between two blocks is sometimes 3-6 s (96 times in the run, at view 0). It happens
  in the healthy phase too (heights 96, 147, 197, …), so it comes from the load loop and block building on this
  shared machine, not from the outage.
- The only ERROR lines in the node logs are the startup notice of a node with an empty L1 store.

## Evidence

`m2-evidence/v1/`: `report.md` (the drill's report), `phases.txt` (phase times, unix seconds), `final-tips.txt`
(each member's final height and state root), `blocks.txt` (every block: height, timestamp ms, certified view,
proposer prefix, messages).
