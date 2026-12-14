#!/usr/bin/env bash
# test_render_obs_config.sh — render_obs_config.sh on synthetic inventories
# (3 and 7 nodes). Every node-port job must list exactly PRIVATE_NODE1..N,
# and every job must set `instance` to the target's IP without the port: the
# analysis matches CPU samples to nodes by that IP. No Docker; needs promtool.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
fails=0

for n in 3 7; do
  { for i in $(seq 1 "$n"); do echo "PRIVATE_NODE$i=10.0.0.$((10 + i))"; done
    echo PRIVATE_LOADGEN=10.0.0.20; echo PRIVATE_OBS=10.0.0.21; echo "CONSENSUS_NODE_COUNT=$n"; } > "$T/inv$n.env"
  if ! "$HERE/render_obs_config.sh" "$T/inv$n.env" "$T/prom$n.yml" > "$T/out" 2>&1; then
    echo "FAIL  n=$n: render refused"; sed 's/^/      /' "$T/out"; fails=$((fails + 1)); continue
  fi
  if python3 - "$T/prom$n.yml" "$n" <<'PY'
import re, sys, yaml
cfg, n = yaml.safe_load(open(sys.argv[1])), int(sys.argv[2])
nodes = [f"10.0.0.{10 + i}" for i in range(1, n + 1)]
bad = []
for job in cfg["scrape_configs"]:
    name = job["job_name"]
    for sc in job.get("static_configs", []):
        hosts = [t.rsplit(":", 1)[0] for t in sc["targets"]]
        if any(h.startswith("10.0.0.1") for h in hosts) and hosts != nodes:
            bad.append(f"{name}: node targets {hosts}, want {nodes}")
    if not any(r.get("source_labels") == ["__address__"] and r.get("target_label") == "instance"
               and re.fullmatch(r["regex"], "10.0.0.11:9100")
               and re.sub("^" + r["regex"] + "$", r.get("replacement", "$1").replace("$1", r"\1"),
                          "10.0.0.11:9100") == "10.0.0.11"
               for r in job.get("relabel_configs", [])):
        bad.append(f"{name}: no relabel rule that sets instance to the IP")
bad and print("\n".join(bad)); sys.exit(1 if bad else 0)
PY
  then echo "ok    n=$n: node targets 1..$n, instance = IP in every job"
  else echo "FAIL  n=$n (above)"; fails=$((fails + 1)); fi
done

[ "$fails" -eq 0 ] && echo "all render_obs_config cases pass" || exit 1
