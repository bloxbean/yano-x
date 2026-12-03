#!/usr/bin/env python3
"""Per-block latency breakdown of a wan-cluster-pilot.sh run (QA only).

For every block of a load step (pilot/blocks-<label>.jsonl) it reports the proposer and its site, the proposer's
execution (block timestamp to its "Proposed app block" line), each member's "Prepared app block" time after the
proposal (transit plus that member's execution), the proposer's commit time after the proposal (the certificate:
prepares and commits back to the threshold), which members signed the certificate, each member's execution by block size (a laptop member's Prepared time after the
proposal; a remote member's less ONE_WAY_MS of transit), the same per message (perMessageMs), and, per ingress site, the time from a sampled payment's
submission to the timestamp of the block that included it (gossip to the proposer plus the wait for the next build;
the remote generator's clock is the remote host's).

Inputs: RUN/node-{a..e}.log extracts (RUN/pilot/engine-<node>.log: the Proposed/Prepared/committed lines), the
blocks themselves from node a's REST (/app-chain/blocks/{h} and the certified block in /app-chain/evidence/{id}),
and RUN/member-keys.txt ("A <hex>" lines). Log times are local: LOCAL_TZ (+08:00) for a and b, VM_TZ (+01:00) for
c, d and e.

Usage: wan-block-breakdown.py <RUN> <label>... [--base http://localhost:7570/api/v1/app-chain] > breakdown.json
"""
import glob
import json
import os
import re
import sys
import urllib.request
from datetime import datetime, timedelta, timezone

import cbor2

args = [a for a in sys.argv[1:] if not a.startswith("--")]
RUN, LABELS = args[0], args[1:]
BASE = next((a.split("=", 1)[1] for a in sys.argv[1:] if a.startswith("--base=")),
            "http://localhost:7570/api/v1/app-chain")
TZ = {"a": os.environ.get("LOCAL_TZ", "+08:00"), "b": os.environ.get("LOCAL_TZ", "+08:00")}
for n in "cde":
    TZ[n] = os.environ.get("VM_TZ", "+01:00")
SITE = {"a": "laptop", "b": "laptop", "c": "vm", "d": "vm", "e": "vm"}

keys = {}
for line in open(os.path.join(RUN, "member-keys.txt")):
    name, key = line.split()
    keys[key] = name.lower()


def tz(offset):
    sign = -1 if offset.startswith("-") else 1
    h, m = offset[1:].split(":")
    return timezone(sign * timedelta(hours=int(h), minutes=int(m)))


LINE = re.compile(r"^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}),(\d{3}) .*?(Proposed|Prepared|App block committed).*?"
                  r"height=(\d+)")
events = {}  # (node, kind, height) -> ms (first occurrence)
for node in "abcde":
    path = os.path.join(RUN, "pilot", f"engine-{node}.log")
    if not os.path.exists(path):
        continue
    zone = tz(TZ[node])
    for line in open(path, errors="replace"):
        m = LINE.search(line.lstrip("\x1b%G"))
        if not m:
            continue
        t = datetime.strptime(m.group(1), "%Y-%m-%d %H:%M:%S").replace(tzinfo=zone)
        ms = int(t.timestamp() * 1000) + int(m.group(2))
        kind = {"Proposed": "proposed", "Prepared": "prepared", "App block committed": "committed"}[m.group(3)]
        events.setdefault((node, kind, int(m.group(4))), ms)


def get(path):
    with urllib.request.urlopen(BASE + path, timeout=30) as r:
        return json.loads(r.read())


def certified(height):
    block = get(f"/blocks/{height}")
    if not block.get("messages"):
        return None
    first = block["messages"][0]
    mid = first.get("messageId") or first.get("id")
    raw = cbor2.loads(bytes.fromhex(get(f"/evidence/{mid}")["blocksCbor"][0]))
    return raw


