"""The failover time of the client against the logs of the validators, for every CometBFT
trial with a kill: when did the first block after the kill come? Exit code 1 when fewer
trials agree than Chapter 5 states or a log is not complete, 3 when there is no such trial.

failover_vs_logs.py ARCHIVE

The kill: the first lost connection in the logs of the other validators. The first block:
the first line "committed state" after it, in any of these logs. The definition is the one
of thesis/figures/results/plot_results.py, which counts the trials for the thesis.
"""
import glob
import gzip
import os
import re
import sys
from datetime import datetime

from common import runs, seconds

WITHIN = 0.03       # seconds
LIMIT = 24 / 30     # share of the trials that agree, as Chapter 5 states it
TIME = re.compile(r"(\d{4}-\d\d-\d\d)[| ](\d\d:\d\d:\d\d\.\d+)")


def first_block(folder):
    """The time of the first block after the kill, or a text that says what is missing."""
    events = [line.split() for path in glob.glob(folder + "/events/*.txt") for line in open(path)]
    kills = [(int(e[0]), e[1]) for e in events if e[2:3] == ["kill"]]
    if len(kills) != 1:
        return f"{len(kills)} kills in events/"
    (second, killed), lost, blocks = kills[0], [], []
    for path in glob.glob(folder + "/logs/*.log.gz"):
        if os.path.basename(path).startswith(killed + "."):
            continue
        with gzip.open(path, "rt", errors="replace") as log:
            for line in log:
                times = lost if "err=EOF" in line else blocks if "committed state" in line else None
                stamp = TIME.search(line) if times is not None else None
                if stamp:
                    times.append(datetime.fromisoformat(f"{stamp[1]}T{stamp[2]}+00:00").timestamp())
    kill = min((t for t in lost if t >= second), default=None)
    if kill is None:
        return "no lost connection in the logs"
    return min((t for t in blocks if t > kill), default="no block after the kill in the logs")


trials = [(m, folder) for m, folder in runs(sys.argv[1]) if (m["system"], m["scenario"]) == ("tendermint", "leader_kill")]
if not trials:
    print("no CometBFT trial with a kill")
    sys.exit(3)
agree = bad = 0
for m, folder in trials:
    block = first_block(folder)
    if isinstance(block, str) or m["failover_ms"] is None:
        print("PROBLEM", m["run_id"], block if isinstance(block, str) else "no failover time")
        bad += 1
        continue
    client = seconds(m["started_at"]) + (m["fault_injected_at_ms"] + m["failover_ms"]) / 1000
    if abs(client - block) <= WITHIN:
        agree += 1
    else:
        print(f"differs {m['run_id']}: the client is {client - block:+.3f} s from the first block")
print(f"{agree} of {len(trials)} trials within {WITHIN} s (limit {LIMIT:.0%})")
sys.exit(bool(bad) or agree < LIMIT * len(trials))
