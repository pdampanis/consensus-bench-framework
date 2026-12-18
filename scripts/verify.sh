#!/usr/bin/env bash
# verify.sh — the pre-destroy gate, run on the laptop against a collected
# archive (scripts/collect.sh). It prints SAFE TO DESTROY only if EVERY check
# passes:
#   1. results/SHA256SUMS (built on the loadgen) checks: sha256sum -c;
#   2. every row of results/plan.tsv (campaign-run copies the plan to
#      <out>/plan.tsv; column run_id) has a run directory with
#      manifest.json, latency.hlog, validity.json, metrics/ and logs/, or is
#      listed in accepted-missing.txt as "<run_id> <reason>", or is a step
#      the runner skipped by design (a step ladder stopped early: a line
#      "<run_id> TAB <stopped_after> TAB <reason>" in results/skipped.tsv,
#      for a row whose exp is STEP, stopped_after = 2 distinct run_ids);
#      the FAIL for a row also prints its last line in results/journal.jsonl
#      (what the runner did with it: failed, skipped and why), information only;
#   3. a plan with a row of exp E1-E5 (the campaign, and the pilot
#      baselines) has results/rates.json, the r_max it was made from (the
#      launch puts it into <out>; analyse.py --rates reads it), with an
#      r_max > 0 for each (system, size) of those rows and, for their
#      baseline rows, the plan's window (gen_plan.py copies it); a canary or
#      step plan needs none;
#   4. the Prometheus snapshot is not empty.
# Usage: scripts/verify.sh <archive_dir>
set -uo pipefail
A=${1:?usage: verify.sh <archive_dir>}
bad=0
no() { echo "FAIL  $*"; bad=1; }

echo "== 1. sha256sum -c results/SHA256SUMS"
if [ -s "$A/results/SHA256SUMS" ]; then
  (cd "$A/results" && sha256sum -c --quiet SHA256SUMS) \
    && echo "ok    $(wc -l < "$A/results/SHA256SUMS") files match" || no "checksums differ"
else
  no "no results/SHA256SUMS"
fi

