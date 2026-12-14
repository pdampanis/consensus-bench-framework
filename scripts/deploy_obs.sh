#!/usr/bin/env bash
# deploy_obs.sh — puts Prometheus and Grafana on the obs VM (N-16):
# renders prometheus.yml for the nodes that exist, copies observability/'s
# compose stack there, starts it, waits for Prometheus, then asserts that
# EVERY target of the `node` job (each consensus node, the loadgen, obs) is
# up. The SUT targets are checked per run by the runner, not here.
# Usage: scripts/deploy_obs.sh <inventory.env>
set -euo pipefail
. "$(dirname "$0")/inv.sh" "$1"
: "${PUBLIC_OBS:?$INV has no PUBLIC_OBS}"
O=$PUBLIC_OBS
CFG=${INV%.env}.prometheus.yml

scripts/render_obs_config.sh "$INV" "$CFG"
echo "== obs $O: first boot, then the stack"
wait_ready "$O"
# A Docker that restarts the stack before these files exist (a fake-cloud VM
# recreated on its old Docker volume) creates each missing bind source as a
# directory; scp would then copy INTO it. Start from clean paths.
on "$O" 'mkdir -p /root/obs && rm -rf /root/obs/prometheus.yml /root/obs/grafana'
put observability/docker-compose.yml "$O:/root/obs/docker-compose.yml"
put observability/grafana "$O:/root/obs/"
put "$CFG" "$O:/root/obs/prometheus.yml"
# --force-recreate: a re-run must mount the new files (the TSDB is a volume).
on "$O" 'cd /root/obs && docker compose up -d --quiet-pull --force-recreate'
on "$O" 'for i in $(seq 1 60); do curl -sf localhost:9090/-/ready >/dev/null && exit 0; sleep 2; done; exit 1' \
  || { echo "Prometheus on $O never became ready" >&2; exit 1; }

# Exactly the inventory's VMs, each up, each with instance = its private IP.
want=$(for v in $(compgen -A variable | grep '^PRIVATE_' | sort); do echo "up ${!v}"; done | sort)
for i in $(seq 1 30); do
  got=$(on "$O" 'curl -sf localhost:9090/api/v1/targets?state=active' \
    | jq -r '.data.activeTargets[] | select(.labels.job == "node") | "\(.health) \(.labels.instance)"' | sort)
  [ "$got" = "$want" ] && break
  sleep 2
done
[ "$got" = "$want" ] || { echo "node job differs from the inventory (- want, + got):" >&2; diff <(echo "$want") <(echo "$got") >&2; exit 1; }
echo "node job: all $(wc -l <<<"$want") targets up, instance = the private IP"
