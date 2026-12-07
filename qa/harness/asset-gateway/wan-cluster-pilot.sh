#!/bin/bash
# The WAN cluster pilot of the asset-payments chain (ADR-059 M4a; QA only, every key is a fixed public devnet key).
# The DevKit throughput pilot (devkit-throughput-pilot.sh, DEVKIT_THROUGHPUT_PILOT.md) on five members at two sites:
#   a, b   this machine (a proposes and anchors; b relays exits and takes the local half of the load)
#   c, d, e  a remote Linux host reached over SSH (c owns settlement; d takes the remote half of the load)
# In `published`, stores lap and mirror are on this machine and vm on the remote host (see the CONFIG block).
# The L1 is the Yaci DevKit on this machine; the remote nodes reach its node-to-node port, Yaci Store and this site's
# nodes through SSH reverse forwards (-R), and this machine reaches the remote nodes through local forwards (-L). Each
# cross-site node pair has its own SSH connection (pair_local, pair_remote); HTTP, DevKit and the stores share one
# more, and commands use the control master VM_CP. Threshold 3 of 5. Results are in WAN_CLUSTER_PILOT.md.
#
#   CONFIG=<retention|published|vmonly|orders> DIST=<unpacked yano-x-jvm> RUN=<state dir> [GW=<launcher>] wan-cluster-pilot.sh <cmd>
#
# Commands (as in devkit-throughput-pilot.sh, plus the remote site):
#   vm-setup         copy the distribution and the load tool to the remote host (once per build)
#   tunnels-up | tunnels-down   the SSH forwards (and, in published, each site's store HTTP server)
#   start            deploy on the first start, restart later
#   prepare          register users and LOAD_ACCOUNTS load accounts, deposit user1's float, fund the senders
#   ramp <rate>...   a STEP_S-second step at each offered rate: half to b by a generator here, half to d by a
#                    generator on the remote host, with disjoint senders
#   sustain <rate>   one SUSTAIN_S-second step
#   deposits | withdrawals | pubstats | sample-start | sample-stop | drops <label> | collect | status | stop
#   audit <label>... the outcome of every 202 of a step on its ingress node (load_step runs it unless NO_AUDIT)
# Environment: VM_HOST [benchmark-vm], VM_CP [~/.ssh/cm/bvm] (the control master), VM_ROOT
# [/home/app/yano-x/m4a-wan], VM_JAVA_HOME, THRESHOLD [3], LOCAL_XMX [4g], VM_XMX [3g], and the pilot's SENDERS,
# RECIPIENTS, STEP_S, SUSTAIN_S, SAMPLE_PER_S, PILOT_OUT, RAMP_GAP_S (idle seconds between ramp steps, default 20).
# Run 4 added: LOCAL_NODES / REMOTE_NODES (a smaller layout), RUN_TAG (the remote run directory), GC_LOG=1 (every
# node writes -Xlog:gc* next to its data), AB_RELAY=1 with relay-up | relay-down | partition <local node> |
# heal <local node> (a controlled partition of one laptop node: its tunnels closed and the a-b link through a local
# relay stopped; PARTITION_KEEP_RELAY=1 keeps a-b, to cut the whole laptop site off), LG_CONC (LoadGen
# concurrency) and DEVKIT_STORE_PORT (any Blockfrost-style L1 API, such as an L1-only Yano node, for DEVKIT_STORE).
set -u
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
: "${DIST:?DIST must be an unpacked yano-x-jvm distribution}" "${RUN:?RUN must be a state directory}"
: "${CONFIG:?CONFIG must be retention, published, vmonly or orders}"
mkdir -p "$RUN"
RUN=$(cd "$RUN" && pwd)
export JAR=$DIST/yano.jar
VM=${VM_HOST:-benchmark-vm}
VM_CP=${VM_CP:-$HOME/.ssh/cm/bvm}
VM_ROOT=${VM_ROOT:-/home/app/yano-x/m4a-wan}
VM_JAVA_HOME=${VM_JAVA_HOME:-/home/app/.sdkman/candidates/java/25.0.5.1.2-amzn}
VM_DIST=$VM_ROOT/dist
VM_TOOL=$VM_ROOT/tool
VM_RUN=$VM_ROOT/run-${RUN_TAG:-$CONFIG}   # RUN_TAG: two deployments of one CONFIG (orders on 3 and on 5 nodes)
LOCAL_NODES=${LOCAL_NODES:-a b}     # a smaller layout drops nodes (the 3-node orders chain: LOCAL_NODES=a REMOTE_NODES="c d")
REMOTE_NODES=${REMOTE_NODES:-c d e}
NODES="$LOCAL_NODES $REMOTE_NODES"
THRESHOLD=${THRESHOLD:-3}
PROPOSER=${PROPOSER:-a}   # the configured sequencer (its key is genesis-bound: a new chain to change it)
INGRESS=${INGRESS:-b d}   # the two load-ingress nodes
DEVKIT_TUNNEL=13890 STORE_TUNNEL=7591 LAP_STORES_PORT=7595 VM_STORES_PORT=7596
case $CONFIG in
  retention) BASE=7570; N2N=13870; SALT=73; export GW_DA_MODE=member-retention ;;
  # The comparison run: member-retention with the proposer and both ingress nodes at the remote site.
  # Run 4's VM-proposer payments step-up uses it too, with LOCAL_NODES/REMOTE_NODES, THRESHOLD and INGRESS_OVERRIDE.
  vmonly) BASE=7575; N2N=13875; SALT=75; PROPOSER=${PROPOSER_OVERRIDE:-c}; INGRESS=${INGRESS_OVERRIDE:-d e}
          export GW_DA_MODE=member-retention PAIR_REMOTE_BASE=23880 ;;
  published) BASE=7580; N2N=13880; SALT=74; export GW_DA_MODE=published GW_DA_K=${GW_DA_K:-1000}
             export GW_PUB_MIN_RETRIEVABLE=${GW_PUB_MIN_RETRIEVABLE:-2} GW_PUB_NODES=abcde
             # One file store per site plus a mirror: lap and mirror here, vm at the remote site. The anchor leader (a)
             # must reach min-retrievable 2 before its co-sign round, so it writes two stores itself (lap, mirror);
             # the remote members read those over HTTP and mirror into vm. Each node writes only its own disk.
             LAP=lap=file-url:http://localhost:$LAP_STORES_PORT/lap
             MIR=mirror=file-url:http://localhost:$LAP_STORES_PORT/mirror
             VMS=vm=file-url:http://localhost:$VM_STORES_PORT/vm
             export GW_PUB_STORES_A="lap=file:$RUN/stores/lap,mirror=file:$RUN/stores/mirror,$VMS"
             export GW_PUB_STORES_B="$GW_PUB_STORES_A"
             export GW_PUB_STORES_C="$LAP,$MIR,vm=file:$RUN/stores/vm" GW_PUB_STORES_D="$LAP,$MIR,vm=file:$RUN/stores/vm"
             export GW_PUB_STORES_E="$LAP,$MIR,vm=file:$RUN/stores/vm" ;;
  # The ordered-log baseline: the 2026-11-25 study's "orders" chain (audit-log recipe: ordered-log, fixed sequencer,
  # 1 s blocks, at most 5,000 messages a block, pool 50,000) on the same five nodes, no payments chain, no anchoring.
  orders) BASE=7585; N2N=13885; SALT=79; ORDERS=1; export PAIR_REMOTE_BASE=23890 ;;
  *) echo "CONFIG must be retention, published, vmonly or orders" >&2; exit 2 ;;
