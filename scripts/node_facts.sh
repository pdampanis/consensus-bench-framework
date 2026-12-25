#!/usr/bin/env bash
# node_facts.sh - hardware provenance, once per apply (PLAN 1.9, branch B3.6).
#
# Run it on the LOADGEN after cloud-init is done and before the first run:
#
#   scripts/node_facts.sh [--inventory deploy/inventory.env] [--ssh-user root] \
#       [--server-type ccx13]
#   scripts/node_facts.sh --selftest
#
# For every consensus node of the inventory it records the server type, CPU
# model, vCPUs, RAM, kernel, fsync p50/p99 and the node's row of the RTT
# matrix, and writes node_facts.tsv beside the inventory. That file is the
# apply-time record: the harness reads it on every run and validity gate 12
# FAILs a run whose hw_fingerprint differs from it.
#
# hw_fingerprint = the first 12 hex characters of
#   sha256("<server type>|<cpu model>|<vcpus>|<ram MiB>|<kernel>")
# The four measured facts come from FACTS_CMD, which RemoteRunner
# (HwFingerprint.FACTS_COMMAND) sends verbatim; a harness test pins the two
# texts together. --server-type defaults to SERVER_TYPE in the inventory,
# else "unknown": the type is declared at apply time, never guessed.
#
# Exit codes: 0 ok, 1 a node could not be read, 2 bad arguments.
set -euo pipefail

# shellcheck disable=SC2016  # expanded on the node, not here
FACTS_CMD='echo "$(grep -m1 "^model name" /proc/cpuinfo | cut -d: -f2- | sed "s/^ *//")|$(nproc)|$(($(grep -m1 "^MemTotal:" /proc/meminfo | tr -s " " | cut -d " " -f2) / 1024))|$(uname -r)"'

# 1000 x (write 4 KiB, fsync), on the disk of /var/tmp (AWS: the local NVMe); prints "p50 p99" in us.
FSYNC_PY='
import os, time
path = "/var/tmp/node_facts.fsync"
f = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
t = []
for _ in range(1000):
    os.write(f, b"x" * 4096)
    s = time.perf_counter()
    os.fsync(f)
    t.append(time.perf_counter() - s)
os.close(f)
os.unlink(path)
t.sort()
print("%.0f %.0f" % (t[499] * 1e6, t[989] * 1e6))
'

COLUMNS="node	ip	server_type	cpu_model	vcpus	ram_mib	kernel	hw_fingerprint	fsync_p50_us	fsync_p99_us	rtt_avg_ms"

fingerprint() {   # $1 = "type|cpu|vcpus|ram|kernel"
  printf '%s' "$1" | sha256sum | cut -c1-12
}

inv_value() {     # $1 = inventory file, $2 = key
  sed -n "s/^$2=//p" "$1" | head -n 1
}

remote() {        # $1 = ip, $2 = command; stdin passes through
  ssh -n -i "$SSH_KEY" -o BatchMode=yes -o StrictHostKeyChecking=accept-new \
      -o ConnectTimeout=10 "$SSH_USER@$1" "$2"
}

remote_stdin() {  # like remote, but the command reads stdin
  ssh -i "$SSH_KEY" -o BatchMode=yes -o StrictHostKeyChecking=accept-new \
      -o ConnectTimeout=10 "$SSH_USER@$1" "$2"
}

rtt_row() {       # $1 = ip of this node, then every node's ip; "1=0.412,2=-,..."
  local self=$1; shift
  local out="" n=0 p avg
  for p in "$@"; do
    n=$((n + 1))
    if [ "$p" = "$self" ]; then
      avg="-"
    else
      avg=$(remote "$self" "ping -c 10 -i 0.2 -q $p" \
            | awk -F/ '/^(rtt|round-trip)/ {print $5}') || true
      avg=${avg:-NA}   # no reply: unmeasured, never 0
    fi
    out="$out${out:+,}$n=$avg"
  done
  printf '%s' "$out"
}

collect() {       # $1 = inventory, $2 = server type; prints the TSV
  local inv=$1 type=$2 count ips=() i ip facts fsync
  count=$(inv_value "$inv" CONSENSUS_NODE_COUNT)
  [ -n "$count" ] || { echo "no CONSENSUS_NODE_COUNT in $inv" >&2; return 2; }
  for i in $(seq 1 "$count"); do
    ip=$(inv_value "$inv" "PRIVATE_NODE$i")
    [ -n "$ip" ] || { echo "no PRIVATE_NODE$i in $inv" >&2; return 2; }
    ips+=("$ip")
  done
  printf '%s\n' "$COLUMNS"
  for i in $(seq 1 "$count"); do
    ip=${ips[$((i - 1))]}
    facts=$(remote "$ip" "$FACTS_CMD") || { echo "node $i ($ip): facts failed" >&2; return 1; }
    [[ $facts =~ ^[^|]*\|[0-9]+\|[0-9]+\|[^|]+$ ]] \
      || { echo "node $i ($ip): unexpected facts '$facts'" >&2; return 1; }
    fsync=$(printf '%s' "$FSYNC_PY" | remote_stdin "$ip" "python3 -") || fsync="NA NA"
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$i" "$ip" "$type" \
      "$(printf '%s' "$facts" | tr '|' '\t')" "$(fingerprint "$type|$facts")" \
      "$(printf '%s' "$fsync" | tr ' ' '\t')" "$(rtt_row "$ip" "${ips[@]}")"
  done
}

