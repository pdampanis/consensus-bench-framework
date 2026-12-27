#!/usr/bin/env bash
# Check the servers against a plan (preflight and disk guard), then start it on the load generator.
# Usage: scripts/aws/run_plan.sh <plan.tsv> <out> [rates.json]     Env: INV=deploy/inventory.env
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 9; I=${INV:-deploy/inventory.env}; L=~/.cache/cb-session; mkdir -p "$L"
[ $# -ge 2 ] || { sed -n '3p' scripts/aws/run_plan.sh >&2; exit 9; }
. <(sed -n '/^launch() {/,/^}/p' docs/CAMPAIGN_RUNBOOK.md)      # the one text of launch()
scripts/preflight.sh "$I" "$1" > "$L/preflight.log" 2>&1 & p=$!
scripts/disk_guard.sh "$I" > "$L/disk.log" 2>&1 & d=$!
wait $p; a=$?; wait $d; b=$?
grep -E 'FAIL|SKIP|^preflight:' "$L/preflight.log"; tail -n 1 "$L/disk.log"; echo "preflight rc $a, disk rc $b"
[ $a = 0 ] && [ $b = 0 ] || { echo "nothing started" >&2; exit 1; }
launch -i "$I" "$@" || exit 2
sleep 20; ( . scripts/inv.sh "$I"; on "$PUBLIC_LOADGEN" "tail -n 1 /root/$2.log | cut -c1-160" )