echo "== 2. every plan.tsv row has its run, or an accepted reason"
P=$A/results/plan.tsv
if [ -s "$P" ]; then
  col=$(head -1 "$P" | tr '\t' '\n' | grep -nx run_id | cut -d: -f1)
  [ -n "$col" ] || no "plan.tsv has no run_id column"
  declare -A accepted=()
  if [ -f "$A/accepted-missing.txt" ]; then
    while read -r id reason; do
      [ -n "$id" ] || continue
      if [ -n "$reason" ]; then accepted[$id]=1; else no "accepted-missing.txt: $id has no reason"; fi
    done < "$A/accepted-missing.txt"
  fi
  declare -A by_design=() is_step=()
  ecol=$(head -1 "$P" | tr '\t' '\n' | grep -nx exp | cut -d: -f1)
  if [ -n "$ecol" ] && [ -n "$col" ]; then
    for id in $(awk -F'\t' -v c="$col" -v e="$ecol" 'NR > 1 && $e == "STEP" {print $c}' "$P"); do
      is_step[$id]=1
    done
  fi
  if [ -f "$A/results/skipped.tsv" ]; then
    while IFS= read -r line; do
      # \x1f, not tab, as IFS: a tab is IFS whitespace, so an empty field would merge away
      IFS=$'\x1f' read -r id after reason <<<"${line//$'\t'/$'\x1f'}"
      [ -n "$id" ] && [ "$id" != run_id ] || continue
      if [ -z "${is_step[$id]:-}" ]; then
        no "skipped.tsv: $id is not a STEP row of plan.tsv (only a step ladder skips by design)"
      elif [[ ! "$after" =~ ^[^,]+,[^,]+$ ]] || [ "${after%,*}" = "${after#*,}" ] || [ -z "$reason" ]; then
        no "skipped.tsv: $id needs stopped_after (2 distinct run_ids) and a reason"
      else
        by_design[$id]=1
      fi
    done < "$A/results/skipped.tsv"
  fi
  J=$A/results/journal.jsonl
  last_journal() {  # review B-R7: the row's last journal line; a cut line is skipped
    local l=""
    [ -f "$J" ] && l=$(jq -Rr --arg id "$1" 'fromjson? | select(.run_id == $id)
      | "\(.t) \(.outcome)" + (if (.detail // "") != "" then ": \(.detail)" else "" end)' "$J" 2>/dev/null | tail -1)
    echo "      last journal line: ${l:-none for $1}"
  }
  rows=0 found=0 missing=0 skipped=0
  for id in $(tail -n +2 "$P" | cut -f"${col:-1}"); do
    rows=$((rows + 1))
    dirs=$(find "$A/results" -type d -name "$id")
    if [ "$(wc -w <<<"$dirs")" = 1 ] && [ -s "$dirs/manifest.json" ] && [ -s "$dirs/latency.hlog" ] \
       && [ -s "$dirs/validity.json" ] && [ -d "$dirs/metrics" ] && [ -d "$dirs/logs" ]; then
      found=$((found + 1))
    elif [ -n "${by_design[$id]:-}" ]; then
      skipped=$((skipped + 1))
    elif [ -n "${accepted[$id]:-}" ]; then
      missing=$((missing + 1))
    else
      no "$id: no run directory with all files (manifest.json, latency.hlog, validity.json, metrics/, logs/)"
      last_journal "$id"
    fi
  done
  echo "      plan rows $rows: $found with all files, $skipped skipped by design (skipped.tsv), $missing accepted as missing"
else
  no "no results/plan.tsv in $A"
fi

echo "== 3. a campaign or baselines plan carries its rates.json"
R=$A/results/rates.json pairs=""
if [ -s "$P" ]; then
  hdr=$(head -1 "$P" | tr '\t' '\n')
  ec=$(grep -nx exp <<<"$hdr" | cut -d: -f1) sc=$(grep -nx system <<<"$hdr" | cut -d: -f1)
  zc=$(grep -nx size <<<"$hdr" | cut -d: -f1) oc=$(grep -nx scenario <<<"$hdr" | cut -d: -f1)
  wn=$(grep -nx window <<<"$hdr" | cut -d: -f1)
  # system size window, the window only for a baseline row ("-" otherwise)
  [ -z "$ec" ] || pairs=$(awk -F'\t' -v e="$ec" -v s="${sc:-0}" -v z="${zc:-0}" -v o="${oc:-0}" \
    -v w="${wn:-0}" 'NR > 1 && $e ~ /^E[1-5]$/ {print (s ? $s : "?"), (z ? $z : "?"),
    (o && w && $o == "baseline" ? $w : "-")}' "$P" | sort -u)
fi
if [ -z "$pairs" ]; then
  echo "ok    no E1-E5 row: not a campaign plan, no rates.json needed"
elif ! jq -e 'type == "object"' "$R" >/dev/null 2>&1; then
  no "results/rates.json is missing or not JSON (a campaign archive carries the r_max its plan came from)"
else
  n=0
  while read -r sys size win; do
    n=$((n + 1))
    r=$(jq -r --arg s "$sys" --arg z "$size" '.[$s][$z].r_max | numbers' "$R" 2>/dev/null)
    if [ -z "$r" ]; then
      no "results/rates.json has no r_max for $sys n=$size"
    elif ! jq -en --argjson r "$r" '$r > 0' >/dev/null; then
      no "results/rates.json: r_max $r for $sys n=$size is not > 0"
    fi
    if [ "$win" != - ]; then
      w=$(jq -r --arg s "$sys" --arg z "$size" '.[$s][$z].window' "$R" 2>/dev/null)
      [ "$w" = "$win" ] || no "results/rates.json: window $w for $sys n=$size, the plan's baseline rows have $win (not the file the plan came from)"
    fi
  done <<<"$pairs"
  echo "      rates.json read for $n (system, size, window) line(s) of the plan"
fi

echo "== 4. Prometheus snapshot"
blocks=$(find "$A/prometheus-snapshot" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | wc -l)
[ "$blocks" -gt 0 ] && echo "ok    $blocks TSDB block(s)" || no "the Prometheus snapshot is empty or missing"

echo
if [ "$bad" = 0 ]; then echo "SAFE TO DESTROY"; else echo "NOT SAFE: fix the FAIL lines above"; exit 1; fi
