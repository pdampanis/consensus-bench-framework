#!/usr/bin/env python3
"""The figures of Chapter 6, and the values of its register that
analysis/analyse.py has no rule for.

    python3 plot_results.py <thesis-archives>

Reads the sealed archives and the tables that analyse.py wrote from them
(analysis/final, analysis/e4-nolog, analysis/ladder-nolog). Writes the PDF and PNG files of this folder, and
replaces the text between the two PLOT-RESULTS marker lines of
thesis/data/measurements.tex. It changes no key of analyse.py.
"""
import csv
import glob
import gzip
import json
import math
import os
import re
import shutil
import statistics as st
import sys
from collections import Counter
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[2] / "analysis"))
import analyse as A  # noqa: E402

ARC = Path(sys.argv[1]).expanduser()
CAMP = ARC / "campaign/2026-12-28T004239Z/results"
NAMES = {"etcd": "etcd", "paxos": "Paxos", "epaxos": "EPaxos", "tendermint": "CometBFT"}
A.COLORS.update(etcd="#0072B2", paxos="#D55E00", epaxos="#009E73", tendermint="#E69F00")
KEYS = []          # (key, value, source) or a heading string


def table(name):
    with (ARC / "analysis" / name).open() as f:
        return list(csv.DictReader(f))


def add(key, value, source):
    KEYS.append((key, value if isinstance(value, str) else A.tex_num(value), source))


def ms(us):
    return float(us) / 1000


def interval(lo, hi):
    return f"{A.tex_num(lo)}--{A.tex_num(hi)}"


CELLS, RUNS, COMP = table("final/cells.csv"), table("final/runs.csv"), table("final/comparisons.csv")
NCELLS, NRUNS, NCOMP = (table(f"e4-nolog/{n}.csv") for n in ("cells", "runs", "comparisons"))


def cell(rows, **want):
    hit = [c for c in rows if all(c[k] == str(v) for k, v in want.items())]
    assert len(hit) == 1, (want, len(hit))
    return hit[0]


def add_cell(prefix, c, src):
    for m in ("p50", "p99"):
        add(f"{prefix}.{m}", ms(c[f"{m}_all_median_us"]), f"{src}, {m}_all_median_us")
        add(f"{prefix}.{m}.ci", interval(ms(c[f"{m}_all_ci_lo_us"]), ms(c[f"{m}_all_ci_hi_us"])),
            "its order-statistic interval")


def series(d, name):
    """{(last part of the address, device): [(t, value)]} of one exported metric."""
    out = {}
    with open(f"{d}/metrics/{name}.csv") as f:
        for r in csv.DictReader(f):
            dev = re.search(r"device=(\w+)", r["series"])
            node = int(re.search(r"instance=[\d.]+\.(\d+)", r["series"])[1]) - 10
            out.setdefault((node, dev[1] if dev else ""), []).append(
                (float(r["t_unix"]), float(r["value"])))
    return out


def start(d):
    return datetime.fromisoformat(json.load(open(f"{d}/manifest.json"))["started_at"][:19]
                                  + "+00:00").timestamp()


def disk(d):
    """{node: mean MB/s written to the disk of the containers}, seconds 90 to 180."""
    t = start(d)
    return {n: st.mean(v for s, v in pts if t + 90 <= s <= t + 180) / 1e6
            for (n, dev), pts in series(d, "node_disk_write").items() if dev == "nvme1n1"}


def leader(d):
    t = start(d)
    share = {n: st.mean([v for s, v in pts if t + 60 <= s <= t + 180] or [0])
             for (n, _), pts in series(d, "etcd_is_leader").items()}
    return max(share, key=share.get)


