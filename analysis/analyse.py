#!/usr/bin/env python3
"""analyse.py — v2 foundation (F15's in-repo successor; grows into M6.4).

Walks a collected results tree (the harness's CSV/manifest contract),
aggregates per-run rows into per-cell summaries, and writes analysis CSVs.
Statistics per D28: per cell the median with a distribution-free
order-statistic 95 % CI (R = 6 to 8 gives [min, max]) and the raw points, a
warning when R < 6, Cliff's delta for every pair of cells that differs in
one factor (two systems pair at equal tolerated faults f, within E1 and
E3 on rate_pct at every load level and within E4 on the absolute rate,
whatever their routing, durability, size and run length; E2's variants
pair with E1's cell), and Mann-Whitney U with Holm correction ONLY for the E4
cells of Paxos vs EPaxos (D17), one Holm family per cell pair; a missing
E4 pair is a warning. Failover: an ECDF over all decided trials (an
unrecovered or censored trial counts as +inf) with its median (and its order-statistic CI) and p95. Fault runs: the
longest zero-commit gap, the gap count and the commits after the mark, by
the rules below.

FAULT-RUN RULES (how the texts of PREDICTIONS.md are read; s is the whole
second that contains the fault mark, the return of the kill command, so
no time from the mark includes the lag, kill_to_mark_ms of runs.csv):
 * never recovered (recovery): no write commits later than 5 s after the
   mark, up to the end of the run, drain tail included, whatever
   failover_ms and the censored flag say. Commits within the 5 s can have
   been in flight at the kill. Undecided: the files do not show on which
   side of the limit the last commits fall; such a trial is in no failover
   value and no gap, and not in the minimum number of trials. Censored: a
   recovery whose failover_ms the client's full window set.
 * a gap is a run of whole seconds without a commit; k s stand for a stall
   of more than k and less than k + 2 s. A gap that ends before the second
   of the kill (the docker kill event, fault_second; the mark can come
   seconds later) is not a gap of the fault (listed apart); one that
   reaches it counts whole.
 * a gap still open when the load ends closes at the first later second
   with a commit; it is a lower bound (censored) only when none follows.
 * later than 5 s after the mark (late_commit): the commits of second s + 6
   on, or a failover_ms above 5000. Second s + 5 contains mark + 5 s: commits
   in it alone leave the trial undecided, never read as "no commit", unless
   failover_ms places the only one before the limit.
 * too few valid trials: a limit on a median is Not testable, but one trial
   that refutes an "any valid trial ..." threshold still does; the warning
   names both facts (lost_runs, counterexamples).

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
 * a run enters a figure only if environment=aws (`--include-env ENV`
   admits another one; laptop numbers are never thesis data), its status is
   complete, its manifest declares duration, warmup and run_id, its
   validity.json says "valid": true, plan.tsv lists its run_id, it has
   latency.csv, throughput.csv and latency.hlog, and SHA256SUMS lists every
   file read from it with a matching sha256 (plan task 3.1). plan.tsv and
   SHA256SUMS are looked up beside the results tree, then one level up
   (scripts/collect.sh puts the tree in <archive>/results/). One exception,
   registered in PREDICTIONS.md 1.1: a fault trial that never recovered and
   whose only failed gate is fault_ground_truth enters the failover values
   of its cell, and nothing else (recovery_doubt). It is named in runs.csv,
   in the cell's warning and in the source of each failover value.
 * every exclusion is listed with its reason in excluded.csv, never silent
   (the no-silent-outlier-removal rule).
 * a cell is (system, scenario, size, conflict, rate, rate_pct, durability,
   client_routing, warmup, duration, environment, exp): a variant, a
   different run length, another environment or another experiment is a
   different cell, never pooled.

CPU-normalized throughput (plan 3.4, a supporting metric): ops/s per
aggregate CPU % of the cluster's consensus nodes, from metrics/node_cpu.csv
and the node names in events/; unknown, never partial, when either is short.

Prediction metrics (review M5): per-node CPU, with the Paxos leader (node 1)
against the busier follower (H-CFT-1a); the share of the etcd-Paxos gap
that the flush explains, with an interval from the three order-statistic
CIs (H-CFT-2b); the CometBFT mean block interval from the chain height
(H-BFT-1). Not computed: how the CometBFT failover time depends on the
stopped validator's place in the proposer rotation (H-BFT-3), because the
proposer at the kill is not recorded.

Thesis outputs (plan 3.3): PDF figures in <out>/figures (needs matplotlib),
and --write-meas FILE rewrites, in place, every key of
thesis/data/measurements.tex that has an analysis rule: a key it computes
gets its value, a key it cannot compute is reset to \\pendingmeasurement (a
value typed by hand is overwritten); refuses --include-env and a tree
with no included run; needs hdrhistogram; reasons in meas.csv.

Capacity (H1): with --rates (default: <results_root>/rates.json when it
exists), the pilot's rates.json gives r_max per system and size
(capacity.csv, capacity_pairs.csv): a capacity difference is claimed only
at one ladder step or more. The campaign's r_max cells show
that r_max held (in a valid run >= 99 % of the planned ops commit on
schedule and the backlog does not grow); they never compare capacities.

Usage:
  python3 analyse.py <results_root> [--out DIR] [--include-env ENV ...]
                     [--rates rates.json]
                     [--write-meas thesis/data/measurements.tex]
  python3 analyse.py --selftest        # synthetic tree end-to-end check
"""
from __future__ import annotations

import argparse
import csv
import functools
import hashlib
import ipaddress
import itertools
import json
import math
import re
import statistics
import sys
from collections import Counter
from datetime import datetime, timezone
from fractions import Fraction
from pathlib import Path

try:   # optional: without it, pooled percentiles are refused, never faked
    from hdrh.histogram import HdrHistogram
except ImportError:
    HdrHistogram = None
try:   # optional: without it, the PDF figures are skipped with a note
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
except ImportError:
    plt = None

# Every file the analysis writes into --out. A run deletes them first, so a
# table or a figure of an earlier run never looks new.
OUTPUTS = ("runs.csv", "excluded.csv", "cells.csv", "failover_ecdf.csv", "comparisons.csv",
           "capacity.csv", "capacity_pairs.csv", "meas.csv",
           *(f"figures/fig-{name}.pdf" for name in (
               "saturation", "failover-ecdf", "e4-conflict", "tput-latency",
               "latency-percentiles")))
ADMITTED_ENV = "aws"           # the only thesis environment (plan rule; D54)
MIN_R = 6                      # D56: a base cell needs 6 valid runs of its 8
MAX_LATENCY_US = 3_600_000_000 # pooled-histogram range: one hour
PERCENTILES = (("p50", 50.0), ("p95", 95.0), ("p99", 99.0), ("p99_9", 99.9),
               ("max", 100.0))
# environment is identity too: a --include-env run never pools with aws.
# So is the experiment (plan.tsv's exp): E4's runs at Paxos's E1 rate share
# E1's configuration, but the two experiments are never pooled.
CELL_KEY = ("system", "scenario", "cluster_size", "conflict_ratio", "rate_ops_s",
            "rate_pct", "durability", "client_routing", "warmup_secs", "duration_secs",
            "environment", "exp")
CELL_COLUMNS = ("system", "scenario", "size", "conflict", "rate", "rate_pct",
                "durability", "client_routing", "warmup", "duration", "environment", "exp")
# Manifest fields from the outcome classes (03-error-semantics R4/R6), lane
# O's names, passed through to runs.csv; absent = not measured (older
# manifests, HotStuff). Whole run: committed .. omitted_by_schedule (= UNSENT).
# Post-warmup: timed_out_after_warmup, p99_success, p50_all, p99_all (us; the
# _all values from the merged success + timed-out histogram, lower bounds).
OUTCOME_FIELDS = ("committed", "rejected", "indeterminate", "omitted_by_schedule",
                  "timed_out_after_warmup", "p99_success", "p50_all", "p99_all",
                  "non_committed_rate", "first_cause_rejected",
                  "first_cause_indeterminate", "failover_censored")
# What ran: the runs of one cell must agree on all three (build_mix).
BUILD_FIELDS = ("harness_version", "image", "config_hash")
# A run's evidence: without any of these it cannot enter a table.
RUN_FILES = ("latency.csv", "throughput.csv", "latency.hlog")
# Every file the analysis reads from a run directory: each must be listed in
# SHA256SUMS with a matching hash (latency_timedout.hlog, node_cpu.csv and
# outcomes.csv when present; seal_problem adds the events/*.txt whose names it reads).
SEALED_FILES = ("manifest.json", "validity.json", *RUN_FILES, "latency_timedout.hlog",
                "metrics/node_cpu.csv", "metrics/cmt_height.csv", "outcomes.csv")
# The manifest's all-outcomes per-run percentile, per comparison metric; a
# manifest without it falls back to the run's two merged .hlog files.
ALL_OUTCOMES = {"p50": "p50_all", "p99": "p99_all"}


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
            if not isinstance(m, dict):
                raise ValueError("not a JSON object")
        except (OSError, ValueError) as e:            # JSONDecodeError is a ValueError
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
            "started_at": m.get("started_at"),
            "environment": m.get("environment"),
            "status": m.get("status"),
            "error_rate": m.get("error_rate"),
            "failover_ms": m.get("failover_ms"),
            "failover_absent": "failover_ms" not in m,          # not the same as null
            # ms from the engine's origin, the origin of the per-second buckets
            "fault_injected_at_ms": m.get("fault_injected_at_ms"),
            "fault_at_secs": m.get("fault_at_secs"),        # the planned fault time
            "ops_after_warmup": m.get("ops_after_warmup"),
            "duration_secs": m.get("duration_secs"),
            "warmup_secs": m.get("warmup_secs"),
            # Absent in older manifests: then None, its own cell — absence is
            # not the default variant (F54).
            "durability": m.get("durability"),
            "client_routing": m.get("client_routing"),
            # {node: fingerprint} of the testbed record the harness read
            # (node_facts.tsv); ties that record to the run (env keys).
            "hw_fingerprint_record": m.get("hw_fingerprint_record"),
            **{k: m.get(k) for k in (*BUILD_FIELDS, *OUTCOME_FIELDS)},
        }
        # The experiment that scheduled the run (E1..E5). A cell that two
        # experiments share holds runs of both (gen_plan.py labels each run
        # with the one experiment that asked for it). None when plan.tsv has
        # no exp column or no such run.
        planned = (plan_ids or {}).get(run["run_id"], {})
        run["exp"] = planned.get("exp")
        if run["scenario"] != "baseline":
            run["docker_events"] = read_events(d)
            run["kill_event_ms"] = kill_event_ms(run)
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
            failed = failed_gates(verdict)
            reason = (f"validity.json: invalid (valid={verdict.get('valid')!r}; failed: "
                      + (", ".join(failed) or "none") + ")")
            if (run["scenario"] == "baseline" or verdict.get("valid") is not False
                    or failed != [FAULT_GATE]):
                yield run, reason
                continue
            # PREDICTIONS.md 1.1: a trial that never recovered can fail this
            # gate for that reason alone. The checks below still apply to it.
            why = recovery_doubt(d, run, planned.get("target"))
            if why:
                yield run, f"{reason}; {NOT_COUNTED} (PREDICTIONS.md 1.1): {why}"
                continue
            run["failover_only"] = (f"failed only {FAULT_GATE}; no commit later than 5 s after the mark, and the "
                                    "target container died: a trial that never recovered "
                                    "(PREDICTIONS.md 1.1), in the failover values only")
        # 3.1: only what the plan scheduled and the seal covers is thesis
        # data. A stray rerun or a hand-copied directory is neither.
        if plan_ids is None:
            yield run, "no plan.tsv beside the results tree — cannot show the run was planned"
            continue
        if run["run_id"] not in plan_ids:
            yield run, f"run_id {run['run_id']} not in plan.tsv"
            continue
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
        run["post_mark"] = read_post_mark(d, run) if run["scenario"] != "baseline" else {}
        if not run["throughput"]:
            yield run, "throughput.csv has no second in [warmup, duration)"
            continue
        # 3.4, a supporting metric: ops/s per aggregate CPU % (None = unknown);
        # H-CFT-1a: every node's CPU %, and the leader where it is known.
        run["cpu_node_pct"] = read_node_cpu(d, run)
        run["cpu_agg_pct"] = sum(run["cpu_node_pct"].values()) if run["cpu_node_pct"] else None
        run["cpu_leader_host"], run["cpu_leader_basis"] = cpu_leader(
            run, d, run["cpu_node_pct"] or {})
        run["block_interval_ms"] = read_block_interval(d, run)    # H-BFT-1, CometBFT
        run["tpcpu"] = (run["throughput"]["mean_ops_s"] / run["cpu_agg_pct"]
                        if run["cpu_agg_pct"] else None)
        run["hlog"] = d / "latency.hlog"
        run["hlog_timedout"] = (d / "latency_timedout.hlog"
                                if (d / "latency_timedout.hlog").exists() else None)
        run["committed_n"] = run["timedout_n"] = None
        run["lat_all_us"] = {}     # the run's all-outcomes percentiles, from its hlogs
        if HdrHistogram is not None and run["hlog_timedout"]:
            merged, timed = merged_hlogs([run["hlog"]]), merged_hlogs([run["hlog_timedout"]])
            run["committed_n"], run["timedout_n"] = (merged.get_total_count(),
                                                     timed.get_total_count())
            if run["timedout_n"]:
                run["timedout_min_us"] = timed.get_min_value()
            merged.add(timed)
            if merged.get_total_count():
                run["lat_all_us"] = {m: percentile(merged, q) for m, q in PERCENTILES
                                     if m in ALL_OUTCOMES}
        run["timedout_share"] = timed_out([run])[1]
        yield run, None


FAULT_GATE = "fault_ground_truth"


def failed_gates(verdict):
    """The names of the gates that failed in a validity.json."""
    return [str(g.get("gate")) for g in verdict.get("gates", []) if g.get("state") == "FAIL"]


NOT_COUNTED = "not counted as never recovered"


def recovery_doubt(run_dir: Path, run, target):
    """PREDICTIONS.md 1.1: a fault run whose only failed gate is
    fault_ground_truth is a trial that never recovered when no write commits
    later than 5 s after the mark (late_commit, from outcomes.csv) and the
    docker events show that the target node's container died. "" when both
    hold, else the one that does not.
    target: the plan's node number (CometBFT), or "leader" (etcd: the node
    that the harness found to lead, which only the docker kill event
    names)."""
    if run["fault_injected_at_ms"] is None:
        return "no fault mark"
    if not (run_dir / "outcomes.csv").exists():
        return "no outcomes.csv to confirm it"
    late = late_commit({**run, "post_mark": read_post_mark(run_dir, run)})
    if late is not False:
        return ("a write commits later than 5 s after the mark" if late else
                "undecided: the files do not place the last commits before or after mark + 5 s")
    killed, died = ([name for _, name, action in run["docker_events"] if action == what]
                    for what in ("kill", "die"))
    if (target or "").isdigit():
        found = any(CONTAINER_NODE.findall(name) == [target] for name in died)
    else:
        found = bool(killed) and killed[0] in died
    return "" if found else "no die event of the target node"


def excluded_trial(run, reason):
    """(entry of cells.csv's excluded_fault_runs, whether the run shows no
    recovery) for an excluded fault run with a fault mark: its failed gates,
    its failover_ms, why 1.1 does not count it, and what its docker events
    show."""
    d = Path(run["dir"])
    try:
        gates = failed_gates(read_validity(d) or {})
    except ValueError:
        gates = []
    try:
        late = late_commit({**run, "post_mark": read_post_mark(d, run)})
    except (ValueError, KeyError, TypeError):         # an excluded run's file can be broken
        late = None
    first = run["failover_ms"]
    why = reason.split(f"{NOT_COUNTED} (PREDICTIONS.md 1.1): ")[1:]
    ends = [f"{name} {action}" for _, name, action in run["docker_events"]
            if action in ("kill", "die")]
    entry = (f"{run['run_id']} (" + (f"failed gates: {', '.join(gates)}" if gates else reason) + "; "
             + ("no failover_ms" if first is None else f"failover_ms {first}")
             + {True: "", False: "" if first is None else ", no commit later than 5 s after the mark",
                None: ", a commit later than 5 s after the mark is not shown"}[late]
             + (f"; {NOT_COUNTED}: {why[0]}" if why else "")
             + "; docker events: " + (", ".join(ends) or "no kill, no die") + ")")
    return entry, first is None or late is not True


def gate_trials(fault_runs):
    """The warning that names the trials that recovery_doubt let in; "" for none."""
    ids = [r["run_id"] for r in fault_runs if r.get("failover_only")]
    return (f"{len(ids)} trial{'s' * (len(ids) != 1)} that failed only {FAULT_GATE} "
            f"count{'s' * (len(ids) == 1)} as never recovered: {', '.join(ids)}" if ids else "")


def no_recovery_shown(entries):
    """The warning that names a cell's excluded fault runs with no recovery
    after the kill, of excluded_trial's entries; "" for none."""
    silent = [entry for entry, unrecovered in entries if unrecovered]
    return "excluded, no recovery shown: " + ", ".join(silent) if silent else ""


def unrun_planned(root: Path, plan, runs):
    """review B-R7 M3: (stand-in run, reason) for each plan.tsv run_id that
    no manifest.json under root accounts for: a run that never completed
    (killed, or skipped once its retry budget was spent). A run directory is
    named after its run_id, so a manifest accounts for a row by either."""
    seen = {r.get("run_id") for r in runs} | {Path(r["dir"]).name for r in runs}
    found = []
    for rid in plan:
        if rid in seen:
            continue
        dirs = sorted(str(d) for d in root.rglob(rid) if d.is_dir())
        if dirs:
            found.append(({"dir": ";".join(dirs), "run_id": rid},
                          f"{rid}: planned, no manifest.json: the run never completed"
                          " (see journal.jsonl)"))
        else:
            found.append(({"dir": "", "run_id": rid},
                          f"{rid}: no run directory: planned but never completed"
                          " (see journal.jsonl)"))
    return found


# plan.tsv columns that make a cell (CELL_KEY's, as the plan names them); the
# others (run_id, seed, block, position, window, fault_at, target) differ
# between the replicates of one cell or follow from these.
PLAN_CELL = ("exp", "system", "size", "scenario", "rate_pct", "rate_ops_s", "conflict",
             "durability", "routing", "warmup", "duration")


def unanalysed_planned_cells(plan, analysed_ids):
    """review B-R7 M3: a warning for each planned cell none of whose runs was
    analysed (all excluded, or never completed): n=0 is not a cell row."""
    cols = [c for c in PLAN_CELL if c in next(iter(plan.values()), {})]
    cells = {}
    for rid, row in plan.items():
        cells.setdefault(tuple(row[c] for c in cols), []).append(rid)
    return [f"planned cell {'/'.join(f'{c}={v}' for c, v in zip(cols, key))}: no analysed "
            f"run ({len(ids)} planned: {', '.join(ids)}; see excluded.csv)"
            for key, ids in cells.items() if not any(i in analysed_ids for i in ids)]


def planned_n(plan, runs):
    """How many runs plan.tsv schedules for the cell of these analysed runs;
    None when the plan has not every cell column."""
    def cell(row):
        return tuple(row.get(c) for c in PLAN_CELL)
    mine = {cell(plan[r["run_id"]]) for r in runs}
    if any(None in key for key in mine):
        return None
    return sum(cell(row) in mine for row in plan.values())


# PREDICTIONS.md 1.1: with fewer valid E5 trials a limit on a median is "Not
# testable" (20 of 30, the cut-order minimum; Paxos 3 of 3, for H-CFT-1b).
MIN_TRIALS = {"etcd": 20, "tendermint": 20, "paxos": 3}


def lost_runs(n, planned, system, fault):
    """The warning of a cell with n analysed runs of `planned` (None =
    unknown) when some are missing, or when a fault cell is under its
    registered minimum of valid trials; else ""."""
    least = MIN_TRIALS.get(system, 0) if fault else 0
    if n >= least and (planned is None or n >= planned):
        return ""
    return (f"n={n}" + ("" if planned is None else f" of {planned} planned")
            + (" trials" if fault else " runs")
            + (f", under the minimum of {least}: "
               + ("" if system == "paxos" else "a limit on the median is ")
               + "Not testable (PREDICTIONS.md 1.1)" if n < least else ""))


def counterexamples(system, fault_runs):
    """What single trials of a cell decide (PREDICTIONS.md 1.1). One trial
    refutes an "any valid trial ..." threshold, also under the minimum: in
    etcd and CometBFT one that never recovered (H-CFT-3, H-BFT-3), in Paxos
    one that commits later than 5 s after the mark (H-CFT-1b). The text names
    each of them. An undecided trial does not refute and is not one of the
    minimum. "" when there is nothing to say."""
    n, least = len(fault_runs), MIN_TRIALS.get(system)
    if least is None:
        return ""
    ends = [recovery(r) for r in fault_runs]
    undecided = ends.count("undecided")
    if system == "paxos":
        hits, what = [r for r in fault_runs if late_commit(r)], "commit later than 5 s after the mark"
        about, fails = " for H-CFT-1 (b)", "Not testable, unless another trial refutes it"
        undecided = 0 if hits else undecided         # the part is refuted
    else:
        hits, what = [r for r, end in zip(fault_runs, ends) if end == "never"], "never recovered"
        about, fails = "", "a limit on the median is Not testable (PREDICTIONS.md 1.1)"
    return "; ".join(
        [f"{len(hits)} of {n} trials {what}: enough to refute (PREDICTIONS.md 1.1): "
         + ", ".join(sorted(r["run_id"] for r in hits))] * bool(hits)
        + [f"{undecided} of {n} trials undecided{about}: n={n - undecided} decided"
           + (f", under the minimum of {least}: {fails}" if n - undecided < least else "")]
        * bool(undecided))


