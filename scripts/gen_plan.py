#!/usr/bin/env python3
"""gen_plan.py - the interleaved campaign plan (PLAN.md 1.7, D20, D22).

Reads the campaign matrix (one entry per cell) and the pilot's rates.json,
and writes plan.tsv: one row per run, in execution order. `campaign-run
--plan plan.tsv` runs the rows in that order.

    scripts/gen_plan.py --matrix campaign/matrix.yaml --rates rates.json \
        --seed N --out plan.tsv [--inventory deploy/inventory.env] \
        [--warmup S] [--measure S]
    scripts/gen_plan.py --selftest

Rules:
- Blocks (D20): a cell with reps = blocks appears once in every block; any
  other count is spread over the blocks so that per-block counts differ by
  at most 1. Cells with the same identity (system, size, scenario, absolute
  rate, conflict, durability, routing) are merged first, so they share one
  schedule (E4's Paxos c = 0 runs and E1's Paxos 75 % runs when the rate is
  the same); each row still names the one experiment that asked for it, and
  each entry keeps its own reps. The order inside a block is shuffled by
  (seed, block).
- Rates: rate_ops_s = rate_pct % of r_max(system, size). An entry with
  `shared_rate: [a, b]` uses the smallest r_max of those systems, so E4's
  Paxos and EPaxos rows run at one absolute rate; their rate_pct column is
  the true share of the system's own r_max (e.g. 56.3), not the entry's.
- Run length (D22): steady = warmup 60 s + measure max(120 s, 15000/rate);
  leader_kill = warmup 60, fault at 120, duration 240 (measure 180, fault a
  third of the way in). --warmup/--measure override both, for smoke runs.
- Target: baseline "-"; leader_kill on Paxos = node 1, the leader (F9b:
  the harness enters via node 2, so the kill does not take the single
  entry node with it and the F26 wedge is recorded); CometBFT rotates over
  all nodes (D15); every other system kills the leader detected at
  injection time.
- Window: steady rows take rates.json's `window`; leader_kill rows take
  `failover_window`, or ceil(rate x (bound + 1 s)) when it is absent (F7).

Refusals (the whole plan is refused, every reason listed, exit 2):
- a steady row with rate x measure < 15000, unless the inventory says
  ENVIRONMENT=compose (D22 N floor);
- a leader_kill row with window < rate x (bound + 1 s) (F7: hung ops would
  pin the window and censor the failover time);
- a CometBFT row with more than 899 in-flight ops per node (F7/T12: the
  node accepts at most 900 connections, one per in-flight call); on a
  leader_kill row the window spreads over the size - 1 live nodes;
- an EPaxos leader_kill entry (leaderless; E5 has no EPaxos cells);
- a leader-pinned (routing leader) entry with a fault: its one endpoint is
  what the kill hits, so every write fails.
"""
import argparse
import csv
import io
import json
import math
import random
import re
import sys
import tempfile
from pathlib import Path

BOUND_S = 5                 # the drivers' per-op bound (03-error-semantics)
N_FLOOR = 15000             # D22: committed ops per steady measurement
COMETBFT_MAX_PER_NODE = 900  # T12: max_open_connections per node
DEFAULT_WARMUP = 60
STEADY_MIN_MEASURE = 120
FAILOVER_MEASURE = 180

SYSTEMS = ("etcd", "kraft", "kafka_zk", "tendermint", "paxos", "epaxos", "hotstuff")
SCENARIOS = ("baseline", "leader_kill")   # D23
DURABILITY = ("fsync", "no-fsync", "in-memory")
ROUTING = ("round_robin", "leader", "single-entry")
# Must match RunOptions.defaultsFor in the harness.
DEFAULTS = {
    "etcd": ("fsync", "round_robin"),
    "kraft": ("no-fsync", "leader"),
    "kafka_zk": ("no-fsync", "leader"),
    "tendermint": ("fsync", "round_robin"),
    "paxos": ("in-memory", "single-entry"),
    "epaxos": ("in-memory", "round_robin"),
    "hotstuff": ("no-fsync", "single-entry"),
}
# The only non-default variants the harness implements (E2).
VARIANTS = {("etcd", "durability"): {"no-fsync"}, ("etcd", "routing"): {"leader"}}
FIXED_TARGET = {"paxos": "1"}
ROTATING_TARGET = {"tendermint"}

