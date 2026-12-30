#!/usr/bin/env bash
# Checks a collected archive again, with code that shares nothing with analysis/analyse.py:
#
#     scripts/audit/check_archive.sh ARCHIVE [PLAN]     (PLAN: the campaign of December 2026)
#
# It contacts no server and changes nothing in the archive. Exit code 0: every check passed.
# Exit code 1: at least one FAIL line. Needs Docker, curl and Python 3.11 or newer. What each
# check looks for, and what it cannot show: README.md in this folder.
set -u
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
archive=$(cd "${1:?usage: check_archive.sh ARCHIVE [PLAN]}" && pwd) || exit 1
plan=${2:-$repo/campaign/campaign-2026-12/campaign.tsv}
[ -s "$plan" ] || { echo "FAIL  no plan at $plan"; exit 1; }
work=$(mktemp -d)
container=audit-prometheus-$$
trap 'docker rm -f "$container" >/dev/null 2>&1; rm -rf "$work"' EXIT
bad=0

step() {  # step <name> <command...>: prints the last line of the command, or its end when it fails
  local name=$1 code; shift
  "$@" >"$work/out" 2>&1; code=$?
  case $code in
    0) echo "ok    $name: $(tail -n 1 "$work/out")" ;;
    3) echo "none  $name: this archive has no such run" ;;
    *) echo "FAIL  $name"; tail -n 12 "$work/out" | cut -c1-300 | sed 's/^/        /'; bad=1; return 1 ;;
  esac
}
py() { python3 "$here/$1.py" "${@:2}"; }
checksums() { ( cd "$archive/$1" && sha256sum -c --quiet SHA256SUMS && echo "$(wc -l < SHA256SUMS) files match" ); }
analysis() {
  python3 "$repo/analysis/analyse.py" "$archive/results" --out "$work/analysis" >"$work/log" 2>&1 || { tail "$work/log"; return 1; }
  grep '^analysed' "$work/log"
}
start_prometheus() {  # on a copy: Prometheus writes into its folder
  cp -a "$archive/prometheus-snapshot" "$work/snapshot" || return 1
  docker run -d --name "$container" --user "$(id -u):$(id -g)" -p 127.0.0.1::9090 -v "$work/snapshot:/prometheus" \
    -v "$repo/observability/offline/prometheus-offline.yml:/etc/prometheus/prometheus.yml:ro" prom/prometheus:v2.53.0 \
    --config.file=/etc/prometheus/prometheus.yml --storage.tsdb.path=/prometheus --storage.tsdb.retention.time=10y || return 1
  url=http://localhost:$(docker port "$container" 9090/tcp | head -n 1 | sed 's/.*://')
  for _ in $(seq 30); do curl -sf "$url/-/ready" && return 0; sleep 1; done
  docker logs "$container"; return 1
}

step "1 checksums of results/" checksums results
if [ -d "$archive/failed-attempts" ]; then step "1 checksums of failed-attempts/" checksums failed-attempts
else echo "none  1 checksums of failed-attempts/: this archive has no such folder"; fi
step "2 every planned run is there" py files_gaps "$archive" --plan "$plan"
step "2 every run has its files, no gap in its metrics" py files_gaps "$archive"
step "3 analyse.py runs on the archive" analysis
step "3 values computed again" py recompute "$archive" "$work/analysis"
step "4 validity checks computed again" py gates "$archive"
if step "5 the snapshot opens in Prometheus" start_prometheus; then
  read -r start end few < <(py files_gaps "$archive" --range)
  step "5 the snapshot covers all runs" py snap_check "$url" "$start" "$end"
  # shellcheck disable=SC2086  # a list of run names
  step "6 export queries = CSV files" py prom_vs_csv "$url" "$repo/observability/export_queries.txt" "$archive" $few
  step "7 commit counters = harness" py counters_vs_harness "$url" "$archive"
  step "8 CPU of the busiest node = Grafana formula" py cpu_vs_grafana "$url" "$archive" "$work/analysis"
else
  echo "FAIL  5 to 8 are not done: they need Prometheus"
fi
step "9 failover times = logs of the validators" py failover_vs_logs "$archive"
if [ "$bad" = 0 ]; then echo "PASS  $archive"; else echo "FAILED  $archive"; fi
exit "$bad"