def build_mix(runs):
    """The warning of a cell whose runs come from more than one harness
    version, image or configuration (config_hash); "" when they agree. The
    runs are still pooled: whether the change matters is the author's
    call, and runs.csv names each run's build."""
    mixes = []
    for field in BUILD_FIELDS:
        seen = Counter(r.get(field) for r in runs)
        if len(seen) > 1:
            mixes.append(f"mixed {field}: " + ", ".join(
                f"{'not recorded' if v is None else v} ({n} runs)" for v, n in seen.most_common()))
    return "; ".join(mixes)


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
    events = (f"events/{f.name}" for f in sorted((run_dir / "events").glob("*.txt")))
    for name in (*SEALED_FILES, *events):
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
    zero-commit second (the harness writes every second, zeros included).
    In a fault run only the gaps that reach the second of the kill count
    as gaps of the fault (fault_second, split_gaps); the others are kept
    apart."""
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
    gaps, censored = zero_gaps(per_sec, warmup, run["duration_secs"])
    before, gaps = split_gaps(gaps, fault_second(run))
    return {"mean_ops_s": mean, "cov": cov, "seconds": len(vals),
            "zero_gaps_s": gaps, "zero_gap_longest_s": max((n for _, n in gaps), default=0),
            "zero_gap_count": len(gaps), "zero_gap_censored": censored,
            "zero_gaps_premark_s": before}


def read_events(run_dir: Path):
    """[(Unix second, container, action)] in time order: the docker events
    of the run's window, one "<second> <container> <action>" line each in
    events/<host>.txt (RemoteLogs.dockerEvents). Other lines are skipped."""
    found = []
    for f in sorted((run_dir / "events").glob("*.txt")):
        for line in f.read_text(errors="replace").splitlines():
            parts = line.split()
            if len(parts) >= 3 and parts[0].isdigit():
                found.append((int(parts[0]), parts[1], parts[2]))
    return sorted(found, key=lambda event: event[0])     # one second: in the file's order


def kill_event_ms(run):
    """The first docker kill event of a fault run in ms from its start, or
    None without one. The event has whole seconds, so the kill came at this
    time or less than 1 s after it."""
    start = run_start(run)
    kills = [t for t, _, action in run["docker_events"] if action == "kill"]
    if start is None or not kills:
        return None
    return round(1000 * (kills[0] - start - float("0" + run["started_at"][19:-1])))


def fault_second(run):
    """The whole second from which the gaps of a fault run count; None for a
    steady run. fault_injected_at_ms is not it: the mark is taken when
    docker kill RETURNS, up to 3.8 s after the kill in the rehearsals, and a
    stall can start and end in between. So: the second of the docker kill
    event, never before the planned fault time (the event has whole
    seconds, so it can read up to 1 s early) and never after the mark's
    second. Without the event (no events/ file, or no kill in it) the
    planned fault time stands in: it is the earlier of the two, so it can
    add a stall from just before the kill but hides none. Without that too,
    only the mark is left, which can hide a stall. kill_doubt warns about
    both."""
    mark = run.get("fault_injected_at_ms")
    if mark is None:
        return None
    kill = run.get("kill_event_ms")
    known = [s for s in (run.get("fault_at_secs"), None if kill is None else kill // 1000)
             if s is not None]
    return min(mark // 1000, max(known, default=mark // 1000))


def kill_doubt(fault_runs):
    """The warning of a fault cell whose runs have no docker kill event, with
    what stands in for it in each (fault_second); "" when all have one."""
    blind = [r for r in fault_runs if r.get("kill_event_ms") is None]
    return "no docker kill event: " + ", ".join(
        f"{r['run_id']} (gaps from "
        + ("the mark: a stall that ended before it is not counted)"
           if r.get("fault_at_secs") is None else "fault_at_secs)") for r in blind) if blind else ""


def failover_doubt(fault_runs):
    """The warning of a fault cell that names each trial whose failover_ms
    cannot be read as it stands; "" when all can. Absent: the manifest does
    not say. Null although commits follow the mark: the two files contradict
    each other. Set, but with commits only within 5 s of the mark: never
    recovered (recovery). Undecided: in no failover value and no gap."""
    ends = [(r["run_id"], recovery(r), r) for r in fault_runs]
    kinds = (("failover_ms absent from the manifest, read as never recovered",
              [i for i, end, r in ends if r.get("failover_absent") and end == "never"]),
             ("failover_ms null although writes commit after the mark",
              [i for i, _, r in ends if r.get("failover_ms") is None
               and r.get("post_mark", {}).get("post_mark_committed")]),
             ("commits only within 5 s of the mark, counted as never recovered",
              [i for i, end, r in ends if r.get("failover_ms") is not None and end == "never"]),
             ("undecided, in no failover value and no gap",
              [i for i, end, _ in ends if end == "undecided"]))
    return "; ".join(f"{what}: {', '.join(ids)}" for what, ids in kinds if ids)


WRITE_BOUND_S = 5      # the client's per-write bound (R3); the limit after the mark (1.1)


def read_post_mark(run_dir: Path, run):
    """E5: the outcome classes of a fault run after the fault mark, from
    outcomes.csv (completion seconds, t_off,committed,rejected,indeterminate)
    to the end of the file, drain tail included. The file has whole seconds
    and the mark falls inside one, s = mark // 1000, so:
      * rejected, indeterminate: from second s on, the complement of R7's
        pre-mark window [warmup, s): the kill ends the writes in flight in
        its own second;
      * mark_second_committed: the commits of second s, which can be from
        before or after the mark; post_mark_committed: those of second s + 1
        on, which are all after it;
      * post_5s_second_committed: the commits of second s + 5, which
        contains mark + 5 s, so they can be on either side of it;
        post_5s_committed: those of second s + 6 on, which are all more than
        5 s after the mark (H-CFT-1b).
    The mark is the return of docker kill, so the commits between the kill
    and the mark are in no column here, and mark + 5 s is later than kill +
    5 s by the lag (kill_to_mark_ms in runs.csv).
    {} (unknown, never 0) without outcomes.csv or a mark."""
    f, mark = run_dir / "outcomes.csv", run.get("fault_injected_at_ms")
    if not f.exists() or not isinstance(mark, (int, float)):
        return {}
    second = mark // 1000
    late = second + WRITE_BOUND_S
    n = Counter()
    with f.open(newline="") as fh:
        for row in csv.DictReader(fh):
            t, committed = int(row["t_off"]), int(row["committed"])
            if t < second:
                continue
            n.update(post_mark_rejected=int(row["rejected"]),
                     post_mark_indeterminate=int(row["indeterminate"]))
            n["mark_second_committed" if t == second else "post_mark_committed"] += committed
            if t >= late:
                n["post_5s_second_committed" if t == late else "post_5s_committed"] += committed
    return {k: n[k] for k in ("mark_second_committed", "post_mark_committed",
                              "post_5s_second_committed", "post_5s_committed",
                              "post_mark_rejected", "post_mark_indeterminate")}


def late_commit(run):
    """Whether the run commits a write more than 5 s after the mark
    (PREDICTIONS.md 1.1 and H-CFT-1b). True: a commit in a second that lies wholly after mark + 5 s, or
    a failover_ms (the first commit after the mark, exact to the ms) above
    5000. False, which counts as no recovery, also when writes commit within
    the 5 s (they can have been in flight at the kill): failover_ms is null,
    or no commit from the second that contains mark + 5 s on, or one in that
    second that failover_ms places before the limit, because it is the first
    commit after the mark. None, undecided and never read as False: other
    commits in that second (also against a null failover_ms), or no
    outcomes.csv (with a null failover_ms: only when the manifest does not
    have the key, because the harness writes null for "no commit")."""
    first, post = run.get("failover_ms"), run.get("post_mark") or {}
    if post.get("post_5s_committed") or (first or 0) > 1000 * WRITE_BOUND_S:
        return True
    if first is None:
        no_evidence = run.get("failover_absent") and not post
        return None if no_evidence or post.get("post_5s_second_committed") else False
    if not post:
        return None
    mark = run.get("fault_injected_at_ms", 0)
    placed = (post["post_5s_second_committed"] == 1 and first < 1000 * WRITE_BOUND_S
              and (mark + first) // 1000 == mark // 1000 + WRITE_BOUND_S)
    return False if placed or not post["post_5s_second_committed"] else None


# metrics/node_cpu.csv: a busy fraction per node every CPU_STEP s, each a
# rate over the CPU_RATE_WINDOW s before it (observability/export_queries.txt).
CPU_STEP, CPU_RATE_WINDOW, CPU_COVERAGE = 5, 30, 0.8


def run_start(run):
    """The run's start in whole Unix seconds (as the harness counts its
    measured window), from the manifest's started_at (java.time.Instant,
    always UTC); None when it is absent or malformed."""
    stamp = run.get("started_at") or ""
    if not re.fullmatch(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(\.\d+)?Z", stamp):
        return None
    return int(datetime.strptime(stamp[:19], "%Y-%m-%dT%H:%M:%S")
               .replace(tzinfo=timezone.utc).timestamp())


def read_block_interval(run_dir: Path, run):
    """H-BFT-1's mechanism: the mean CometBFT block interval over the
    measured window [start + warmup, start + duration], in ms, from
    metrics/cmt_height.csv (cometbft_consensus_height every 5 s), which
    every archive has. The exported cmt_block_intvl is empty in archives
    exported before w/smoke 2.5-16 (17 Dec): block_interval_seconds is a
    histogram, and the query then named its base, which has no samples;
    since then it reads rate(_sum) / rate(_count).
    Per series (one node of one chain): the blocks between its first and
    last sample in the window over their time span; the run's value is
    the median over the series that cover the window to within one step
    at both ends and grew (a stale series of an old chain does not).
    The resolution is one block at each end of the window. None, never a
    guess, for another system, a fault run or no such series."""
    f = run_dir / "metrics" / "cmt_height.csv"
    start = run_start(run)
    if (run.get("system") != "tendermint" or run.get("scenario") != "baseline"
            or not f.exists() or start is None):
        return None
    lo, hi = start + run["warmup_secs"], start + run["duration_secs"]
    series = {}
    with f.open(newline="") as fh:
        for row in csv.DictReader(fh):
            if lo <= int(row["t_unix"]) <= hi:
                series.setdefault(row["series"], []).append((int(row["t_unix"]),
                                                             float(row["value"])))
    intervals = []
    for samples in series.values():
        (t0, h0), (t1, h1) = min(samples), max(samples)
        if t0 - lo <= CPU_STEP and hi - t1 <= CPU_STEP and h1 > h0:
            intervals.append(1000 * (t1 - t0) / (h1 - h0))
    return statistics.median(intervals) if intervals else None


def read_node_cpu(run_dir: Path, run):
    """{host: CPU %} of the cluster's consensus nodes, from
    metrics/node_cpu.csv: per node the mean busy fraction (averaged over
    the node's own vCPUs, so 100 % = one whole node), in %. 3.4's
    aggregate is their sum; H-CFT-1a compares the leader with the others.
    Only samples whose 30 s rate window lies wholly in the measured window
    count: t in [start + warmup + 30, start + duration]. The cluster's nodes
    are the hosts of events/<host>.txt: RemoteRunner writes one per SUT
    node, and the host is the node's private IP, which is Prometheus's
    instance <ip>:9100. None, never a guess, when there is no CSV, events/
    does not name cluster_size hosts, or a node has under 80 % of the
    window's expected samples (one per 5 s step)."""
    f = run_dir / "metrics" / "node_cpu.csv"
    hosts = {p.stem for p in (run_dir / "events").glob("*.txt")}
    start = run_start(run)
    if not f.exists() or len(hosts) != run["cluster_size"] or start is None:
        return None
    lo, hi = start + run["warmup_secs"] + CPU_RATE_WINDOW, start + run["duration_secs"]
    if hi < lo:
        return None
    expected = (hi - lo) // CPU_STEP + 1
    busy = {h: [] for h in hosts}
    with f.open(newline="") as fh:
        for row in csv.DictReader(fh):
            labels = dict(kv.split("=", 1) for kv in row["series"].split() if "=" in kv)
            host = labels.get("instance", "").rsplit(":", 1)[0]
            if host in busy and lo <= int(row["t_unix"]) <= hi:
                busy[host].append(float(row["value"]))
    if any(len(v) < CPU_COVERAGE * expected for v in busy.values()):
        return None
    nodes = {h: 100 * statistics.fmean(v) for h, v in busy.items()}
    return nodes if all(math.isfinite(v) for v in nodes.values()) else None


def leader_cpu(run):
    """(leader CPU %, busier follower CPU %) of a run whose leader is known."""
    nodes = run["cpu_node_pct"]
    host = run["cpu_leader_host"]
    return nodes[host], max(v for h, v in nodes.items() if h != host)


CONTAINER_NODE = re.compile(r"\bthesis-[a-z_]+?(\d+)\b")   # thesis-paxi1 -> node 1


def node_order(hosts):
    """The hosts in node order (node k = the k-th lowest private IP), or
    None when a host is not an IP address."""
    try:
        return sorted(hosts, key=ipaddress.ip_address)
    except ValueError:
        return None


def cpu_leader(run, run_dir: Path, hosts):
    """(leader host, basis) of a steady run when the archive identifies its
    leader, else (None, why). Paxos: node 1, since endpoint 0 takes every
    write and the readiness probe write to node 1 makes it the leader
    (PaxiDriver F24; D33). Node k is the k-th lowest private IP
    (infra/main.tf: node k = 10.0.0.(10 + k); Inventory reads PRIVATE_NODE1..
    in that order). A container name in events/ (thesis-paxi<k>) that
    contradicts that order leaves the leader unknown. etcd's leader is
    exported since 17 Dec (metrics/etcd_is_leader.csv, 71fd245), but not
    read here: no prediction is about its CPU. EPaxos has none; CometBFT's
    proposer rotates every height."""
    if run.get("system") != "paxos":
        return None, {"epaxos": "leaderless", "tendermint": "proposer rotates",
                      "etcd": "leader in metrics/etcd_is_leader.csv, which is not read"}.get(
            run.get("system"), "leader not recorded (manifest, metrics)")
    if run.get("scenario") != "baseline":
        return None, "fault run"
    order = node_order(hosts)
    if order is None:
        return None, "a node host is not an IP address"
    for rank, host in enumerate(order, 1):
        f = run_dir / "events" / f"{host}.txt"
        named = {int(k) for k in CONTAINER_NODE.findall(f.read_text())} if f.exists() else set()
        if named - {rank}:
            return None, f"events/{host}.txt names node {sorted(named)}, not node {rank}"
    return (order[0], "node 1, the lowest private IP (D33)") if order else (None, "no nodes")


def zero_gaps(per_sec, lo, hi):
    """([(first second, length)] of every run of consecutive zero-commit
    seconds that starts in [lo, hi), in time order, censored). A gap still
    open at hi, the end of the load, ends at the first later second with a
    commit: writes sent before hi are still in flight in the drain tail, so
    the tail shows when the system commits again. Censored: no commit
    follows, so the last gap (and the longest) is only a lower bound, its
    length up to hi."""
    gaps, start = [], None
    for t in range(lo, hi):
        if per_sec.get(t, 0) == 0:
            start = t if start is None else start
        elif start is not None:
            gaps.append((start, t - start))
            start = None
    if start is None:
        return gaps, False
    end = min((t for t, ops in per_sec.items() if t >= hi and ops > 0), default=None)
    gaps.append((start, (hi if end is None else end) - start))
    return gaps, end is None


def split_gaps(gaps, second):
    """(gaps before the fault, gaps of the fault). H-BFT-3 and H-CFT-1b are
    about the time after the kill, so a gap whose last second is before
    `second`, the second of the kill (fault_second), is not a gap of the
    fault. A gap that reaches it is, and it keeps its whole length. None (a
    steady run): nothing is left out."""
    if second is None:
        return [], gaps
    return ([(s, n) for s, n in gaps if s + n - 1 < second],
            [(s, n) for s, n in gaps if s + n - 1 >= second])


def censored_order_stat(obs, k):
    """(value, exact) of the k-th smallest of [(observed, censored)]. A
    censored trial's true value is >= its observed one, so the k-th smallest
    observed value is a lower bound, and exact only when k trials that are
    not censored lie at or below it."""
    v = sorted(o for o, _ in obs)[k - 1]
    return v, sum(1 for o, c in obs if not c and o <= v) >= k


# The gaps count whole seconds without a commit. The last commit before a gap
# of k s and the first one after it lie more than k s and less than k + 2 s
# apart (k = 0: less than 2 s), so the longest gap can be below failover_ms,
# which is exact to the ms.
GAP_RESOLUTION = "k s is a stall of k to k + 2 s"
GAP_LOWER_BOUND = ">=k s, a stall of more than k s"      # no commit follows the gap


def gap_below_failover(run):
    """Whether the run's longest gap reads shorter than its failover time."""
    return (run.get("failover_ms") or 0) > 1000 * run["throughput"]["zero_gap_longest_s"]


def gap_note(run):
    """runs.csv's note beside the longest gap: the stall it stands for."""
    k = run["throughput"]["zero_gap_longest_s"]
    return ("whole seconds: a stall of " + (f"more than {k} s" if run["throughput"][
        "zero_gap_censored"] else f"{k} to {k + 2} s")
            + ("; below failover_ms" if gap_below_failover(run) else ""))


def gap_summary(fault_runs):
    """The longest zero-commit gap of the fault over trials (split_gaps: no
    gap from before the kill): the lower median (the
    ceil(n/2)-th, failover's ECDF rule), its order-statistic 95 % CI when R
    allows one, the raw points and the censored count. A value that is only
    a lower bound is marked '>='. zero_gap_note gives the resolution
    (GAP_RESOLUTION, GAP_LOWER_BOUND) and how many trials have a longest gap below their
    failover_ms. H-BFT-3 compares its 7.5 s with the counted seconds
    (PREDICTIONS.md, H-BFT-3, "Resolution"): 7 s is within, 8 s is not."""
    obs = [(r["throughput"]["zero_gap_longest_s"], r["throughput"]["zero_gap_censored"])
           for r in fault_runs if r.get("throughput")]
    if not obs:
        return {}

    def show(k):
        v, exact = censored_order_stat(obs, k)
        return str(v) if exact else f">={v}"
    n = len(obs)
    j, coverage = _order_stat(n)
    ok = coverage >= 0.95
    below = sum(gap_below_failover(r) for r in fault_runs if r.get("throughput"))
    # The whole distribution: every gap of every trial (CometBFT stalls at
    # each turn of the dead proposer, not once); a censored last gap is >=.
    every = sorted((g, censored and k == len(gaps) - 1)
                   for gaps, censored in ((r["throughput"]["zero_gaps_s"],
                                           r["throughput"]["zero_gap_censored"])
                                          for r in fault_runs if r.get("throughput"))
                   for k, (_, g) in enumerate(gaps))
    return {"zero_gap_median_s": show(math.ceil(n / 2)),
            "zero_gap_ci_lo_s": show(j) if ok else "",
            "zero_gap_ci_hi_s": show(n - j + 1) if ok else "",
            "zero_gap_points_s": "|".join(f">={o}" if c else str(o) for o, c in sorted(obs)),
            "zero_gap_censored_n": sum(c for _, c in obs),
            "zero_gap_note": "whole seconds: " + "; ".join(
                [GAP_RESOLUTION] * any(not c for _, c in obs)
                + [GAP_LOWER_BOUND] * any(c for _, c in obs)) + (
                f"; the longest gap is below failover_ms in {below} of {n} trials"
                if below else ""),
            "zero_gaps_all_s": "|".join(f">={g}" if c else str(g) for g, c in every),
            "zero_gaps_all_n": len(every)}


def merged_hlogs(paths):
    """Merge every interval of the given .hlog files into one histogram. An
    empty one is skipped: hdrh's add() reads its minimum as 0 and would set
    the merged minimum (timedout_min_us) to 0."""
    merged = HdrHistogram(1, MAX_LATENCY_US, 3)
    for p in paths:
        for line in p.read_text().splitlines():
            if line and not line.startswith(("#", '"')):
                interval = HdrHistogram.decode(line.rsplit(",", 1)[1])
                if interval.get_total_count():
                    merged.add(interval)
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
    index whose coverage is still >= 1 - alpha. R = 6 to 8 gives j = 1, i.e.
    [min, max] at 96.9 to 99.2 %. R < 6 has no 95 % interval: j = 1 and the lower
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


def flush_share(a, b, c):
    """H-CFT-2b: the share, in %, of the gap between cell a (etcd, flush on)
    and cell c (Paxos) that cell b (etcd without the flush) closes:
    (med a - med b) / (med a - med c), on the per-run values. Its interval
    takes the extremes of the share when each median moves within its own
    order-statistic CI: a's median is in both gaps, with one value at a
    time, and the share is monotone in each median, so the extremes are at
    the 8 corners of the three CIs. The three CIs hold at once with probability at
    least 1 - sum(1 - coverage) (Bonferroni: 90.625 % at R = 6, so it is
    not a 95 % interval; 0, never negative, when the runs are too few for
    the bound to say anything). Returns (share, lo, hi, joint coverage); lo and
    hi are None when the CI of the gap a - c reaches 0, where the share is
    unbounded. Pending when med a <= med c: there is no gap to explain."""
    meds = [statistics.median(x) for x in (a, b, c)]
    cis = [median_ci(x)[:2] for x in (a, b, c)]
    if meds[0] - meds[2] <= 0:
        raise Pending("the etcd median is not above the Paxos median: no gap to explain")
    share = 100 * (meds[0] - meds[1]) / (meds[0] - meds[2])
    (la, ha), (lb, hb), (lc, hc) = cis
    cov = max(0.0, 1 - sum(1 - exact_coverage(len(x)) for x in (a, b, c)))
    if la - hc <= 0:
        return share, None, None, cov
    corners = [100 * (x - y) / (x - z) for x in (la, ha) for y in (lb, hb) for z in (lc, hc)]
    return share, min(corners), max(corners), cov


def exact_coverage(n):
    """The unrounded coverage of _order_stat's interval for n values."""
    j, _ = _order_stat(n)
    return 1 - 2 * sum(math.comb(n, k) for k in range(j)) / 2 ** n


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


def failover_ci(reported, n_total):
    """(lo, hi, coverage) of the median failover time over n_total trials,
    by _order_stat, the unreported ones counted as +inf (an end that lands on
    one is None); None when no 95 % interval exists (fewer than 6 trials)."""
    j, coverage = _order_stat(n_total)
    if coverage < 0.95:
        return None
    lo, hi = (reported[k - 1] if k <= len(reported) else None
              for k in (j, n_total - j + 1))
    return lo, hi, coverage


def median_summary(name, values, fmt, unit="", median_fmt=lambda v: round(v, 1)):
    if not values:       # a fault cell that has failover_only trials alone
        return {}
    lo, hi, _ = median_ci(values)
    return {f"{name}_median{unit}": median_fmt(statistics.median(values)),
            f"{name}_ci_lo{unit}": fmt(lo), f"{name}_ci_hi{unit}": fmt(hi),
            f"{name}_points{unit}": "|".join(str(fmt(v)) for v in sorted(values))}


def pooled_latency(runs):
    """Percentiles of the MERGED per-run histograms — never averaged.

    lat_*: committed ops (latency.hlog). lat_all_* only when every run has
    latency_timedout.hlog; otherwise unknown (blank). timedout_min_us: the
    smallest timed-out value (its bucket's lowest equivalent); a lat_all_*
    at or above it lands on timed-out ops, so it is a lower bound. {}
    without hdrhistogram.
    """
    if HdrHistogram is None:
        return {}
    merged = merged_hlogs([r["hlog"] for r in runs])
    committed = merged.get_total_count()
    row = {f"lat_{m}_us": percentile(merged, q) for m, q in PERCENTILES}
    if all(r["hlog_timedout"] for r in runs):
        timed = merged_hlogs([r["hlog_timedout"] for r in runs])
        if timed.get_total_count():
            row["timedout_min_us"] = timed.get_min_value()
        merged.add(timed)
        row.update({f"lat_all_{m}_us": percentile(merged, q)
                    for m, q in PERCENTILES})
    row["pooled_n"] = committed
    return row


def recovery(run):
    """The end of a fault trial (PREDICTIONS.md 1.1). "never": no commit
    later than 5 s after the mark. "undecided": the files do not show it, or
    they contradict each other (commits later than that, but no failover_ms).
    "censored": it recovered, but the client's window was full at some time
    between the mark and the first commit, so it could not send and
    failover_ms is not the cluster's time. Else "recovered". (A complete run
    with a null failover_ms has no commit from the mark to its end:
    EventLog.failoverMillis; a run that lost that evidence is "failed", F70.)"""
    late = late_commit(run)
    if late is False:
        return "never"
    if late is None or run.get("failover_ms") is None:
        return "undecided"
    return "censored" if run.get("failover_censored") else "recovered"


def decided(fault_runs):
    """The trials that enter the failover values and the gaps."""
    return [r for r in fault_runs if recovery(r) != "undecided"]


def recovered(fault_runs):
    """Sorted failover times of the trials that recovered. Every other
    decided trial, never recovered or censored, counts as +inf in the ECDF."""
    return sorted(r["failover_ms"] for r in fault_runs if recovery(r) == "recovered")


def ecdf_points(fault_runs):
    """[(failover time, share of the decided trials up to it)]: the ECDF of
    failover_ecdf.csv and its figure."""
    n = len(decided(fault_runs))
    return [(v, k / n) for k, v in enumerate(recovered(fault_runs), 1)]


def summarize_cell(runs):
    """One results row per cell (D28). A trial that is there for its missing
    recovery alone (failover_only) counts in n and in the failover values
    and gaps, and in no throughput, latency or CPU value."""
    n = len(runs)
    fault_runs = [r for r in runs if r.get("scenario") != "baseline"]
    runs = [r for r in runs if not r.get("failover_only")]
    tp = [r["throughput"]["mean_ops_s"] for r in runs if r.get("throughput")]
    p50s = [r["latency_us"]["p50"] for r in runs if r.get("latency_us")]
    p99s = [r["latency_us"]["p99"] for r in runs if r.get("latency_us")]
    # F70's downstream half: a fault run whose failover is null was silently
    # dropped from this list, so an ECDF quietly lost exactly the trials that
    # did not recover — or whose evidence was lost. Count them instead.
    failovers, trials = recovered(fault_runs), decided(fault_runs)
    ends = Counter(recovery(r) for r in fault_runs)
    # The R < 6 warning and the CI coverage count the values, not the runs.
    # A fault cell has its own planned trial count (E5 Paxos: 3): lost_runs.
    k = min(len(tp), len(p50s))
    row = {"n": n, "warning": f"R={k} < {MIN_R}" if k < MIN_R and not fault_runs else "",
           "ci_coverage": _order_stat(k)[1] if k else ""}
    if tp:
        row.update(median_summary("tp", tp, lambda v: round(v, 1)))
    if p50s:
        # Per-run percentiles are RAW POINTS, never averaged (methodology §3).
        row.update(median_summary("p50", p50s, int, "_us"))
        row.update(median_summary("p99_success", p99s, int, "_us"))
    # R4's headline: each run's all-outcomes p50 and p99, when every run has it.
    for metric in ALL_OUTCOMES:
        values = [all_outcomes(r, metric) for r in runs]
        if None not in values:
            row.update(median_summary(f"{metric}_all", values, int, "_us"))
    tpcpu = [r.get("tpcpu") for r in runs]
    if all(v is not None for v in tpcpu):
        row.update(median_summary("tpcpu", tpcpu, sig, median_fmt=sig))
    # H-BFT-1: CometBFT's mean block interval, when every run has it.
    blocks = [r.get("block_interval_ms") for r in runs]
    if None not in blocks:
        row.update(median_summary("block_interval", blocks, lambda v: round(v, 1), "_ms"))
    # H-CFT-1a: the busiest node's CPU %, and the leader's against the
    # busier follower's where every run names its leader.
    one = lambda v: round(v, 1)       # noqa: E731
    if all(r.get("cpu_node_pct") for r in runs):
        row.update(median_summary("cpu_busiest", [max(r["cpu_node_pct"].values())
                                                  for r in runs], one))
        if all(r.get("cpu_leader_host") for r in runs):
            row.update(median_summary("cpu_leader", [leader_cpu(r)[0] for r in runs], one))
            row.update(median_summary("cpu_follower_max", [leader_cpu(r)[1] for r in runs], one))
    if runs:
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
        q50, q95 = (ecdf_quantile(failovers, len(trials), q) for q in (0.5, 0.95))
        row.update(failover_reported_n=len(failovers),
                   failover_censored_n=ends["censored"],
                   failover_unreported_n=ends["never"],
                   failover_undecided_n=ends["undecided"],
                   failover_gate_n=sum(1 for r in fault_runs if r.get("failover_only")),
                   failover_median_ms="" if not trials else "inf" if q50 is None else q50,
                   failover_p95_ms="" if not trials else "inf" if q95 is None else q95)
        ci = failover_ci(failovers, len(trials))
        row.update(failover_ci_lo_ms="" if ci is None else "inf" if ci[0] is None else ci[0],
                   failover_ci_hi_ms="" if ci is None else "inf" if ci[1] is None else ci[1])
        late = [late_commit(r) for r in fault_runs]
        counts = [r.get("post_mark", {}).get("post_5s_committed") for r in fault_runs]
        row.update(post_5s_trials_n=late.count(True), post_5s_undecided_n=late.count(None),
                   post_5s_committed_points="|".join(
                       [str(c) for c in sorted(c for c in counts if c is not None)]
                       + ["?"] * counts.count(None)))
        row.update(gap_summary(trials))
    return row


FACTORS = ("system", "conflict_ratio", "durability", "client_routing")
MWU_PAIR = {"paxos", "epaxos"}   # D28: the only significance test (E4, D17)
SYSTEM, SIZE, RATE, RATE_PCT, EXP = (
    CELL_KEY.index(f) for f in ("system", "cluster_size", "rate_ops_s", "rate_pct", "exp"))
# Fields in which two systems differ BY DESIGN: routing and durability
# (Paxos enters through one node, EPaxos round-robin), the size (systems
# pair at equal f, so CometBFT n = 4 meets the others at n = 3) and the run
# length (max(120 s, 15000/rate) follows each system's own rate; the
# per-run statistic is comparable). A system comparison ignores them.
SYSTEM_SKIP = {CELL_KEY.index(f) for f in ("system", "durability", "client_routing",
                                           "cluster_size", "duration_secs")}
# Experiments whose cells pair two systems: E1 and E3 on rate_pct, E4 (the
# test) on its one shared absolute rate.
SYSTEM_EXPS = ("E1", "E3", "E4")
BYZANTINE = {"tendermint", "hotstuff"}    # n = 3f + 1; every other system 2f + 1
# A variant pairs with its baseline of another experiment (E2 with E1).
CROSS_EXP = {frozenset({"E1", "E2"})}


def tolerated_f(system, n):
    """The faults f that n nodes tolerate: n = 3f + 1 for the Byzantine
    systems, n = 2f + 1 for the crash-fault ones; None when n is unknown."""
    return None if n is None else (n - 1) // (3 if system in BYZANTINE else 2)


def pairing(ka, kb):
    """(index of the factor that differs, basis) when cells a and b form a
    comparison, else None. Two systems pair at equal tolerated faults f
    (etcd n = 3 with CometBFT n = 4; etcd n = 5 with CometBFT n = 7), within
    E1 or E3, each at the same % of its own r_max at every load level
    (basis rate_pct; the absolute rate when a cell has no rate_pct), or
    within E4, at one absolute rate (basis rate; E4 is the test); their
    run lengths may differ. Other factors pair when exactly one of them
    differs, within one experiment or across CROSS_EXP."""
    by_pct = ka[RATE_PCT] is not None and kb[RATE_PCT] is not None
    if ka[SYSTEM] != kb[SYSTEM]:
        if ka[EXP] != kb[EXP] or ka[EXP] not in SYSTEM_EXPS:
            return None
        f = tolerated_f(ka[SYSTEM], ka[SIZE])
        if f is None or f != tolerated_f(kb[SYSTEM], kb[SIZE]):     # unknown f: no pair
            return None
        by_pct = by_pct and ka[EXP] != "E4"
        skip = SYSTEM_SKIP | {RATE if by_pct else RATE_PCT}
        if any(x != y for j, (x, y) in enumerate(zip(ka, kb)) if j not in skip):
            return None
        return SYSTEM, "rate_pct" if by_pct else "rate"
    if ka[EXP] != kb[EXP] and frozenset({ka[EXP], kb[EXP]}) not in CROSS_EXP:
        return None
    diff = [j for j, (x, y) in enumerate(zip(ka, kb)) if x != y and j != EXP]
    if len(diff) != 1 or CELL_KEY[diff[0]] not in FACTORS:
        return None
    return diff[0], "rate_pct" if by_pct else "rate"


def all_outcomes(run, metric):
    """The run's all-outcomes percentile in us (R4): the manifest's p50_all /
    p99_all, else from its merged latency.hlog + latency_timedout.hlog;
    None when it has neither."""
    v = run.get(ALL_OUTCOMES[metric])
    return v if v is not None else run.get("lat_all_us", {}).get(metric)


def cell_samples(cells_runs, metric):
    """Per-run values of several cells, one source for all ("all" only when
    every run of every cell has its all-outcomes value; pair_samples' rule
    for more than two cells)."""
    xs = [[all_outcomes(r, metric) for r in runs] for runs in cells_runs]
    if all(None not in x for x in xs):
        return xs, "all"
    return [[r["latency_us"][metric] for r in runs if metric in r.get("latency_us", {})]
            for runs in cells_runs], "success"


def pair_samples(ra, rb, metric, strict=False):
    """Per-run samples of both cells -> (xa, xb, source).

    source "all": each run's all-outcomes percentile (all_outcomes), used
    only when every run of BOTH cells has it; otherwise "success":
    latency.csv. One comparison never mixes the two. strict (the E4 test):
    no fallback to committed-only values, ([], [], "none") instead.
    """
    xa, xb = ([all_outcomes(r, metric) for r in runs] for runs in (ra, rb))
    if None not in xa + xb:
        return xa, xb, "all"
    if strict:
        return [], [], "none"
    xa = [r["latency_us"][metric] for r in ra if metric in r.get("latency_us", {})]
    xb = [r["latency_us"][metric] for r in rb if metric in r.get("latency_us", {})]
    return xa, xb, "success"


def compare_cells(cells):
    """Cliff's delta and raw points for every pair of cells that `pairing`
    accepts (`basis` names how the load was matched); fields that differ by
    design are shown as <field>_a/_b. Mann-Whitney U + Holm only for Paxos
    vs EPaxos in E4; the Holm family is that pair's 2 tests. An E4 cell
    with no partner gets a warning row."""
    rows = []
    items = sorted(cells.items(), key=lambda kv: str(kv[0]))
    e4 = {k for k, _ in items if k[EXP] == "E4"}
    paired = set()
    for (ka, ra), (kb, rb) in itertools.combinations(items, 2):
        found = pairing(ka, kb)
        if found is None:
            continue
        i, basis = found
        ident = {}
        for j, col in enumerate(CELL_COLUMNS):
            if j in (i, RATE):
                continue
            if ka[j] == kb[j]:
                ident[col] = ka[j]
            else:
                ident[f"{col}_a"], ident[f"{col}_b"] = ka[j], kb[j]
        test = i == SYSTEM and {ka[i], kb[i]} == MWU_PAIR and ka in e4
        if test:
            paired |= {ka, kb}
        tested = []
        for metric in ("p50", "p99"):
            xa, xb, source = pair_samples(ra, rb, metric, strict=test)
            if test and source == "none":
                rows.append({"factor": "system", "a": ka[i], "b": kb[i], "basis": basis,
                             **ident, "warning": f"E4 test refused for {metric}_us: a run "
                             "has no all-outcomes value (manifest or latency_timedout.hlog), "
                             "and the test never uses committed-only values"})
                continue
            if not xa or not xb:
                continue
            row = {"factor": CELL_COLUMNS[i], "a": ka[i], "b": kb[i], "basis": basis,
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


# ---------------------------------------------------------------- capacity (H1)
# In a valid run at 100 % of r_max >= 99 % of the planned ops commit within
# 5 s of their planned send time, and the backlog grows by <= 1 % of them
# (the rate check, D46). So the campaign's r_max cells cannot compare
# capacities: they show that r_max held. Capacity comes from the pilot's step test, once per system
# and size, with the resolution of one ladder step.

RATES_FIELDS = ("r_max", "window", "p99_us", "run_id", "next_rate", "dips")


def read_rates(path: Path):
    """The pilot's rates.json (scripts/step_test.py rates; the file gen_plan.py
    made the plan from): {(system, size): entry}. A malformed file is an
    error (SystemExit): an entry without every field, or a next_rate (the
    first ladder step above r_max, which did not qualify) not above r_max."""
    try:
        raw = json.loads(path.read_text())
    except (OSError, json.JSONDecodeError) as e:
        raise SystemExit(f"error: --rates {path}: {e}")
    rates, bad = {}, []
    for system, sizes in (raw.items() if isinstance(raw, dict) else ()):
        for size, e in (sizes.items() if isinstance(sizes, dict) else ()):
            name = f"{system} n={size}"
            missing = [f for f in RATES_FIELDS if not isinstance(e, dict) or f not in e]
            if missing or not str(size).isdigit():
                bad.append(f"{name} lacks {', '.join(missing) or 'a numeric size'}")
            elif not (isinstance(e["r_max"], int) and isinstance(e["next_rate"], int)
                      and 0 < e["r_max"] < e["next_rate"]):
                bad.append(f"{name}: next_rate {e['next_rate']} is not a ladder step above "
                           f"r_max {e['r_max']}")
            else:
                rates[system, int(size)] = e
    if bad or not rates:
        raise SystemExit(f"error: --rates {path}: " + ("; ".join(bad) or "no entry"))
    return rates


def rates_problems(rates, runs):
    """Why rates.json is not the file this archive's plan was made from: an
    included run of an r_max cell (rate_pct 100) ran at another rate than
    the r_max of its system and size, or that pair has no entry. [] when
    every one matches."""
    problems = []
    for r in runs:
        if r.get("rate_pct") == RMAX_PCT:
            e = rates.get((r["system"], r["cluster_size"]))
            if e is None or e["r_max"] != r["rate_ops_s"]:
                problems.append(f"{r['run_id']} ({r['system']} n={r['cluster_size']}) ran its "
                                f"r_max cell at {r['rate_ops_s']} ops/s, rates.json has "
                                + ("no entry" if e is None else f"r_max {e['r_max']}"))
    return problems


def capacity_verdict(a, b):
    """a's capacity against b's, from one pilot ladder each: "higher" or
    "lower" only when the two r_max are at least one ladder step apart,
    i.e. the larger r_max is at or above the step at which the other ladder
    failed (its next_rate), so the true limits cannot be equal; otherwise
    "within one step". Reading next_rate, not a ratio of 1.25, keeps a
    step between whole rates (1250 -> 1562) one step."""
    if a["r_max"] >= b["next_rate"]:
        return "higher"
    if b["r_max"] >= a["next_rate"]:
        return "lower"
    return "within one step"


def capacity_tables(rates, runs):
    """capacity.csv: one row per system and size of rates.json, with the
    ratio of its r_max to that of the smallest size of the system (RQ5),
    the one-step verdict against it, and checked_runs, the included
    campaign runs that held this r_max. capacity_pairs.csv: each larger
    size against the smallest size of its system, and two systems at equal
    tolerated faults f."""
    checked = Counter((r["system"], r["cluster_size"]) for r in runs
                      if r.get("rate_pct") == RMAX_PCT)
    smallest = {}
    for system, size in rates:
        smallest[system] = min(size, smallest.get(system, size))

    def pair(kind, ka, kb):
        ea, eb = rates[ka], rates[kb]
        return {"kind": kind, "a": f"{ka[0]} n={ka[1]}", "b": f"{kb[0]} n={kb[1]}",
                "r_max_a": ea["r_max"], "r_max_b": eb["r_max"],
                "next_rate_a": ea["next_rate"], "next_rate_b": eb["next_rate"],
                "ratio": sig(ea["r_max"] / eb["r_max"]), "verdict": capacity_verdict(ea, eb)}
    rows, pairs = [], []
    for (system, size), e in sorted(rates.items()):
        small = (system, smallest[system])
        rows.append({"system": system, "size": size, "f": tolerated_f(system, size),
                     **{k: e[k] for k in ("r_max", "next_rate", "window", "p99_us")},
                     # The step p99_us came from (P-R1); none before P-R1.
                     "p99_step": e.get("p99_step", ""), "run_id": e["run_id"],
                     "dips": "|".join(map(str, e["dips"])),
                     "checked_runs": checked[system, size], "smallest_size": small[1],
                     "ratio_to_smallest": sig(e["r_max"] / rates[small]["r_max"]),
                     "vs_smallest": "" if size == small[1] else capacity_verdict(e, rates[small])})
        if size != small[1]:
            pairs.append(pair("size", (system, size), small))
    for ka, kb in itertools.combinations(sorted(rates), 2):
        if ka[0] != kb[0] and tolerated_f(*ka) == tolerated_f(*kb):
            pairs.append(pair("equal f", ka, kb))
    return rows, pairs


def pilot_entry(rates, cells, system, size):
    """(rates.json entry, source) of one system and size, never a guess:
    pending without --rates, without the entry, or when no included
    campaign run held this r_max (then nothing ties it to this archive)."""
    if rates is None:
        raise Pending("no --rates: the pilot's rates.json was not given")
    e = rates.get((system, size))
    if e is None:
        raise Pending(f"rates.json has no {system} n={size}")
    held = sum(len(runs) for _, runs in cells_where(
        cells, {"E1", "E3"}, system=system, cluster_size=size, rate_pct=RMAX_PCT))
    if not held:
        raise Pending(f"no included campaign run at the r_max of {system} n={size} ties "
                      "rates.json to this archive")
    return e, (f"pilot rates.json {system} n={size}: r_max {e['r_max']} (step {e['run_id']}; "
               f"the next step, {e['next_rate']}, did not qualify); {held} campaign runs held it")


def tex_int(x):
    """An exact integer, LaTeX-ready: 1\\,562 (r_max and the window are
    configured rates, never rounded)."""
    return f"{int(x):,}".replace(",", "\\,")


def read_node_facts(root: Path):
    """The testbed record, provenance/node_facts.tsv (scripts/node_facts.sh,
    written once when the machines are built; collect.sh copies it into
    <archive>/provenance/), beside the results tree or one level up: [row],
    or None when absent. It lies outside SHA256SUMS (collect.sh seals
    results/ only), so env_value ties it to the runs by fingerprint."""
    f = find_archive_file(root, "provenance/node_facts.tsv")
    if f is None:
        return None
    with f.open(newline="") as fh:
        return list(csv.DictReader(fh, delimiter="\t"))


def env_value(facts, runs, what):
    """(value in ms, source) of the testbed: "fsync_p50" / "fsync_p99", the
    median over the nodes of each node's fsync percentile (1000 writes of
    4 KiB, each followed by fsync), or "rtt", the median of every
    node-to-node ping average. Pending without the record, when a run
    records no fingerprint or another one than the record's (another
    testbed), or when a value is NA (never a partial median)."""
    if facts is None:
        raise Pending("no provenance/node_facts.tsv beside the results tree")
    record = {row["node"]: row["hw_fingerprint"] for row in facts}
    if not runs or any(not r.get("hw_fingerprint_record") for r in runs):
        raise Pending("a run records no hardware fingerprint: the testbed record is not "
                      "tied to the runs")
    other = [r["run_id"] for r in runs
             if any(record.get(k) != v for k, v in r["hw_fingerprint_record"].items())]
    if other:
        raise Pending(f"{len(other)} runs (e.g. {other[0]}) carry another hardware "
                      "fingerprint than provenance/node_facts.tsv")
    if what == "rtt":
        raw = [v.split("=", 1)[1] for row in facts for v in row["rtt_avg_ms"].split(",")]
        raw = [v for v in raw if v != "-"]                      # "-": the node itself
        scale = 1
    else:
        raw, scale = [row[f"{what}_us"] for row in facts], 1000
    if not raw or "NA" in raw:
        raise Pending(f"node_facts.tsv has no {what} for every node (NA)")
    values = [float(v) / scale for v in raw]
    return statistics.median(values), (f"provenance/node_facts.tsv, {len(facts)} nodes, "
                                       f"{len(values)} values, range {min(values):.3g}-"
                                       f"{max(values):.3g} ms")


# ---------------------------------------------------------------- thesis outputs (3.3)

RMAX_PCT, BASE_PCT = 100, 75   # D22: the r_max cell; the load E1 and E2 share
LAT_KEY = {"p50": "p50", "p99": "p99", "p999": "p99_9"}
# E2 variant -> (cell field, its value); the baseline is the E1 etcd cell
VARIANT_KEY = {"nofsync": ("durability", "no-fsync"), "pinned": ("client_routing", "leader")}
MINUS, LESS, GEQ = r"\ensuremath{-}", r"\ensuremath{<}", r"\ensuremath{\geq}"
UNKNOWN = "unknown"     # a failover quantile on a trial with no recovery time (Chapter 5)
MEAS_LINE = re.compile(r"\\(pendingmeasurement|declaremeasurement)\{([^}]+)\}")
COLORS = {"etcd": "#257de0", "paxos": "#f47230", "epaxos": "#00b894",
          "tendermint": "#f2a600"}
MARKERS = {"etcd": "o", "paxos": "s", "epaxos": "^", "tendermint": "D"}


class Pending(Exception):
    """A key that stays \\pendingmeasurement; the message is the reason."""


def cell_key(run):
    return tuple(run[k] for k in CELL_KEY)


def cells_where(cells, exp, **want):
    """[(cell fields, runs)] of the cells of an experiment in `exp` whose
    fields equal `want`."""
    found = []
    for key, runs in sorted(cells.items(), key=lambda kv: str(kv[0])):
        c = dict(zip(CELL_KEY, key))
        if c["exp"] in exp and all(c[f] == v for f, v in want.items()):
            found.append((c, runs))
    return found


def one_cell(cells, exp, min_r=MIN_R, **want):
    """(runs, source label) of the ONE cell that matches. Never a guess: no
    cell, several cells or R < min_r leave the key pending."""
    found = cells_where(cells, exp, **want)
    what = "+".join(sorted(exp)) + " " + " ".join(f"{f}={v}" for f, v in want.items())
    if len(found) != 1:
        raise Pending(f"ambiguous: {len(found)} cells match {what}" if found
                      else f"no cell matches {what}")
    c, runs = found[0]
    if len(runs) < min_r:
        raise Pending(f"R={len(runs)} < {min_r} in {what}")
    return runs, "/".join(str(c[f]) for f in CELL_KEY) + f" ({len(runs)} runs)"


def tput(cells, system, size):
    """Median of the per-run mean throughput in the r_max cell (E1, E3). It
    shows that r_max held (the rate check: >= 99 % of a valid run's planned
    ops commit on schedule); it is not a second estimate of capacity, which is the pilot's."""
    runs, src = one_cell(cells, {"E1", "E3"}, system=system, cluster_size=size,
                         scenario="baseline", conflict_ratio=0.0, rate_pct=RMAX_PCT)
    return statistics.median(r["throughput"]["mean_ops_s"] for r in runs), src


def latency_tex(runs, metric):
    """The pooled all-outcomes percentile (R4's headline) in ms, LaTeX-ready,
    and a source note. When it lands on timed-out ops it is only a lower
    bound (the true latency is unknown): printed as >= X."""
    pooled = pooled_latency(runs)
    v = pooled.get(f"lat_all_{LAT_KEY[metric]}_us")
    if v is None:
        raise Pending("a run has no latency_timedout.hlog: the all-outcomes percentile "
                      "is unknown")
    if v >= pooled.get("timedout_min_us", math.inf):
        return GEQ + tex_num(v / 1000), "; lower bound: lands on timed-out operations"
    return tex_num(v / 1000), ""


def share_pct(runs):
    """The timed-out share of the pooled latency histograms (committed +
    timed out) in %, or None when a run lacks the counts (unknown)."""
    to, _ = timed_out(runs)
    return None if to is None else 100 * to / (to + sum(r["committed_n"] for r in runs))


def timedout_pct(runs):
    """share_pct, LaTeX-ready."""
    pct = share_pct(runs)
    if pct is None:
        raise Pending("a run has no latency_timedout.hlog (or hdrhistogram is not "
                      "installed): the timed-out share is unknown")
    return tex_num(pct)


def run_lower_bound(run, value):
    """Whether a per-run all-outcomes value lands on the run's timed-out ops
    (at or above their smallest value); None when that is unknown."""
    if run.get("timedout_n") == 0 or run.get("timed_out_after_warmup") == 0:
        return False
    tmin = run.get("timedout_min_us")
    return None if tmin is None else value >= tmin


def delta(cell_a, cell_b, metric, strict=False):
    """Cliff's delta of cell a against cell b over the per-run values of the
    latency percentile (pair_samples: the same samples as comparisons.csv;
    strict for E4)."""
    (ra, src_a), (rb, src_b) = cell_a, cell_b
    xa, xb, source = pair_samples(ra, rb, metric, strict)
    if not xa or not xb:
        raise Pending(f"a run has no all-outcomes {metric}: E4 never uses committed-only "
                      "values")
    return tex_num(cliffs_delta(xa, xb)), f"{src_a} vs {src_b} ({metric}, {source})"


def failover_tex(v, runs, src):
    """(value, source) of a failover quantile or interval end v. None: it
    lands on a trial that never recovered or was censored, which stands
    after every measured time. That is a result, so the text prints
    "unknown", not [PENDING]; the source counts those trials."""
    if v is not None:
        return tex_num(v), src
    ends = Counter(recovery(r) for r in runs)
    return UNKNOWN, (f"{src}; lands on a trial without a recovery time ({ends['never']} never "
                     f"recovered, {ends['censored']} censored of {len(runs)})")


def gap_tex(runs, src):
    r"""failover.gap: the lower median of each trial's longest zero-commit gap
    in whole seconds, with its unit; a lower bound reads
    \ensuremath{\geq}X\,s (c of n censored). A median of 0 means that every
    whole second from the kill on has a commit, so the stall is shorter than
    2 s, and it reads \ensuremath{<}2\,s. CI and points, with the counted 0,
    go to the source."""
    g = gap_summary(runs)
    if not g:
        raise Pending("no throughput.csv in the fault runs")
    n = len(g["zero_gap_points_s"].split("|"))
    v = g["zero_gap_median_s"]
    secs = f"{int(v.removeprefix('>=')):,}".replace(",", "\\,") + "\\,s"
    text = (f"{GEQ}{secs} ({g['zero_gap_censored_n']} of {n} censored)"
            if v.startswith(">=") else LESS + "2\\,s" if v == "0" else secs)
    ci = (f"; 95 % CI [{g['zero_gap_ci_lo_s']}, {g['zero_gap_ci_hi_s']}]"
          if g["zero_gap_ci_lo_s"] else "; no 95 % CI at this R")
    return text, f"{src}; points {g['zero_gap_points_s']}{ci}; {g['zero_gap_note']}"


def holm_p(comps, metric, conflict):
    """E4: the Holm-corrected Mann-Whitney p of the ONE tested Paxos vs
    EPaxos row at this conflict rate."""
    rows = [r for r in comps if r.get("factor") == "system" and "holm_p" in r
            and r.get("metric") == f"{metric}_us" and r.get("conflict") == conflict]
    if len(rows) != 1:
        raise Pending(f"{len(rows)} tested Paxos/EPaxos rows match {metric} at "
                      f"conflict {conflict}")
    r = rows[0]
    if min(r["n_a"], r["n_b"]) < MIN_R:
        raise Pending(f"R={min(r['n_a'], r['n_b'])} < {MIN_R} in the E4 pair")
    p = r["holm_p"]
    return (LESS + "0.001" if p < 0.001 else tex_num(p)), (
        f"comparisons: {r['a']} vs {r['b']}, {metric}, n={r['n_a']}/{r['n_b']}")


def resolve(key, cells, comps, rates=None, facts=None, notes=None):
    """(value, source) for one measurements.tex key (names: the header of
    thesis/data/measurements.tex). Raises Pending with the reason; None
    when no rule covers the key. notes: {cell key: its warning}, which the
    source of every failover value repeats."""
    base = {"scenario": "baseline", "conflict_ratio": 0.0}

    def e1(system, **size):        # E1 at 75 % of r_max: E1's own cell
        return one_cell(cells, {"E1"}, system=system, rate_pct=BASE_PCT, **size, **base)

    def at_rmax(system, size):     # the r_max cell of E1 (n = 3, 4) or E3 (n = 5, 7)
        return one_cell(cells, {"E1", "E3"}, system=system, cluster_size=size,
                        rate_pct=RMAX_PCT, **base)

    def e2(system, variant):
        field, value = VARIANT_KEY[variant]
        return one_cell(cells, {"E2"}, system=system, scenario="baseline", **{field: value})

    def e4(system, conflict):      # E4's own runs, at the shared rate
        return one_cell(cells, {"E4"}, system=system, scenario="baseline",
                        conflict_ratio=int(conflict) / 100)

    def e5(system, **kw):
        runs, src = one_cell(cells, {"E5"}, system=system, scenario="leader_kill", **kw)
        note = (notes or {}).get(cell_key(runs[0]))
        trials = decided(runs)
        if len(trials) < kw.get("min_r", MIN_R):
            raise Pending(f"{len(trials)} decided trials of {len(runs)}")
        return trials, src + (f"; WARNING: {note}" if note else "")

    if m := re.fullmatch(r"([a-z_]+)\.tput\.n(\d+)", key):
        v, src = tput(cells, m[1], int(m[2]))
        return tex_num(v), src
    if m := re.fullmatch(r"([a-z_]+)\.(p50|p99|p999|timedout)\."
                         r"(?:n(\d+)(\.rmax)?|c(\d+)|(nofsync|pinned))", key):
        if m[4]:
            runs, src = at_rmax(m[1], int(m[3]))
        elif m[3]:
            runs, src = e1(m[1], cluster_size=int(m[3]))
        elif m[5]:
            runs, src = e4(m[1], m[5])
        else:
            runs, src = e2(m[1], m[6])
        if m[2] == "timedout":
            return timedout_pct(runs), src
        value, note = latency_tex(runs, m[2])
        return value, src + note
    if m := re.fullmatch(r"e1\.delta\.(p50|p99)\.([a-z_]+)\.([a-z_]+)", key):
        return delta(e1(m[2]), e1(m[3]), m[1])                 # a against b
    if m := re.fullmatch(r"e2\.delta\.(p50|p99)\.(nofsync|pinned)", key):
        return delta(e2("etcd", m[2]), e1("etcd"), m[1])        # the variant against E1
    if m := re.fullmatch(r"e2\.delta\.(p50|p99)\.(nofsync|pinned)\.([a-z_]+)", key):
        return delta(e2("etcd", m[2]), e1(m[3]), m[1])          # the variant against E1's system
    if m := re.fullmatch(r"e2\.flushshare\.(p50|p99)(?:\.(lo|hi))?", key):
        cs = [e1("etcd"), e2("etcd", "nofsync"), e1("paxos")]
        xs, source = cell_samples([runs for runs, _ in cs], m[1])
        share, lo, hi, cov = flush_share(*xs)
        if m[2] is None:
            return tex_num(share), " vs ".join(src for _, src in cs) + f" ({m[1]}, {source})"
        if lo is None:
            raise Pending("the CI of the etcd-Paxos gap reaches 0: the share is unbounded")
        return tex_num(lo if m[2] == "lo" else hi), (
            f"share {tex_num(share)} %, interval [{tex_num(lo)}, {tex_num(hi)}] % from the "
            f"order-statistic CIs of the three medians, joint coverage >= {100 * cov:.1f} % "
            f"(Bonferroni); {m[1]}, {source}")
    if m := re.fullmatch(r"e3\.delta\.(p50|p99)\.([a-z_]+)\.n(\d+)n(\d+)", key):
        return delta(at_rmax(m[2], int(m[4])), at_rmax(m[2], int(m[3])), m[1])  # large vs small
    if m := re.fullmatch(r"e4\.delta\.(p50|p99)\.c(\d+)", key):
        return delta(e4("epaxos", m[2]), e4("paxos", m[2]), m[1], strict=True)  # EPaxos vs Paxos
    if m := re.fullmatch(r"e4\.pholm\.(p50|p99)\.c(\d+)", key):
        return holm_p(comps, m[1], int(m[2]) / 100)
    if m := re.fullmatch(r"([a-z_]+)\.tpcpu\.n(\d+)\.rmax", key):
        runs, src = at_rmax(m[1], int(m[2]))
        unknown = sum(r.get("tpcpu") is None for r in runs)
        if unknown:
            raise Pending(f"{unknown} of {len(runs)} runs have no CPU-normalized throughput "
                          "(no metrics/node_cpu.csv, or events/ does not name the "
                          "cluster's nodes)")
        return tex_num(statistics.median(r["tpcpu"] for r in runs)), src
    if m := re.fullmatch(r"([a-z_]+)\.blockintvl\.n(\d+)(\.rmax)?", key):   # ms
        runs, src = (at_rmax if m[3] else lambda s, n: e1(s, cluster_size=n))(m[1], int(m[2]))
        unknown = sum(r.get("block_interval_ms") is None for r in runs)
        if unknown:
            raise Pending(f"{unknown} of {len(runs)} runs have no block interval (no "
                          "metrics/cmt_height.csv series that covers the window)")
        return tex_num(statistics.median(r["block_interval_ms"] for r in runs)), src
    if m := re.fullmatch(r"([a-z_]+)\.cpu\.(leader|follower)\.n(\d+)\.rmax", key):
        runs, src = at_rmax(m[1], int(m[3]))
        leader, follower = cpu_pairs(runs)
        return tex_num(statistics.median(leader if m[2] == "leader" else follower)), src
    if m := re.fullmatch(r"e1\.delta\.cpu\.([a-z_]+)\.leader", key):   # leader vs busier follower
        runs, src = one_cell(cells, {"E1"}, system=m[1], rate_pct=RMAX_PCT, **base)
        leader, follower = cpu_pairs(runs)
        return tex_num(cliffs_delta(leader, follower)), src + " (leader vs busier follower)"
    if m := re.fullmatch(r"([a-z_]+)\.failover\.p50\.(lo|hi)", key):
        runs, src = e5(m[1])
        ci = failover_ci(recovered(runs), len(runs))
        if ci is None:
            raise Pending(f"no 95 % interval at R={len(runs)}")
        v = ci[0 if m[2] == "lo" else 1]
        src += f", order-statistic CI, coverage {100 * ci[2]:.1f} %"
        return failover_tex(v, runs, src)
    if m := re.fullmatch(r"([a-z_]+)\.failover\.(p50|p95|gap)", key):
        if m[2] == "gap":      # E5's planned trial counts (Paxos: 3): no R >= 6 rule
            runs, src = e5(m[1], min_r=1)
            return gap_tex(runs, src)
        runs, src = e5(m[1])
        v = ecdf_quantile(recovered(runs), len(runs), 0.5 if m[2] == "p50" else 0.95)
        return failover_tex(v, runs, src)
    if m := re.fullmatch(r"pilot\.(rmax|window)\.([a-z_]+)\.n(\d+)", key):
        e, src = pilot_entry(rates, cells, m[2], int(m[3]))
        return tex_int(e["r_max" if m[1] == "rmax" else "window"]), src
    if m := re.fullmatch(r"env\.(fsync\.p50|fsync\.p99|rtt)", key):    # the testbed, ms
        v, src = env_value(facts, [r for runs in cells.values() for r in runs],
                           m[1].replace(".", "_"))
        return tex_num(v), src
    if m := re.fullmatch(r"scaling\.([a-z_]+)\.dropn(\d+)n(\d+)pct", key):
        # The fall of r_max from the smaller size to the larger, in %, from
        # the pilot (never from the r_max cells' throughput, which the rate
        # check holds at r_max).
        (a, src_a), (b, src_b) = (pilot_entry(rates, cells, m[1], int(n)) for n in (m[2], m[3]))
        return tex_num((a["r_max"] - b["r_max"]) / a["r_max"] * 100), (
            f"{src_a} vs {src_b}; n={m[3]} {capacity_verdict(b, a)} (one-step rule)")
    if m := re.fullmatch(r"pilot\.(ratio|verdict)\.([a-z_]+)\.n(\d+)n(\d+)", key):
        # The larger size against the smaller: r_max ratio, or the one-step
        # verdict in the predictions' words.
        (a, src_a), (b, src_b) = (pilot_entry(rates, cells, m[2], int(n)) for n in (m[4], m[3]))
        verdict = capacity_verdict(a, b)
        words = ("within one pilot step" if verdict == "within one step" else
                 f"{verdict} by at least one pilot step")
        return (tex_num(a["r_max"] / b["r_max"]) if m[1] == "ratio" else words), (
            f"{src_a} vs {src_b}; n={m[4]} {words}" + (f" of n={m[3]}" if verdict ==
                                                         "within one step" else ""))
    return None


def cpu_pairs(runs):
    """([leader CPU %], [busier follower CPU %]) over the runs of a cell;
    pending unless every run has per-node CPU and a known leader."""
    for r in runs:
        if not r.get("cpu_node_pct"):
            raise Pending(f"run {r['run_id']} has no per-node CPU (no metrics/node_cpu.csv, "
                          "events/ does not name the cluster's nodes, or a node under 80 %)")
        if not r.get("cpu_leader_host"):
            raise Pending(f"run {r['run_id']}: {r.get('cpu_leader_basis')}")
    return [leader_cpu(r)[0] for r in runs], [leader_cpu(r)[1] for r in runs]


def tex_num(x):
    r"""3 significant figures, LaTeX-ready: 12\,400, 2.03, 1.00 (0.9996),
    \ensuremath{-}0.500. Signs use \ensuremath, so a value works in text and
    in math mode."""
    r = float(f"{x:.3g}")       # round first: 0.9996 -> 1.00, not 1.000
    if r == 0:
        return "0"
    places = max(0, 2 - math.floor(math.log10(abs(r))))
    text = f"{abs(r):,.{places}f}".replace(",", "\\,")
    return (MINUS if r < 0 else "") + text


def decl_end(line, m):
    """Index just past a declaration's {key} and, if declared, its {value}
    (which may hold braces)."""
    i = m.end()
    if m[1] == "declaremeasurement" and line[i:i + 1] == "{":
        depth = 0
        for i in range(m.end(), len(line)):
            depth += {"{": 1, "}": -1}.get(line[i], 0)
            if depth == 0:
                break
        i += 1
    return i


def strip_comment(line):
    """The line up to its LaTeX comment, honouring \\% (thesis data-check)."""
    esc = False
    for i, ch in enumerate(line):
        if esc:
            esc = False
        elif ch == "\\":
            esc = True
        elif ch == "%":
            return line[:i]
    return line


def parse_register(text):
    """[(line index, key, regex match)] of the declarations of a register,
    read as thesis/tools/data-check.py reads them: every match in every
    line, comments stripped. Fails closed (SystemExit) on anything the
    line-by-line rewrite could get wrong: a declaration not at column 0,
    two on one line, a value whose braces do not close on its line, a key
    declared twice."""
    found, seen = [], {}
    for i, line in enumerate(text.split("\n")):
        code = strip_comment(line)
        ms = list(MEAS_LINE.finditer(code))
        where = f"line {i + 1}: {line.strip()[:60]}"
        if not ms:
            continue
        if len(ms) > 1:
            raise SystemExit(f"error: register: two declarations on one {where}")
        m = ms[0]
        if m.start() != 0:
            raise SystemExit(f"error: register: a declaration not at column 0 on {where}")
        body = code[m.end():decl_end(code, m)]
        if m[1] == "declaremeasurement" and (not body or body.count("{") != body.count("}")):
            raise SystemExit(f"error: register: a value with unbalanced braces (split "
                             f"over lines?) on {where}")
        if m[2] in seen:
            raise SystemExit(f"error: register: {m[2]} declared twice (lines "
                             f"{seen[m[2]] + 1} and {i + 1})")
        seen[m[2]] = i
        found.append((i, m[2], m))
    return found


def write_meas_file(path: Path, cells, comps, out: Path, rates=None, facts=None, notes=None):
    """3.3: rewrite the measurement lines of `path` in place, one per line.
    A key this analysis resolves becomes \\declaremeasurement{k}{v}; a key it
    cannot resolve becomes (or stays) \\pendingmeasurement{k}, the reason in
    meas.csv; a key no rule covers is left as it is. Never adds or removes
    a line, so no key is ever declared twice."""
    text, rows = path.read_text(), []
    lines = text.split("\n")
    for i, key, m in parse_register(text):
        rest = lines[i][decl_end(lines[i], m):]
        try:
            got = resolve(key, cells, comps, rates, facts, notes)
        except Pending as e:
            lines[i] = f"\\pendingmeasurement{{{key}}}{rest}"
            rows.append({"key": key, "status": "pending", "value": "", "reason": str(e)})
            continue
        if got is None:
            rows.append({"key": key, "status": "untouched", "value": "",
                         "reason": "no analysis rule for this key"})
            continue
        lines[i] = f"\\declaremeasurement{{{key}}}{{{got[0]}}}{rest}"
        rows.append({"key": key, "status": "filled", "value": got[0], "reason": "",
                     "source": got[1]})
    tmp = path.with_name(path.name + ".tmp")     # never a half-written thesis file
    tmp.write_text("\n".join(lines))
    tmp.replace(path)
    write_csv(out / "meas.csv", rows)
    n = Counter(r["status"] for r in rows)
    print(f"--write-meas {path}: {n['filled']} filled, {n['pending']} pending, "
          f"{n['untouched']} untouched (reasons in meas.csv)")


LOWER_BOUND = "open marker: lower bound (on timed-out ops)"


def write_figures(fig_dir: Path, cells, include_env=()):
    """The thesis figures as PDF, from the same cells as the keys. Without
    hdrhistogram the two pooled-latency figures are skipped. A latency that
    lands on timed-out ops is an open marker (LOWER_BOUND in the legend),
    a non-zero timed-out share is in the label, and --include-env stamps
    every figure NOT THESIS DATA. Returns {figure: every text drawn in it}."""
    import matplotlib.text
    fig_dir.mkdir(exist_ok=True)
    drawn = {}

    def save(fig, ax, name, xlabel, ylabel, legend=True):
        ax.set_xlabel(xlabel)
        ax.set_ylabel(ylabel)
        ax.grid(alpha=0.3, linewidth=0.5)
        if legend:
            ax.legend(frameon=False, fontsize=8)
        if include_env:
            fig.text(0.5, 0.5, f"NOT THESIS DATA ({', '.join(include_env)})", ha="center",
                     va="center", rotation=20, fontsize=20, color="#c00000", alpha=0.4)
        fig.tight_layout()
        drawn[name] = [t.get_text() for t in fig.findobj(matplotlib.text.Text)
                       if t.get_text()]
        fig.savefig(fig_dir / name, metadata={"CreationDate": None})
        plt.close(fig)

    def style(system):
        return {"color": COLORS.get(system, "#666666"), "marker": MARKERS.get(system, "x")}

    def label(text, pcts):
        """text, plus the timed-out share when one is non-zero."""
        nz = [p for p in pcts if p]
        if not nz:
            return text
        return f"{text}, timed out {'up to ' if len(pcts) > 1 else ''}{max(nz):.3g} %"

    def points(ax, xs, ys, lower, system):
        """Filled markers, open where the value is only a lower bound."""
        s = style(system)
        for want, face in ((False, s["color"]), (True, "white")):   # white: the line stays out
            sel = [(x, y) for x, y, b in zip(xs, ys, lower) if b == want]
            if sel:
                ax.scatter(*zip(*sel), s=14, marker=s["marker"], facecolors=face,
                           edgecolors=s["color"], zorder=3)
        return any(lower)

    def lower_bound_legend(ax, any_lower):
        if any_lower:
            ax.scatter([], [], s=14, marker="o", facecolors="white", edgecolors="#666666",
                       label=LOWER_BOUND)

    sat = sorted(cells_where(cells, {"E1", "E3"}, scenario="baseline", rate_pct=RMAX_PCT),
                 key=lambda cr: (cr[0]["system"], cr[0]["cluster_size"]))
    if sat:
        # E1 + E3 r_max cells: that r_max held in every run (the achieved rate
        # as a % of it, beside the offered 100 %) and the latency there,
        # each run's all-outcomes p99 with the median as a bar. No absolute
        # throughput: the pilot, not these cells, measures capacity (H1).
        fig, (held, lat) = plt.subplots(1, 2, figsize=(max(8, 1.6 * len(sat)), 3.5))
        names = [f"{c['system']}\nn={c['cluster_size']}" for c, _ in sat]
        any_lower, left_out = False, 0
        for x, (c, runs) in enumerate(sat):
            s = style(c["system"])
            share = [100 * r["throughput"]["mean_ops_s"] / r["rate_ops_s"] for r in runs]
            held.scatter([x] * len(share), share, s=14, color=s["color"], marker=s["marker"])
            ys = [all_outcomes(r, "p99") for r in runs]
            lower = [None if y is None else run_lower_bound(r, y) for r, y in zip(runs, ys)]
            if None in ys or None in lower:
                left_out += 1
                continue
            any_lower |= points(lat, [x] * len(ys), [y / 1000 for y in ys], lower, c["system"])
            lat.hlines(statistics.median(ys) / 1000, x - 0.25, x + 0.25, color=s["color"])
        if left_out:
            print(f"NOTE: fig-saturation leaves out the latency of {left_out} r_max cell(s) with "
                  "a run that has no all-outcomes p99 or whose lower-bound status is unknown")
        # Not the rate check's 99 %: that judges the planned ops, not this
        # completion rate, which a block at the window's edge can move (D46).
        held.axhline(100, color="#c00000", linestyle="--", linewidth=0.8,
                     label="offered rate: 100 %")
        for ax in (held, lat):
            ax.set_xticks(range(len(sat)), names, fontsize=8)
            ax.set_xlim(-0.5, len(sat) - 0.5)
        held.set_ylabel("achieved rate, % of r_max (per run)")
        held.grid(alpha=0.3, linewidth=0.5)
        held.legend(frameon=False, fontsize=8)
        lat.set_yscale("log")
        lower_bound_legend(lat, any_lower)
        save(fig, lat, "fig-saturation.pdf", "", "per-run p99 at r_max, all outcomes (ms)",
             legend=any_lower)

    kills = cells_where(cells, {"E5"}, scenario="leader_kill")
    if kills:   # E5: ECDF over the decided trials; an unrecovered trial never reaches the curve
        fig, ax = plt.subplots(figsize=(6, 3.5))
        for c, runs in kills:
            curve = [(0, 0), *ecdf_points(runs)]
            ax.step([v for v, _ in curve], [share for _, share in curve],
                    where="post", color=style(c["system"])["color"],
                    label=f"{c['system']} n={c['cluster_size']} "
                          f"({len(curve) - 1} of {len(decided(runs))} recovered)")
        ax.set_ylim(0, 1)
        save(fig, ax, "fig-failover-ecdf.pdf", "time from the return of the kill command to the first commit (ms)",
             "share of trials")

    # E4: per-run all-outcomes p50 against the conflict rate, the median
    # joined; a cell with a run that has no all-outcomes p50 is left out.
    e4_all = cells_where(cells, {"E4"}, scenario="baseline")
    e4 = [(c, runs) for c, runs in e4_all
          if all(all_outcomes(r, "p50") is not None
                 and run_lower_bound(r, all_outcomes(r, "p50")) is not None for r in runs)]
    if len(e4) < len(e4_all):
        print(f"NOTE: fig-e4-conflict leaves out {len(e4_all) - len(e4)} E4 cell(s) with a "
              "run that has no all-outcomes p50 or whose lower-bound status is unknown "
              "(no p50_all, no latency_timedout.hlog)")
    if e4:
        fig, ax = plt.subplots(figsize=(6, 3.5))
        any_lower = False
        for i, system in enumerate(sorted({c["system"] for c, _ in e4})):
            mine = sorted(((c, runs) for c, runs in e4 if c["system"] == system),
                          key=lambda cr: cr[0]["conflict_ratio"])
            dx, meds = (i - 0.5) * 1.5, []
            for c, runs in mine:
                x, ys = c["conflict_ratio"] * 100 + dx, [all_outcomes(r, "p50") for r in runs]
                any_lower |= points(ax, [x] * len(ys), [y / 1000 for y in ys],
                                    [run_lower_bound(r, y) for r, y in zip(runs, ys)], system)
                meds.append((x, statistics.median(ys) / 1000))
            ax.plot(*zip(*meds), color=style(system)["color"],
                    label=label(system, [share_pct(runs) for _, runs in mine]))
        lower_bound_legend(ax, any_lower)
        save(fig, ax, "fig-e4-conflict.pdf", "conflicting commands (%)",
             "per-run p50, all outcomes (ms)")

    if HdrHistogram is None:
        return drawn
    e1 = [(c, runs) for c, runs in
          cells_where(cells, {"E1"}, scenario="baseline", conflict_ratio=0.0)
          if all(r["hlog_timedout"] for r in runs)]
    if e1:      # E1: throughput against the pooled all-outcomes p99, per system
        fig, ax = plt.subplots(figsize=(6, 3.5))
        any_lower = False
        for system in sorted({c["system"] for c, _ in e1}):
            mine = [runs for c, runs in e1 if c["system"] == system]
            pts = []
            for runs in mine:
                pooled = pooled_latency(runs)
                p99 = pooled["lat_all_p99_us"]
                pts.append((statistics.median(r["throughput"]["mean_ops_s"] for r in runs),
                            p99 / 1000, p99 >= pooled.get("timedout_min_us", math.inf)))
            pts.sort()
            xs, ys, lower = zip(*pts)
            ax.plot(xs, ys, color=style(system)["color"],
                    label=label(system, [share_pct(runs) for runs in mine]))
            any_lower |= points(ax, xs, ys, lower, system)
        lower_bound_legend(ax, any_lower)
        save(fig, ax, "fig-tput-latency.pdf", "throughput (ops/s, median of runs)",
             "p99, all outcomes (ms)")
        fig, ax = plt.subplots(figsize=(6, 3.5))
        qs = (50, 75, 90, 95, 99, 99.5, 99.9, 99.95, 99.99)
        any_lower = False
        for c, runs in e1:      # E1 at 75 % of r_max: the pooled distribution
            if c["rate_pct"] != BASE_PCT:
                continue
            tmin = pooled_latency(runs).get("timedout_min_us", math.inf)
            h = merged_hlogs([r["hlog"] for r in runs] + [r["hlog_timedout"] for r in runs])
            xs, ys = [100 / (100 - q) for q in qs], [percentile(h, q) for q in qs]
            ax.plot(xs, [y / 1000 for y in ys], color=style(c["system"])["color"],
                    label=label(f"{c['system']} n={c['cluster_size']}", [share_pct(runs)]))
            any_lower |= points(ax, xs, [y / 1000 for y in ys], [y >= tmin for y in ys],
                                c["system"])
        lower_bound_legend(ax, any_lower)
        ax.set_xscale("log")
        ax.set_yscale("log")
        ax.set_xticks([2, 10, 100, 1000, 10000], ["50", "90", "99", "99.9", "99.99"])
        save(fig, ax, "fig-latency-percentiles.pdf", "percentile",
             "latency, all outcomes (ms)")
    return drawn


# ---------------------------------------------------------------- main


def analyse(root: Path, out: Path, include_env, write_meas=None, rates=None) -> dict:
    if not root.is_dir():
        raise SystemExit(f"error: {root} is not a directory")
    if rates is None and (root / "rates.json").is_file():
        rates = root / "rates.json"               # the pilot's file, kept in the results tree
        print(f"NOTE: --rates {rates} (the pilot's rates.json in the results tree)")
    unsealed_rates = None
    if rates is not None:
        # The archive's own rates.json is the one the plan came from: when
        # the seal lists it, a --rates file from anywhere must have its bytes.
        sealed = read_sealed(root) or {}
        digest = sealed.get((root / "rates.json").resolve(),
                            sealed.get(Path(rates).resolve()))
        if digest is None:
            unsealed_rates = (f"SHA256SUMS lists no rates.json: nothing shows that {rates} is "
                              "unchanged, and its next_rate decides the capacity verdicts")
        elif digest != hashlib.sha256(Path(rates).read_bytes()).hexdigest():
            raise SystemExit(f"error: --rates {rates}: its sha256 does not match SHA256SUMS")
    pilot = read_rates(rates) if rates is not None else None   # a malformed file: refused
    if write_meas is not None:
        # Only aws runs are thesis data, and a thesis latency is pooled.
        if include_env:
            raise SystemExit("error: --write-meas refuses --include-env: only "
                             f"{ADMITTED_ENV} runs are thesis data")
        if not write_meas.is_file():
            raise SystemExit(f"error: {write_meas} does not exist")
        parse_register(write_meas.read_text())    # a misreadable register: refused
        if HdrHistogram is None:
            raise SystemExit("error: --write-meas needs hdrhistogram for the pooled "
                             "percentiles: pip install -r analysis/requirements.txt")
    out.mkdir(parents=True, exist_ok=True)
    for name in OUTPUTS:
        (out / name).unlink(missing_ok=True)
    included, excluded = [], []
    plan = read_plan(root)
    for run, reason in load_runs(root, include_env, plan, read_sealed(root)):
        (excluded if reason else included).append((run, reason))
    if plan is not None:
        excluded += unrun_planned(root, plan, [r for r, _ in included + excluded])
    # Two directories that claim one run_id: neither can be shown to be the
    # planned run, so every one of them leaves.
    claims = Counter(r["run_id"] for r, _ in included)
    excluded += [(r, f"duplicate run_id {r['run_id']} — {claims[r['run_id']]} directories "
                     "claim it, so none is trusted") for r, _ in included
                 if claims[r["run_id"]] > 1]
    included = [(r, x) for r, x in included if claims[r["run_id"]] == 1]
    if pilot is not None:
        problems = rates_problems(pilot, [r for r, _ in included])
        if problems:
            raise SystemExit(f"error: --rates {rates} does not match this archive (the plan was "
                             f"made from another rates.json?): " + "; ".join(problems[:5])
                             + (f"; and {len(problems) - 5} more" if len(problems) > 5 else ""))

    cells = {}
    for run, _ in included:
        cells.setdefault(cell_key(run), []).append(run)
    # Every excluded fault run that has a fault mark, by its cell.
    left_out = {}
    for run, reason in excluded:
        if (run.get("scenario") not in (None, "baseline")
                and run["fault_injected_at_ms"] is not None):
            left_out.setdefault(cell_key(run), []).append(excluded_trial(run, reason))

    write_csv(out / "runs.csv",
              [flat_run(r) for r, _ in included])
    write_csv(out / "excluded.csv",
              [{"dir": r.get("dir"), "reason": reason} for r, reason in excluded])
    cell_rows, ecdf_rows = [], []
    warnings = [unsealed_rates] if unsealed_rates else []
    absent = [c for c in PLAN_CELL if plan and c not in next(iter(plan.values()))]
    if absent:
        warnings.append(f"plan.tsv has no {', '.join(absent)} column: the planned run counts "
                        "are not checked")
    notes = {}                                    # each cell's warning, for meas.csv
    for key, runs in sorted(cells.items(), key=lambda kv: str(kv[0])):
        ident = dict(zip(CELL_COLUMNS, key))
        row = {**ident, **summarize_cell(runs)}
        cell_rows.append(row)
        lost = lost_runs(len(runs), planned_n(plan, runs), ident["system"],
                         ident["scenario"] != "baseline")
        fault_runs = [r for r in runs if r["scenario"] != "baseline"]
        entries = left_out.pop(key, [])
        if fault_runs:
            row["excluded_fault_runs"] = "|".join(entry for entry, _ in entries)
        row["warning"] = "; ".join(w for w in (
            row["warning"], lost, counterexamples(ident["system"], fault_runs), build_mix(runs),
            kill_doubt(fault_runs),
            failover_doubt(fault_runs), gate_trials(fault_runs), no_recovery_shown(entries)) if w)
        notes[key] = row["warning"]
        if row["warning"]:
            warnings.append("/".join(str(v) for v in key) + ": " + row["warning"])
        ecdf_rows += [{**ident, "failover_ms": v, "ecdf": round(share, 4)}
                      for v, share in ecdf_points(fault_runs)]
    warnings += ["/".join(str(v) for v in key) + ": no analysed run; " + no_recovery_shown(entries)
                 for key, entries in left_out.items() if no_recovery_shown(entries)]
    write_csv(out / "cells.csv", cell_rows)
    write_csv(out / "failover_ecdf.csv", ecdf_rows)
    valid = {key: [r for r in runs if not r.get("failover_only")] for key, runs in cells.items()}
    comps = compare_cells({key: runs for key, runs in valid.items() if runs})
    write_csv(out / "comparisons.csv", comps)
    if pilot is not None:
        capacity, capacity_pairs = capacity_tables(pilot, [r for r, _ in included])
        write_csv(out / "capacity.csv", capacity)
        write_csv(out / "capacity_pairs.csv", capacity_pairs)

    if plan is not None:
        warnings += unanalysed_planned_cells(plan, {r["run_id"] for r, _ in included})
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
    if plt is None:
        print("NOTE: the PDF figures need `pip install matplotlib` (skipped)")
    else:
        figures = write_figures(out / "figures", cells, include_env)
    if write_meas is not None:
        if not included:       # the wrong folder would reset every key to pending
            raise SystemExit(f"error: --write-meas: no run was included from {root} (reasons in "
                             f"{out / 'excluded.csv'}); {write_meas} is unchanged")
        write_meas_file(write_meas, cells, comps, out, pilot, read_node_facts(root), notes)
    return {"included": len(included), "excluded": len(excluded),
            "cells": len(cell_rows), "warnings": warnings,
            "figures": figures if plt is not None else {}}


def flat_run(r):
    keep = ["dir", "system", "scenario", "cluster_size", "conflict_ratio",
            "rate_ops_s", "rate_pct", "durability", "client_routing", "warmup_secs",
            "duration_secs", "run_id", "exp", "environment", "error_rate",
            "fault_injected_at_ms", "failover_ms", "ops_after_warmup",
            "validity_skipped", "failover_only", *BUILD_FIELDS, *OUTCOME_FIELDS]
    row = {k: r.get(k) for k in keep}
    if None not in (r.get("kill_event_ms"), r.get("fault_injected_at_ms")):
        row["kill_to_mark_ms"] = r["fault_injected_at_ms"] - r["kill_event_ms"]
    if r.get("throughput"):
        row["tp_mean_ops_s"] = round(r["throughput"]["mean_ops_s"], 1)
        row["tp_cov"] = round(r["throughput"]["cov"], 4)
        if r["scenario"] != "baseline":
            row["zero_gap_longest_s"] = r["throughput"]["zero_gap_longest_s"]
            row["zero_gap_note"] = gap_note(r)
            row["zero_gap_count"] = r["throughput"]["zero_gap_count"]
            row["zero_gap_censored"] = r["throughput"]["zero_gap_censored"]
            gaps = r["throughput"]["zero_gaps_s"]
            row["zero_gaps_s"] = "|".join(                 # start:length, in seconds
                f"{s}:>={g}" if r["throughput"]["zero_gap_censored"] and k == len(gaps) - 1
                else f"{s}:{g}" for k, (s, g) in enumerate(gaps))
            row["zero_gaps_premark_s"] = "|".join(
                f"{s}:{g}" for s, g in r["throughput"]["zero_gaps_premark_s"])
    if r["scenario"] != "baseline":
        row["recovery"] = recovery(r)
        row.update(r.get("post_mark", {}))
    for m in ("avg", "p50", "p95", "p99", "max"):
        if r.get("latency_us", {}).get(m) is not None:
            row[f"lat_{m}_us"] = r["latency_us"][m]
    row["timedout_n"], row["timedout_share"] = r.get("timedout_n"), r.get("timedout_share")
    if r.get("cpu_agg_pct") is not None:
        row["cpu_agg_pct"], row["tpcpu"] = round(r["cpu_agg_pct"], 1), sig(r["tpcpu"])
    v = r.get("block_interval_ms")
    row["block_interval_ms"] = None if v is None else round(v, 1)
    nodes = r.get("cpu_node_pct")
    if nodes:
        order = node_order(nodes) or sorted(nodes)
        busiest = max(order, key=nodes.get)
        row["cpu_node_pct"] = "|".join(f"{h}={nodes[h]:.1f}" for h in order)
        row["cpu_busiest_host"], row["cpu_busiest_pct"] = busiest, round(nodes[busiest], 1)
        row["cpu_leader_host"], row["cpu_leader_basis"] = r["cpu_leader_host"], r["cpu_leader_basis"]
        if r["cpu_leader_host"]:
            row["cpu_leader_pct"], row["cpu_follower_max_pct"] = (round(v, 1)
                                                                   for v in leader_cpu(r))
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
    selftest_source()
    with tempfile.TemporaryDirectory() as td:
        selftest_filter(Path(td) / "filter")
        selftest_planned(Path(td) / "planned")
        selftest_stats(Path(td) / "stats")
        selftest_fault_second(Path(td) / "fault-second")
        selftest_gate_trials(Path(td) / "gate-trials")
        selftest_five_seconds(Path(td) / "five-seconds")
        selftest_outputs(Path(td) / "outputs")
    pinned = selftest_requirements()
    # The message names only what ran: without hdrhistogram only the
    # --write-meas refusals run, without matplotlib no figure.
    bare, full = selftest_summary(False, False), selftest_summary(True, True)
    assert "the --write-meas refusals" in bare and "figures" not in bare, bare
    assert "--write-meas values" in full and "figures" in full, full
    print(selftest_summary(HdrHistogram is not None, plt is not None)
          + ("; requirements.txt pins the whole dependency closure" if pinned else ""))
    return 0


def selftest_source():
    """This file compiles with no warning: an invalid escape (a backslash
    before a letter that is no escape) is a SyntaxWarning in Python 3.12
    and an error in a later Python."""
    import warnings
    with warnings.catch_warnings():
        warnings.simplefilter("error")
        compile(Path(__file__).read_text(), __file__, "exec")


def selftest_requirements():
    """requirements.txt pins every package the optional imports pull in
    (closed under their dependencies, markers evaluated). Checked only
    where the installed versions are the pinned ones; True when it ran."""
    from importlib import metadata
    pins = {}
    for line in Path(__file__).with_name("requirements.txt").read_text().splitlines():
        line = line.split("#")[0].strip()
        if line:
            name, _, version = line.partition("==")
            assert version, f"requirements.txt: {line} is not pinned"
            pins[name.lower().replace("_", "-")] = version
    try:
        if any(metadata.version(n) != v for n, v in pins.items()):
            return False
        from packaging.requirements import Requirement
    except (metadata.PackageNotFoundError, ImportError):
        return False
    todo, seen = ["hdrhistogram", "matplotlib"], set()
    while todo:
        name = todo.pop().lower().replace("_", "-")
        if name not in seen:
            seen.add(name)
            for r in map(Requirement, metadata.requires(name) or []):
                if r.marker is None or r.marker.evaluate({"extra": ""}):
                    todo.append(r.name)
    assert seen <= set(pins), f"requirements.txt does not pin {sorted(seen - set(pins))}"
    return True


def selftest_summary(hdrh, mpl):
    """What the selftest checked, and only that."""
    return ("selftest OK — one fixture per exclusion reason, the planned runs with "
            "no manifest and the planned cells with no run, --include-env, the "
            "variant/warmup/duration cell key, the hand-computed median, the "
            "order-statistic CI, Cliff's delta, Mann-Whitney + Holm, the R<6 "
            "warning, the failover ECDF, the zero-commit gaps, the CPU-normalized "
            "throughput, the pilot capacity table (one-step rule, --rates refusals), "
            "the system pairs at equal f, the per-node and leader CPU, the flush share "
            "and its interval, the CometBFT block interval, the testbed fsync and RTT, "
            "the register parse, the keys that need no pooled percentile (through "
            "resolve) and "
            + ("the --write-meas values (pooled .hlog percentiles, lower bounds, "
               "timed-out shares, gaps) hold" if hdrh else
               "the --write-meas refusals hold (hdrhistogram not installed: no pooled "
               "percentile, no --write-meas run checked)")
            + ("" if not mpl else "; the PDF figures build with their lower-bound, share "
               "and NOT THESIS DATA marks" if hdrh else "; the PDF figures build with the "
               "NOT THESIS DATA mark"))


def selftest_filter(td: Path):
    """3.1: a run enters only if aws + complete + valid + planned + sealed."""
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
        # 3.4 reads metrics/node_cpu.csv and the names in events/.
        "events/10.0.0.11.txt not in SHA256SUMS": run("x20", events=["10.0.0.11"]),
        "metrics/node_cpu.csv sha256 mismatch": run("x21", cpu={"10.0.0.11": 0.5}),
        # E5 reads the per-second outcome classes.
        "outcomes.csv sha256 mismatch": run("x22"),
        # H-BFT-1 reads the CometBFT chain height.
        "metrics/cmt_height.csv sha256 mismatch": run("x23", system="tendermint"),
    }
    (excluded["metrics/cmt_height.csv sha256 mismatch"] / "metrics").mkdir()
    (excluded["metrics/cmt_height.csv sha256 mismatch"] / "metrics/cmt_height.csv").write_text(
        "t_unix,t_iso,series,value\n")
    (excluded["outcomes.csv sha256 mismatch"] / "outcomes.csv").write_text(
        "t_off,committed,rejected,indeterminate\n0,300,0,0\n")
    for name, d in (("latency.csv", excluded["no latency.csv"]),
                    ("throughput.csv", excluded["no throughput.csv"]),
                    ("latency.hlog", excluded["no latency.hlog"])):
        (d / name).unlink()
    # Two directories claim one run_id: neither can be trusted.
    dups = [run(name, extra={"run_id": "dup"}) for name in ("d01", "d02")]
    every = kept + list(excluded.values()) + dups
    # Mixed layout: plan.tsv beside the tree, SHA256SUMS one up.
    seal(root, td, plan=[d for d in every if d.name != "x08"] + [Path("dup")],
         sums=[d for d in every if d.name != "x09"])
    # The seal covers every file the analysis reads, not only manifest.json.
    with (excluded["throughput.csv sha256 mismatch"] / "throughput.csv").open("a") as fh:
        fh.write("3,999\n")
    with (excluded["metrics/node_cpu.csv sha256 mismatch"] / "metrics/node_cpu.csv").open(
            "a") as fh:
        fh.write("0,-,instance=10.0.0.11:9100,0.0\n")
    with (excluded["outcomes.csv sha256 mismatch"] / "outcomes.csv").open("a") as fh:
        fh.write("1,300,0,0\n")
    with (excluded["metrics/cmt_height.csv sha256 mismatch"] / "metrics/cmt_height.csv").open(
            "a") as fh:
        fh.write("1798279200,-,instance=10.0.0.11,7\n")
    sums = (td / "SHA256SUMS").read_text().splitlines(keepends=True)
    (td / "SHA256SUMS").write_text("".join(
        ln for ln in sums if not ln.rstrip().endswith(("x19/latency.csv",
                                                       "x20/events/10.0.0.11.txt"))))

    stats = analyse(root, out, include_env=[])
    assert (stats["included"], stats["excluded"], stats["cells"]) == (6, 25, 5), stats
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
            == ("", "", "0", "3")} == {("aws", "2"), ("compose", "1")}, cells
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

    # A manifest that is JSON but no object is excluded with its reason, and
    # the analysis goes on (review 22 Dec, 18).
    listed = td / "not-an-object"
    mk_run(listed / "m1", manifest_text="[]")
    stats = analyse(listed, td / "out-list", include_env=[])
    assert (stats["included"], stats["excluded"]) == (0, 1), stats
    assert "unreadable manifest: not a JSON object" in (
        td / "out-list" / "excluded.csv").read_text()

    # A results path that is no directory is an error, not an empty archive.
    try:
        analyse(td / "no-such-tree", td / "out-nodir", include_env=[])
        raise AssertionError("a results path that does not exist was analysed")
    except SystemExit as e:
        assert "not a directory" in str(e) and not (td / "out-nodir").exists(), e

    # A plan.tsv without a run_id column is an error, not an empty plan.
    (root / "plan.tsv").write_text("id\tblock\nr01\t1\n")
    try:
        analyse(root, td / "out-badplan", include_env=[])
        raise AssertionError("a plan.tsv without run_id was accepted")
    except SystemExit as e:
        assert "no run_id column" in str(e), e