ENTRY_KEYS = {"exp", "system", "size", "scenario", "rate_pct", "conflict",
              "durability", "routing", "reps", "shared_rate"}
REQUIRED_KEYS = {"exp", "system", "size", "scenario", "rate_pct", "reps"}
COLUMNS = ("run_id", "seed", "block", "position", "exp", "system", "size",
           "scenario", "rate_pct", "rate_ops_s", "conflict", "durability", "routing",
           "window", "warmup", "duration", "fault_at", "target")
RUN_ID = re.compile(r"[a-z0-9]+(-[a-z0-9]+)*")


class Refused(Exception):
    """The plan is refused; the message lists every reason."""


def r_max(rates, system, size):
    try:
        return rates[system][str(size)]["r_max"]
    except KeyError:
        raise Refused(f"rates.json has no r_max for {system} size {size}")


def true_pct(rate, own_r_max):
    """rate as a percentage of the system's own r_max, to 0.1 (a whole
    number prints without a decimal point)."""
    pct = round(100 * rate / own_r_max, 1)
    return int(pct) if pct == int(pct) else pct


def cells_from(matrix, rates):
    """Validate the entries and merge them into cells (ordered dict)."""
    cells = {}
    for i, e in enumerate(matrix["cells"], 1):
        where = f"matrix entry {i} ({e.get('exp')}, {e.get('system')})"
        unknown = set(e) - ENTRY_KEYS
        missing = REQUIRED_KEYS - set(e)
        if unknown or missing:
            raise Refused(f"{where}: unknown keys {sorted(unknown)}, missing {sorted(missing)}")
        if e["exp"] == "STEP":
            raise Refused(f"{where}: exp STEP is reserved for the pilot's step test"
                          f" (scripts/step_test.py): campaign-run never retries those rows"
                          f" and stops their ladder early")
        system, size, scenario = e["system"], int(e["size"]), e["scenario"]
        if system not in SYSTEMS:
            raise Refused(f"{where}: unknown system {system}")
        if scenario not in SCENARIOS:
            raise Refused(f"{where}: scenario {scenario} is not run (D23)")
        if scenario == "leader_kill" and system == "epaxos":
            raise Refused(f"{where}: epaxos has no leader to kill (E5 runs etcd,"
                          f" CometBFT and Paxos)")
        durability = e.get("durability", DEFAULTS[system][0])
        routing = e.get("routing", DEFAULTS[system][1])
        for kind, value, vocab, default in (
                ("durability", durability, DURABILITY, DEFAULTS[system][0]),
                ("routing", routing, ROUTING, DEFAULTS[system][1])):
            if value not in vocab:
                raise Refused(f"{where}: {kind} {value} not in {vocab}")
            if value != default and value not in VARIANTS.get((system, kind), set()):
                raise Refused(f"{where}: the harness has no {kind}={value} for {system}")
        if routing == "leader" and scenario != "baseline":
            raise Refused(f"{where}: a leader-pinned client runs baseline only (its one"
                          f" endpoint is what a kill hits; E2 pins on baseline cells)")
        conflict = float(e.get("conflict", 0))
        if not (0 <= conflict <= 1) or abs(conflict * 100 - round(conflict * 100)) > 1e-9:
            raise Refused(f"{where}: conflict must be a whole percent in [0, 1], got {conflict}")
        pct, reps = float(e["rate_pct"]), int(e["reps"])
        pct = int(pct) if pct == int(pct) else pct
        if not (0 < pct <= 100) or reps < 1:
            raise Refused(f"{where}: rate_pct must be in (0, 100] and reps >= 1")
        basis = e.get("shared_rate", [system])
        if system not in basis:
            raise Refused(f"{where}: shared_rate {basis} must include {system}")
        rate = round(pct / 100 * min(r_max(rates, s, size) for s in basis))
        if rate < 1:
            raise Refused(f"{where}: rate rounds to 0 (open loop needs a rate, D22)")
        if basis != [system]:
            pct = true_pct(rate, r_max(rates, system, size))
        key = (system, size, scenario, rate, conflict, durability, routing)
        if key in cells:
            c = cells[key]
            if c["rate_pct"] != pct:
                raise Refused(f"{where}: same cell as {c['parts'][0][0]} but rate_pct"
                              f" {pct} != {c['rate_pct']}")
            c["parts"].append((e["exp"], reps))
            c["reps"] += reps
        else:
            cells[key] = dict(parts=[(e["exp"], reps)], system=system, size=size,
                              scenario=scenario,
                              rate_pct=pct, rate_ops_s=rate, conflict=conflict,
                              durability=durability, routing=routing, reps=reps)
    return list(cells.values())


