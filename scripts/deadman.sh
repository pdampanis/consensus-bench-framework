#!/usr/bin/env bash
# deadman.sh — the dead-man switch (D25). Hetzner bills every server that
# EXISTS, powered off or not, so this DELETES servers through the API:
#   now > expires          every campaign=thesis server except loadgen and obs
#   now > expires + 86400  the loadgen and obs too (they hold the only
#                          uncollected results and Prometheus TSDB, and
#                          collect.sh needs both, so they get one more day)
# `expires` is each server's own label (epoch seconds, set by main.tf from
# expires_at); to extend, relabel the servers. A campaign=thesis server
# without a valid expires label is reported and left alone.
# Runs on EVERY VM from thesis-deadman.timer (infra/deadman/), so one hung VM
# does not matter; the token is /etc/thesis/hcloud.token (0600). The VM's own
# server goes last. The watchdog on the laptop only alerts.
#
# Usage: deadman.sh [--dry-run] [--servers <servers.json>] [--now <epoch>]
#   --servers reads an API-shaped JSON file instead of the API (dry run only).
set -euo pipefail
API=https://api.hetzner.cloud/v1
TOKEN_FILE=/etc/thesis/hcloud.token
dry=0 servers="" now=$(date +%s)
while [ $# -gt 0 ]; do
  case $1 in
    --dry-run) dry=1 ;;
    --servers) servers=${2:?}; shift ;;
    --now) now=${2:?}; shift ;;
    *) echo "usage: deadman.sh [--dry-run] [--servers <file>] [--now <epoch>]" >&2; exit 2 ;;
  esac
  shift
done
if [ -n "$servers" ] && [ "$dry" = 0 ]; then
  echo "--servers is for --dry-run only" >&2; exit 2
fi
api() { curl -fsS -m 30 -H "Authorization: Bearer $(cat "$TOKEN_FILE")" "$@"; }

if [ -n "$servers" ]; then json=$(cat "$servers")
else json=$(api "$API/servers?label_selector=campaign%3Dthesis&per_page=50")
fi

# One line per thesis server: id name role expires (expires "-" if invalid);
# this VM's own server last.
list=$(jq -r --arg self "$(hostname)" '
  .servers | map(select(.labels.campaign == "thesis"))
  | sort_by(.name == $self) | .[]
  | [.id, .name, (.labels.role // "-"),
     (.labels.expires // "" | if test("^[0-9]+$") then . else "-" end)] | @tsv' <<<"$json")

while IFS=$'\t' read -r id name role expires; do
  [ -n "$id" ] || continue
  if [ "$expires" = - ]; then
    echo "WARNING: $name has no valid expires label; not deleting" >&2; continue
  fi
  grace=0; case $role in loadgen | obs) grace=86400 ;; esac
  [ "$now" -gt $((expires + grace)) ] || continue
  line="DELETE /v1/servers/$id $name role=$role expires=$expires"
  if [ "$dry" = 1 ]; then echo "dry-run: $line"
  else
    echo "$(date -u +%FT%TZ) $line"
    # Another VM may have deleted it already: report and go on.
    api -X DELETE "$API/servers/$id" >/dev/null || echo "  delete of $name failed (gone already?)" >&2
  fi
done <<<"$list"
