#!/usr/bin/env bash
# disk_guard.sh — refuses to start a block the disks cannot finish (N-6).
# ENOSPC on the loadgen mid-block does not stop the run: every later cell
# writes a truncated artifact while the cluster keeps billing. The places
# that fill: the loadgen (results, the only copy until collection), obs (the
# TSDB), the nodes (container logs, SUT data; on AWS /root and
# /var/lib/docker lie on another disk than /, so the fullest one counts).
# From the handoff pack, adapted.
# Run it before every block; campaign_watchdog.sh runs it on every poll.
#
# Usage: scripts/disk_guard.sh <inventory.env> [min_free_gib]   (default 20)
#   REMOTE_RESULTS: the results path on the loadgen (default results).
# Exit: 0 all clear, 1 a VM is below the floor, 2 a VM did not answer.
#   1 outranks 2, and every VM is reported either way.
set -euo pipefail
. "$(dirname "$0")/inv.sh" "$1"
MIN_GIB=${2:-20}
RESULTS=${REMOTE_RESULTS:-results}
low=0 unknown=0

for var in $(compgen -A variable | grep '^PUBLIC_' | sort); do
  ip=${!var} name=${var#PUBLIC_}
  kb=$(on "$ip" "df -Pk / /root /var/lib/docker | awk 'NR>1 && (m == \"\" || \$4 < m) {m = \$4} END {print m}'" 2>/dev/null || true)
  if ! [[ $kb =~ ^[0-9]+$ ]]; then
    echo "UNREACHABLE  $name ($ip): cannot read its free disk" >&2; unknown=1; continue
  fi
  gib=$((kb / 1048576))
  if [ "$gib" -lt "$MIN_GIB" ]; then
    echo "LOW DISK     $name ($ip): $gib GiB free < $MIN_GIB GiB floor" >&2; low=1
  else
    echo "ok           $name ($ip): $gib GiB free"
  fi
done
echo "results tree on the loadgen ($RESULTS):" \
  "$(on "$PUBLIC_LOADGEN" "du -sh $RESULTS 2>/dev/null | cut -f1" 2>/dev/null || echo unknown)"

if [ "$low" = 1 ]; then echo "disk_guard: FAIL — collect and prune before the next block" >&2; exit 1; fi
if [ "$unknown" = 1 ]; then echo "disk_guard: INCONCLUSIVE — a VM did not answer" >&2; exit 2; fi
echo "disk_guard: PASS (floor $MIN_GIB GiB)"