def exp_labels(cell, per_block):
    """Each run's ONE experiment (analyse.py pairs E4 cells on exp == "E4").
    The cell's entries, in matrix order, are dealt out round by round: run
    k = 1 of every block, then k = 2, ... So a base cell that another entry
    joins keeps its runs one per block, and the extra runs are the joiner's."""
    queue = [exp for exp, n in cell["parts"] for _ in range(n)]
    labels = {}
    for k in range(1, max(per_block.values()) + 1):
        for b in sorted(per_block):
            if k <= per_block[b]:
                labels[(b, k)] = queue[len(labels)]
    return labels


def spread(cell, blocks, seed):
    """Runs of this cell per block: reps // blocks each, and the remainder
    on blocks drawn by (seed, cell), so the counts differ by at most 1."""
    q, r = divmod(cell["reps"], blocks)
    rng = random.Random(f"{seed}|{cell_key(cell)}")
    extra = set(rng.sample(range(1, blocks + 1), r))
    return {b: q + (1 if b in extra else 0) for b in range(1, blocks + 1)}


def cell_key(c):
    return "|".join(str(c[k]) for k in ("system", "size", "scenario", "rate_ops_s", "conflict",
                                         "durability", "routing"))


def run_id(c, block, k, numbered):
    defaults = DEFAULTS[c["system"]]
    parts = [c["system"].replace("_", ""), f"n{c['size']}"]
    if c["scenario"] == "leader_kill":
        parts.append("lk")
    parts.append(f"r{round(c['rate_pct'])}")
    if c["conflict"] > 0:
        parts.append(f"c{round(c['conflict'] * 100)}")
    if c["durability"] != defaults[0]:
        parts.append(c["durability"].replace("-", ""))
    if c["routing"] != defaults[1]:
        parts.append(re.sub(r"[_-]", "", c["routing"]))
    parts.append(f"b{block}")
    if numbered:
        parts.append(str(k))
    return "-".join(parts)