def selftest_planned(td: Path):
    """review B-R7 M3: a plan.tsv run with no manifest.json under the tree
    (killed, or its retry budget spent) is named in excluded.csv, and a
    planned cell with no analysed run is a warning; never silent."""
    root = td / "results"
    base = root / "etcd/baseline/size3"
    mk_run(base / "p01")                                   # analysed: cell E1 has a run
    (base / "p03" / "logs").mkdir(parents=True)            # killed: a partial directory
    (base / "p03" / "logs" / "node1.log").write_text("x\n")
    mk_run(base / "p04", status="failed")                  # cell E2: failed ...
    planned = [base / n for n in ("p01", "p02", "p03", "p04", "p05")]   # p02, p05: no directory
    seal(root, td, plan=planned, sums=[base / "p01", base / "p03", base / "p04"],
         exp={"p04": "E2", "p05": "E2"})                   # ... and never completed

    stats = analyse(root, td / "out", include_env=[])
    assert (stats["included"], stats["excluded"]) == (1, 4), stats
    rows = list(csv.DictReader((td / "out" / "excluded.csv").open()))
    by_id = {}
    for r in rows:
        by_id.setdefault(Path(r["dir"]).name if r["dir"] else r["reason"].split(":")[0],
                         []).append(r)
    assert set(by_id) == {"p02", "p03", "p04", "p05"}, rows
    assert all(len(v) == 1 for v in by_id.values()), rows      # p04 once: it has a manifest
    for rid in ("p02", "p05"):
        r = by_id[rid][0]
        assert r["dir"] == "" and "no run directory" in r["reason"] \
            and "journal.jsonl" in r["reason"], r
    r = by_id["p03"][0]
    assert r["dir"] == str(base / "p03") and "no manifest.json" in r["reason"] \
        and "journal.jsonl" in r["reason"], r
    assert "status=failed" in by_id["p04"][0]["reason"], by_id["p04"]
    cell = [w for w in stats["warnings"] if w.startswith("planned cell")]
    assert len(cell) == 1 and "exp=E2" in cell[0] and "p04" in cell[0] and "p05" in cell[0] \
        and "exp=E1" not in cell[0], stats["warnings"]
    # review 22 Dec, 9: a cell that lost planned runs says how many, in
    # cells.csv and on the console; p01 is 1 of the 3 runs of its cell. A
    # plan.tsv without the cell columns cannot say it, which is a warning.
    assert any("planned run counts are not checked" in w for w in stats["warnings"]), stats
    (root / "plan.tsv").write_text("\t".join(("run_id", *PLAN_CELL)) + "\n" + "".join(
        "\t".join((n, exp, "etcd", "3", "baseline", "75", "300", "0.0", "fsync", "round_robin",
                   "0", "3")) + "\n"
        for n, exp in (("p01", "E1"), ("p02", "E1"), ("p03", "E1"), ("p04", "E2"), ("p05", "E2"))))
    stats = analyse(root, td / "out-counts", include_env=[])
    row, = csv.DictReader((td / "out-counts" / "cells.csv").open())
    assert row["warning"] == "R=1 < 6; n=1 of 3 planned runs", row
    assert any("n=1 of 3 planned runs" in w for w in stats["warnings"]), stats
    assert not any("not checked" in w for w in stats["warnings"]), stats
    # Runs of one cell from two harness builds, images or configurations
    # (review 22 Dec, 15) are pooled, with a warning that names them; a run
    # that does not record the field is not the same as one that does.
    mixed = td / "mixed"
    for i in range(6):
        mk_run(mixed / f"b{i}", extra={"image": "etcd:a", "config_hash": "c0",
                                       **({"harness_version": "1.0"} if i < 4 else {})})
    dirs = [mixed / f"b{i}" for i in range(6)]
    seal(mixed, mixed, plan=dirs, sums=dirs)
    stats = analyse(mixed, td / "out-mixed", include_env=[])
    row, = csv.DictReader((td / "out-mixed" / "cells.csv").open())
    assert row["warning"] == "mixed harness_version: 1.0 (4 runs), not recorded (2 runs)", row
    assert any("mixed harness_version" in w for w in stats["warnings"]), stats
    assert {r["harness_version"] for r in csv.DictReader(
        (td / "out-mixed" / "runs.csv").open())} == {"1.0", ""}
    # The registered minimum of valid E5 trials (PREDICTIONS.md 1.1): 20 of
    # 30 for etcd and CometBFT, 3 of 3 for Paxos.
    assert [lost_runs(n, planned, s, True) for n, planned, s in (
        (30, 30, "etcd"), (20, 30, "tendermint"), (19, 30, "etcd"), (3, 3, "paxos"),
        (2, 3, "paxos"), (6, None, "etcd"))] == [
        "", "n=20 of 30 planned trials",
        "n=19 of 30 planned trials, under the minimum of 20: a limit on the median is Not testable "
        "(PREDICTIONS.md 1.1)",
        "", "n=2 of 3 planned trials, under the minimum of 3: Not testable (PREDICTIONS.md 1.1)",
        "n=6 trials, under the minimum of 20: a limit on the median is Not testable "
        "(PREDICTIONS.md 1.1)"]
    # One counterexample is enough, also below the minimum (1.1): both facts
    # stand side by side. For Paxos it is a late commit (H-CFT-1b), and an
    # undecided trial is not one of the 3 that the prediction needs.
    never = {"run_id": "n", "failover_ms": None}
    back = late = {"run_id": "b", "failover_ms": 900, "post_mark": {
        "post_mark_committed": 9, "post_5s_second_committed": 1, "post_5s_committed": 8}}
    open_ = {"run_id": "o", "failover_ms": 900, "post_mark": {**back["post_mark"], "post_5s_committed": 0}}
    brief = {"run_id": "f", "failover_ms": 90, "post_mark": {
        "post_mark_committed": 3, "post_5s_second_committed": 0, "post_5s_committed": 0}}
    assert [counterexamples(s, runs) for s, runs in (
        ("etcd", [never, back, back]), ("tendermint", [back] * 3), ("paxos", [never] * 3),
        ("paxos", [never, late, never]), ("paxos", [never, open_, never]),
        ("tendermint", [back, brief]), ("etcd", [back] * 20 + [open_]),
        ("tendermint", [back] * 19 + [open_]), ("etcd", [never, open_]))] == [
        "1 of 3 trials never recovered: enough to refute (PREDICTIONS.md 1.1): n", "", "",
        "1 of 3 trials commit later than 5 s after the mark: enough to refute (PREDICTIONS.md 1.1): b",
        "1 of 3 trials undecided for H-CFT-1 (b): n=2 decided, under the minimum of 3: Not testable, "
        "unless another trial refutes it",
        # The 5 s rule covers etcd and CometBFT too (1.1): commits only
        # within it are no recovery; an undecided trial does not refute and
        # is not one of the 20.
        "1 of 2 trials never recovered: enough to refute (PREDICTIONS.md 1.1): f",
        "1 of 21 trials undecided: n=20 decided",
        "1 of 20 trials undecided: n=19 decided, under the minimum of 20: a limit on the median is "
        "Not testable (PREDICTIONS.md 1.1)",
        "1 of 2 trials never recovered: enough to refute (PREDICTIONS.md 1.1): n; "
        "1 of 2 trials undecided: n=1 decided, under the minimum of 20: a limit on the median is "
        "Not testable (PREDICTIONS.md 1.1)"]
    # The outcome of a trial. The client's full window (censored) counts
    # only on a trial that recovered. No failover_ms against commits later
    # than 5 s contradicts itself: undecided, never "never recovered". So is
    # a trial with no evidence at all (no failover_ms key, no outcomes.csv).
    flag = {"failover_censored": True}
    assert [recovery(x) for x in (back, {**back, **flag}, never, {**never, **flag}, brief,
                                  {**brief, **flag}, open_, {"failover_ms": 80},
                                  {**back, "failover_ms": None},
                                  {**never, "failover_absent": True})] == [
        "recovered", "censored", "never", "never", "never", "never", "undecided", "undecided",
        "undecided", "undecided"]
    # A cell with only undecided trials has no quantile: blank, never "inf".
    row = summarize_cell([{**open_, "scenario": "leader_kill", "failover_only": "x"}])
    assert (row["failover_undecided_n"], row["failover_median_ms"], row["failover_p95_ms"],
            row["failover_ci_lo_ms"], row.get("zero_gap_median_s")) == (1, "", "", "", None), row
    assert (lost_runs(20, 20, "paxos", False), lost_runs(7, 20, "paxos", False)) == (
        "", "n=7 of 20 planned runs")                                   # E4


