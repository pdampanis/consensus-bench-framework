#!/usr/bin/env bash
# g3.sh — gate G3 (PLAN 5.4): the harness against the native tools, at one rate.
# For etcd n=3 and Paxos n=3, on the loadgen:
#   1. the harness: remote-run, open loop, RATE ops/s, warmup WARMUP s, then
#      MEASURE s measured, window WINDOW;
#   2. the native tool of the oracles image, through oracle-run (a fresh
#      cluster on the same VMs, started by the same provider recipe as
#      remote-run; the harness has no keep-the-cluster-up mode): a discarded
#      warmup pass of WARMUP s, then a measured pass of MEASURE s at RATE
#      ops/s with WINDOW concurrent clients (the harness's in-flight bound).
#      etcd: `benchmark put --rate` (v3.4.30), one connection per node (the
#      harness round-robins every endpoint); Paxos: Paxi's client benchmark
#      with Throttle = RATE (6823d0b), writes to node 1 (as the harness's
#      PaxiDriver). Both tools are rate-limited CLOSED loops (a client waits
#      for its reply and is timed from its actual send), not open loop:
#      g3.py compares their medians only when both sides kept up.
# Values: etcd 1024 B on both sides (the campaign's size); Paxos 10 B on both
# sides, because Paxi's client always writes a 10-byte varint
# (binary.MaxVarintLen64), so the harness's Paxos run uses --valsize 10.
# Then it copies /root/g3-<UTC>/ to <dest_root>/<UTC>/ on the laptop and runs
# scripts/g3.py report on it (g3.tsv; band ±15 %, PROVISIONAL – the author
# confirms at G3). The archive is not a campaign tree: never give it to
# verify.sh or analyse.py.
#
# Usage: scripts/g3.sh <inventory.env> <dest_root> [rate] [warmup] [measure] [window]
#   defaults 225 60 120 1200: the canary's etcd and Paxos baseline shape (75 %
#   of the canary stand-in r_max 300, campaign/canary-rates.json; D22 measure
#   max(120, 15000/225) = 120 s; the stand-in window 1200), below every
#   step-ladder start (etcd 1000, Paxos 500).
# Env: SYSTEMS="etcd paxos" (default), or one of them: a round at 75 % of its
#   own r_max, because the two maxima differ (D59).
# Exit: g3.py's (0 all within 15 %, 1 a value outside it or not comparable,
#   2 an input missing, or a harness run not complete); 3 when a run failed
#   (nothing to compare).
set -uo pipefail
. "$(dirname "$0")/inv.sh" "$1"
DEST_ROOT=${2:?usage: g3.sh <inventory.env> <dest_root> [rate] [warmup] [measure] [window]}
RATE=${3:-225} WARMUP=${4:-60} MEASURE=${5:-120} WINDOW=${6:-1200}
SYSTEMS=${SYSTEMS:-etcd paxos}
case $SYSTEMS in "etcd paxos"|etcd|paxos) ;; *) echo "g3: SYSTEMS is etcd, paxos or both" >&2; exit 2 ;; esac
for v in "$RATE" "$WARMUP" "$MEASURE" "$WINDOW"; do
  case $v in ''|*[!0-9]*|0) echo "g3: rate, warmup, measure and window are positive integers" >&2; exit 2 ;; esac
done
STAMP=$(date -u +%Y-%m-%dT%H%M%SZ)
G=g3-$STAMP LG=$PUBLIC_LOADGEN
DEST=$(realpath -m "$DEST_ROOT")/$STAMP
TIMEOUT=$(( 2 * (WARMUP + MEASURE) + 600 ))
RSYNC=(rsync -a -e "ssh ${SSH_OPTS[*]}")
# The native tools run in a container of this name. Killing its docker CLI
# (oracle-run's timeout) does not stop it, and a stray benchmark redials the
# next cluster on the same IPs (review B-R8 M1): it is removed before and
# after every oracle-run, whatever the run's exit code.
NATIVE=thesis-g3-native
native_gone() {
  on "$LG" "docker rm -f $NATIVE >/dev/null 2>&1; [ -z \"\$(docker ps -aq --filter name=^$NATIVE\$)\" ]"
}

alive=$(on "$LG" "pgrep -af '^java -jar consensus-bench.jar (campaign|remote|oracle)-run' || true") \
  || { echo "g3: cannot reach the loadgen" >&2; exit 2; }
[ -z "$alive" ] || { printf 'g3: a harness run is alive on the loadgen, nothing started:\n%s\n' "$alive" >&2; exit 2; }
on "$LG" 'docker image inspect oracles >/dev/null' \
  || { echo "g3: no oracles image on the loadgen (scripts/ship_images.sh)" >&2; exit 2; }

tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
cat > "$tmp/native-etcd.sh" <<'EOF'
# etcd benchmark put: the warmup pass, then the measured pass (g3.py reads after "== measure").
set -euo pipefail
bench() {
  docker run --rm --name thesis-g3-native --network host oracles benchmark --precise \
    --endpoints "$HOSTPORTS" --conns 3 --clients "$WINDOW" put --rate "$RATE" --total "$1" \
    --key-size 8 --key-space-size 1000 --val-size 1024
}
echo "== warmup ($WARMUP s at $RATE ops/s, discarded)"; bench $(( RATE * WARMUP ))
echo "== measure ($MEASURE s at $RATE ops/s)"; bench $(( RATE * MEASURE ))
EOF
cat > "$tmp/native-paxos.sh" <<'EOF'
# Paxi client benchmark, writes only, Throttle = RATE, Concurrency = WINDOW,
# against node 1 (the entry the harness's PaxiDriver uses for Paxos). Its
# config is the cluster's own, read from node 1, with a benchmark section.
set -euo pipefail
W=/root/$G/paxi; mkdir -p "$W"
ssh -i "$SSH_KEY" -o BatchMode=yes -o StrictHostKeyChecking=accept-new "$SSH_USER@${NODES%%,*}" \
  cat /root/thesis-paxi-config.json > "$W/cluster-config.json"
pass() {  # pass <label> <seconds>
  jq --argjson T "$2" --argjson R "$RATE" --argjson C "$WINDOW" \
    '.benchmark = (.benchmark // {}) + {T: $T, N: 0, K: 1000, W: 1, Throttle: $R,
       Concurrency: $C, Distribution: "uniform", LinearizabilityCheck: false, Conflicts: 0, Min: 0}' \
    "$W/cluster-config.json" > "$W/config-$1.json"
  mkdir -p "$W/$1"
  echo "== $1 ($2 s at $RATE ops/s)"
  docker run --rm --name thesis-g3-native --network host -v "$W:/w" -w "/w/$1" oracles paxi-client \
    -config "/w/config-$1.json" -id 1.1 -algorithm paxos -log_dir "/w/$1"
  cat "$W/$1"/paxi-client.*.log
}
pass warmup "$WARMUP"
pass measure "$MEASURE"
EOF
on "$LG" "mkdir -p /root/$G" && put "$tmp/native-etcd.sh" "$LG:/root/$G/" && put "$tmp/native-paxos.sh" "$LG:/root/$G/" \
  || { echo "g3: cannot write /root/$G on the loadgen" >&2; exit 2; }
on "$LG" "cd /root && { echo 'g3 $STAMP rate=$RATE warmup=$WARMUP measure=$MEASURE window=$WINDOW systems=${SYSTEMS// /,}'; \
  grep '^ENVIRONMENT=' deploy/inventory.env; echo \"jar \$(sha256sum consensus-bench.jar | cut -c1-64)\"; \
  echo \"oracles \$(docker image inspect -f '{{.Id}}' oracles)\"; } > $G/g3-params.txt"

failed=0
for s in $SYSTEMS; do
  valsize=1024; [ "$s" = paxos ] && valsize=10
  echo "== g3 $s n=3: harness, remote-run at $RATE ops/s ($WARMUP s warmup + $MEASURE s, $valsize B values)"
  on "$LG" "cd /root && java -jar consensus-bench.jar remote-run --system $s --size 3 \
      --rate $RATE --warmup $WARMUP --duration $(( WARMUP + MEASURE )) --window $WINDOW --valsize $valsize \
      --run g3-$s --inventory deploy/inventory.env --out $G/harness > $G/harness-$s.log 2>&1" \
    || { echo "g3: the harness run of $s failed (/root/$G/harness-$s.log)" >&2; failed=1; }
  echo "== g3 $s n=3: native tool, oracle-run on a fresh cluster"
  native_gone || { echo "g3: cannot remove a $NATIVE container on the loadgen; stopped" >&2; failed=1; break; }
  on "$LG" "cd /root && RATE=$RATE WARMUP=$WARMUP MEASURE=$MEASURE WINDOW=$WINDOW G=$G \
      java -jar consensus-bench.jar oracle-run --system $s --size 3 --inventory deploy/inventory.env \
      --out $G/native-$s.txt --timeout $TIMEOUT --command 'bash /root/$G/native-$s.sh' > $G/oracle-$s.log 2>&1" \
    || { echo "g3: the native run of $s failed (/root/$G/oracle-$s.log, /root/$G/native-$s.txt)" >&2; failed=1; }
  native_gone || { echo "g3: a $NATIVE container is still on the loadgen (docker rm -f $NATIVE there); stopped" >&2; failed=1; break; }
done

mkdir -p "$DEST"
"${RSYNC[@]}" "root@$LG:/root/$G/" "$DEST/" || { echo "g3: copying /root/$G failed" >&2; exit 2; }
echo "copied -> $DEST"
[ "$failed" = 0 ] || { echo "g3: a run failed: read the logs in $DEST; nothing compared" >&2; exit 3; }
python3 scripts/g3.py report "$DEST"
