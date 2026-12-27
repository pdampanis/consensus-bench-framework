#!/usr/bin/env python3
"""step_test.py - the pilot's step test (PLAN 5.5 steps 1-2, D22).

    scripts/step_test.py plan --out step-plan.tsv [--matrix campaign/matrix.yaml]
        [--only SYSTEM:SIZE ...] [--start SYSTEM=RATE ...] [--factor F]
        [--steps K] [--ladder SYSTEM=R1,R2,... ...]
        [--inventory deploy/inventory.env] [--warmup S] [--measure S]
    scripts/step_test.py rates RESULTS [RESULTS ...] --out rates.json
        [--matrix campaign/matrix.yaml] [--environment aws]
    scripts/step_test.py readout RESULTS [RESULTS ...]
    scripts/step_test.py --selftest

plan: one ladder of absolute open-loop rates per (system, size) of the
matrix, in matrix order: start, start x F, start x F^2, ... (K steps, whole
ops/s). `campaign-run --plan step-plan.tsv` runs it (StepLadder rules below).
- Defaults: F = 1.25 (r_max is then at most 20 % below the true limit), K =
  14 (a ladder spans 18x), start per system in DEFAULT_START. The starts
  are low guesses, not predictions. Too low costs the steps up to r_max (a
  ladder whose top step qualifies needs a short extension: `rates` refuses
  it and prints the command); too high costs 2 steps and a re-plan with a
  lower --start. With the early stop the steps above r_max + 2 never run,
  so a long ladder costs nothing when it saturates.
- --ladder SYSTEM=R1,R2,... gives that system's steps exactly, in place of
  its start x F^k. The refusal hints of `rates` use it (see hint).
- A ladder is one block, a step is one position, in rising order. exp is
  STEP; rate_pct is 100 (each step is offered as a candidate r_max).
- Run length = the campaign's steady run (D22): warmup 60 s + measure
  max(120 s, 15000/rate), so a step that qualifies held its rate for as long
  as a 100 % cell will. --warmup/--measure override both, for Compose.
- Window = ceil(rate x (bound + 1 s)) (F7): an op that waits longer has
  already timed out, so the window is never what limits the step. CometBFT:
  at most 899 in flight per node (T12).
- campaign-run runs a STEP row once, never retries it, and stops a ladder
  after 2 consecutive steps that do not qualify; the rest of the ladder is
  listed in <out>/skipped.tsv (StepLadder.java). The plan prints the cloud
  time: every step once, and the early-stop figure for r_max at step 6.
Refusals (exit 2, every reason listed): gen_plan.py's row checks (the D22
N floor unless the inventory says compose; T12), a system with no start
rate, F <= 1, K < 2, a --ladder that is malformed, names a system that is
unknown, not in the plan's pairs or given twice, or is not 2 or more rising
rates >= 1.

rates: reads the STEP rows of each tree's plan.tsv (beside the tree or one
level up, as analyse.py finds it) and their run dirs, with analyse.py's
readers, and writes rates.json in the shape gen_plan.py reads:
{system: {size: {r_max, window, p99_us, p99_step, run_id, next_rate, dips}}}.
- A step qualifies (D22) when its manifest says status complete, errors 0
  and omitted_by_schedule 0 (every scheduled op committed), and the mean
  committed ops/s over [warmup, duration) is >= 95 % of rate_ops_s, and it
  passes the campaign's rate_adherence gate (D46, CR-32: see
  rate_adherence); errors are counted on the status window [warmup, end)
  (see judge). Several
  trees (an extension ladder in its own --out) form one ladder; a rate with
  several runs qualifies only if all of them do.
- r_max = the highest qualifying step (D22). A step below it that did not
  qualify is a dip: a warning, and listed in "dips".
- window = ceil(2 x r_max [ops/s] x p99 [s]), in ops in flight, where p99
  is the largest latency.csv p99 (us, committed ops; a qualifying step has
  no failed op) over every replicate of every qualifying step, all of them
  <= r_max; a dip never counts (P-R1: one sample at r_max is a weak basis).
  rates.json keeps it as p99_us and the step it came from as p99_step (a
  tie goes to the highest step).
- Refused (exit 2, nothing written, every reason listed): a pair of the
  matrix with no ladder or no qualifying step; a ladder whose top step
  qualified (never saturated: r_max would be only a lower bound, and the
  100 % cells would not run at saturation); a ladder whose step above r_max
  has no run (saturation not shown); a step that lacks only due_committed
  (a harness before D46: not judged); runs of another environment than
  --environment (default aws); a tree whose plan.tsv has no STEP rows;
  a run_id with two run dirs; a skipped.tsv line that disagrees with this
  script's judgement or with its ladder (see read_ledger). The never-
  saturated and step-above-missing refusals print a whole plan command
  between backticks: the original ladder's next steps, or its own steps
  from the missing one on, as an exact --ladder list, with its warmup and
  measure, all read from its plan.tsv (see hint).

readout (PLAN 5.5 step 5): for the pilot baselines' tree
(campaign/pilot-baselines.yaml), per run: kept (status complete and
validity.json valid) or EXCLUDED and why, and its value for each
PROVISIONAL gate (non_committed_rate from the manifest; peak window
occupancy = max of metrics/harness_inflight.csv after the warmup / window; convergence =
|head - tail| / tail over throughput.csv's rows in the last 60 s of warmup
and the first 60 s of measurement, as the gate reads them). Per (system,
size): the worst kept value, then the thresholds in force (validity.json).
Per leader_kill run, N1: kept or excluded, error_rate, the pre-mark rate
and the outcomes after the mark (outcomes.csv). It reports; the author sets
the thresholds.
"""
import argparse
import contextlib
import csv
import io
import json
import math
import shlex
import statistics
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import gen_plan  # noqa: E402  (lane C's generator: row checks, TSV writer, constants)

REPO = HERE.parent
sys.path.insert(0, str(REPO / "analysis"))
import analyse  # noqa: E402  (its run-dir readers: plan.tsv, throughput.csv, latency.csv)

STEP_EXP = "STEP"
QUALIFY_SHARE = 0.95          # D22: achieved >= 95 % of offered
# D46, the campaign's rate_adherence gate: ValidityChecker's RATE_ADHERENCE_MIN,
# BACKLOG_GROWTH_MAX, BACKLOG_TROUGH_SECS and ON_SCHEDULE_SECS.
ON_SCHEDULE_MIN = 0.99
BACKLOG_GROWTH_MAX = 0.01
BACKLOG_TROUGH_SECS = 10
ON_SCHEDULE_SECS = 5
NOT_COUNTED = ("outcomes.csv has no due_committed column — an uncounted op is not an op on"
               " schedule (§4 meta-rule)")
DEFAULT_START = {"etcd": 1000, "paxos": 500, "epaxos": 500, "tendermint": 100}
DEFAULT_FACTOR = 1.25
DEFAULT_STEPS = 14
# Cluster start + stop, export wait, logs and validity per run: an estimate
# (fake cloud: about 25 s start/teardown + 21 s export, review-B-S check 5);
# the pilot measures it.
OVERHEAD_S = 60

Refused = gen_plan.Refused


def ladder(start, factor, steps):
    """start x factor^k for k < steps, in whole ops/s, strictly rising."""
    rates = []
    for k in range(steps):
        r = round(start * factor ** k)
        rates.append(max(r, rates[-1] + 1) if rates else r)
    return rates


def step_window(system, size, rate):
    """ceil(rate x (bound + 1 s)) (F7); CometBFT at most 899 per node (T12)."""
    window = math.ceil(rate * (gen_plan.BOUND_S + 1))
    if system == "tendermint":
        window = min(window, (gen_plan.COMETBFT_MAX_PER_NODE - 1) * size)
    return window


def matrix_pairs(matrix):
    """Every (system, size) of the matrix, in first-appearance order."""
    return list(dict.fromkeys((e["system"], int(e["size"])) for e in matrix["cells"]))


def build_plan(pairs, starts, factor, steps, environment, warmup=None, measure=None,
               ladders=None):
    ladders = ladders or {}
    if factor <= 1 or steps < 2:
        raise Refused(f"step plan refused: factor must be > 1 and steps >= 2"
                      f" (got factor {factor}, steps {steps})")
    w = gen_plan.DEFAULT_WARMUP if warmup is None else warmup
    rows, refusals = [], []
    for block, (system, size) in enumerate(pairs, 1):
        rates = ladders.get(system)
        if system not in gen_plan.SYSTEMS or (rates is None and starts.get(system, 0) < 1):
            refusals.append(f"no start rate for {system} (--start {system}=RATE, RATE >= 1)")
            continue
        if rates is None:
            rates = ladder(starts[system], factor, steps)
        elif len(rates) < 2 or rates[0] < 1 or any(b <= a for a, b in zip(rates, rates[1:])):
            refusals.append(f"--ladder {system}: give 2 or more rising rates >= 1 (got {rates})")
            continue
        durability, routing = gen_plan.DEFAULTS[system]
        for position, rate in enumerate(rates, 1):
            m = measure if measure is not None else max(
                gen_plan.STEADY_MIN_MEASURE, math.ceil(gen_plan.N_FLOOR / rate))
            row = dict(run_id=f"{system.replace('_', '')}-n{size}-step-r{rate}", seed=0,
                       block=block, position=position, exp=STEP_EXP, system=system,
                       size=size, scenario="baseline", rate_pct=100, rate_ops_s=rate,
                       conflict=0.0, durability=durability, routing=routing,
                       window=step_window(system, size, rate), warmup=w, duration=w + m,
                       fault_at="-", target="-", measure=m)
            refusals += gen_plan.check_row(row, environment)
            rows.append(row)
    if refusals:
        raise Refused("step plan refused:\n  " + "\n  ".join(refusals))
    return rows


def estimate_hours(rows, overhead=OVERHEAD_S, r_max_step=None):
    """Cloud hours of the plan. Every step runs at most once (campaign-run
    never retries a step), so all steps is the upper bound. A ladder stops
    after 2 steps that do not qualify: with r_max at step k (1-based) it
    costs its first k + 2 steps."""
    seconds, seen = 0, {}
    for r in rows:
        k = seen[(r["system"], r["size"])] = seen.get((r["system"], r["size"]), 0) + 1
        if r_max_step is None or k <= r_max_step + 2:
            seconds += r["duration"] + overhead
    return seconds / 3600


def parse_pairs(values):
    """["etcd:5", ...] -> [("etcd", 5), ...]"""
    out = []
    for v in values:
        system, _, size = v.partition(":")
        out.append((system, int(size)))
    return out


def parse_starts(values):
    """["etcd=800", ...] -> DEFAULT_START with those overrides."""
    starts = dict(DEFAULT_START)
    for v in values:
        system, _, rate = v.partition("=")
        starts[system] = int(rate)
    return starts