def selftest_stats(td: Path):
    """3.2 (D28): pooled percentiles, order-statistic CIs, Cliff's delta,
    Mann-Whitney + Holm for Paxos vs EPaxos only, R < 6 warning, failover
    ECDF, zero-commit gaps and the timed-out share. Hand-computed values."""
    # The helpers, on values small enough to check by hand.
    assert median_ci([1, 2, 3, 4, 5, 6]) == (1, 6, 0.969)       # 1 - 2/64
    assert median_ci(list(range(1, 21))) == (6, 15, 0.959)       # 1 - 2*21700/2^20
    assert median_ci([1, 2, 3, 4, 5]) == (1, 5, 0.938)           # no 95 % CI at R=5
    # Register values: 3 significant figures after rounding, and signs that
    # work in text and in math mode (\meas may stand in either).
    assert [tex_num(x) for x in (0.9996, 12_400, 1234.5, 0.00433, -0.5, 0)] == [
        "1.00", "12\\,400", "1\\,230", "0.00433", "\\ensuremath{-}0.500", "0"]
    assert cliffs_delta([4, 5, 6], [1, 2, 3]) == 1.0
    assert cliffs_delta([1, 5], [3]) == 0.0
    u, p, method = mann_whitney([7, 8, 9, 10, 11], [1, 2, 3, 4, 5, 6])
    assert (u, round(p, 6), method) == (30, round(2 / 462, 6), "exact"), (u, p, method)
    assert mann_whitney([1, 1, 2], [2, 3, 3])[2] == "normal"     # ties
    assert [round(x, 9) for x in holm([0.01, 0.04, 0.03])] == [0.03, 0.06, 0.06]
    # H-CFT-2b, the share of the etcd-Paxos gap that the flush explains:
    # (med a - med b) / (med a - med c) in %, its interval the extremes of
    # the share over the three order-statistic CIs ([min, max] at R = 6),
    # their joint coverage >= 1 - 3 x 2/64 (Bonferroni).
    # a = 20..25, b = 15..20, c = 0..5: share (22.5 - 17.5) / (22.5 - 2.5) =
    # 25 %. etcd's median a is in both gaps, so one value of it counts in
    # both: lowest at a = 20, b = 20: 0 / 15..20 = 0 %; highest at a = 25,
    # b = 15, c = 5: 10 / 20 = 50 % (not 10 / 15, which needs a = 25 above
    # and a = 20 below).
    six = [0, 1, 2, 3, 4, 5]
    share, lo, hi, cov = flush_share([20 + x for x in six], [15 + x for x in six], six)
    assert (share, lo, hi, cov) == (25.0, 0.0, 50.0, 0.90625), (share, lo, hi, cov)
    # The bounds are the extremes over every (a, b, c) of the three CIs.
    a, b, c = [40, 41, 42, 44, 46, 50], [18, 19, 20, 21, 22, 23], [9, 10, 11, 12, 13, 14]
    grid = [100 * (x - y) / (x - z) for x in range(40, 51) for y in range(18, 24)
            for z in range(9, 15)]
    assert flush_share(a, b, c)[1:3] == (min(grid), max(grid)), (flush_share(a, b, c), min(grid))
    # The CI of the gap a - c reaches 0: the share is unbounded (no interval).
    assert flush_share([10, 20, 30], [5, 5, 5], [1, 15, 25])[1:3] == (None, None)
    # ... also when it ends exactly at 0 (a's lowest = c's highest): never a
    # division by zero.
    assert flush_share([10, 20, 30], [5, 5, 5], [1, 5, 10]) == (100.0, None, None, 0.25)
    # Too few runs for the three CIs to hold together: coverage 0, never
    # negative (1 - 3 x 1 at R = 1, 1 - 3 x 0.5 at R = 2).
    assert flush_share([5], [3], [1])[3] == flush_share([5, 6], [3, 3], [1, 1])[3] == 0.0
    try:   # no gap to explain: etcd's median at or below Paxos's
        flush_share([1, 2, 3], [0, 0, 0], [2, 3, 4])
        raise AssertionError("a share without a gap")
    except Pending as e:
        assert "no gap" in str(e), e
    # Comparison samples: each run's all-outcomes percentile (the manifest's
    # p50_all / p99_all, else from its two merged .hlog files) when EVERY run
    # of both cells has one, else latency.csv (success only). The E4 test
    # (strict) never falls back to committed-only values.
    full = [{"latency_us": {"p50": 5.0, "p99": 10.0}, "p50_all": 7, "p99_all": 50}]
    hlogs = [{"latency_us": {"p50": 5.0}, "lat_all_us": {"p50": 8}}]
    old = [{"latency_us": {"p50": 6.0, "p99": 20.0}}]
    assert pair_samples(full, full, "p99") == ([50], [50], "all")
    assert pair_samples(full, hlogs, "p50") == ([7], [8], "all")
    assert pair_samples(full, old, "p99") == ([10.0], [20.0], "success")
    assert pair_samples(full, old, "p50", strict=True) == ([], [], "none")
    # Zero-commit gaps: a gap that no later commit ends is censored
    # (only a lower bound). The k-th smallest is exact only when k trials
    # are known to be at or below it.
    assert censored_order_stat([(2, False), (3, False), (10, True)], 2) == (3, True)
    assert censored_order_stat([(2, False), (1, True), (5, False)], 2) == (2, False)
    assert censored_order_stat([(10, True), (12, True), (11, True)], 2) == (11, False)
    # The failover median's CI: the 10th and the 21st of 30 trials (95.7 %).
    # A trial that never recovered is +inf, so an end that lands on it is
    # None; fewer than 6 trials have no 95 % interval.
    assert failover_ci(list(range(1, 31)), 30) == (10, 21, 0.957)
    assert failover_ci(list(range(1, 21)), 30) == (10, None, 0.957)
    assert failover_ci([1, 2, 3, 4, 5], 5) is None
    assert failover_ci(list(range(1, 8)), 7) == (1, 7, 0.984)       # odd counts
    assert failover_ci(list(range(1, 30)), 29) == (9, 21, 0.976)
    # Each gap is (its first second, its length); a second that is not in
    # the file counts as zero.
    assert zero_gaps({0: 5, 1: 0, 2: 0, 3: 5, 4: 0}, 0, 5) == ([(1, 2), (4, 1)], True)
    # The window ends inside a gap, but the drain tail shows its end
    # (rehearsal 17 Dec, CometBFT: zeros in 35-39 of a 40 s run, then a
    # commit in second 44): 35-43 = 9 s, exact. The zeros after that commit
    # are no gap (the load has stopped).
    assert zero_gaps({34: 5, 44: 15, 48: 1}, 34, 40) == ([(35, 9)], False)
    # The first second of the drain tail is second `hi` itself.
    assert zero_gaps({34: 5, 40: 3, 44: 5}, 34, 40) == ([(35, 5)], False)
    assert zero_gaps({0: 5, 3: 5, 7: 5}, 0, 8) == ([(1, 2), (4, 3)], False)
    assert zero_gaps({60: 5, 61: 5}, 60, 62) == ([], False)
    # A gap belongs to the fault when it reaches the second of the kill: with
    # the kill in second 24 (rehearsal 17 Dec, etcd) the 8 s gap of seconds
    # 16-23 ends before it; one that spans second 24 stays whole.
    assert split_gaps([(16, 8), (25, 1)], 24) == ([(16, 8)], [(25, 1)])
    assert split_gaps([(16, 9), (30, 1)], 24) == ([], [(16, 9), (30, 1)])
    assert split_gaps([(16, 8)], None) == ([], [(16, 8)])       # no mark: nothing left out
    # The whole-second rules after the mark (review 22 Dec, 4 and 10): mark
    # at 120.9 s, so second 120 is undecided, 121 .. 124 lie within mark +
    # 5 s, second 125 holds mark + 5 s itself, 126 and later are after it.
    d = td / "post-mark"
    d.mkdir(parents=True)

    def after_mark(rows, failover):
        (d / "outcomes.csv").write_text("t_off,committed,rejected,indeterminate\n" + "".join(
            f"{t},{c},{t % 2},0\n" for t, c in rows.items()))
        r = {"fault_injected_at_ms": 120_900, "failover_ms": failover}
        r["post_mark"] = read_post_mark(d, r)
        return ([r["post_mark"][k] for k in ("mark_second_committed", "post_mark_committed",
                                             "post_5s_second_committed", "post_5s_committed")],
                late_commit(r))
    # Three commits in the mark's second and none after it, failover_ms null:
    # all three are from before the kill, H-CFT-1b holds.
    assert after_mark({119: 7, 120: 3, 121: 0}, None) == ([3, 0, 0, 0], False)
    assert after_mark({120: 3, 124: 2}, 3500) == ([3, 2, 0, 0], False)
    assert after_mark({120: 3, 124: 2, 125: 1}, 3500) == ([3, 3, 1, 0], None)    # undecided
    assert after_mark({120: 3, 125: 1}, 4950) == ([3, 1, 1, 0], False)     # failover_ms places it
    assert after_mark({120: 3, 125: 1}, 5001) == ([3, 1, 1, 0], True)      # the first is late
    assert after_mark({120: 3, 125: 1, 126: 2}, 4950) == ([3, 3, 1, 2], True)
    assert late_commit({"post_mark": {}, "failover_ms": 80}) is None       # no outcomes.csv
    # One commit in the second of mark + 5 s: failover_ms places it when it
    # is the first commit after the mark; not when there are two, when the
    # first came earlier, or at 5000 ms itself (cut to the ms).
    assert [late_commit({"fault_injected_at_ms": 120_900, "failover_ms": ms, "post_mark": {
        "post_mark_committed": n, "post_5s_second_committed": n, "post_5s_committed": 0}})
        for n, ms in ((1, 4300), (2, 4300), (1, 3000), (1, 5000), (1, 5001))] == [
        False, None, None, None, True]
    assert late_commit({"post_mark": {}, "failover_ms": None}) is False    # never committed
    assert after_mark({120: 3, 125: 1}, None) == ([3, 1, 1, 0], None)      # the files disagree
    # Two systems pair at equal f (etcd n = 3 and CometBFT n = 4: f = 1),
    # never when a size is unknown (f unknown is not "equal f").
    def key(system, size):
        return tuple({"system": system, "scenario": "baseline", "cluster_size": size,
                      "conflict_ratio": 0.0, "rate_ops_s": 300, "rate_pct": 75,
                      "warmup_secs": 0, "duration_secs": 60, "environment": "aws",
                      "exp": "E1"}.get(k) for k in CELL_KEY)
    assert pairing(key("etcd", 3), key("tendermint", 4)) == (SYSTEM, "rate_pct")
    assert pairing(key("etcd", 3), key("tendermint", 7)) is None
    assert pairing(key("etcd", None), key("tendermint", None)) is None

    root, out = td / "results", td / "out"
    every, e4_runs = [], []
    # E4 (plan exp=E4): Paxos enters through one node, EPaxos round-robin, so
    # routing differs by design. Both run at ONE absolute rate (75 % of the
    # smaller r_max), so rate_pct differs (75 against 56.3): the E4 pair forms
    # on the absolute rate. E1 pairs systems on rate_pct.
    px_load = {"rate_ops_s": 300, "rate_pct": 75}
    ep_load = {"rate_ops_s": 300, "rate_pct": 56.3}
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
        mk_run(d, system="epaxos", tps=[300, 300, 300], lat_values=[2000 + 10 * i] * 1000,
               client_routing="round_robin", extra=ep_load)
        every.append(d)
        e4_runs.append(d)
    # E1 cells at 75 % of each system's own r_max: Paxos at the E4 rate (same
    # identity as its E4 cell but another experiment, so never pooled with
    # it) and EPaxos at 400. They pair for Cliff's delta, but get no
    # Mann-Whitney (not E4).
    for i in range(6):
        for system, rate, base, routing in (("paxos", 300, 1100, "single-entry"),
                                            ("epaxos", 400, 2500, "round_robin")):
            d = root / f"{system}/baseline/size3/e1-{system}-{i}"
            mk_run(d, system=system, tps=[rate] * 3, lat_values=[base + 10 * i] * 100,
                   client_routing=routing, extra={"rate_ops_s": rate, "rate_pct": 75})
            every.append(d)
    # E4 at conflict 50 %: a second Paxos/EPaxos pair, so a second Holm family.
    # The manifests carry the all-outcomes p50/p99 (lane O). Paxos's
    # timed-out ops move its p50 from 1.5 ms (committed) to 4 ms (all), so
    # EPaxos is faster on all outcomes and slower on committed ops only.
    for i in range(6):
        for system, base, p50_all, load, routing in (
                ("paxos", 1500, 4000, px_load, "single-entry"),
                ("epaxos", 3000, 3000, ep_load, "round_robin")):
            d = root / f"{system}/baseline/size3/c50/{system}-c50-{i}"
            mk_run(d, system=system, tps=[load["rate_ops_s"]] * 3, client_routing=routing,
                   lat_values=[base + 10 * i] * 100,
                   extra={**load, "conflict_ratio": 0.5, "p50_all": p50_all + 10 * i,
                          "p99_all": p50_all + 10 * i + 5})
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
    # etcd leader_kill, 6 trials: one never recovered (failover_ms null, and
    # its full window also set failover_censored), one censored (the
    # client's window was full, so its 5000 ms are not a recovery time); two
    # zero-commit gaps (2 s and 1 s) after the kill in the measured window.
    # Run 3 also stalls for 3 s before the kill: not a gap of the fault.
    # E5 after the mark (4.5 s, so from second 4 on): outcomes.csv splits each
    # second by class. Before it one write is REJECTED (pre-mark, not
    # counted); after it 4 in-flight writes end INDETERMINATE at the kill,
    # 1 + i probes of the dead node end REJECTED, and 1 more INDETERMINATE
    # lands in the drain tail (t = 13). Runs 2 and 4 end inside a gap: run 2
    # commits again in the drain tail (t = 14), so its gap is 11-13, 3 s; run
    # 4 never does, so its gap is censored. All but run 5 commit later than
    # 5 s after the mark (second 10 on): they recovered;
    # run 5 has no outcomes.csv (an older harness): unknown, never 0.
    for i, fo in enumerate([800, 900, 1000, 1100, 5000, None]):
        d = root / f"etcd/leader_kill/size3/k{i}"
        tps = ([0 if i == 3 else 5] * 3 + [5, 0, 0, *([5] * 5), 0, 0 if i in (2, 4) else 5]
               + ([0, 5] if i == 2 else []))
        mk_run(d, scenario="leader_kill", tps=tps, duration=13, failover=fo,
               extra={"failover_censored": fo in (5000, None), "fault_injected_at_ms": 4500})
        if i < 5:
            rows = [(c, {1: 1, 5: 1, 11: i}.get(t, 0), {4: 4, 13: 1}.get(t, 0))
                    for t, c in enumerate(tps + [0] * (14 - len(tps)))]
            (d / "outcomes.csv").write_text("t_off,committed,rejected,indeterminate\n" + "".join(
                f"{t},{c},{r},{x}\n" for t, (c, r, x) in enumerate(rows)))
        every.append(d)
    # Systems pair at equal tolerated faults f (crash-fault n = 2f + 1,
    # Byzantine n = 3f + 1), at every load level, whatever their run
    # lengths: E1 at 25 %, etcd n = 3 (200/s, 3 s) against CometBFT n = 4
    # (50/s, 5 s; below 125/s a run measures 15000/r > 120 s). E3 at 100 %:
    # etcd n = 5 against CometBFT n = 7 (f = 2); etcd n = 7 (f = 3) has no
    # partner.
    e3_runs = []
    for i in range(6):
        for system, size, rate, pct_, secs, base, exp in (
                ("etcd", 3, 200, 25, 3, 900, "E1"), ("tendermint", 4, 50, 25, 5, 1_100_000, "E1"),
                ("etcd", 5, 800, 100, 3, 1500, "E3"), ("etcd", 7, 700, 100, 3, 1700, "E3"),
                ("tendermint", 7, 60, 100, 5, 1_300_000, "E3")):
            d = root / f"{system}/baseline/size{size}/{exp}-{pct_}-{system}-n{size}-{i}"
            mk_run(d, system=system, tps=[rate] * secs, lat_values=[base + 10 * i] * 100,
                   extra={"rate_ops_s": rate, "rate_pct": pct_, "cluster_size": size})
            every.append(d)
            if exp == "E3":
                e3_runs.append(d)
    seal(root, root, plan=every, sums=every,
         exp={**{d.name: "E4" for d in e4_runs}, **{f"k{i}": "E5" for i in range(6)},
              **{d.name: "E3" for d in e3_runs}})

    stats = analyse(root, out, include_env=[])
    assert (stats["included"], stats["cells"]) == (77, 13), stats
    cells = {(c["system"], c["conflict"], c["rate"], c["exp"]): c
             for c in csv.DictReader((out / "cells.csv").open())}
    px, ep = cells["paxos", "0.0", "300", "E4"], cells["epaxos", "0.0", "300", "E4"]
    kill = cells["etcd", "0.0", "300", "E5"]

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

    # Cliff's delta for every one-factor pair, within one experiment (or a
    # variant against its baseline, E2 against E1). Systems pair within E1 on
    # rate_pct and within E4 on the absolute rate, whatever their routing;
    # Mann-Whitney + Holm only for the E4 cells of Paxos vs EPaxos. Holm
    # family = the 2 tests (p50, p99) of one pair.
    comps = list(csv.DictReader((out / "comparisons.csv").open()))
    tests = [c for c in comps if c["metric"]]
    sys_p50 = {(c["exp"], c["conflict"], c["rate_a"], c["rate_b"]): c for c in tests
               if c["metric"] == "p50_us" and c["factor"] == "system"}
    assert set(sys_p50) == {("E1", "0.0", "400", "300"), ("E4", "0.5", "300", "300"),
                            ("E1", "0.0", "200", "50"), ("E3", "0.0", "800", "60")}, comps
    assert {(c["factor"], c["exp"], c["basis"]) for c in tests if c["factor"] == "system"} == {
        ("system", "E1", "rate_pct"), ("system", "E3", "rate_pct"), ("system", "E4", "rate")}, comps
    # The size and the run length differ by design and show as _a/_b; the
    # CometBFT runs are slower in every run: delta = -1 (etcd against it).
    m2 = sys_p50["E1", "0.0", "200", "50"]
    assert (m2["a"], m2["b"], m2["size_a"], m2["size_b"], m2["duration_a"], m2["duration_b"],
            m2["rate_pct"], m2["n_a"], m2["n_b"], float(m2["cliffs_delta"])) == (
        "etcd", "tendermint", "3", "4", "3", "5", "25", "6", "6", -1.0), m2
    f2 = sys_p50["E3", "0.0", "800", "60"]
    assert (f2["size_a"], f2["size_b"], f2["rate_pct"]) == ("5", "7", "100"), f2
    assert {c["basis"] for c in tests if c["factor"] == "conflict"} == {"rate_pct"}, comps
    # E4 at c = 0: the old-style EPaxos runs have no all-outcomes values, so
    # there is no test and no delta, never the committed-only values.
    refused = [c for c in comps if c["warning"] and c["conflict"] == "0.0"]
    assert sorted(c["warning"].split(":")[0] for c in refused) == [
        "E4 test refused for p50_us", "E4 test refused for p99_us"], refused
    c50 = sys_p50["E4", "0.5", "300", "300"]
    assert (c50["a"], c50["b"], c50["source"]) == ("epaxos", "paxos", "all"), c50
    assert (c50["client_routing_a"], c50["client_routing_b"], c50["rate_pct_a"],
            c50["rate_pct_b"]) == ("round_robin", "single-entry", "56.3", "75"), c50
    # All outcomes: EPaxos is faster (on committed ops only it would be +1).
    assert (c50["n_a"], c50["n_b"], float(c50["cliffs_delta"])) == ("6", "6", -1.0), c50
    # Both p = 2/924; Holm over the pair's own 2 tests gives 4/924 (a global
    # family would be larger). 3 significant figures, never rounded to 0.
    assert (c50["mwu_p"], c50["holm_p"]) == ("0.00216", "0.00433"), c50
    assert sig(2 / math.comb(40, 20)) == 1.45e-11
    # E4's cells hold E4's runs only: Paxos's E1 cell at the same rate is
    # its own cell.
    assert (px["n"], cells["paxos", "0.0", "300", "E1"]["n"]) == ("6", "6"), cells
    e1 = sys_p50["E1", "0.0", "400", "300"]                     # not E4: no test
    assert (e1["mwu_p"], e1["n_a"], e1["n_b"], e1["source"], e1["points_b"]) == (
        "", "6", "6", "success", "1100|1110|1120|1130|1140|1150"), e1
    # The E4 Paxos cell with no EPaxos partner: a warning row and a warning.
    missing = [c for c in comps if "E4 pair missing" in c["warning"]]
    assert [(c["a"], c["conflict"]) for c in missing] == [("paxos", "0.1")], missing
    assert any("E4 pair missing" in w for w in stats["warnings"]), stats

    # A fault cell under the registered minimum of trials warns (E5: 20).
    assert ("n=6 trials, under the minimum of 20: a limit on the median is Not testable "
            "(PREDICTIONS.md 1.1); 1 of 6 trials never recovered: enough to refute") in kill[
        "warning"], kill
    assert "within 5 s of the mark" not in kill["warning"], kill
    # Failover: ECDF over all trials; the unrecovered and the censored ones
    # count at +inf, and a censored value is never shown as a recovery time.
    # A null failover_ms is a trial that never recovered, whatever the
    # censored flag says: it refutes H-CFT-3 / H-BFT-3, a censored one does not.
    assert (kill["failover_reported_n"], kill["failover_censored_n"],
            kill["failover_unreported_n"], kill["failover_undecided_n"]) == ("4", "1", "1", "0"), kill
    assert kill["failover_ms_all"] == "800|900|1000|1100", kill
    assert float(kill["failover_median_ms"]) == 1000.0, kill     # 3rd of 6
    assert (kill["failover_ci_lo_ms"], kill["failover_ci_hi_ms"]) == ("800", "inf"), kill
    assert kill["failover_p95_ms"] == "inf", kill                # 6th of 6: never recovered
    ecdf = list(csv.DictReader((out / "failover_ecdf.csv").open()))
    assert [(r["failover_ms"], r["ecdf"]) for r in ecdf] == [
        ("800", "0.1667"), ("900", "0.3333"), ("1000", "0.5"), ("1100", "0.6667")], ecdf
    # Zero-commit gaps, for every fault run and only for fault runs: every
    # gap in time order as start:length (a censored last one marked >=), the
    # longest, the count; a gap that ends before the mark's second stands
    # apart and is in none of them; and the outcome classes after the mark.
    runs = list(csv.DictReader((out / "runs.csv").open()))
    fault = {Path(r["dir"]).name: r for r in runs if r["scenario"] == "leader_kill"}
    for r in runs:
        if r["scenario"] != "leader_kill":
            assert (r["zero_gaps_s"], r["zero_gap_longest_s"], r["post_mark_rejected"]) == (
                "", "", ""), r
    assert {name: (r["zero_gaps_s"], r["zero_gap_longest_s"], r["zero_gap_count"],
                   r["zero_gap_censored"]) for name, r in fault.items()} == {
        **{f"k{i}": ("4:2|11:1", "2", "2", "False") for i in (0, 1, 3, 5)},
        "k2": ("4:2|11:3", "3", "2", "False"),
        "k4": ("4:2|11:>=2", "2", "2", "True")}, fault
    assert {n: r["zero_gaps_premark_s"] for n, r in fault.items() if r["zero_gaps_premark_s"]} == {
        "k3": "0:3"}, fault
    assert {r["fault_injected_at_ms"] for r in runs} == {"4500", ""}, runs
    # The gap counts whole seconds, so its resolution stands beside it, and a
    # longest gap below failover_ms says so (review 22 Dec, 11): k4 has 2 s
    # and more against 5000 ms.
    assert {n: r["zero_gap_note"] for n, r in fault.items()} == {
        **{f"k{i}": "whole seconds: a stall of 2 to 4 s" for i in (0, 1, 3, 5)},
        "k2": "whole seconds: a stall of 3 to 5 s",
        "k4": "whole seconds: a stall of more than 2 s; below failover_ms"}, fault
    assert kill["zero_gap_note"] == (
        "whole seconds: k s is a stall of k to k + 2 s; >=k s, a stall of more than k s; the "
        "longest gap is below failover_ms in 1 of 6 trials"), kill
    assert [(fault[f"k{i}"]["post_mark_committed"], fault[f"k{i}"]["post_mark_rejected"],
             fault[f"k{i}"]["post_mark_indeterminate"]) for i in range(6)] == [
        ("30", "1", "5"), ("30", "2", "5"), ("30", "3", "5"), ("30", "4", "5"),
        ("25", "5", "5"), ("", "", "")], fault
    # Commits of the whole second that contains the mark can be from before
    # the kill, so they stand apart; the kill ends in-flight writes in that
    # same second, so rejected and indeterminate count from it. H-CFT-1b:
    # the mark is at 4.5 s, so mark + 5 s falls in second 9.
    assert [(fault[f"k{i}"]["mark_second_committed"], fault[f"k{i}"]["post_5s_second_committed"],
             fault[f"k{i}"]["post_5s_committed"]) for i in range(6)] == [
        ("0", "5", "10"), ("0", "5", "10"), ("0", "5", "10"), ("0", "5", "10"),
        ("0", "5", "5"), ("", "", "")], fault
    assert [fault[f"k{i}"]["recovery"] for i in range(6)] == [
        "recovered"] * 4 + ["censored", "never"], fault
    assert {r["recovery"] for r in runs if r["scenario"] == "baseline"} == {""}, runs
    # Per cell: the trials that commit later than mark + 5 s, and those the
    # files cannot decide; run 5 has no outcomes.csv, but its null
    # failover_ms says that no commit followed the mark.
    assert (kill["post_5s_trials_n"], kill["post_5s_undecided_n"],
            kill["post_5s_committed_points"]) == ("5", "0", "5|10|10|10|10|?"), kill
    # failover_ms against the counts after the mark: absent is not null, a
    # null one with commits after the mark contradicts itself (undecided when
    # they come later than 5 s), and commits only within 5 s of the mark are
    # no recovery.
    def after(within, later):
        return {"post_mark_committed": within + later, "post_5s_second_committed": 0,
                "post_5s_committed": later}
    trials = [{"run_id": "ok", "failover_ms": 800, "post_mark": after(1, 2)},
              {"run_id": "absent", "failover_ms": None, "failover_absent": True,
               "post_mark": after(0, 0)},
              {"run_id": "null", "failover_ms": None, "post_mark": after(0, 1)},
              {"run_id": "never", "failover_ms": None, "post_mark": after(0, 0)},
              {"run_id": "brief", "failover_ms": 90, "post_mark": after(3, 0)}]
    assert failover_doubt(trials) == (
        "failover_ms absent from the manifest, read as never recovered: absent; failover_ms null "
        "although writes commit after the mark: null; commits only within 5 s of the mark, counted "
        "as never recovered: brief; undecided, in no failover value and no gap: null"), \
        failover_doubt(trials)
    assert failover_doubt(trials[:1] + trials[3:4]) == ""
    # Table 6.8: a median of 0 counted seconds is a stall of less than 2 s,
    # never "0 s"; a lower bound of 0 and every other value print as they are.
    def gap_text(*obs):
        return gap_tex([{"throughput": {"zero_gap_longest_s": s, "zero_gap_censored": c,
                                        "zero_gaps_s": [(9, s)] if s else []}} for s, c in obs],
                       "src")[0]
    assert (gap_text((0, False), (0, False), (4, False)), gap_text((3, False)),
            gap_text((0, True)), gap_text((11, True))) == (
        "\\ensuremath{<}2\\,s", "3\\,s", "\\ensuremath{\\geq}0\\,s (1 of 1 censored)",
        "\\ensuremath{\\geq}11\\,s (1 of 1 censored)")
    # Per cell: the lower median (failover's ECDF rule), its order-statistic
    # CI, the raw points (a censored one marked >=) and the censored count;
    # and the whole gap distribution, every gap of every trial.
    assert (kill["zero_gap_median_s"], kill["zero_gap_ci_lo_s"], kill["zero_gap_ci_hi_s"],
            kill["zero_gap_points_s"], kill["zero_gap_censored_n"]) == (
        "2", "2", ">=3", "2|2|2|2|>=2|3", "1"), kill
    assert (kill["zero_gaps_all_s"], kill["zero_gaps_all_n"]) == (
        "1|1|1|1|2|2|2|2|2|2|>=2|3", "12"), kill
    # The manifest's outcome fields (lane O's names) pass through when
    # present; absent ones stay blank ("not measured").
    assert {r["p99_success"] for r in runs if r["system"] == "paxos"} >= {"1000", "100000"}
    assert {"timed_out_after_warmup", "non_committed_rate", "failover_censored",
            "p50_all"} <= set(runs[0])
    assert "unsent" not in runs[0], list(runs[0])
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
    # An empty timed-out histogram (a run with no timeout) does not move the
    # smallest timed-out value of the others (review 22 Dec, 17).
    write_hlog(td / "none.hlog", [])
    write_hlog(td / "timed.hlog", [5_000_000] * 3)
    for order in (("timed", "none"), ("none", "timed")):
        h = merged_hlogs([td / f"{name}.hlog" for name in order])
        assert (h.get_total_count(), h.get_min_value()) == (3, 4997120), (order, h.get_min_value())
    mean_p99 = statistics.fmean(float(v) for v in px["p99_success_points_us"].split("|"))
    assert float(px["lat_p99_us"]) == 1050.0 and mean_p99 > 17_000, (px, mean_p99)
    assert px["timedout_share"] == str(round(60 / 6060, 4)), px
    assert float(px["lat_all_p99_us"]) > 99_000, px     # the merged tail moves
    assert ep["timedout_share"] == "" and ep["lat_p50_us"] != "", ep
    shares = {(r["timedout_n"], r["timedout_share"]) for r in runs
              if r["system"] == "paxos" and r["conflict_ratio"] == "0.0" and r["exp"] == "E4"}
    assert shares == {("10", "0.0099")}, shares
    # The timed-out count, and the share beside the comparison percentiles.
    assert (px["timedout_n"], ep["timedout_n"]) == ("60", ""), (px, ep)
    assert (c50["timedout_share_a"], c50["timedout_share_b"]) == ("", ""), c50


