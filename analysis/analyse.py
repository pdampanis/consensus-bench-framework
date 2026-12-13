#!/usr/bin/env python3
"""analyse.py — v2 foundation (F15's in-repo successor; grows into M6.4).

Walks a collected results tree (the harness's CSV/manifest contract),
aggregates per-run rows into per-cell summaries, and writes analysis CSVs.
Statistics per D28: per cell the median with a distribution-free
order-statistic 95 % CI (R = 6 gives [min, max]) and the raw points, a
warning when R < 6, Cliff's delta for every pair of cells that differs in
one factor (two systems pair on rate_pct, else on the absolute rate,
whatever their routing and durability), and Mann-Whitney U with Holm
correction ONLY for the E4 cells (plan exp) of Paxos vs EPaxos (D17), one
Holm family per cell pair; a missing E4 pair is a warning. Failover: an ECDF over all trials (an
unrecovered or censored trial counts as +inf) with its median and p95. Fault runs: the longest
zero-commit gap and the gap count in the measured window.

HONESTY RULES BUILT IN (DATA_ANALYSIS_METHODOLOGY):
 * percentiles are NEVER averaged across runs — per-run percentiles are
   reported as raw points; pooled-distribution numbers come only from merging
   the per-run .hlog histograms, which needs the optional `hdrhistogram`
   package (`pip install hdrhistogram`). Without it this script REFUSES to
   print pooled percentiles rather than fake them.
 * the timed-out share (C3/R4) stands beside the pooled percentiles: the
   share of latency_timedout.hlog in the merged histogram. lat_* is
   committed ops only; lat_all_* merges the timed-out ops, whose values are
   lower bounds. A run without latency_timedout.hlog (older harness) leaves
   the share blank — unknown, never 0.
 * a run enters a figure only if environment=hetzner (`--include-env ENV`
   admits another one; laptop numbers are never thesis data), its status is
   complete, its manifest declares duration, warmup and run_id, its
   validity.json says "valid": true, plan.tsv lists its run_id, it has
   latency.csv, throughput.csv and latency.hlog, and SHA256SUMS lists every
   file read from it with a matching sha256 (plan task 3.1). plan.tsv and
   SHA256SUMS are looked up beside the results tree, then one level up
   (collect_block.sh puts the tree in <archive>/results/).
 * every exclusion is listed with its reason in excluded.csv, never silent
   (the no-silent-outlier-removal rule).
 * a cell is (system, scenario, size, conflict, rate, rate_pct, durability,
   client_routing, warmup, duration, environment): a variant, a different
   run length or another environment is a different cell, never pooled.

Usage:
  python3 analyse.py <results_root> [--out DIR] [--include-env ENV ...]
  python3 analyse.py --selftest        # synthetic tree end-to-end check
"""
from __future__ import annotations

import argparse
import csv
import functools
import hashlib
import itertools
import json
import math
import statistics
import sys
from collections import Counter
from fractions import Fraction
from pathlib import Path

try:   # optional: without it, pooled percentiles are refused, never faked
    from hdrh.histogram import HdrHistogram
except ImportError:
    HdrHistogram = None

ADMITTED_ENV = "hetzner"       # the only thesis environment (plan rule)
MIN_R = 6                      # D20: every base cell runs once in each of 6 blocks
MAX_LATENCY_US = 3_600_000_000 # pooled-histogram range: one hour
PERCENTILES = (("p50", 50.0), ("p95", 95.0), ("p99", 99.0), ("p99_9", 99.9),
               ("max", 100.0))
# environment is identity too: a --include-env run never pools with hetzner.
CELL_KEY = ("system", "scenario", "cluster_size", "conflict_ratio", "rate_ops_s",
            "rate_pct", "durability", "client_routing", "warmup_secs", "duration_secs",
            "environment")
CELL_COLUMNS = ("system", "scenario", "size", "conflict", "rate", "rate_pct",
                "durability", "client_routing", "warmup", "duration", "environment")
# Manifest fields from the outcome classes (03-error-semantics R4/R6), lane
# O's names, passed through to runs.csv; absent = not measured (older
# manifests, HotStuff). Whole run: committed .. omitted_by_schedule (= UNSENT).
# Post-warmup: timed_out_after_warmup, p99_success, p99_all (us; p99_all from
# the merged success + timed-out histogram, a lower bound).
OUTCOME_FIELDS = ("committed", "rejected", "indeterminate", "omitted_by_schedule",
                  "timed_out_after_warmup", "p99_success", "p99_all",
                  "non_committed_rate", "first_cause_rejected",
                  "first_cause_indeterminate", "failover_censored")
# A run's evidence: without any of these it cannot enter a table.
RUN_FILES = ("latency.csv", "throughput.csv", "latency.hlog")
# Every file the analysis reads from a run directory: each must be listed in
# SHA256SUMS with a matching hash (latency_timedout.hlog when present).
SEALED_FILES = ("manifest.json", "validity.json", *RUN_FILES, "latency_timedout.hlog")
# The manifest's all-outcomes per-run percentile, per comparison metric. There
# is no p50_all, so p50 comparisons use latency.csv (success only).
ALL_OUTCOMES = {"p99": "p99_all"}


# ---------------------------------------------------------------- loading


