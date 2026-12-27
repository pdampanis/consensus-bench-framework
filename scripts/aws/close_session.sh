#!/usr/bin/env bash
# The end of the servers: every named archive must verify again, then destroy, then prove ZERO.
# Usage: scripts/aws/close_session.sh <archive> [archive ...]     Env: INV=deploy/inventory.env
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 9; I=${INV:-deploy/inventory.env}; L=~/.cache/cb-session; mkdir -p "$L"; export TMPDIR=~/.cache
: "${AWS_PROFILE:?set AWS_PROFILE}"; [ $# -ge 1 ] || { echo "name the archives" >&2; exit 9; }
m() { sed -E 's/[0-9]{12}/<account>/g'; }
( . scripts/inv.sh "$I"
  on "$PUBLIC_LOADGEN" "pgrep -af '^java -jar consensus-bench.jar'"; [ $? = 1 ] ) \
  || { echo "a run is still going, or the load generator does not answer: nothing deleted" >&2; exit 1; }
for a in "$@"; do scripts/verify.sh "$a" > "$L/verify.log" 2>&1 || { echo "NOT SAFE: $a" >&2; tail -n 3 "$L/verify.log"; exit 2; }; echo "safe: $a"; done
( cd infra/aws && terraform destroy -auto-approve -input=false -no-color -var "expires_at=$(date -d '+2 hours' +%s)" ) > "$L/destroy.log" 2>&1; rc=$?
echo "destroy rc $rc, $(date -u +%T) UTC: $(grep -E '^Destroy complete|^Error' "$L/destroy.log" | m)"; [ $rc = 0 ] || exit 3
scripts/zero_aws.sh 2>&1 | m | tail -n 2; exit "${PIPESTATUS[0]}"