# ------------------------------------------------------------------ values
def values():
    fin, src = "final/cells.csv", ""
    KEYS.append("RQ4 and RQ5 — E1 to E5, the runs of the campaign")
    plan = [r for r in csv.reader((CAMP / "plan.tsv").open(), delimiter="\t") if r and r[0][0] != "#"]
    exps = Counter(r["exp"] for r in RUNS)
    planned = Counter(x for r in plan for x in r if re.fullmatch(r"E[1-5]", x))
    for e in sorted(planned):
        add(f"runs.{e.lower()}.planned", str(planned[e]), "plan.tsv")
        add(f"runs.{e.lower()}.valid", str(exps[e]), "final/runs.csv")
    add("runs.all.planned", str(sum(planned.values())), "plan.tsv")
    add("runs.all.valid", str(len(RUNS)), "final/runs.csv")
    add("runs.all.excluded", str(sum(planned.values()) - len(RUNS)), "final/excluded.csv")
    tries = len(glob.glob(str(CAMP.parent / "failed-attempts/epaxos-n3-r100-*"))) + 8
    add("epaxos.rmax.attempts", str(tries), "runs and failed-attempts/ of epaxos-n3-r100-b1 to b8")
    add("epaxos.rmax.held", cell(CELLS, system="epaxos", rate_pct=100, exp="E1")["n"], fin)

    KEYS.append("RQ5 — the pilot: what ended each ladder, the first ladders, the extra runs of etcd")
    rates = json.load((CAMP / "rates.json").open())
    for s, sizes in rates.items() if isinstance(rates, dict) else ():
        for n, e in sizes.items() if isinstance(sizes, dict) else ():
            if isinstance(e, dict) and e.get("next_rate"):
                add(f"pilot.next.{s}.n{n}", f"{int(e['next_rate']):,}".replace(",", "\\,"), "rates.json, next_rate")
    for s, r in (("etcd", 18190), ("paxos", 9095), ("epaxos", 5821)):
        add(f"pilot.first.{s}.n3", f"{r:,}".replace(",", "\\,"), "docs/PILOT_CHANGES.md, C1 and C3")
    add("pilot.extra.rate", "44\\,409", "docs/PILOT_CHANGES.md, C7")
    for n, k in ((3, 1), (5, 2), (7, 2)):
        add(f"pilot.extra.held.n{n}", str(k), "docs/PILOT_CHANGES.md, C7, of 3 runs")

    KEYS.append("RQ4 — E1 steady state, the median of the per-run values with its interval")
    e1 = {}
    for s in NAMES:
        for p in (25, 75, 100):
            c = e1[s, p] = cell(CELLS, system=s, exp="E1", rate_pct=p)
            add(f"e1.{s}.r{p}.rate", f"{int(float(c['rate'])):,}".replace(",", "\\,"), f"{fin}, rate")
            add_cell(f"e1.{s}.r{p}", c, fin)
    for p in (25, 75, 100):
        c = e1["tendermint", p]
        add(f"e1.tendermint.r{p}.blockintvl", float(c["block_interval_median_ms"]),
            f"{fin}, block_interval_median_ms")
        add(f"e1.tendermint.r{p}.ratio", float(c["p50_all_median_us"]) / 1000
            / float(c["block_interval_median_ms"]), "p50 / block interval")
    lo, hi = e1["tendermint", 25], e1["tendermint", 100]
    for k, col in (("p50", "p50_all_median_us"), ("blockintvl", "block_interval_median_ms")):
        add(f"e1.tendermint.growth.{k}", str(round(100 * float(hi[col]) / float(lo[col]) - 100)), "from r25 to r100, %")
    c = e1["paxos", 100]
    for w, col in (("leader", "cpu_leader"), ("follower", "cpu_follower_max")):
        add(f"paxos.cpu.{w}.n3.rmax.ci", interval(float(c[col + "_ci_lo"]), float(c[col + "_ci_hi"])),
            f"{fin}, {col}_ci_*")
    apart = Counter()
    for r in COMP:
        if r["exp"] == "E1" and r["factor"] == "system":
            p, m = int(float(r["rate_pct"])), r["metric"][:3]
            a, b = e1[r["a"], p], e1[r["b"], p]
            ok = (float(a[f"{m}_all_ci_lo_us"]) > float(b[f"{m}_all_ci_hi_us"])
                  or float(b[f"{m}_all_ci_lo_us"]) > float(a[f"{m}_all_ci_hi_us"]))
            ok = ok and min(int(a["n"]), int(b["n"])) >= 6
            apart[m, ok] += 1
            if not ok:
                print("no claim:", p, m, r["a"], r["b"], r["cliffs_delta"])
            if p != 75:
                add(f"e1.delta.r{p}.{m}.{r['a']}.{r['b']}", float(r["cliffs_delta"]),
                    "final/comparisons.csv, cliffs_delta")
    add("e1.pairs.p50.apart", str(apart["p50", True]), "pairs of intervals apart, both cells >= 6 runs")
    add("e1.pairs.p99.apart", str(apart["p99", True]), "the same for the p99")

    KEYS.append("RQ3 — comparability, E2 per-run medians")
    e2 = {k: cell(CELLS, exp="E2", **w) for k, w in
          (("nofsync", {"durability": "no-fsync"}), ("pinned", {"durability": "fsync"}))}
    for k, c in e2.items():
        add_cell(f"e2.{k}", c, fin)
    base, pax = (ms(e1[s, 75]["p50_all_median_us"]) for s in ("etcd", "paxos"))
    nof, pin = (ms(e2[k]["p50_all_median_us"]) for k in ("nofsync", "pinned"))
    add("e2.gap.ms", base - pax, "e1.etcd.r75.p50 - e1.paxos.r75.p50")
    add("e2.flush.ms", base - nof, "e1.etcd.r75.p50 - e2.nofsync.p50")
    add("e2.hop.ms", base - pin, "e1.etcd.r75.p50 - e2.pinned.p50")
    add("e2.flushshare.floor", 100 * (base - nof) / base, "the share if Paxos took no time")
    d75, d100, d5 = ([disk(str(CAMP / "etcd/baseline" / f"size{n}" / f"etcd-n{n}-r{p}-b{b}"))
                      for b in range(1, 9)] for n, p in ((3, 75), (3, 100), (5, 100)))
    add("etcd.disk.n3.min", min(max(x.values()) for x in d75 + d100),
        "metrics/node_disk_write.csv, busiest disk, 16 runs at r75 and r100, lowest run, MB/s")
    add("etcd.disk.n3.max", max(max(x.values()) for x in d75 + d100), "highest run")
    add("etcd.disk.nofsync", st.median(max(disk(d).values()) for d in glob.glob(str(CAMP / "etcd/baseline/size3/no-fsync-round_robin/etcd-n3-r75-nofsync-b*"))),
        "E2a, 8 runs, busiest disk, median, MB/s")
    add("e2.gap.r25", ms(e1["etcd", 25]["p50_all_median_us"]) - pax, "e1.etcd.r25.p50 - e1.paxos.r75.p50, near-equal rates")
    add("paxos.disk.leader.min", min(disk(d)[1] for d in glob.glob(str(CAMP / "paxos/baseline/size3/paxos-n3-r100-b*"))),
        "node 1, 8 runs at r100, lowest run, MB/s")
    add("paxos.disk.leader.max", max(disk(d)[1] for d in glob.glob(str(CAMP / "paxos/baseline/size3/paxos-n3-r100-b*"))),
        "highest run")

    KEYS.append("RQ5 — scaling, E3 per-run medians at r_max")
    for s, n in (("etcd", 5), ("etcd", 7), ("tendermint", 7)):
        add_cell(f"e3.{s}.n{n}", cell(CELLS, system=s, size=n, exp="E3"), fin)

    b4 = json.load((CAMP / "etcd/baseline/size7/etcd-n7-r100-b4/manifest.json").open())
    add("e3.etcd.n7.b4.senddelay", b4["send_delay_p99_us"] / 1000, "etcd-n7-r100-b4/manifest.json, send_delay_p99_us")
    add("e3.etcd.n7.b4.p50", next(ms(r["p50_all"]) for r in RUNS if r["run_id"] == "etcd-n7-r100-b4"), "final/runs.csv")

    KEYS.append("RQ4 — E4 conflicts, the campaign (Paxi with its debug log)")
    for s in ("paxos", "epaxos"):
        for k, x in ((0, "0.0"), (50, "0.5")):
            c = cell(CELLS, system=s, exp="E4", conflict=x)
            add_cell(f"e4.{s}.c{k}", c, fin)
            add(f"e4.{s}.c{k}.tpcpu", float(c["tpcpu_median"]), f"{fin}, tpcpu_median")
    dips = [ms(r["p99_all"]) for r in RUNS if r["system"] == "epaxos" and float(r["rate_ops_s"]) == 5457
            and float(r["conflict_ratio"]) == 0]
    add("epaxos.dips.runs", str(len(dips)), "final/runs.csv, EPaxos at 5457 without conflicts, E1 and E4")
    add("epaxos.dips.over300", str(sum(x > 300 for x in dips)), "of these, p99 above 300 ms")
    add("epaxos.dips.range", interval(min(dips), max(dips)), "their p99")
    early = sorted((json.load(open(r["dir"].replace("2026-12-27T223918Z", CAMP.parent.name) + "/manifest.json"))["started_at"],
                    ms(r["p99_all"])) for r in RUNS if r["system"] == "paxos" and r["exp"] == "E4")
    add("e4.paxos.first8.p99", interval(min(x for _, x in early[:8]), max(x for _, x in early[:8])),
        "final/runs.csv, the first 8 of the 40 Paxos runs of E4 in time")
    add("e4.paxos.other32.p99", interval(min(x for _, x in early[8:]), max(x for _, x in early[8:])), "the other 32")
    KEYS.append("RQ4 — E4 repeated without the debug log of Paxi; decided after the data was seen")
    for s in ("paxos", "epaxos"):
        for k, x in ((0, "0.0"), (50, "0.5")):
            c = cell(NCELLS, system=s, conflict=x)
            add_cell(f"nolog.{s}.c{k}", c, "e4-nolog/cells.csv")
            add(f"nolog.{s}.c{k}.tpcpu", float(c["tpcpu_median"]), "e4-nolog/cells.csv, tpcpu_median")
    for k, cs, kw in (("e4", CELLS, {"exp": "E4"}), ("nolog", NCELLS, {})):
        a, b = (float(cell(cs, system=s, conflict="0.0", **kw)["tpcpu_median"]) for s in ("paxos", "epaxos"))
        add(f"{k}.tpcpu.ratio", a / b, "writes per CPU at 0 %, Paxos over EPaxos")
    for r in NCOMP:
        if r["factor"] == "system":
            k, m = int(100 * float(r["conflict"])), r["metric"][:3]
            p = float(r["holm_p"])
            add(f"nolog.delta.{m}.c{k}", float(r["cliffs_delta"]), "e4-nolog/comparisons.csv, epaxos against paxos")
            add(f"nolog.pholm.{m}.c{k}", "\\ensuremath{<}0.001" if p < 0.001 else A.tex_num(p), "holm_p")
    add("nolog.runs", str(len(NRUNS)), "e4-nolog/runs.csv")

    KEYS.append("RQ4 — E5 node kill")
    ev = {s: [r for r in RUNS if r["scenario"] == "leader_kill" and r["system"] == s] for s in NAMES}
    fo = sorted(float(r["failover_ms"]) for r in ev["etcd"])
    src = "final/runs.csv, failover_ms"
    add("etcd.failover.min", fo[0], src)
    add("etcd.failover.max", fo[-1], src)
    add("tendermint.failover.max", max(float(r["failover_ms"]) for r in ev["tendermint"]), src)
    add("tendermint.failover.slow", str(sum(float(r["failover_ms"]) > 5000 for r in ev["tendermint"])), src + " > 5 s")
    add("tendermint.failover.fastmax", max(x for x in (float(r["failover_ms"]) for r in ev["tendermint"]) if x < 5000), src)
    # kill_to_mark_ms counts from the Docker event, which has whole seconds. The logs of
    # the other servers have milliseconds: when they lost the connection, and the first block.
    for s, size in (("etcd", 3), ("tendermint", 4)):
        delay, lag, pause = [], [], []
        for r in ev[s]:
            d = CAMP / s / "leader_kill" / f"size{size}" / r["run_id"]
            sec, dead = next(ln.split()[:2] for f in (d / "events").glob("*.txt")
                             for ln in f.read_text().splitlines() if ln.split()[2:3] == ["kill"])
            mark = int(sec) + float(r["kill_to_mark_ms"]) / 1000
            lost, blocks, first = [], [], {}
            for f in (d / "logs").glob("*.log.gz"):
                if f.name.startswith(dead + "."):
                    continue
                for ln in gzip.open(f, "rt", errors="replace"):
                    hit = lost if ("err=EOF" in ln or "lost the TCP streaming" in ln) else \
                        blocks if "committed state" in ln else None
                    t = re.search(r"(\d{4}-\d\d-\d\d)[| ](\d\d:\d\d:\d\d\.\d+)", ln)
                    if hit is not None and t:
                        hit.append(datetime.fromisoformat(f"{t[1]}T{t[2][:12].ljust(12, '0')}+00:00").timestamp())
                        if hit is blocks:
                            h = re.search(r"height=\D*(\d+)", ln)[1]
                            first[h] = min(first.get(h, 9e99), hit[-1])
            kill = min(t for t in lost if t >= int(sec))
            delay.append(mark - kill)
            if blocks:
                times = sorted(first.values())      # the first commit of each block at any validator left
                pause.append(max(b - a for a, b in zip(times, times[1:]) if b > kill))
                lag.append((mark + float(r["failover_ms"]) / 1000 - min(t for t in blocks if t > kill), float(r["failover_ms"])))
        assert len(delay) == 30, (s, len(delay))
        if s == "tendermint":
            add("tendermint.pause", st.median(pause), "longest time between two blocks after the kill, validators' logs, s")
            add("tendermint.pause.range", interval(min(pause), max(pause)), "the 30 trials, s")
        add(f"{s}.killdelay", 1000 * st.median(delay), "from the lost connection in the other servers' logs to the mark, ms")
        if lag:
            add(f"{s}.failover.agree", str(sum(abs(x) <= 0.03 for x, _ in lag)), "trials: client and server logs within 0.03 s")
            slow = [x for x, f in lag if f > 5000]
            add(f"{s}.failover.replylag", interval(1000 * min(slow), 1000 * max(slow)), "first reply after the first block, trials > 5 s, ms")
    for s in ("etcd", "tendermint"):
        lost = [100 * x / (x + float(r["post_mark_committed"])) for r in ev[s]
                for x in [float(r["post_mark_rejected"]) + float(r["post_mark_indeterminate"])]]
        add(f"{s}.failover.lost", st.median(lost), "share of the writes after the mark that did not commit, %")
    add("tendermint.failover.refused", st.median(
        100 * float(r["post_mark_rejected"]) / sum(float(r[f"post_mark_{k}"]) for k in ("committed", "rejected", "indeterminate"))
        for r in ev["tendermint"]), "of these, refused by the stopped validator, % of all writes after the mark")
    gaps = [[int(re.match(r"\d+", g)[0]) for g in r["zero_gaps_s"].split("|")
             if int(re.search(r":(?:>=)?(\d+)", g)[1]) >= 5] for r in ev["tendermint"]]
    add("tendermint.gap.spacing", st.median(b - a for g in gaps for a, b in zip(g, g[1:])),
        "zero_gaps_s, start to start of the gaps of 5 s or more, s")
    # Every gap of the 30 trials, and those of the steady runs with the same four validators.
    size = Counter(int(n) for r in ev["tendermint"] for n in re.findall(r":(?:>=)?(\d+)", r["zero_gaps_s"]))
    assert len(ev["tendermint"]) == 30 and set(size) <= {1, 5, 6, 7}, size
    add("tendermint.gaps.kill", str(sum(size.values())), "final/runs.csv, zero_gaps_s, all gaps of the 30 trials")
    add("tendermint.gaps.kill.long", str(sum(size.values()) - size[1]), "of these, 5 to 7 whole seconds")
    add("tendermint.gaps.kill.one", str(size[1]), "of these, one second")
    for pct in (25, 75, 100):
        runs = [r for r in RUNS if r["exp"] == "E1" and r["system"] == "tendermint" and r["rate_pct"] == str(pct)]
        steady = [n for r in runs for _, n in A.read_throughput(
            CAMP / "tendermint/baseline/size4" / r["run_id"],
            {"warmup_secs": int(r["warmup_secs"]), "duration_secs": int(r["duration_secs"])})["zero_gaps_s"]]
        assert len(runs) == 8 and set(steady) <= {1}, (pct, len(runs), steady)
        add(f"tendermint.gaps.steady.r{pct}", str(len(steady)), "throughput.csv of the 8 runs of E1, gaps of one second")
    votes = {}
    for r in ev["etcd"]:
        n, short = 0, False
        for f in glob.glob(str(CAMP / "etcd/leader_kill/size3" / r["run_id"] / "logs/*.gz")):
            for line in gzip.open(f, "rt", errors="replace"):
                m = re.search(r"index: (\d+), vote: \w+\] rejected MsgVote from \w+ \[logterm: \d+, index: (\d+)\]", line)
                if m and int(m[1]) > 1000:       # after the load has started
                    n, short = n + 1, short or m[1] != m[2]
        key = "none" if n == 0 else ("short" if short else "split")
        votes.setdefault(key, []).append((float(r["failover_ms"]) / 1000, n))
    for k, v in votes.items():
        add(f"etcd.votes.{k}.trials", str(len(v)), "logs/*.gz, rejected MsgVote after the kill")
        add(f"etcd.votes.{k}.time", interval(min(v)[0], max(v)[0]), "their failover_ms, s")
        add(f"etcd.votes.{k}.count", "--".join(map(str, sorted({min(n for _, n in v), max(n for _, n in v)}))),
            "refused votes per trial")

    KEYS.append("RQ4 — E1 and E4 side tests on Paxi without its debug log, one run per step")
    tmp = HERE / "tmp"
    A.analyse(ARC / "sidetests/logtest-steps/2026-12-28T004136Z/results", tmp, include_env=[])
    with (tmp / "runs.csv").open() as f:
        first = list(csv.DictReader(f))
    shutil.rmtree(tmp)
    steps = [(r, "sidetests/logtest-steps") for r in first] + \
            [(r, "ladder-nolog") for r in table("ladder-nolog/runs.csv")]
    for r, s in steps:
        k = f"nolog.step.{r['system']}.r{int(float(r['rate_ops_s']))}"
        add(k + ".p50", ms(r["p50_all"]), f"{s}/runs.csv")
        add(k + ".p99", ms(r["p99_all"]), f"{s}/runs.csv")
    for s in ("paxos", "epaxos"):
        top = max(int(float(r["rate_ops_s"])) for r, _ in steps if r["system"] == s)
        add(f"nolog.rmax.{s}", f"{top:,}".replace(",", "\\,"), "highest step that held")
        if s == "paxos":
            d = next(r["dir"] for r, _ in steps if r["system"] == s and int(float(r["rate_ops_s"])) == top)
            add("nolog.rmax.paxos.loadcpu", str(round(100 * st.mean(
                v for t, v in series(d, "loadgen_cpu")[10, ""] if start(d) + 60 <= t <= start(d) + 180))),
                "mean CPU use of the load generator at this step, %")
        add(f"nolog.load.{s}", str(round(100 * float(NRUNS[0]["rate_ops_s"]) / top)), "the rate of E4 in % of it")
    r = next(r for r, _ in steps if r["run_id"] == "paxos-n3-step-r9095")
    add("nolog.cpu.leader", float(r["cpu_leader_pct"]), "logtest-steps/runs.csv, step 9095")
    add("nolog.cpu.follower", float(r["cpu_follower_max_pct"]), "the busier follower")

    p99 = {(c["system"], c["conflict"]): float(c["p99_all_median_us"]) for c in NCELLS}
    add("nolog.p99.factor", math.floor(10 * min(p99["epaxos", k] / p99["paxos", k] for s, k in p99 if s == "paxos")) / 10,
        "e4-nolog/cells.csv, EPaxos / Paxos, the smaller of the two conflict ratios, cut to one decimal")
    e4p = [r for r in NRUNS if r["system"] == "paxos"]
    add("nolog.e4.cpu.leader", st.median(float(r["cpu_leader_pct"]) for r in e4p), f"e4-nolog/runs.csv, {len(e4p)} runs of Paxos")
    add("nolog.e4.cpu.follower", st.median(float(r["cpu_follower_max_pct"]) for r in e4p), "the busier follower")
    assert min(float(r["cpu_leader_pct"]) for r in e4p) > max(float(r["cpu_follower_max_pct"]) for r in e4p)

    KEYS.append("RQ4 — E4 side test on the garbage collection of Paxi, three runs with the log")
    for name, k in (("failed-attempts/epaxos-n3-r100-b1-1", "r7276first"),
                    ("results/epaxos/baseline/size3/epaxos-n3-r100-b1", "r7276"),
                    ("results/epaxos/baseline/size3/epaxos-n3-r75-b1-1", "r5457")):
        d = ARC / "sidetests/logtest-gc/2026-12-28T063112Z" / name
        slow, inside, share, longest = collections_of_node2(d)
        add(f"gc.{k}.slow", str(slow), "seconds 60 on with < 95 % of the offered writes, before the stop")
        add(f"gc.{k}.inside", str(inside), "of these, inside a collection of node 2 longer than 0.5 s")
        add(f"gc.{k}.share", share, "share of the time that such collections cover, %")
        add(f"gc.{k}.longest", longest, "the longest collection of node 2, s")

    KEYS.append("RQ3 — comparability: the harness against the native tools (G3), at the rates of E1")
    diff = {}
    for f in sorted(glob.glob(str(ARC / "g3/2026-12-2[78]T*/g3.tsv"))):
        if Path(f).parent.name < "2026-12-27T23":
            continue
        for r in csv.DictReader(open(f), delimiter="\t"):
            if r["metric"] == "median_ms":
                k = f"g3.{r['system']}.r{r['rate_ops_s']}"
                for c in ("harness", "native", "ratio"):
                    add(f"{k}.{c}", float(r[c]), "/".join(f.split("/")[-3:]))
                add(f"{k}.diff", float(r["harness"]) - float(r["native"]), "harness - native")
                diff[k] = float(r["harness"]) - float(r["native"])
    et, px = base - diff["g3.etcd.r21316"], pax - diff["g3.paxos.r6821"]
    add("e2.flushshare.client", 100 * (et - nof) / (et - px), "the share if the client reads E1 too high and E2a not")