def load_runs(root: Path, include_env, plan_ids, sealed):
    """Yield (run_dict, excluded_reason|None) for every manifest under root.

    plan_ids: run_ids listed in plan.tsv, or None when there is no plan.tsv.
    sealed: resolved paths listed in SHA256SUMS, or None when it is absent.
    """
    admitted = {ADMITTED_ENV, *include_env}
    for manifest in sorted(root.rglob("manifest.json")):
        d = manifest.parent
        try:
            m = json.loads(manifest.read_text())
        except (OSError, json.JSONDecodeError) as e:
            yield {"dir": str(d)}, f"unreadable manifest: {e}"
            continue
        run = {
            "dir": str(d),
            "system": m.get("system"),
            "scenario": m.get("scenario"),
            "cluster_size": m.get("cluster_size"),
            "conflict_ratio": m.get("conflict_ratio", 0.0),
            "rate_ops_s": m.get("rate_ops_s"),
            # The offered load as a % of the system's own r_max (D22); absent
            # in older manifests.
            "rate_pct": m.get("rate_pct"),
            "run_id": m.get("run_id"),
            "environment": m.get("environment"),
            "status": m.get("status"),
            "error_rate": m.get("error_rate"),
            "failover_ms": m.get("failover_ms"),
            "ops_after_warmup": m.get("ops_after_warmup"),
            "duration_secs": m.get("duration_secs"),
            "warmup_secs": m.get("warmup_secs"),
            # Absent in older manifests: then None, its own cell — absence is
            # not the default variant (F54).
            "durability": m.get("durability"),
            "client_routing": m.get("client_routing"),
            **{k: m.get(k) for k in OUTCOME_FIELDS},
        }
        if run["status"] != "complete":
            yield run, f"status={run['status']}"
            continue
        # F54: absence is not permission. A v1 manifest lacking `environment`
        # is not thereby "not local" — and the committed M0 tree, which IS
        # laptop data, sailed straight in on exactly that reading.
        if run["environment"] is None:
            yield run, ("manifest declares no environment — cannot confirm this is not "
                        "laptop data, and laptop numbers are never thesis data")
            continue
        if run["environment"] not in admitted:
            yield run, (f"environment={run['environment']} — only {ADMITTED_ENV} runs are "
                        f"thesis data (--include-env {run['environment']} admits it)")
            continue
        # Same rule for the run window: without duration_secs the drain tail
        # is kept, which understates throughput (measured: 229.9 ops/s
        # reported for a run that achieved 306.5).
        if run["duration_secs"] is None:
            yield run, ("manifest declares no duration_secs — the drain tail cannot be "
                        "trimmed, so the throughput would be understated")
            continue
        if run["warmup_secs"] is None:
            yield run, ("manifest declares no warmup_secs — the warmup cannot be "
                        "trimmed from the measured window")
            continue
        if run["run_id"] is None:
            yield run, "manifest declares no run_id — cannot match it to plan.tsv"
            continue
        # S5.2: the verdict is part of the record. A run nobody validity-checked
        # has not been shown to satisfy §4, so it cannot headline a figure.
        try:
            verdict = read_validity(d)
        except ValueError as e:
            yield run, f"validity.json unreadable: {e}"
            continue
        if verdict is None:
            yield run, "no validity.json — the run was never checked against §4"
            continue
        if verdict.get("valid") is not True:
            failed = [g.get("gate") for g in verdict.get("gates", [])
                      if g.get("state") == "FAIL"]
            yield run, (f"validity.json: invalid (valid={verdict.get('valid')!r}; failed: "
                        + (", ".join(map(str, failed)) or "none") + ")")
            continue
        # 3.1: only what the plan scheduled and the seal covers is thesis
        # data. A stray rerun or a hand-copied directory is neither.
        if plan_ids is None:
            yield run, "no plan.tsv beside the results tree — cannot show the run was planned"
            continue
        if run["run_id"] not in plan_ids:
            yield run, f"run_id {run['run_id']} not in plan.tsv"
            continue
        # The experiment that scheduled the run (E1..E5); E4 cells get the
        # significance test. None when plan.tsv has no exp column.
        run["exp"] = plan_ids[run["run_id"]].get("exp")
        missing = [name for name in RUN_FILES if not (d / name).exists()]
        if missing:
            yield run, "no " + ", ".join(missing) + " — the run's evidence is incomplete"
            continue
        if sealed is None:
            yield run, "no SHA256SUMS beside the results tree — the archive is not sealed"
            continue
        problem = seal_problem(d, sealed)
        if problem:
            yield run, problem
            continue
        run["validity_skipped"] = sum(1 for g in verdict.get("gates", [])
                                      if g.get("state") == "SKIP")
        run["latency_us"] = read_latency(d)
        if not {"p50", "p99"} <= run["latency_us"].keys():
            yield run, "latency.csv has no p50 or no p99 row"
            continue
        run["throughput"] = read_throughput(d, run)
        if not run["throughput"]:
            yield run, "throughput.csv has no second in [warmup, duration)"
            continue
        run["hlog"] = d / "latency.hlog"
        run["hlog_timedout"] = (d / "latency_timedout.hlog"
                                if (d / "latency_timedout.hlog").exists() else None)
        run["committed_n"] = run["timedout_n"] = None
        if HdrHistogram is not None and run["hlog"] and run["hlog_timedout"]:
            run["committed_n"] = merged_hlogs([run["hlog"]]).get_total_count()
            run["timedout_n"] = merged_hlogs([run["hlog_timedout"]]).get_total_count()
        run["timedout_share"] = timed_out([run])[1]
        yield run, None


def find_archive_file(root: Path, name: str):
    """plan.tsv / SHA256SUMS: beside the results tree, else one level up."""
    for d in (root, root.parent):
        if (d / name).is_file():
            return d / name
    return None


def read_plan(root: Path):
    """plan.tsv -> {run_id: row}, or None when there is no plan.tsv. A plan
    without a run_id column is an error, never an empty plan."""
    f = find_archive_file(root, "plan.tsv")
    if f is None:
        return None
    with f.open(newline="") as fh:
        reader = csv.DictReader(fh, delimiter="\t")
        if "run_id" not in (reader.fieldnames or []):
            raise SystemExit(f"error: {f} has no run_id column")
        return {row["run_id"]: row for row in reader}


def read_sealed(root: Path):
    """SHA256SUMS -> {resolved listed path: sha256}, or None when absent.

    Lines are `sha256sum` output: "<hash>  <path>" ("*<path>" in binary
    mode), the path relative to the directory that holds SHA256SUMS.
    """
    f = find_archive_file(root, "SHA256SUMS")
    if f is None:
        return None
    sealed = {}
    for line in f.read_text().splitlines():
        parts = line.split(None, 1)
        if len(parts) == 2:
            sealed[(f.parent / parts[1].lstrip("*")).resolve()] = parts[0].lower()
    return sealed


def seal_problem(run_dir: Path, sealed):
    """None when SHA256SUMS lists every file the analysis reads from run_dir
    with a matching sha256; otherwise the exclusion reason."""
    for name in SEALED_FILES:
        f = run_dir / name
        if not f.exists():
            continue
        listed = sealed.get(f.resolve())
        if listed is None:
            return f"{name} not in SHA256SUMS — not part of the sealed archive"
        if listed != hashlib.sha256(f.read_bytes()).hexdigest():
            return f"{name} sha256 mismatch — changed after the archive was sealed"
    return None


def read_validity(run_dir: Path):
    """validity.json -> dict, or None when the run was never checked.
    Raises ValueError when the file is there but unreadable."""
    f = run_dir / "validity.json"
    if not f.exists():
        return None
    verdict = json.loads(f.read_text())   # JSONDecodeError is a ValueError
    if not isinstance(verdict, dict):
        raise ValueError("not a JSON object")
    return verdict


def read_latency(run_dir: Path):
    """latency.csv -> {metric: value_us}; absent file -> {} (HotStuff runs)."""
    f = run_dir / "latency.csv"
    if not f.exists():
        return {}
    out = {}
    with f.open() as fh:
        for row in csv.DictReader(fh):
            out[row["metric"]] = float(row["value_us"])
    return out


def read_throughput(run_dir: Path, run):
    """Measured-window [warmup, duration) mean ops/s, CoV and zero-commit
    gaps from throughput.csv; {} when absent. A missing second counts as a
    zero-commit second (the harness writes every second, zeros included)."""
    f = run_dir / "throughput.csv"
    if not f.exists():
        return {}
    warmup = run.get("warmup_secs") or 0
    per_sec = {}
    with f.open() as fh:
        for line in fh:
            line = line.strip()
            if line:
                t, ops = line.split(",")
                per_sec[int(t)] = float(ops)
    vals = [per_sec.get(t, 0.0) for t in range(warmup, run["duration_secs"])]
    if not vals:
        return {}
    mean = statistics.fmean(vals)
    cov = (statistics.pstdev(vals) / mean) if mean > 0 else float("inf")
    longest, count = zero_gaps(vals)
    return {"mean_ops_s": mean, "cov": cov, "seconds": len(vals),
            "zero_gap_longest_s": longest, "zero_gap_count": count}