def parse_ladders(values, pairs):
    """["etcd=1562,1953", ...] -> {"etcd": [1562, 1953], ...}. Refused, every
    reason listed (review-B-R7 R1, R3): a malformed value, a system that is
    unknown, not in the plan's pairs, or given twice."""
    ladders, refusals = {}, []
    for v in values:
        system, _, text = v.partition("=")   # no "=": text "" fails int()
        try:
            rates = [int(r) for r in text.split(",")]
        except ValueError:
            rates = None
        if not system or rates is None:
            refusals.append(f"--ladder {v}: give SYSTEM=R1,R2,... (whole ops/s, comma-separated)")
        elif system not in gen_plan.SYSTEMS:
            refusals.append(f"--ladder {v}: {system} is not a system ({', '.join(gen_plan.SYSTEMS)})")
        elif system not in {s for s, _ in pairs}:
            refusals.append(f"--ladder {v}: {system} is not in the plan (--only, or the matrix)")
        elif system in ladders:
            refusals.append(f"--ladder {v}: {system} is given twice (one --ladder per system)")
        else:
            ladders[system] = rates
    if refusals:
        raise Refused("step plan refused:\n  " + "\n  ".join(refusals))
    return ladders


def warmup_errors(run_dir, warmup):
    """outcomes.csv's rejected + indeterminate that completed in a second
    t < warmup; 0 without the file."""
    f = run_dir / "outcomes.csv"
    if not f.exists():
        return 0
    with f.open(newline="") as fh:
        return sum(int(r["rejected"]) + int(r["indeterminate"]) for r in csv.DictReader(fh)
                   if int(r["t_off"]) < warmup)


def rate_adherence(run_dir, m):
    """ValidityChecker's rate_adherence gate (D46) for a step, a baseline run
    with a rate: None when it passes, else why not, in the gate's words.
    (1) >= 99 % of the ops due in [warmup, duration) committed within 5 s of
    their planned send time (outcomes.csv, due_committed); (2) the backlog
    (ops due minus ops committed) grew by <= 1 % of the planned ops, from the
    lowest backlog of the last 10 s of warmup to that of the last 10 s."""
    if m.get("system") == "hotstuff":
        return ("SKIP: hotstuff has no throughput.csv — rate adherence is judged from its"
                " SUMMARY (input rate vs end-to-end TPS) at analysis time")
    if m.get("scenario") != "baseline":
        return f"FAIL: a step is a baseline run, this one is {m.get('scenario')}"
    if m.get("duration_secs") is None:
        return "FAIL: the manifest has no duration_secs"
    rate, warmup, end = m["rate_ops_s"], m.get("warmup_secs") or 0, m["duration_secs"]
    first, f = max(0, warmup - BACKLOG_TROUGH_SECS), run_dir / "throughput.csv"
    rows = [line.split(",") for line in f.read_text().split()] if f.exists() else []
    committed = {int(t): float(n) for t, n in rows if first <= int(t) < end}
    window = [n for t, n in committed.items() if t >= warmup]
    if not window:
        return "FAIL: throughput.csv has no measurement-window rows"
    due, f = None, run_dir / "outcomes.csv"
    if f.exists():
        with f.open(newline="") as fh:
            outcomes = csv.DictReader(fh)
            if "due_committed" in (outcomes.fieldnames or ()):
                due = sum(int(r["due_committed"]) for r in outcomes if warmup <= int(r["t_off"]) < end)
    if due is None:
        return f"FAIL: {NOT_COUNTED}"
    if len(committed) != end - first:
        return (f"FAIL: throughput.csv has {len(committed)} of the {end - first} seconds"
                f" [{first}, {end}) — a missing second is not a quiet one (§4 meta-rule)")
    backlog, total = {}, 0
    for t in range(first, end):
        total += rate - committed[t]
        backlog[t] = total
    before = min((backlog[t] for t in range(first, warmup)), default=0)
    growth = min(backlog[t] for t in range(max(warmup, end - BACKLOG_TROUGH_SECS), end)) - before
    planned, mean = rate * (end - warmup), statistics.fmean(window)
    if due / planned >= ON_SCHEDULE_MIN and growth / planned <= BACKLOG_GROWTH_MAX:
        return None
    return (f"FAIL: the run did not hold its rate: {due} of the {planned} ops due in"
            f" [{warmup}, {end}) s ({100 * due / planned:.2f}%) committed within {ON_SCHEDULE_SECS} s"
            f" of their planned send time; the backlog grew by {growth:.0f} ops in"
            f" [{warmup}, {end}) s ({100 * growth / planned:.2f}% of the planned ops); completed"
            f" there: {100 * mean / rate:.1f}% of target ({mean:.1f}/{rate} ops/s) — client-bound?")


def judge(run_dir, m):
    """One step against D22: status complete, 0 errors in the status window
    [warmup, end) (the manifest's errors less those that completed in a
    warmup second per outcomes.csv; without outcomes.csv the whole-run
    count, which is stricter), 0 unsent, achieved >= 95 % of offered over
    the measured window [warmup, duration), a missing second counting as 0,
    and the campaign's rate_adherence gate passed (CR-32), so r_max is a rate
    that passes it. "uncounted": only the due_committed count is missing.
    The runner's StepLadder.notQualifying is the same rule (shared cases:
    harness/src/test/resources/step-qualification)."""
    rate = m.get("rate_ops_s")
    tp = {}
    if m.get("duration_secs") is not None:
        tp = analyse.read_throughput(run_dir, {"warmup_secs": m.get("warmup_secs"),
                                               "duration_secs": m["duration_secs"]})
    achieved = tp.get("mean_ops_s")
    errors, unsent = m.get("errors"), m.get("omitted_by_schedule")
    why = []
    if m.get("status") != "complete":
        why.append(f"status {m.get('status')}")
    if errors is None or unsent is None:
        why.append("the manifest has no errors or omitted_by_schedule count")
    else:
        in_window = errors - warmup_errors(run_dir, m.get("warmup_secs") or 0)
        if in_window < 0:
            why.append("outcomes.csv counts more warmup errors than the manifest has")
        why += [f"{in_window} errors"] * (in_window > 0) + [f"{unsent} unsent"] * (unsent > 0)
    if not rate:
        why.append("the manifest has no rate_ops_s")
    elif achieved is None:
        why.append("no throughput in [warmup, duration)")
    elif achieved < QUALIFY_SHARE * rate:
        why.append(f"achieved {100 * achieved / rate:.1f} % < {100 * QUALIFY_SHARE:.0f} %")
    held = rate_adherence(run_dir, m) if rate else None
    if held:
        why.append(f"rate_adherence {held}")
    f = run_dir / "validity.json"
    gates = json.loads(f.read_text()).get("gates", []) if f.exists() else []
    cpu = next((g.get("detail", "") for g in gates
                if g["gate"] == "loadgen_cpu" and g["state"] == "FAIL"), None)
    return dict(run_id=m.get("run_id"), rate=rate, achieved=achieved, errors=errors, cpu=cpu,
                unsent=unsent, status=m.get("status"), window=m.get("window"),
                p99_us=analyse.read_latency(run_dir).get("p99"), ok=not why, why=why,
                uncounted=why == [f"rate_adherence FAIL: {NOT_COUNTED}"])


def load_steps(roots, environment):
    """{(system, size): {rate: [verdict, ...]}} over the STEP rows of every
    root's plan.tsv (a planned step with no run dir has no verdict), the
    steps the runner skipped by design {(system, size): {rate: note}}, and
    the problems and warnings found on the way."""
    steps, skips, problems, warnings = {}, {}, [], []
    for root in map(Path, roots):
        plan = analyse.read_plan(root)
        if plan is None:
            problems.append(f"{root}: no plan.tsv beside the tree or one level up")
            continue
        rows = [r for r in plan.values() if r.get("exp") == STEP_EXP]
        if not rows:
            problems.append(f"{root}: its plan.tsv has no {STEP_EXP} rows (not a step-test tree)")
            continue
        found, other_env, judged = {}, 0, {}
        for f in sorted(root.rglob("manifest.json")):
            try:
                m = json.loads(f.read_text())
            except (OSError, ValueError) as e:
                problems.append(f"{f}: unreadable manifest: {e}")
                continue
            found.setdefault(m.get("run_id"), []).append((f.parent, m))
        for r in rows:
            system, size, rate = r["system"], int(r["size"]), int(r["rate_ops_s"])
            verdicts = steps.setdefault((system, size), {}).setdefault(rate, [])
            runs = found.get(r["run_id"], [])
            if len(runs) > 1:
                problems.append(f"{r['run_id']}: {len(runs)} run dirs under {root} (give the"
                                f" results tree, not the archive with failed-attempts/)")
                continue
            if not runs:
                continue
            d, m = runs[0]
            if (m.get("system"), m.get("cluster_size"), m.get("rate_ops_s")) != (system, size, rate):
                problems.append(f"{d}: the manifest says {m.get('system')} n={m.get('cluster_size')}"
                                f" at {m.get('rate_ops_s')} ops/s, the plan {system} n={size} at {rate}")
                continue
            if m.get("environment") != environment:
                other_env += 1
                continue
            verdicts.append(judge(d, m))
            judged[r["run_id"]] = verdicts[-1]
        read_ledger(root, {r["run_id"]: r for r in rows}, found, judged, skips, problems, warnings)
        if other_env:
            envs = sorted({str(m.get("environment")) for runs in found.values() for _, m in runs})
            problems.append(f"{root}: {other_env} step runs are environment={'/'.join(envs)}, not"
                            f" {environment} (--environment admits another one; never for"
                            f" the campaign's rates)")
    return steps, skips, problems, warnings


def read_ledger(root, rows, found, judged, skips, problems, warnings):
    """<out>/skipped.tsv (the runner's StepLadder): the steps it skipped by
    design after 2 consecutive steps that did not qualify. Each line is
    checked against this script's own D22 judgement, so a drift between
    the Java and the Python rule shows here, on real data, and against the
    ladder: the two stopping steps are the two directly below the first
    skipped step, and every step above that one is in the ledger."""
    f = analyse.find_archive_file(root, "skipped.tsv")
    if f is None:
        return
    listed = {}
    with f.open(newline="") as fh:
        for e in csv.DictReader(fh, delimiter="\t"):
            rid, after = e.get("run_id"), [x for x in (e.get("stopped_after") or "").split(",") if x]
            r = rows.get(rid)
            if r is None:
                problems.append(f"{f}: {rid} is not a step of the plan")
                continue
            if not after or not e.get("reason"):
                problems.append(f"{f}: {rid} has no stopped_after or no reason")
                continue
            listed[rid] = after
            if len(after) != 2:
                problems.append(f"{f}: {rid} stopped after {len(after)} steps, not 2")
            if found.get(rid):
                problems.append(f"{f}: {rid} is skipped, yet it has a run")
            for a in after:
                if a not in judged:
                    warnings.append(f"{f}: {rid} stopped after {a}, which has no run (its attempt"
                                    f" threw or wrote no manifest: see journal.jsonl)")
                elif judged[a]["ok"]:
                    problems.append(f"{f}: {rid} stopped after {a}, but {a} qualifies under"
                                    f" D22 here: the runner and step_test.py disagree")
            skips.setdefault((r["system"], int(r["size"])), {})[int(r["rate_ops_s"])] = \
                f"skipped by design (ladder stopped after {','.join(after)})"
    ladders = {}
    for rid, r in rows.items():
        ladders.setdefault((r["system"], int(r["size"])), []).append((int(r["rate_ops_s"]), rid))
    for (system, size), steps in ladders.items():
        ids = [rid for _, rid in sorted(steps)]
        first = next((i for i, rid in enumerate(ids) if rid in listed), None)
        if first is None:
            continue
        below = ids[max(0, first - 2):first]
        for rid in ids[first:]:
            if rid not in listed:
                problems.append(f"{f}: {rid} is above the stop of {system} n={size} but not in"
                                f" {f.name}")
            elif len(listed[rid]) == 2 and listed[rid] != below:
                problems.append(f"{f}: {rid} stopped after {','.join(listed[rid])}, not the 2"
                                f" steps directly below the first skipped step"
                                f" ({','.join(below)})")


