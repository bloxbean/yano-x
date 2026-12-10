#!/bin/bash
# restart8.sh <tag> <old phase> <new phase> <threads> <poc> [min] [speculation]: run 7's restart7.sh with a per-node
# speculation value (SERIAL_NODES run SPECULATION_SERIAL, default leader). Records the tips before and after
# (parity-<old>-<new>.txt) and every node's speculation status, and refuses to stop a node with an outstanding
# publication record (ADR-069 D6a rule 8). Shadow only in Q3; full needs a serial member on leader.
TAG=$1 OLD=$2 NEW=$3; export PARALLEL_THREADS=$4 PROPOSE_ON_COMMIT=$5 MIN_INTERVAL_MS=${6:-} SPECULATION=${7:-}
export SERIAL_NODES=${SERIAL_NODES:-} SPECULATION_SERIAL=${SPECULATION_SERIAL:-leader}
export SPECULATION_PROPOSER=${SPECULATION_PROPOSER:-$SPECULATION}
if { [ "$SPECULATION" = shadow ] || [ "$SPECULATION_SERIAL" = shadow ] || [ "${PARALLEL_MODE:-}" = shadow ]; } \
    && [ "$NEW" != Q3 ]; then
  echo "REFUSED: shadow (block.speculation or execution.parallel.mode) runs only in the qualification phase Q3"; exit 2
fi
if { [ "$SPECULATION" = full ] || [ "$SPECULATION_PROPOSER" = full ] || [ "$NEW" = Q3 ]; } && { [ -z "$SERIAL_NODES" ] || [ "$SPECULATION_SERIAL" != leader ]; }; then
  echo "REFUSED: a full phase keeps at least one serial member on leader (SERIAL_NODES, SPECULATION_SERIAL=leader)"
  exit 2
fi
source /Volumes/data2/yano-try/wan8/env-$TAG.sh
PHASE=$OLD; source /Volumes/data2/yano-try/wan8/common8.sh
pstat before-stop
for n in $NODES; do
  records=$(jq -c '.sequencer.speculation.publicationRecords // []' $OUT/status-before-stop-$n.json)
  if [ "$records" != "[]" ]; then echo "REFUSED: $n has outstanding publication records $records"; exit 2; fi
done
echo "before stop ($OLD)"; tips | tee $RUN/parity-$OLD-$NEW.txt
bash $H sample-stop; bash $H collect; bash $H stop
PHASE=$NEW; source /Volumes/data2/yano-try/wan8/common8.sh
bash $H start || { echo START-FAILED; exit 1; }
bash $H sample-start
sleep 10
echo "after start ($NEW: threads $PARALLEL_THREADS, propose-on-commit $PROPOSE_ON_COMMIT, min ${MIN_INTERVAL_MS:-default}, speculation ${SPECULATION:-default}, serial ${SERIAL_NODES:-none}=$SPECULATION_SERIAL)"
tips | tee -a $RUN/parity-$OLD-$NEW.txt
pstat restart; for n in $NODES; do echo "$n $(jq -c .sequencer.speculation $OUT/status-restart-$n.json)"; done
grep -H -E 'parallel.threads|parallel.mode|propose-on-commit|min-interval-ms|block.speculation' $RUN/node-*.args | sort
echo ALL-DONE