def zero_gaps(series):
    """(longest run of consecutive zero seconds, number of such runs)."""
    longest = count = current = 0
    for v in series:
        current = current + 1 if v == 0 else 0
        count += current == 1
        longest = max(longest, current)
    return longest, count


def merged_hlogs(paths):
    """Merge every interval of the given .hlog files into one histogram."""
    merged = HdrHistogram(1, MAX_LATENCY_US, 3)
    for p in paths:
        for line in p.read_text().splitlines():
            if line and not line.startswith(("#", '"')):
                merged.decode_and_add(line.rsplit(",", 1)[1])
    return merged


def percentile(hist, q):
    """The harness's nearest-rank rule (Java HdrHistogram 2.2.2): the
    max(1, ceil(q * N / 100))-th smallest recorded value, as its bucket's
    highest equivalent value. Python hdrh's get_value_at_percentile rounds
    the rank (int(q * N / 100 + 0.5)) and can land one rank low."""
    rank = max(1, math.ceil(Fraction(str(q)) * hist.get_total_count() / 100))
    seen = 0
    for item in hist.get_recorded_iterator():
        seen += item.count_added_in_this_iter_step
        if seen >= rank:
            return item.value_iterated_to
    return 0


# ---------------------------------------------------------------- stats

def _order_stat(n, alpha=0.05):
    """(j, coverage) of the median CI [x_(j), x_(n+1-j)].

    Coverage = 1 - 2 P(B <= j-1) with B ~ Binomial(n, 1/2); j is the largest
    index whose coverage is still >= 1 - alpha. R = 6 gives j = 1, i.e.
    [min, max] at 96.9 %. R < 6 has no 95 % interval: j = 1 and the lower
    coverage is reported, never hidden.
    """
    def tail(j):
        return sum(math.comb(n, k) for k in range(j)) / 2 ** n
    j = 1
    while j + 1 <= (n + 1) // 2 and 2 * tail(j + 1) <= alpha:
        j += 1
    return j, round(1 - 2 * tail(j), 3)


def median_ci(values):
    """(lo, hi, coverage): the median's distribution-free order-statistic CI."""
    xs = sorted(values)
    j, coverage = _order_stat(len(xs))
    return xs[j - 1], xs[len(xs) - j], coverage


def cliffs_delta(a, b):
    """P(A > B) - P(A < B) over all pairs, in [-1, 1]."""
    gt = sum(x > y for x in a for y in b)
    lt = sum(x < y for x in a for y in b)
    return (gt - lt) / (len(a) * len(b))


@functools.lru_cache(maxsize=None)
def _u_counts(n, m):
    """Orderings of n a's and m b's with U_a = k, for k = 0..n*m (no ties)."""
    if n == 0 or m == 0:
        return (1,)
    a_last = _u_counts(n - 1, m)   # the largest value is an a: it beats all m b's
    b_last = _u_counts(n, m - 1)   # the largest value is a b: it adds nothing
    return tuple((a_last[k - m] if k >= m else 0)
                 + (b_last[k] if k < len(b_last) else 0) for k in range(n * m + 1))


def mann_whitney(a, b):
    """Two-sided Mann-Whitney U of a vs b -> (U_a, p, method).

    Exact null distribution when the pooled values have no ties; otherwise
    the normal approximation with tie and continuity correction.
    """
    n, m = len(a), len(b)
    u = sum((x > y) + 0.5 * (x == y) for x in a for y in b)
    pooled = list(a) + list(b)
    if len(set(pooled)) == len(pooled):
        counts = _u_counts(n, m)
        k, total = int(u), sum(counts)
        lower, upper = sum(counts[:k + 1]) / total, sum(counts[k:]) / total
        return u, min(1.0, 2 * min(lower, upper)), "exact"
    big_n = n + m
    ties = sum(t ** 3 - t for t in Counter(pooled).values())
    var = n * m / 12 * ((big_n + 1) - ties / (big_n * (big_n - 1)))
    if var == 0:
        return u, 1.0, "normal"
    z = max(0.0, abs(u - n * m / 2) - 0.5) / math.sqrt(var)
    return u, math.erfc(z / math.sqrt(2)), "normal"


def sig(x):
    """3 significant figures: p-values and shares are never rounded to 0."""
    return float(f"{x:.3g}")


def timed_out(runs):
    """(timed-out count, its share of the post-warmup outcomes) over runs,
    from the hlog counts. (None, None) when a run lacks them: unknown,
    never 0."""
    if any(r.get("timedout_n") is None for r in runs):
        return None, None
    to = sum(r["timedout_n"] for r in runs)
    total = to + sum(r["committed_n"] for r in runs)
    return to, (sig(to / total) if total else None)


def holm(ps):
    """Holm-Bonferroni adjusted p-values, in the input order."""
    adjusted, running = [0.0] * len(ps), 0.0
    for rank, i in enumerate(sorted(range(len(ps)), key=lambda i: ps[i])):
        running = max(running, min(1.0, (len(ps) - rank) * ps[i]))
        adjusted[i] = running
    return adjusted


def ecdf_quantile(reported, n_total, q):
    """ECDF inverse over n_total trials, the unreported ones counted as +inf:
    the ceil(q * n)-th smallest, or None when that trial never recovered."""
    k = max(1, math.ceil(q * n_total))
    return reported[k - 1] if k <= len(reported) else None


def median_summary(name, values, fmt, unit=""):
    lo, hi, _ = median_ci(values)
    return {f"{name}_median{unit}": round(statistics.median(values), 1),
            f"{name}_ci_lo{unit}": fmt(lo), f"{name}_ci_hi{unit}": fmt(hi),
            f"{name}_points{unit}": "|".join(str(fmt(v)) for v in sorted(values))}


def pooled_latency(runs):
    """Percentiles of the MERGED per-run histograms — never averaged.

    lat_*: committed ops (latency.hlog). lat_all_* only when every run has
    latency_timedout.hlog; otherwise unknown (blank). {} without
    hdrhistogram.
    """
    if HdrHistogram is None:
        return {}
    merged = merged_hlogs([r["hlog"] for r in runs])
    committed = merged.get_total_count()
    row = {f"lat_{m}_us": percentile(merged, q) for m, q in PERCENTILES}
    if all(r["hlog_timedout"] for r in runs):
        merged.add(merged_hlogs([r["hlog_timedout"] for r in runs]))
        row.update({f"lat_all_{m}_us": percentile(merged, q)
                    for m, q in PERCENTILES})
    row["pooled_n"] = committed
    return row


def recovered(fault_runs):
    """Sorted failover times of the trials that recovered. A censored trial
    (failover_censored: no commit within the bound) is not a recovery time:
    like a null one, it counts as +inf in the ECDF."""
    return sorted(r["failover_ms"] for r in fault_runs
                  if r.get("failover_ms") is not None and not r.get("failover_censored"))


