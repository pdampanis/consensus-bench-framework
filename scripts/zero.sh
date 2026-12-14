#!/usr/bin/env bash
# zero.sh — after `terraform destroy`: nothing is left to bill. The Hetzner
# project is dedicated to the thesis, so BOTH lists must be empty: servers and
# primary IPs (an unattached primary IP still costs money).
# Usage: HCLOUD_TOKEN=... scripts/zero.sh
set -uo pipefail
# The token names the project. Without it hcloud would use the CLI's active
# context, which may be another project, and could print ZERO for the wrong one.
: "${HCLOUD_TOKEN:?set HCLOUD_TOKEN to the token of the thesis project}"
servers=$(hcloud server list -o noheader) || { echo "hcloud server list failed" >&2; exit 2; }
ips=$(hcloud primary-ip list -o noheader) || { echo "hcloud primary-ip list failed" >&2; exit 2; }
if [ -z "$servers$ips" ]; then
  echo "ZERO: no servers, no primary IPs"
  exit 0
fi
[ -n "$servers" ] && printf 'servers left:\n%s\n' "$servers"
[ -n "$ips" ] && printf 'primary IPs left:\n%s\n' "$ips"
echo "NOT ZERO: delete these (terraform destroy, or hcloud ... delete)"
exit 1
