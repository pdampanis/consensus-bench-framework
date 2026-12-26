#!/usr/bin/env bash
# bootstrap_loadgen.sh — makes the loadgen ready to run the harness (B-1/2/3):
#   - first-boot provisioning finished, Java 21 present;
#   - the inventory's SSH key at the same ~/ path (Inventory.java expands ~
#     against the loadgen's home, so the runner can reach every node);
#   - the harness jar as /root/consensus-bench.jar, sha256 equal on both ends;
#   - the inventory as /root/deploy/inventory.env (Main's default path);
#   - observability/export_queries.txt (RemoteRunner reads it from the cwd);
#   - the Hetzner token as /etc/thesis/hcloud.token, 0600, sent over SSH
#     stdin (Hetzner only; on AWS no VM holds a token). It never goes into
#     user_data (the metadata service serves that).
#   - node_facts.tsv beside the inventory: scripts/node_facts.sh (plan 1.9)
#     runs on the loadgen once per apply; without it gate 12 FAILs every
#     cloud run.
# Usage: [HCLOUD_TOKEN=...] scripts/bootstrap_loadgen.sh <inventory.env> [jar]
#   HCLOUD_TOKEN is required when the inventory says ENVIRONMENT=hetzner.
set -euo pipefail
JAR=$(realpath "${2:-$(dirname "$0")/../harness/target/consensus-bench-0.1.0-SNAPSHOT.jar}")
. "$(dirname "$0")/inv.sh" "$1"
LG=$PUBLIC_LOADGEN

key_path=$(sed -n 's/^SSH_KEY=//p' "$INV")
case "$key_path" in
  "~/"*) remote_key=/root/${key_path#"~/"} ;;
  *) echo "SSH_KEY must start with ~/ so it resolves on the loadgen: $key_path" >&2; exit 1 ;;
esac
[ -f "$JAR" ] || { echo "no jar at $JAR — build it: mvn21 -f harness clean verify" >&2; exit 1; }
if [ "$ENVIRONMENT" = hetzner ] && [ -z "${HCLOUD_TOKEN:-}" ]; then
  echo "HCLOUD_TOKEN is not set: the dead-man switch needs it on Hetzner" >&2; exit 1
fi

echo "== loadgen $LG: first boot"
wait_ready "$LG"
on "$LG" 'java -version 2>&1 | grep -q "version \"21" \
  || { apt-get update -q && apt-get install -y -q openjdk-21-jre-headless; }; java -version 2>&1 | head -1'

echo "== local ports: a Paxos leader kill leaves up to 27,000 writes open, one port each"
# From 10000: below it, the harness (:9400) and node_exporter (:9100) listen.
# fin_timeout: a stuck server does not close its side, and tcp_tw_reuse does not take such a port. With the
# default of 60 s all ports were blocked, and the search for a free one took 98 % of the CPU.
on "$LG" "printf 'net.ipv4.ip_local_port_range = 10000 65535\nnet.ipv4.tcp_tw_reuse = 1\nnet.ipv4.tcp_fin_timeout = 1\n' \
  > /etc/sysctl.d/99-loadgen-ports.conf && sysctl -p /etc/sysctl.d/99-loadgen-ports.conf"

echo "== key, jar, inventory, export queries"
on "$LG" "install -d -m 700 $(dirname "$remote_key") && mkdir -p /root/deploy /root/observability"
put "$SSH_KEY" "$LG:$remote_key"
on "$LG" "chmod 600 $remote_key"
put "$JAR" "$LG:/root/consensus-bench.jar"
local_sum=$(sha256sum "$JAR" | cut -d' ' -f1)
remote_sum=$(on "$LG" "sha256sum /root/consensus-bench.jar | cut -d' ' -f1")
[ "$local_sum" = "$remote_sum" ] || { echo "jar sha256 differs: $local_sum vs $remote_sum" >&2; exit 1; }
echo "jar sha256 $local_sum (both ends)"
put "$INV" "$LG:/root/deploy/inventory.env"
put observability/export_queries.txt "$LG:/root/observability/export_queries.txt"

if [ -n "${HCLOUD_TOKEN:-}" ] && [ "$ENVIRONMENT" != aws ]; then
  put_token "$LG"
  echo "token: $(on "$LG" 'stat -c "%a %U %n" /etc/thesis/hcloud.token')"
else
  echo "token: none (ENVIRONMENT=$ENVIRONMENT)"
fi
echo "== node facts (hardware provenance, gate 12)"
# fsync and RTT measured while a node's cloud-init still installs and pulls
# would be the wrong numbers: every node finishes first boot first.
for ip in $(node_ips); do wait_ready "$ip"; done
on "$LG" 'mkdir -p /root/scripts'
put scripts/node_facts.sh "$LG:/root/scripts/node_facts.sh"
on "$LG" "cd /root && scripts/node_facts.sh --inventory deploy/inventory.env --server-type $CONSENSUS_NODE_TYPE"
echo "loadgen $LG ready"
