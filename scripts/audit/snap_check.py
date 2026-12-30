"""Does the Prometheus snapshot cover all runs? Exit code 1 when not.

snap_check.py URL START END

Every machine must be there from START to END, and no target may have a hole over 30 s.
"""
import sys
from collections import defaultdict
from datetime import datetime

from common import ask

MACHINES = 9        # seven nodes, the load generator and the monitoring server

url = sys.argv[1]
start, end = (int(datetime.fromisoformat(stamp).timestamp()) for stamp in sys.argv[2:4])
samples = defaultdict(set)
at = start
while at < end:                                             # the raw samples, one hour at a time
    until = min(at + 3600, end)
    for series in ask(url, "query", query=f"up[{until - at}s]", time=until):
        target = series["metric"]["job"], series["metric"]["instance"]
        samples[target] |= {float(t) for t, _ in series["values"]}
    at = until

holes, late, machines = 0, [], 0
for (job, instance), times in sorted(samples.items()):
    times = sorted(times)
    gaps = [round(b - a) for a, b in zip(times, times[1:]) if b - a > 30]
    holes += len(gaps)
    print(f"{job:9} {instance:10} {len(times)} samples, holes over 30 s: {gaps}")
    if job == "node":
        machines += 1
        if times[0] > start + 30 or times[-1] < end - 30:
            late.append(instance)
print(f"{machines} of {MACHINES} machines, {holes} holes over 30 s, {len(late)} machines do not cover all runs", *late)
sys.exit(bool(holes or late or machines != MACHINES))
