#!/usr/bin/env bash
# campaign_watchdog.sh — runs on the LAPTOP for the whole campaign. Every
# INTERVAL seconds it reads the loadgen's <results>/heartbeat.json (written by
# MatrixRunner after every cell) and alerts when:
#   - the loadgen does not answer SSH;
#   - the heartbeat is missing for longer than STALE, is not strict JSON, or
#     its "t" is older than STALE (the runner is wedged or dead);
#   - "abort_reason" is set (the circuit breaker stopped the block; the
#     cluster is STILL BILLING);
#   - disk_guard.sh finds a VM low on disk or without an answer, or fails;
#   - watch_once.sh (every 4th poll) finds runs that end and do not count, or
#     a deadline before the end of the runs.
# When the heartbeat names a new block (the plan's block number, else system
# and cluster_size), or cells_done reaches cells_total, and COLLECT_DEST is
# set, it runs collect.sh into COLLECT_DEST. It never deletes anything: the
# dead-man switch (deadman.sh) and the author do that. From the handoff
# pack, adapted.
#
# Usage: scripts/campaign_watchdog.sh <inventory.env> [interval_s] [stale_s]
#   defaults 300 and 1800 (a cell plus its cluster recycle stays under 30 min)
# Env: NTFY_TOPIC  push alerts to https://ntfy.sh/<topic> too (keep the topic
#                  secret; IPv4 addresses are redacted from pushes)
#      REMOTE_RESULTS (results), MIN_FREE_GIB (20), COLLECT_DEST (unset: no collection)
set -uo pipefail
. "$(dirname "$0")/inv.sh" "$1"
INTERVAL=${2:-300}
STALE=${3:-1800}
RESULTS=${REMOTE_RESULTS:-results}
LG=$PUBLIC_LOADGEN

notify() {  # notify <priority> <title> <body>
  echo "[$(date -u +%H:%M:%SZ)] $1 $2 — $3"
  if [ -n "${NTFY_TOPIC:-}" ]; then
    curl -fsS -m 15 -H "Title: $2" -H "Priority: $1" \
      -d "$(sed -E 's/([0-9]{1,3}\.){3}[0-9]{1,3}/ip-redacted/g' <<<"$3")" \
      "https://ntfy.sh/$NTFY_TOPIC" >/dev/null || echo "    (ntfy push failed)" >&2
  fi
}
# One alert per condition until it clears; a cleared condition re-arms.
alerted=" "
alert() { case $alerted in *" $1 "*) ;; *) alerted="$alerted$1 "; notify "$2" "$3" "$4" ;; esac; }
rearm() { case $alerted in *" $1 "*) alerted=${alerted/ $1 / }; notify default "recovered: $1" "armed again" ;; esac; }

watch() {  # one alert per problem of watch_once.sh until it is gone
  local out rc=0 key text a
  out=$(scripts/watch_once.sh "$INV" "$RESULTS" 2>&1) || rc=$?
  [ "$rc" -le 1 ] || return 0            # no answer: the next poll raises LOADGEN UNREACHABLE
  sed -n "s/^STATUS/[$(date -u +%H:%M:%SZ)] STATUS/p" <<<"$out"
  while IFS=: read -r key text; do
    [ -z "$key" ] || alert "watch-${key#ALARM }" high "WATCH" "${key#ALARM }:$text"
  done < <(grep '^ALARM ' <<<"$out")
  for a in $alerted; do
    case $a in watch-*) grep -q "^ALARM ${a#watch-}:" <<<"$out" || rearm "$a" ;; esac
  done
}

collected=" "
collect() {  # collect <block key>: once per block, if COLLECT_DEST is set
  [ -n "${COLLECT_DEST:-}" ] || return 0
  case $collected in *" $1 "*) return 0 ;; esac
  collected="$collected$1 "
  notify default "collecting" "block $1 -> $COLLECT_DEST"
  scripts/collect.sh "$INV" "$COLLECT_DEST" || alert "collect-$1" high "COLLECTION FAILED" "block $1: rerun scripts/collect.sh"
}