def cometbft_ladder():
    """The step at 931 writes/s that failed with four validators, and the median at one equal rate."""
    KEYS.append("RQ5 — E3, the ladder of CometBFT in the pilot")
    root = ARC / "pilot-step/2026-12-26T171419Z/results/tendermint/baseline/size4"
    d = root / "tendermint-n4-step-r931"
    late, full, blocks = [], [], {}
    t0 = datetime.fromisoformat(json.load(open(d / "manifest.json"))["started_at"][:26] + "+00:00").timestamp()
    for f in (d / "logs").glob("*.log.gz"):
        for ln in gzip.open(f, "rt", errors="replace"):
            t = re.match(r"\w\[(\S+?)\|(\S+?)\]", ln)
            if not t:
                continue
            at = datetime.fromisoformat(f"{t[1]}T{t[2]}+00:00").timestamp() - t0
            if "mempool is full" in ln:
                full.append(at)
            elif "Timed out" in ln and "RoundStepPropose" in ln and at > 0:
                late.append((at, int(re.search(r"height=(\d+)", ln)[1])))
            elif "committed state" in ln:
                h = int(re.search(r"height=(\d+)", ln)[1])
                blocks[h] = min(blocks.get(h, 9e9), at)
    h = Counter(h for _, h in late).most_common()
    first = min(k for k, n in h if n >= 3)          # the first block that three validators did not get in time
    add("tendermint.step.n4.late", str(round(min(t for t, k in late if k == first))), "logs of step 931: first proposal that three validators missed, s after the start")
    add("tendermint.step.n4.lateblock", blocks[first] - blocks[first - 1], "time from the block before to this block, s")
    add("tendermint.step.n4.lag", str(round(min(full) - min(t for t, k in late if k == first))), "from the missed proposal to the full queue, s")
    add("tendermint.step.n4.full", str(round(min(full))), "first 'mempool is full', s after the start")
    four = [ms(r["p50_all"]) for r in RUNS if r["system"] == "tendermint" and r["exp"] == "E1" and float(r["rate_ops_s"]) == 745]
    four.append(ms(json.load(open(root / "tendermint-n4-step-r745/manifest.json"))["p50_all"]))
    assert len(four) == 9
    add("tendermint.r745.n4.range", interval(min(four), max(four)), "p50 at 745 writes/s, eight runs of E1 and the step of the pilot")
    seven = glob.glob(str(ARC / "pilot-step-e3-cmt7/*/results/tendermint/baseline/size7/tendermint-n7-step-r745/manifest.json"))
    add("tendermint.r745.n7", ms(json.load(open(*seven))["p50_all"]), "p50 at 745 writes/s, the step of the pilot, one run")