esac
export GW_RECEIPTS_RETENTION=${GW_RECEIPTS_RETENTION:-365}
export HTTP_A=$BASE HTTP_B=$((BASE + 1)) HTTP_C=$((BASE + 2)) HTTP_D=$((BASE + 3)) HTTP_E=$((BASE + 4))
export N2N_A=$N2N N2N_B=$((N2N + 1)) N2N_C=$((N2N + 2)) N2N_D=$((N2N + 3)) N2N_E=$((N2N + 4))
CHAIN=${CHAIN:-wan-$CONFIG-1}
export GW_KEYSET=${GW_KEYSET:-0} GW_SEED_SALT=${GW_SEED_SALT:-$SALT}
DEVKIT_CONTAINER=${DEVKIT_CONTAINER:-node1-yaci-cli-1}
DEVKIT_PORT=${DEVKIT_PORT:-3001}
DEVKIT_ADMIN=${DEVKIT_ADMIN:-http://localhost:10000}
export DEVKIT_STORE=${DEVKIT_STORE:-http://localhost:8080/api/v1}
export GW_INDEXER=${GW_INDEXER:-$DEVKIT_STORE/}
GW=${GW:-$RUN/tool/gw}
CHAIN_GENESIS=${CHAIN_GENESIS:-0a04d7419f326ef4da40938bfe817404f4525fbbdd2611c01f78e99b5e4182a8}
export SLOT_MS=1000 ANCHOR_VALIDITY_SLOTS=120 ANCHOR_EVERY=${ANCHOR_EVERY:-1} ANCHOR_MAX_MIN=${ANCHOR_MAX_MIN:-2}
SENDERS=${SENDERS:-100}
RECIPIENTS=${RECIPIENTS:-1000}
LOAD_ACCOUNTS=${LOAD_ACCOUNTS:-$(( SENDERS > RECIPIENTS ? SENDERS : RECIPIENTS ))}
STEP_S=${STEP_S:-90}
SUSTAIN_S=${SUSTAIN_S:-360}
SAMPLE_PER_S=${SAMPLE_PER_S:-5}
OUT=${PILOT_OUT:-$RUN/pilot}
VM_OUT=$VM_RUN/pilot
LOADGEN=${LOADGEN:-}   # the 2026-11-25 study's LoadGen.java (orders-load)
mkdir -p "$OUT"

# ------------------------------------------------------------------ the remote host
vm() { ssh -o ControlPath="$VM_CP" -o BatchMode=yes "$VM" "$@"; }
strip_esc() { perl -pe 's/\e%G//g'; } # the remote login shell prints ESC % G (select UTF-8) first
vmrun() { vm "sudo -n su - app -c 'bash -s'" <<< "$1" | strip_esc; return "${PIPESTATUS[0]}"; } # a script, as app
vmput() { vm "sudo -n su - app -c 'mkdir -p $(dirname "$2") && cat > $2'" < "$1"; } # <local file> <remote path>
vmget() { vm "sudo -n su - app -c 'cat $1'" | strip_esc; }
remote() { case " $REMOTE_NODES " in *" $1 "*) return 0 ;; esac; return 1; }

if [ "${1:-}" = vm-setup ]; then
  # The distribution (without macOS ._* files) and the load tool's classpath, in classpath order.
  [ -x "$GW" ] || { echo "build the tool first (GW=$GW)" >&2; exit 2; }
  log() { echo "[$(date +%H:%M:%S)] $*"; }
  log "copying $DIST to $VM:$VM_DIST"
  vmrun "rm -rf $VM_DIST && mkdir -p $VM_DIST"
  COPYFILE_DISABLE=1 tar --no-mac-metadata -C "$DIST" --exclude '._*' -czf - . | vm "sudo -n su - app -c 'tar --warning=no-unknown-keyword -xzf - -C $VM_DIST'" || exit 1
  log "copying the load tool to $VM:$VM_TOOL"
  TOOL=$(dirname "$GW"); STAGE=$(mktemp -d)
  mkdir -p "$STAGE/lib"; cp -R "$TOOL/classes" "$STAGE/classes"
  i=0; : > "$STAGE/cp.txt"
  IFS=: read -r -a entries < "$TOOL/cp.txt"
  for e in "${entries[@]}"; do
    i=$((i + 1)); name=$(printf '%03d-%s' "$i" "$(basename "$e")")
    if [ -d "$e" ]; then (cd "$e" && COPYFILE_DISABLE=1 tar --no-mac-metadata -cf - --exclude '._*' .) | (mkdir -p "$STAGE/lib/$name" && tar -xf - -C "$STAGE/lib/$name")
    elif [ -f "$e" ]; then cp "$e" "$STAGE/lib/$name"; else continue; fi
    printf '%s%s' "$( [ -s "$STAGE/cp.txt" ] && echo : )" "$VM_TOOL/lib/$name" >> "$STAGE/cp.txt"
  done
  printf '#!/bin/bash\nexec %s/bin/java -cp "%s/classes:$(cat %s/cp.txt)" GatewayDevnet "$@"\n' "$VM_JAVA_HOME" "$VM_TOOL" \
    "$VM_TOOL" > "$STAGE/gw"
  chmod +x "$STAGE/gw"
  vmrun "rm -rf $VM_TOOL && mkdir -p $VM_TOOL"
  COPYFILE_DISABLE=1 tar --no-mac-metadata -C "$STAGE" --exclude '._*' -czf - . | vm "sudo -n su - app -c 'tar --warning=no-unknown-keyword -xzf - -C $VM_TOOL'" || exit 1
  rm -rf "$STAGE"
  vmrun "du -sh $VM_DIST $VM_TOOL; $VM_TOOL/gw seed memberA >/dev/null 2>&1 || echo 'tool needs GW_DIR (expected)'"
  exit 0
fi

site_index() { case $1 in a | c) echo 0 ;; b | d) echo 1 ;; e) echo 2 ;; esac; }
# Each cross-site node pair dials over its own SSH connection, so every directed node-to-node link is one TCP flow, as
# it would be without tunnels. A single long-RTT flow from the remote host is loss-limited to a fraction of the link
# (WAN_CLUSTER_PILOT.md), so multiplexing every link into one SSH connection queues consensus behind all gossip.
pair_local() { echo $(( 13891 + $(site_index "$1") * 3 + $(site_index "$2") )); } # here: local node $1 -> remote $2
pair_remote() { echo $(( ${PAIR_REMOTE_BASE:-23870} + $(site_index "$1") * 2 + $(site_index "$2") )); } # remote $1 -> local $2
peer_port() { # <from> <to>: the port node <from> dials to reach node <to>
  if remote "$1" && ! remote "$2"; then pair_remote "$1" "$2"
  elif ! remote "$1" && remote "$2"; then pair_local "$1" "$2"
  elif [ -n "${AB_RELAY:-}" ] && [ "$1$2" = ab ]; then echo "$RELAY_TO_B"
  elif [ -n "${AB_RELAY:-}" ] && [ "$1$2" = ba ]; then echo "$RELAY_TO_A"
  else n2n_port "$2"; fi
}
# AB_RELAY: a and b reach each other through two local relays (a -> b on RELAY_TO_B, b -> a on RELAY_TO_A), so that
# stopping them and closing b's tunnels cuts b off from every peer without touching the machine's network.
RELAY_TO_B=13897 RELAY_TO_A=13898
relay() { # <up|down>
  local pidf="$RUN/ab-relay.pids"
  if [ "$1" = up ]; then
    [ -f "$pidf" ] && return 0
    for spec in "$RELAY_TO_B:$(n2n_port b)" "$RELAY_TO_A:$(n2n_port a)"; do
      perl -MPOSIX -e 'POSIX::setsid(); exec @ARGV or die' socat "TCP-LISTEN:${spec%%:*},bind=127.0.0.1,reuseaddr,fork" \
        "TCP:127.0.0.1:${spec#*:}" > /dev/null 2>&1 < /dev/null &
      echo $! >> "$pidf"
    done
  else
    [ -f "$pidf" ] || return 0
    # each relay is a session of its own: stopping the session also closes the connections it forked
    while read -r p; do kill -- "-$p" 2>/dev/null || kill "$p" 2>/dev/null; done < "$pidf"
    rm -f "$pidf"
  fi
}