def summarize_cell(runs):
    """One results row per cell (D28)."""
    n = len(runs)
    tp = [r["throughput"]["mean_ops_s"] for r in runs if r.get("throughput")]
    p50s = [r["latency_us"]["p50"] for r in runs if r.get("latency_us")]
    p99s = [r["latency_us"]["p99"] for r in runs if r.get("latency_us")]
    # F70's downstream half: a fault run whose failover is null was silently
    # dropped from this list, so an ECDF quietly lost exactly the trials that
    # did not recover — or whose evidence was lost. Count them instead.
    fault_runs = [r for r in runs if r.get("scenario") != "baseline"]
    failovers = recovered(fault_runs)
    censored = sum(1 for r in fault_runs if r.get("failover_censored"))
    # The R < 6 warning and the CI coverage count the values, not the runs.
    k = min(len(tp), len(p50s))
    row = {"n": n, "warning": f"R={k} < {MIN_R}" if k < MIN_R else "",
           "ci_coverage": _order_stat(k)[1]}
    if tp:
        row.update(median_summary("tp", tp, lambda v: round(v, 1)))
    if p50s:
        # Per-run percentiles are RAW POINTS, never averaged (methodology §3).
        row.update(median_summary("p50", p50s, int, "_us"))
        row.update(median_summary("p99_success", p99s, int, "_us"))
    # R4's headline tail: the manifest's all-outcomes p99, when every run has it.
    p99_all = [r.get("p99_all") for r in runs]
    if all(v is not None for v in p99_all):
        row.update(median_summary("p99_all", p99_all, int, "_us"))
    row.update(pooled_latency(runs))
    row["timedout_n"], row["timedout_share"] = timed_out(runs)
    if failovers:
        row["failover_ms_all"] = "|".join(str(int(v)) for v in failovers)
    if fault_runs:
        # Visible, always: "3 of 5 trials reported a failover" is a different
        # claim from "the median failover was X", and F4's ECDF must not be
        # read as the latter when it is the former.
        # A quantile that lands on a trial that never recovered is +inf,
        # printed as "inf", never left blank.
        q50, q95 = (ecdf_quantile(failovers, len(fault_runs), q) for q in (0.5, 0.95))
        row.update(failover_reported_n=len(failovers),
                   failover_censored_n=censored,
                   failover_unreported_n=len(fault_runs) - len(failovers) - censored,
                   failover_median_ms="inf" if q50 is None else q50,
                   failover_p95_ms="inf" if q95 is None else q95)
    return row


FACTORS = ("system", "conflict_ratio", "durability", "client_routing")
MWU_PAIR = {"paxos", "epaxos"}   # D28: the only significance test (E4, D17)
SYSTEM, RATE, RATE_PCT = (CELL_KEY.index(f) for f in ("system", "rate_ops_s", "rate_pct"))
# Fields in which two systems differ BY DESIGN (Paxos enters through one
# node, EPaxos round-robin; each runs at a % of its own r_max): a system
# comparison ignores them.
SYSTEM_SKIP = {CELL_KEY.index(f) for f in ("system", "durability", "client_routing",
                                           "rate_ops_s")}


def pair_samples(ra, rb, metric):
    """Per-run samples of both cells -> (xa, xb, source).

    source "all": the manifest's all-outcomes percentile (ALL_OUTCOMES, R4),
    used only when every run of BOTH cells has it; otherwise "success":
    latency.csv. One comparison never mixes the two.
    """
    field = ALL_OUTCOMES.get(metric)
    if field and all(r.get(field) is not None for r in ra + rb):
        return [r[field] for r in ra], [r[field] for r in rb], "all"
    xa = [r["latency_us"][metric] for r in ra if metric in r.get("latency_us", {})]
    xb = [r["latency_us"][metric] for r in rb if metric in r.get("latency_us", {})]
    return xa, xb, "success"


def compare_cells(cells):
    """Cliff's delta and raw points for every pair of cells that differs in
    exactly one factor. Two systems pair when the rest of the cell key
    matches, with the load matched on rate_pct when both cells carry it
    (else on the absolute rate; `basis` names which); routing, durability
    and the absolute rate may differ and are shown as <field>_a/_b. Other
    factors pair only when every other field is equal. Mann-Whitney U +
    Holm only for Paxos vs EPaxos when both cells hold E4 runs (plan exp);
    the Holm family is that pair's 2 tests. An E4 cell with no partner gets
    a warning row."""
    rows = []
    items = sorted(cells.items(), key=lambda kv: str(kv[0]))
    e4 = {k for k, runs in items if any(r.get("exp") == "E4" for r in runs)}
    paired = set()
    for (ka, ra), (kb, rb) in itertools.combinations(items, 2):
        by_pct = ka[RATE_PCT] is not None and kb[RATE_PCT] is not None
        if ka[SYSTEM] != kb[SYSTEM]:
            i, skip = SYSTEM, SYSTEM_SKIP if by_pct else SYSTEM_SKIP - {RATE}
            if any(x != y for j, (x, y) in enumerate(zip(ka, kb)) if j not in skip):
                continue
        else:
            diff = [j for j, (x, y) in enumerate(zip(ka, kb)) if x != y]
            if len(diff) != 1 or CELL_KEY[diff[0]] not in FACTORS:
                continue
            i = diff[0]
        ident = {}
        for j, col in enumerate(CELL_COLUMNS):
            if j in (i, RATE):
                continue
            if ka[j] == kb[j]:
                ident[col] = ka[j]
            else:
                ident[f"{col}_a"], ident[f"{col}_b"] = ka[j], kb[j]
        test = i == SYSTEM and {ka[i], kb[i]} == MWU_PAIR and ka in e4 and kb in e4
        if test:
            paired |= {ka, kb}
        tested = []
        for metric in ("p50", "p99"):
            xa, xb, source = pair_samples(ra, rb, metric)
            if not xa or not xb:
                continue
            row = {"factor": CELL_COLUMNS[i], "a": ka[i], "b": kb[i],
                   "basis": "rate_pct" if by_pct else "rate",
                   "rate_a": ka[RATE], "rate_b": kb[RATE], **ident,
                   "metric": f"{metric}_us", "source": source,
                   "n_a": len(xa), "n_b": len(xb),
                   "median_a": statistics.median(xa), "median_b": statistics.median(xb),
                   "timedout_share_a": timed_out(ra)[1],
                   "timedout_share_b": timed_out(rb)[1],
                   "cliffs_delta": round(cliffs_delta(xa, xb), 4),
                   "points_a": "|".join(str(int(v)) for v in sorted(xa)),
                   "points_b": "|".join(str(int(v)) for v in sorted(xb))}
            if test:
                u, p, method = mann_whitney(xa, xb)
                row.update(mwu_u=u, mwu_p=p, mwu_method=method)
                tested.append(row)
            rows.append(row)
        for r, adjusted in zip(tested, holm([r["mwu_p"] for r in tested])):
            r["mwu_p"], r["holm_p"] = sig(r["mwu_p"]), sig(adjusted)
    for k in sorted(e4 - paired, key=str):
        if k[SYSTEM] in MWU_PAIR:
            other = (MWU_PAIR - {k[SYSTEM]}).pop()
            rows.append({"factor": "system", "a": k[SYSTEM], "b": other,
                         **{c: v for j, (c, v) in enumerate(zip(CELL_COLUMNS, k))
                            if j != SYSTEM},
                         "warning": f"E4 pair missing: no {other} E4 cell matches this "
                                    f"{k[SYSTEM]} cell, so it has no Mann-Whitney test"})
    return rows


# ---------------------------------------------------------------- main


