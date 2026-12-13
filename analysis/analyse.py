#!/usr/bin/env python3
"""analyse.py — v2 foundation (F15's in-repo successor; grows into M6.4).

Walks a collected results tree (the harness's CSV/manifest contract),
aggregates per-run rows into per-cell summaries, and writes analysis CSVs.
Estimation-first per the methodology: median/IQR + mean with a bootstrap CI
(10,000 resamples, fixed seed); Mann-Whitney/Holm and the eight figures
join later on top of these tables.

HONESTY RULES BUILT IN (DATA_ANALYSIS_METHODOLOGY):
 * percentiles are NEVER averaged across runs — per-run percentiles are
   reported as a spread; pooled-distribution numbers come only from merging
   the per-run .hlog histograms, which needs the optional `hdrhistogram`
   package (`pip install hdrhistogram`). Without it this script REFUSES to
   print pooled percentiles rather than fake them.
 * a run enters a figure only if environment=hetzner (`--include-env ENV`
   admits another one; laptop numbers are never thesis data), its status is
   complete, its validity.json says valid, plan.tsv lists its run_id and
   SHA256SUMS lists its manifest.json (plan task 3.1). plan.tsv and
   SHA256SUMS are looked up beside the results tree, then one level up
   (collect_block.sh puts the tree in <archive>/results/).
 * every exclusion is listed with its reason in excluded.csv, never silent
   (the no-silent-outlier-removal rule).
 * a cell is (system, scenario, size, conflict, rate, durability,
   client_routing, warmup, duration): a variant or a different run length
   is a different cell, never pooled with the default.

Usage:
  python3 analyse.py <results_root> [--out DIR] [--include-env ENV ...]
  python3 analyse.py --selftest        # synthetic tree end-to-end check
"""
from __future__ import annotations

import argparse
import csv
import hashlib
import json
import random
import statistics
import sys
from pathlib import Path

BOOTSTRAP_N = 10_000
SEED = 42


# ---------------------------------------------------------------- loading

ADMITTED_ENV = "hetzner"     # the only thesis environment (plan rule)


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
        # S5.2: the verdict is part of the record. A run nobody validity-checked
        # has not been shown to satisfy §4, so it cannot headline a figure.
        verdict = read_validity(d)
        if verdict is None:
            yield run, "no validity.json — the run was never checked against §4"
            continue
        if not verdict.get("valid", False):
            failed = [g["gate"] for g in verdict.get("gates", [])
                      if g.get("state") == "FAIL"]
            yield run, "validity.json: invalid (" + ", ".join(failed) + ")"
            continue
        # 3.1: only what the plan scheduled and the seal covers is thesis
        # data. A stray rerun or a hand-copied directory is neither.
        if plan_ids is None:
            yield run, "no plan.tsv beside the results tree — cannot show the run was planned"
            continue
        if run["run_id"] not in plan_ids:
            yield run, f"run_id {run['run_id']} not in plan.tsv"
            continue
        if sealed is None:
            yield run, "no SHA256SUMS beside the results tree — the archive is not sealed"
            continue
        if manifest.resolve() not in sealed:
            yield run, "manifest.json not in SHA256SUMS — not part of the sealed archive"
            continue
        run["validity_skipped"] = sum(1 for g in verdict.get("gates", [])
                                      if g.get("state") == "SKIP")
        run["latency_us"] = read_latency(d)
        run["throughput"] = read_throughput(d, run)
        yield run, None


def find_archive_file(root: Path, name: str):
    """plan.tsv / SHA256SUMS: beside the results tree, else one level up."""
    for d in (root, root.parent):
        if (d / name).is_file():
            return d / name
    return None


def read_plan(root: Path):
    """plan.tsv -> set of run_ids, or None when there is no plan.tsv."""
    f = find_archive_file(root, "plan.tsv")
    if f is None:
        return None
    with f.open(newline="") as fh:
        return {row.get("run_id") for row in csv.DictReader(fh, delimiter="\t")}


def read_sealed(root: Path):
    """SHA256SUMS -> set of resolved listed paths, or None when absent.

    Lines are `sha256sum` output: "<hash>  <path>" ("*<path>" in binary
    mode), the path relative to the directory that holds SHA256SUMS.
    """
    f = find_archive_file(root, "SHA256SUMS")
    if f is None:
        return None
    sealed = set()
    for line in f.read_text().splitlines():
        parts = line.split(None, 1)
        if len(parts) == 2:
            sealed.add((f.parent / parts[1].lstrip("*")).resolve())
    return sealed