def collections_of_node2(d):
    m = json.load(open(d / "manifest.json"))
    t0 = datetime.fromisoformat(m["started_at"][:26] + "+00:00").timestamp()
    tp = {int(a): float(b) for a, b in list(csv.reader(open(d / "throughput.csv")))[1:]}
    end = next((k for k in range(60, 180) if all(tp.get(j, 0) < 100 for j in range(k, min(k + 5, 180)))), 180)
    slow = [k for k in range(60, end) if tp.get(k, 0) < .95 * m["rate_ops_s"]]
    p0 = float(re.search(r"^(\S+) \S*paxi\d? start", open(d / "events/10.0.0.12.txt").read(), re.M)[1])
    long = []
    for line in gzip.open(d / "logs/thesis-paxi2.log.gz", "rt", errors="replace"):
        q = re.search(r"gc \d+ @([\d.]+)s \d+%: ([\d.]+)\+([\d.]+)\+([\d.]+) ms clock", line)
        if q and sum(map(float, q.groups()[1:])) > 500:
            a = p0 + float(q[1]) - t0
            long.append((a, a + sum(map(float, q.groups()[1:])) / 1000))
    inside = sum(any(a < k + 1 and b > k for a, b in long) for k in slow)
    share = 100 * sum(max(0, min(b, end) - max(a, 60)) for a, b in long) / (end - 60)
    return len(slow), inside, share, max(b - a for a, b in long if a < end)