def analyse(root: Path, out: Path, include_env) -> dict:
    out.mkdir(parents=True, exist_ok=True)
    included, excluded = [], []
    for run, reason in load_runs(root, include_env, read_plan(root), read_sealed(root)):
        (excluded if reason else included).append((run, reason))
    # Two directories that claim one run_id: neither can be shown to be the
    # planned run, so every one of them leaves.
    claims = Counter(r["run_id"] for r, _ in included)
    excluded += [(r, f"duplicate run_id {r['run_id']} — {claims[r['run_id']]} directories "
                     "claim it, so none is trusted") for r, _ in included
                 if claims[r["run_id"]] > 1]
    included = [(r, x) for r, x in included if claims[r["run_id"]] == 1]

    cells = {}
    for run, _ in included:
        key = tuple(run[k] for k in CELL_KEY)
        cells.setdefault(key, []).append(run)

    write_csv(out / "runs.csv",
              [flat_run(r) for r, _ in included])
    write_csv(out / "excluded.csv",
              [{"dir": r.get("dir"), "reason": reason} for r, reason in excluded])
    cell_rows, ecdf_rows, warnings = [], [], []
    for key, runs in sorted(cells.items(), key=lambda kv: str(kv[0])):
        ident = dict(zip(CELL_COLUMNS, key))
        row = {**ident, **summarize_cell(runs)}
        cell_rows.append(row)
        if row["warning"]:
            warnings.append("/".join(str(v) for v in key) + ": " + row["warning"])
        fault_runs = [r for r in runs if r["scenario"] != "baseline"]
        reported = recovered(fault_runs)
        ecdf_rows += [{**ident, "failover_ms": v, "ecdf": round(k / len(fault_runs), 4)}
                      for k, v in enumerate(reported, 1)]
    write_csv(out / "cells.csv", cell_rows)
    write_csv(out / "failover_ecdf.csv", ecdf_rows)
    comps = compare_cells(cells)
    write_csv(out / "comparisons.csv", comps)

    print(f"analysed {len(included)} runs into {len(cell_rows)} cells "
          f"({len(excluded)} excluded — see excluded.csv)")
    for w in warnings:
        print("WARNING:", w)
    for c in comps:
        if c.get("warning"):
            w = "/".join(str(c.get(col)) for col in CELL_COLUMNS if col != "system")
            warnings.append(f"{c['a']}/{w}: {c['warning']}")
            print("WARNING:", warnings[-1], file=sys.stderr)
    if HdrHistogram is None:
        print("NOTE: pooled-histogram percentiles need `pip install hdrhistogram` "
              "(refusing to average per-run percentiles; raw points are in cells.csv)")
    else:
        blank = sum(1 for r in cell_rows if r.get("timedout_share") is None)
        if blank:
            print(f"NOTE: {blank} cell(s) have no pooled timed-out share — a run has no "
                  "latency.hlog or latency_timedout.hlog, so their tail is unknown")
    return {"included": len(included), "excluded": len(excluded),
            "cells": len(cell_rows), "warnings": warnings}


def flat_run(r):
    keep = ["dir", "system", "scenario", "cluster_size", "conflict_ratio",
            "rate_ops_s", "rate_pct", "durability", "client_routing", "warmup_secs",
            "duration_secs", "run_id", "exp", "environment", "error_rate", "failover_ms",
            "ops_after_warmup", "validity_skipped", *OUTCOME_FIELDS]
    row = {k: r.get(k) for k in keep}
    if r.get("throughput"):
        row["tp_mean_ops_s"] = round(r["throughput"]["mean_ops_s"], 1)
        row["tp_cov"] = round(r["throughput"]["cov"], 4)
        if r["scenario"] != "baseline":
            row["zero_gap_longest_s"] = r["throughput"]["zero_gap_longest_s"]
            row["zero_gap_count"] = r["throughput"]["zero_gap_count"]
    for m in ("avg", "p50", "p95", "p99", "max"):
        if r.get("latency_us", {}).get(m) is not None:
            row[f"lat_{m}_us"] = r["latency_us"][m]
    row["timedout_n"], row["timedout_share"] = r.get("timedout_n"), r.get("timedout_share")
    return row


def write_csv(path: Path, rows):
    fields = []
    for row in rows:
        for k in row:
            if k not in fields:
                fields.append(k)
    with path.open("w", newline="") as fh:
        w = csv.DictWriter(fh, fieldnames=fields or ["empty"])
        w.writeheader()
        w.writerows(rows)


# ---------------------------------------------------------------- selftest

def selftest() -> int:
    """Synthetic trees end-to-end: known inputs -> asserted outputs."""
    import tempfile
    with tempfile.TemporaryDirectory() as td:
        selftest_filter(Path(td) / "filter")
        selftest_stats(Path(td) / "stats")
    print("selftest OK — one fixture per exclusion reason, --include-env, the "
          "variant/warmup/duration cell key, the hand-computed median, the "
          "order-statistic CI, Cliff's delta, Mann-Whitney + Holm, the R<6 "
          "warning, the failover ECDF and the zero-commit gaps hold"
          + ("; pooled .hlog percentiles and the timed-out share hold"
             if HdrHistogram else ""))
    return 0


