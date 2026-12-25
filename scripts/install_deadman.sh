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
# a VM whose first boot failed needs the switch most. A VM that is not ready
# in time does not keep the switch from the rest: any one VM with the switch
# deletes the nodes at `expires`, and one on the loadgen or obs also deletes
# those two 24 h later (a node is gone by then).
# On AWS the first boot installs the switch (infra/aws/main.tf) and no VM holds
# a token: there this script only waits for the timer and runs the dry run.
# Usage: [HCLOUD_TOKEN=...] scripts/install_deadman.sh <inventory.env>
#   HCLOUD_TOKEN is required when the inventory says ENVIRONMENT=hetzner.
set -euo pipefail
. "$(dirname "$0")/inv.sh" "$1"
if [ "$ENVIRONMENT" = hetzner ] && [ -z "${HCLOUD_TOKEN:-}" ]; then
  echo "HCLOUD_TOKEN is not set: the dead-man switch needs it on Hetzner" >&2; exit 1
fi

deadline=$((SECONDS + ${DEADMAN_WAIT:-600}))  # seconds, shared by all VMs
ready() {  # one try at least; on failure $why is the last error
  # Two commands: in bash `command -v jq curl` succeeds when one of them exists.
  while ! why=$(on "$1" 'command -v jq >/dev/null && command -v curl >/dev/null || { echo "no jq or no curl yet" >&2; exit 1; }' 2>&1); do
    [ "$SECONDS" -lt "$deadline" ] || return 1
    sleep 5
  done
}

# AWS: the timer of the first boot is active and the VM reads its own deadline.
aws_switch() {
  while ! why=$(on "$1" 'systemctl is-active -q thesis-deadman.timer || { echo "no active timer yet" >&2; exit 1; }
      thesis-deadman --dry-run' 2>&1); do
    [ "$SECONDS" -lt "$deadline" ] || return 1
    sleep 5
  done
  printf '   timer active\n   %s\n   live dry run: ok\n' "$why"
}

missing=
for var in $(compgen -A variable | grep '^PUBLIC_' | sort); do
  ip=${!var}
  echo "== ${var#PUBLIC_} ($ip)"
  if [ "$ENVIRONMENT" = aws ]; then
    aws_switch "$ip" || { echo "   not ready: $(tail -n 1 <<<"$why")" >&2; missing+=" ${var#PUBLIC_}"; }
    continue
  fi
  ready "$ip" || { echo "   not ready: $(tail -n 1 <<<"$why")" >&2; missing+=" ${var#PUBLIC_}"; continue; }
  put scripts/deadman.sh "$ip:/usr/local/sbin/thesis-deadman"
  put infra/deadman/thesis-deadman.service "$ip:/etc/systemd/system/"
  put infra/deadman/thesis-deadman.timer "$ip:/etc/systemd/system/"
  on "$ip" 'chmod 755 /usr/local/sbin/thesis-deadman'
  [ -n "${HCLOUD_TOKEN:-}" ] && put_token "$ip"
  systemd=0; on "$ip" '[ -d /run/systemd/system ]' || systemd=$?
  if [ "$systemd" = 255 ]; then  # ssh's own code: a dropped call, not "no systemd"
    echo "   the SSH call failed: no timer" >&2; missing+=" ${var#PUBLIC_}"; continue
  fi
  if [ "$systemd" = 0 ]; then
    # One command per line: under set -e a failure inside `a && b` does not stop.
    on "$ip" 'set -eo pipefail
      systemctl daemon-reload
      systemctl enable --now thesis-deadman.timer >/dev/null
      systemctl is-active -q thesis-deadman.timer
      echo "   timer active"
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