tunnels() { # <forward|cancel>
  local op=$1 m n misc=()
  tunnel_conn() { # <name> <ssh forward args...>
    local path="$HOME/.ssh/cm/wan-$CONFIG-$1"; shift
    if [ "$op" = forward ]; then
      ssh -o ControlPath="$path" -O check "$VM" 2>/dev/null && return 0
      # The jump host resets bursts of new connections, and a remote forward can still be bound by a connection
      # that is closing: retry, spaced out, and say so when a forward could not be made.
      local try
      for try in 1 2 3 4 5; do
        ssh -fN -o ControlMaster=yes -o ControlPath="$path" -o ControlPersist=no -o ServerAliveInterval=15 \
          -o ExitOnForwardFailure=yes -o BatchMode=yes "$@" "$VM" > /dev/null 2>&1 < /dev/null && return 0
        sleep $(( try * 5 ))
      done
      echo "tunnel $path could not be made: $*" >&2; return 1
    else
      ssh -o ControlPath="$path" -O exit "$VM" 2>/dev/null
    fi
  }
  for m in $LOCAL_NODES; do
    for n in $REMOTE_NODES; do
      tunnel_conn "$m$n" -L "$(pair_local "$m" "$n"):localhost:$(n2n_port "$n")"
      tunnel_conn "$n$m" -R "$(pair_remote "$n" "$m"):localhost:$(n2n_port "$m")"
    done
  done
  for n in $REMOTE_NODES; do misc+=(-L "$(http_port "$n"):localhost:$(http_port "$n")"); done
  for m in $LOCAL_NODES; do misc+=(-R "$(http_port "$m"):localhost:$(http_port "$m")"); done
  misc+=(-R "$DEVKIT_TUNNEL:localhost:$DEVKIT_PORT" -R "$STORE_TUNNEL:localhost:${DEVKIT_STORE_PORT:-8080}")
  if [ "$CONFIG" = published ]; then
    misc+=(-R "$LAP_STORES_PORT:localhost:$LAP_STORES_PORT" -L "$VM_STORES_PORT:localhost:$VM_STORES_PORT")
  fi
  tunnel_conn misc "${misc[@]}"
}

store_servers() { # <start|stop>: each site serves its own stores read-only over HTTP (published only)
  [ "$CONFIG" = published ] || return 0
  if [ "$1" = start ]; then
    mkdir -p "$RUN/stores/lap" "$RUN/stores/mirror"
    if ! { [ -f "$RUN/stores-http.pid" ] && kill -0 "$(cat "$RUN/stores-http.pid")" 2>/dev/null; }; then
      perl -MPOSIX -e 'POSIX::setsid(); exec @ARGV or die' python3 -m http.server "$LAP_STORES_PORT" --bind 127.0.0.1 --directory "$RUN/stores" > "$RUN/stores-http.log" 2>&1 &
      echo $! > "$RUN/stores-http.pid"
    fi
    vmrun "mkdir -p $VM_RUN/stores/vm $VM_RUN/stores/mirror
      if ! { [ -f $VM_RUN/stores-http.pid ] && kill -0 \$(cat $VM_RUN/stores-http.pid) 2>/dev/null; }; then
        nohup python3 -m http.server $VM_STORES_PORT --bind 127.0.0.1 --directory $VM_RUN/stores > $VM_RUN/stores-http.log 2>&1 < /dev/null &
        echo \$! > $VM_RUN/stores-http.pid
      fi"
  else
    [ -f "$RUN/stores-http.pid" ] && kill "$(cat "$RUN/stores-http.pid")" 2>/dev/null; rm -f "$RUN/stores-http.pid"
    vmrun "[ -f $VM_RUN/stores-http.pid ] && kill \$(cat $VM_RUN/stores-http.pid) 2>/dev/null; rm -f $VM_RUN/stores-http.pid"
  fi
}

if [ "${1:-}" = reset ]; then
  echo "reset is not supported here: stop the nodes and remove $RUN and $VM:$VM_RUN by hand" >&2; exit 2
fi

genesis() { # DevKit's genesis files, the slot-zero time and the L1 network genesis id
  if [ ! -f "$RUN/genesis/shelley-genesis.json" ]; then
    mkdir -p "$RUN/genesis"
    for file in shelley byron alonzo conway; do
      docker cp "$DEVKIT_CONTAINER:/clusters/nodes/default/node/genesis/$file-genesis.json" "$RUN/genesis/" >/dev/null \
        || { echo "cannot copy DevKit's $file genesis from container $DEVKIT_CONTAINER" >&2; exit 2; }
    done
  fi
  python3 - "$RUN/genesis/shelley-genesis.json" > "$RUN/genesis-time-ms" <<'PY'
import datetime, json, sys
start = json.load(open(sys.argv[1]))["systemStart"]
print(int(datetime.datetime.fromisoformat(start.replace("Z", "+00:00")).timestamp() * 1000))
PY
  python3 -c "import hashlib,sys; print(hashlib.blake2b(open(sys.argv[1],'rb').read(), digest_size=32).hexdigest())" \
    "$RUN/genesis/shelley-genesis.json" > "$RUN/l1-genesis-id"
}
genesis
export L1_GENESIS_ID; L1_GENESIS_ID=$(cat "$RUN/l1-genesis-id")

if [ ! -x "$GW" ]; then
  echo "building the GatewayDevnet tool into $(dirname "$GW")"
  OUT=$(dirname "$GW") "$HERE/build-tool.sh" >/dev/null || exit 1
fi

source "$HERE/m4-lib.sh"

SEED_A=$(gw seed memberA); SEED_B=$(gw seed memberB); SEED_C=$(gw seed memberC); SEED_D=$(gw seed memberD)
SEED_E=$(gw seed memberE); SEED_ANCHOR=$(gw seed anchor)
PUB_A=$(gw pub memberA); PUB_B=$(gw pub memberB); PUB_C=$(gw pub memberC); PUB_D=$(gw pub memberD)
PUB_E=$(gw pub memberE)

http_port() { case $1 in a) echo $HTTP_A ;; b) echo $HTTP_B ;; c) echo $HTTP_C ;; d) echo $HTTP_D ;; e) echo $HTTP_E ;; esac; }
n2n_port() { case $1 in a) echo $N2N_A ;; b) echo $N2N_B ;; c) echo $N2N_C ;; d) echo $N2N_D ;; e) echo $N2N_E ;; esac; }
pub_of() { case $1 in a) echo $PUB_A ;; b) echo $PUB_B ;; c) echo $PUB_C ;; d) echo $PUB_D ;; e) echo $PUB_E ;; esac; }
seed_of() { case $1 in a) echo $SEED_A ;; b) echo $SEED_B ;; c) echo $SEED_C ;; d) echo $SEED_D ;; e) echo $SEED_E ;; esac; }

l1_args() { # <node>: DevKit is L1 (the remote site reaches its node-to-node port through the reverse forward)
  echo "-Dquarkus.profile=devnet -Dyano.history.projection.enabled=false"
  for file in shelley byron alonzo conway; do echo "-Dyano.genesis.$file-genesis-file=$RUN/genesis/$file-genesis.json"; done
  echo '-Dquarkus.log.category."org.yanoproject.x.assets".level=DEBUG'
  echo "-Dyano.block-producer.enabled=false -Dyano.dev-mode=false -Dyano.client.enabled=true"
  if remote "$1"; then echo "-Dyano.remote.host=localhost -Dyano.remote.port=$DEVKIT_TUNNEL"
  else echo "-Dyano.remote.host=localhost -Dyano.remote.port=$DEVKIT_PORT"; fi
}