def report_line(name, rate, v):
    if v is None:
        return f"  {name} {rate:>7} ops/s  no run"
    achieved = "-" if v["achieved"] is None else \
        f"{v['achieved']:.1f} ({100 * v['achieved'] / rate:.1f} %)"
    p99 = "-" if v["p99_us"] is None else f"{v['p99_us'] / 1000:.1f} ms"
    return (f"  {name} {rate:>7} ops/s  achieved {achieved}  errors {v['errors']}"
            f"  unsent {v['unsent']}  p99 {p99}  window {v['window']}  {v['status']}"
            f"  -> {'qualifies' if v['ok'] else 'no: ' + '; '.join(v['why'])}")


def ladder_factor(rates):
    """The factor that rebuilds these ladder rates exactly with ladder(), to
    the fewest decimals; else the geometric mean step, to 4 decimals."""
    est = (rates[-1] / rates[0]) ** (1 / (len(rates) - 1))
    for decimals in range(1, 7):
        f = round(est, decimals)
        if f > 1 and ladder(rates[0], f, len(rates)) == rates:
            return f
    return round(est, 4)


def hint(roots, system, size, rate, steps, out, extend):
    """A copyable plan command for (system, size) (P-R2): `steps` steps of
    the ladder in the plan.tsv that has a step at `rate`, from `rate` on, or
    the `steps` steps above it when `extend`. Above that plan's top step the
    ladder goes on with its factor from its first step. The steps are given
    exactly with --ladder (review-B-R7 L4): ladder() rounds from its start,
    so a ladder restarted at a middle step can be 1 op/s off (1562 x 1.25
    gives 1952; the 1000 x 1.25 ladder's step is 1953). The warmup and
    measure come from that plan too; --measure is given only when it
    overrode D22's max(120 s, 15000 / rate). With no such plan: the default
    factor and warmup. The plan does not record the inventory, so it names
    the runbook's deploy/inventory.env. Limit (review-B-R7 R4): if that plan
    is a 2-step one a hint built, its factor (e.g. 1.2503) can put the new
    steps 1-2 op/s off the original ladder's; they are above every existing
    step, so none collides."""
    warmup, measure = gen_plan.DEFAULT_WARMUP, ""
    steps_out = ladder(round(rate * DEFAULT_FACTOR) if extend else rate, DEFAULT_FACTOR, steps)
    for root in map(Path, roots):
        rows = [r for r in (analyse.read_plan(root) or {}).values() if r.get("exp") == STEP_EXP
                and r["system"] == system and int(r["size"]) == size]
        rates = sorted(int(r["rate_ops_s"]) for r in rows)
        if rate not in rates or len(rates) < 2:
            continue
        factor = ladder_factor(rates)
        full = ladder(rates[0], factor, len(rates) + steps)
        if full[:len(rates)] != rates:      # not a ladder() ladder: go on from its top
            full = rates + ladder(rates[-1], factor, steps + 1)[1:]
        i = rates.index(rate) + extend
        steps_out = full[i:i + steps]
        warmup = int(rows[0]["warmup"])
        m = {int(r["rate_ops_s"]): int(r["duration"]) - int(r["warmup"]) for r in rows}
        if any(v != max(gen_plan.STEADY_MIN_MEASURE, math.ceil(gen_plan.N_FLOOR / k))
               for k, v in m.items()):
            measure = f" --measure {max(m.values())}"
        break
    return (f"`scripts/step_test.py plan --only {system}:{size}"
            f" --ladder {system}={','.join(map(str, steps_out))} --warmup {warmup}{measure}"
            f" --inventory deploy/inventory.env --out {out}`")


def evaluate(roots, matrix, environment=analyse.ADMITTED_ENV):
    """r_max, p99 and window per (system, size) of the matrix (and of the
    trees). Returns (rates, report lines, warnings, problems); rates.json
    may be written only when problems is empty."""
    steps, skips, problems, warnings = load_steps(roots, environment)
    rates, report = {}, []
    for system, size in dict.fromkeys(matrix_pairs(matrix) + list(steps)):
        name = f"{system} n={size}"
        lad = steps.get((system, size))
        if not lad:
            problems.append(f"{name}: no step-test ladder in the plan.tsv of {list(map(str, roots))}")
            continue
        for rate in sorted(lad):
            skip = skips.get((system, size), {}).get(rate)
            report += [report_line(name, rate, v) for v in lad[rate]] or \
                [f"  {name} {rate:>7} ops/s  {skip}" if skip else report_line(name, rate, None)]
        # Neither qualified nor saturated: it can set neither r_max nor the step above.
        uncounted = sorted(r for r in lad if any(v["uncounted"] for v in lad[r]))
        if uncounted:
            problems.append(f"{name}: the steps {uncounted} ops/s have no due_committed in"
                            f" outcomes.csv (a harness before D46), so rate_adherence cannot"
                            f" judge them: run the step test again with this harness")
            continue
        ok = [r for r in lad if lad[r] and all(v["ok"] for v in lad[r])]
        if not ok:
            problems.append(f"{name}: no step qualifies (D22: status complete, 0 errors,"
                            f" 0 unsent, achieved >= {100 * QUALIFY_SHARE:.0f} % of offered,"
                            f" rate_adherence passed);"
                            f" start the ladder lower")
            continue
        top = max(ok)
        above = sorted(r for r in lad if r > top)
        if not above:
            cmd = hint(roots, system, size, top, 4, f"step-plan-{system}-n{size}-ext.tsv", True)
            problems.append(
                f"{name}: the top step {top} ops/s qualified, so the ladder never saturated"
                f" and r_max is only a lower bound. Extend it: {cmd}, launch that plan with"
                f" its own --out, then give both trees")
            continue
        if not lad[above[0]]:
            cmd = hint(roots, system, size, above[0], 2, f"step-plan-{system}-n{size}-rerun.tsv",
                       False)
            problems.append(f"{name}: step {above[0]} ops/s, above the best step {top}, has no"
                            f" run (it threw, or the plan stopped early), so saturation is not"
                            f" shown. A step is never rerun in its results tree: {cmd}, launch"
                            f" that plan with its own --out, then give both trees")
            continue
        # P-R1: the largest p99 of every replicate of every qualifying step
        # (all <= r_max; a dip does not qualify, so it never counts), not one
        # sample at r_max. A tie goes to the highest step.
        qualifying = [(v["p99_us"], r) for r in ok for v in lad[r]]
        no_p99 = sorted({r for p, r in qualifying if p is None})
        if no_p99:
            problems.append(f"{name}: no p99 in latency.csv at the qualifying step(s) {no_p99} ops/s")
            continue
        p99, p99_step = max(qualifying)
        dips = sorted(r for r in lad if r < top and r not in ok)
        if dips:
            warnings.append(f"{name}: steps below r_max {top} ops/s did not qualify or did not"
                            f" run: {dips}. D22 takes the highest qualifying step; rerun those"
                            f" steps if in doubt")
        cpu = {r: v["cpu"] for r in (above[0], top) for v in lad[r] if v["cpu"] is not None}
        if top in cpu:
            warnings.append(f"{name}: at r_max {top} ops/s the load generator failed its CPU check"
                            f" ({cpu[top]}), so the campaign's 100 % runs can fail it too")
        elif cpu:
            warnings.append(f"{name}: the load generator, not the system, can be what stopped the"
                            f" ladder at {above[0]} ops/s ({cpu[above[0]]}), so r_max can be too low")
        # ops/s x s = ops in flight: Little's law with 2x headroom (PLAN 5.5).
        window = max(1, math.ceil(2 * top * p99 / 1e6))
        report.append(f"  {name}: r_max {top} ops/s, p99 {p99 / 1000:.1f} ms (the largest over the"
                      f" qualifying steps, at {p99_step} ops/s), window {window}"
                      f" (next step {above[0]} does not qualify)")
        rates.setdefault(system, {})[str(size)] = {
            "r_max": top, "window": window, "p99_us": p99, "p99_step": p99_step,
            "run_id": lad[top][0]["run_id"], "next_rate": above[0], "dips": dips}
    return rates, report, warnings, problems


PROVISIONAL_GATES = ("baseline_error_rate", "window_headroom", "convergence")


def mean_rows(run_dir, lo, hi):
    """throughput.csv's mean over the rows present with lo <= t < hi, as
    ValidityChecker's convergence gate reads it; None without such rows."""
    vals = [float(v) for t, v in (line.split(",") for line in
                                  (run_dir / "throughput.csv").read_text().split()) if lo <= int(t) < hi]
    return statistics.fmean(vals) if vals else None


DRIFT_MAX = 0.10   # PLAN 5.5 step 4: reported, not a gate


def gate_values(d, m):
    """A baseline run's value for each PROVISIONAL gate (PLAN 5.5 step 5), and
    its warmup latency drift (step 4): |p50 of the first 30 s of measurement -
    p50 of the last 30 s of warmup| / the former (PLAN: the warmup's end is
    "within 10 % of" the measurement's start), from the manifest."""
    w, dur = m.get("warmup_secs") or 0, m.get("duration_secs") or 0
    tail, head = mean_rows(d, max(0, w - 60), w), mean_rows(d, w, min(dur, w + 60))
    f = d / "metrics" / "harness_inflight.csv"
    # As window_headroom judges it (CR-8): from the warmup's end, the end open.
    # started_at to the millisecond, as the gate reads it.
    start = analyse.run_start(m)
    judged = None if start is None else start + float("0" + m["started_at"][19:-1][:4]) + w
    peak = max((float(x.rsplit(",", 1)[1]) for x in f.read_text().splitlines()[1:]
                if x.strip() and float(x.split(",", 1)[0]) >= judged),
               default=None) if f.exists() and judged is not None else None
    p50_tail, p50_head = m.get("p50_warmup_last30_us"), m.get("p50_measure_first30_us")
    return {"non_committed_rate": m.get("non_committed_rate"),
            "peak_occupancy": round(peak / m["window"], 4) if peak is not None and m.get("window") else None,
            "convergence": round(abs(head - tail) / tail, 4) if tail and head is not None else None,
            "warmup_latency_drift": round(abs(p50_head - p50_tail) / p50_head, 4)
            if p50_head and p50_tail is not None else None}


