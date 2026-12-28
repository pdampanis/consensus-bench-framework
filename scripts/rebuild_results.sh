#!/usr/bin/env bash
# Rebuilds the values and the plots of Chapter 6 from the archives, in one command:
#
#     scripts/rebuild_results.sh ARCHIVES        (ARCHIVES: the folder of Appendix A)
#
# Writes the tables to ARCHIVES/analysis, the values to thesis/data/measurements.tex and
# the figures to thesis/figures/results. The dashboard pictures are cut from
# ARCHIVES/evidence/pictures; scripts/evidence.py took them. Needs Python 3 with
# matplotlib, Pillow and hdrhistogram (PYTHON names another interpreter).
# If `git status` shows nothing afterwards, the thesis prints what the archives give.
set -euo pipefail
arc=$(realpath "${1:?usage: scripts/rebuild_results.sh ARCHIVES}")
cd "$(dirname "$0")/.."
py=${PYTHON:-python3}
"$py" -c 'import matplotlib, PIL, hdrh'    # without hdrh the merged percentiles would be missing

"$py" analysis/analyse.py "$arc/campaign/2026-12-28T004239Z/results" --out "$arc/analysis/final" \
    --write-meas thesis/data/measurements.tex
for side in e4-nolog ladder-nolog; do
    set -- "$arc/sidetests/$side"/*/results
    [ $# -eq 1 ] || { echo "$side: expected one result tree, found $#" >&2; exit 1; }
    "$py" analysis/analyse.py "$1" --out "$arc/analysis/$side"
done
"$py" thesis/figures/results/plot_results.py "$arc"
