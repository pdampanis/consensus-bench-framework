#!/usr/bin/env python3
"""step_test.py - the pilot's step test (PLAN 5.5 steps 1-2, D22).

    scripts/step_test.py plan --out step-plan.tsv [--matrix campaign/matrix.yaml]
        [--only SYSTEM:SIZE ...] [--start SYSTEM=RATE ...] [--factor F]
        [--steps K] [--inventory deploy/inventory.env] [--warmup S] [--measure S]
    scripts/step_test.py --selftest

plan: one ladder of absolute open-loop rates per (system, size) of the
matrix, in matrix order: start, start x F, start x F^2, ... (K steps, whole
ops/s). `campaign-run --plan step-plan.tsv` runs it unchanged.
- Defaults: F = 1.25 (r_max is then at most 20 % below the true limit), K =
  10 (a ladder spans 7.5x), start per system in DEFAULT_START. The starts
  are low guesses, not predictions. Too low costs a short extension ladder
  (`rates` refuses a ladder that never saturated and prints the command);
  too high fails, and retries, every step.
- A ladder is one block, a step is one position, in rising order. exp is
  STEP; rate_pct is 100 (each step is offered as a candidate r_max).
- Run length = the campaign's steady run (D22): warmup 60 s + measure
  max(120 s, 15000/rate), so a step that qualifies held its rate for as long
  as a 100 % cell will. --warmup/--measure override both, for Compose.
- Window = ceil(rate x (bound + 1 s)) (F7): an op that waits longer has
  already timed out, so the window is never what limits the step. CometBFT:
  at most 899 in flight per node (T12).
- No early stop: campaign-run runs every row, and retries a row whose
  manifest is not complete once, at the end of its block. `rates` cuts the
  ladder at the analysis. The plan prints the cloud-time estimate.
Refusals (exit 2, every reason listed): gen_plan.py's row checks (the D22
N floor unless the inventory says compose; T12), a system with no start
rate, F <= 1, K < 2.
"""
import argparse
import contextlib
import csv
import io
import json
import math
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import gen_plan  # noqa: E402  (lane C's generator: row checks, TSV writer, constants)

REPO = HERE.parent
STEP_EXP = "STEP"
DEFAULT_START = {"etcd": 1000, "paxos": 500, "epaxos": 500, "tendermint": 100}
DEFAULT_FACTOR = 1.25
DEFAULT_STEPS = 10
# Cluster start + stop, export wait, logs and validity per run: an estimate
# (the Compose smoke test took about 50 s); the pilot measures it.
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


def build_plan(pairs, starts, factor, steps, environment, warmup=None, measure=None):
    if factor <= 1 or steps < 2:
        raise Refused(f"step plan refused: factor must be > 1 and steps >= 2"
                      f" (got factor {factor}, steps {steps})")
    w = gen_plan.DEFAULT_WARMUP if warmup is None else warmup
    rows, refusals = [], []
    for block, (system, size) in enumerate(pairs, 1):
        if system not in gen_plan.SYSTEMS or system not in starts or starts[system] < 1:
            refusals.append(f"no start rate for {system} (--start {system}=RATE, RATE >= 1)")
            continue
        durability, routing = gen_plan.DEFAULTS[system]
        for position, rate in enumerate(ladder(starts[system], factor, steps), 1):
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


def estimate_hours(rows, overhead=OVERHEAD_S):
    """(hours if every step completes, hours if every step is retried once)."""
    seconds = sum(r["duration"] + overhead for r in rows)
    return seconds / 3600, 2 * seconds / 3600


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


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--selftest", action="store_true")
    sub = p.add_subparsers(dest="cmd")
    pl = sub.add_parser("plan", help="write the step plan (plan.tsv for campaign-run --plan)")
    pl.add_argument("--out", required=True)
    pl.add_argument("--matrix", default=str(REPO / "campaign" / "matrix.yaml"))
    pl.add_argument("--only", action="append", default=[], metavar="SYSTEM:SIZE")
    pl.add_argument("--start", action="append", default=[], metavar="SYSTEM=RATE")
    pl.add_argument("--factor", type=float, default=DEFAULT_FACTOR)
    pl.add_argument("--steps", type=int, default=DEFAULT_STEPS)
    pl.add_argument("--inventory")
    pl.add_argument("--warmup", type=int)
    pl.add_argument("--measure", type=int)
    a = p.parse_args(argv)
    if a.selftest:
        return selftest()
    if a.cmd is None:
        p.error("a command (plan) or --selftest is required")
    try:
        pairs = parse_pairs(a.only) or matrix_pairs(gen_plan.load_matrix(a.matrix))
        rows = build_plan(pairs, parse_starts(a.start), a.factor, a.steps,
                          gen_plan.inventory_environment(a.inventory), a.warmup, a.measure)
    except Refused as e:
        print(e, file=sys.stderr)
        return 2
    Path(a.out).write_text(gen_plan.to_tsv(rows))
    lo, hi = estimate_hours(rows)
    print(f"{len(rows)} runs in {len(pairs)} ladders -> {a.out}\n"
          f"cloud time: ~{lo:.1f} h at ~{OVERHEAD_S} s overhead per run; each step that"
          f" fails is retried once (campaign-run), so up to ~{hi:.1f} h")
    return 0


# ---------------------------------------------------------------- selftest

def plan_rows(**kw):
    """The default plan for the committed matrix, on hetzner."""
    matrix = gen_plan.load_matrix(REPO / "campaign" / "matrix.yaml")
    args = dict(pairs=matrix_pairs(matrix), starts=DEFAULT_START, factor=DEFAULT_FACTOR,
                steps=DEFAULT_STEPS, environment="hetzner")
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
    assert len(rows) == 7 * DEFAULT_STEPS, len(rows)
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
    top = ladder(100, DEFAULT_FACTOR, DEFAULT_STEPS)[-1]     # 745: 4470 in flight
    assert rows[f"tendermint-n4-step-r{top}"] == 899 * 4, rows[f"tendermint-n4-step-r{top}"]
    assert rows[f"tendermint-n7-step-r{top}"] == 4470        # under 899 x 7: not capped


def case_only_and_start():
    rows = build_plan([("etcd", 5)], {"etcd": 800}, 1.25, 3, "hetzner")
    assert [r["run_id"] for r in rows] == ["etcd-n5-step-r800", "etcd-n5-step-r1000",
                                           "etcd-n5-step-r1250"], rows
    assert parse_pairs(["etcd:5", "tendermint:7"]) == [("etcd", 5), ("tendermint", 7)]
    assert parse_starts(["etcd=800"]) == {**DEFAULT_START, "etcd": 800}


def case_refusals():
    short = dict(warmup=10, measure=30)
    refused(lambda: plan_rows(**short), "D22 floor")                  # 100 x 30 < 15000
    refused(lambda: plan_rows(environment=None, **short), "D22 floor")
    assert plan_rows(environment="compose", **short)                   # dress rehearsal
    refused(lambda: build_plan([("kraft", 3)], DEFAULT_START, 1.25, 3, "hetzner"),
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
                     "--warmup", "10", "--measure", "20"]) == 2       # no inventory: hetzner rules


def case_estimate():
    rows = [{"duration": 180}, {"duration": 180}]
    assert estimate_hours(rows, overhead=60) == (480 / 3600, 960 / 3600)


PLAN_CASES = [case_ladder, case_default_plan, case_d22_run_length, case_window,
              case_only_and_start, case_refusals, case_tsv_and_cli, case_estimate]


def selftest():
    cases = PLAN_CASES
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