def selftest_filter(td: Path):
    """3.1: a run enters only if hetzner + complete + valid + planned + sealed."""
    root, out = td / "results", td / "out"

    def run(name, **kw):
        d = root / "etcd/baseline/size3" / name
        mk_run(d, **kw)
        return d

    kept = [run("r01", tps=[300, 305, 295], p50=2000),
            run("r02", tps=[310, 300, 290], p50=2100),
            # The variant, the warmup and the duration are cell identity:
            # each run below differs from r01/r02 in one of them only.
            run("r03", tps=[300, 300, 300], p50=2000, durability="no-fsync"),
            run("r04", tps=[300, 300, 300], p50=2000, client_routing="leader"),
            run("r05", tps=[0, 300, 300], p50=2000, warmup=1),
            run("r06", tps=[300, 300, 300, 300], p50=2000)]
    # One fixture per exclusion reason: the substring its reason must carry.
    excluded = {
        "environment=local": run("x01", env="local"),
        # Same identity as r01/r02 except the environment (see --include-env).
        "environment=compose": run("x02", env="compose", tps=[300, 300, 300], p50=2000),
        "status=failed": run("x03", status="failed"),
        # F54: absence is not permission — a manifest that never recorded
        # its environment cannot be shown to be cluster data, and one with no
        # duration keeps its drain tail (measured: 229.9 reported for 306.5).
        "no environment": run("x04", env=None),
        "no duration_secs": run("x05", duration="MISSING"),
        # S5.2: a run nobody checked against §4 cannot headline a figure.
        "never checked": run("x06", validity=None),
        "validity.json: invalid": run("x07", validity="invalid"),
        "not in plan.tsv": run("x08"),
        "not in SHA256SUMS": run("x09"),
        "unreadable manifest": run("x10", manifest_text="{broken"),
        # Review fixes 6 and 8 (F54 again: absence is not permission).
        "validity.json unreadable": run("x11", validity="corrupt"),
        "valid='yes'": run("x12", validity="truthy"),     # only `true` is valid
        "no run_id": run("x13", extra={"run_id": None}),
        "no warmup_secs": run("x14", warmup=None),
        "no latency.csv": run("x15"),
        "no throughput.csv": run("x16"),
        "no latency.hlog": run("x17"),
        "throughput.csv sha256 mismatch": run("x18"),
        "latency.csv not in SHA256SUMS": run("x19"),
    }
    for name, d in (("latency.csv", excluded["no latency.csv"]),
                    ("throughput.csv", excluded["no throughput.csv"]),
                    ("latency.hlog", excluded["no latency.hlog"])):
        (d / name).unlink()
    # Two directories claim one run_id: neither can be trusted.
    dups = [run(name, extra={"run_id": "dup"}) for name in ("d01", "d02")]
    every = kept + list(excluded.values()) + dups
    # collect_block.sh layout: plan.tsv beside the tree, SHA256SUMS one up.
    seal(root, td, plan=[d for d in every if d.name != "x08"] + [Path("dup")],
         sums=[d for d in every if d.name != "x09"])
    # The seal covers every file the analysis reads, not only manifest.json.
    with (excluded["throughput.csv sha256 mismatch"] / "throughput.csv").open("a") as fh:
        fh.write("3,999\n")
    sums = (td / "SHA256SUMS").read_text().splitlines(keepends=True)
    (td / "SHA256SUMS").write_text("".join(
        ln for ln in sums if not ln.rstrip().endswith("x19/latency.csv")))

    stats = analyse(root, out, include_env=[])
    assert (stats["included"], stats["excluded"], stats["cells"]) == (6, 21, 5), stats
    reasons = {r["dir"]: r["reason"] for r in csv.DictReader((out / "excluded.csv").open())}
    for expected, d in excluded.items():
        assert expected in reasons.get(str(d), ""), (expected, reasons.get(str(d)))
    for d in dups:
        assert "duplicate run_id dup" in reasons.get(str(d), ""), reasons
    cells = list(csv.DictReader((out / "cells.csv").open()))
    base = [c for c in cells if c["n"] == "2"]
    assert len(base) == 1, cells
    assert float(base[0]["tp_median"]) == 300.0, base[0]   # hand-computed
    assert {(c["durability"], c["client_routing"], c["warmup"], c["duration"])
            for c in cells} == {("", "", "0", "3"), ("no-fsync", "", "0", "3"),
                                ("", "leader", "0", "3"), ("", "", "1", "3"),
                                ("", "", "0", "4")}, cells
    # Old manifests carry no rate_pct: those cells pair on the absolute rate.
    comps = list(csv.DictReader((out / "comparisons.csv").open()))
    assert {(c["factor"], c["basis"]) for c in comps} == {
        ("durability", "rate"), ("client_routing", "rate")}, comps

    # --include-env admits another environment, and only that one.
    stats = analyse(root, td / "out-compose", include_env=["compose"])
    assert (stats["included"], stats["cells"]) == (7, 6), stats   # its own cell
    cells = list(csv.DictReader((td / "out-compose" / "cells.csv").open()))
    assert {(c["environment"], c["n"]) for c in cells
            if (c["durability"], c["client_routing"], c["warmup"], c["duration"])
            == ("", "", "0", "3")} == {("hetzner", "2"), ("compose", "1")}, cells
    excl = (td / "out-compose" / "excluded.csv").read_text()
    assert "environment=compose" not in excl and "environment=local" in excl, excl

    # No plan.tsv or no SHA256SUMS: nothing is planned or sealed, so nothing enters.
    (root / "plan.tsv").unlink()
    stats = analyse(root, td / "out-noplan", include_env=[])
    assert stats["included"] == 0, stats
    assert "no plan.tsv" in (td / "out-noplan" / "excluded.csv").read_text()
    seal(root, td, plan=every, sums=[])
    (td / "SHA256SUMS").unlink()
    stats = analyse(root, td / "out-nosums", include_env=[])
    assert stats["included"] == 0, stats
    assert "no SHA256SUMS" in (td / "out-nosums" / "excluded.csv").read_text()

    # A plan.tsv without a run_id column is an error, not an empty plan.
    (root / "plan.tsv").write_text("id\tblock\nr01\t1\n")
    try:
        analyse(root, td / "out-badplan", include_env=[])
        raise AssertionError("a plan.tsv without run_id was accepted")
    except SystemExit as e:
        assert "no run_id column" in str(e), e


