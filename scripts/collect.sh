#!/usr/bin/env bash
# collect.sh — everything the campaign produced so far, into ONE new dated
# directory on the laptop (it replaces collect_block.sh). Nothing on a VM
# may be the only copy of anything when billing stops.
#
# Produces <dest_root>/<UTC timestamp>/
#   results/               the campaign's --out tree, frozen on the loadgen
#                          first: run dirs, plan.tsv, journal.jsonl,
#                          heartbeat.json, grades.csv, campaign-log.jsonl,
#                          rates.json (a campaign plan's r_max, put into
#                          <out> by the launch; analyse.py --rates), and
#                          SHA256SUMS (built ON the loadgen)
#   failed-attempts/       only when the loadgen has one for this tree: run
#                          dirs of failed attempts that a retry or resume
#                          moved aside (<out>/../failed-attempts/<out
#                          name>/<run_id>-<n>; another tree's stay out), kept
#                          as evidence outside the tree analyse.py reads, with
#                          their own SHA256SUMS. verify.sh does not need it.
#   prometheus-snapshot/   a TSDB snapshot from obs
#   provenance/            inventory.env, node_facts.tsv, the preflight
#                          report if any, provenance.txt (git, jar, versions,
#                          image IDs)
# It fails when SHA256SUMS does not check on the laptop or a manifest count
# differs. Then run scripts/verify.sh on the archive before any destroy.
#
# Usage: scripts/collect.sh <inventory.env> <dest_root>
#   REMOTE_RESULTS: the campaign's --out on the loadgen (default results,
#   relative to /root).
set -euo pipefail
. "$(dirname "$0")/inv.sh" "$1"
: "${PUBLIC_OBS:?$INV has no PUBLIC_OBS}"
DEST=$(realpath -m "${2:?usage: collect.sh <inventory.env> <dest_root>}")/$(date -u +%Y-%m-%dT%H%M%SZ)
RESULTS=${REMOTE_RESULTS:-results}
LG=$PUBLIC_LOADGEN O=$PUBLIC_OBS SNAP=collect-snapshot
FA=$(dirname "$RESULTS")/failed-attempts/$(basename "$RESULTS") FSNAP=collect-failed-attempts
SUMS='find . -type f ! -name SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum > SHA256SUMS'
RSYNC=(rsync -a -e "ssh ${SSH_OPTS[*]}")
mkdir -p "$DEST/provenance"

echo "== 1/4 freeze $RESULTS on the loadgen, SHA256SUMS there"
# A copy, so a running campaign cannot change a file between sum and pull.
on "$LG" "set -e; [ -d $RESULTS ]; rm -rf $SNAP; cp -a $RESULTS $SNAP; cd $SNAP
  $SUMS
  echo \"   \$(wc -l < SHA256SUMS) files, \$(find . -name manifest.json | wc -l) manifests\""
"${RSYNC[@]}" "root@$LG:$SNAP/" "$DEST/results/"
remote_n=$(on "$LG" "find $SNAP -name manifest.json | wc -l")
on "$LG" "rm -rf $SNAP"
# After results/: a run dir moved aside between the two copies is in one.
# An ssh failure stops the script here; it never reads as "none".
has_fa=$(on "$LG" "if [ -d $FA ]; then echo yes; else echo no; fi")
if [ "$has_fa" = yes ]; then
  on "$LG" "set -e; rm -rf $FSNAP; cp -a $FA $FSNAP; cd $FSNAP; $SUMS
    echo \"   and $FA: \$(ls | grep -vx SHA256SUMS | wc -l) failed attempts\""
  "${RSYNC[@]}" "root@$LG:$FSNAP/" "$DEST/failed-attempts/"
  on "$LG" "rm -rf $FSNAP"
fi

