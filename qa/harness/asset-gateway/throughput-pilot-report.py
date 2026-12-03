#!/usr/bin/env python3
"""Summarises one devkit-throughput-pilot.sh run directory (RUN) as JSON: the load steps, resources per 1k payments
over each sustained run, deposit and withdrawal latencies (with the anchor stages from node A's log), the anchor
cadence, and, for a published chain, the publication costs. Usage: throughput-pilot-report.py <RUN>
For wan-cluster-pilot.sh runs set PILOT_NODES (sampled nodes and generators), PILOT_MEMBERS (the members whose
verification lines count) and PILOT_STORES (the store directories under RUN/stores); the defaults are the
three-member DevKit pilot's. Its drop and re-sequencing counters, own pending gauge and stale sender-seq counts per step are reported when
present."""
import glob
import json
import os
import re
import sys
from datetime import datetime

RUN = sys.argv[1]
OUT = os.path.join(RUN, "pilot")
NODES = os.environ.get("PILOT_NODES", "a b c gen").split()
MEMBERS = os.environ.get("PILOT_MEMBERS", "b c").split()
STORES = os.environ.get("PILOT_STORES", "a b").split()


def lines(path):
    if not os.path.exists(path):
        return []
    with open(path) as f:
        return [json.loads(l) for l in f if l.strip().startswith("{")]