# ----------------------------------------------------------------- figures
def figures():
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    A.plt = plt
    plt.rcParams.update({"font.size": 9, "pdf.fonttype": 42})

    def dots(ax, x, ys, s, width=0.5):
        ys = sorted(ys)
        xs = [x + width * ((i % 5) - 2) / 5 for i in range(len(ys))]
        ax.scatter(xs, ys, s=13, marker=A.MARKERS[s], color=A.COLORS[s], linewidths=0, alpha=.8, zorder=3)
        ax.plot([x - .36, x + .36], [st.median(ys)] * 2, color="black", lw=1.3, zorder=4)

    def done(fig, name):
        fig.tight_layout()
        fig.savefig(HERE / name, metadata={"CreationDate": None})
        plt.close(fig)

    # E1: every run
    fig, axes = plt.subplots(1, 2, figsize=(6.3, 3.0))
    for ax, m in zip(axes, ("p50_all", "p99_all")):
        ticks = []
        for i, s in enumerate(NAMES):
            for j, p in enumerate((25, 75, 100)):
                x = i * 4.4 + j * 1.2
                dots(ax, x, [ms(r[m]) for r in RUNS if r["system"] == s and r["exp"] == "E1"
                             and float(r["rate_pct"]) == p], s)
                ticks.append((x, str(p)))
            ax.text(i * 4.4 + 1.2, 1.02, NAMES[s], ha="center", fontsize=7.5, color=A.COLORS[s],
                    weight="bold", transform=ax.get_xaxis_transform())
        ax.set_yscale("log")
        ax.set_xticks([t[0] for t in ticks], [t[1] for t in ticks], fontsize=7, rotation=90)
        ax.set_xlabel("load (% of the highest rate)")
        ax.set_ylabel(("median" if m == "p50_all" else "99th percentile") + " of a run (ms)")
        ax.grid(axis="y", alpha=.3, lw=.5)
    done(fig, "fig-e1-runs.pdf")

    # E3: every run at r_max, with the leader of etcd
    fig, axes = plt.subplots(1, 2, figsize=(6.3, 2.9), gridspec_kw={"width_ratios": [2.4, 1]})
    for i, n in enumerate((3, 5, 7)):
        rs = [r for r in RUNS if r["system"] == "etcd" and r["rate_pct"] in ("100", "100.0") and r["cluster_size"] == str(n)]
        mid = st.median(ms(r["p50_all"]) for r in rs)
        for r in rs:
            b, y = int(r["run_id"][-1]), ms(r["p50_all"])
            x = i * 9.5 + b
            side = -1 if .1 < mid - y < .7 else 1      # below the point when the number would touch the line
            axes[0].scatter([x], [y], s=16, color=A.COLORS["etcd"], linewidths=0, zorder=3)
            axes[0].annotate(str(leader(r["dir"].replace("2026-12-27T223918Z", "2026-12-28T004239Z"))),
                             (x, y), xytext=(0, 4 * side), textcoords="offset points", ha="center",
                             va="baseline" if side > 0 else "top", fontsize=8)
        axes[0].plot([i * 9.5 + .5, i * 9.5 + 8.5], [mid] * 2, color="black", lw=1.2)
        axes[0].text(i * 9.5 + 4.5, 1.02, f"etcd, n = {n}", ha="center", fontsize=8.5, transform=axes[0].get_xaxis_transform())
    axes[0].set_xticks([i * 9.5 + b for i in range(3) for b in range(1, 9)], [str(b) for _ in range(3) for b in range(1, 9)], fontsize=7)
    axes[0].set_ylim(0, 7.4)
    axes[0].set_xlabel("block of the campaign")
    for i, n in enumerate((4, 7)):
        dots(axes[1], i, [ms(r["p50_all"]) for r in RUNS if r["system"] == "tendermint" and r["scenario"] == "baseline"
                          and float(r["rate_pct"]) == 100 and r["cluster_size"] == str(n)], "tendermint")
    axes[1].set_xticks([0, 1], ["n = 4", "n = 7"])
    axes[1].set_xlim(-.6, 1.6)
    axes[1].set_ylim(0, 1700)
    axes[1].text(.5, 1.02, "CometBFT", ha="center", fontsize=8.5, transform=axes[1].transAxes)
    for ax in axes:
        ax.set_ylabel("median of a run (ms)")
        ax.grid(axis="y", alpha=.3, lw=.5)
    done(fig, "fig-e3-runs.pdf")

    # E4: the campaign beside the repeat without the log
    fig, axes = plt.subplots(1, 2, figsize=(6.3, 3.1))
    for ax, m in zip(axes, ("p50_all", "p99_all")):
        ticks = []
        for g, rows in enumerate((RUNS, NRUNS)):
            for i, c in enumerate((0.0, 0.5)):
                for j, s in enumerate(("paxos", "epaxos")):
                    x = g * 5.2 + i * 2.3 + j
                    dots(ax, x, [ms(r[m]) for r in rows if r["exp"] == "E4" and r["system"] == s
                                 and float(r["conflict_ratio"]) == c], s, .7)
                ticks.append((g * 5.2 + i * 2.3 + .5, f"{int(c * 100)} %"))
            ax.text(g * 5.2 + 1.65, 1.02, ("campaign" if g == 0 else "without the log"), ha="center", fontsize=8.5,
                    transform=ax.get_xaxis_transform())
        ax.axvline(4.25, color="#6E6E6E", lw=.6, ls=":")
        ax.set_xticks([t[0] for t in ticks], [t[1] for t in ticks])
        ax.set_xlabel("conflicting writes")
        ax.set_ylabel(("median" if m == "p50_all" else "99th percentile") + " of a run (ms)")
        ax.grid(axis="y", alpha=.3, lw=.5)
    axes[0].set_ylim(0, 1)
    axes[1].set_yscale("log")
    for s in ("paxos", "epaxos"):
        axes[0].scatter([], [], s=16, marker=A.MARKERS[s], color=A.COLORS[s], label=NAMES[s])
    axes[0].legend(frameon=False, fontsize=8, loc="lower right")
    done(fig, "fig-e4-runs.pdf")

    # Two figures of analyse.py itself, with the names that the text uses
    from matplotlib.axes import Axes
    for name in ("plot", "step"):
        old = getattr(Axes, name)

        def new(self, *a, _old=old, **k):
            if "label" in k:
                k["label"] = re.sub(r"^(\w+) n=", lambda q: NAMES.get(q[1], q[1]) + ", n = ", k["label"])
            return _old(self, *a, **k)
        setattr(Axes, name, new)
    tmp = HERE / "tmp"
    A.analyse(CAMP, tmp, include_env=[])
    for f in ("fig-latency-percentiles.pdf", "fig-failover-ecdf.pdf"):
        (tmp / "figures" / f).replace(HERE / f)
    shutil.rmtree(tmp)


