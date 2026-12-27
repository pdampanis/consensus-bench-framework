#!/usr/bin/env bash
# Plan and apply all 9 servers. Billing starts here. Nothing may exist before; the
# plan must be exactly "30 to add"; an apply that needs more than 150 s stops.
# Usage: scripts/aws/deploy.sh ['+12 hours']     the lifetime of the nodes ('+36 hours' for the campaign)
# Needs: AWS_PROFILE and a fresh `aws login`. Logs: ~/.cache/cb-session/. Account numbers are masked.
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 9; L=~/.cache/cb-session; mkdir -p "$L"; umask 077; export TMPDIR=~/.cache
: "${AWS_PROFILE:?set AWS_PROFILE}"
m() { sed -E 's/[0-9]{12}/<account>/g'; }
scripts/zero_aws.sh 2>&1 | m | tail -n 1; [ "${PIPESTATUS[0]}" = 0 ] || { echo "not zero: nothing started" >&2; exit 2; }
cd infra/aws || exit 9
EXP=$(date -d "${1:-+12 hours}" +%s) || exit 9
terraform plan -input=false -no-color -var "expires_at=$EXP" -out="$L/servers.tfplan" > "$L/plan.log" 2>&1
grep -E '^Plan|^Error' "$L/plan.log" | m
grep -q '^Plan: 30 to add, 0 to change, 0 to destroy' "$L/plan.log" || { echo "unexpected plan: nothing started" >&2; exit 3; }
echo "apply starts $(date -u +%T) UTC, the nodes end $(date -u -d "@$EXP" '+%F %T') UTC"
timeout -s INT 150 terraform apply -input=false -no-color "$L/servers.tfplan" > "$L/apply.log" 2>&1; rc=$?
echo "apply rc $rc, $(date -u +%T) UTC"; grep -E 'Apply complete|^Error' "$L/apply.log" | m
exit $rc