def dist(values):
    v = sorted(x for x in values if x is not None)
    if not v:
        return {"n": 0}
    pick = lambda p: v[max(0, -(-int(p * len(v) * 1000) // 1000) - 1)]
    return {"n": len(v), "min": v[0], "p50": pick(0.5), "p95": pick(0.95), "max": v[-1]}


def log_ms(line):
    m = re.match(r"(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}),(\d{3})", line)
    if not m:
        return None
    return int(datetime.strptime(m.group(1), "%Y-%m-%d %H:%M:%S").timestamp() * 1000) + int(m.group(2))


def grep(path, pattern):
    out = []
    if not os.path.exists(path):
        return out
    rx = re.compile(pattern)
    with open(path, errors="replace") as f:
        for line in f:
            m = rx.search(line)
            if m:
                out.append((log_ms(line), m))
    return out


genesis_ms = int(open(os.path.join(RUN, "genesis-time-ms")).read().strip())
report = {"run": RUN}

# ---------------------------------------------------------------- load steps
report["steps"] = lines(os.path.join(OUT, "steps.jsonl"))

# ---------------------------------------------------------------- anchors (node A is the leader)
rounds = grep(os.path.join(RUN, "node-a.log"), r"co-sign round started: app blocks (\d+)\.\.(\d+)")
submitted = grep(os.path.join(RUN, "node-a.log"), r"Script-anchor tx submitted: (\w+) \(app blocks (\d+)\.\.(\d+)")
confirmed = grep(os.path.join(RUN, "node-a.log"), r"Script-anchor CONFIRMED on L1: tx=(\w+), app blocks (\d+)\.\.(\d+)")
anchors = []
for t, m in confirmed:
    lo, hi = int(m.group(2)), int(m.group(3))
    sub = next((ts for ts, s in submitted if int(s.group(3)) == hi), None)
    start = next((ts for ts, r in rounds if int(r.group(2)) == hi), None)
    anchors.append({"from": lo, "to": hi, "roundStartMs": start, "submittedMs": sub, "confirmedMs": t})
cadence = [b["confirmedMs"] - a["confirmedMs"] for a, b in zip(anchors, anchors[1:])]
report["anchors"] = {"count": len(anchors), "confirmIntervalMs": dist(cadence),
                     "blocksPerAnchor": dist([a["to"] - a["from"] + 1 for a in anchors]),
                     "roundToSubmitMs": dist([a["submittedMs"] - a["roundStartMs"] for a in anchors
                                              if a["submittedMs"] and a["roundStartMs"]]),
                     "submitToConfirmSeenMs": dist([a["confirmedMs"] - a["submittedMs"] for a in anchors
                                                    if a["submittedMs"]])}


def covering(height):
    return next((a for a in anchors if a["to"] >= height), None)


# ---------------------------------------------------------------- resources over each sustained (and ramp) run
def cpu_seconds(text):
    parts = text.split(":")
    secs = 0.0
    for p in parts:
        secs = secs * 60 + float(p)
    return secs


samples = []
if os.path.exists(os.path.join(OUT, "resources.tsv")):
    for row in open(os.path.join(OUT, "resources.tsv")):
        f = row.rstrip("\n").split("\t")
        if len(f) >= 5:
            samples.append(f)


def resources(start_ms, end_ms, payments):
    out = {}
    for node in NODES:
        rows = [r for r in samples if r[1] == node and start_ms / 1000 - 10 <= int(r[0]) <= end_ms / 1000 + 10]
        if len(rows) < 2:
            continue
        first, last = rows[0], rows[-1]
        cpu = cpu_seconds(last[3]) - cpu_seconds(first[3])
        wall = int(last[0]) - int(first[0])
        entry = {"cpuSeconds": round(cpu, 1), "avgCores": round(cpu / max(1, wall), 2),
                 "rssMaxMB": round(max(int(r[4]) for r in rows) / 1024)}
        if not node.startswith("gen") and len(f := rows[0]) >= 7:
            heaps = [int(re.sub(r"\D", "", r[5])) // 1024 for r in rows if len(r) > 5 and re.sub(r"\D", "", r[5])]
            disks = [int(r[6]) for r in rows if len(r) > 6 and r[6].isdigit()]
            if heaps:
                entry["heapUsedMB"] = {"min": min(heaps), "max": max(heaps)}
            if len(disks) > 1:
                entry["diskGrowthKB"] = disks[-1] - disks[0]
        if payments:
            entry["cpuSecondsPer1k"] = round(1000 * cpu / payments, 2)
            if "diskGrowthKB" in entry:
                entry["diskKBPer1k"] = round(1000 * entry["diskGrowthKB"] / payments, 1)
        out[node] = entry
    return out


runs = []
for path in sorted(glob.glob(os.path.join(OUT, "load-*.json"))):
    try:
        run = json.load(open(path))
    except ValueError:  # a run still in progress
        continue
    label = run["label"]
    blocks = lines(os.path.join(OUT, f"blocks-{label}.jsonl"))
    payments = sum(b.get("messageCount", 0) for b in blocks)
    runs.append({"label": label, "payments": payments,
                 "resources": resources(run["startMs"], run["submitEndMs"] + 15000, payments)})
report["resources"] = runs

# ---------------------------------------------------------------- deposits
deps = lines(os.path.join(OUT, "deposits.jsonl"))
for d in deps:
    if d.get("slot"):
        d["blockTimeMs"] = genesis_ms + d["slot"] * 1000
        if "recordedMs" in d:
            d["l1BlockToCreditedMs"] = d["recordedMs"] - d["blockTimeMs"]
report["deposits"] = {
    "statuses": sorted({d.get("status", "PENDING") for d in deps}),
    "submitToL1BlockMs": dist([d["blockTimeMs"] - d["submitMs"] for d in deps if d.get("blockTimeMs")]),
    "l1BlockToCreditedMs": dist([d.get("l1BlockToCreditedMs") for d in deps]),
    "l1SeenToCreditedMs": dist([d.get("l1SeenToCreditedMs") for d in deps]),
    "submitToCreditedMs": dist([d["recordedMs"] - d["submitMs"] for d in deps if "recordedMs" in d]),
}

# ---------------------------------------------------------------- withdrawals, with the anchor stages
wd_report = {}
for path in sorted(glob.glob(os.path.join(OUT, "withdrawals*.jsonl"))):
    rows = lines(path)
    for w in rows:
        a = covering(w.get("reservedHeight", 10 ** 12))
        if a and w.get("reservedAtMs"):
            w["reservedToAnchorSubmitMs"] = a["submittedMs"] - w["reservedAtMs"] if a["submittedMs"] else None
            w["reservedToAnchorConfirmSeenMs"] = a["confirmedMs"] - w["reservedAtMs"]
            if w.get("settleBlockTimeMs"):
                w["anchorConfirmSeenToSettleMs"] = w["settleBlockTimeMs"] - a["confirmedMs"]
    key = os.path.basename(path)[:-6]
    wd_report[key] = {"statuses": sorted({w.get("status", w.get("failed", "PENDING")) for w in rows})}
    for field in ("reservedToAnchorSubmitMs", "reservedToAnchorConfirmSeenMs", "anchorConfirmSeenToSettleMs",
                  "reservedToSettleMs", "settleToPaidSeenMs", "reservedToPaidSeenMs", "submitToPaidSeenMs"):
        wd_report[key][field] = dist([w.get(field) for w in rows])
report["withdrawals"] = wd_report

# ---------------------------------------------------------------- publication (published chains)
leader = grep(os.path.join(RUN, "node-a.log"), r"change set (\d+)\.\.(\d+) \((\d+) bytes\) published and read back "
                                                r"from (\d+) stores \(export (\d+) ms, write and read-back (\d+) ms\)")
if leader:
    members = []
    for node in MEMBERS:
        members += [(node, t, m) for t, m in grep(os.path.join(RUN, f"node-{node}.log"),
                    r"own change set (\d+)\.\.(\d+) \((\d+) bytes\) read back from (\d+) stores \(export (\d+) ms, "
                    r"read-back (\d+) ms\)")]
    checkpoints = grep(os.path.join(RUN, "node-a.log"), r"checkpoint at height (\d+) exported(.*?) \((\d+) parts, "
                                                         r"(\d+) entries, (\d+) bytes, (\d+) ms\)")
    attested = grep(os.path.join(RUN, "node-a.log"), r"checkpoint at height (\d+) attested on L1")
    stats = lines(os.path.join(OUT, "pubstats.jsonl"))
    cs = [s for s in stats if s.get("kind") == "change-set"]
    by_bytes = {s["bytes"]: s["entries"] for s in cs}
    per_anchor = []
    for t, m in leader:
        lo, hi, size = int(m.group(1)), int(m.group(2)), int(m.group(3))
        mem = [int(x[2].group(5)) + int(x[2].group(6)) for x in members if int(x[2].group(2)) == hi]
        rnd = next((r for r in anchors if r["to"] == hi), None)
        per_anchor.append({"from": lo, "to": hi, "bytes": size, "entries": by_bytes.get(size),
                           "leaderExportMs": int(m.group(5)), "leaderWriteReadMs": int(m.group(6)),
                           "memberVerifyMaxMs": max(mem) if mem else None,
                           "publishedToRoundStartMs": rnd["roundStartMs"] - t if rnd and rnd["roundStartMs"] else None})
    with open(os.path.join(OUT, "publication-per-anchor.jsonl"), "w") as f:
        for p in per_anchor:
            f.write(json.dumps(p) + "\n")
    report["publication"] = {
        "changeSets": len(per_anchor),
        "changeSetBytes": dist([p["bytes"] for p in per_anchor]),
        "changeSetEntries": dist([s["entries"] for s in cs]),
        "leaderExportMs": dist([p["leaderExportMs"] for p in per_anchor]),
        "leaderWriteReadBackMs": dist([p["leaderWriteReadMs"] for p in per_anchor]),
        "leaderTotalMs": dist([p["leaderExportMs"] + p["leaderWriteReadMs"] for p in per_anchor]),
        "memberVerifyMs": dist([int(x[2].group(5)) + int(x[2].group(6)) for x in members]),
        "memberExportMs": dist([int(x[2].group(5)) for x in members]),
        "memberReadBackMs": dist([int(x[2].group(6)) for x in members]),
        "checkpoints": [{"height": int(m.group(1)), "parts": int(m.group(3)), "entries": int(m.group(4)),
                         "bytes": int(m.group(5)), "exportPublishMs": int(m.group(6))} for _, m in checkpoints],
        "checkpointsAttested": [int(m.group(1)) for _, m in attested],
        "storeBytes": {s: sum(os.path.getsize(p) for p in glob.glob(os.path.join(RUN, "stores", s, "**", "*.ysnap"),
                                                                       recursive=True))
                       for s in STORES},
    }

# ---------------------------------------------------------------- drops (wan-cluster-pilot.sh: per step, per node)
stale = {}
if os.path.exists(os.path.join(OUT, "stale-seq.tsv")):
    for row in open(os.path.join(OUT, "stale-seq.tsv")):
        f = row.rstrip("\n").split("\t")
        if len(f) == 3 and f[2].isdigit():
            stale[(f[0], f[1])] = int(f[2])


def counters(label, node):
    out = {}
    path = os.path.join(OUT, f"metrics-{label}-{node}.tsv")
    if not os.path.exists(path):
        return out
    for row in open(path):
        m = re.match(r"\S+\t(yano_appchain_\w+)(\{[^}]*\})?\s+([0-9.eE+-]+)", row)
        if m:
            reason = re.search(r'reason="([^"]+)"', m.group(2) or "")
            key = m.group(1) + (":" + reason.group(1) if reason else "")
            out[key] = out.get(key, 0) + float(m.group(3))
    return out


drop_steps = []
for label in sorted({k[0][:-len("-before")] for k in stale if k[0].endswith("-before")}):
    entry = {"label": label, "staleSenderSeq": {}, "dropped": {}}
    for node in [n for n in NODES if not n.startswith("gen")]:
        if (label + "-after", node) in stale and (label + "-before", node) in stale:
            entry["staleSenderSeq"][node] = stale[(label + "-after", node)] - stale[(label + "-before", node)]
        before, after = counters(label + "-before", node), counters(label + "-after", node)
        delta = {k: round(v - before.get(k, 0)) for k, v in after.items()
                 if k.startswith(("yano_appchain_messages_dropped_total", "yano_appchain_messages_resequenced_total"))
                 and v - before.get(k, 0) > 0}
        if delta:
            entry["dropped"][node] = delta
        if after.get("yano_appchain_own_pending"):
            entry.setdefault("ownPendingAfter", {})[node] = round(after["yano_appchain_own_pending"])
    drop_steps.append(entry)
if drop_steps:
    report["drops"] = drop_steps

# wan-cluster-pilot.sh audit: the outcome of every 202 on its ingress node (the last audit of a step wins)
audits = {}
if os.path.exists(os.path.join(OUT, "audit.tsv")):
    for row in open(os.path.join(OUT, "audit.tsv")):
        f = row.rstrip("\n").split("\t", 2)
        if len(f) == 3 and f[2].startswith("{"):
            audits.setdefault(f[0], {})[f[1]] = json.loads(f[2])
if audits:
    report["audits"] = audits

print(json.dumps(report, indent=1))
