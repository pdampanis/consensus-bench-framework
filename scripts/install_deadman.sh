#!/usr/bin/env bash
# install_deadman.sh — the dead-man switch (D25) on EVERY VM: scripts/deadman.sh
# as /usr/local/sbin/thesis-deadman, the token as /etc/thesis/hcloud.token
# (0600, over SSH stdin), and infra/deadman/thesis-deadman.timer, enabled.
# Each VM then runs one dry run: against the live API on Hetzner (a bad token
# fails here, not at the deadline), against the fixture without systemd or API
# (the fake cloud, where the timer cannot run).
# Usage: [HCLOUD_TOKEN=...] scripts/install_deadman.sh <inventory.env>
#   HCLOUD_TOKEN is required when the inventory says ENVIRONMENT=hetzner.
set -euo pipefail
. "$(dirname "$0")/inv.sh" "$1"
if [ "$ENVIRONMENT" = hetzner ] && [ -z "${HCLOUD_TOKEN:-}" ]; then
  echo "HCLOUD_TOKEN is not set: the dead-man switch needs it on Hetzner" >&2; exit 1
fi

for var in $(compgen -A variable | grep '^PUBLIC_' | sort); do
  ip=${!var}
  echo "== ${var#PUBLIC_} ($ip)"
  put scripts/deadman.sh "$ip:/usr/local/sbin/thesis-deadman"
  put infra/deadman/thesis-deadman.service "$ip:/etc/systemd/system/"
  put infra/deadman/thesis-deadman.timer "$ip:/etc/systemd/system/"
  on "$ip" 'chmod 755 /usr/local/sbin/thesis-deadman'
  [ -n "${HCLOUD_TOKEN:-}" ] && put_token "$ip"
  if on "$ip" '[ -d /run/systemd/system ]'; then
    on "$ip" 'systemctl daemon-reload && systemctl enable --now thesis-deadman.timer >/dev/null
      echo "   timer $(systemctl is-active thesis-deadman.timer), next $(systemctl show -P NextElapseUSecRealtime thesis-deadman.timer)"
      thesis-deadman --dry-run | sed "s/^/   /"; echo "   live dry run: ok"'
  else
    put infra/tests/fixtures/servers.json "$ip:/tmp/deadman-fixture.json"
    on "$ip" 'echo "   no systemd: timer not enabled"
      thesis-deadman --dry-run --servers /tmp/deadman-fixture.json --now 1800000001 | wc -l \
        | sed "s/^/   fixture dry run: /; s/$/ delete call(s)/"; rm -f /tmp/deadman-fixture.json'
  fi
done
