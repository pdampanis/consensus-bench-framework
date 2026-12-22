#!/usr/bin/env bash
# install_deadman.sh — the dead-man switch (D25) on EVERY VM: scripts/deadman.sh
# as /usr/local/sbin/thesis-deadman, the token as /etc/thesis/hcloud.token
# (0600, over SSH stdin), and infra/deadman/thesis-deadman.timer, enabled.
# Each VM then runs one dry run: against the live API on Hetzner (a bad token
# fails here, not at the deadline), against the fixture without systemd or API
# (the fake cloud, where the timer cannot run). A failed step stops the install.
# The token must be Read & Write: a read-only one passes the GET of a dry run
# but cannot DELETE.
# Run it FIRST after the apply: until then nothing stops the billing. It waits
# for SSH and for jq (cloud-init installs it), not for the end of cloud-init:
# a VM whose first boot failed needs the switch most. One VM with the switch
# deletes the whole cluster, so a VM that is not ready does not stop the rest.
# Usage: [HCLOUD_TOKEN=...] scripts/install_deadman.sh <inventory.env>
#   HCLOUD_TOKEN is required when the inventory says ENVIRONMENT=hetzner.
set -euo pipefail
. "$(dirname "$0")/inv.sh" "$1"
if [ "$ENVIRONMENT" = hetzner ] && [ -z "${HCLOUD_TOKEN:-}" ]; then
  echo "HCLOUD_TOKEN is not set: the dead-man switch needs it on Hetzner" >&2; exit 1
fi

ready() {  # up to 10 min
  local i
  for i in $(seq 1 120); do
    on "$1" 'command -v jq curl >/dev/null' 2>/dev/null && return
    sleep 5
  done
  return 1
}

missing=
for var in $(compgen -A variable | grep '^PUBLIC_' | sort); do
  ip=${!var}
  echo "== ${var#PUBLIC_} ($ip)"
  ready "$ip" || { echo "   no SSH or no jq after 10 min" >&2; missing+=" ${var#PUBLIC_}"; continue; }
  put scripts/deadman.sh "$ip:/usr/local/sbin/thesis-deadman"
  put infra/deadman/thesis-deadman.service "$ip:/etc/systemd/system/"
  put infra/deadman/thesis-deadman.timer "$ip:/etc/systemd/system/"
  on "$ip" 'chmod 755 /usr/local/sbin/thesis-deadman'
  [ -n "${HCLOUD_TOKEN:-}" ] && put_token "$ip"
  if on "$ip" '[ -d /run/systemd/system ]'; then
    # One command per line: under set -e a failure inside `a && b` does not stop.
    on "$ip" 'set -eo pipefail
      systemctl daemon-reload
      systemctl enable --now thesis-deadman.timer >/dev/null
      systemctl is-active -q thesis-deadman.timer
      echo "   timer active, next $(systemctl show -P NextElapseUSecRealtime thesis-deadman.timer)"
      thesis-deadman --dry-run | sed "s/^/   /"
      echo "   live dry run: ok"'
  else
    put infra/tests/fixtures/servers.json "$ip:/tmp/deadman-fixture.json"
    on "$ip" 'set -eo pipefail
      echo "   no systemd: timer not enabled"
      thesis-deadman --dry-run --servers /tmp/deadman-fixture.json --now 1800000001 | wc -l \
        | sed "s/^/   fixture dry run: /; s/$/ delete call(s)/"; rm -f /tmp/deadman-fixture.json'
  fi
done
if [ -n "$missing" ]; then
  echo "NO dead-man switch on:$missing. Repair the VM and run this again, or destroy." >&2; exit 1
fi
