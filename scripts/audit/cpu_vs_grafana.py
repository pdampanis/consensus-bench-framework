"""The CPU of the busiest node: the value of analyse.py against the formula of the Grafana
panels, for every valid steady run. Exit code 1 when a run is over the limit or has no
value, 3 when there is no such run.

cpu_vs_grafana.py URL ARCHIVE ANALYSIS       (ANALYSIS: the output folder of analyse.py)
"""
import sys

from common import ask, nodes, runs, seconds, table

LIMIT = 1.2         # percentage points, as Chapter 5 states it: with one decimal, like runs.csv

url, archive, analysis = sys.argv[1:]
valid = {row["run_id"]: row for row in table(analysis + "/runs.csv")}
apart, bad = [], 0
for m, _ in runs(archive):
    row = valid.get(m["run_id"])
    if m["scenario"] != "baseline" or not row:
        continue
    busy = f'1 - avg by (instance) (rate(node_cpu_seconds_total{{mode="idle",instance=~"{nodes(m["cluster_size"])}"}}[120s]))'
    answer = ask(url, "query", query=busy, time=round(seconds(m["started_at"]) + 180))
    if len(answer) != m["cluster_size"] or not row["cpu_busiest_pct"]:
        print("PROBLEM", m["run_id"], f"{len(answer)} of {m['cluster_size']} nodes, runs.csv: {row['cpu_busiest_pct'] or 'no value'}")
        bad += 1
        continue
    apart.append(abs(max(100 * float(r["value"][1]) for r in answer) - float(row["cpu_busiest_pct"])))
    if round(apart[-1], 1) > LIMIT:
        print("PROBLEM", m["run_id"], f"{apart[-1]:.2f} points apart")
        bad += 1
if apart:
    print(f"{len(apart)} runs, at most {max(apart):.2f} points apart (limit {LIMIT})")
sys.exit(1 if bad else 0 if apart else 3)
