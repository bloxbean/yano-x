#!/bin/bash
# deploy7.sh <tag> <phase> <threads> <poc> [min] [speculation]: run 6's deploy6.sh plus SPECULATION
# (yano.app-chain.block.speculation). Shadow is for the qualification phase Q only, never a throughput phase.
TAG=$1 PHASE=$2; export PARALLEL_THREADS=$3 PROPOSE_ON_COMMIT=$4 MIN_INTERVAL_MS=${5:-} SPECULATION=${6:-}
if { [ "$SPECULATION" = shadow ] || [ "${PARALLEL_MODE:-}" = shadow ]; } && [ "$PHASE" != Q ]; then
  echo "REFUSED: shadow (block.speculation or execution.parallel.mode) runs only in the qualification phase Q"; exit 2
fi
source /Volumes/data2/yano-try/wan7/env-$TAG.sh; source /Volumes/data2/yano-try/wan7/common7.sh
bash $H start || { echo START-FAILED; exit 1; }
bash $H prepare || { echo PREPARE-FAILED; exit 1; }
bash $H sample-start
tips
grep -h -E 'parallel.threads|parallel.mode|propose-on-commit|min-interval-ms|block.speculation' $RUN/node-*.args | sort | uniq -c
echo ALL-DONE