def selftest_fault_second(td: Path):
    """Review of w/analysis-fix, M1: the mark is the RETURN of docker kill,
    which can come seconds after the kill, so the gaps of the fault count
    from the second of the kill (fault_second), not of the mark."""
    root, out = td / "lag", td / "out-lag"
    tps = {"late-return": [0 if t in (21, 22) else 5 for t in range(30)],
           # 172449Z etcd: the injection itself was late, and an 8 s stall
           # ended before the kill: not a gap of the fault. Nor is the stall in
           # 22, between the planned fault time (20) and the kill event (24).
           "late-kill": [0 if t in (*range(12, 20), 22, 25) else 5 for t in range(30)]}
    tps["no-event"] = tps["no-event-no-plan"] = tps["late-return"]
    kill = {"late-return": 20, "late-kill": 24}       # the event, whole seconds after the start
    for name, series in tps.items():
        mk_run(root / name, scenario="leader_kill", tps=series, warmup=5, failover=300,
               kill=kill.get(name), extra={
                   "fault_injected_at_ms": 24_803 if name == "late-kill" else 23_600,
                   **({} if name == "no-event-no-plan" else {"fault_at_secs": 20})})
    dirs = [root / name for name in tps]
    seal(root, root, plan=dirs, sums=dirs, exp={d.name: "E5" for d in dirs})
    stats = analyse(root, out, include_env=[])
    runs = {r["run_id"]: r for r in csv.DictReader((out / "runs.csv").open())}
    assert {n: (r["zero_gaps_s"], r["zero_gaps_premark_s"], r["zero_gap_longest_s"])
            for n, r in runs.items()} == {
        "late-return": ("21:2", "", "2"), "late-kill": ("25:1", "12:8|22:1", "1"),
        # Without the event: from the planned fault time, else from the mark.
        "no-event": ("21:2", "", "2"), "no-event-no-plan": ("", "21:2", "0")}, runs
    # The lag: the mark minus the docker event (start 0.123 s into its second).
    assert {n: r["kill_to_mark_ms"] for n, r in runs.items()} == {
        "late-return": "3723", "late-kill": "926", "no-event": "", "no-event-no-plan": ""}, runs
    cell, = csv.DictReader((out / "cells.csv").open())
    assert ("no docker kill event: no-event (gaps from fault_at_secs), no-event-no-plan (gaps from "
            "the mark: a stall that ended before it is not counted)") in cell["warning"], cell
    assert any("no docker kill event" in w for w in stats["warnings"]), stats