def dist(v):
    v = sorted(x for x in v if x is not None)
    if not v:
        return None
    return {"n": len(v), "p50": v[len(v) // 2], "max": v[-1], "min": v[0]}


report = {}
for label in LABELS:
    rows = []
    for line in open(os.path.join(RUN, "pilot", f"blocks-{label}.jsonl")):
        b = json.loads(line)
        h = b["height"]
        raw = certified(h)
        if raw is None:
            continue
        ts, msgs, proposer_key, cert = raw[8], raw[11], raw[12].hex(), raw[14]
        proposer = keys.get(proposer_key, proposer_key[:8])
        signers = sorted(keys.get(s[0].hex(), s[0].hex()[:8]) for s in cert[1])
        senders = {}
        for m in msgs:
            sender = keys.get(m[4].hex(), m[4].hex()[:8])
            senders[sender] = senders.get(sender, 0) + 1
        proposed = events.get((proposer, "proposed", h))
        row = {"height": h, "view": raw[4], "messages": len(msgs), "proposer": proposer, "proposerSite": SITE.get(proposer),
               "certSigners": signers,
               "proposerExecMs": proposed - ts if proposed else None,
               "messagesBySender": dict(sorted(senders.items()))}
        if proposed:
            row["preparedAfterProposalMs"] = {n: events[(n, "prepared", h)] - proposed for n in "abcde"
                                              if (n, "prepared", h) in events}
            row["committedAfterProposalMs"] = {n: events[(n, "committed", h)] - proposed for n in "abcde"
                                               if (n, "committed", h) in events}
        prev = events.get((proposer, "committed", h - 1)) or min(
            (events[(n, "committed", h - 1)] for n in "abcde" if (n, "committed", h - 1) in events), default=None)
        if prev:
            row["prevCommitToBlockTimestampMs"] = ts - prev
        rows.append(row)
    summary = {
        "blocks": len(rows),
        "proposers": {p: sum(1 for r in rows if r["proposer"] == p) for p in sorted({r["proposer"] for r in rows})},
        "views": sorted({r["view"] for r in rows}),
        "messagesPerBlock": dist([r["messages"] for r in rows]),
        "proposerExecMs": dist([r["proposerExecMs"] for r in rows]),
        "prevCommitToBlockTimestampMs": dist([r.get("prevCommitToBlockTimestampMs") for r in rows]),
        "preparedAfterProposalMs": {n: dist([r.get("preparedAfterProposalMs", {}).get(n) for r in rows])
                                    for n in "abcde"},
        "committedAfterProposalMs": {n: dist([r.get("committedAfterProposalMs", {}).get(n) for r in rows])
                                     for n in "abcde"},
        "certSignerSets": {",".join(s): n for s, n in
                           sorted({tuple(r["certSigners"]): sum(1 for x in rows if x["certSigners"] == r["certSigners"])
                                   for r in rows}.items())},
    }
    one_way = int(os.environ.get("ONE_WAY_MS", "175"))
    for lo, hi in ((100, 200), (250, 450), (450, 5000)):
        sized = [r for r in rows if lo <= r["messages"] < hi and "preparedAfterProposalMs" in r]
        if not sized:
            continue
        execs = {}
        for n in "abcde":
            vals = [r["preparedAfterProposalMs"][n] - (one_way if SITE[n] == "vm" else 0) for r in sized
                    if n in r["preparedAfterProposalMs"] and n != r["proposer"]]
            vals += [r["proposerExecMs"] for r in sized if r["proposer"] == n and r["proposerExecMs"] is not None]
            execs[n] = dist(vals)
        summary[f"memberExecMs_{lo}to{hi}msgs"] = {"blocks": len(sized),
                                                   "messages": dist([r["messages"] for r in sized]), "byNode": execs}
    # Per-message execution (ms) on blocks of at least PER_MSG_MIN messages: the proposer's build, and each other
    # member's Prepared time after the proposal (less ONE_WAY_MS for a remote member), divided by the block's size.
    least = int(os.environ.get("PER_MSG_MIN", "50"))
    big = [r for r in rows if r["messages"] >= least]
    per_msg = {"blocks": len(big), "byNode": {}}
    for n in "abcde":
        vals = [r["proposerExecMs"] / r["messages"] for r in big if r["proposer"] == n and r["proposerExecMs"]]
        if vals:
            per_msg["byNode"][f"{n}-proposer"] = {k: (round(v, 3) if isinstance(v, float) else v)
                                                  for k, v in dist(vals).items()}
        vals = [(r["preparedAfterProposalMs"][n] - (one_way if SITE[n] == "vm" else 0)) / r["messages"] for r in big
                if n != r["proposer"] and n in r.get("preparedAfterProposalMs", {})]
        if vals:
            per_msg["byNode"][f"{n}-member"] = {k: (round(v, 3) if isinstance(v, float) else v)
                                                for k, v in dist(vals).items()}
    summary["perMessageMs"] = per_msg
    stamps = {r["height"]: None for r in rows}
    for line in open(os.path.join(RUN, "pilot", f"blocks-{label}.jsonl")):
        b = json.loads(line)
        stamps[b["height"]] = b.get("timestamp")
    for path in sorted(glob.glob(os.path.join(RUN, "pilot", f"samples-{label}-?.jsonl"))):
        site = path[-7]
        if True:
            vals = []
            for line in open(path):
                x = json.loads(line)
                if x.get("height") and stamps.get(x["height"]):
                    vals.append(stamps[x["height"]] - x["submitMs"])
            summary[f"submitToIncludingBlockMs_{SITE.get(site, site)}-{site}"] = dist(vals)
    report[label] = {"summary": summary, "blocks": rows}
print(json.dumps(report, indent=1))
