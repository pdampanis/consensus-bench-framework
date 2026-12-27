#!/usr/bin/env bash
# Everything between the apply and the first plan: the dead-man switch, monitoring,
# the load generator, the images and the preflight. Launches nothing.
# Usage: scripts/aws/setup.sh [inventory.env]     Logs: ~/.cache/cb-session/
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 9; I=${1:-deploy/inventory.env}; L=~/.cache/cb-session; mkdir -p "$L"
t() { date -u +%T; }
scripts/install_deadman.sh "$I" > "$L/deadman.log" 2>&1; rc=$?
echo "$(t) dead-man switch rc $rc: $(grep -c 'live dry run: ok' "$L/deadman.log") servers ok"; [ $rc = 0 ] || exit 2
scripts/deploy_obs.sh "$I" > "$L/obs.log" 2>&1 & obs=$!
scripts/bootstrap_loadgen.sh "$I" > "$L/bootstrap.log" 2>&1; b=$?
echo "$(t) load generator rc $b: $(grep 'jar sha256' "$L/bootstrap.log")"; [ $b = 0 ] || { wait $obs; exit 3; }
scripts/ship_images.sh "$I" > "$L/images.log" 2>&1; r=$?; echo "$(t) images rc $r"
wait $obs; o=$?; echo "$(t) monitoring rc $o"; [ $r = 0 ] && [ $o = 0 ] || exit 4
scripts/preflight.sh "$I" > "$L/preflight.log" 2>&1; p=$?; grep -E 'FAIL|SKIP|^preflight' "$L/preflight.log"; echo "$(t) preflight rc $p"
exit $p