def readout(roots):
    """The pilot baselines' read-out: per run, kept or excluded, its
    PROVISIONAL gate values and its warmup latency drift; per (system, size),
    the worst kept value next to the threshold in force (from validity.json;
    the drift against DRIFT_MAX); per leader_kill run, N1."""
    lines, worst, kept_n, thresholds = [], {}, {}, {}
    for f in sorted(p for root in map(Path, roots) for p in root.rglob("manifest.json")):
        d, m = f.parent, json.loads(f.read_text())
        v = json.loads((d / "validity.json").read_text()) if (d / "validity.json").exists() else {}
        thresholds.update({g["gate"]: g["threshold"] for g in v.get("gates", [])
                           if g.get("gate") in PROVISIONAL_GATES and g.get("threshold")})
        fails = [g["gate"] for g in v.get("gates", []) if g.get("state") == "FAIL"]
        kept = m.get("status") == "complete" and v.get("valid") is True
        verdict = "kept" if kept else (f"EXCLUDED (status {m.get('status')}, failed gates {fails}"
                                       f"{'' if v else ', no validity.json'})")
        if m.get("scenario") != "baseline":
            post = analyse.read_post_mark(d, m)
            lines.append(f"  {m['run_id']} (N1): {verdict}; error_rate {m.get('error_rate')},"
                         f" pre_mark_non_committed_rate {m.get('pre_mark_non_committed_rate')}, after"
                         f" the mark " + ", ".join(f"{k} {post['post_mark_' + k]}" for k in (
                             "committed", "rejected", "indeterminate") if post))
            continue
        vals, key = gate_values(d, m), (m["system"], m["cluster_size"])
        lines.append(f"  {m['run_id']}: {verdict}; " + ", ".join(f"{k} {x}" for k, x in vals.items()))
        kept_n.setdefault(key, 0)
        if kept:
            kept_n[key] += 1
            for k, x in vals.items():
                if x is not None:
                    worst.setdefault(key, {})[k] = max(worst.get(key, {}).get(k, x), x)
    for (system, size), n in kept_n.items():
        if not n:
            lines.append(f"{system} n={size}: no kept run")
            continue
        w = dict(worst.get((system, size), {}))
        d = w.pop("warmup_latency_drift", None)
        lines.append(f"{system} n={size} ({n} kept runs): worst " + ", ".join(
            [f"{k} {x}" for k, x in w.items()] + ["warmup_latency_drift none" if d is None else
             f"warmup_latency_drift {d}" + (f" (> {DRIFT_MAX}: lengthen the warmup)" if d > DRIFT_MAX else "")]))
    if not lines:
        return []
    return lines + [f"threshold in force, {g}: {t}" for g, t in thresholds.items()] + [
        "run length (PLAN 5.5 step 4, reported, not a gate): warmup_latency_drift ="
        f" |p50 first 30 s of measurement - p50 last 30 s of warmup| / the former <= {DRIFT_MAX},"
        " else lengthen the warmup"]


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--selftest", action="store_true")
    sub = p.add_subparsers(dest="cmd")
    pl = sub.add_parser("plan", help="write the step plan (plan.tsv for campaign-run --plan)")
    pl.add_argument("--out", required=True)
    pl.add_argument("--matrix", default=str(REPO / "campaign" / "matrix.yaml"))
    pl.add_argument("--only", action="append", default=[], metavar="SYSTEM:SIZE")
    pl.add_argument("--start", action="append", default=[], metavar="SYSTEM=RATE")
    pl.add_argument("--ladder", action="append", default=[], metavar="SYSTEM=R1,R2,...",
                    help="exact rising rates for SYSTEM, in place of its --start/--factor/--steps")
    pl.add_argument("--factor", type=float, default=DEFAULT_FACTOR)
    pl.add_argument("--steps", type=int, default=DEFAULT_STEPS)
    pl.add_argument("--inventory")
    pl.add_argument("--warmup", type=int)
    pl.add_argument("--measure", type=int)
    ra = sub.add_parser("rates", help="read the step-test result trees, write rates.json")
    ra.add_argument("results", nargs="+", help="results tree(s), plan.tsv beside or one up")
    ra.add_argument("--out", required=True)
    ra.add_argument("--matrix", default=str(REPO / "campaign" / "matrix.yaml"))
    ra.add_argument("--environment", default=analyse.ADMITTED_ENV)
    ro = sub.add_parser("readout", help="the pilot baselines' PROVISIONAL gate values and N1")
    ro.add_argument("results", nargs="+", help="the baseline plan's results tree(s)")
    a = p.parse_args(argv)
    if a.selftest:
        return selftest()
    if a.cmd is None:
        p.error("a command (plan, rates or readout) or --selftest is required")
    if a.cmd == "rates":
        return rates_main(a)
    if a.cmd == "readout":
        lines = readout(a.results)
        print("\n".join(lines) if lines else "no run (no manifest.json) under the trees given")
        return 0 if lines else 2
    try:
        pairs = parse_pairs(a.only) or matrix_pairs(gen_plan.load_matrix(a.matrix))
        rows = build_plan(pairs, parse_starts(a.start), a.factor, a.steps,
                          gen_plan.inventory_environment(a.inventory), a.warmup, a.measure,
                          parse_ladders(a.ladder, pairs))
    except Refused as e:
        print(e, file=sys.stderr)
        return 2
    Path(a.out).write_text(gen_plan.to_tsv(rows))
    n = max(r["position"] for r in rows)      # the longest ladder (--ladder sets its own)
    k = min(6, n)   # the runbook's nominal case (§8)
    print(f"{len(rows)} runs in {len(pairs)} ladders -> {a.out}\n"
          f"cloud time at ~{OVERHEAD_S} s overhead per run: at most ~{estimate_hours(rows):.1f} h"
          f" (every step once; campaign-run never retries a step). A ladder stops 2 steps"
          f" after r_max: ~{estimate_hours(rows, r_max_step=k):.1f} h if r_max is step {k}"
          f" of {n}")
    return 0


def rates_main(a):
    rates, report, warnings, problems = evaluate(a.results, gen_plan.load_matrix(a.matrix),
                                                 a.environment)
    print("\n".join(report))
    for w in warnings:
        print("WARNING:", w, file=sys.stderr)
    if problems:
        print("rates.json refused (nothing written):\n  " + "\n  ".join(problems),
              file=sys.stderr)
        return 2
    Path(a.out).write_text(json.dumps(rates, indent=2) + "\n")
    print(f"{sum(len(v) for v in rates.values())} system/size pairs -> {a.out}")
    return 0


# ---------------------------------------------------------------- selftest

def plan_rows(**kw):
    """The default plan for the committed matrix, on aws."""
    matrix = gen_plan.load_matrix(REPO / "campaign" / "matrix.yaml")
    args = dict(pairs=matrix_pairs(matrix), starts=DEFAULT_START, factor=DEFAULT_FACTOR,
                steps=DEFAULT_STEPS, environment="aws")
    args.update(kw)
    return build_plan(**args)


def case_ladder():
    assert ladder(1000, 1.25, 4) == [1000, 1250, 1562, 1953], ladder(1000, 1.25, 4)
    # Rounding never repeats a rate: the next step is at least one higher.
    assert ladder(1, 1.25, 3) == [1, 2, 3], ladder(1, 1.25, 3)


def case_default_plan():
    rows = plan_rows()
    # One ladder per (system, size) of the matrix, in matrix order.
    pairs = list(dict.fromkeys((r["system"], r["size"]) for r in rows))
    assert pairs == [("etcd", 3), ("paxos", 3), ("epaxos", 3), ("tendermint", 4),
                     ("etcd", 5), ("etcd", 7), ("tendermint", 7)], pairs
    # review-B-P M1: 14 steps, so a ladder that has not saturated at the old
    # top (etcd 7451, Paxi 3725, CometBFT 745) runs on instead of needing an
    # extension; the early stop makes the extra steps free when it saturates.
    assert DEFAULT_STEPS == 14 and len(rows) == 98, len(rows)
    tops = {r["system"]: r["rate_ops_s"] for r in rows}
    assert tops == {"etcd": 18190, "paxos": 9095, "epaxos": 9095, "tendermint": 1819}, tops
    for block, pair in enumerate(pairs, 1):
        lad = [r for r in rows if (r["system"], r["size"]) == pair]
        assert {r["block"] for r in lad} == {block}, (pair, block)
        assert [r["position"] for r in lad] == list(range(1, DEFAULT_STEPS + 1))
        rates = [r["rate_ops_s"] for r in lad]
        assert rates == ladder(DEFAULT_START[pair[0]], DEFAULT_FACTOR, DEFAULT_STEPS)
    assert {(r["exp"], r["scenario"], r["rate_pct"], r["fault_at"], r["target"], r["seed"],
             r["conflict"]) for r in rows} == {("STEP", "baseline", 100, "-", "-", 0, 0.0)}
    assert {(r["system"], r["durability"], r["routing"]) for r in rows if r["size"] == 3} \
        == {(s, *gen_plan.DEFAULTS[s]) for s in ("etcd", "paxos", "epaxos")}
    ids = [r["run_id"] for r in rows]
    assert len(set(ids)) == len(ids) and all(gen_plan.RUN_ID.fullmatch(i) for i in ids)
    assert "etcd-n3-step-r1000" in ids and "tendermint-n7-step-r100" in ids, ids[:3]


def case_d22_run_length():
    rows = plan_rows()
    for r in rows:
        measure = max(120, math.ceil(15000 / r["rate_ops_s"]))
        assert (r["warmup"], r["duration"]) == (60, 60 + measure), r
    assert any(r["duration"] == 210 for r in rows if r["rate_ops_s"] == 100)   # 15000/100


def case_window():
    rows = {r["run_id"]: r["window"] for r in plan_rows()}
    assert rows["etcd-n3-step-r1000"] == 6000                # 1000 ops/s x 6 s
    assert rows["paxos-n3-step-r500"] == 3000
    assert rows["tendermint-n4-step-r100"] == 600
    assert rows["tendermint-n4-step-r745"] == 899 * 4         # 4470 in flight: capped (T12)
    assert rows["tendermint-n7-step-r745"] == 4470            # under 899 x 7: not capped
    assert rows["tendermint-n7-step-r1819"] == 899 * 7        # the top step: capped


def case_only_and_start():
    rows = build_plan([("etcd", 5)], {"etcd": 800}, 1.25, 3, "aws")
    assert [r["run_id"] for r in rows] == ["etcd-n5-step-r800", "etcd-n5-step-r1000",
                                           "etcd-n5-step-r1250"], rows
    assert parse_pairs(["etcd:5", "tendermint:7"]) == [("etcd", 5), ("tendermint", 7)]
    assert parse_starts(["etcd=800"]) == {**DEFAULT_START, "etcd": 800}


def case_refusals():
    short = dict(warmup=10, measure=30)
    refused(lambda: plan_rows(**short), "D22 floor")                  # 100 x 30 < 15000
    refused(lambda: plan_rows(environment=None, **short), "D22 floor")
    assert plan_rows(environment="compose", **short)                   # dress rehearsal
    refused(lambda: build_plan([("kraft", 3)], DEFAULT_START, 1.25, 3, "aws"),
            "no start rate for kraft")
    refused(lambda: plan_rows(factor=1.0), "factor")
    refused(lambda: plan_rows(steps=1), "steps")
    #    A CometBFT window over T12 is refused by gen_plan's own check.
    assert all(r["window"] <= 899 * r["size"] for r in plan_rows() if r["system"] == "tendermint")


