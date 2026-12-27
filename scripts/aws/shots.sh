#!/usr/bin/env bash
# Live pictures of finished runs, one folder per experiment, with the list of the runs shown.
# Usage: scripts/aws/shots.sh <results dir> <stage> <system> <size> <start UTC> <end UTC>
set -uo pipefail
R=$1 ST=$2 SY=$3 SZ=$4 A=$5 B=$6; L=~/thesis-archives/evidence/live/$ST; export TMPDIR=~/.cache
python3 "$(dirname "$0")/capture.py" "$ST" "$A" "$B" > ~/.cache/shots-$ST.log 2>&1; rc=$?
D=$(ls -d $L/20*Z | tail -1)
python3 -I - "$R" "$SY" "$SZ" "$D/runs.csv" "$A" "$B" <<'P'
import csv,glob,json,sys
r,sy,sz,out,a,b=sys.argv[1:]; rows=[]
for m in glob.glob(f"{r}/**/manifest.json",recursive=True):
    j=json.load(open(m))
    if j["system"]==sy and j["cluster_size"]==int(sz) and a[:16]<=j["started_at"][:16]<=b[:16]:
        rows.append([j["started_at"][:19]+"Z",j["ended_at"][:19]+"Z",j["run_id"],j["scenario"],j["rate_ops_s"],j["status"]])
w=csv.writer(open(out,"w")); w.writerow(["started_utc","ended_utc","run_id","scenario","rate_ops_s","status"]); w.writerows(sorted(rows))
P
( cd "$D" && sha256sum runs.csv >> SHA256SUMS && sha256sum -c --quiet SHA256SUMS && echo "$ST rc $rc: $(ls *.png | wc -l) pictures, $(($(wc -l < runs.csv)-1)) runs listed, $D" )
[ $rc = 0 ] || tail -n 4 ~/.cache/shots-$ST.log | cut -c1-250