orders_args() { # <node> <peers>: one ordered-log chain "orders" (chains[0]), as the 2026-11-25 perf template
  local c="yano.app-chain.chains[0]"
  printf '%s\n' "-Dyano.app-chain.enabled=true" "-Dyano.app-chain.storage.path=$RUN/$1/appchain" \
    "-Dyano.app-chain.api.keys=$APIKEY" "-D$c.chain-id=orders" "-D$c.state-machine=ordered-log" \
    "-D$c.signing-key=$(seed_of "$1")" "-D$c.members=$(members)" "-D$c.peers=$2" \
    "-D$c.sequencer.proposer=$(pub_of "$PROPOSER")" "-D$c.threshold=$THRESHOLD" "-D$c.block.interval-ms=1000" \
    "-D$c.block.max-messages=5000" "-D$c.pool.max-messages=50000" "-D$c.l1.stability-depth=4" \
    "-D$c.state.commitment-profile=mpf-blake2b256-v1" "-D$c.state.format-fingerprint=$FPRINT" \
    "-D$c.state.genesis-id=$GENID"
}

members() { local m out=""; for m in $NODES; do out="${out:+$out,}$(pub_of "$m")"; done; echo "$out"; }

app_args() { # <node>
  local n=$1 peers="" m T; T=$(cat "$RUN/genesis-time-ms")
  for m in $NODES; do [ "$m" = "$n" ] || peers="${peers:+$peers,}localhost:$(peer_port "$n" "$m")"; done
  if [ -n "${ORDERS:-}" ]; then orders_args "$n" "$peers"; return; fi
  cat <<EOF
-Dyano.app-chain.enabled=true
-Dyano.app-chain.chain-id=$(grep '^chain-id=' "$GW_DIR/deploy.properties" | cut -d= -f2)
-Dyano.app-chain.members=$(members)
-Dyano.app-chain.sequencer.proposer=$(pub_of "$PROPOSER")
-Dyano.app-chain.threshold=$THRESHOLD
-Dyano.app-chain.block.interval-ms=1000
-Dyano.app-chain.l1.stability-depth=4
-Dyano.app-chain.observation.l1-network-genesis-id=$L1_GENESIS_ID
-Dyano.app-chain.anchor-profile.version=2
-Dyano.app-chain.anchor-profile.slot-zero=0
-Dyano.app-chain.anchor-profile.slot-zero-time-ms=$T
-Dyano.app-chain.anchor-profile.slot-length-ms=$SLOT_MS
-Dyano.app-chain.state.commitment-profile=mpf-blake2b256-v1
-Dyano.app-chain.state.format-fingerprint=$FPRINT
-Dyano.app-chain.state.genesis-id=$GENID
-Dyano.app-chain.storage.path=$RUN/$n/appchain
-Dyano.app-chain.api.keys=$APIKEY
-Dyano.app-chain.signing-key=$(seed_of "$n")
-Dyano.app-chain.peers=$peers
-Dyano.app-chain.effects.enabled=true
-Dyano.app-chain.effects.executor.enabled=true
-Dyano.app-chain.effects.executor.tick-ms=500
EOF
  if [ "$n" = a ]; then
    cat <<EOF
-Dyano.app-chain.anchor.enabled=true
-Dyano.app-chain.anchor.signing-key=$SEED_ANCHOR
-Dyano.app-chain.anchor.mode=script
-Dyano.app-chain.anchor.every-blocks=$ANCHOR_EVERY
-Dyano.app-chain.anchor.max-interval-minutes=$ANCHOR_MAX_MIN
-Dyano.app-chain.anchor.validity-slots=$ANCHOR_VALIDITY_SLOTS
EOF
  fi
  gw args "$n"
}

write_args() { # <node> <l1only|app>: one argument per line, each quoted (# starts a comment in a java @argfile)
  { l1_args "$1"; [ "$2" = app ] && app_args "$1"; } | tr ' ' '\n' | grep -v '^$' \
    | awk '{ q = index($0, "\"") ? "\047" : "\""; print q $0 q }' > "$RUN/node-$1.args"
}

start_node() { # <node> <l1only|app>
  local n=$1 mode=$2 http n2n; http=$(http_port "$n"); n2n=$(n2n_port "$n")
  write_args "$n" "$mode"
  if remote "$n"; then
    sed "s#$RUN#$VM_RUN#g" "$RUN/node-$n.args" > "$RUN/node-$n.vm.args"
    push_gw_dir # gw args may have just written a wallet key file
    vmput "$RUN/node-$n.vm.args" "$VM_RUN/node-$n.args"
    vmrun "mkdir -p $VM_RUN/$n; cd $VM_DIST || exit 1
      nohup $VM_JAVA_HOME/bin/java -Xmx${VM_XMX:-3g} ${GC_LOG:+-Xlog:gc*:file=$VM_RUN/$n/gc-%p.log:time,uptime,level,tags:filecount=10,filesize=50m} \
      -Dquarkus.http.port=$http -Dyano.server.port=$n2n -Dyano.storage.path=$VM_RUN/$n/chainstate \
      -Dyano.history.dir=$VM_RUN/$n/history -Dquarkus.log.file.path=$VM_RUN/$n/yano-file.log \
      @$VM_RUN/node-$n.args -jar $VM_DIST/yano.jar >> $VM_RUN/node-$n.log 2>&1 < /dev/null &
      echo \$! > $VM_RUN/node-$n.pid; echo \$!" | tr -cd '0-9' > "$RUN/node-$n.pid"
    log "started remote node $n ($mode) pid=$(cat "$RUN/node-$n.pid") http=$http n2n=$n2n"
  else
    mkdir -p "$RUN/$n"
    # A session of its own, so stopping whatever started the script does not stop the node.
    (cd "$DIST" && exec perl -MPOSIX -e 'POSIX::setsid(); exec @ARGV or die' "$JAVA" -Xmx${LOCAL_XMX:-4g} ${GC_LOG:+-Xlog:gc*:file=$RUN/$n/gc-%p.log:time,uptime,level,tags:filecount=10,filesize=50m} -Dquarkus.http.port=$http -Dyano.server.port=$n2n \
      -Dyano.storage.path=$RUN/$n/chainstate -Dyano.history.dir=$RUN/$n/history \
      -Dquarkus.log.file.path=$RUN/$n/yano-file.log @"$RUN/node-$n.args" -jar "$JAR" >> "$RUN/node-$n.log" 2>&1) &
    echo $! > "$RUN/node-$n.pid"
    log "started node $n ($mode) pid=$(cat "$RUN/node-$n.pid") http=$http n2n=$n2n"
  fi
}

running() { # <node>
  local pid; pid=$(cat "$RUN/node-$1.pid" 2>/dev/null) || return 1
  if remote "$1"; then vmrun "kill -0 $pid 2>/dev/null"; else kill -0 "$pid" 2>/dev/null; fi
}

stop_node() { # <node>
  local pid; pid=$(cat "$RUN/node-$1.pid" 2>/dev/null) || return 0
  if remote "$1"; then
    vmrun "if kill -0 $pid 2>/dev/null; then kill $pid; for i in \$(seq 1 30); do kill -0 $pid 2>/dev/null || break; sleep 1; done
      kill -9 $pid 2>/dev/null; echo stopped; fi" | grep -q stopped && log "stopped remote node $1 ($pid)"
  elif kill -0 "$pid" 2>/dev/null; then
    kill "$pid"; for _ in $(seq 1 30); do kill -0 "$pid" 2>/dev/null || break; sleep 1; done
    kill -9 "$pid" 2>/dev/null
    log "stopped node $1 ($pid)"
  fi
}

node_grep() { # <node> <pattern>: the node's log lines that match (grepped where the log is)
  if remote "$1"; then vmrun "grep -h -- '$2' $VM_RUN/node-$1.log"; else grep -h -- "$2" "$RUN/node-$1.log"; fi
}