def kill_trial(d, system="etcd", size=3, gates=(), after=0, fo=None, die=1, kill=1,
               mark=10_400, commits=None, outcomes=True):
    """A 30 s run, killed at 10 s, with `after` commits in each second
    from 11 on (commits: {second: n} replaces some)."""
    tps = [(commits or {}).get(t, 5 if t <= 10 else after) for t in range(30)]
    mk_run(d, system=system, scenario="leader_kill", tps=tps, warmup=2, failover=fo,
           p50=7 if gates else 1, gates=gates,
           extra={"fault_injected_at_ms": mark, "fault_at_secs": 10, "cluster_size": size})
    (d / "events").mkdir()
    name_of = {"etcd": "etcd", "tendermint": "tm"}[system]
    (d / "events" / "10.0.0.11.txt").write_text("".join(
        f"{1_798_279_210} thesis-{name_of}{k} {action}\n"
        for k, action in ((kill, "kill"), (die, "die")) if k))
    if outcomes:
        (d / "outcomes.csv").write_text("t_off,committed,rejected,indeterminate\n" + "".join(
            f"{t},{c},0,0\n" for t, c in enumerate(tps)))


def selftest_gate_trials(td: Path):
    """Review of w/analysis-fix, M2, and PREDICTIONS.md 1.1: a cluster that
    never recovers can fail the gate fault_ground_truth for that reason
    alone. Such a trial counts as one that never recovered, in the failover
    values only and never in silence; every other excluded fault run stays
    out and is listed."""
    root, out, dirs, target = td / "gate", td / "out-gate", [], {}

    def trial(name, node="leader", **kw):
        kill_trial(root / name, **kw)
        dirs.append(root / name)
        target[name] = node

    for i in range(19):
        trial(f"ok{i:02}", after=5, fo=1000 + i)
    gate = ("fault_ground_truth",)
    trial("never", gates=gate)                                   # all three conditions hold
    trial("two-gates", gates=(*gate, "loadgen_cpu"))
    trial("recovered", gates=gate, after=5, fo=700)
    trial("no-die", gates=gate, die=None)
    trial("other-died", gates=gate, die=2)
    trial("no-outcomes", gates=gate, outcomes=False)
    # CometBFT: the plan names the node. No valid trial in this cell at all.
    trial("tm-never", system="tendermint", size=4, gates=gate, node="2", kill=2, die=2)
    trial("tm-other", system="tendermint", size=4, gates=gate, node="3", kill=2, die=2)
    seal(root, root, plan=dirs, sums=dirs, exp={d.name: "E5" for d in dirs}, target=target)
    stats = analyse(root, out, include_env=[])
    assert (stats["included"], stats["excluded"]) == (21, 6), stats
    cells = {c["system"]: c for c in csv.DictReader((out / "cells.csv").open())}
    etcd, tm = cells["etcd"], cells["tendermint"]
    # 19 valid trials and this one: 20, refuted and not "Not testable".
    assert (etcd["n"], etcd["failover_reported_n"], etcd["failover_censored_n"],
            etcd["failover_unreported_n"], etcd["failover_gate_n"]) == ("20", "19", "0", "1", "1"), etcd
    assert "Not testable" not in etcd["warning"], etcd
    # The median is the 10th of 20 (of 19 it is the 10th too), p95 the 19th,
    # its interval the 6th and the 15th; the gap is a lower bound.
    assert (etcd["failover_median_ms"], etcd["failover_p95_ms"], etcd["failover_ci_lo_ms"],
            etcd["failover_ci_hi_ms"]) == ("1009", "1018", "1005", "1014"), etcd
    assert etcd["zero_gap_points_s"] == "|".join(["0"] * 19 + [">=19"]), etcd
    ecdf = [r["ecdf"] for r in csv.DictReader((out / "failover_ecdf.csv").open())]
    assert ecdf[-1] == "0.95" and len(ecdf) == 19, ecdf
    # Nothing else: no throughput, no latency.
    assert (etcd["tp_points"], etcd["p50_points_us"]) == (
        "|".join(["5.0"] * 19), "|".join(["1"] * 19)), etcd
    assert (tm["n"], tm["failover_unreported_n"], tm["failover_gate_n"], tm["failover_median_ms"],
            tm["tp_points"], tm["p50_points_us"]) == ("1", "1", "1", "inf", "", ""), tm
    # Visible: runs.csv, the warnings, and the excluded ones by name.
    runs = {r["run_id"]: r["failover_only"] for r in csv.DictReader((out / "runs.csv").open())}
    assert {k for k, v in runs.items() if v} == {"never", "tm-never"}, runs
    assert "fault_ground_truth" in runs["never"], runs
    for cell, name in ((etcd, "never"), (tm, "tm-never")):
        assert f"1 trial that failed only fault_ground_truth counts as never recovered: {name}" in \
            cell["warning"], cell
        assert any(f"never recovered: {name}" in w for w in stats["warnings"]), stats
    listed = dict(e.split(" ", 1) for e in etcd["excluded_fault_runs"].split("|"))
    assert set(listed) == {"two-gates", "recovered", "no-die", "other-died", "no-outcomes"}, listed
    assert listed["two-gates"] == ("(failed gates: fault_ground_truth, loadgen_cpu; no failover_ms; "
                                   "docker events: thesis-etcd1 kill, thesis-etcd1 die)"), listed
    assert "docker events: thesis-etcd1 kill)" in listed["no-die"], listed
    # Why 1.1 does not count it as a trial that never recovered.
    assert "not counted as never recovered: no die event of the target node;" in listed["other-died"], listed
    assert "not counted as never recovered: no outcomes.csv to confirm it;" in listed["no-outcomes"], listed
    assert tm["excluded_fault_runs"].startswith("tm-other (failed gates: fault_ground_truth;"), tm
    # A warning for each that shows no recovery; "recovered" did recover.
    shown = etcd["warning"].split("excluded, no recovery shown: ")[1]
    assert {n for n in listed if f"{n} (" in shown} == set(listed) - {"recovered"}, etcd
    why = {Path(r["dir"]).name: r["reason"] for r in csv.DictReader((out / "excluded.csv").open())}
    assert {n: r.rsplit("1.1): ", 1)[-1] for n, r in why.items() if n != "two-gates"} == {
        "recovered": "a write commits later than 5 s after the mark",
        "no-die": "no die event of the target node", "other-died": "no die event of the target node",
        "tm-other": "no die event of the target node",
        "no-outcomes": "no outcomes.csv to confirm it"}, why
    if HdrHistogram is None:
        return
    # The number stands beside the values in the register's source text.
    meas = td / "gate.tex"
    keys = ("etcd.failover.p50", "etcd.failover.p50.hi", "etcd.failover.p95", "etcd.failover.gap",
            "tendermint.failover.gap")
    meas.write_text("".join(f"\\pendingmeasurement{{{k}}}\n" for k in keys))
    analyse(root, out, include_env=[], write_meas=meas)
    status = {r["key"]: r for r in csv.DictReader((out / "meas.csv").open())}
    for key in keys:
        assert status[key]["status"] == "filled", status[key]
        assert "never recovered: " + ("tm-" if key[0] == "t" else "") + "never" in \
            status[key]["source"], status[key]
    # Every second from the kill on has a commit in 19 of the 20 trials.
    assert (status["etcd.failover.gap"]["value"], status["tendermint.failover.gap"]["value"]) == (
        "\\ensuremath{<}2\\,s", "\\ensuremath{\\geq}19\\,s (1 of 1 censored)"), status
    assert "points 0|0|" in status["etcd.failover.gap"]["source"], status


def selftest_five_seconds(td: Path):
    """PREDICTIONS.md 1.1, "Commits only within 5 s are not a recovery", for
    etcd and CometBFT: the kill is in second 10 and the mark at 10.4 s, so
    second 15 holds the limit."""
    root, out, dirs = td / "five", td / "out-five", []

    def trial(name, **kw):
        kill_trial(root / name, **kw)
        dirs.append(root / name)

    gate = ("fault_ground_truth",)
    # 14 trials recover. Four never do: a write commits only just after the
    # kill, in a valid trial and in one that failed the gate; only between
    # the kill and the mark; only at 15.1 s, which failover_ms places before
    # the limit. One is undecided: two commits in second 15.
    for i in range(14):
        trial(f"ok{i:02}", after=5, fo=1000 + 10 * i)
    trial("halts", commits={11: 3}, fo=90)
    trial("in-flight", gates=gate, commits={11: 3}, fo=90)
    trial("late-mark", gates=gate, mark=13_400, commits={12: 1})
    trial("placed", commits={15: 1}, fo=4700)
    trial("unplaced", commits={11: 1, 15: 2}, fo=90)
    # Out: the same with the gate failed, and one that commits at 16 s.
    trial("gate-unplaced", gates=gate, commits={11: 1, 15: 2}, fo=90)
    trial("gate-late", gates=gate, commits={11: 1, 16: 1}, fo=90)
    seal(root, root, plan=dirs, sums=dirs, exp={d.name: "E5" for d in dirs},
         target={d.name: "leader" for d in dirs})
    stats = analyse(root, out, include_env=[])
    assert (stats["included"], stats["excluded"]) == (19, 2), stats
    five, = csv.DictReader((out / "cells.csv").open())
    # 18 of the 19 trials are decided. The median is the 9th of 18, its
    # interval the 5th and the 14th (coverage 96.9 %), p95 the 18th, which
    # never recovered; the curve ends at 14 / 18.
    assert (five["n"], five["failover_reported_n"], five["failover_censored_n"],
            five["failover_unreported_n"], five["failover_undecided_n"], five["failover_gate_n"]) == (
        "19", "14", "0", "4", "1", "2"), five
    assert (five["failover_median_ms"], five["failover_p95_ms"], five["failover_ci_lo_ms"],
            five["failover_ci_hi_ms"]) == ("1080", "inf", "1040", "1130"), five
    ecdf = [r["ecdf"] for r in csv.DictReader((out / "failover_ecdf.csv").open())]
    assert ecdf[-1] == "0.7778" and len(ecdf) == 14, ecdf
    # Gaps from the second of the kill (10): 12-29, 12-29, 13-29 and 16-29,
    # all open. The undecided trial's 14 s is not there.
    assert five["zero_gap_points_s"] == "|".join(["0"] * 14 + [">=14", ">=17", ">=18", ">=18"]), five
    assert five["zero_gap_censored_n"] == "4", five
    # A valid trial keeps its throughput, whatever its end: 14 + 3.
    assert len(five["tp_points"].split("|")) == 17, five
    for said in ("4 of 19 trials never recovered: enough to refute (PREDICTIONS.md 1.1): halts, "
                 "in-flight, late-mark, placed; 1 of 19 "
                 "trials undecided: n=18 decided, under the minimum of 20: a limit on the median is "
                 "Not testable (PREDICTIONS.md 1.1)",
                 "commits only within 5 s of the mark, counted as never recovered: halts, in-flight, "
                 "placed; undecided, in no failover value and no gap: unplaced",
                 "2 trials that failed only fault_ground_truth count as never recovered: in-flight, "
                 "late-mark"):
        assert said in five["warning"], (said, five["warning"])
    ends = {r["run_id"]: r["recovery"] for r in csv.DictReader((out / "runs.csv").open())}
    assert {k: ends[k] for k in ("ok00", "halts", "in-flight", "late-mark", "placed",
                                 "unplaced")} == {
        "ok00": "recovered", "halts": "never", "in-flight": "never",
        "late-mark": "never", "placed": "never", "unplaced": "undecided"}, ends
    why = {Path(r["dir"]).name: r["reason"].rsplit("1.1): ", 1)[-1]
           for r in csv.DictReader((out / "excluded.csv").open())}
    assert why == {"gate-late": "a write commits later than 5 s after the mark",
                   "gate-unplaced": "undecided: the files do not place the last commits before or "
                                    "after mark + 5 s"}, why
    for name in why:
        assert f"{name} (failed gates: fault_ground_truth; failover_ms 90" in \
            five["excluded_fault_runs"], five
    if HdrHistogram is None:
        return
    meas = td / "five.tex"
    want = {"etcd.failover.p50": "1\\,080", "etcd.failover.p50.lo": "1\\,040",
            "etcd.failover.p50.hi": "1\\,130", "etcd.failover.p95": "unknown",
            "etcd.failover.gap": "\\ensuremath{<}2\\,s"}
    meas.write_text("".join(f"\\pendingmeasurement{{{k}}}\n" for k in want))
    analyse(root, out, include_env=[], write_meas=meas)
    got = {r["key"]: r for r in csv.DictReader((out / "meas.csv").open())}
    assert {k: got[k]["value"] for k in want} == want, got
    assert "4 never recovered, 0 censored of 18" in got["etcd.failover.p95"]["source"], got
    assert "undecided, in no failover value and no gap: unplaced" in got["etcd.failover.p50"][
        "source"], got
    # The register's R >= 6 counts the decided trials: 5 of these 6.
    few = [root / name for name in ("ok00", "ok01", "ok02", "ok03", "ok04", "unplaced")]
    seal(root, root, plan=few, sums=few, exp={d.name: "E5" for d in few})
    analyse(root, out, include_env=[], write_meas=meas)
    got = {r["key"]: r for r in csv.DictReader((out / "meas.csv").open())}
    assert (got["etcd.failover.p50"]["status"], got["etcd.failover.p50"]["reason"]) == (
        "pending", "5 decided trials of 6"), got


