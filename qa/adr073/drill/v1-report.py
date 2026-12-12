#!/usr/bin/env python3
"""ADR-073 V1 report: reads out/blocks.txt (height timestamp-ms certified-view proposer-prefix messages) and
out/phases.txt (epoch-s label ...), written by v1-fixed-proposer-outage.sh, and prints a Markdown summary."""
import collections
import sys

K = 1024
out, f_prefix = sys.argv[1], sys.argv[2]
blocks = []
for line in open(f"{out}/blocks.txt"):
    h, ts, view, proposer, msgs = line.split()
    blocks.append((int(h), int(ts) / 1000.0, int(view), proposer, int(msgs)))
phases = {}
for line in open(f"{out}/phases.txt"):
    t, label = line.split(maxsplit=1)
    phases.setdefault(label.split()[0], float(t))


def window(start, end):
    return [b for b in blocks if start <= b[1] < end]


def rate(bs):
    if len(bs) < 2:
        return 0.0
    return 60.0 * (len(bs) - 1) / (bs[-1][1] - bs[0][1])


rows = [
    ("healthy, F up", phases["healthy"], phases["stop-F"]),
    ("F down, before the lagging restart", phases["stop-F"] + 60, phases["restart-lagging"]),
    ("F down, lagging member stopped and back", phases["restart-lagging"], phases["restart-lagging"] + 300),
    ("F down, after the lagging restart", phases["restart-lagging"] + 300, phases["restart-F"]),
    ("F down, whole outage", phases["stop-F"], phases["restart-F"]),
    ("F back, until the hand-back", phases["restart-F"], phases["after"]),
    ("after the hand-back", phases["after"], phases["end"] + 1),
]
print("# ADR-073 V1 drill\n")
print("| Window | Minutes | Blocks | Blocks/min | Messages | Proposers | Heights with a view > 0 |")
print("|---|---:|---:|---:|---:|---|---:|")
for name, start, end in rows:
    bs = window(start, end)
    props = collections.Counter(b[3] for b in bs)
    print(f"| {name} | {(end - start) / 60:.1f} | {len(bs)} | {rate(bs):.1f} | {sum(b[4] for b in bs)} | "
          f"{', '.join(f'{p}:{n}' for p, n in props.most_common())} | {sum(1 for b in bs if b[2] > 0)} |")

stop, back = phases["stop-F"], phases["restart-F"]
changed = [b for b in blocks if b[2] > 0]
print("\n## Heights with a view > 0\n")
print("| Height | Time from F stop (s) | View | Proposer | Hand-back height |")
print("|---:|---:|---:|---|---|")
for b in changed:
    print(f"| {b[0]} | {b[1] - stop:.0f} | {b[2]} | {b[3]} | {'yes' if b[0] % K == 0 else 'no'} |")
outage = [b for b in changed if stop <= b[1] < back]
hb = [b for b in outage if b[0] % K == 0]
other = [b for b in outage if b[0] % K != 0]
print(f"\nDuring the outage: {len(outage)} heights with a view > 0; {len(hb)} at hand-back heights; "
      f"{len(other)} elsewhere (heights {', '.join(str(b[0]) for b in other) or 'none'}).")
hand_back_heights = [b[0] for b in blocks if stop <= b[1] < back and b[0] % K == 0]
print(f"Hand-back heights during the outage: {', '.join(map(str, hand_back_heights)) or 'none'}.")

after = [b for b in blocks if b[1] >= back and b[0] % K == 0]
if after:
    h = after[0]
    nxt = [b for b in blocks if b[0] > h[0]][:20]
    print(f"\nFirst hand-back height after F returned: {h[0]}, view {h[2]}, proposer {h[3]} "
          f"({'F' if h[3] == f_prefix else 'not F'}); the next {len(nxt)} heights proposed by "
          f"{dict(collections.Counter(b[3] for b in nxt))}.")
else:
    print("\nNo hand-back height after F returned.")