def generate(matrix, rates, seed, environment, warmup=None, measure=None):
    blocks = int(matrix["blocks"])
    cells = cells_from(matrix, rates)
    per_block = {id(c): spread(c, blocks, seed) for c in cells}
    exps = {id(c): exp_labels(c, per_block[id(c)]) for c in cells}
    rows, refusals = [], []
    rotation = {}
    for b in range(1, blocks + 1):
        instances = [(c, k) for c in cells for k in range(1, per_block[id(c)][b] + 1)]
        random.Random(f"{seed}|block{b}").shuffle(instances)
        for pos, (c, k) in enumerate(instances, 1):
            numbered = max(per_block[id(c)].values()) > 1
            row = dict(run_id=run_id(c, b, k, numbered), seed=seed, block=b, position=pos,
                       exp=exps[id(c)][(b, k)], system=c["system"], size=c["size"],
                       scenario=c["scenario"], rate_pct=c["rate_pct"], rate_ops_s=c["rate_ops_s"],
                       conflict=c["conflict"], durability=c["durability"],
                       routing=c["routing"])
            shape(row, rates, warmup, measure, rotation)
            refusals += check_row(row, environment)
            rows.append(row)
    ids = [r["run_id"] for r in rows]
    dupes = sorted({i for i in ids if ids.count(i) > 1})
    if dupes:
        refusals.append(f"duplicate run_ids {dupes}")
    if refusals:
        raise Refused("plan refused:\n  " + "\n  ".join(refusals))
    return rows


def shape(row, rates, warmup, measure, rotation):
    """Window, run length and target (D22, F7, F9, D15)."""
    w = DEFAULT_WARMUP if warmup is None else warmup
    entry = rates[row["system"]][str(row["size"])]
    if row["scenario"] == "baseline":
        m = measure if measure is not None else max(
            STEADY_MIN_MEASURE, math.ceil(N_FLOOR / row["rate_ops_s"]))
        row.update(window=entry["window"], warmup=w, duration=w + m, fault_at="-",
                   target="-", measure=m)
        return
    m = FAILOVER_MEASURE if measure is None else measure
    window = entry.get("failover_window", math.ceil(row["rate_ops_s"] * (BOUND_S + 1)))
    system = row["system"]
    if system in FIXED_TARGET:
        target = FIXED_TARGET[system]
    elif system in ROTATING_TARGET:
        key = (system, row["size"], row["rate_ops_s"], row["durability"], row["routing"])
        n = rotation.get(key, 0)
        rotation[key] = n + 1
        target = str(n % row["size"] + 1)
    else:
        target = "leader"
    row.update(window=window, warmup=w, duration=w + m, fault_at=w + m // 3,
               target=target, measure=m)


def check_row(row, environment):
    out = []
    rid = row["run_id"]
    if not RUN_ID.fullmatch(rid):
        out.append(f"{rid}: run_id is not lowercase letters, digits and inner '-'")
    if row["scenario"] == "baseline" and row["rate_ops_s"] * row["measure"] < N_FLOOR \
            and environment != "compose":
        out.append(f"{rid}: rate {row['rate_ops_s']} x measure {row['measure']} s"
                   f" < {N_FLOOR} ops (D22 floor; allowed only on compose)")
    if row["scenario"] == "leader_kill" and row["window"] < row["rate_ops_s"] * (BOUND_S + 1):
        out.append(f"{rid}: window {row['window']} < rate {row['rate_ops_s']} x"
                   f" (bound {BOUND_S} s + 1 s) (F7)")
    # After a kill only the live nodes take the window (review-B2 S3).
    killed = row["scenario"] == "leader_kill"
    nodes = max(row["size"] - 1, 1) if killed else row["size"]
    if row["system"] == "tendermint" \
            and math.ceil(row["window"] / nodes) >= COMETBFT_MAX_PER_NODE:
        out.append(f"{rid}: window {row['window']} over {nodes}{' live' if killed else ''}"
                   f" nodes is >= {COMETBFT_MAX_PER_NODE} in flight per node (T12)")
    return out


def to_tsv(rows):
    buf = io.StringIO()
    w = csv.writer(buf, delimiter="\t", lineterminator="\n")
    w.writerow(COLUMNS)
    for r in rows:
        w.writerow([r[c] for c in COLUMNS])
    return buf.getvalue()


def inventory_environment(path):
    """ENVIRONMENT from the inventory; None when there is no file or key,
    which never counts as compose (fail closed)."""
    if path is None or not Path(path).exists():
        return None
    for line in Path(path).read_text().splitlines():
        if line.strip().startswith("ENVIRONMENT="):
            return line.strip().split("=", 1)[1]
    return None