FIXTURE_FP = "9c833e1e9aba"
# Seven nodes, as node_facts.sh records them: node k's fsync p50 is k ms
# and its p99 10 k ms; the RTT from node i to node j is 0.05 + 0.01 |i - j|
# ms ("-" for the node itself).
NODE_FACTS = ("node\tip\tserver_type\tcpu_model\tvcpus\tram_mib\tkernel\thw_fingerprint\t"
              "fsync_p50_us\tfsync_p99_us\trtt_avg_ms\n" + "".join(
                  f"{k}\t10.0.0.{10 + k}\tccx13\tAMD EPYC\t2\t7820\t6.8.0\t{FIXTURE_FP}\t"
                  f"{1000 * k}\t{10_000 * k}\t"
                  + ",".join(f"{j}=" + ("-" if j == k else f"{0.05 + 0.01 * abs(j - k):.3f}")
                             for j in range(1, 8)) + "\n" for k in range(1, 8)))
MEAS_FIXTURE = r"""%  HOW TO FILL ONE IN
%    \pendingmeasurement{raft.throughput.n3}          <- before
%    \declaremeasurement{raft.throughput.n3}{12\,400} <- after
\pendingmeasurement{etcd.tput.n3}         % etcd (Raft), 3 nodes
\pendingmeasurement{pilot.rmax.etcd.n3}
\pendingmeasurement{pilot.window.etcd.n3}
\pendingmeasurement{pilot.rmax.etcd.n5}
\pendingmeasurement{pilot.ratio.etcd.n3n7}
\pendingmeasurement{pilot.ratio.etcd.n3n5}
\pendingmeasurement{scaling.etcd.dropn3n7pct}
\pendingmeasurement{etcd.p50.n3}
\declaremeasurement{etcd.p99.n3}{99}      % stale value: a rerun rewrites it
\pendingmeasurement{etcd.p999.n3}
\pendingmeasurement{etcd.timedout.n3}
\pendingmeasurement{paxos.p50.c50}
\pendingmeasurement{paxos.timedout.c50}
\pendingmeasurement{etcd.p50.n3.rmax}
\pendingmeasurement{paxos.p50.n3}
\pendingmeasurement{paxos.p50.c0}
\pendingmeasurement{epaxos.p50.c0}
\pendingmeasurement{tendermint.p50.n4}
\pendingmeasurement{etcd.p50.nofsync}
\pendingmeasurement{e2.delta.p50.nofsync}
\pendingmeasurement{e2.delta.p50.nofsync.paxos}
\pendingmeasurement{e2.flushshare.p50}
\pendingmeasurement{e2.flushshare.p50.lo}
\pendingmeasurement{e2.flushshare.p50.hi}
\pendingmeasurement{e1.delta.p50.etcd.paxos}
\pendingmeasurement{e3.delta.p50.etcd.n3n7}
\pendingmeasurement{e4.delta.p50.c50}
\pendingmeasurement{e4.pholm.p50.c50}
\pendingmeasurement{e4.delta.p50.c0}
\pendingmeasurement{etcd.failover.p50}
\pendingmeasurement{etcd.failover.p50.lo}
\pendingmeasurement{etcd.failover.p50.hi}
\pendingmeasurement{etcd.failover.p95}
\pendingmeasurement{etcd.failover.gap}
\pendingmeasurement{paxos.failover.gap}
\pendingmeasurement{epaxos.tput.n3}
\pendingmeasurement{etcd.tpcpu.n3.rmax}
\pendingmeasurement{etcd.tpcpu.n7.rmax}
\pendingmeasurement{paxos.cpu.leader.n3.rmax}
\pendingmeasurement{paxos.cpu.follower.n3.rmax}
\pendingmeasurement{e1.delta.cpu.paxos.leader}
\pendingmeasurement{tendermint.blockintvl.n4.rmax}
\pendingmeasurement{tendermint.blockintvl.n4}
\pendingmeasurement{etcd.cpu.leader.n3.rmax}
\declaremeasurement{env.vm.spec}{\textbf{2} vCPU}
\pendingmeasurement{env.fsync.p50}
\pendingmeasurement{env.fsync.p99}
\pendingmeasurement{env.rtt}
"""


def selftest_outputs(td: Path):
    """3.3: --write-meas rewrites measurement lines in place (never adds or
    removes a key) from the right cells, and the PDF figures build. Works on
    a fixture copy of measurements.tex, never on the thesis's file. The plan
    is gen_plan.py's: each run names the one experiment that asked for it,
    so a cell that two experiments share holds runs of both."""
    root, every, plan = td / "results", [], {}

    def cell(name, n, system="etcd", lat=1000, rate=300, rate_pct=75, exp="E1",
             size=3, conflict=0.0, durability=None, routing=None, scenario="baseline",
             failovers=None, cpu=None, timeouts=None, ops=100, tps=None, warmup=0, mark=None):
        """mark: the fault mark in ms, with the outcomes.csv of tps."""
        for i in range(n):
            d = root / f"{name}-{i}"
            node_cpu, hosts = cpu(i) if cpu else (None, None)
            mk_run(d, system=system, scenario=scenario, tps=tps(i) if tps else [rate] * 3,
                   warmup=warmup,
                   lat_values=[lat + 10 * i] * ops,
                   timedout_values=timeouts(i) if timeouts else [5_000_000],
                   durability=durability, client_routing=routing,
                   failover=failovers[i] if failovers else None, cpu=node_cpu, events=hosts,
                   extra={"rate_ops_s": rate, "rate_pct": rate_pct, "cluster_size": size,
                          "conflict_ratio": conflict,
                          "hw_fingerprint_record": {str(k): FIXTURE_FP
                                                    for k in range(1, size + 1)},
                          **({} if mark is None else {"fault_injected_at_ms": mark})})
            if mark is not None:
                (d / "outcomes.csv").write_text("t_off,committed,rejected,indeterminate\n" + "".join(
                    f"{t},{c},0,0\n" for t, c in enumerate(tps(i))))
            every.append(d)
            plan[d.name] = exp

    etcd = {"durability": "fsync", "routing": "round_robin"}
    # 3.4: the three cluster nodes (events/ names them) are busy 0.5, 0.3 and
    # 0.2 + 0.05 i: aggregate CPU 100 + 5 i %, so 1000 ops/s gives 1000 /
    # (100 + 5 i) ops/s per CPU %. The loadgen (.20), an idle 4th consensus
    # node (.14) and the sample after the run must not count.
    nodes = ["10.0.0.11", "10.0.0.12", "10.0.0.13"]

    def cpu3(i):
        return ({"10.0.0.11": 0.5, "10.0.0.12": 0.3, "10.0.0.13": 0.2 + 0.05 * i,
                 "10.0.0.14": 0.02, "10.0.0.20": 0.9}, nodes)
    # 60 s runs: the samples whose 30 s rate window lies wholly in the
    # measured window are t = start + 30 .. start + 60, 7 at the 5 s step.
    cell("etcd-rmax", 6, rate=1000, rate_pct=100, cpu=cpu3, tps=lambda i: [1000] * 60,
         **etcd)                                                      # E1 r_max cell
    # Unknown, never a guess: run 0 names 2 of its 7 nodes in events/, run 1
    # names 7 but one has no samples, run 2 has a node with 5 of its 7
    # samples (71 % < 80 %); runs 4 and 5 have no metrics/. Run 3 has a node
    # with 6 of 7 (86 %): it counts, 7 x 50 % = 350 %.
    seven = [f"10.0.1.{k}" for k in range(1, 8)]
    cell("etcd-n7-rmax", 6, lat=1200, rate=800, rate_pct=100, size=7, exp="E3",
         cpu=lambda i: (({h: 0.5 for h in seven}, seven[:2]) if i == 0 else
                        ({h: 0.5 for h in seven[1:]}, seven) if i == 1 else
                        ({h: 0.5 for h in seven}, seven) if i in (2, 3) else (None, None)),
         tps=lambda i: [800] * 60, **etcd)
    for i, drop in ((2, (40, 45)), (3, (40,))):
        f = root / f"etcd-n7-rmax-{i}" / "metrics" / "node_cpu.csv"
        gone = {f"{1_798_279_200 + t},-,instance=10.0.1.7:9100,0.5" for t in drop}
        f.write_text("".join(ln + "\n" for ln in f.read_text().splitlines() if ln not in gone))
    # H-CFT-1a: Paxos's leader is node 1, the lowest private IP (D33; the
    # probe write makes endpoint 0 the leader, PaxiDriver F24): busy 0.6 +
    # 0.01 i against followers 0.30 and 0.35, so leader 60 + i %, busier
    # follower 35 %, delta +1.
    cell("paxos-rmax", 6, system="paxos", rate=900, rate_pct=100, routing="single-entry",
         cpu=lambda i: ({"10.0.0.11": 0.6 + 0.01 * i, "10.0.0.12": 0.3, "10.0.0.13": 0.35},
                        nodes), tps=lambda i: [900] * 60)
    # The review's case (M1): 999 committed ops near 2 ms and 2 timed out at
    # 5.21 s per run (0.2 %, under the 1 % gate). p99.9 lands on a timed-out
    # op: a lower bound, never a latency.
    cell("etcd-75", 6, lat=2000, rate=750, ops=999, timeouts=lambda i: [5_210_000] * 2,
         **etcd)
    cell("etcd-nofsync", 6, lat=1500, rate=750, exp="E2", durability="no-fsync",
         routing="round_robin")
    # E4 runs Paxos and EPaxos at one absolute rate (gen_plan shared_rate):
    # 75 % of Paxos's r_max, 56.3 % of EPaxos's. Paxos's E4 c = 0 runs have
    # the configuration of its E1 75 % cell, but another experiment: E1 keys
    # read the 6 E1 runs, E4 keys the E4 runs.
    cell("paxos-75", 6, system="paxos", routing="single-entry")
    cell("paxos-c0", 6, system="paxos", lat=9000, routing="single-entry", exp="E4")
    cell("epaxos-c0", 5, system="epaxos", lat=2000, rate_pct=56.3, routing="round_robin",
         exp="E4")                                                             # R=5
    # Paxos at c = 50 %: 150 of 250 ops timed out (at 5 s + 0.1 i s), so each
    # run's all-outcomes p50 (from its two .hlog files; no p50_all in these
    # manifests) is a timed-out value: EPaxos is faster on all outcomes.
    cell("paxos-c50", 6, system="paxos", lat=1500, conflict=0.5, routing="single-entry",
         exp="E4", timeouts=lambda i: [5_000_000 + 100_000 * i] * 150)
    cell("epaxos-c50", 6, system="epaxos", lat=3000, rate_pct=56.3, conflict=0.5,
         routing="round_robin", exp="E4")
    # Two E1 CometBFT cells at 75 % (a plan error): ambiguous, never a guess.
    cell("tm-a", 6, system="tendermint", rate=100, size=4)
    cell("tm-b", 6, system="tendermint", rate=120, size=4)
    # H-BFT-1's mechanism: CometBFT's r_max cell (133/s, rates.json's r_max)
    # with the chain height of 4 validators every 5 s over a 60 s run with
    # a 30 s warmup. In the warmup every run makes a block every 0.5 s; in
    # the measured window [30, 60] s run i makes one every 1.0, 1.2, 1.5,
    # 2.0, 2.5, 3.0 s: 30 .. 10 blocks, a mean interval of 1000 .. 3000 ms
    # (median 1750). Node 4 lags one block at the last step, and a stale
    # series of an old chain stays at 500: the median over the nodes keeps
    # the interval exact.
    cell("tm-rmax", 6, system="tendermint", rate=133, rate_pct=100, size=4,
         tps=lambda i: [133] * 60, warmup=30)
    for i, every_s in enumerate((1.0, 1.2, 1.5, 2.0, 2.5, 3.0)):
        start, rows = 1_798_279_200, []
        for t in range(0, 61, 5):
            for k in range(1, 5):
                h = (2 * t if t <= 30 else 60 + int((t - 30) / every_s)) - (k == 4 and t == 60)
                rows.append(f"{start + t},-,__name__=cometbft_consensus_height chain_id=c{i} "
                            f"instance=10.0.0.1{k} job=cometbft,{h}")
            rows.append(f"{start + t},-,__name__=cometbft_consensus_height chain_id=old "
                        f"instance=10.0.0.15 job=cometbft,500")
        d = root / f"tm-rmax-{i}" / "metrics"
        d.mkdir()
        (d / "cmt_height.csv").write_text("t_unix,t_iso,series,value\n" + "\n".join(rows) + "\n")
    # E5: etcd's longest zero-commit gaps are 1 .. 4 s, then two trials that
    # never commit again (the lower median of 6 is the 3rd); Paxos (3 trials, Paxi has no failure detector) never
    # commits again: 10, 11 and 12 s to the end of the window, all censored.
    cell("etcd-kill", 6, scenario="leader_kill", rate=500, rate_pct=50, exp="E5",
         failovers=[800, 900, 1000, 1100, None, None],
         tps=lambda i: [500] + ([0] * (i + 1) + [500] * (6 - i) if i < 4 else [0] * 7),
         mark=1000, **etcd)
    cell("paxos-kill", 3, system="paxos", scenario="leader_kill", rate=300, rate_pct=50,
         exp="E5", routing="single-entry", tps=lambda i: [300] * (4 - i) + [0] * (10 + i))
    seal(root, root, plan=every, sums=every, exp=plan)
    # The testbed record (scripts/node_facts.sh), beside results/ as
    # collect.sh leaves it: fsync p50 / p99 in us and the RTT row in ms.
    (td / "provenance").mkdir()
    (td / "provenance" / "node_facts.tsv").write_text(NODE_FACTS)

    meas = td / "measurements.tex"
    meas.write_text(MEAS_FIXTURE)
    # --write-meas never runs with another environment admitted, nor
    # without the pooled percentiles.
    refusals = [({"include_env": ["compose"]}, "--include-env")]
    if HdrHistogram is None:
        refusals.append(({"include_env": []}, "hdrhistogram"))
    for kw, why in refusals:
        try:
            analyse(root, td / "out-refused", write_meas=meas, **kw)
            raise AssertionError(f"--write-meas ran ({why})")
        except SystemExit as e:
            assert why in str(e), e
    assert meas.read_text() == MEAS_FIXTURE and not (td / "out-refused").exists()
    # A register this parser might misread is refused, untouched (thesis
    # data-check's rule: every declaration, comments stripped, honouring \%).
    good = "% e.g. \\pendingmeasurement{x} in a comment, 50\\% sure\n"
    for text, why in (
            ("  \\pendingmeasurement{etcd.p50.n3}\n", "column 0"),
            ("\\pendingmeasurement{etcd.p50.n3} \\pendingmeasurement{etcd.p99.n3}\n",
             "two declarations"),
            ("\\declaremeasurement{etcd.p99.n3}{9\n9}\n", "unbalanced"),
            ("\\pendingmeasurement{etcd.p50.n3}\n\\declaremeasurement{etcd.p50.n3}{1}\n",
             "declared twice")):
        bad = td / "bad.tex"
        bad.write_text(good + text)
        try:
            analyse(root, td / "out-bad", include_env=[], write_meas=bad)
            raise AssertionError(f"--write-meas ran ({why})")
        except SystemExit as e:
            assert why in str(e), (why, e)
        assert bad.read_text() == good + text and not (td / "out-bad").exists()

    # The E4 figure needs every E4 run's all-outcomes p50: these manifests
    # have no p50_all, so without hdrhistogram it is skipped, never drawn
    # from committed-only values.
    rates = selftest_capacity(root, td)
    selftest_resolve(root, rates)
    figs = {"fig-saturation.pdf", "fig-failover-ecdf.pdf"}
    if HdrHistogram is None:
        stats = analyse(root, td / "out", include_env=[], rates=rates)
    else:
        figs |= {"fig-e4-conflict.pdf", "fig-tput-latency.pdf", "fig-latency-percentiles.pdf"}
        stats = selftest_write_meas(root, td, meas, rates)
    # --out used twice (review 22 Dec, 16): a second run without the pilot's
    # rates leaves no capacity table of the first, and no figure that it did
    # not draw; a file that is not the analysis's own stays.
    again = td / "out-again"
    analyse(root, again, include_env=[], rates=rates)
    assert (again / "capacity.csv").exists() and (again / "capacity_pairs.csv").exists()
    written = {str(p.relative_to(again)) for p in again.rglob("*") if p.is_file()}
    written |= {str(p.relative_to(td / "out")) for p in (td / "out").rglob("*") if p.is_file()}
    assert written <= set(OUTPUTS), written - set(OUTPUTS)
    (again / "figures").mkdir(exist_ok=True)
    for name in ("meas.csv", "figures/fig-e4-conflict.pdf", "notes.txt"):
        (again / name).write_text("old")
    empty = td / "empty-tree"
    empty.mkdir()
    analyse(empty, again, include_env=[])
    left = {str(p.relative_to(again)) for p in again.rglob("*") if p.is_file()}
    assert left == {"runs.csv", "excluded.csv", "cells.csv", "failover_ecdf.csv",
                    "comparisons.csv", "notes.txt"}, left
    # 3.4 per run: 1000 ops/s over 100 % and 125 % aggregate CPU; unknown
    # (blank) for every run of the 7-node cell.
    runs = {Path(r["dir"]).name: r for r in csv.DictReader((td / "out" / "runs.csv").open())}
    assert [(runs[f"etcd-rmax-{i}"]["cpu_agg_pct"], runs[f"etcd-rmax-{i}"]["tpcpu"])
            for i in (0, 5)] == [("100.0", "10.0"), ("125.0", "8.0")], runs
    assert [runs[f"etcd-n7-rmax-{i}"]["tpcpu"] for i in range(6)] == [
        "", "", "", "2.29", "", ""], runs
    cells = {(c["system"], c["size"], c["rate_pct"]): c
             for c in csv.DictReader((td / "out" / "cells.csv").open())}
    assert (cells["etcd", "3", "100"]["tpcpu_points"].split("|")[0],
            cells["etcd", "7", "100"].get("tpcpu_points")) == ("8.0", ""), cells
    # H-CFT-1a, per run: every node's CPU %, the busiest node, and for
    # Paxos the leader (node 1) against the busier follower. etcd's leader
    # is in metrics/etcd_is_leader.csv, which the analysis does not read: blank.
    assert [(runs[f"paxos-rmax-{i}"]["cpu_leader_host"], runs[f"paxos-rmax-{i}"]["cpu_leader_pct"],
             runs[f"paxos-rmax-{i}"]["cpu_follower_max_pct"]) for i in (0, 5)] == [
        ("10.0.0.11", "60.0", "35.0"), ("10.0.0.11", "65.0", "35.0")], runs
    r0 = runs["etcd-rmax-0"]
    assert (r0["cpu_node_pct"], r0["cpu_busiest_host"], r0["cpu_busiest_pct"],
            r0["cpu_leader_pct"]) == ("10.0.0.11=50.0|10.0.0.12=30.0|10.0.0.13=20.0",
                                      "10.0.0.11", "50.0", ""), r0
    assert "etcd_is_leader.csv" in r0["cpu_leader_basis"], r0
    px_cpu = cells["paxos", "3", "100"]
    assert (px_cpu["cpu_leader_median"], px_cpu["cpu_leader_points"],
            px_cpu["cpu_follower_max_median"]) == ("62.5", "60.0|61.0|62.0|63.0|64.0|65.0",
                                                   "35.0"), px_cpu
    assert (cells["etcd", "3", "100"]["cpu_busiest_median"],
            cells["etcd", "3", "100"].get("cpu_leader_median")) == ("50.0", ""), cells
    # Node 1 is the lowest private IP (infra/main.tf); a container name in
    # events/ that contradicts that order leaves the leader unknown.
    kills = {c["system"]: c for c in csv.DictReader((td / "out" / "cells.csv").open())
             if c["scenario"] == "leader_kill"}
    assert [(k["failover_reported_n"], k["failover_censored_n"], k["failover_unreported_n"])
            for k in (kills["etcd"], kills["paxos"])] == [("4", "0", "2"), ("0", "0", "3")], kills
    ev = td / "order-check" / "events"
    ev.mkdir(parents=True)
    for host in ("10.0.0.9", "10.0.0.11", "10.0.0.12"):
        (ev / f"{host}.txt").write_text("")
    paxos_run = {"system": "paxos", "scenario": "baseline"}
    hosts3 = ["10.0.0.11", "10.0.0.12", "10.0.0.9"]
    assert cpu_leader(paxos_run, ev.parent, hosts3)[0] == "10.0.0.9"     # numeric order
    (ev / "10.0.0.9.txt").write_text("1797526832 thesis-paxi2 create\n")
    assert cpu_leader(paxos_run, ev.parent, hosts3)[0] is None
    (ev / "10.0.0.9.txt").write_text("1797526832 thesis-paxi1 create\n")
    assert cpu_leader(paxos_run, ev.parent, hosts3)[0] == "10.0.0.9"
    assert cpu_leader({"system": "epaxos", "scenario": "baseline"}, ev.parent, hosts3)[0] is None
    # A node host that is not an IP (a container name) never stops the
    # analysis: runs.csv lists the nodes in name order, and no leader.
    named = {"thesis-paxi2": 20.0, "thesis-paxi1": 10.0}
    assert flat_run({"scenario": "baseline", "cpu_node_pct": named, "cpu_leader_host": None,
                     "cpu_leader_basis": "x"})["cpu_node_pct"] == (
        "thesis-paxi1=10.0|thesis-paxi2=20.0")
    assert cpu_leader(paxos_run, ev.parent, list(named)) == (
        None, "a node host is not an IP address")
    # H-BFT-1: the mean block interval of each CometBFT steady run, in ms;
    # blank for the other systems and for a run without cmt_height.csv.
    assert [runs[f"tm-rmax-{i}"]["block_interval_ms"] for i in range(6)] == [
        "1000.0", "1200.0", "1500.0", "2000.0", "2500.0", "3000.0"], runs
    assert (runs["tm-a-0"]["block_interval_ms"], runs["etcd-rmax-0"]["block_interval_ms"]) == (
        "", ""), runs
    tm = cells["tendermint", "4", "100"]
    assert (tm["block_interval_median_ms"], tm["block_interval_ci_lo_ms"],
            tm["block_interval_ci_hi_ms"]) == ("1750.0", "1000.0", "3000.0"), tm
    # A series counts only when it covers the window to within one 5 s step
    # at both ends. Beside one full series (a block every 2 s), a validator
    # that joins 20 s in and catches up (a block every 0.2 s), or one that
    # stops 20 s early after lagging (every 4 s), must not move the value.
    blk = td / "blk-check"
    (blk / "metrics").mkdir(parents=True)
    t0 = 1_798_279_200                                            # FIXTURE_START
    run = {"system": "tendermint", "scenario": "baseline",
           "started_at": "2026-12-26T10:00:00Z", "warmup_secs": 0, "duration_secs": 60}
    full = [f"{t0 + t},-,instance=10.0.0.11 chain_id=c,{t // 2}" for t in range(0, 61, 5)]
    for other in ([f"{t0 + t},-,instance=10.0.0.12 chain_id=c,{5 * (t - 20)}"
                   for t in range(20, 61, 5)],
                  [f"{t0 + t},-,instance=10.0.0.13 chain_id=c,{t // 4}" for t in range(0, 41, 5)]):
        (blk / "metrics" / "cmt_height.csv").write_text(
            "t_unix,t_iso,series,value\n" + "\n".join(full + other) + "\n")
        assert read_block_interval(blk, run) == 2000.0, read_block_interval(blk, run)
        (blk / "metrics" / "cmt_height.csv").write_text(
            "t_unix,t_iso,series,value\n" + "\n".join(other) + "\n")
        assert read_block_interval(blk, run) is None
    # The median carries 3 significant figures, as the key does (not 8.9).
    assert cells["etcd", "3", "100"]["tpcpu_median"] == "8.89", cells["etcd", "3", "100"]["tpcpu_median"]
    if plt is None:
        print("NOTE: matplotlib not installed — the figure checks were skipped")
        return
    built = {f.name for f in (td / "out" / "figures").glob("*.pdf")
             if f.read_bytes().startswith(b"%PDF")}
    assert built == figs, built
    # S4: what each figure shows (write_figures returns its drawn texts).
    texts = stats["figures"]
    assert set(texts) == figs and not any(
        "NOT THESIS DATA" in t for ts in texts.values() for t in ts), texts
    # H1: the r_max cells show that r_max held in every run (achieved rate
    # as a % of it, beside the offered 100 %) and the latency there; no
    # absolute throughput, which would read as a capacity comparison. No 99 %
    # line: the rate check judges planned ops, not this rate (D46).
    sat = texts["fig-saturation.pdf"]
    assert {"achieved rate, % of r_max (per run)", "offered rate: 100 %"} <= set(sat), sat
    assert not any("rate check" in t for t in sat), sat
    assert not any("throughput" in t for t in sat), sat
    if HdrHistogram is not None:
        lb = "open marker: lower bound (on timed-out ops)"
        # etcd's pooled p99.9 at 75 % and Paxos's per-run p50 at c = 50 % land
        # on timed-out ops; no E1 p99 does. Non-zero shares are in the labels.
        assert lb in texts["fig-latency-percentiles.pdf"], texts
        assert lb in texts["fig-e4-conflict.pdf"], texts
        assert lb not in texts["fig-tput-latency.pdf"], texts
        assert {"etcd n=3, timed out 0.2 %", "paxos n=3, timed out 0.99 %"} <= set(
            texts["fig-latency-percentiles.pdf"]), texts
        assert "paxos, timed out up to 60 %" in texts["fig-e4-conflict.pdf"], texts
    # --include-env: every figure says it is not thesis data.
    env = analyse(root, td / "out-env", include_env=["compose"])["figures"]
    assert set(env) == figs and all(
        "NOT THESIS DATA (compose)" in ts for ts in env.values()), env