push_gw_dir() { # [all]: the deployment record and wallet key files the remote nodes and the remote tool read; the
  # remote nodes' own pending-TTL files only with "all" (before their first start), since they update them
  local keep=(--exclude 'node-*-pending-ttl*'); [ "${1:-}" = all ] && keep=()
  COPYFILE_DISABLE=1 tar --no-mac-metadata -C "$RUN" --exclude '._*' ${keep[@]+"${keep[@]}"} -czf - gw genesis genesis-time-ms l1-genesis-id \
    | vm "sudo -n su - app -c 'mkdir -p $VM_RUN && tar --warning=no-unknown-keyword -xzf - -C $VM_RUN'"
}

devkit_slot() { curl -s "$DEVKIT_STORE/blocks/latest" | jq -r '.slot // 0'; }

wait_synced() { # <node> [timeout_s]: until the node's L1 tip is within 10 slots of DevKit's
  local p s d i; p=$(http_port "$1")
  for i in $(seq 1 $(( ${2:-1200} / 5 ))); do
    s=$(yano_tip "$p" | jq -r '.slot // 0' 2>/dev/null); d=$(devkit_slot)
    if [ "${s:-0}" -gt 0 ] && [ $(( d - s )) -le 10 ]; then log "node $1 synced with DevKit (slot $s)"; return 0; fi
    [ $(( i % 12 )) = 0 ] && log "node $1 syncing: slot ${s:-0} of $d"
    sleep 5
  done
  log "node $1 NOT synced"; return 1
}

lovelace_at() { # <address>: the largest pure-ADA UTxO at an address, as txhash#index lovelace (DevKit's indexer)
  curl -s "$DEVKIT_STORE/addresses/$1/utxos?count=100" \
    | jq -r '[.[]? | select((.amount | length) == 1)] | sort_by(.amount[0].quantity | tonumber) | last
             | select(. != null) | "\(.tx_hash)#\(.output_index) \(.amount[0].quantity)"'
}

seed_remote_chainstate() { # the remote nodes start from node a's synced L1 store instead of a WAN sync from genesis
  log "copying node a's L1 chainstate to the remote nodes"
  COPYFILE_DISABLE=1 tar --no-mac-metadata -C "$RUN/a" --exclude '._*' -czf - chainstate \
    | vm "sudo -n su - app -c 'mkdir -p $VM_RUN/seed && rm -rf $VM_RUN/seed/chainstate && tar --warning=no-unknown-keyword -xzf - -C $VM_RUN/seed'" || return 1
  vmrun "for n in $REMOTE_NODES; do mkdir -p $VM_RUN/\$n && rm -rf $VM_RUN/\$n/chainstate && cp -a $VM_RUN/seed/chainstate $VM_RUN/\$n/; done; rm -rf $VM_RUN/seed; du -sh $VM_RUN/c/chainstate"
}

deploy() {
  curl -sf "$DEVKIT_STORE/blocks/latest" >/dev/null || { echo "DevKit's indexer at $DEVKIT_STORE does not answer" >&2; exit 2; }
  if [ ! -f "$RUN/phase0-done" ]; then
    log "deploy $CONFIG on DevKit: chain $CHAIN, seed salt $GW_SEED_SALT, slot zero at $(cat "$RUN/genesis-time-ms") ms"
    log "phase 0: nodes a and b follow DevKit as L1 only (first sync)"
    for n in $LOCAL_NODES; do start_node $n l1only; done
    for n in $LOCAL_NODES; do wait_ready "$(http_port $n)" 120 || exit 1; done
    for n in $LOCAL_NODES; do wait_synced $n || exit 1; done
    HUB=$(gw address hub)
    read -r O L <<< "$(lovelace_at "$HUB")"
    if [ -z "${O:-}" ] || [ "${L:-0}" -lt 10000000000 ]; then
      log "funding the hub $HUB from DevKit's faucet"
      curl -sf -X POST "$DEVKIT_ADMIN/local-cluster/api/addresses/topup" -H 'Content-Type: application/json' \
        -d "$(jq -nc --arg a "$HUB" '{address: $a, adaAmount: 20000}')" | jq -c . || exit 1
      for i in $(seq 1 30); do read -r O L <<< "$(lovelace_at "$HUB")"; [ "${L:-0}" -ge 10000000000 ] && break; sleep 2; done
    fi
    log "hub UTxO $O ($L lovelace)"
    for i in $(seq 1 30); do curl -sf "$A/utxos/${O%#*}/${O#*#}" >/dev/null && break; sleep 2; done
    local prior; read -r _ prior <<< "$(lovelace_at "$(gw address anchor)")"
    GW_ANCHOR_ADA=$(( ${prior:-0} / 1000000 + 100 > 500 ? ${prior:-0} / 1000000 + 100 : 500 )) gw distribute "$O" || exit 1
    GW_CHAIN_GENESIS=$CHAIN_GENESIS GW_SLOT_MS=$SLOT_MS GW_VALIDITY_SLOTS=120 \
      gw derive "$CHAIN" "$(cat "$RUN/genesis-time-ms")" julc || exit 1
    gw publish-refs || exit 1
    for w in c:ownerfee b:relayfee; do
      kh=$(gw wallets | awk -v w="${w#*:}" '$1 == w { print substr($3, 9, 8) }')
      echo 0 > "$GW_DIR/node-${w%%:*}-pending-ttl.$CHAIN.$kh"
    done
    gw mint-token 1000000000000 || exit 1
    gw send-token 10000000000 user1 user2 user3 user4 user5 user6 || exit 1
    for n in $LOCAL_NODES; do stop_node $n; done
    seed_remote_chainstate || exit 1
    touch "$RUN/phase0-done"
  fi
  log "phase 1: the payments chain on a..e ($GW_DA_MODE, threshold $THRESHOLD of 5)"
  [ -f "$RUN/gw-pushed" ] || { push_gw_dir all && touch "$RUN/gw-pushed"; }
  store_servers start
  start_node a app; wait_ready $HTTP_A 120 || exit 1
  local rest; rest=$(echo $NODES | tr ' ' '\n' | grep -vx a | tr '\n' ' ')
  sleep 2; for n in $rest; do start_node $n app; done
  for n in $rest; do wait_ready "$(http_port $n)" 300 || exit 1; done
  for n in $NODES; do wait_synced $n 600 || exit 1; done
  GEN=$(curl -s "$A/app-chain/state/identity" | jq -r .genesisId)
  [ "$GEN" = "$CHAIN_GENESIS" ] || { echo "effective state genesis id $GEN, not $CHAIN_GENESIS" >&2; exit 1; }
  BS=$(curl -s -H "X-API-Key: $APIKEY" -X POST "$A/app-chain/admin/anchor/bootstrap"); log "anchor bootstrap: $BS"
  for i in $(seq 1 60); do grep -q 'Script-anchor bootstrap CONFIRMED on L1' "$RUN/node-a.log" && break; sleep 2; done
  grep -q 'Script-anchor bootstrap CONFIRMED on L1' "$RUN/node-a.log" || { echo "anchor bootstrap not confirmed" >&2; exit 1; }
  for c in "boot-shards 0" "boot-shards 1" "boot-exit" "floor-topup 0 2000000" "floor-topup 1 2000000"; do
    # shellcheck disable=SC2086
    gw $c || exit 1
  done
  push_gw_dir # the remote tool reads the completed deployment record
  touch "$RUN/deployed"
  log "deployed; deployment record $GW_DIR/deploy.properties"
}

# ------------------------------------------------------------------ measurements
# Heights and block summaries come from the proposer (a minority site can fall behind; see WAN_CLUSTER_PILOT.md).
app_height() { curl -s "http://localhost:$(http_port "$PROPOSER")/api/v1/app-chain/status" | jq -r '.tipHeight // 0'; }