def case_tsv_and_cli():
    with tempfile.TemporaryDirectory() as td, quiet():
        out = Path(td) / "step-plan.tsv"
        assert main(["plan", "--out", str(out), "--only", "etcd:3", "--steps", "3"]) == 0
        back = list(csv.DictReader(out.open(), delimiter="\t"))
        assert list(back[0]) == list(gen_plan.COLUMNS), list(back[0])
        assert [b["rate_ops_s"] for b in back] == ["1000", "1250", "1562"]
        assert {b["block"] for b in back} == {"1"}
        inv = Path(td) / "inventory.env"
        inv.write_text("ENVIRONMENT=compose\n")
        #    500 ops/s x 20 s < 15000: only a compose inventory allows it.
        assert main(["plan", "--out", str(out), "--only", "paxos:3", "--steps", "2",
                     "--warmup", "10", "--measure", "20", "--inventory", str(inv)]) == 0
        assert main(["plan", "--out", str(out), "--only", "paxos:3", "--steps", "2",
                     "--warmup", "10", "--measure", "20"]) == 2       # no inventory: the cloud rules


def case_ladder_cli_refusals():
    # review-B-R7 R1, R3: a --ladder the plan cannot use exactly as given is
    # refused (exit 2, a clean line per reason, no plan written), never
    # ignored (a typo built the default 14-step ladder) and never a traceback.
    shape = "give SYSTEM=R1,R2,... (whole ops/s, comma-separated)"
    with tempfile.TemporaryDirectory() as td:
        out = Path(td) / "p.tsv"
        for ladders, needle in (
                (["etdc=1562,1953"], "--ladder etdc=1562,1953: etdc is not a system"),
                (["paxos=500,600"], "--ladder paxos=500,600: paxos is not in the plan"),
                (["etcd=1000,1250", "etcd=1562,1953"],
                 "--ladder etcd=1562,1953: etcd is given twice"),
                (["etcd"], f"--ladder etcd: {shape}"),
                (["etcd="], f"--ladder etcd=: {shape}"),
                (["=1562,1953"], f"--ladder =1562,1953: {shape}"),
                (["etcd=1562.5,1953"], f"--ladder etcd=1562.5,1953: {shape}"),
                (["etcd=1562,,1953"], f"--ladder etcd=1562,,1953: {shape}")):
            err = io.StringIO()
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(err):
                rc = main(["plan", "--out", str(out), "--only", "etcd:3",
                           *[a for v in ladders for a in ("--ladder", v)]])
            assert (rc, needle in err.getvalue(), out.exists()) == (2, True, False), (
                ladders, rc, err.getvalue())
        # Still accepted: one --ladder per system, for every size of it in --only.
        with quiet():
            assert main(["plan", "--out", str(out), "--only", "etcd:3", "--only", "etcd:5",
                         "--ladder", "etcd=1562,1953"]) == 0
        assert [r["run_id"] for r in csv.DictReader(out.open(), delimiter="\t")] == [
            "etcd-n3-step-r1562", "etcd-n3-step-r1953", "etcd-n5-step-r1562", "etcd-n5-step-r1953"]


def case_estimate():
    # Every step runs at most once (campaign-run never retries a step); a
    # ladder stops 2 steps after r_max, so with r_max at step k it costs its
    # first k + 2 steps.
    rows = [{"system": s, "size": 3, "duration": d} for s in ("etcd", "paxos")
            for d in (180, 180, 180, 240)]
    assert estimate_hours(rows, overhead=60) == 8 * 240 / 3600 + 2 * 60 / 3600
    assert estimate_hours(rows, overhead=60, r_max_step=1) == 6 * 240 / 3600
    assert estimate_hours(rows, overhead=60, r_max_step=3) == estimate_hours(rows, overhead=60)


PLAN_CASES = [case_ladder, case_default_plan, case_d22_run_length, case_window,
              case_only_and_start, case_refusals, case_tsv_and_cli, case_ladder_cli_refusals,
              case_estimate]


def one_cell(*pairs):
    """A matrix that needs exactly these (system, size) pairs."""
    return {"blocks": 1, "cells": [
        {"exp": "E1", "system": s, "size": n, "scenario": "baseline", "rate_pct": 100,
         "reps": 1} for s, n in pairs]}


def short_plan(pairs=(("etcd", 3),), starts=None, steps=4):
    """A step plan with 6 s runs (2 s warmup): etcd 1000, 1250, 1562, 1953."""
    return build_plan(list(pairs), starts or DEFAULT_START, 1.25, steps, "compose",
                      warmup=2, measure=4)


def tree(td, rows, outcome, env="aws", name="results"):
    """The results tree of a step plan, as campaign-run leaves it: plan.tsv
    and <system>/baseline/size<N>/<run_id>/ (analyse.mk_run writes the run
    files). outcome(row) -> None (no run) or a dict: share (achieved /
    offered, default 1), tps (committed per second, in place of share), errors,
    unsent, status, p99_us (default 30 ms), due (False: the outcomes.csv of a
    harness before D46, without due_committed)."""
    root = Path(td) / name
    root.mkdir(parents=True)
    (root / "plan.tsv").write_text(gen_plan.to_tsv(rows))
    for r in rows:
        o = outcome(r)
        if o is None:
            continue
        d = root / r["system"] / "baseline" / f"size{r['size']}" / r["run_id"]
        errors = o.get("errors", 0)
        tps = o.get("tps") or [r["rate_ops_s"] * o.get("share", 1.0)] * r["duration"]
        analyse.mk_run(d, system=r["system"], env=env, status=o.get("status", "complete"),
                       tps=tps,
                       p50=o.get("p99_us", 30000) // 3, warmup=r["warmup"],   # p99 = 3 x p50
                       extra={"cluster_size": r["size"], "rate_ops_s": r["rate_ops_s"],
                              "window": r["window"], "errors": errors, "rejected": 0,
                              "indeterminate": errors,
                              "omitted_by_schedule": o.get("unsent", 0)})
        due = o.get("due", True)
        ops = round(r["rate_ops_s"] * o.get("share", 1.0))
        (d / "outcomes.csv").write_text(
            "t_off,committed,rejected,indeterminate" + ",due_committed" * due + "\n"
            + "".join(f"{t},{round(n)},0,0" + f",{ops}" * due + "\n" for t, n in enumerate(tps)))
        if o.get("cpu"):                       # the loadgen_cpu gate of ValidityChecker
            (d / "validity.json").write_text(json.dumps({"valid": False, "gates": [
                {"gate": "loadgen_cpu", "state": "FAIL", "detail": o["cpu"]}]}))
    return root


def saturates_at(limit, **at_limit):
    """Steps below `limit` qualify; from it on the system falls behind."""
    sat = dict(share=0.8, errors=40, status="failed")
    sat.update(at_limit)
    return lambda r: {} if r["rate_ops_s"] < limit else sat


def case_rates_basic():
    with tempfile.TemporaryDirectory() as td:
        root = tree(td, short_plan(), saturates_at(1953))
        rates, report, warnings, problems = evaluate([root], one_cell(("etcd", 3)))
        assert not problems and not warnings, (problems, warnings)
        # window = ceil(2 x 1562 ops/s x 0.030 s) = ceil(93.72) = 94 in-flight ops
        # Every step has p99 30 ms: the tie goes to the highest step, r_max.
        assert rates == {"etcd": {"3": {"r_max": 1562, "window": 94, "p99_us": 30000.0,
                                        "p99_step": 1562, "run_id": "etcd-n3-step-r1562",
                                        "next_rate": 1953, "dips": []}}}, rates
        assert any(" 1953 ops/s" in line and "-> no: status failed" in line
                   for line in report), report


def case_rates_names_a_ladder_that_the_loadgen_stopped():
    # r_max must be the system's limit, not the load generator's.
    for hot, text in ((1562, "at r_max 1562 ops/s the load generator failed its CPU check (peak 91 %)"),
                      (1953, "the load generator, not the system, can be what stopped the ladder"
                             " at 1953 ops/s (peak 91 %)")):
        with tempfile.TemporaryDirectory() as td:
            root = tree(td, short_plan(), lambda r: {
                **saturates_at(1953)(r), **({"cpu": "peak 91 %"} if r["rate_ops_s"] == hot else {})})
            rates, _, warnings, problems = evaluate([root], one_cell(("etcd", 3)))
            assert not problems and rates["etcd"]["3"]["r_max"] == 1562, (problems, rates)
            assert len(warnings) == 1 and text in warnings[0], warnings


def case_rates_window_uses_the_largest_qualifying_p99():
    # Finding 2 (P-R1): one p99 sample at r_max is a weak basis for the
    # window. p99 = the largest over EVERY replicate of every qualifying step
    # (all are <= r_max); a dip (below r_max, not qualifying) never feeds it.
    # mk_run writes p99 = 3 x (p99 // 3), so the values are multiples of 3.
    p99 = {1000: 45000, 1250: 90000, 1562: 24000}
    dip = dict(share=0.9, errors=3, status="failed")
    with tempfile.TemporaryDirectory() as td:
        first = tree(td, short_plan(starts={"etcd": 1000}), lambda r: (
            saturates_at(1953)(r) if r["rate_ops_s"] == 1953 else
            {"p99_us": p99[r["rate_ops_s"]], **(dip if r["rate_ops_s"] == 1250 else {})}),
            name="pass1")
        rates, report, warnings, problems = evaluate([first], one_cell(("etcd", 3)))
        assert not problems, problems
        e = rates["etcd"]["3"]
        # ceil(2 x 1562 ops/s x 0.045 s) = ceil(140.58); the dip's 90 ms is not used
        assert (e["r_max"], e["p99_us"], e["p99_step"], e["window"], e["dips"]) == (
            1562, 45000.0, 1000, 141, [1250]), e
        assert e["run_id"] == "etcd-n3-step-r1562", e          # the r_max run, as before
        assert "  etcd n=3: r_max 1562 ops/s, p99 45.0 ms (the largest over the qualifying" \
               " steps, at 1000 ops/s), window 141 (next step 1953 does not qualify)" in report, report
        # A second replicate of step 1000 (another tree) with 60 ms counts; a
        # second replicate of the dip (1250, 90 ms) still does not.
        again = tree(td, short_plan(starts={"etcd": 1000}, steps=2), lambda r: (
            {"p99_us": 60000} if r["rate_ops_s"] == 1000 else {"p99_us": 90000, **dip}),
            name="pass2")
        rates, _, _, problems = evaluate([first, again], one_cell(("etcd", 3)))
        assert not problems, problems
        e = rates["etcd"]["3"]
        assert (e["p99_us"], e["p99_step"], e["window"]) == (60000.0, 1000, 188), e   # 187.44


def hint_command(problem):
    """The command a refusal hint prints between backticks, as argv for main()."""
    cmd = shlex.split(problem.split("`")[1])
    assert cmd[:2] == ["scripts/step_test.py", "plan"], cmd
    return cmd[1:]


def run_hint(problem, td):
    """Run a hint's command (its --out moved into td) -> the plan rows it writes."""
    argv = hint_command(problem)
    argv[argv.index("--out") + 1] = str(Path(td) / "hint-plan.tsv")
    with quiet():
        assert main(argv) == 0, argv
    return list(csv.DictReader((Path(td) / "hint-plan.tsv").open(), delimiter="\t"))


