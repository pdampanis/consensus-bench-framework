"""Is every run complete? Exit code 1 when not.

files_gaps.py ARCHIVE              each run has its files, and its metrics have no gap
                                   over 15 s in the measured time
files_gaps.py ARCHIVE --plan PLAN  each row of the plan has a run
files_gaps.py ARCHIVE --range      prints the first start, the last end and a few runs
                                   (the first, the last, one per system) for the other checks
"""
import glob
import os
import sys
from collections import defaultdict
from datetime import datetime, timezone

from common import runs, seconds, table

FILES = ("throughput.csv", "outcomes.csv", "latency.hlog", "latency.csv", "validity.json")
METRICS = ("node_cpu", "node_mem_used", "loadgen_cpu", "harness_rate", "harness_inflight")
# Two trials of the campaign of December 2026 whose logs are known to be incomplete
# (campaign/campaign-2026-12/DIARY.md, event 2).
KNOWN = {"paxos-n3-lk-r12-b2": "log of one node lost",
         "paxos-n3-lk-r12-b8": "logs of two nodes lost, node 2 ran out of memory after the load"}


def not_empty(path):
    return os.path.exists(path) and os.path.getsize(path) > 0


def metric_problems(m, folder, name):
    """The gaps in one metric of a run, over the measured time."""
    path, start = f"{folder}/metrics/{name}.csv", seconds(m["started_at"])
    series = defaultdict(list)
    for row in table(path) if os.path.exists(path) else []:
        series[row["series"]].append(int(row["t_unix"]) - start)
    if name == "etcd_is_leader":        # the nodes of this run only; others can be left from the run before
        own = {f"instance=10.0.0.{11 + k}" for k in range(m["cluster_size"])}
        series = {s: times for s, times in series.items() if own & set(s.split())}
        if len(series) < m["cluster_size"]:
            yield f"etcd_is_leader for {len(series)} of {m['cluster_size']} nodes"
    if not series:
        yield f"no values in metrics/{name}"
    if name == "etcd_is_leader" and m["scenario"] != "baseline":
        return                          # the killed node has a gap by design
    begin, end = m["warmup_secs"], m["duration_secs"]
    for s, times in series.items():
        times = [begin] + [t for t in sorted(times) if begin < t < end] + [end]
        gap = max(b - a for a, b in zip(times, times[1:]))
        if gap > 15:
            yield f"{gap:.0f} s without a value in metrics/{name} {s[:50]}"


def check_files(found):
    problems, known = [], []
    for m, folder in found:
        run = m["run_id"]
        problems += [(run, "missing or empty " + f) for f in FILES if not not_empty(f"{folder}/{f}")]
        logs = sum(map(not_empty, glob.glob(folder + "/logs/*")))
        if logs < m["cluster_size"]:
            note = f"logs {logs} of {m['cluster_size']}"
            if run in KNOWN:
                known.append((run, f"{note}: {KNOWN[run]}"))
            else:
                problems.append((run, note))
        if not glob.glob(folder + "/events/*"):
            problems.append((run, "no Docker events"))
        for name in METRICS + (("etcd_is_leader",) if m["system"] == "etcd" else ()):
            problems += [(run, p) for p in metric_problems(m, folder, name)]
    for run, text in known:
        print("known  ", run, text)
    for run, text in problems:
        print("PROBLEM", run, text)
    print(f"{len(found)} runs, {len(problems)} problems, {len(known)} known")
    return bool(problems)


def check_plan(found, plan):
    with open(plan) as f:
        planned = [line.split("\t")[0] for line in f.read().splitlines()[1:]]
    present = {m["run_id"] for m, _ in found}
    missing = [run for run in planned if run not in present]
    print(f"{len(planned)} rows, {len(planned) - len(missing)} have a run, {len(missing)} do not"
          + (": " + " ".join(missing[:6]) + (" ..." if len(missing) > 6 else "") if missing else ""))
    return bool(missing) or not planned


def print_range(found):
    def utc(stamp):
        return datetime.fromtimestamp(seconds(stamp), timezone.utc).strftime("%Y-%m-%dT%H:%M:%S+00:00")
    found = sorted((m for m, _ in found), key=lambda m: m["started_at"])
    last_of = {m["system"]: m["run_id"] for m in found if m["status"] == "complete"}
    few = dict.fromkeys([found[0]["run_id"], *last_of.values(), found[-1]["run_id"]])
    print(utc(found[0]["started_at"]), utc(max((m["ended_at"] for m in found), key=seconds)), *few)
    return False


if __name__ == "__main__":
    found = runs(sys.argv[1])
    if sys.argv[2:] == ["--range"]:
        sys.exit(print_range(found))
    if sys.argv[2:3] == ["--plan"]:
        sys.exit(check_plan(found, sys.argv[3]))
    sys.exit(check_files(found))