wait_receipt() { # <intentId> [timeout_s]: until the receipt is indexed on A
  local i; for i in $(seq 1 $(( ${2:-120} * 2 ))); do
    gw receipt "$1" 2>/dev/null | jq -e '.proofValid == true' >/dev/null && return 0; sleep 0.5
  done; return 1
}

step_done() { [ -f "$OUT/.prepared-$1" ]; }
prepare() { # each step once (a marker per step), so a failed prepare resumes
  if ! step_done users; then
    log "prepare: register user1..user6"
    for u in 1 2 3 4 5 6; do gw register user$u >> "$OUT/intents.jsonl"; done
    wait_receipt "$(tail -1 "$OUT/intents.jsonl" | jq -r .intentId)" || { echo "registration not final" >&2; exit 1; }
    touch "$OUT/.prepared-users"
  fi
  if ! step_done float-ada; then
    log "prepare: user1 deposits the ADA float (200 ADA)"
    gw tp deposits "$OUT/float-deposits.jsonl" user1:0:200000000 >/dev/null || exit 1
    touch "$OUT/.prepared-float-ada"
  fi
  if ! step_done float-usdm; then
    log "prepare: user1 deposits the USDM float (9,000 USDM)"
    gw tp deposits "$OUT/float-deposits.jsonl" user1:1:9000000000 >/dev/null || exit 1
    touch "$OUT/.prepared-float-usdm"
  fi
  if ! step_done accounts; then
    log "prepare: register $LOAD_ACCOUNTS load accounts"
    gw tp register 0 "$LOAD_ACCOUNTS" 200 | tee -a "$OUT/prepare.jsonl" | jq -c '{submitted, acceptedHttp, httpStatuses}'
    sleep 10
    touch "$OUT/.prepared-accounts"
  fi
  if ! step_done fund; then
    log "prepare: fund the $SENDERS senders (0.5 ADA and 50 USDM each, from user1)"
    gw tp fund user1 0 "$SENDERS" 500000 50000000 200 | tee -a "$OUT/prepare.jsonl" \
      | jq -c '{submitted, acceptedHttp, httpStatuses}'
    sleep 15
    touch "$OUT/.prepared-fund"
  fi
  gw balance user1 0; gw balance user1 1
}

sample_every() { awk -v r="$1" -v s="$SAMPLE_PER_S" 'BEGIN { e = int(r / s); print (e < 1 ? 1 : e) }'; }

drops() { # <label>: every node's drop counters, pool size and peers, and its stale sender-seq lines so far
  local n p
  for n in $NODES; do
    p=$(http_port "$n")
    # a remote node's metrics are read on the remote host: under load the shared HTTP tunnel can miss a 5 s timeout
    if remote "$n"; then vmrun "curl -s -m 10 http://localhost:$p/q/metrics"; else curl -s -m 10 "http://localhost:$p/q/metrics"; fi \
      | grep -E '^yano_appchain_(messages_dropped_total|messages_resequenced_total|own_pending|pool_size|peers_connected|stalled|messages_finalized_total|blocks_finalized_total|admission_(rejected|unavailable)_total)' \
      | sed "s/^/$n\t/" > "$OUT/metrics-$1-$n.tsv"
    printf '%s\t%s\t%s\n' "$1" "$n" "$(node_grep "$n" 'dropped: stale sender-seq' | wc -l | tr -d ' ')" >> "$OUT/stale-seq.tsv"
  done
}

generator() { # <node> <rate> <seconds> <label> <sender offset> <senders> <every>: one load generator, run on the
  # ingress node's own site so each payment's submission and receipt polling stay local to its ingress
  local n=$1 rate=$2 secs=$3 label=$4 offset=$5 senders=$6 every=$7 p; p=$(http_port "$n")
  if remote "$n"; then
    vmrun "mkdir -p $VM_OUT && cd $VM_RUN && GW_DIR=$VM_RUN/gw GW_KEYSET=$GW_KEYSET GW_SEED_SALT=$GW_SEED_SALT \
      GW_L1=http://localhost:$p/api/v1/ GW_APP=http://localhost:$p/api/v1/app-chain/ GW_TP_SENDER_OFFSET=$offset \
      $VM_TOOL/gw tp load $secs $rate $senders $RECIPIENTS $every $VM_OUT/samples-$label-$n.jsonl $label-$n \
      > $VM_OUT/gen-$label-$n.json 2> $VM_OUT/gen-$label-$n.err"
    vmget "$VM_OUT/gen-$label-$n.json" > "$OUT/gen-$label-$n.json"
    vmget "$VM_OUT/samples-$label-$n.jsonl" > "$OUT/samples-$label-$n.jsonl"
    vmget "$VM_OUT/accepted-$label-$n.tsv" > "$OUT/accepted-$label-$n.tsv"
  else
    GW_APP=http://localhost:$p/api/v1/app-chain/ GW_TP_SENDER_OFFSET=$offset \
      gw tp load "$secs" "$rate" "$senders" "$RECIPIENTS" "$every" "$OUT/samples-$label-$n.jsonl" "$label-$n" \
      > "$OUT/gen-$label-$n.json"
  fi
}

load_step() { # <rate> <seconds> <label>: half the rate to each ingress node (INGRESS, default "b d"), disjoint senders
  local rate=$1 secs=$2 label=$3 h0 h1 half every senders i=0 n pids=()
  half=$(awk -v r="$rate" 'BEGIN { print r / 2 }'); senders=$(( SENDERS / 2 ))
  every=$(sample_every "$half")
  h0=$(app_height)
  drops "$label-before"
  log "load $label: $rate/s for $secs s ($half/s to each of $INGRESS; $senders senders each) (app height $h0)"
  for n in $INGRESS; do
    generator "$n" "$half" "$secs" "$label" $(( i * senders )) "$senders" "$every" &
    pids+=($!); i=$((i + 1))
  done
  wait "${pids[@]}"
  sleep 5; h1=$(app_height)
  GW_APP=http://localhost:$(http_port "$PROPOSER")/api/v1/app-chain/ gw tp blocks "$h0" "$h1" "$OUT/blocks-$label.jsonl"
  drops "$label-after"
  summarize "$label"
  [ -n "${NO_AUDIT:-}" ] || audit "$label"
}

audit() { # <label>: on each ingress node, the outcome of every message id its generator got a 202 for (tp audit)
  local label=$1 n p pids=()
  for n in $INGRESS; do
    p=$(http_port "$n")
    if remote "$n"; then
      vmrun "cd $VM_RUN && GW_DIR=$VM_RUN/gw GW_KEYSET=$GW_KEYSET GW_SEED_SALT=$GW_SEED_SALT \
        GW_APP=http://localhost:$p/api/v1/app-chain/ $VM_TOOL/gw tp audit $VM_OUT/accepted-$label-$n.tsv \
        $VM_OUT/audit-$label-$n.jsonl 2> /dev/null" > "$OUT/audit-$label-$n.json" &
    else
      GW_APP=http://localhost:$p/api/v1/app-chain/ gw tp audit "$OUT/accepted-$label-$n.tsv" \
        "$OUT/audit-$label-$n.jsonl" > "$OUT/audit-$label-$n.json" &
    fi
    pids+=($!)
  done
  wait "${pids[@]}"
  for n in $INGRESS; do
    remote "$n" && vmget "$VM_OUT/audit-$label-$n.jsonl" > "$OUT/audit-$label-$n.jsonl"
    printf '%s\t%s\t%s\n' "$label" "$n" "$(cat "$OUT/audit-$label-$n.json")" | tee -a "$OUT/audit.tsv"
  done
}