def selftest_stats(td: Path):
    """3.2 (D28): pooled percentiles, order-statistic CIs, Cliff's delta,
    Mann-Whitney + Holm for Paxos vs EPaxos only, R < 6 warning, failover
    ECDF, zero-commit gaps and the timed-out share. Hand-computed values."""
    # The helpers, on values small enough to check by hand.
    assert median_ci([1, 2, 3, 4, 5, 6]) == (1, 6, 0.969)       # 1 - 2/64
    assert median_ci(list(range(1, 21))) == (6, 15, 0.959)       # 1 - 2*21700/2^20
    assert median_ci([1, 2, 3, 4, 5]) == (1, 5, 0.938)           # no 95 % CI at R=5
    assert cliffs_delta([4, 5, 6], [1, 2, 3]) == 1.0
    assert cliffs_delta([1, 5], [3]) == 0.0
    u, p, method = mann_whitney([7, 8, 9, 10, 11], [1, 2, 3, 4, 5, 6])
    assert (u, round(p, 6), method) == (30, round(2 / 462, 6), "exact"), (u, p, method)
    assert mann_whitney([1, 1, 2], [2, 3, 3])[2] == "normal"     # ties
    assert [round(x, 9) for x in holm([0.01, 0.04, 0.03])] == [0.03, 0.06, 0.06]
    # MWU samples: the all-outcomes per-run percentiles when EVERY run of both
    # cells has them in its manifest, else latency.csv (success only).
    full = [{"latency_us": {"p99": 10.0}, "p99_all": 50}]
    old = [{"latency_us": {"p99": 20.0}, "p99_all": None}]
    assert pair_samples(full, full, "p99") == ([50], [50], "all")
    assert pair_samples(full, old, "p99") == ([10.0], [20.0], "success")
    # The manifest has no p50_all (lane O writes p99_all only): p50 is success.
    full[0]["latency_us"]["p50"] = 5.0
    assert pair_samples(full, full, "p50") == ([5.0], [5.0], "success")

    root, out = td / "results", td / "out"
    every, e4_runs = [], []
    # E4 (plan exp=E4): Paxos enters through one node, EPaxos round-robin,
    # each at 75 % of its own r_max, so routing and the absolute rate differ
    # by design. The pair still forms, on rate_pct.
    px_load = {"rate_ops_s": 300, "rate_pct": 75}
    ep_load = {"rate_ops_s": 360, "rate_pct": 75}
    # Paxos, R=6, skewed: five runs near 1 ms, one with 3 % at 100 ms. Its
    # per-run p99 is 100 ms, so the MEAN of the six p99s is ~17.5 ms, but
    # only 30 of the 6000 pooled samples are slow (0.5 %): the pooled p99 is
    # 1050 us. Each run also timed out 10 ops at 5 s (latency_timedout.hlog).
    for i in range(6):
        lat = [1000 + 10 * i] * 1000 if i < 5 else [1050] * 970 + [100_000] * 30
        d = root / f"paxos/baseline/size3/p{i}"
        mk_run(d, system="paxos", tps=[300, 300, 300], lat_values=lat,
               timedout_values=[5_000_000] * 10, client_routing="single-entry",
               extra={**px_load, "p99_success": pct(lat, 99), "p99_all": 5_000_000})
        every.append(d)
        e4_runs.append(d)
    # EPaxos, R=5 (must warn), slower at p50; an old-style run with no
    # timed-out histogram, so its timed-out share is unknown, not zero.
    for i in range(5):
        d = root / f"epaxos/baseline/size3/e{i}"
        mk_run(d, system="epaxos", tps=[360, 360, 360], lat_values=[2000 + 10 * i] * 1000,
               client_routing="round_robin", extra=ep_load)
        every.append(d)
        e4_runs.append(d)
    # An E1-only EPaxos cell (plan exp=E1) at the same rate_pct: it pairs with
    # Paxos for Cliff's delta, but gets no Mann-Whitney (not an E4 cell).
    for i in range(6):
        d = root / f"epaxos/baseline/size3/r400-{i}"
        mk_run(d, system="epaxos", tps=[400, 400, 400], lat_values=[2500 + 10 * i] * 100,
               client_routing="round_robin", extra={"rate_ops_s": 400, "rate_pct": 75})
        every.append(d)
    # E4 at conflict 50 %: a second Paxos/EPaxos pair, so a second Holm family.
    for i in range(6):
        for system, base, load, routing in (("paxos", 1500, px_load, "single-entry"),
                                            ("epaxos", 3000, ep_load, "round_robin")):
            d = root / f"{system}/baseline/size3/c50/{system}-c50-{i}"
            mk_run(d, system=system, tps=[load["rate_ops_s"]] * 3, client_routing=routing,
                   lat_values=[base + 10 * i] * 100, extra={**load, "conflict_ratio": 0.5})
            every.append(d)
            e4_runs.append(d)
    # An E4 Paxos cell whose EPaxos partner is missing (conflict 10 %): a loud
    # warning row, never a silent gap.
    for i in range(6):
        d = root / f"paxos/baseline/size3/c10/paxos-c10-{i}"
        mk_run(d, system="paxos", tps=[300] * 3, client_routing="single-entry",
               lat_values=[1200 + 10 * i] * 100, extra={**px_load, "conflict_ratio": 0.1})
        every.append(d)
        e4_runs.append(d)
    # etcd leader_kill, 6 trials: one never recovered, one censored at the
    # 5 s bound (its failover_ms is the bound, not a recovery time); two
    # zero-commit gaps (2 s and 1 s) in the measured window.
    for i, fo in enumerate([800, 900, 1000, 1100, 5000, None]):
        d = root / f"etcd/leader_kill/size3/k{i}"
        mk_run(d, scenario="leader_kill", tps=[5, 5, 0, 0, 5, 0, 5], failover=fo,
               extra={"failover_censored": fo == 5000})
        every.append(d)
    seal(root, root, plan=every, sums=every, exp={d.name: "E4" for d in e4_runs})

    stats = analyse(root, out, include_env=[])
    assert (stats["included"], stats["cells"]) == (41, 7), stats
    cells = {(c["system"], c["conflict"], c["rate"]): c
             for c in csv.DictReader((out / "cells.csv").open())}
    px, ep = cells["paxos", "0.0", "300"], cells["epaxos", "0.0", "360"]
    kill = cells["etcd", "0.0", "300"]

    # R4 headline tails: the per-run p99 both ways, success-only from
    # latency.csv and all-outcomes from the manifest's p99_all.
    assert px["p99_success_points_us"] == "1000|1010|1020|1030|1040|100000", px
    assert (px["p99_all_median_us"], px["p99_all_points_us"]) == (
        "5000000.0", "|".join(["5000000"] * 6)), px
    assert ep["p99_all_median_us"] == "" and ep["p99_success_median_us"] != "", ep
    # R < 6 warns, in the table and on the console.
    assert "R=5 < 6" in ep["warning"] and px["warning"] == "", (ep, px)
    assert any("R=5 < 6" in w for w in stats["warnings"]), stats
    # R=6: the order-statistic 95 % CI of the median is [min, max]; raw points kept.
    assert (px["p50_ci_lo_us"], px["p50_ci_hi_us"]) == ("1000", "1050"), px
    assert px["p50_points_us"] == "1000|1010|1020|1030|1040|1050", px
    assert px["ci_coverage"] == "0.969" and float(px["tp_median"]) == 300.0, px

    # Cliff's delta for every one-factor pair. Systems pair on rate_pct,
    # whatever their routing, durability and absolute rate; Mann-Whitney +
    # Holm only for the E4 cells of Paxos vs EPaxos. Holm family = the 2
    # tests (p50, p99) of one pair.
    comps = list(csv.DictReader((out / "comparisons.csv").open()))
    tests = [c for c in comps if c["metric"]]
    sys_p50 = {(c["conflict"], c["rate_a"], c["rate_b"]): c for c in tests
               if c["metric"] == "p50_us" and c["factor"] == "system"}
    assert set(sys_p50) == {("0.0", "360", "300"), ("0.0", "400", "300"),
                            ("0.5", "360", "300")}, comps
    assert {c["basis"] for c in tests} == {"rate_pct"}, comps
    c0 = sys_p50["0.0", "360", "300"]
    assert (c0["a"], c0["b"], c0["source"]) == ("epaxos", "paxos", "success"), c0
    assert (c0["client_routing_a"], c0["client_routing_b"]) == (
        "round_robin", "single-entry"), c0
    assert float(c0["cliffs_delta"]) == 1.0, c0
    # p-values and shares carry 3 significant figures, never rounded to 0.
    assert (c0["mwu_p"], c0["holm_p"]) == ("0.00433", "0.00866"), c0
    assert sig(2 / math.comb(40, 20)) == 1.45e-11
    assert sys_p50["0.0", "400", "300"]["mwu_p"] == "", comps     # not an E4 cell
    # c50: both p = 2/924; Holm over its own 2 tests gives 4/924 (a global
    # family of 4 would give 8/924).
    assert sys_p50["0.5", "360", "300"]["holm_p"] == "0.00433", comps
    # The E4 Paxos cell with no EPaxos partner: a warning row and a warning.
    missing = [c for c in comps if c["warning"]]
    assert [(c["a"], c["conflict"]) for c in missing] == [("paxos", "0.1")], missing
    assert any("E4 pair missing" in w for w in stats["warnings"]), stats

    # Failover: ECDF over all trials; the unrecovered and the censored ones
    # count at +inf, and a censored value is never shown as a recovery time.
    assert (kill["failover_reported_n"], kill["failover_censored_n"],
            kill["failover_unreported_n"]) == ("4", "1", "1"), kill
    assert kill["failover_ms_all"] == "800|900|1000|1100", kill
    assert float(kill["failover_median_ms"]) == 1000.0, kill     # 3rd of 6
    assert kill["failover_p95_ms"] == "inf", kill                # 6th of 6: never recovered
    ecdf = list(csv.DictReader((out / "failover_ecdf.csv").open()))
    assert [(r["failover_ms"], r["ecdf"]) for r in ecdf] == [
        ("800", "0.1667"), ("900", "0.3333"), ("1000", "0.5"), ("1100", "0.6667")], ecdf
    # Zero-commit gaps, for every fault run and only for fault runs.
    runs = list(csv.DictReader((out / "runs.csv").open()))
    for r in runs:
        gaps = (r["zero_gap_longest_s"], r["zero_gap_count"])
        assert gaps == (("2", "2") if r["scenario"] == "leader_kill" else ("", "")), r
    # The manifest's outcome fields (lane O's names) pass through when
    # present; absent ones stay blank ("not measured").
    assert {r["p99_success"] for r in runs if r["system"] == "paxos"} >= {"1000", "100000"}
    assert {"timed_out_after_warmup", "non_committed_rate", "failover_censored"} <= set(runs[0])
    assert "unsent" not in runs[0] and "p50_all" not in runs[0], list(runs[0])
    assert {r["validity_skipped"] for r in runs} == {"0"}, runs   # SKIP gates, per run
    assert {r["failover_censored"] for r in runs if r["scenario"] == "leader_kill"} == {
        "True", "False"}, runs

    if HdrHistogram is None:
        print("NOTE: hdrhistogram not installed — the pooled .hlog and timed-out "
              "share checks were skipped")
        return
    # Pooled percentiles follow the harness's nearest-rank rule (Java
    # HdrHistogram 2.2.2): rank max(1, ceil(q*N/100)). 1060 samples, 11 slow:
    # p99 is the 1050th = a slow one, as the Java side prints (100031).
    write_hlog(td / "boundary.hlog", [1000] * 1049 + [100_000] * 11)
    h = merged_hlogs([td / "boundary.hlog"])
    assert [percentile(h, q) for q in (95, 99, 100)] == [1000, 100031, 100031]
    mean_p99 = statistics.fmean(float(v) for v in px["p99_success_points_us"].split("|"))
    assert float(px["lat_p99_us"]) == 1050.0 and mean_p99 > 17_000, (px, mean_p99)
    assert px["timedout_share"] == str(round(60 / 6060, 4)), px
    assert float(px["lat_all_p99_us"]) > 99_000, px     # the merged tail moves
    assert ep["timedout_share"] == "" and ep["lat_p50_us"] != "", ep
    shares = {(r["timedout_n"], r["timedout_share"]) for r in runs
              if r["system"] == "paxos" and r["conflict_ratio"] == "0.0"}
    assert shares == {("10", "0.0099")}, shares
    # The timed-out count, and the share beside the comparison percentiles.
    assert (px["timedout_n"], ep["timedout_n"]) == ("60", ""), (px, ep)
    assert (c0["timedout_share_a"], c0["timedout_share_b"]) == ("", "0.0099"), c0


