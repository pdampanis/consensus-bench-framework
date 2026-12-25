#!/usr/bin/env bash
# preflight.sh — the free checks on the LIVE cluster, after install_deadman
# (first), bootstrap_loadgen, ship_images and deploy_obs, before the first run
# (deployment-design §4.1 row 5; the pack's PASS/FAIL/SKIP style). Every
# check here costs nothing to fix now and money to discover mid-campaign.
#   nodes    tools, chrony, the pinned images, node_exporter; on AWS the data
#            dirs on the local NVMe disk
#   loadgen  Java 21, the jar, the oracle image, SSH to every node's private
#            IP with the inventory key, node_facts.tsv
#   all VMs  the dead-man timer and a dry run (Hetzner: also its token)
#   obs      every `node` target up, instance = the private IP
#   plan     campaign-run --plan <plan> --dry-run on the loadgen (if given)
# The report also goes to <inventory>.preflight.txt; collect.sh archives it.
# What it cannot check: the G2 golden read-through (the author's).
# Usage: scripts/preflight.sh <inventory.env> [plan.tsv]
set -uo pipefail
. "$(dirname "$0")/inv.sh" "$1"
PLAN=${2:-}
cloud() { [ "$ENVIRONMENT" != compose ]; }
exec > >(tee "${INV%.env}.preflight.txt") 2>&1
pass=0 fail=0 skip=0
ok() { echo "PASS  $*"; pass=$((pass + 1)); }
bad() { echo "FAIL  $*"; fail=$((fail + 1)); }
none() { echo "SKIP  $*"; skip=$((skip + 1)); }
check() { local name=$1; shift; if "$@" >/dev/null 2>&1; then ok "$name"; else bad "$name"; fi; }
images="$(grep -o 'docker pull [^ ]*' infra/cloud-init.yaml | cut -d' ' -f3 | tr '\n' ' ')paxi:6823d0b"
echo "preflight $(date -u +%FT%TZ) $INV ($ENVIRONMENT, $CONSENSUS_NODE_COUNT nodes)"

for i in $(seq 1 "$CONSENSUS_NODE_COUNT"); do
  v=PUBLIC_NODE$i ip=${!v}
  check "node$i: docker tc iptables stress-ng sudo curl python3 ping" \
    on "$ip" 'for t in docker tc iptables stress-ng sudo curl python3 ping; do command -v $t; done'
  if [ "$ENVIRONMENT" = aws ]; then check "node$i: chrony in sync with the Amazon time source" \
    on "$ip" 'chronyc tracking | grep -q "Leap status *: Normal" && chronyc -n sources | grep -q "^^\* 169\.254\.169\.123 "'
  elif cloud; then check "node$i: chrony in sync" on "$ip" 'chronyc tracking | grep -q "Leap status *: Normal"'
  else none "node$i: chrony (not run on $ENVIRONMENT)"; fi
  check "node$i: images etcd, cometbft (by digest), paxi:6823d0b" on "$ip" "docker image inspect $images"
  [ "$ENVIRONMENT" != aws ] || check "node$i: docker, containerd, /root and /var/tmp on the local NVMe disk" \
    on "$ip" 'for d in /var/lib/docker /var/lib/containerd /root /var/tmp; do findmnt -n -o SOURCE "$d" | grep -Eq "^/dev/nvme[0-9]+n1\[" || exit 1; done'
  check "node$i: node_exporter :9100" on "$ip" 'curl -sf localhost:9100/metrics'
done

key=/root/$(sed -n 's|^SSH_KEY=~/||p' "$INV")
LG=$PUBLIC_LOADGEN
check "loadgen: Java 21" on "$LG" 'java -version 2>&1 | grep -q "version \"21"'
check "loadgen: jar, inventory, export queries" \
  on "$LG" 'test -s /root/consensus-bench.jar -a -s /root/deploy/inventory.env -a -s /root/observability/export_queries.txt'
check "loadgen: oracles image" on "$LG" 'docker image inspect oracles'
for i in $(seq 1 "$CONSENSUS_NODE_COUNT"); do
  v=PRIVATE_NODE$i
  check "loadgen -> node$i (${!v}) over SSH" \
    on "$LG" "ssh -i $key -o BatchMode=yes -o ConnectTimeout=10 -o StrictHostKeyChecking=accept-new root@${!v} true"
done
if on "$LG" 'test -s /root/deploy/node_facts.tsv' 2>/dev/null; then ok "loadgen: node_facts.tsv"
elif cloud; then bad "loadgen: node_facts.tsv missing (gate 12 FAILs every run)"
else none "loadgen: node_facts.tsv (gate 12 is NA on $ENVIRONMENT)"; fi

for var in $(compgen -A variable | grep '^PUBLIC_' | sort); do
  if [ "$ENVIRONMENT" = aws ]; then
    check "${var#PUBLIC_}: dead-man timer active" on "${!var}" 'systemctl is-active -q thesis-deadman.timer'
    check "${var#PUBLIC_}: dead-man dry run (reads its own tags)" on "${!var}" 'thesis-deadman --dry-run'
  elif cloud; then
    check "${var#PUBLIC_}: dead-man timer active, token 0600" \
      on "${!var}" 'systemctl is-active -q thesis-deadman.timer && [ "$(stat -c %a /etc/thesis/hcloud.token)" = 600 ]'
    # A GET with the VM's token: a mistyped or revoked token fails here, not
    # at every timer tick after the deadline.
    check "${var#PUBLIC_}: dead-man dry run against the API" on "${!var}" 'thesis-deadman --dry-run'
  else
    check "${var#PUBLIC_}: dead-man script installed (no timer on $ENVIRONMENT)" on "${!var}" 'test -x /usr/local/sbin/thesis-deadman'
  fi
done

want=$(for v in $(compgen -A variable | grep '^PRIVATE_' | sort); do echo "up ${!v}"; done | sort)
got=$(on "$PUBLIC_OBS" 'curl -sf localhost:9090/api/v1/targets?state=active' 2>/dev/null \
  | jq -r '.data.activeTargets[] | select(.labels.job == "node") | "\(.health) \(.labels.instance)"' | sort)
if [ "$got" = "$want" ]; then ok "obs: node job, $(wc -l <<<"$want") targets up, instance = private IP"
else bad "obs: node job targets differ from the inventory:"; diff <(echo "$want") <(echo "$got") | sed 's/^/      /'; fi

if [ -n "$PLAN" ]; then
  put "$PLAN" "$LG:/root/preflight-plan.tsv"
  check "loadgen: campaign-run --plan $(basename "$PLAN") --dry-run" on "$LG" \
    'cd /root && java -jar consensus-bench.jar campaign-run --plan preflight-plan.tsv --inventory deploy/inventory.env --dry-run'
else
  none "plan dry run (no plan.tsv given)"
fi

echo "preflight: $pass passed, $fail failed, $skip skipped"
echo "Not checked here: the G2 golden read-through (the author's)."
[ "$fail" -eq 0 ]