summarize() { # <label>: the two generators' summaries as one load-<label>.json, and one line of steps.jsonl
  python3 - "$OUT" "$1" "$INGRESS" "$REMOTE_NODES" <<'PY' | tee -a "$OUT/steps.jsonl"
import json, os, sys
out, label, ingress, remote = sys.argv[1], sys.argv[2], sys.argv[3].split(), sys.argv[4].split()
gens = {s: json.load(open(os.path.join(out, f"gen-{label}-{s}.json"))) for s in ingress}
name = {s: f"{'vm' if s in remote else 'laptop'}-{s}" for s in ingress}
blocks = [json.loads(l) for l in open(os.path.join(out, f"blocks-{label}.jsonl")) if l.strip()]
def samples(site):
    p = os.path.join(out, f"samples-{label}-{site}.jsonl")
    return [json.loads(l) for l in open(p) if l.strip()] if os.path.exists(p) else []
def dist(v):
    v = sorted(v)
    if not v: return {"n": 0}
    pick = lambda q: v[max(0, -(-int(q * len(v) * 1000) // 1000) - 1)]
    return {"n": len(v), "p50": pick(0.5), "p95": pick(0.95), "p99": pick(0.99), "max": v[-1]}
def ts(b):
    for k in ("timestampMs", "timestamp", "time"):
        if k in b: return int(b[k])
    return 0
def count(b):
    for k in ("messageCount", "messages", "txCount"):
        if k in b: return b[k] if isinstance(b[k], int) else len(b[k])
    return 0
start = min(g["startMs"] for g in gens.values()); end = max(g["submitEndMs"] for g in gens.values())
inside = [b for b in blocks if start <= ts(b) <= end]
msgs = sum(count(b) for b in inside)
span = (max(ts(b) for b in inside) - min(ts(b) for b in inside)) / 1000 if len(inside) > 1 else 0
statuses = {}
for g in gens.values():
    for k, v in g["httpStatuses"].items(): statuses[k] = statuses.get(k, 0) + v
alls = {s: samples(s) for s in gens}
final = {s: [x["finalMs"] for x in v if "finalMs" in x] for s, v in alls.items()}
outcomes = {}
for v in alls.values():
    for x in v:
        k = x.get("outcome", "TIMEOUT") + (f"({x['reason']})" if x.get("reason") else "")
        outcomes[k] = outcomes.get(k, 0) + 1
combined = {"label": label, "targetRate": sum(g["targetRate"] for g in gens.values()), "startMs": start,
            "submitEndMs": end, "submitted": sum(g["submitted"] for g in gens.values()),
            "acceptedHttp": sum(g["acceptedHttp"] for g in gens.values()), "httpStatuses": statuses,
            "generators": gens}
json.dump(combined, open(os.path.join(out, f"load-{label}.json"), "w"))
line = {"label": label, "targetRate": combined["targetRate"],
        "offeredPerS": round(sum(g["offeredPerS"] for g in gens.values()), 1),
        "httpAccepted": combined["acceptedHttp"], "submitted": combined["submitted"], "httpStatuses": statuses,
        "finalizedInWindowPerS": round(msgs / ((end - start) / 1000), 1), "blocksInWindow": len(inside),
        "blockIntervalMs": round(1000 * span / max(1, len(inside) - 1)),
        "maxBlockMessages": max([count(b) for b in blocks] or [0]), "messagesAllBlocks": sum(count(b) for b in blocks),
        "submitToFinalMs": dist([x for v in final.values() for x in v]),
        "submitToFinalMsByIngress": {name[s]: dist(final[s]) for s in ingress},
        "postMsByIngress": {name[s]: gens[s]["postMs"] for s in ingress},
        "sampleOutcomes": outcomes,
        "generatorBackpressure": {s: g["generatorBackpressure"] for s, g in gens.items()},
        "receiptRecordBytes": gens[ingress[0]]["receiptRecordBytes"]}
print(json.dumps(line))
PY
}

pubstats() { # change sets and checkpoints in store lap, and the publication log lines of every node
  gw tp pubstats "$RUN/stores/lap" > "$OUT/pubstats.jsonl"
  grep -h 'published and read back from' "$RUN/node-a.log" > "$OUT/pub-leader.log"
  for n in b c d e; do node_grep $n 'own change set .* read back from' > "$OUT/pub-member-$n.log"; done
  for n in $NODES; do node_grep $n 'checkpoint at height .* exported'; done > "$OUT/pub-checkpoints.log"
  for n in $NODES; do node_grep $n 'checkpoint at height .* attested'; done >> "$OUT/pub-checkpoints.log"
  grep -h 'Script-anchor tx submitted\|Script-anchor co-sign round started' "$RUN/node-a.log" > "$OUT/anchor-a.log"
  wc -l "$OUT"/pub-*.log "$OUT/anchor-a.log"
}

sampler() { # every 10 s: per local node and generator, CPU %, cumulative CPU, RSS, heap used, app-chain disk, height
  while true; do
    local t; t=$(date +%s)
    # The laptop's 1-minute load average as its own row (node "load"), since other work shares this machine.
    printf '%s\tload\t%s\n' "$t" "$(sysctl -n vm.loadavg | awk '{print $2}')" >> "$OUT/resources.tsv"
    for n in $LOCAL_NODES; do
      local pid; pid=$(cat "$RUN/node-$n.pid" 2>/dev/null) || continue
      kill -0 "$pid" 2>/dev/null || continue
      local ps heap disk h
      # Each row carries the time of its own ps, and jcmd gets 5 s: on a loaded machine it can stall for minutes.
      t=$(date +%s)
      ps=$(ps -o %cpu=,time=,rss= -p "$pid" | awk '{print $1"\t"$2"\t"$3}')
      heap=$(perl -e 'alarm 5; exec @ARGV' jcmd "$pid" GC.heap_info 2>/dev/null | awk '/garbage-first heap|total/ { for (i=1;i<=NF;i++) if ($i == "used") { print $(i+1); exit } }')
      disk=$(du -sk "$RUN/$n/appchain" 2>/dev/null | cut -f1)
      h=$(curl -s -m 2 "http://localhost:$(http_port $n)/api/v1/app-chain/status" | jq -r '.tipHeight // ""')
      printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$t" "$n" "$ps" "$heap" "$disk" "$h" >> "$OUT/resources.tsv"
    done
    pgrep -f 'GatewayDevnet tp load' | while read -r g; do
      printf '%s\tgen\t%s\n' "$t" "$(ps -o %cpu=,time=,rss= -p "$g" | awk '{print $1"\t"$2"\t"$3}')" >> "$OUT/resources.tsv"
    done
    sleep 10
  done
}

remote_sampler() { # the same sampler on the remote host, for c, d, e and the remote generator
  local pids="" n f; for n in $REMOTE_NODES; do pids="$pids $n:$(cat "$RUN/node-$n.pid")"; done
  f=$(mktemp)
  cat > "$f" <<'SH'
#!/bin/bash
# <out tsv> <java home> <run dir> <node:pid>...
out=$1 jh=$2 run=$3; shift 3
while true; do
  t=$(date +%s)
  for np in "$@"; do
    n=${np%%:*}; pid=${np#*:}
    kill -0 "$pid" 2>/dev/null || continue
    ps=$(ps -o %cpu=,time=,rss= -p "$pid" | awk '{print $1"\t"$2"\t"$3}')
    heap=$("$jh/bin/jcmd" "$pid" GC.heap_info 2>/dev/null | awk '/garbage-first heap|total/ { for (i=1;i<=NF;i++) if ($i == "used") { print $(i+1); exit } }')
    disk=$(du -sk "$run/$n/appchain" 2>/dev/null | cut -f1)
    printf '%s\t%s\t%s\t%s\t%s\t\n' "$t" "$n" "$ps" "$heap" "$disk" >> "$out"
  done
  pgrep -f 'GatewayDevnet tp load' | while read -r g; do
    printf '%s\tgen-vm\t%s\n' "$t" "$(ps -o %cpu=,time=,rss= -p "$g" | awk '{print $1"\t"$2"\t"$3}')" >> "$out"
  done
  sleep 10
done
SH
  vmput "$f" "$VM_OUT/sampler.sh"; rm -f "$f"
  vmrun "chmod +x $VM_OUT/sampler.sh; nohup $VM_OUT/sampler.sh $VM_OUT/resources.tsv $VM_JAVA_HOME $VM_RUN $pids > /dev/null 2>&1 < /dev/null &
    echo \$! > $VM_OUT/sampler.pid"
}

case "${1:-}" in
  tunnels-up) tunnels forward; store_servers start; [ -n "${AB_RELAY:-}" ] && relay up; echo "forwards up" ;;
  relay-up) relay up ;;
  relay-down) relay down ;;
  partition) # <local node>: close its tunnels to every remote node and stop the a-b relay (AB_RELAY)
    m=$2; for n in $REMOTE_NODES; do for c in "$m$n" "$n$m"; do
      ssh -o ControlPath="$HOME/.ssh/cm/wan-$CONFIG-$c" -O exit "$VM" 2>/dev/null; done; done
    if [ -n "${PARTITION_KEEP_RELAY:-}" ]; then log "node $m partitioned from the remote site (a-b kept)"
    else relay down; log "node $m partitioned from every peer"; fi ;;
  heal) tunnels forward; relay up; log "node $2 healed" ;;
  tunnels-down) store_servers stop; tunnels cancel; echo "forwards down" ;;
  start)
    tunnels forward; [ -n "${AB_RELAY:-}" ] && relay up
    if [ -f "$RUN/deployed" ]; then
      push_gw_dir; store_servers start
      for n in $NODES; do running $n && { echo "node $n is already running"; continue; }; start_node $n app; done
      for n in $NODES; do wait_ready "$(http_port $n)" 300 || exit 1; done
      for n in $NODES; do wait_synced $n 600 || exit 1; done
    else
      deploy || exit 1
    fi
    ;;
  prepare) prepare ;;
  ramp) shift; for r in "$@"; do load_step "$r" "$STEP_S" "ramp-$r"; sleep "${RAMP_GAP_S:-20}"; done ;;
  sustain) load_step "$2" "$SUSTAIN_S" "sustain-$2" ;;
  summarize) summarize "$2" ;;
  drops) drops "$2" ;;
  audit) shift; for l in "$@"; do audit "$l"; done ;;
  deposits)
    for i in $(seq 1 "${DEPOSIT_ROUNDS:-2}"); do
      gw tp deposits "$OUT/deposits.jsonl" user2:0:20000000 user3:0:20000000 user4:0:20000000 user5:0:20000000 \
        user6:0:20000000 | jq -c '{user, vault, l1BlockToCreditedMs, l1SeenToCreditedMs, status}'
      gw tp deposits "$OUT/deposits.jsonl" user2:1:10000000 user3:1:10000000 user4:1:10000000 user5:1:10000000 \
        user6:1:10000000 | jq -c '{user, vault, l1BlockToCreditedMs, l1SeenToCreditedMs, status}'
    done
    ;;
  withdrawals)
    specs=(); for i in $(seq 0 $(( ${WITHDRAWALS:-10} - 1 ))); do
      u=user$(( 2 + i % 5 )); if [ $(( i % 2 )) = 0 ]; then specs+=("$u:0:3000000:0"); else specs+=("$u:1:1000000:1500000"); fi
    done
    gw tp withdrawals "$OUT/withdrawals${WD_LABEL:+-$WD_LABEL}.jsonl" "${WITHDRAW_SPACING_MS:-15000}" "${specs[@]}" \
      | jq -c '{user, vault, status, reservedToSettleMs, settleToPaidSeenMs, reservedToPaidSeenMs, submitToPaidSeenMs}'
    ;;
  pubstats) pubstats ;;
  sample-start)
    if ! { [ -f "$OUT/sampler.pid" ] && kill -0 "$(cat "$OUT/sampler.pid")" 2>/dev/null; }; then
      sampler > /dev/null 2>&1 &
      echo $! > "$OUT/sampler.pid"; echo "sampler pid $!"
    fi
    vmrun "[ -f $VM_OUT/sampler.pid ] && kill -0 \$(cat $VM_OUT/sampler.pid) 2>/dev/null" || remote_sampler
    ;;
  sample-stop)
    kill "$(cat "$OUT/sampler.pid")" 2>/dev/null; rm -f "$OUT/sampler.pid"
    vmrun "[ -f $VM_OUT/sampler.pid ] && kill \$(cat $VM_OUT/sampler.pid); rm -f $VM_OUT/sampler.pid"
    ;;
  collect) # the remote resources and node logs, next to the local ones
    vmget "$VM_OUT/resources.tsv" >> "$OUT/resources.tsv"
    vmrun "> $VM_OUT/resources.tsv"
    for n in $REMOTE_NODES; do vmget "$VM_RUN/node-$n.log" > "$RUN/node-$n.log"; done
    ;;
  orders-init) # <laptop RUN> <remote RUN>: the five nodes start from L1 stores a synced deployment left (stopped)
    [ -n "${ORDERS:-}" ] || { echo "orders-init is for CONFIG=orders" >&2; exit 2; }
    for n in $LOCAL_NODES; do mkdir -p "$RUN/$n"; cp -R "$2/a/chainstate" "$RUN/$n/"; done
    vmrun "for n in $REMOTE_NODES; do mkdir -p $VM_RUN/\$n && cp -a $3/c/chainstate $VM_RUN/\$n/; done; du -sh $VM_RUN/c/chainstate"
    vmput "$LOADGEN" "$VM_ROOT/LoadGen.java"
    touch "$RUN/deployed" ;;
  orders-load) # <label> <seconds> <rate> <vm|all>: the study's LoadGen (log mode, 128 B, concurrency 128, sample 50)
    # on the ingress nodes' own site: vm = c, d, e round-robin; all = c, d, e (3/5 of the rate) and a, b (2/5)
    label=$2 secs=$3 rate=$4 set=$5
    drops "$label-before"
    vt=""; for n in ${ORDERS_VM_INGRESS:-$REMOTE_NODES}; do vt="${vt:+$vt,}http://127.0.0.1:$(http_port $n)"; done
    lt=""; for n in $LOCAL_NODES; do lt="${lt:+$lt,}http://127.0.0.1:$(http_port $n)"; done
    nv=$(echo ${ORDERS_VM_INGRESS:-$REMOTE_NODES} | wc -w); nl=$(echo $LOCAL_NODES | wc -w)
    vr=$rate; [ "$set" = all ] && vr=$(( rate * nv / (nv + nl) ))
    lg="--chain orders --mode log --duration $secs --concurrency ${LG_CONC:-128} --size 128 --sample 50 --api-key $APIKEY"
    vmrun "cd $VM_ROOT && $VM_JAVA_HOME/bin/java -Xmx2g LoadGen.java --targets $vt --rate $vr $lg" \
      > "$OUT/orders-$label-vm.txt" 2>&1 &
    vp=$!
    if [ "$set" = all ]; then
      (cd "$OUT" && java -Xmx2g "$LOADGEN" --targets "$lt" --rate $(( rate - vr )) $lg) > "$OUT/orders-$label-lap.txt" 2>&1
    fi
    wait $vp
    drops "$label-after"
    grep -h "RESULT\|finalized\|latency\|drained" "$OUT"/orders-$label-*.txt ;;
  stop) for n in $NODES; do stop_node $n; done; store_servers stop; relay down ;;
  status)
    echo "DevKit slot $(devkit_slot)"
    for n in $NODES; do
      echo "node $n: L1 $(l1tip $n) app $(curl -s -m 5 "http://localhost:$(http_port $n)/api/v1/app-chain/status" \
        | jq -c '{height: .tipHeight, anchor: (.anchor // {} | {lastAnchoredHeight, lastError, publication})}')"
    done
    ;;
  *) sed -n '2,30p' "$0"; exit 2 ;;
esac