selftest() {
  tmp=$(mktemp -d)
  trap 'rm -rf "$tmp"' EXIT

  # 1. The fingerprint, pinned; HwFingerprintTest pins the same value.
  [ "$(fingerprint 'ccx13|AMD EPYC Processor|2|7937|6.8.0-51-generic')" = fd11a3b150df ] \
    || { echo "selftest FAIL: fingerprint"; return 1; }

  # 2. FACTS_CMD runs here and gives cpu|vcpus|ram|kernel.
  local here
  here=$(sh -c "$FACTS_CMD")
  [[ $here =~ ^[^|]*\|$(nproc)\|$(awk '/^MemTotal:/ {print int($2 / 1024)}' /proc/meminfo)\|$(uname -r)$ ]] \
    || { echo "selftest FAIL: facts '$here'"; return 1; }

  # 3. A two-node inventory through stubbed SSH: one row per node, the
  #    fingerprint over the declared type and the node's facts, the RTT row.
  printf 'CONSENSUS_NODE_COUNT=2\nPRIVATE_NODE1=10.0.0.11\nPRIVATE_NODE2=10.0.0.12\n' \
    > "$tmp/inventory.env"
  remote() {
    case "$2" in
      "$FACTS_CMD") echo "AMD EPYC Processor|2|7937|6.8.0-51-generic" ;;
      ping*) echo "rtt min/avg/max/mdev = 0.300/0.412/0.600/0.050 ms" ;;
      *) return 9 ;;
    esac
  }
  remote_stdin() { cat >/dev/null; echo "812 2034"; }
  collect "$tmp/inventory.env" ccx13 > "$tmp/node_facts.tsv"
  local want
  want="$COLUMNS
1	10.0.0.11	ccx13	AMD EPYC Processor	2	7937	6.8.0-51-generic	fd11a3b150df	812	2034	1=-,2=0.412
2	10.0.0.12	ccx13	AMD EPYC Processor	2	7937	6.8.0-51-generic	fd11a3b150df	812	2034	1=0.412,2=-"
  [ "$(cat "$tmp/node_facts.tsv")" = "$want" ] \
    || { echo "selftest FAIL: tsv"; diff <(echo "$want") "$tmp/node_facts.tsv"; return 1; }

  # 4. Fail closed: a node that does not answer, or answers garbage, fails
  #    the record; a missing fsync or ping reply is NA, never a made-up 0.
  remote_stdin() { cat >/dev/null; return 127; }
  remote() {
    case "$2" in
      "$FACTS_CMD") echo "AMD EPYC Processor|2|7937|6.8.0-51-generic" ;;
      ping*) echo "10 packets transmitted, 0 received, 100% packet loss"; return 1 ;;
    esac
  }
  collect "$tmp/inventory.env" ccx13 > "$tmp/degraded.tsv"
  grep -q $'\tNA\tNA\t1=-,2=NA$' "$tmp/degraded.tsv" \
    || { echo "selftest FAIL: NA"; cat "$tmp/degraded.tsv"; return 1; }
  remote() { echo "oops"; }
  if collect "$tmp/inventory.env" ccx13 > /dev/null 2>&1; then
    echo "selftest FAIL: unexpected facts must fail"; return 1
  fi
  remote() { return 255; }
  if collect "$tmp/inventory.env" ccx13 > /dev/null 2> "$tmp/err"; then
    echo "selftest FAIL: an unreachable node must fail"; return 1
  fi
  grep -q '^node 1 (10.0.0.11): facts failed$' "$tmp/err" \
    || { echo "selftest FAIL: the error must name the unreachable node"; return 1; }
  echo "selftest OK"
}

main() {
  local inv=deploy/inventory.env type=""
  SSH_USER=root
  while [ $# -gt 0 ]; do
    case "$1" in
      --selftest) selftest; return ;;
      --inventory) inv=$2; shift 2 ;;
      --ssh-user) SSH_USER=$2; shift 2 ;;
      --server-type) type=$2; shift 2 ;;
      *) echo "unknown argument: $1" >&2; return 2 ;;
    esac
  done
  [ -f "$inv" ] || { echo "no inventory at $inv" >&2; return 2; }
  SSH_KEY=$(inv_value "$inv" SSH_KEY)
  type=${type:-$(inv_value "$inv" SERVER_TYPE)}
  type=${type:-unknown}
  local out
  out="$(dirname "$inv")/node_facts.tsv"
  collect "$inv" "$type" > "$out.tmp"
  mv "$out.tmp" "$out"
  echo "node facts -> $out"
}

main "$@"
