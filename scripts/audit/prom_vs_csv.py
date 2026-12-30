"""The export queries, asked again to the snapshot, against the CSV files of some runs.
Exit code 1 on a difference.

prom_vs_csv.py URL QUERIES ARCHIVE RUN [RUN ...]       (QUERIES: observability/export_queries.txt)
"""
import math
import sys

from common import ask, runs, seconds, table


def same(a, b):
    return math.isnan(a) and math.isnan(b) or math.isclose(a, b, rel_tol=1e-9, abs_tol=1e-12)


url, queries, archive, wanted = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4:]
with open(queries) as f:
    queries = [[part.strip() for part in line.split("|", 1)] for line in f if line.strip() and not line.startswith("#")]
found = {m["run_id"]: (m, folder) for m, folder in runs(archive)}
values = different = single = 0
for run in wanted:
    m, folder = found[run]
    # the time range of the harness: 15 s before and after the run, whole seconds
    start, end = int(seconds(m["started_at"]) - 15), int(seconds(m["ended_at"]) + 15)
    for name, query in queries:
        snapshot, stored = {}, {}
        for series in ask(url, "query_range", query=query, start=start, end=end, step=5):
            labels = [f"{k}={v.replace(',', ';')}" for k, v in series["metric"].items()] or ["-"]
            for t, value in series["values"]:
                snapshot[" ".join(sorted(" ".join(labels).split(" "))), int(t)] = float(value)
        for row in table(f"{folder}/metrics/{name}.csv"):
            stored[" ".join(sorted(row["series"].split(" "))), int(row["t_unix"])] = float(row["value"])
        both = snapshot.keys() & stored.keys()
        wrong = [key for key in both if not same(snapshot[key], stored[key])]
        alone = len(snapshot.keys() ^ stored.keys())
        values, different, single = values + len(both), different + len(wrong), single + alone
        if wrong or alone:
            print("DIFFERENT", run, name, f"{len(wrong)} values differ, {alone} are only on one side", *wrong[:1])
print(f"{len(wanted)} runs x {len(queries)} queries, {values} values, {different} different, {single} only on one side")
sys.exit(bool(different or single or not values))