def case_rates_hints_rebuild_the_ladder():
    # Finding 3 (P-R2): a refusal hint's command must give the same ladder
    # shape the original plan used (factor, warmup, measure), not the
    # defaults. The original: factor 1.5, warmup 30 s, measure 150 s.
    rows = build_plan([("etcd", 3)], {"etcd": 1000}, 1.5, 3, "aws", warmup=30, measure=150)
    assert [r["rate_ops_s"] for r in rows] == [1000, 1500, 2250]
    with tempfile.TemporaryDirectory() as td:
        # Never saturated: extend from the next step, 2250 x 1.5 = 3375.
        root = tree(td, rows, lambda r: {}, name="never")
        _, _, _, problems = evaluate([root], one_cell(("etcd", 3)))
        assert len(problems) == 1 and "never saturated" in problems[0], problems
        ext = run_hint(problems[0], td)
        assert [int(r["rate_ops_s"]) for r in ext] == ladder(3375, 1.5, 4), ext
        assert {(r["warmup"], int(r["duration"]) - int(r["warmup"])) for r in ext} == {("30", 150)}, ext
        # The step above r_max has no run: rerun it and the next one, same shape.
        root = tree(td, rows, lambda r: None if r["rate_ops_s"] == 1500 else
                    saturates_at(2250)(r), name="missing")
        _, _, _, problems = evaluate([root], one_cell(("etcd", 3)))
        assert len(problems) == 1 and "no run" in problems[0], problems
        again = run_hint(problems[0], td)
        assert [int(r["rate_ops_s"]) for r in again] == [1500, 2250], again
        assert {(r["warmup"], int(r["duration"]) - int(r["warmup"])) for r in again} == {("30", 150)}
    # A ladder on the default D22 measure gets no --measure, so each rebuilt
    # step keeps max(120 s, 15000 / rate).
    rows = build_plan([("tendermint", 4)], {"tendermint": 100}, 1.25, 3, "aws")
    with tempfile.TemporaryDirectory() as td:
        root = tree(td, rows, lambda r: {})
        _, _, _, problems = evaluate([root], one_cell(("tendermint", 4)))
        assert "--measure" not in problems[0] and "--ladder tendermint=195,244,305,381" in \
            problems[0], problems
        ext = run_hint(problems[0], td)
        assert [int(r["rate_ops_s"]) for r in ext] == ladder(195, 1.25, 4), ext
        assert all(int(r["duration"]) - int(r["warmup"]) == max(120, math.ceil(15000 / int(r["rate_ops_s"])))
                   and r["warmup"] == "60" for r in ext), ext


def case_rates_hints_keep_the_original_rungs():
    # review-B-R7 L4: ladder() rounds from its start, so a ladder restarted at
    # a middle rung drifts: ladder(1562, 1.25, 2) = [1562, 1952], while the
    # original 1000 x 1.25 ladder's next rung is 1953. The hints must give
    # the original's rungs exactly (rerun) and its exact continuation (extend).
    rows = build_plan([("etcd", 3)], {"etcd": 1000}, 1.25, 4, "aws")
    assert [r["rate_ops_s"] for r in rows] == [1000, 1250, 1562, 1953]
    assert ladder(1562, 1.25, 2) == [1562, 1952]          # what --start/--factor would give
    with tempfile.TemporaryDirectory() as td:
        root = tree(td, rows, lambda r: None if r["rate_ops_s"] == 1562 else
                    saturates_at(1953)(r), name="missing")
        _, _, _, problems = evaluate([root], one_cell(("etcd", 3)))
        assert len(problems) == 1 and "no run" in problems[0], problems
        again = run_hint(problems[0], td)
        assert [int(r["rate_ops_s"]) for r in again] == [1562, 1953], again
        root = tree(td, rows, lambda r: {}, name="never")
        _, _, _, problems = evaluate([root], one_cell(("etcd", 3)))
        ext = run_hint(problems[0], td)
        # 1953 x 1.25 restarted would give [2441, 3051, 3814, 4768].
        assert [int(r["rate_ops_s"]) for r in ext] == ladder(1000, 1.25, 8)[4:] == [
            2441, 3052, 3815, 4768], ext
    # --ladder needs no start, and is refused unless it is >= 2 rising rates >= 1.
    rows = build_plan([("etcd", 3)], {}, 1.25, 14, "aws", ladders={"etcd": [1562, 1953]})
    assert [(r["position"], r["rate_ops_s"]) for r in rows] == [(1, 1562), (2, 1953)], rows
    # A plan no factor rebuilds with ladder() (here a hand-made --ladder):
    # the rerun still takes its own steps.
    rows = build_plan([("etcd", 3)], {}, 1.25, 14, "aws", ladders={"etcd": [1000, 1300, 1600]})
    with tempfile.TemporaryDirectory() as td:
        root = tree(td, rows, lambda r: None if r["rate_ops_s"] == 1300 else
                    saturates_at(1600)(r))
        _, _, _, problems = evaluate([root], one_cell(("etcd", 3)))
        again = run_hint(problems[0], td)
        assert [int(r["rate_ops_s"]) for r in again] == [1300, 1600], again
    for bad in ([1562], [1953, 1562], [1562, 1562], [0, 5]):
        try:
            build_plan([("etcd", 3)], {}, 1.25, 4, "aws", ladders={"etcd": bad})
        except Refused as e:
            assert f"--ladder etcd: give 2 or more rising rates >= 1 (got {bad})" in str(e), e
        else:
            raise AssertionError(f"--ladder {bad} accepted")


def case_rates_errors_and_unsent():
    # An otherwise qualifying step with 1 error, or 1 unsent op, does not qualify.
    for flaw in ({"errors": 1}, {"unsent": 1}):
        with tempfile.TemporaryDirectory() as td:
            root = tree(td, short_plan(), saturates_at(1562, share=1.0, status="complete",
                                                       **({"errors": 0} | flaw)))
            rates, report, _, problems = evaluate([root], one_cell(("etcd", 3)))
            assert not problems, problems
            assert rates["etcd"]["3"]["r_max"] == 1250, (flaw, rates)
            assert rates["etcd"]["3"]["next_rate"] == 1562
            word = "1 errors" if "errors" in flaw else "1 unsent"
            verdicts = [line.split("->")[1] for line in report if " 1562 ops/s" in line]
            assert verdicts and word in verdicts[0], (word, report)


def case_rates_95_boundary():
    # achieved >= 95 % of offered qualifies; 94.9 % does not. The missing ops
    # are all in the last second: spread evenly they would be a growing
    # backlog, which rate_adherence rejects from 1 % on (CR-32).
    with tempfile.TemporaryDirectory() as td:
        rows = short_plan(starts={"etcd": 1000}, steps=2)        # 1000, 1250
        root = tree(td, rows, lambda r: {"tps": [1000] * 5 + [800]} if r["rate_ops_s"] == 1000
                    else {"tps": [1250] * 5 + [995]})     # mean 1186.25 = 94.9 %
        rates, _, _, problems = evaluate([root], one_cell(("etcd", 3)))
        assert not problems and rates["etcd"]["3"]["r_max"] == 1000, (problems, rates)


def case_rates_the_lag_the_gate_rejects():
    # CR-32: a step 1.5 % too slow has no error and achieves 98.5 %, but no
    # campaign run at that rate passes rate_adherence: it is not r_max.
    rows = build_plan([("etcd", 3)], {"etcd": 1000}, 1.25, 3, "aws")
    with tempfile.TemporaryDirectory() as td:
        root = tree(td, rows, lambda r: {} if r["rate_ops_s"] < 1562 else
                    {"tps": [1562 * 0.985] * r["duration"]})
        rates, report, _, problems = evaluate([root], one_cell(("etcd", 3)))
        assert not problems and rates["etcd"]["3"]["r_max"] == 1250, (problems, rates)
        assert any(" 1562 ops/s" in x and "rate_adherence" in x and "backlog" in x for x in report), report


def case_rates_refuses_a_tree_without_due_committed():
    # CR-32: a tree of a harness before D46 is refused for what it lacks. A
    # lower ladder would not help, so the refusal does not advise one.
    with tempfile.TemporaryDirectory() as td:
        root = tree(td, short_plan(), lambda r: {**saturates_at(1953)(r), "due": False})
        rates, _, _, problems = evaluate([root], one_cell(("etcd", 3)))
        assert rates == {} and len(problems) == 1, (rates, problems)
        assert "no due_committed" in problems[0] and "run the step test again" in problems[0], problems
        assert "start the ladder lower" not in problems[0], problems
        with quiet():
            assert main(["rates", str(root), "--out", td + "/rates.json"]) == 2
            assert main(["readout", str(root)]) == 0
        assert not Path(td, "rates.json").exists()
        # As an extension above a judged ladder it does not show saturation.
        new = tree(td, short_plan(steps=3), lambda r: {}, name="new")
        ext = tree(td, short_plan(starts={"etcd": 1953}, steps=2), lambda r: {"due": False}, name="ext")
        rates, _, _, problems = evaluate([new, ext], one_cell(("etcd", 3)))
        assert rates == {} and "[1953, 2441]" in problems[0], (rates, problems)


def case_rates_failed_run():
    # status failed alone (complete counts, 100 % achieved) disqualifies.
    with tempfile.TemporaryDirectory() as td:
        root = tree(td, short_plan(), saturates_at(1562, share=1.0, errors=0))
        rates, _, _, problems = evaluate([root], one_cell(("etcd", 3)))
        assert not problems and rates["etcd"]["3"]["r_max"] == 1250, (problems, rates)


def case_rates_dip():
    # Not monotonic: 1250 fails, 1562 qualifies, 1953 fails. D22 takes the
    # highest qualifying step; the dip is a warning and is kept in rates.json.
    with tempfile.TemporaryDirectory() as td:
        bad = {"share": 0.9, "errors": 3, "status": "failed"}
        root = tree(td, short_plan(), lambda r: bad if r["rate_ops_s"] in (1250, 1953) else {})
        rates, _, warnings, problems = evaluate([root], one_cell(("etcd", 3)))
        assert not problems, problems
        assert rates["etcd"]["3"]["r_max"] == 1562 and rates["etcd"]["3"]["dips"] == [1250]
        assert len(warnings) == 1 and "1250" in warnings[0], warnings


def case_rates_no_qualifying_step():
    with tempfile.TemporaryDirectory() as td:
        root = tree(td, short_plan(), saturates_at(1000))
        rates, _, _, problems = evaluate([root], one_cell(("etcd", 3)))
        assert rates == {} and len(problems) == 1, (rates, problems)
        assert "etcd n=3" in problems[0] and "no step qualifies" in problems[0], problems


def case_rates_never_saturated():
    # The top step qualified: r_max is only a lower bound -> refused, with
    # the command for an extension ladder (the next 4 steps of 1000 x 1.25).
    with tempfile.TemporaryDirectory() as td:
        root = tree(td, short_plan(), lambda r: {})
        rates, _, _, problems = evaluate([root], one_cell(("etcd", 3)))
        assert rates == {} and len(problems) == 1, problems
        assert "never saturated" in problems[0] and "lower bound" in problems[0], problems
        assert "--only etcd:3 --ladder etcd=2441,3052,3815,4768" in problems[0], problems