def load_matrix(path):
    import yaml   # PyYAML; only the generator needs it
    return yaml.safe_load(Path(path).read_text())


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--matrix")
    p.add_argument("--rates")
    p.add_argument("--seed", type=int)
    p.add_argument("--out")
    p.add_argument("--inventory")
    p.add_argument("--warmup", type=int)
    p.add_argument("--measure", type=int)
    p.add_argument("--selftest", action="store_true")
    a = p.parse_args(argv)
    if a.selftest:
        return selftest()
    if None in (a.matrix, a.rates, a.seed, a.out):
        p.error("--matrix, --rates, --seed and --out are required")
    try:
        rows = generate(load_matrix(a.matrix), json.loads(Path(a.rates).read_text()),
                        a.seed, inventory_environment(a.inventory), a.warmup, a.measure)
    except Refused as e:
        print(e, file=sys.stderr)
        return 2
    Path(a.out).write_text(to_tsv(rows))
    print(f"{len(rows)} runs in {max(r['block'] for r in rows)} blocks -> {a.out}")
    return 0


# ---------------------------------------------------------------- selftest

def selftest():
    rates = {
        "etcd": {"3": {"r_max": 10000, "window": 400}, "5": {"r_max": 8000, "window": 400},
                 "7": {"r_max": 7000, "window": 400}},
        "tendermint": {"4": {"r_max": 800, "window": 200},   # E5 50 %: 2400 / 3 live
                       "7": {"r_max": 800, "window": 300}},
        "paxos": {"3": {"r_max": 4000, "window": 200}},
        "epaxos": {"3": {"r_max": 5333, "window": 200}},
    }
    matrix = load_matrix(Path(__file__).resolve().parent.parent / "campaign" / "matrix.yaml")

    # 1. The committed matrix generates, with the PLAN.md run count.
    rows = generate(matrix, rates, 7, "hetzner")
    assert len(rows) == 96 + 16 + 24 + 80 + 63, len(rows)

    # 2. Same seed -> same bytes; another seed -> another order, also
    #    inside a block of base cells only; blocks are not shuffled alike.
    assert to_tsv(rows) == to_tsv(generate(matrix, rates, 7, "hetzner"))
    assert to_tsv(rows) != to_tsv(generate(matrix, rates, 8, "hetzner"))
    base = {"blocks": 2, "cells": [e for e in matrix["cells"] if e["exp"] == "E1"]}
    def order(seed, block):
        return [cell_key(r) for r in generate(base, rates, seed, "hetzner")
                if r["block"] == block]
    assert order(7, 1) != order(8, 1) and order(7, 1) != order(7, 2)

    # 3. A base cell (reps = blocks) appears once in every block; other
    #    cells differ by at most 1 per block.
    counts = {}
    for r in rows:
        key = (r["system"], r["size"], r["scenario"], r["rate_ops_s"], r["conflict"],
               r["durability"], r["routing"])
        counts.setdefault(key, {b: 0 for b in range(1, 9)})[r["block"]] += 1
    for key, per in counts.items():
        assert max(per.values()) - min(per.values()) <= 1, (key, per)
    e1 = [k for k in counts if k[0] == "etcd" and k[2] == "baseline" and k[1] == 3
          and k[5] == "fsync" and k[6] == "round_robin"]
    assert e1 and all(set(counts[k].values()) == {1} for k in e1), e1

    # 4. E4: Paxos and EPaxos share ONE absolute rate (75 % of the smaller
    #    r_max), and rate_pct is the true share of each system's OWN r_max
    #    (EPaxos: 100 x 3000 / 5333 = 56.3). Every E4 cell (2 systems x
    #    c = 0, 50 %) has 20 E4 runs of its own.
    e4 = [r for r in rows if r["exp"] == "E4"]
    assert {r["system"] for r in e4} == {"paxos", "epaxos"}
    assert {r["rate_ops_s"] for r in e4} == {3000}
    assert {r["rate_pct"] for r in e4 if r["system"] == "paxos"} == {75}
    assert {r["rate_pct"] for r in e4 if r["system"] == "epaxos"} == {56.3}
    assert all(sum(r["system"] == s and r["conflict"] == c for r in e4) == 20
               for s in ("paxos", "epaxos") for c in (0, 0.5))
    #    E1 keeps its nominal rate_pct.
    assert {r["rate_pct"] for r in rows if r["exp"] == "E1"} == {25, 75, 100}
    #    Every row names ONE experiment (analyse.py pairs E4 cells on
    #    exp == "E4"). Paxos c = 0 at 3000 is the same run as E1's 75 %
    #    cell, so the two share one schedule: its 8 E1 runs stay one per
    #    block, and its 20 E4 runs are spread over the blocks.
    assert {r["exp"] for r in rows} == {"E1", "E2", "E3", "E4", "E5"}
    merged = [r for r in rows if r["system"] == "paxos" and r["rate_ops_s"] == 3000
              and r["conflict"] == 0 and r["scenario"] == "baseline"]
    assert len(merged) == 28, len(merged)
    assert sorted(r["block"] for r in merged if r["exp"] == "E1") == [1, 2, 3, 4, 5, 6, 7, 8]

    # 5. Targets: Paxos leader_kill = node 1, the leader (the client enters
    #    via node 2, F9b); CometBFT rotates over all 4 nodes; etcd kills
    #    the detected leader; baseline has none.
    lk = [r for r in rows if r["scenario"] == "leader_kill"]
    assert {r["target"] for r in lk if r["system"] == "paxos"} == {"1"}
    assert {r["target"] for r in lk if r["system"] == "tendermint"} == {"1", "2", "3", "4"}
    assert {r["target"] for r in lk if r["system"] == "etcd"} == {"leader"}
    assert {r["target"] for r in rows if r["scenario"] == "baseline"} == {"-"}

    # 6. D22 shapes, and run_ids the harness accepts.
    assert all((r["warmup"], r["fault_at"], r["duration"]) == (60, 120, 240) for r in lk)
    assert all(r["rate_ops_s"] * (r["duration"] - r["warmup"]) >= N_FLOOR
               for r in rows if r["scenario"] == "baseline")
    assert all(RUN_ID.fullmatch(r["run_id"]) for r in rows)
    assert any(r["run_id"] == "etcd-n3-r75-nofsync-b3" for r in rows), \
        [r["run_id"] for r in rows if "nofsync" in r["run_id"]][:3]

    # 7. Refusals.
    small = {"blocks": 2, "cells": [
        {"exp": "S", "system": "etcd", "size": 3, "scenario": "baseline",
         "rate_pct": 1, "reps": 2}]}
    slow = generate(small, rates, 1, "hetzner")   # rate 100: measure 15000/100 s
    assert {(r["warmup"], r["duration"]) for r in slow} == {(60, 210)}, slow
    refused(lambda: generate(small, rates, 1, "hetzner", warmup=10, measure=30), "D22 floor")
    refused(lambda: generate(small, rates, 1, None, warmup=10, measure=30), "D22 floor")
    assert generate(small, rates, 1, "compose", warmup=10, measure=30)

    lk_small = {"blocks": 1, "cells": [
        {"exp": "S", "system": "etcd", "size": 3, "scenario": "leader_kill",
         "rate_pct": 50, "reps": 1}]}
    tight = json.loads(json.dumps(rates))
    tight["etcd"]["3"]["failover_window"] = 200
    refused(lambda: generate(lk_small, tight, 1, "hetzner"), "(F7)")

    cmt = {"blocks": 1, "cells": [
        {"exp": "S", "system": "tendermint", "size": 4, "scenario": "leader_kill",
         "rate_pct": 100, "reps": 1}]}
    refused(lambda: generate(cmt, rates, 1, "hetzner"), "(T12)")   # 6000 / 4 nodes
    #    T12 after the kill: the window spreads over the size - 1 live
    #    nodes (review-B2 S3). r_max 1000 at 50 %: window 3000 is 750 per
    #    node over 4 nodes, but 1000 over the 3 live ones.
    cmt_lk = {"blocks": 1, "cells": [
        {"exp": "S", "system": "tendermint", "size": 4, "scenario": "leader_kill",
         "rate_pct": 50, "reps": 1}]}
    hot = json.loads(json.dumps(rates))
    hot["tendermint"]["4"]["r_max"] = 1000
    refused(lambda: generate(cmt_lk, hot, 1, "hetzner"), "over 3 live nodes")
    hot["tendermint"]["4"]["window"] = 3000   # the same window without a kill
    assert generate({"blocks": 1, "cells": [dict(cmt_lk["cells"][0], scenario="baseline")]},
                    hot, 1, "hetzner")

    variant = {"blocks": 1, "cells": [
        {"exp": "S", "system": "paxos", "size": 3, "scenario": "baseline",
         "rate_pct": 50, "reps": 1, "routing": "leader"}]}
    refused(lambda: generate(variant, rates, 1, "hetzner"), "has no routing=leader")

    pinned_kill = {"blocks": 1, "cells": [
        {"exp": "S", "system": "etcd", "size": 3, "scenario": "leader_kill",
         "rate_pct": 50, "reps": 1, "routing": "leader"}]}
    refused(lambda: generate(pinned_kill, rates, 1, "hetzner"), "leader-pinned")

    epaxos_kill = {"blocks": 1, "cells": [
        {"exp": "S", "system": "epaxos", "size": 3, "scenario": "leader_kill",
         "rate_pct": 50, "reps": 1}]}
    refused(lambda: generate(epaxos_kill, rates, 1, "hetzner"), "epaxos has no leader")
    # review-B-P L6: exp STEP marks the pilot's step test (scripts/step_test.py);
    # campaign-run gives those rows no retry and an early stop.
    step = {"blocks": 1, "cells": [
        {"exp": "STEP", "system": "etcd", "size": 3, "scenario": "baseline",
         "rate_pct": 75, "reps": 1}]}
    refused(lambda: generate(step, rates, 1, "hetzner"), "exp STEP is reserved")

    # D62: the Paxos leader kill runs at 12.5 % of r_max, the tested 1137 of 9095.
    low_kill = {"blocks": 1, "cells": [
        {"exp": "S", "system": "paxos", "size": 3, "scenario": "leader_kill",
         "rate_pct": 12.5, "reps": 1}]}
    pilot = json.loads(json.dumps(rates))
    pilot["paxos"]["3"]["r_max"] = 9095
    assert [(r["rate_ops_s"], r["rate_pct"], r["run_id"]) for r in generate(low_kill, pilot, 1, "hetzner")] == [
        (1137, 12.5, "paxos-n3-lk-r12-b1")], generate(low_kill, pilot, 1, "hetzner")

    # 8. The TSV round-trips through a DictReader (what analyse.py uses).
    with tempfile.TemporaryDirectory() as td:
        f = Path(td) / "plan.tsv"
        f.write_text(to_tsv(rows))
        back = list(csv.DictReader(f.open(), delimiter="\t"))
        assert [b["run_id"] for b in back] == [r["run_id"] for r in rows]
        assert list(back[0]) == list(COLUMNS)
        assert "rate_ops_s" in COLUMNS and "rate" not in COLUMNS   # absolute, by name
    print(f"selftest OK: {len(rows)} runs, {len(counts)} cells")
    return 0


def refused(fn, needle):
    try:
        fn()
    except Refused as e:
        assert needle in str(e), (needle, str(e))
        return
    raise AssertionError(f"expected a refusal containing {needle!r}")


if __name__ == "__main__":
    sys.exit(main())