start=$(date +%s) last_block="" polls=0
notify default "watch started" "every ${INTERVAL}s, stale after ${STALE}s"
while :; do
  now=$(date +%s)
  if ! on "$LG" true >/dev/null 2>&1; then
    alert unreachable urgent "LOADGEN UNREACHABLE" "no SSH to the loadgen"
    sleep "$INTERVAL"; continue
  fi
  rearm unreachable

  hb=$(on "$LG" "cat $RESULTS/heartbeat.json 2>/dev/null" 2>/dev/null || true)
  if [ -z "$hb" ]; then
    [ $((now - start)) -gt "$STALE" ] && alert noheartbeat high "NO HEARTBEAT" "no $RESULTS/heartbeat.json after $(( (now - start) / 60 )) min"
  elif ! jq -e 'type == "object" and (.t | type == "string")' >/dev/null 2>&1 <<<"$hb" \
       || ! date -d "$(jq -r .t <<<"$hb")" +%s >/dev/null 2>&1; then
    alert badjson high "BAD HEARTBEAT" "heartbeat.json is not strict JSON with a time in \"t\""
  else
    rearm noheartbeat; rearm badjson
    read -r t sys size blk total done_n failed < <(jq -r '[.t, .system, .cluster_size, (.block // "-"), .cells_total, .cells_done, .failed] | @tsv' <<<"$hb")
    abort=$(jq -r '.abort_reason // empty' <<<"$hb")
    age=$(( now - $(date -d "$t" +%s) ))
    echo "[$(date -u +%H:%M:%SZ)] ok $sys n=$size $done_n/$total cells, $failed failed, heartbeat ${age}s old"
    if [ "$age" -gt "$STALE" ]; then
      alert stale urgent "HEARTBEAT STALE" "$sys n=$size: last heartbeat ${age}s ago at $done_n/$total cells"
    else
      rearm stale
    fi
    # Keyed on "t": the abort is the runner's last heartbeat, so one abort keeps
    # its t over every poll, and a relaunch that aborts again has a new one.
    [ -n "$abort" ] && alert "abort-$t" urgent "BLOCK ABORTED" "$sys n=$size after $done_n/$total cells: $abort — the cluster is STILL BILLING"
    # A plan heartbeat names each ROW's system and size; its block number is
    # the block. Without a plan (block null) the system and size are.
    if [[ $blk =~ ^[0-9]+$ ]]; then block="b$blk"; else block="$sys-n$size"; fi
    # cells_done 0: no row is done yet, so this heartbeat ends no block. A
    # relaunch that stops at once names the plan's first row, not where it was.
    # A relaunch skips the finished blocks first, so it can name a block BEFORE
    # the last one: blocks run in order, so that ends nothing either.
    back=0
    [[ $last_block =~ ^b[0-9]+$ && $blk =~ ^[0-9]+$ ]] && [ "$blk" -lt "${last_block#b}" ] && back=1
    if [ "$done_n" != 0 ] && [ "$back" = 0 ]; then
      [ -n "$last_block" ] && [ "$block" != "$last_block" ] && collect "$last_block"
      [ "$done_n" = "$total" ] && collect "$block"
      last_block=$block
    fi
  fi

  polls=$((polls + 1)); [ $((polls % 4)) != 0 ] || watch

  # One alert per VM and condition (CR-30). Only "ok" clears a low disk: a VM
  # that does not answer has not recovered.
  disk=$(scripts/disk_guard.sh "$INV" "${MIN_FREE_GIB:-20}" 2>&1); disk_rc=$? named=0
  while read -r state vm rest; do
    case $state in
      ok) rearm "disk-low-$vm"; rearm "disk-unreachable-$vm" ;;
      UNREACHABLE) named=1; alert "disk-unreachable-$vm" urgent "DISK CHECK FAILED" "$state $vm $rest" ;;
      LOW) named=1; vm=${rest%% *}   # "LOW DISK <vm> ..."
        rearm "disk-unreachable-$vm"; alert "disk-low-$vm" urgent "DISK CHECK FAILED" "$state DISK $rest" ;;
    esac
  done <<<"$disk"
  # A check that failed without naming a VM did not run to its end.
  if [ "$disk_rc" = 0 ] || [ "$named" = 1 ]; then
    rearm disk
  else
    alert disk urgent "DISK CHECK FAILED" "disk_guard.sh exit $disk_rc: ${disk:0:300}"
  fi
  sleep "$INTERVAL"
done
