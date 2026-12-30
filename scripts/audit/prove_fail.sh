#!/usr/bin/env bash
# Shows that check_archive.sh finds damage:
#
#     scripts/audit/prove_fail.sh ARCHIVE
#
# It copies a few runs of the archive (the first, the last and one per system) and damages the
# copy in eight ways, one at a time. check_archive.sh must accept the undamaged copy and
# refuse each damaged one, with the check that looks for this kind of damage.
set -u
here=$(cd "$(dirname "$0")" && pwd)
archive=$(cd "${1:?usage: prove_fail.sh ARCHIVE}" && pwd) || exit 1
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
good=$work/good copy=$work/copy wrong=0

new_checksums() { ( cd "$1/results" && find . -type f ! -name SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 sha256sum > "$work/sums" && mv "$work/sums" SHA256SUMS ); }

mkdir -p "$good/results"
cp -a "$archive/prometheus-snapshot" "$good/"
head -n 1 "$archive/results/plan.tsv" > "$work/plan.tsv"
read -r _ _ few < <(python3 "$here/files_gaps.py" "$archive" --range)
for run in $few; do
  folder=$(cd "$archive/results" && find . -type d -name "$run")
  mkdir -p "$good/results/$(dirname "$folder")"
  cp -a "$archive/results/$folder" "$good/results/$folder"
  grep "^$run"$'\t' "$archive/results/plan.tsv" >> "$work/plan.tsv"
done
chmod -R u+w "$good"
new_checksums "$good"

# The damages. Each one runs in the folder of the etcd run and must change something.
undamaged()     { :; }
one_byte()      { local log; log=$(find logs -type f | sort | head -n 1); printf X | dd of="$log" bs=1 seek=10 conv=notrunc status=none; }
no_histogram()  { rm latency.hlog; }
one_second()    { awk -F, -v OFS=, '$1 == 100 {$2 = $2 + 1} 1' throughput.csv > "$work/t" && mv "$work/t" throughput.csv; }
manifest_p99()  { python3 -c 'import json; m = json.load(open("manifest.json")); m["p99_all"] = int(m["p99_all"] * 1.01); json.dump(m, open("manifest.json", "w"))'; }
one_check()     { sed -i '/"rate_adherence"/s/"PASS"/"FAIL"/' validity.json; }
metric_gap()    { awk -F, 'NR == 2 {t = $1} NR == 1 || $1 <= t + 100 || $1 >= t + 130' metrics/node_cpu.csv > "$work/t" && mv "$work/t" metrics/node_cpu.csv; }
metric_value()  { awk -F, -v OFS=, 'NR == 20 {$4 = $4 * 1.001} 1' metrics/node_mem_used.csv > "$work/t" && mv "$work/t" metrics/node_mem_used.csv; }
newest_block()  { rm -r "$(grep -H '"maxTime"' "$copy"/prometheus-snapshot/*/meta.json | sed 's/\(.*\)\/meta.json:[^0-9]*\([0-9]*\).*/\2 \1/' | sort -n | tail -n 1 | cut -d' ' -f2-)"; }

try() {  # try <name> <the check that must fail, 0 for none> <new checksums: yes or no> <damage>
  rm -rf "$copy"; cp -a "$good" "$copy"
  local code found
  ( cd "$(find "$copy/results" -type d -name 'etcd-n*' | head -n 1)" && "$4" )
  if [ "$4" != undamaged ] && diff -rq "$good" "$copy" >/dev/null; then echo "WRONG  $1: the damage changed nothing"; wrong=1; return; fi
  [ "$3" = no ] || new_checksums "$copy"
  "$here/check_archive.sh" "$copy" "$work/plan.tsv" > "$work/out" 2>&1; code=$?
  found=$(sed -n 's/^FAIL  \([0-9]\).*/\1/p' "$work/out" | sort -u | tr '\n' ' ')
  if [ "$2" = 0 ] && [ "$code" = 0 ]; then echo "accepted  $1"
  elif [ "$2" != 0 ] && [ "$code" = 1 ] && [[ $found == *"$2"* ]]; then echo "refused   $1: check ${found% }"
  else echo "WRONG     $1: exit code $code, failed checks: ${found:-none}"; sed 's/^/        /' "$work/out"; wrong=1; fi
}
try "the undamaged copy" 0 no undamaged
try "one byte of a log changed" 1 no one_byte
try "latency.hlog deleted" 2 yes no_histogram
try "one second of throughput.csv changed" 3 yes one_second
try "p99 in the manifest 1 % higher" 3 yes manifest_p99
try "a validity check turned from PASS to FAIL" 4 yes one_check
try "30 s cut out of metrics/node_cpu.csv" 2 yes metric_gap
try "one value of metrics/node_mem_used.csv changed" 6 yes metric_value
try "the newest block of the snapshot deleted" 5 yes newest_block
if [ "$wrong" = 0 ]; then echo "PROVED: accepts the good copy, refuses the eight damaged ones"; else echo "NOT PROVED"; fi
exit "$wrong"
