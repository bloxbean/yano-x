#!/bin/bash
# ADR-078 T9/T10 on the m4-setup.sh devnet: a swap and a refused batch, blocks with more batch legs than their budget
# while member C is down, C's catch-up, a restart of all three nodes, and equal height, root, profile and genesis with
# proven receipts on every node. On a composite deployment (GW_COMPOSITE) it checks the refusal instead. Run it on a
# deployment that m4-setup.sh left running, with the same settings:
#
#   JAR=<dist>/yano.jar GW=<GatewayDevnet launcher> RUN=<the deployment's dir> [BATCHES=240] m4-batches.sh
set -u
source "$(dirname "${BASH_SOURCE[0]}")/m4-lib.sh"
BATCHES=${BATCHES:-240}

settle() { # <gw receipt node> <intent id>: the receipt once it is there
  local out; for _ in $(seq 1 30); do
    out=$(gwn "$1" receipt "$2"); [ "$(echo "$out" | jq -r '.outcome // empty')" != "" ] && break; sleep 1
  done; echo "$out"
}
identity() { curl -s "http://localhost:$(http_port "$1")/api/v1/app-chain/state/identity" | jq -cS .; }
same_tip() { # waits until the three nodes stand at one height with one root
  local a b c; for _ in $(seq 1 60); do
    a=$(tip a); b=$(tip b); c=$(tip c)
    [ -n "$a" ] && [ "$a" = "$b" ] && [ "$a" = "$c" ] && { echo "$a" | jq -c "[.height, .stateRoot]"; return 0; }
    sleep 1
  done; echo "a=$a b=$b c=$c"; return 1
}

if grep -q '^component-id=' "$GW_DIR/deploy.properties"; then # D9: a composite's payments component takes no batch
  BEFORE=$(tip a)
  B=$(gwn a batch 300000 user1:user2:0:1 user1:user3:0:1); echo "  $B"
  check "a composite chain refuses a batch at submission" \
    $(echo "$B" | jq -e '.refused | contains("UNSUPPORTED_ACTION")' >/dev/null; echo $?)
  sleep 4; R=$(gwn a receipt "$(echo "$B" | jq -r .intentId)")
  check "with no receipt and no replay marker" \
    $(echo "$R" | jq -e '.receipt == null and .used == false' >/dev/null; echo $?)
  check "and no new block or state" $([ "$BEFORE" = "$(tip a)" ]; echo $?)
  T=$(gwn a register user1 | jq -r .intentId); R=$(settle a "$T")
  check "while another intent is still decided ($(echo "$R" | jq -c '[.outcome, .reason]'))" \
    $(echo "$R" | jq -e '.outcome != null' >/dev/null; echo $?)
  T=$(same_tip); check "equal height and root on every node ($T)" $?
  [ ${#FAILS[@]} -eq 0 ] && echo "BATCHES: PASS" || { echo "BATCHES: FAIL (${FAILS[*]})"; exit 1; }
  exit 0
fi

if [ ! -f "$RUN/batches-funded" ]; then
  for u in 1 2 3 4; do gw deposit user$u 0 50000000 || exit 1; gw deposit user$u 1 50000000 || exit 1; done
  # Deposits credit once the gateway is ready, which takes a first anchor on L1.
  for _ in $(seq 1 120); do gwn a balance user4 1 | grep -q 50000000 && break; sleep 1; done
  gwn a balance user4 1 | grep -q 50000000 || { echo "the deposits were not credited" >&2; exit 1; }
  touch "$RUN/batches-funded"
fi

SWAP=$(gwn a batch 300000 user1:user2:1:5000000 user2:user1:0:3000000 | jq -r .intentId)
R=$(settle a "$SWAP"); check "a swap of two wallets is accepted ($(echo "$R" | jq -c '[.outcome, .height]'))" \
  $(echo "$R" | jq -e '.outcome == "ACCEPTED" and .proofValid == true' >/dev/null; echo $?)
BEFORE="$(gwn a balance user1 0)$(gwn a balance user3 0)"
BAD=$(gwn a batch 300000 user1:user3:0:1000000 user1:user3:0:900000000000 | jq -r .intentId)
R=$(settle a "$BAD"); check "one refused payment refuses the batch ($(echo "$R" | jq -c '[.outcome, .reason]'))" \
  $(echo "$R" | jq -e '.outcome == "REJECTED" and (.reason | endswith("#2"))' >/dev/null; echo $?)
check "and none of its payments is made" $([ "$BEFORE" = "$(gwn a balance user1 0)$(gwn a balance user3 0)" ]; echo $?)

stop_node c
FILL=$(gwn a batch-fill "$BATCHES" user1 user2 user3 user4); echo "  $FILL"
check "every batch is decided and accepted once with C down" \
  $(echo "$FILL" | jq -e ".undecided == 0 and .outcomes == {\"ACCEPTED \": $BATCHES}" >/dev/null; echo $?)
# The fullest block carries more batches than it decided: it skipped the others, and they were accepted later.
FULL=$(echo "$FILL" | jq -r '.batchesPerHeight | to_entries | max_by(.value) | .key')
CARRIED=$(curl -s "http://localhost:$HTTP_A/api/v1/app-chain/blocks/$FULL" \
  | jq '[.messages[] | select(.topic == "asset-payments.intents")] | length')
check "block $FULL carried $CARRIED batches and skipped some, which were accepted later as the same bytes" \
  $(echo "$FILL" | jq -e --argjson n "${CARRIED:-0}" '([.batchesPerHeight[]] | max) < $n' >/dev/null; echo $?)
check "no block carries more than 5,000 batch legs" \
  $(echo "$FILL" | jq -e '[.batchesPerHeight[]] | max * 64 <= 5000' >/dev/null; echo $?)

start_node c app; wait_ready $HTTP_C 90
T=$(same_tip); check "C catches up to the same height and root ($T)" $?
for n in a b c; do stop_node $n; done
for n in a b c; do start_node $n app; done
for p in $HTTP_A $HTTP_B $HTTP_C; do wait_ready $p 90; done
T=$(same_tip); check "the same after a restart of every node ($T)" $?
check "equal profile and genesis on every node" \
  $([ -n "$(identity a)" ] && [ "$(identity a)" = "$(identity b)" ] && [ "$(identity a)" = "$(identity c)" ]; echo $?)
for n in a b c; do
  R=$(gwn $n receipt "$SWAP")
  check "node $n proves the swap's receipt" \
    $(echo "$R" | jq -e '.outcome == "ACCEPTED" and .proofValid' >/dev/null; echo $?)
done
[ ${#FAILS[@]} -eq 0 ] && echo "BATCHES: PASS" || { echo "BATCHES: FAIL (${FAILS[*]})"; exit 1; }
