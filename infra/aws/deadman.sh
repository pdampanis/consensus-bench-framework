#!/bin/sh
# deadman.sh — the dead-man switch on AWS (D25, D54), run every 10 min by
# thesis-deadman.timer on EVERY VM: past its deadline the VM ends itself.
# poweroff = terminate here (instance_initiated_shutdown_behavior), so the VM
# and its disk are gone and the bill stops; no credential is on any VM.
#   role=node          at `expires`
#   role=loadgen, obs  24 h later (they hold the uncollected results and TSDB)
# `expires` (epoch seconds) and `role` are the VM's own tags, set by main.tf;
# to extend, apply again with a new expires_at. Without a valid tag it does
# nothing and fails; main.tf's schedules still end the VM.
# Usage: thesis-deadman [--dry-run]
imds=http://169.254.169.254/latest
t=$(curl -fsS -m 5 -X PUT -H 'X-aws-ec2-metadata-token-ttl-seconds: 60' $imds/api/token) || exit 1
tag() { curl -fsS -m 5 -H "X-aws-ec2-metadata-token: $t" "$imds/meta-data/tags/instance/$1"; }
expires=$(tag expires) && role=$(tag role) || exit 1
case $expires in '' | *[!0-9]*) echo "no valid expires tag: $expires" >&2; exit 1 ;; esac
case $role in
  node) grace=0 ;;
  loadgen | obs) grace=86400 ;;
  *) echo "no valid role tag: $role" >&2; exit 1 ;;
esac
left=$((expires + grace - $(date +%s)))
echo "role=$role: ends itself in $left s"
[ "${1:-}" = --dry-run ] || [ "$left" -ge 0 ] || systemctl poweroff
