#!/bin/bash
# ADR-073 V2: redeploy rehearsal on Yaci DevKit's L1.
#   1. A chain built on the base commit runs to a few blocks and stops; the new build refuses its store (marker).
#   2. A chain built on the base commit stops before height 1 commits, with a height-1 vote lock persisted (two of
#      three members up, threshold 3); the new build refuses that store too (tip-0 records).
#   3. The chain is redeployed fresh on the new build; a fourth member starts from an empty store later and catches
#      up from genesis to the same state root.
#
#   BASE_JAR=<base yano-x-jvm>/yano.jar JAR=<new yano-x-jvm>/yano.jar RUN=<dir> qa/adr073/drill/v2-redeploy-rehearsal.sh
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
export SP=${RUN:?set RUN to an empty working directory}
NEW_JAR=${JAR:?set JAR to the yano.jar of the new build}
case "${BASE_JAR:-}" in /*) [ -f "$BASE_JAR" ] || { echo "BASE_JAR does not exist" >&2; exit 2; } ;;
  *) echo "set BASE_JAR to the base build's yano.jar" >&2; exit 2 ;; esac
source "$HERE/../../harness/common.sh"
CHAIN=adr073-v2
source "$HERE/drill-lib.sh"
OUT=$RUN/out
mkdir -p "$OUT"
REFUSED='retained consensus profile is incompatible at tip'
FAILS=()
check() { if [ "$2" = 0 ]; then echo "PASS  $1" | tee -a "$OUT/verdicts.txt"; else echo "FAIL  $1" | tee -a "$OUT/verdicts.txt"; FAILS+=("$1"); fi; }
use_build() { # base | new
  if [ "$1" = base ]; then JAR=$BASE_JAR; else JAR=$NEW_JAR; fi
  DIST=$(cd "$(dirname "$JAR")" && pwd)
}
submit() { curl -s --max-time 3 -X POST "$(api "$1")/app-chain/messages" -H 'Content-Type: application/json' \
  -H "X-API-Key: $APIKEY" -d "{\"topic\":\"orders\",\"body\":\"$2\"}"; }
refused() { # <node> <log>: the node logs the refusal within 10 minutes (it first syncs L1)
  for _ in $(seq 1 120); do grep -q "$REFUSED" "$2" && return 0; sleep 5; done; return 1
}
started() { # <node>: the app chain answers its tip within 30 minutes
  for _ in $(seq 1 360); do [ -n "$(tip "$1")" ] && return 0; sleep 5; done; return 1
}

trap kill_tracked EXIT
assert_ports_free $(for n in "${NODES[@]}"; do echo "$(http "$n") $(n2n "$n")"; done) || exit 2
genesis

# 1. a committed base-build chain (members a, b, c; threshold 2)
NODES=(a b c); THRESHOLD=2; base=$RUN/base-committed; RUN0=$RUN; RUN=$base; mkdir -p "$RUN"; cp -R "$RUN0/genesis" "$RUN/"
use_build base
for n in a b c; do start_member "$n"; done
for n in a b c; do started "$n" || { echo "base node $n did not start"; exit 1; }; done
for i in $(seq 1 10); do submit a "c$i" >/dev/null; sleep 1; done
for _ in $(seq 1 60); do [ "$(tip a)" -ge 5 ] 2>/dev/null && break; sleep 5; done
log "base chain committed: tip a=$(tip a) b=$(tip b) c=$(tip c)"
echo "base-committed tip $(tip a)" >> "$OUT/summary.txt"
for n in a b c; do stop_member "$n"; done
use_build new
start_member a; refused a "$RUN/node-a.log"
check "the new build refuses a base-build store at tip >= 1" $?
grep -m1 "$REFUSED" "$RUN/node-a.log" | cut -c1-400 >> "$OUT/summary.txt"
stop_member a

# 2. a base-build chain stopped at tip 0 with a height-1 vote lock (members a, b, c; threshold 3; c never starts)
NODES=(a b c); THRESHOLD=3; RUN=$RUN0/base-tip0; mkdir -p "$RUN"; cp -R "$RUN0/genesis" "$RUN/"
use_build base
for n in a b; do start_member "$n"; done
for n in a b; do started "$n" || { echo "base node $n did not start"; exit 1; }; done
submit a tip0 >/dev/null; sleep 30
log "base tip-0 chain: tip a=$(tip a) b=$(tip b); view a=$(curl -s "$(api a)/app-chain/status" | jq -c .sequencer.currentView)"
echo "base-tip0 tip a=$(tip a) b=$(tip b)" >> "$OUT/summary.txt"
for n in a b; do stop_member "$n"; done
use_build new
start_member b; refused b "$RUN/node-b.log"
check "the new build refuses a base-build store at tip 0 with height-1 records" $?
grep -m1 "$REFUSED" "$RUN/node-b.log" | cut -c1-400 >> "$OUT/summary.txt"
stop_member b

# 3. fresh redeploy on the new build (members a-d, threshold 3); d starts later from an empty store
NODES=(a b c d); THRESHOLD=3; RUN=$RUN0/redeploy; mkdir -p "$RUN"; cp -R "$RUN0/genesis" "$RUN/"
use_build new
for n in a b c; do start_member "$n"; done
for n in a b c; do started "$n" || { echo "new node $n did not start"; exit 1; }; done
for i in $(seq 1 20); do submit a "r$i" >/dev/null; sleep 1; done
for _ in $(seq 1 60); do [ "$(tip a)" -ge 10 ] 2>/dev/null && break; sleep 5; done
check "the redeployed chain commits on the new build (tip $(tip a))" $([ "$(tip a)" -ge 10 ] 2>/dev/null; echo $?)
start_member d; started d || echo "node d did not start"
target=$(tip a)
for _ in $(seq 1 120); do [ "$(tip d)" -ge "$target" ] 2>/dev/null && break; sleep 5; done
submit a after-d >/dev/null; sleep 10
ha=$(tip a); hd=$(tip d)
ra=$(curl -s "$(api a)/app-chain/blocks/$hd" | jq -r .stateRoot); rd=$(curl -s "$(api d)/app-chain/blocks/$hd" | jq -r .stateRoot)
echo "redeploy tip a=$ha d=$hd root a=$ra d=$rd" >> "$OUT/summary.txt"
check "a fresh member catches up from genesis (d at $hd of $ha, same state root)" \
  $([ "$hd" -ge "$target" ] && [ "$ra" = "$rd" ] && [ "$ra" != null ]; echo $?)
echo "proposers: $(for h in $(seq 1 "$ha"); do curl -s "$(api a)/app-chain/blocks/$h" | jq -r '.proposer[0:8]'; done | sort | uniq -c | tr '\n' ' ')" \
  >> "$OUT/summary.txt"
for n in a b c d; do stop_member "$n"; done
cat "$OUT/summary.txt"
[ ${#FAILS[@]} = 0 ] && echo "VERDICT: PASS" || { echo "VERDICT: FAIL (${FAILS[*]})"; exit 1; }