def selftest_capacity(root: Path, td: Path):
    """H1: capacity comes from the pilot's rates.json (--rates), tied to the
    archive by its r_max cells; a difference is claimed only at one ladder
    step or more; a rates.json that is malformed or does not match the
    archive is refused. Returns the path of a good rates.json."""
    def entry(r_max, next_rate, window=50, p99_us=25000, **extra):
        return {"r_max": r_max, "window": window, "p99_us": p99_us,
                "run_id": f"step-r{r_max}", "next_rate": next_rate, "dips": [], **extra}
    # The fixture's r_max cells: etcd n = 3 at 1000/s (E1) and n = 7 at 800/s
    # (E3). n = 5 and CometBFT n = 4 have no r_max cell in this archive.
    good = {"etcd": {"3": entry(1000, 1250, p99_step=800), "5": entry(900, 1125),
                     "7": entry(800, 1000)},
            "paxos": {"3": entry(900, 1125)},
            "tendermint": {"4": entry(133, 166, window=300, p99_us=1_100_000)}}
    rates = td / "rates.json"
    rates.write_text(json.dumps(good))
    analyse(root, td / "out-cap", include_env=[], rates=rates)
    cap = {(r["system"], r["size"]): (r["f"], r["r_max"], r["next_rate"], r["smallest_size"],
                                      r["ratio_to_smallest"], r["vs_smallest"], r["checked_runs"])
           for r in csv.DictReader((td / "out-cap" / "capacity.csv").open())}
    assert cap == {("etcd", "3"): ("1", "1000", "1250", "3", "1.0", "", "6"),
                   ("etcd", "5"): ("2", "900", "1125", "3", "0.9", "within one step", "0"),
                   ("etcd", "7"): ("3", "800", "1000", "3", "0.8", "lower", "6"),
                   ("paxos", "3"): ("1", "900", "1125", "3", "1.0", "", "6"),
                   ("tendermint", "4"): ("1", "133", "166", "4", "1.0", "", "6")}, cap
    # review-B-R7 L3: p99_us is the p99 the window used, from the step
    # p99_step (step_test.py P-R1), which can be below r_max. A rates.json
    # from before P-R1 has no p99_step: the column is empty.
    p99 = {(r["system"], r["size"]): (r["p99_us"], r["p99_step"])
           for r in csv.DictReader((td / "out-cap" / "capacity.csv").open())}
    assert p99[("etcd", "3")] == ("25000", "800") and p99[("etcd", "5")] == ("25000", ""), p99
    # Each larger size against the smallest of its system, and two systems
    # at equal f (etcd n = 3, f = 1, against CometBFT n = 4, f = 1).
    pairs = {(r["a"], r["b"]): (r["kind"], r["verdict"])
             for r in csv.DictReader((td / "out-cap" / "capacity_pairs.csv").open())}
    assert pairs == {("etcd n=5", "etcd n=3"): ("size", "within one step"),
                     ("etcd n=7", "etcd n=3"): ("size", "lower"),
                     ("etcd n=3", "tendermint n=4"): ("equal f", "higher"),
                     ("etcd n=3", "paxos n=3"): ("equal f", "within one step"),
                     ("paxos n=3", "tendermint n=4"): ("equal f", "higher")}, pairs
    # One step on a ladder of whole ops/s: 1562 is one step above 1250
    # although 1562 / 1250 = 1.2496 < 1.25. The rule reads next_rate.
    assert capacity_verdict(entry(1562, 1953), entry(1250, 1562)) == "higher"
    assert capacity_verdict(entry(1250, 1562), entry(1561, 1951)) == "within one step"
    for bad, why in (({**good, "etcd": {**good["etcd"], "3": entry(1200, 1500)}}, "does not match"),
                     ({**good, "etcd": {"3": good["etcd"]["3"]}}, "does not match"),
                     ({**good, "etcd": {**good["etcd"], "3": entry(1000, 1000)}}, "next_rate"),
                     ({"etcd": {"3": {"r_max": 1000}}}, "next_rate")):
        rates.write_text(json.dumps(bad))
        try:
            analyse(root, td / "out-cap-bad", include_env=[], rates=rates)
            raise AssertionError(f"--rates accepted ({why})")
        except SystemExit as e:
            assert why in str(e), (why, e)
    rates.write_text(json.dumps(good))
    # The pilot's file inside the results tree (results/rates.json, as the
    # archive keeps it) is the default --rates. When SHA256SUMS lists it,
    # its sha256 must match: an edited next_rate would change a verdict.
    archived, sums = root / "rates.json", root / "SHA256SUMS"
    archived.write_text(rates.read_text())
    analyse(root, td / "out-cap-default", include_env=[])
    assert ((td / "out-cap-default" / "capacity_pairs.csv").read_text()
            == (td / "out-cap" / "capacity_pairs.csv").read_text())
    listed = sums.read_text()
    for digest, ok in (("0" * 64, False), (hashlib.sha256(archived.read_bytes()).hexdigest(), True)):
        sums.write_text(listed + f"{digest}  ./rates.json\n")
        try:
            analyse(root, td / "out-cap-sealed", include_env=[])
            assert ok, "a rates.json that does not match SHA256SUMS was used"
        except SystemExit as e:
            assert not ok and "SHA256SUMS" in str(e), e
    # The seal holds for a --rates file from anywhere (review 22 Dec, 12):
    # a copy with the same bytes passes; the same r_max with an edited
    # next_rate would change a verdict in silence, so it is refused.
    copy = td / "rates-copy.json"
    copy.write_text(archived.read_text())
    stats = analyse(root, td / "out-cap-copy", include_env=[], rates=copy)
    assert not any("rates.json" in w for w in stats["warnings"]), stats
    copy.write_text(json.dumps({**good, "etcd": {**good["etcd"], "7": entry(800, 1001)}}))
    try:
        analyse(root, td / "out-cap-copy", include_env=[], rates=copy)
        raise AssertionError("an edited copy of the sealed rates.json was used")
    except SystemExit as e:
        assert "SHA256SUMS" in str(e), e
    # An archive whose seal has no rates.json cannot show it: a warning.
    sums.write_text(listed)
    stats = analyse(root, td / "out-cap-unsealed", include_env=[], rates=rates)
    assert any("SHA256SUMS lists no rates.json" in w for w in stats["warnings"]), stats
    archived.unlink()
    return rates


def selftest_resolve(root: Path, rates: Path):
    """The key rules that need no pooled histogram, through resolve() on
    the fixture's cells: they are checked with and without hdrhistogram
    (selftest_write_meas checks the pooled ones and the file end to end)."""
    cells = {}
    for run, why in load_runs(root, [], read_plan(root), read_sealed(root)):
        if not why:
            cells.setdefault(tuple(run[k] for k in CELL_KEY), []).append(run)
    comps, pilot, facts = compare_cells(cells), read_rates(rates), read_node_facts(root)

    def got(key, pilot=pilot, facts=facts):
        return resolve(key, cells, comps, pilot, facts)

    def pending(key, pilot=pilot, facts=facts):
        try:
            raise AssertionError(f"{key} resolved: {got(key, pilot, facts)}")
        except Pending as e:
            return str(e)
    # The testbed (provenance/node_facts.tsv), in ms: the median over the 7
    # nodes of each node's fsync p50 (1 .. 7 ms) and p99 (10 .. 70 ms), and
    # the median of the 42 node-to-node RTTs (12 at 0.06, 10 at 0.07, ...:
    # the 21st and 22nd are 0.07; their mean would be 0.0767).
    assert [got(k)[0] for k in ("env.fsync.p50", "env.fsync.p99", "env.rtt")] == [
        "4.00", "40.0", "0.0700"]
    # Another hardware fingerprint for one node, an NA value or no record:
    # pending, never a value.
    other = [dict(row) for row in facts]
    other[0]["hw_fingerprint"] = "0123456789ab"
    na = [dict(row) for row in facts]
    na[3]["fsync_p50_us"] = "NA"
    assert "another hardware fingerprint" in pending("env.rtt", facts=other)
    assert "NA" in pending("env.fsync.p50", facts=na)
    assert "no provenance/node_facts.tsv" in pending("env.rtt", facts=None)
    # H1: the pilot keys, tied to the archive by its r_max cells: etcd n = 5
    # has an entry but no campaign run at its r_max.
    assert [got(k)[0] for k in ("pilot.rmax.etcd.n3", "pilot.window.etcd.n3",
                                "pilot.ratio.etcd.n3n7", "scaling.etcd.dropn3n7pct")] == [
        "1\\,000", "50", "0.800", "20.0"]      # (1000 - 800) / 1000, not / 800
    assert "no included campaign run" in pending("pilot.rmax.etcd.n5")
    # The capacity verdict as the predictions word it (one-step rule): n = 3's
    # r_max (1000) reaches n = 7's next step (1000), so n = 7 is lower. With
    # n = 7 at 900 (next 1125), neither reaches the other's next step.
    assert got("pilot.verdict.etcd.n3n7")[0] == "lower by at least one pilot step"
    near = {**pilot, ("etcd", 7): {**pilot["etcd", 7], "r_max": 900, "next_rate": 1125}}
    assert got("pilot.verdict.etcd.n3n7", pilot=near)[0] == "within one pilot step"
    assert "no included campaign run" in pending("pilot.verdict.etcd.n3n5")
    assert "no --rates" in pending("pilot.rmax.etcd.n3", pilot=None)
    # H-CFT-2b: per-run p50 etcd E1 2000 .. 2050, no-fsync 1500 .. 1550,
    # Paxos E1 1000 .. 1050: share 50 %, interval [450 / 1000, 550 / 1000]
    # (etcd 2000, no-fsync 1550, Paxos 1000; etcd 2050, 1500, 1050). With
    # hdrhistogram the runs' all-outcomes p50 exist (the source is "all"; HDR
    # reads 2050 as 2051), without it only the committed ones ("success").
    share = [got(k) for k in ("e2.flushshare.p50", "e2.flushshare.p50.lo", "e2.flushshare.p50.hi")]
    assert [v for v, _ in share] == ["50.0", "45.0", "55.0"], share
    assert ("success" if HdrHistogram is None else "all") in share[0][1], share
    a, b = {"p50_all": 5, "latency_us": {"p50": 1}}, {"latency_us": {"p50": 2}}
    assert cell_samples([[a], [a]], "p50") == ([[5], [5]], "all")
    assert cell_samples([[a], [b]], "p50") == ([[1], [2]], "success")    # never mixed
    # The failover median's CI at R = 6: the 1st and the 6th trial; the 6th
    # never recovered.
    lo, src = got("etcd.failover.p50.lo")
    assert lo == "800" and "coverage 96.9 %" in src, (lo, src)
    # An end that lands on it is a result, not a missing one: the word that
    # Chapter 5 uses, "unknown", never [PENDING] and never a number.
    hi, src = got("etcd.failover.p50.hi")
    assert hi == "unknown" and "2 never recovered, 0 censored of 6" in src, (hi, src)
    assert got("etcd.failover.p95")[0] == "unknown"
    # No-fsync etcd (1500 ..) against Paxos (1000 ..): slower, delta +1.
    assert got("e2.delta.p50.nofsync.paxos")[0] == "1.00"
    # H-CFT-1a and H-BFT-1.
    assert [got(k)[0] for k in ("paxos.cpu.leader.n3.rmax", "paxos.cpu.follower.n3.rmax",
                                "e1.delta.cpu.paxos.leader",
                                "tendermint.blockintvl.n4.rmax")] == [
        "62.5", "35.0", "1.00", "1\\,750"]
    assert "etcd_is_leader.csv" in pending("etcd.cpu.leader.n3.rmax")


def selftest_write_meas(root: Path, td: Path, meas: Path, rates: Path):
    stats = analyse(root, td / "out", include_env=[], write_meas=meas, rates=rates)
    before, after = MEAS_FIXTURE.split("\n"), meas.read_text().split("\n")
    assert len(before) == len(after) and before[:3] == after[:3], after
    lines = {ln.split("{")[1].split("}")[0]: ln for ln in after if ln.startswith("\\")}
    assert list(lines) == [ln.split("{")[1].split("}")[0]
                           for ln in before if ln.startswith("\\")], after
    filled = {k: ln[MEAS_LINE.match(ln).end() + 1:decl_end(ln, MEAS_LINE.match(ln)) - 1]
              for k, ln in lines.items() if ln.startswith("\\declaremeasurement")}
    # The rest of the line (spacing, comment) is kept.
    assert lines["etcd.tput.n3"] == (
        "\\declaremeasurement{etcd.tput.n3}{1\\,000}         % etcd (Raft), 3 nodes"), after
    assert lines["etcd.p99.n3"].endswith("}      % stale value: a rerun rewrites it"), after
    # Pooled all-outcomes percentiles in ms, 3 significant figures. Each run:
    # 100 committed ops + 1 timed out at 5 s (etcd 75 %: 999 + 2 at 5.21 s:
    # p50 rank 3003 of 6006 = 2030 us, p99 rank 5946 = 2050 us). Paxos E1 key: the 6 E1 runs (rank
    # 303 of 606 = 1030 us); E4 key: the 6 E4 runs (9030 us; HDR's 9031).
    assert {k: filled[k] for k in ("etcd.p50.n3", "etcd.p99.n3", "etcd.p50.n3.rmax",
                                   "paxos.p50.n3", "paxos.p50.c0",
                                   "etcd.p50.nofsync")} == {
        "etcd.p50.n3": "2.03", "etcd.p99.n3": "2.05", "etcd.p50.n3.rmax": "1.03",
        "paxos.p50.n3": "1.03", "paxos.p50.c0": "9.03", "etcd.p50.nofsync": "1.53"}, filled
    # Throughput in the r_max cell, and the drop from 3 to 7 nodes.
    assert filled["etcd.tput.n3"] == "1\\,000", filled
    # H1: capacity comes from the pilot (rates.json), never from the r_max
    # cells: the load generator never offers them more than r_max.
    # r_max and window are exact integers; the ratio has 3 significant
    # figures, and its source names the one-step verdict.
    assert (filled["pilot.rmax.etcd.n3"], filled["pilot.window.etcd.n3"],
            filled["pilot.ratio.etcd.n3n7"]) == ("1\\,000", "50", "0.800"), filled
    # The drop of r_max from 3 to 7 nodes, in %, is the pilot's too: (1000 -
    # 800) / 1000. (The r_max cells' throughput would give the same 20 %
    # here; the source and the pending case below tell the two apart.)
    assert filled["scaling.etcd.dropn3n7pct"] == "20.0", filled
    # Cliff's delta over the per-run p50s: the variant against the baseline
    # (no-fsync is faster), 7 nodes against 3, etcd against Paxos's E1 runs
    # (with Paxos's 9 ms E4 runs pooled in it would be 0), and EPaxos
    # against Paxos with the Holm-corrected p-value.
    assert (filled["e2.delta.p50.nofsync"], filled["e3.delta.p50.etcd.n3n7"],
            filled["e1.delta.p50.etcd.paxos"]) == ("\\ensuremath{-}1.00", "1.00", "1.00"), filled
    # H-CFT-2b: per-run p50 (all outcomes) etcd E1 2000..2050, no-fsync
    # 1500..1550, Paxos E1 1000..1050 (HDR keeps values < 2048 exact; 2050
    # reads 2051): share (2025 - 1525) / (2025 - 1025) = 50 %; interval
    # [(2000 - 1550) / (2000 - 1000), (2051 - 1500) / (2051 - 1050)] =
    # [45.0, 55.0] %; no-fsync etcd against Paxos: delta +1.
    assert (filled["e2.flushshare.p50"], filled["e2.flushshare.p50.lo"],
            filled["e2.flushshare.p50.hi"], filled["e2.delta.p50.nofsync.paxos"]) == (
        "50.0", "45.0", "55.0", "1.00"), filled
    assert (filled["e4.delta.p50.c50"], filled["e4.pholm.p50.c50"]) == (
        "\\ensuremath{-}1.00", "0.00433"), filled
    assert (filled["etcd.failover.p50"], filled["etcd.failover.p50.lo"]) == (
        "1\\,000", "800"), filled                                    # 3rd and 1st of 6
    assert (filled["etcd.failover.p50.hi"], filled["etcd.failover.p95"]) == (
        "unknown", "unknown"), filled                                # the 6th never recovered
    # The gap carries its unit; R = 3 is enough for E5 Paxos (no R >= 6 rule).
    assert (filled["etcd.failover.gap"], filled["paxos.failover.gap"]) == (
        "3\\,s", "\\ensuremath{\\geq}11\\,s (3 of 3 censored)"), filled
    # M1: a pooled percentile in the timed-out mass is a lower bound, and the
    # timed-out share stands beside it: etcd p99.9 (rank 6000 of 6006; the
    # 12 timed-out ops are ranks 5995-6006), 12 / 6006 = 0.200 %; Paxos at
    # c = 50 %: 900 of 1500 ops timed out, so even the p50 is a lower bound.
    assert (filled["etcd.p999.n3"], filled["etcd.timedout.n3"], filled["paxos.p50.c50"],
            filled["paxos.timedout.c50"]) == ("\\ensuremath{\\geq}5\\,210", "0.200",
                                              "\\ensuremath{\\geq}5\\,000", "60.0"), filled
    # H-CFT-1a: the leader's and the busier follower's CPU %, medians over
    # the runs, and the delta of the leader against the busier follower.
    assert (filled["paxos.cpu.leader.n3.rmax"], filled["paxos.cpu.follower.n3.rmax"],
            filled["e1.delta.cpu.paxos.leader"]) == ("62.5", "35.0", "1.00"), filled
    # 3.4: the median of 1000/100 .. 1000/125 = (1000/110 + 1000/115) / 2.
    assert filled["etcd.tpcpu.n3.rmax"] == "8.89", filled
    assert filled["tendermint.blockintvl.n4.rmax"] == "1\\,750", filled   # ms
    # The testbed (provenance/node_facts.tsv), in ms: the median over the 7
    # nodes of each node's fsync p50 (1 .. 7 ms) and p99 (10 .. 70 ms), and
    # the median of the 42 node-to-node RTTs (12 at 0.06, 10 at 0.07, ...:
    # the 21st and 22nd are 0.07).
    assert (filled["env.fsync.p50"], filled["env.fsync.p99"], filled["env.rtt"]) == (
        "4.00", "40.0", "0.0700"), filled
    assert lines["env.vm.spec"] == "\\declaremeasurement{env.vm.spec}{\\textbf{2} vCPU}"
    status = {r["key"]: r for r in csv.DictReader((td / "out" / "meas.csv").open())}
    assert status["env.vm.spec"]["status"] == "untouched", status
    assert status["paxos.p50.n3"]["source"].endswith("(6 runs)"), status   # traceable
    assert "n=7 lower by at least one pilot step" in status["pilot.ratio.etcd.n3n7"]["source"], status
    assert status["scaling.etcd.dropn3n7pct"]["source"].startswith("pilot rates.json"), status
    assert "points >=10|>=11|>=12" in status["paxos.failover.gap"]["source"], status
    # "k to k + 2 s" never stands beside lower bounds alone.
    assert status["paxos.failover.gap"]["source"].split("; whole seconds: ")[1].startswith(
        ">=k s, a stall of more than k s"), status
    assert "whole seconds: k s is a stall of k to k + 2 s" in status["etcd.failover.gap"][
        "source"], status
    assert "joint coverage >= 90.6 %" in status["e2.flushshare.p50.lo"]["source"], status
    assert "lower bound" in status["etcd.p999.n3"]["source"], status
    assert "lower bound" not in status["etcd.p99.n3"]["source"], status
    # Paxos's E4 c = 0 cell has its EPaxos partner: the key waits only for
    # EPaxos's R=5.
    for key, reason in (("epaxos.p50.c0", "R=5"), ("e4.delta.p50.c0", "R=5 < 6 in"),
                        ("tendermint.p50.n4", "ambiguous"),
                        ("epaxos.tput.n3", "no cell"),
                        ("etcd.tpcpu.n7.rmax", "5 of 6 runs have no CPU"),
                        ("pilot.rmax.etcd.n5", "no included campaign run"),
                        ("etcd.cpu.leader.n3.rmax", "etcd_is_leader.csv"),
                        ("tendermint.blockintvl.n4", "ambiguous"),
                        ("pilot.ratio.etcd.n3n5", "no included campaign run")):
        assert lines[key] == f"\\pendingmeasurement{{{key}}}", lines[key]
        assert status[key]["status"] == "pending", status[key]
        assert reason in status[key]["reason"], (key, status[key])
    # Idempotent: a second run changes nothing.
    text = meas.read_text()
    # Nor does a tree with no included run (review 22 Dec, 14: the wrong
    # folder reset every key to pending): refused, with the reasons in
    # excluded.csv.
    wrong = td / "wrong-tree"
    mk_run(wrong / "x1", env="local")
    try:
        analyse(wrong, td / "out-wrong", include_env=[], write_meas=meas)
        raise AssertionError("--write-meas ran without one included run")
    except SystemExit as e:
        assert "no run was included" in str(e), e
    assert meas.read_text() == text
    assert "environment=local" in (td / "out-wrong" / "excluded.csv").read_text()
    analyse(root, td / "out2", include_env=[], write_meas=meas, rates=rates)
    assert meas.read_text() == text
    # The record ties to the runs by the hardware fingerprint: another one
    # (another testbed) leaves the env keys pending.
    facts = root.parent / "provenance" / "node_facts.tsv"
    facts.write_text(NODE_FACTS.replace(FIXTURE_FP, "0123456789ab", 1))
    analyse(root, td / "out4", include_env=[], write_meas=meas, rates=rates)
    status4 = {r["key"]: r for r in csv.DictReader((td / "out4" / "meas.csv").open())}
    assert "fingerprint" in status4["env.rtt"]["reason"], status4["env.rtt"]
    facts.write_text(NODE_FACTS)
    meas.write_text(text)
    # Without --rates every pilot key is pending, with the reason.
    analyse(root, td / "out3", include_env=[], write_meas=meas)
    status3 = {r["key"]: r for r in csv.DictReader((td / "out3" / "meas.csv").open())}
    assert "no --rates" in status3["pilot.rmax.etcd.n3"]["reason"], status3
    assert "no --rates" in status3["scaling.etcd.dropn3n7pct"]["reason"], status3
    meas.write_text(text)

    # The thesis's own register, on a COPY: every key has a rule (Done means
    # 2: one command fills every value), keys and lines stay as they are.
    real = Path(__file__).resolve().parent.parent / "thesis/data/measurements.tex"
    if not real.is_file():
        print(f"NOTE: {real} not found — the register check was skipped")
        return stats
    copy = td / "measurements-real.tex"
    copy.write_text(real.read_text())
    analyse(root, td / "out-real", include_env=[], write_meas=copy, rates=rates)
    keys = [MEAS_LINE.match(ln)[2] for ln in copy.read_text().split("\n") if MEAS_LINE.match(ln)]
    assert keys == [MEAS_LINE.match(ln)[2] for ln in real.read_text().split("\n")
                    if MEAS_LINE.match(ln)] and len(keys) == len(set(keys)), keys
    assert len(copy.read_text().split("\n")) == len(real.read_text().split("\n"))
    status = {r["key"]: r for r in csv.DictReader((td / "out-real" / "meas.csv").open())}
    untouched = sorted(k for k, r in status.items() if r["status"] == "untouched")
    # The one exception, named key by key: the block that figures/results/plot_results.py
    # writes (counts, single runs, the tests after the campaign). A key outside it
    # without a rule fails, and so does a key inside it that has one.
    block = real.read_text().partition("% >>> PLOT-RESULTS")[2].partition("% <<< PLOT-RESULTS")[0]
    other = sorted(MEAS_LINE.match(ln)[2] for ln in block.split("\n") if MEAS_LINE.match(ln))
    assert untouched == other, sorted(set(untouched) ^ set(other))
    assert (status["etcd.tput.n3"]["value"], status["etcd.p50.n3"]["value"]) == (
        "1\\,000", "2.03"), status
    return stats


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


def seal(root: Path, sums_dir: Path, plan, sums, exp=None, target=None):
    """Write plan.tsv (run_id, exp, target columns) in root and SHA256SUMS in sums_dir."""
    exp, target = exp or {}, target or {}
    rows = "".join(f"{d.name}\t1\tetcd\t{exp.get(d.name, 'E1')}\t{target.get(d.name, '-')}\n"
                   for d in plan)
    (root / "plan.tsv").write_text("run_id\tblock\tsystem\texp\ttarget\n" + rows)
    lines = []
    for d in sums:
        for f in sorted(f for f in d.rglob("*") if f.is_file()):
            digest = hashlib.sha256(f.read_bytes()).hexdigest()
            lines.append(f"{digest}  ./{f.relative_to(sums_dir)}\n")
    (sums_dir / "SHA256SUMS").write_text("".join(lines))


def mk_run(d: Path, system="etcd", env="aws", status="complete", tps=(300,),
           p50=1, avg=1, duration=None, validity="valid", scenario="baseline",
           failover=None, warmup=0, durability=None, client_routing=None,
           manifest_text=None, lat_values=None, timedout_values=None, extra=None,
           cpu=None, events=None, kill=None, gates=()):
    """cpu: {host: busy fraction} -> metrics/node_cpu.csv, one sample every
    5 s (the export step) over [start, duration], the exporter's format.
    Samples whose 30 s rate window reaches before start + warmup are busy
    1.0, as is one sample after the run: none of them may count. events:
    hosts -> events/<host>.txt. kill: whole seconds from FIXTURE_START to
    the docker kill and die events of node 1. gates: the validity gates
    that fail (the run is then not valid)."""
    d.mkdir(parents=True)
    if cpu is not None:
        (d / "metrics").mkdir()
        start = 1_798_279_200     # FIXTURE_START
        end = start + (len(tps) if duration in (None, "MISSING") else duration)
        rows = [f"{t},-,instance={host}:9100,{busy if t >= start + warmup + 30 else 1.0}"
                for host, busy in cpu.items() for t in range(start, end + 1, 5)]
        rows += [f"{end + 5},-,instance={host}:9100,1.0" for host in cpu]
        (d / "metrics" / "node_cpu.csv").write_text(
            "t_unix,t_iso,series,value\n" + "".join(r + "\n" for r in rows))
    for host in events or ():
        (d / "events").mkdir(exist_ok=True)
        (d / "events" / f"{host}.txt").write_text("2026-12-26T10:00:01Z container start\n")
    if kill is not None:
        (d / "events").mkdir(exist_ok=True)
        (d / "events" / "10.0.0.11.txt").write_text("".join(
            f"{1_798_279_200 + kill} thesis-{system}1 {action}\n" for action in ("kill", "die")))
    if validity == "corrupt":
        (d / "validity.json").write_text("{broken")
    elif validity is not None:
        (d / "validity.json").write_text(json.dumps({
            "valid": "yes" if validity == "truthy" else validity == "valid" and not gates,
            "gates": [{"gate": "rate_adherence", "state":
                       "PASS" if validity == "valid" else "FAIL"},
                      *({"gate": g, "state": "FAIL"} for g in gates)]}))
    variant = {k: v for k, v in (("durability", durability),
                                 ("client_routing", client_routing)) if v is not None}
    (d / "manifest.json").write_text(manifest_text or json.dumps({
        "system": system, "scenario": scenario, "cluster_size": 3,
        "conflict_ratio": 0.0, "rate_ops_s": 300, "run_id": d.name,
        "environment": env, "status": status, "error_rate": 0.0,
        "started_at": "2026-12-26T10:00:00.123456789Z",   # FIXTURE_START, as Instant prints it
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
    ap.add_argument("--write-meas", type=Path, metavar="FILE",
                    help="rewrite in place every key of thesis/data/measurements.tex that has "
                         "an analysis rule: a computed key gets its value, a key it cannot "
                         "compute is reset to \\pendingmeasurement (a value typed by hand is "
                         "overwritten); refuses --include-env; needs hdrhistogram")
    ap.add_argument("--rates", type=Path, metavar="FILE",
                    help="the pilot's rates.json (the file gen_plan.py made the plan from): "
                         "capacity.csv, capacity_pairs.csv and the pilot.* keys; refused when "
                         "an r_max cell of the archive ran at another rate, or when its sha256 "
                         "is not that of the rates.json in SHA256SUMS (default: ROOT/rates.json "
                         "when it exists)")
    ap.add_argument("--selftest", action="store_true")
    a = ap.parse_args()
    if a.selftest:
        sys.exit(selftest())
    if not a.root:
        ap.error("results_root is required (or use --selftest)")
    analyse(Path(a.root), Path(a.out), a.include_env, a.write_meas, a.rates)


if __name__ == "__main__":
    main()
