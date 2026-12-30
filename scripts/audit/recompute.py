"""Computes the numbers of every run again from its raw files. Exit code 1 on a difference.

recompute.py ARCHIVE [ANALYSIS]

Raw files: latency.hlog, latency_timedout.hlog, throughput.csv, outcomes.csv, events/.
Compared with: manifest.json and latency.csv (written by the harness) and, when ANALYSIS is
the output folder of analyse.py, its runs.csv. Nothing here comes from analyse.py, and the
reader of the HdrHistogram files is written here too.
"""
import base64
import glob
import math
import os
import struct
import sys
import zlib
from collections import Counter, defaultdict
from concurrent.futures import ProcessPoolExecutor

from common import runs, seconds, table, throughput


def numbers(data):
    """The numbers of a histogram: variable length (7 bits a byte, at most 9 bytes), ZigZag."""
    at = 0
    while at < len(data):
        value = shift = 0
        for k in range(9):
            byte = data[at]
            at += 1
            if k == 8:
                value |= byte << 56
                break
            value |= (byte & 0x7F) << shift
            shift += 7
            if byte < 128:
                break
        yield (value >> 1) ^ -(value & 1)


def histogram(path):
    """{latency in us: number of writes} of an HdrHistogram log (format V2, compressed).
    The latency is the highest value of its bucket, as HdrHistogram reports it."""
    counts = Counter()
    with open(path) as f:
        lines = [line.strip() for line in f if line.strip() and line[0] not in '#"']
    for line in lines:
        packed = base64.b64decode(line.rsplit(",", 1)[1])
        cookie, size = struct.unpack(">ii", packed[:8])
        assert cookie & ~0xF0 == 0x1C849304, hex(cookie)
        data = zlib.decompress(packed[8:8 + size])
        cookie, length, offset, digits, lowest, _, ratio = struct.unpack(">iiiiqqd", data[:40])
        assert cookie & ~0xF0 == 0x1C849303 and offset == 0 and ratio == 1.0
        unit = int(math.log2(lowest))
        half = int(math.ceil(math.log2(2 * 10 ** digits))) - 1
        index = 0
        for value in numbers(data[40:40 + length]):
            if value < 0:                                   # that many empty buckets
                index -= value
                continue
            if value:
                bucket = (index >> half) - 1
                part = (index & ((1 << half) - 1)) + (1 << half)
                if bucket < 0:
                    bucket, part = 0, part - (1 << half)
                counts[((part + 1) << (bucket + unit)) - 1] += value
            index += 1
    return counts