def pct(values, q):
    """Nearest-rank percentile of a list (fixture side only)."""
    xs = sorted(values)
    return xs[max(1, math.ceil(q / 100 * len(xs))) - 1]


def write_hlog(path: Path, values):
    """One-interval .hlog in the harness's format (needs hdrhistogram)."""
    h = HdrHistogram(1, MAX_LATENCY_US, 3)
    for v, n in sorted(Counter(values).items()):
        h.record_value(v, n)
    path.write_text("#[Histogram log format version 1.3]\n"
                    '"StartTimestamp","Interval_Length","Interval_Max",'
                    '"Interval_Compressed_Histogram"\n'
                    f"0.000,1.000,{h.get_max_value() / 1000:.3f},{h.encode().decode()}\n")


def seal(root: Path, sums_dir: Path, plan, sums, exp=None):
    """Write plan.tsv (run_id, exp columns) in root and SHA256SUMS in sums_dir."""
    exp = exp or {}
    rows = "".join(f"{d.name}\t1\tetcd\t{exp.get(d.name, 'E1')}\n" for d in plan)
    (root / "plan.tsv").write_text("run_id\tblock\tsystem\texp\n" + rows)
    lines = []
    for d in sums:
        for f in sorted(d.iterdir()):
            digest = hashlib.sha256(f.read_bytes()).hexdigest()
            lines.append(f"{digest}  ./{f.relative_to(sums_dir)}\n")
    (sums_dir / "SHA256SUMS").write_text("".join(lines))


def mk_run(d: Path, system="etcd", env="hetzner", status="complete", tps=(300,),
           p50=1, avg=1, duration=None, validity="valid", scenario="baseline",
           failover=None, warmup=0, durability=None, client_routing=None,
           manifest_text=None, lat_values=None, timedout_values=None, extra=None):
    d.mkdir(parents=True)
    if validity == "corrupt":
        (d / "validity.json").write_text("{broken")
    elif validity is not None:
        (d / "validity.json").write_text(json.dumps({
            "valid": "yes" if validity == "truthy" else validity == "valid",
            "gates": [{"gate": "rate_adherence", "state":
                       "PASS" if validity == "valid" else "FAIL"}]}))
    variant = {k: v for k, v in (("durability", durability),
                                 ("client_routing", client_routing)) if v is not None}
    (d / "manifest.json").write_text(manifest_text or json.dumps({
        "system": system, "scenario": scenario, "cluster_size": 3,
        "conflict_ratio": 0.0, "rate_ops_s": 300, "run_id": d.name,
        "environment": env, "status": status, "error_rate": 0.0,
        "failover_ms": failover, "ops_after_warmup": sum(tps),
        **({} if duration == "MISSING"
           else {"duration_secs": len(tps) if duration is None else duration}),
        "warmup_secs": warmup, **variant, **(extra or {})}))
    (d / "throughput.csv").write_text(
        "".join(f"{i},{v}\n" for i, v in enumerate(tps)))
    if lat_values is not None:
        # latency.csv as the harness writes it, from the same samples as the hlog.
        (d / "latency.csv").write_text("metric,value_us\n" + "".join(
            f"{m},{pct(lat_values, q)}\n" for m, q in
            (("p50", 50), ("p95", 95), ("p99", 99), ("p99_9", 99.9), ("max", 100))))
        if HdrHistogram is not None:
            write_hlog(d / "latency.hlog", lat_values)
            if timedout_values is not None:
                write_hlog(d / "latency_timedout.hlog", timedout_values)
        else:   # never decoded without hdrhistogram; the file must exist
            (d / "latency.hlog").write_text("#stub: hdrhistogram not installed\n")
        return
    (d / "latency.csv").write_text(
        "metric,value_us\n" + f"avg,{avg}\np50,{p50}\np95,{p50 * 2}\n"
        + f"p99,{p50 * 3}\np99_9,{p50 * 4}\nmax,{p50 * 5}\n")
    if HdrHistogram is not None:
        write_hlog(d / "latency.hlog", [p50])
    else:
        (d / "latency.hlog").write_text("#stub: hdrhistogram not installed\n")


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("root", nargs="?", help="collected results tree")
    ap.add_argument("--out", default="analysis-out")
    ap.add_argument("--include-env", action="append", default=[], metavar="ENV",
                    help="also admit runs of this environment, e.g. compose or local "
                         "(NEVER for thesis figures; repeatable)")
    ap.add_argument("--selftest", action="store_true")
    a = ap.parse_args()
    if a.selftest:
        sys.exit(selftest())
    if not a.root:
        ap.error("results_root is required (or use --selftest)")
    analyse(Path(a.root), Path(a.out), a.include_env)


if __name__ == "__main__":
    main()
