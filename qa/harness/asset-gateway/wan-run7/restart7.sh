#!/bin/bash
# restart7.sh <tag> <old phase> <new phase> <threads> <poc> [min] [speculation]: run 6's restart6.sh plus
# SPECULATION (yano.app-chain.block.speculation: off, shadow or leader; empty: the node default, off). Stops the
# sampler and the nodes (data kept), restarts them, starts the sampler for the new phase, and records the tips before
# and after (parity-<old>-<new>.txt). Shadow is for the qualification phase Q only, never a throughput phase.
TAG=$1 OLD=$2 NEW=$3; export PARALLEL_THREADS=$4 PROPOSE_ON_COMMIT=$5 MIN_INTERVAL_MS=${6:-} SPECULATION=${7:-}
if { [ "$SPECULATION" = shadow ] || [ "${PARALLEL_MODE:-}" = shadow ]; } && [ "$NEW" != Q ]; then
  echo "REFUSED: shadow (block.speculation or execution.parallel.mode) runs only in the qualification phase Q"; exit 2
fi
source /Volumes/data2/yano-try/wan7/env-$TAG.sh
PHASE=$OLD; source /Volumes/data2/yano-try/wan7/common7.sh
echo "before stop ($OLD)"; tips | tee $RUN/parity-$OLD-$NEW.txt
bash $H sample-stop; bash $H collect; bash $H stop
PHASE=$NEW; source /Volumes/data2/yano-try/wan7/common7.sh
bash $H start || { echo START-FAILED; exit 1; }
bash $H sample-start
sleep 10
echo "after start ($NEW: threads $PARALLEL_THREADS, propose-on-commit $PROPOSE_ON_COMMIT, min ${MIN_INTERVAL_MS:-default}, speculation ${SPECULATION:-default})"
tips | tee -a $RUN/parity-$OLD-$NEW.txt
pstat restart; for n in $NODES; do echo "$n $(jq -c .sequencer.speculation $OUT/status-restart-$n.json)"; done
grep -h -E 'parallel.threads|parallel.mode|propose-on-commit|min-interval-ms|block.speculation' $RUN/node-*.args | sort | uniq -c
echo ALL-DONE
