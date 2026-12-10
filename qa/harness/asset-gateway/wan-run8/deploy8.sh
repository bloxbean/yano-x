#!/bin/bash
# deploy8.sh <tag> <phase> <threads> <poc> [min] [speculation]: run 7's deploy7.sh with a per-node speculation value.
# SERIAL_NODES (for example "a") run SPECULATION_SERIAL (default leader) and the proposer SPECULATION_PROPOSER
# (default SPECULATION) instead of SPECULATION; Q3 is SPECULATION=shadow SPECULATION_PROPOSER=full. Shadow, on any node,
# is for the qualification phase Q3 only; full needs at least one serial member on leader (ADR-069 D10, Q6).
TAG=$1 PHASE=$2; export PARALLEL_THREADS=$3 PROPOSE_ON_COMMIT=$4 MIN_INTERVAL_MS=${5:-} SPECULATION=${6:-}
export SERIAL_NODES=${SERIAL_NODES:-} SPECULATION_SERIAL=${SPECULATION_SERIAL:-leader}
export SPECULATION_PROPOSER=${SPECULATION_PROPOSER:-$SPECULATION}
if { [ "$SPECULATION" = shadow ] || [ "$SPECULATION_SERIAL" = shadow ] || [ "${PARALLEL_MODE:-}" = shadow ]; } \
    && [ "$PHASE" != Q3 ]; then
  echo "REFUSED: shadow (block.speculation or execution.parallel.mode) runs only in the qualification phase Q3"; exit 2
fi
if { [ "$SPECULATION" = full ] || [ "$SPECULATION_PROPOSER" = full ] || [ "$PHASE" = Q3 ]; } && { [ -z "$SERIAL_NODES" ] || [ "$SPECULATION_SERIAL" != leader ]; }; then
  echo "REFUSED: a full phase keeps at least one serial member on leader (SERIAL_NODES, SPECULATION_SERIAL=leader)"
  exit 2
fi
source /Volumes/data2/yano-try/wan8/env-$TAG.sh; source /Volumes/data2/yano-try/wan8/common8.sh
bash $H start || { echo START-FAILED; exit 1; }
bash $H prepare || { echo PREPARE-FAILED; exit 1; }
bash $H sample-start
tips
grep -H -E 'parallel.threads|parallel.mode|propose-on-commit|min-interval-ms|block.speculation' $RUN/node-*.args | sort
echo ALL-DONE