def read_validity(run_dir: Path):
    """validity.json -> dict, or None when the run was never checked."""
    f = run_dir / "validity.json"
    if not f.exists():
        return None
    try:
        return json.loads(f.read_text())
    except (OSError, json.JSONDecodeError):
        return None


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
    """Post-warmup mean ops/s + CoV from throughput.csv; {} when absent."""
    f = run_dir / "throughput.csv"
    if not f.exists():
        return {}
    warmup = run.get("warmup_secs") or 0
    duration = run.get("duration_secs")
    vals = []
    with f.open() as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            t, ops = line.split(",")
            t = int(t)
            if t >= warmup and (duration is None or t < duration):
                vals.append(float(ops))
    if not vals:
        return {}
    mean = statistics.fmean(vals)
    cov = (statistics.pstdev(vals) / mean) if mean > 0 else float("inf")
    return {"mean_ops_s": mean, "cov": cov, "seconds": len(vals)}


# ---------------------------------------------------------------- stats

def bootstrap_ci(values, rng=None, n=BOOTSTRAP_N):
    """95% bootstrap CI of the mean. n<2 -> the honest (v, v) degenerate CI."""
    if len(values) == 1:
        return values[0], values[0]
    rng = rng or random.Random(SEED)
    means = sorted(
        statistics.fmean(rng.choices(values, k=len(values))) for _ in range(n))
    return means[int(0.025 * n)], means[int(0.975 * n)]


def summarize_cell(runs):
    """One results row per cell; percentiles reported as a per-run spread."""
    tp = [r["throughput"]["mean_ops_s"] for r in runs if r.get("throughput")]
    lat_mean = [r["latency_us"]["avg"] for r in runs if r.get("latency_us")]
    p50s = [r["latency_us"]["p50"] for r in runs if r.get("latency_us")]
    p99s = [r["latency_us"]["p99"] for r in runs if r.get("latency_us")]
    # F70's downstream half: a fault run whose failover is null was silently
    # dropped from this list, so an ECDF quietly lost exactly the trials that
    # did not recover — or whose evidence was lost. Count them instead.
    fault_runs = [r for r in runs if r.get("scenario") != "baseline"]
    failovers = [r["failover_ms"] for r in fault_runs if r.get("failover_ms") is not None]
    unreported = len(fault_runs) - len(failovers)
    row = {"n": len(runs)}
    if tp:
        lo, hi = bootstrap_ci(tp)
        row.update(tp_mean=round(statistics.fmean(tp), 1),
                   tp_median=round(statistics.median(tp), 1),
                   tp_ci_lo=round(lo, 1), tp_ci_hi=round(hi, 1))
    if lat_mean:
        lo, hi = bootstrap_ci(lat_mean)
        row.update(lat_mean_us=round(statistics.fmean(lat_mean), 1),
                   lat_mean_ci_lo=round(lo, 1), lat_mean_ci_hi=round(hi, 1))
    if p50s:
        # A SPREAD, deliberately not an average (methodology §3).
        row.update(p50_spread_us="|".join(str(int(v)) for v in sorted(p50s)),
                   p99_spread_us="|".join(str(int(v)) for v in sorted(p99s)))
    if failovers:
        row.update(failover_ms_all="|".join(str(int(v)) for v in sorted(failovers)),
                   failover_median_ms=statistics.median(failovers))
    if fault_runs:
        # Visible, always: "3 of 5 trials reported a failover" is a different
        # claim from "the median failover was X", and F4's ECDF must not be
        # read as the latter when it is the former.
        row.update(failover_reported_n=len(failovers),
                   failover_unreported_n=unreported)
    return row


# ---------------------------------------------------------------- main

CELL_KEY = ("system", "scenario", "cluster_size", "conflict_ratio", "rate_ops_s",
            "durability", "client_routing", "warmup_secs", "duration_secs")
CELL_COLUMNS = ("system", "scenario", "size", "conflict", "rate",
                "durability", "client_routing", "warmup", "duration")