echo "== 2/4 Prometheus snapshot on obs"
name=$(on "$O" 'curl -sf -XPOST localhost:9090/api/v1/admin/tsdb/snapshot' | jq -r .data.name)
[ -n "$name" ] && [ "$name" != null ] || { echo "the snapshot API returned nothing (admin API off?)" >&2; exit 1; }
# The TSDB is under the image's /prometheus volume: /prometheus/data when the
# compose command drops the image's --storage.tsdb.path (it does), else
# /prometheus. Find the snapshot instead of assuming either.
on "$O" "set -e; rm -rf /root/prom-snapshot; P=\$(docker ps -q --filter name=prometheus | head -1); [ -n \"\$P\" ]
  d=\$(docker exec \$P find /prometheus -maxdepth 3 -type d -name $name); [ -n \"\$d\" ]
  docker cp \"\$P:\$d\" /root/prom-snapshot"
"${RSYNC[@]}" "root@$O:/root/prom-snapshot/" "$DEST/prometheus-snapshot/"
on "$O" "rm -rf /root/prom-snapshot"

echo "== 3/4 provenance"
cp "$INV" "$DEST/provenance/inventory.env"
"${RSYNC[@]}" "root@$LG:/root/deploy/node_facts.tsv" "$DEST/provenance/" \
  || echo "   no node_facts.tsv on the loadgen (gate 12 FAILs cloud runs without it)" >&2
[ -f "${INV%.env}.preflight.txt" ] && cp "${INV%.env}.preflight.txt" "$DEST/provenance/preflight.txt"
{
  echo "collected_at $(date -u +%FT%TZ)  environment $ENVIRONMENT"
  echo "git $(git rev-parse HEAD)$(git diff --quiet HEAD || echo ' (dirty)')"
  echo "jar $(on "$LG" 'sha256sum /root/consensus-bench.jar')"
  echo "java $(on "$LG" 'java -version 2>&1 | head -1')"
  for var in $(compgen -A variable | grep '^PUBLIC_' | sort); do
    # After `expires` the dead-man switch has deleted the nodes, and the
    # loadgen and obs live one more day for this collection: a VM that is
    # gone is a line here, never a stop.
    facts=$(on "${!var}" "echo \"kernel \$(uname -r) docker \$(docker version -f '{{.Server.Version}}')\"
      docker images --digests --format '  {{.Repository}}:{{.Tag}} {{.Digest}} {{.ID}}'") \
      || if [ $? = 255 ]; then  # ssh's own code
           facts="no answer (deleted by the dead-man switch, or down)"; echo "   ${var#PUBLIC_}: $facts" >&2
         else facts+=" (docker did not answer)"; echo "   ${var#PUBLIC_}: docker did not answer" >&2; fi
    echo "${var#PUBLIC_} $facts"
  done
} > "$DEST/provenance/provenance.txt"
# What only the live VM knows: the provider's network limits (cumulative
# counters, AWS: every "exceeded" must stay 0), the clock against its time
# source, the write cache of the measured disk, and what AWS says about the VM
# (type, image, zone, rack group; no account number), its CPU, memory and
# network settings, and how often its CPUs slept (cumulative, D64).
for var in $(compgen -A variable | grep '^PUBLIC_' | sort); do
  echo "== ${var#PUBLIC_} $(date -u +%FT%TZ)"
  on "${!var}" 'ethtool -S "$(ip route show default | cut -d" " -f5 | head -n 1)" | grep exceeded
    chronyc tracking; chronyc -n sources; grep -H . /sys/block/nvme*/queue/write_cache
    md=http://169.254.169.254/latest; t=$(curl -s -m 2 -X PUT -H "X-aws-ec2-metadata-token-ttl-seconds: 60" $md/api/token)
    for k in instance-type ami-id placement/availability-zone placement/group-name; do
      echo "$k $(curl -s -f -m 2 -H "X-aws-ec2-metadata-token: $t" $md/meta-data/$k || echo "not known")"; done
    lscpu | grep -E "^(CPU\(s\)|Model name|Thread|Core)"; grep MemTotal /proc/meminfo
    sysctl net.ipv4.ip_local_port_range net.ipv4.tcp_tw_reuse net.ipv4.tcp_fin_timeout
    grep -H . /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state*/{name,latency,usage,time}' 2>/dev/null || true
done > "$DEST/provenance/host_state.txt"

echo "== 4/4 check on the laptop"
(cd "$DEST/results" && sha256sum -c --quiet SHA256SUMS) || { echo "SHA256SUMS does not check: rerun collect.sh" >&2; exit 1; }
# An attempt killed before it wrote a file (4.1: JVM killed in the export
# wait) leaves only directories, so SHA256SUMS is empty; then there must be
# no file to check, rather than sha256sum -c refusing the empty list.
[ ! -d "$DEST/failed-attempts" ] || (cd "$DEST/failed-attempts" && if [ -s SHA256SUMS ]; then
    sha256sum -c --quiet SHA256SUMS; else [ -z "$(find . -type f ! -name SHA256SUMS -print -quit)" ]; fi) \
  || { echo "failed-attempts/SHA256SUMS does not check: rerun collect.sh" >&2; exit 1; }
local_n=$(find "$DEST/results" -name manifest.json | wc -l)
[ "$remote_n" = "$local_n" ] || { echo "manifests: loadgen $remote_n, laptop $local_n: rerun collect.sh" >&2; exit 1; }
echo "   $(wc -l < "$DEST/results/SHA256SUMS") files check, $local_n manifests on both ends"
echo "collected -> $DEST"
echo "next: scripts/verify.sh '$DEST'   (prints SAFE TO DESTROY or why not)"