def case_rates_step_above_missing():
    # The step above r_max never ran: saturation is not shown -> refused.
    with tempfile.TemporaryDirectory() as td:
        root = tree(td, short_plan(), lambda r: None if r["rate_ops_s"] == 1562
                    else saturates_at(1953)(r))
        rates, _, _, problems = evaluate([root], one_cell(("etcd", 3)))
        assert rates == {} and len(problems) == 1, problems
        assert "1562" in problems[0] and "no run" in problems[0], problems


def case_rates_missing_pair():
    # The matrix needs paxos n=3 too; the tree has only etcd n=3.
    with tempfile.TemporaryDirectory() as td:
        root = tree(td, short_plan(), saturates_at(1953))
        rates, _, _, problems = evaluate([root], one_cell(("etcd", 3), ("paxos", 3)))
        assert list(rates) == ["etcd"] and len(problems) == 1, (rates, problems)
        assert "paxos n=3" in problems[0] and "no step-test ladder" in problems[0], problems


def case_rates_environment():
    with tempfile.TemporaryDirectory() as td:
        root = tree(td, short_plan(), saturates_at(1953), env="compose")
        _, _, _, problems = evaluate([root], one_cell(("etcd", 3)))
        assert any("environment=compose" in p for p in problems), problems
        rates, _, _, problems = evaluate([root], one_cell(("etcd", 3)), "compose")
        assert not problems and rates["etcd"]["3"]["r_max"] == 1562, problems


def case_rates_two_trees():
    # A ladder that never saturated, extended by a second plan in its own
    # --out: the builder reads both trees as one ladder.
    with tempfile.TemporaryDirectory() as td:
        first = tree(td, short_plan(), lambda r: {}, name="pass1")
        ext = short_plan(starts={"etcd": 2441}, steps=2)        # 2441, 3051
        second = tree(td, ext, saturates_at(3051), name="pass2")
        rates, _, _, problems = evaluate([first, second], one_cell(("etcd", 3)))
        assert not problems, problems
        assert (rates["etcd"]["3"]["r_max"], rates["etcd"]["3"]["next_rate"]) == (2441, 3051)


def case_rates_not_a_step_tree():
    # A tree whose plan has no STEP rows (e.g. the canary's) is refused, and
    # so is a run_id with two run dirs (the archive root passed by mistake).
    with tempfile.TemporaryDirectory() as td:
        root = tree(td, short_plan(), saturates_at(1953))
        plan = root / "plan.tsv"
        plan.write_text(plan.read_text().replace("\tSTEP\t", "\tE1\t"))
        _, _, _, problems = evaluate([root], one_cell(("etcd", 3)))
        assert any("no STEP rows" in p for p in problems), problems
    with tempfile.TemporaryDirectory() as td:
        root = tree(td, short_plan(), saturates_at(1953))
        src = root / "etcd" / "baseline" / "size3" / "etcd-n3-step-r1000"
        dup = root / "etcd" / "baseline" / "size3" / "copy" / "etcd-n3-step-r1000"
        dup.mkdir(parents=True)
        for f in src.iterdir():
            (dup / f.name).write_bytes(f.read_bytes())
        _, _, _, problems = evaluate([root], one_cell(("etcd", 3)))
        assert any("2 run dirs" in p for p in problems), problems
    with tempfile.TemporaryDirectory() as td:   # a corrupt manifest is a problem, not a crash
        root = tree(td, short_plan(), saturates_at(1953))
        (root / "etcd" / "baseline" / "size3" / "etcd-n3-step-r1953" / "manifest.json") \
            .write_text("{broken")
        _, _, _, problems = evaluate([root], one_cell(("etcd", 3)))
        assert any("unreadable manifest" in p for p in problems), problems


def case_rates_cli_round_trip():
    # Every pair of the committed matrix -> rates.json -> gen_plan.py takes
    # it and writes the full campaign plan.
    matrix_file = REPO / "campaign" / "matrix.yaml"
    pairs = matrix_pairs(gen_plan.load_matrix(matrix_file))
    limit = {"etcd": 3815, "paxos": 1907, "epaxos": 2384, "tendermint": 477}
    rows = build_plan(pairs, DEFAULT_START, 1.25, 8, "compose", warmup=2, measure=4)
    with tempfile.TemporaryDirectory() as td, quiet():
        root = tree(td, rows, lambda r: saturates_at(limit[r["system"]])(r) | (
            {"p99_us": 1_500_000} if r["system"] == "tendermint" else {}))
        out, plan = Path(td) / "rates.json", Path(td) / "plan.tsv"
        assert main(["rates", str(root), "--out", str(out)]) == 0
        rates = json.loads(out.read_text())
        assert sorted((s, int(n)) for s in rates for n in rates[s]) == sorted(pairs), rates
        assert rates["tendermint"]["4"]["r_max"] == 381, rates["tendermint"]
        assert rates["tendermint"]["4"]["window"] == math.ceil(2 * 381 * 1.5)   # 1143
        assert gen_plan.main(["--matrix", str(matrix_file), "--rates", str(out), "--seed", "7",
                              "--out", str(plan)]) == 0
        assert len(plan.read_text().splitlines()) == 1 + 279
        #    A refusal writes nothing and exits 2.
        out.unlink()
        assert main(["rates", str(root), "--out", str(out), "--environment", "compose"]) == 2
        assert not out.exists()


def case_pilot_baselines():
    # PLAN 5.5 step 5 with the two-plan launch: the E1 ladders' tree alone
    # -> `rates --matrix campaign/pilot-baselines.yaml` -> gen_plan.py writes
    # the baseline plan. The campaign matrix asks for the E3 pairs too, so
    # the same tree is refused under it, naming exactly those pairs.
    baselines = REPO / "campaign" / "pilot-baselines.yaml"
    e1 = [("etcd", 3), ("paxos", 3), ("epaxos", 3), ("tendermint", 4)]
    assert matrix_pairs(gen_plan.load_matrix(baselines)) == e1
    rows = build_plan(e1, DEFAULT_START, 1.25, 4, "compose", warmup=2, measure=4)
    with tempfile.TemporaryDirectory() as td, quiet():
        root = tree(td, rows, lambda r: {} if r["position"] < 4 else
                    dict(share=0.8, errors=40, status="failed"))   # r_max = step 3
        out, plan = Path(td) / "rates-e1.json", Path(td) / "pilot-baselines.tsv"
        assert main(["rates", str(root), "--matrix", str(baselines), "--out", str(out)]) == 0
        rates = json.loads(out.read_text())
        _, _, _, problems = evaluate([root], gen_plan.load_matrix(REPO / "campaign" / "matrix.yaml"))
        assert sorted(p.split(":")[0] for p in problems) == \
            ["etcd n=5", "etcd n=7", "tendermint n=7"], problems
        assert gen_plan.main(["--matrix", str(baselines), "--rates", str(out), "--seed", "11",
                              "--out", str(plan)]) == 0
        back = list(csv.DictReader(plan.open(), delimiter="\t"))
    r_max = {(s, int(n)): rates[s][n]["r_max"] for s in rates for n in rates[s]}
    assert r_max == {("etcd", 3): 1562, ("paxos", 3): 781, ("epaxos", 3): 781,
                     ("tendermint", 4): 156}, r_max
    steady = [b for b in back if b["scenario"] == "baseline"]
    # 2 runs per system at 75 % of its r_max, one per block, the D22 shape.
    assert sorted((b["system"], b["block"]) for b in steady) == sorted(
        (s, blk) for s, _ in e1 for blk in ("1", "2")), steady
    for b in steady:
        rate = round(0.75 * r_max[(b["system"], int(b["size"]))])
        assert (b["exp"], b["rate_pct"], int(b["rate_ops_s"]), b["warmup"], int(b["duration"])) \
            == ("E1", "75", rate, "60", 60 + max(120, math.ceil(15000 / rate))), b
    # N1: one Paxos leader_kill at E5's shape (12.5 % by D62, node 1 at 120 s of 240 s).
    kill = [b for b in back if b["scenario"] == "leader_kill"]
    assert [(b["exp"], b["system"], b["rate_pct"], b["fault_at"], b["duration"], b["target"])
            for b in kill] == [("E5", "paxos", "12.5", "120", "240", "1")], kill
    assert {b["seed"] for b in back} == {"11"} and len(back) == 9


def case_canary():
    # PLAN 5.3, before any r_max exists: campaign/canary.yaml + the fixed
    # stand-in campaign/canary-rates.json -> gen_plan.py, unchanged -> one
    # baseline per system and one leader_kill per system with a leader, in
    # the campaign's shapes, below every ladder's first step.
    matrix, rates = REPO / "campaign" / "canary.yaml", REPO / "campaign" / "canary-rates.json"
    with tempfile.TemporaryDirectory() as td, quiet():
        plan = Path(td) / "canary.tsv"
        assert gen_plan.main(["--matrix", str(matrix), "--rates", str(rates), "--seed", "3",
                              "--out", str(plan)]) == 0
        back = list(csv.DictReader(plan.open(), delimiter="\t"))
    stand_in = json.loads(rates.read_text())
    got = sorted((b["system"], int(b["size"]), b["scenario"], int(b["rate_ops_s"]), int(b["window"]),
                  b["warmup"], b["duration"], b["fault_at"], b["target"]) for b in back)
    assert got == [("epaxos", 3, "baseline", 225, 720, "60", "180", "-", "-"),
                   ("etcd", 3, "baseline", 225, 1200, "60", "180", "-", "-"),
                   ("etcd", 3, "leader_kill", 150, 900, "60", "240", "120", "leader"),
                   ("paxos", 3, "baseline", 225, 1200, "60", "180", "-", "-"),
                   ("paxos", 3, "leader_kill", 150, 900, "60", "240", "120", "1"),
                   ("tendermint", 4, "baseline", 75, 1000, "60", "260", "-", "-"),
                   ("tendermint", 4, "leader_kill", 50, 300, "60", "240", "120", "1")], got
    assert {(b["exp"], b["block"], b["seed"]) for b in back} == {("CANARY", "1", "3")}
    for b in back:   # a stand-in, never a measured r_max; below the step test's start
        assert int(b["rate_ops_s"]) < DEFAULT_START[b["system"]], b
        assert int(b["rate_ops_s"]) == round(int(b["rate_pct"]) / 100 *
                                             stand_in[b["system"]][b["size"]]["r_max"]), b