def analyse(root: Path, out: Path, include_env) -> dict:
    out.mkdir(parents=True, exist_ok=True)
    included, excluded = [], []
    for run, reason in load_runs(root, include_env, read_plan(root), read_sealed(root)):
        (excluded if reason else included).append((run, reason))

    cells = {}
    for run, _ in included:
        key = tuple(run[k] for k in CELL_KEY)
        cells.setdefault(key, []).append(run)

    write_csv(out / "runs.csv",
              [flat_run(r) for r, _ in included])
    write_csv(out / "excluded.csv",
              [{"dir": r.get("dir"), "reason": reason} for r, reason in excluded])
    cell_rows = []
    for key, runs in sorted(cells.items(), key=lambda kv: str(kv[0])):
        row = dict(zip(CELL_COLUMNS, key))
        row.update(summarize_cell(runs))
        cell_rows.append(row)
    write_csv(out / "cells.csv", cell_rows)

    print(f"analysed {len(included)} runs into {len(cell_rows)} cells "
          f"({len(excluded)} excluded — see excluded.csv)")
    print("NOTE: pooled-histogram percentiles need `pip install hdrhistogram` "
          "(refusing to average per-run percentiles; spreads are in cells.csv)")
    return {"included": len(included), "excluded": len(excluded),
            "cells": len(cell_rows)}


def flat_run(r):
    keep = ["dir", "system", "scenario", "cluster_size", "conflict_ratio",
            "rate_ops_s", "durability", "client_routing", "warmup_secs",
            "duration_secs", "run_id", "environment", "error_rate", "failover_ms",
            "ops_after_warmup"]
    row = {k: r.get(k) for k in keep}
    if r.get("throughput"):
        row["tp_mean_ops_s"] = round(r["throughput"]["mean_ops_s"], 1)
        row["tp_cov"] = round(r["throughput"]["cov"], 4)
    for m in ("avg", "p50", "p95", "p99", "max"):
        if r.get("latency_us", {}).get(m) is not None:
            row[f"lat_{m}_us"] = r["latency_us"][m]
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
        selftest_filter(Path(td))
    print("selftest OK — one fixture per exclusion reason, --include-env, the "
          "variant/warmup/duration cell key, and the hand-computed median hold")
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
        "environment=compose": run("x02", env="compose"),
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
    }
    every = kept + list(excluded.values())
    # collect_block.sh layout: plan.tsv beside the tree, SHA256SUMS one up.
    seal(root, td, plan=[d for d in every if d.name != "x08"],
         sums=[d for d in every if d.name != "x09"])

    stats = analyse(root, out, include_env=[])
    assert (stats["included"], stats["excluded"], stats["cells"]) == (6, 10, 5), stats
    reasons = {r["dir"]: r["reason"] for r in csv.DictReader((out / "excluded.csv").open())}
    for expected, d in excluded.items():
        assert expected in reasons.get(str(d), ""), (expected, reasons.get(str(d)))
    cells = list(csv.DictReader((out / "cells.csv").open()))
    base = [c for c in cells if c["n"] == "2"]
    assert len(base) == 1, cells
    assert float(base[0]["tp_median"]) == 300.0, base[0]   # hand-computed
    assert {(c["durability"], c["client_routing"], c["warmup"], c["duration"])
            for c in cells} == {("", "", "0", "3"), ("no-fsync", "", "0", "3"),
                                ("", "leader", "0", "3"), ("", "", "1", "3"),
                                ("", "", "0", "4")}, cells

    # --include-env admits another environment, and only that one.
    stats = analyse(root, td / "out-compose", include_env=["compose"])
    assert stats["included"] == 7, stats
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


def seal(root: Path, sums_dir: Path, plan, sums):
    """Write plan.tsv (run_id column) in root and SHA256SUMS in sums_dir."""
    rows = "".join(f"{d.name}\t1\tetcd\n" for d in plan)
    (root / "plan.tsv").write_text("run_id\tblock\tsystem\n" + rows)
    lines = []
    for d in sums:
        for f in sorted(d.iterdir()):
            digest = hashlib.sha256(f.read_bytes()).hexdigest()
            lines.append(f"{digest}  ./{f.relative_to(sums_dir)}\n")
    (sums_dir / "SHA256SUMS").write_text("".join(lines))


def mk_run(d: Path, system="etcd", env="hetzner", status="complete", tps=(300,),
           p50=1, avg=1, duration=None, validity="valid", scenario="baseline",
           failover=None, warmup=0, durability=None, client_routing=None,
           manifest_text=None):
    d.mkdir(parents=True)
    if validity is not None:
        (d / "validity.json").write_text(json.dumps({
            "valid": validity == "valid",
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
        "warmup_secs": warmup, **variant}))
    (d / "throughput.csv").write_text(
        "".join(f"{i},{v}\n" for i, v in enumerate(tps)))
    (d / "latency.csv").write_text(
        "metric,value_us\n" + f"avg,{avg}\np50,{p50}\np95,{p50 * 2}\n"
        + f"p99,{p50 * 3}\np99_9,{p50 * 4}\nmax,{p50 * 5}\n")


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