def percentile(counts, q):
    rank, seen = max(1, -(-sum(counts.values()) * q // 100)), 0
    for value in sorted(counts):
        seen += counts[value]
        if seen >= rank:
            return value
    return None


def longest_gap(m, folder, commits):
    """The most whole seconds in a row without a commit, from the kill to the end of the load."""
    mark, end = m["fault_injected_at_ms"] // 1000, m["duration_secs"]
    events = [line.split() for path in glob.glob(folder + "/events/*.txt") for line in open(path)]
    kill = min((int(e[0]) for e in events if e[2] == "kill"), default=None)
    first = min(mark, kill - int(seconds(m["started_at"]))) if kill else mark
    gaps, begin = [], None
    for t in range(first, max(commits) + 1):
        if commits.get(t, 0) == 0:
            begin = t if begin is None else begin
        elif begin is not None:
            gaps.append((begin, t - begin))
            begin = None
    if begin is not None:                                   # no commit any more: counts up to the end
        gaps.append((begin, end - begin))
    return max((length for begin, length in gaps if begin < end), default=0)


def compute(run):
    """[(name, value computed here, stored value, allowed difference)] of one run."""
    m, folder = run
    begin, end = m["warmup_secs"], m["duration_secs"]
    ok, timed_out = histogram(folder + "/latency.hlog"), histogram(folder + "/latency_timedout.hlog")
    everything = ok + timed_out
    commits, outcomes = throughput(folder), table(folder + "/outcomes.csv")
    late = sum(timed_out.values())
    stored = {row["metric"]: row["value_us"] for row in table(folder + "/latency.csv")}
    steady = m["scenario"] == "baseline"
    mine = {"p50": percentile(ok, 50), "p99": percentile(ok, 99),
            "p50_all": percentile(everything, 50), "p99_all": percentile(everything, 99),
            "rate": sum(commits.get(t, 0) for t in range(begin, end)) / (end - begin),
            "timed-out share": late / max(1, sum(everything.values()))}
    pairs = [
        ("latency.csv p50", mine["p50"], stored["p50"], 1),
        ("latency.csv p99", mine["p99"], stored["p99"], 1),
        ("manifest p99_success", mine["p99"], m["p99_success"], 1),
        ("manifest p50_all", mine["p50_all"], m["p50_all"], 1),
        ("manifest p99_all", mine["p99_all"], m["p99_all"], 1),
        ("manifest timed_out_after_warmup", late, m["timed_out_after_warmup"], 0),
        ("manifest committed", sum(commits.values()), m["committed"], 0),
        ("outcomes.csv = throughput.csv", sum(int(o["committed"]) for o in outcomes), sum(commits.values()), 0),
        ("manifest rejected", sum(int(o["rejected"]) for o in outcomes), m["rejected"], 0),
        ("manifest indeterminate", sum(int(o["indeterminate"]) for o in outcomes), m["indeterminate"], 0),
        ("manifest rate x time", m["rate_ops_s"] * (end - begin),
         m["ops_after_warmup"] if steady and m["status"] == "complete" else None, 1)]
    if not steady:
        mine["gap"] = longest_gap(m, folder, commits)
        # The exact failover time must fall into the first second with a commit after the mark.
        mark, failover, second = m["fault_injected_at_ms"], m["failover_ms"], None
        if failover is not None:
            second = (mark + failover) // 1000
        after = next((t for t in range(mark // 1000 + 1, max(commits) + 1) if commits.get(t, 0)), None)
        if after is not None and second == mark // 1000 and commits.get(second, 0):
            after = second
        pairs.append(("failover_ms, its second in throughput.csv", after, second, 0))
    return m, mine, pairs


def analysis_pairs(mine, row):
    """The same for the row of the run in runs.csv."""
    share = mine["timed-out share"]
    pairs = [("runs.csv p50", mine["p50"], row["lat_p50_us"], 1), ("runs.csv p99", mine["p99"], row["lat_p99_us"], 1),
             ("runs.csv p50_all", mine["p50_all"], row["p50_all"], 1), ("runs.csv p99_all", mine["p99_all"], row["p99_all"], 1),
             ("runs.csv throughput", mine["rate"], row["tp_mean_ops_s"], 0.06),
             ("runs.csv timed-out share", share, row["timedout_share"], 0.005 * share)]
    if "gap" in mine:
        pairs.append(("runs.csv longest gap", mine["gap"], row["zero_gap_longest_s"], 0))
    return pairs


def main(archive, analysis=None):
    valid, excluded = {}, set()
    if analysis:
        valid = {row["run_id"]: row for row in table(analysis + "/runs.csv")}
        excluded = {os.path.basename(row["dir"]) for row in table(analysis + "/excluded.csv")}
    compared, no_value, different = Counter(), Counter(), defaultdict(list)
    found = runs(archive)
    with ProcessPoolExecutor() as pool:
        results = list(pool.map(compute, found, chunksize=4))
    for m, mine, pairs in results:
        run = m["run_id"]
        if run in valid:
            pairs += analysis_pairs(mine, valid[run])
        elif analysis and run not in excluded:
            different["in runs.csv or excluded.csv"].append((run, "in neither"))
        for name, here, stored, allowed in pairs:
            if stored in (None, ""):
                no_value[name] += 1
                continue
            compared[name] += 1
            if here is None or abs(float(here) - float(stored)) > allowed:
                different[name].append((run, here, stored))
    for name in dict.fromkeys([*compared, *no_value, *different]):
        wrong = different.get(name, [])
        print(f"{'DIFF' if wrong else 'ok  '} {name}: {compared[name]} compared, {len(wrong)} different"
              + (f", {no_value[name]} without a stored value" if no_value[name] else ""), *wrong[:4])
    wrong = sum(map(len, different.values()))
    print(f"{len(found)} runs, {sum(compared.values())} values compared, {wrong} different"
          + ("" if analysis else " (without ANALYSIS: the rates and the longest gaps are not compared)"))
    return bool(wrong)


if __name__ == "__main__":
    sys.exit(main(*sys.argv[1:]))