def case_readout():
    # PLAN 5.5 step 5: the baselines' values for the PROVISIONAL gates, the
    # worst per system next to the threshold in force, and N1 for a kill.
    # PLAN 5.5 step 4: the drift of the median latency across the warmup end
    # (the manifest's edge medians), reported against 0.10, not a gate.
    gates = [{"gate": g, "state": "PASS", "threshold": t} for g, t in (
        ("baseline_error_rate", "non_committed_rate < 0.01 (PROVISIONAL until M6.2)"),
        ("window_headroom", "peak occupancy < 0.95 of the window (PROVISIONAL until M6.2)"),
        ("convergence", "|head-tail|/tail <= 0.2 (PROVISIONAL until M6.2)"))]
    with tempfile.TemporaryDirectory() as td:
        root = Path(td) / "results"
        for rid, head, nc, peak, valid, edges in (
                ("etcd-n3-r75-b1", 100, 0.0, 50, True, (1000, 1050)),
                ("etcd-n3-r75-b2", 90, 0.004, 80, True, (2000, 1500)),
                ("paxos-n3-r75-b1", 100, 0.0, 10, False, (None, 900)),
                ("epaxos-n3-r75-b1", 100, 0.0, 10, True, (900, None))):
            d = root / rid[:4] / rid
            analyse.mk_run(d, system=rid.split("-")[0], tps=[100] * 4 + [head] * 6, warmup=4,
                           validity=None, extra={"window": 100, "non_committed_rate": nc,
                                                 "p50_warmup_last30_us": edges[0],
                                                 "p50_measure_first30_us": edges[1]})
            (d / "metrics").mkdir()
            # Started at FIXTURE_START + 0.123 s, 10 s with 4 s of warmup. As in
            # window_headroom, a pin in the warmup (the sample at 4.0 s) does not
            # count and one first seen after the end (14 s) does.
            start = 1_798_279_200
            (d / "metrics" / "harness_inflight.csv").write_text(
                f"t_unix,t_iso,value\n{start + 4},-,100\n{start + 9},-,{peak - 5}\n{start + 14},-,{peak}\n")
            (d / "validity.json").write_text(json.dumps({"valid": valid, "gates": gates if valid
                                                        else [{"gate": "convergence", "state": "FAIL"}]}))
        d = root / "paxos" / "paxos-n3-lk-r50-b2"
        analyse.mk_run(d, system="paxos", scenario="leader_kill", tps=[100] * 6, warmup=2,
                       validity="valid", extra={"error_rate": 0.62, "pre_mark_non_committed_rate": 0.0,
                                                "fault_injected_at_ms": 4000})
        (d / "outcomes.csv").write_text("t_off,committed,rejected,indeterminate\n"
                                        "3,100,0,0\n4,0,0,300\n5,0,0,300\n")
        lines = readout([root])
        with quiet():
            assert main(["readout", str(root)]) == 0
            assert main(["readout", td + "/none"]) == 2
    text = "\n".join(lines)
    assert "etcd-n3-r75-b2: kept; non_committed_rate 0.004, peak_occupancy 0.8, convergence 0.1," \
           " warmup_latency_drift 0.3333" in text, text   # |1500 - 2000| / 1500, the head
    assert "etcd-n3-r75-b1: kept; non_committed_rate 0.0, peak_occupancy 0.5, convergence 0.0," \
           " warmup_latency_drift 0.0476" in text, text   # |1050 - 1000| / 1050
    assert "paxos-n3-r75-b1: EXCLUDED (status complete, failed gates ['convergence']);" \
           " non_committed_rate 0.0, peak_occupancy 0.1, convergence 0.0, warmup_latency_drift None" \
        in text, text
    assert "epaxos-n3-r75-b1: kept; non_committed_rate 0.0, peak_occupancy 0.1, convergence 0.0," \
           " warmup_latency_drift None" in text, text   # no head median
    assert "etcd n=3 (2 kept runs): worst non_committed_rate 0.004, peak_occupancy 0.8," \
           " convergence 0.1, warmup_latency_drift 0.3333 (> 0.1: lengthen the warmup)" in text, text
    assert "epaxos n=3 (1 kept runs): worst non_committed_rate 0.0, peak_occupancy 0.1," \
           " convergence 0.0, warmup_latency_drift none" in text, text   # said, not left out
    assert "run length (PLAN 5.5 step 4, reported, not a gate): warmup_latency_drift =" \
           " |p50 first 30 s of measurement - p50 last 30 s of warmup| / the former <= 0.1," \
           " else lengthen the warmup" in text, text
    assert "paxos n=3: no kept run" in text, text
    assert "paxos-n3-lk-r50-b2 (N1): kept; error_rate 0.62, pre_mark_non_committed_rate 0.0," \
           " after the mark committed 0, rejected 0, indeterminate 600" in text, text
    assert "convergence: |head-tail|/tail <= 0.2 (PROVISIONAL until M6.2)" in text, text


def ledger(root, *lines):
    """<out>/skipped.tsv as the runner writes it (StepLadder): run_id,
    stopped_after (the two run_ids), reason."""
    (root / "skipped.tsv").write_text("run_id\tstopped_after\treason\n" + "".join(
        f"{rid}\t{after}\tladder stopped: 2 consecutive steps do not qualify under D22\n"
        for rid, after in lines))


def stopped_tree(td, steps=7):
    """A 7-step etcd ladder (1000 ... 3815) the runner stopped after 1953 and
    2441 failed: 3052 and 3815 never ran. Returns (root, skipped run_ids)."""
    rows = short_plan(steps=steps)
    root = tree(td, rows, lambda r: None if r["rate_ops_s"] > 2441 else saturates_at(1953)(r))
    return root, [r["run_id"] for r in rows if r["rate_ops_s"] > 2441]


def problems_of(root):
    rates, _, _, problems = evaluate([root], one_cell(("etcd", 3)))
    assert problems or rates, "a refusal writes nothing"
    return problems


def case_rates_early_stop():
    # The runner stopped etcd after 1953 and 2441 failed; the steps above
    # never ran and are in skipped.tsv. r_max is 1562; the skips are
    # reported as such, and are no "missing step".
    with tempfile.TemporaryDirectory() as td:
        root, skipped = stopped_tree(td)
        assert skipped == ["etcd-n3-step-r3052", "etcd-n3-step-r3815"], skipped
        ledger(root, *[(x, "etcd-n3-step-r1953,etcd-n3-step-r2441") for x in skipped])
        rates, report, warnings, problems = evaluate([root], one_cell(("etcd", 3)))
        assert not problems and not warnings, (problems, warnings)
        assert rates["etcd"]["3"]["r_max"] == 1562, rates
        skip = [line for line in report if " 3052 ops/s" in line or " 3815 ops/s" in line]
        assert len(skip) == 2 and all("skipped by design" in line and "after etcd-n3-step-r1953,"
                                      "etcd-n3-step-r2441" in line for line in skip), report


def case_rates_ledger_must_agree():
    # The ledger is checked against this script's own D22 judgement and
    # against the ladder: the two stopping steps are the two steps directly
    # below the first skipped one, ran here and do not qualify; a skipped
    # step has no run and is a step of the plan; every step above the stop
    # is in the ledger. Else the rules drifted.
    with tempfile.TemporaryDirectory() as td:
        root, _ = stopped_tree(td)
        stop, both = "etcd-n3-step-r1953,etcd-n3-step-r2441", "etcd-n3-step-r3815"
        for after, needle in (
                ("etcd-n3-step-r1562,etcd-n3-step-r1953", "r1562 qualifies"),
                ("etcd-n3-step-r1953", "stopped after 1 steps, not 2"),
                ("etcd-n3-step-r2441,etcd-n3-step-r9999", "not the 2 steps directly below"),
                ("etcd-n3-step-r2441,etcd-n3-step-r2441", "not the 2 steps directly below"),
                ("", "no stopped_after")):
            ledger(root, ("etcd-n3-step-r3052", after), (both, stop))
            assert any(needle in p for p in problems_of(root)), (needle, problems_of(root))
        ledger(root, ("etcd-n3-step-r3052", stop))
        assert any("r3815 is above the stop of etcd n=3 but not in" in p
                   for p in problems_of(root)), problems_of(root)
        ledger(root, ("etcd-n3-step-r2441", "etcd-n3-step-r1562,etcd-n3-step-r1953"))
        assert any("skipped, yet it has a run" in p for p in problems_of(root)), problems_of(root)
        ledger(root, ("paxos-n3-step-r500", stop))
        assert any("not a step of the plan" in p for p in problems_of(root)), problems_of(root)
    with tempfile.TemporaryDirectory() as td:
        # r2441 threw (no run dir): the runner counts it as not qualifying.
        # Reported, not refused: r_max's own checks still hold (1953 ran).
        rows = short_plan(steps=7)
        root = tree(td, rows, lambda r: None if r["rate_ops_s"] >= 2441 else saturates_at(1953)(r))
        ledger(root, ("etcd-n3-step-r3052", "etcd-n3-step-r1953,etcd-n3-step-r2441"),
               ("etcd-n3-step-r3815", "etcd-n3-step-r1953,etcd-n3-step-r2441"))
        rates, _, warnings, problems = evaluate([root], one_cell(("etcd", 3)))
        assert not problems and rates["etcd"]["3"]["r_max"] == 1562, (problems, rates)
        assert any("r2441, which has no run" in w for w in warnings), warnings


def case_shared_qualification():
    # The SAME cases as the runner's StepLadderTest (Java): one rule decides
    # where a ladder stops and what rates.json says.
    cases = REPO / "harness" / "src" / "test" / "resources" / "step-qualification"
    rows = list(csv.DictReader((cases / "cases.tsv").open(), delimiter="\t"))
    assert len(rows) > 10, rows
    wrong = []
    for c in rows:
        d = cases / c["case"]
        v = judge(d, json.loads((d / "manifest.json").read_text()))
        # reason: what the verdict says, so a case cannot fail for another one
        if v["ok"] != (c["qualifies"] == "yes") or not v["ok"] and c["reason"] not in ", ".join(v["why"]):
            wrong.append(f"{c['case']}: expected {c['qualifies']} ({c['why']}; {c['reason']}), got {v['why']}")
    assert not wrong, wrong


RATES_CASES = [case_shared_qualification, case_rates_early_stop, case_rates_ledger_must_agree,
               case_rates_window_uses_the_largest_qualifying_p99, case_rates_hints_rebuild_the_ladder,
               case_rates_hints_keep_the_original_rungs,
               case_pilot_baselines, case_readout, case_canary,
               case_rates_basic, case_rates_names_a_ladder_that_the_loadgen_stopped, case_rates_errors_and_unsent, case_rates_95_boundary,
               case_rates_the_lag_the_gate_rejects, case_rates_refuses_a_tree_without_due_committed,
               case_rates_failed_run, case_rates_dip, case_rates_no_qualifying_step,
               case_rates_never_saturated, case_rates_step_above_missing,
               case_rates_missing_pair, case_rates_environment, case_rates_two_trees,
               case_rates_not_a_step_tree, case_rates_cli_round_trip]


def selftest():
    cases = PLAN_CASES + RATES_CASES
    failed = []
    for case in cases:
        try:
            case()
        except Exception as e:   # report every case, not only the first failure
            failed.append(f"{case.__name__}: {type(e).__name__}: {e}")
    for f in failed:
        print("FAIL", f, file=sys.stderr)
    if failed:
        print(f"selftest FAILED: {len(failed)} of {len(cases)} cases", file=sys.stderr)
        return 1
    print(f"selftest OK: {len(cases)} cases")
    return 0


def quiet():
    """Swallow a CLI call's own output inside a case."""
    stack = contextlib.ExitStack()
    stack.enter_context(contextlib.redirect_stdout(io.StringIO()))
    stack.enter_context(contextlib.redirect_stderr(io.StringIO()))
    return stack


def refused(fn, needle):
    try:
        fn()
    except Refused as e:
        assert needle in str(e), (needle, str(e))
        return
    raise AssertionError(f"expected a refusal containing {needle!r}")


if __name__ == "__main__":
    sys.exit(main())