def panels():
    """One panel of one dashboard per experiment, from the first valid run of
    its cell in the order of the plan."""
    from PIL import Image
    pics = ARC / "evidence/pictures"
    for out, pic, box in (
            ("graf-e1", "20261227T054746Z_tendermint-n4-r75-b1_cb-cometbft", (704, 704, 1385, 1000)),
            ("graf-e2", "20261227T043429Z_etcd-n3-r75-b1_cb-etcd", (16, 970, 697, 1266)),
            ("graf-e3", "20261227T061438Z_etcd-n7-r100-b1_cb-etcd", (704, 970, 1385, 1266)),
            ("graf-e4", "20261227T041225Z_epaxos-n3-r75-c50-b1-1_cb-paxi-hs", (16, 476, 697, 772)),
            ("graf-e5", "20261227T041929Z_etcd-n3-lk-r50-b1-1_cb-etcd", (704, 362, 1385, 658))):
        Image.open(pics / f"{pic}.png").convert("RGB").crop(box).save(HERE / f"{out}.png", optimize=True)


def register():
    reg = HERE.parents[1] / "data/measurements.tex"
    head, tail = "% >>> PLOT-RESULTS", "% <<< PLOT-RESULTS"
    text = reg.read_text()
    if head in text:
        text = text[:text.index(head)].rstrip("\n") + "\n" + text[text.index(tail):].split("\n", 1)[1]
    lines = ["", head + " (written by figures/results/plot_results.py; analyse.py has no rule for these keys)",
             "%  The files are in the archive under analysis/, sidetests/ and g3/. Latency in ms."]
    for k in KEYS:
        if isinstance(k, str):
            lines += ["% " + "-" * 69, "%  " + k, "% " + "-" * 69]
        else:
            lines.append("\\declaremeasurement{%s}{%s}   %% %s" % k)
    names = [k[0] for k in KEYS if not isinstance(k, str)]
    assert len(names) == len(set(names)), [n for n, c in Counter(names).items() if c > 1]
    reg.write_text(text.rstrip("\n") + "\n" + "\n".join(lines + [tail]) + "\n")


if __name__ == "__main__":
    values()
    cometbft_ladder()
    register()
    panels()
    figures()
