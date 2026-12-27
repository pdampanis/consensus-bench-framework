#!/usr/bin/env python3
"""g3.py — the G3 read-out (PLAN 5.4): the harness against the native tools.

scripts/g3.sh runs, per system (etcd n=3, Paxos n=3), the harness
(remote-run, open loop) and the native tool of the oracles image (oracle-run)
at one rate, then calls `g3.py report <g3 dir>`. This file reads both, prints
harness/native per metric and writes <g3 dir>/g3.tsv.

What is compared, honestly:
- Throughput: the harness's mean committed ops/s over [warmup, duration)
  (throughput.csv) against the tool's own figure for its measured pass
  (etcd benchmark: "Requests/sec"; Paxi: "Throughput =").
- Median latency: latency.csv p50 (committed operations, after the warmup)
  against the tool's median (etcd: "50% in X secs"; Paxi: "median = X", ms).
- The native tools are NOT open loop. etcd's `benchmark put --rate` and
  Paxi's client (`Throttle`) pace their sends with a rate limiter, but each
  of their clients waits for its reply before it sends again, and they time
  a request from its actual send. The harness is open loop and charges
  latency from the intended send time. The two medians are comparable only
  while both sides keep up with the rate: when either achieved less than
  95 % of the offered rate (the D22 qualify threshold), the median row says
  NOT COMPARABLE, never a ratio verdict.
- The band, confirmed by the author on 22 Dec 2026: within 15 %
  (0.85–1.15x; IMPLEMENTATION_PLAN M6.1), the
  higher authority; the 0.8–1.25x band of PLAN 5.4 and PROJECT_STATE 4.2 is
  printed beside it.

Usage:
  scripts/g3.py report <g3 dir>      exit 0: all within 15 %; 1: a value
                                     outside it or not comparable; 2: an
                                     input is missing or unreadable, or a
                                     harness run is not complete or not
                                     valid (its validity.json)
  scripts/g3.py --selftest
"""
from __future__ import annotations

import contextlib
import csv
import io
import json
import re
import shutil
import sys
import tempfile
from pathlib import Path

SYSTEMS = ("etcd", "paxos")
KEPT_UP = 0.95                  # D22: a step qualifies at >= 95 % of offered
BAND = (0.85, 1.15)             # +-15 %: IMPLEMENTATION_PLAN M6.1 (higher authority)
PLAN_BAND = (0.8, 1.25)         # PLAN 5.4, PROJECT_STATE 4.2
MARK = "== measure"             # g3.sh: the native tool's measured pass follows


NUM = r"[0-9]+(?:\.[0-9]*)?(?:[eE][-+]?[0-9]+)?"   # %4.4f, or %g with --precise


class Missing(Exception):
    pass


def harness(run_dir: Path) -> dict:
    """The harness run's rate, achieved ops/s over [warmup, duration) and p50 (ms)."""
    try:
        m = json.loads((run_dir / "manifest.json").read_text())
        per_sec = {}
        for row in csv.reader((run_dir / "throughput.csv").open()):
            if row and row[0].strip().isdigit():
                per_sec[int(row[0])] = float(row[1])
        lat = {r["metric"]: float(r["value_us"]) for r in
               csv.DictReader((run_dir / "latency.csv").open())}
    except (OSError, ValueError, KeyError) as e:
        raise Missing(f"harness run {run_dir}: {e}")
    if m.get("status") != "complete":
        raise Missing(f"harness run {run_dir}: status {m.get('status')}, not complete")
    try:
        v = json.loads((run_dir / "validity.json").read_text())
    except (OSError, ValueError) as e:
        raise Missing(f"harness run {run_dir}: no readable validity.json ({e})")
    if v.get("valid") is not True:
        failed = [g.get("gate") for g in v.get("gates", []) if g.get("state") == "FAIL"]
        raise Missing(f"harness run {run_dir}: validity.json says not valid (FAIL: "
                      f"{', '.join(map(str, failed)) or 'none named'})")
    w, d = int(m["warmup_secs"]), int(m["duration_secs"])
    secs = [per_sec.get(t, 0.0) for t in range(w, d)]   # a missing second is a stall: 0
    if not secs or "p50" not in lat:
        raise Missing(f"harness run {run_dir}: no measured seconds or no p50")
    return {"rate": float(m["rate_ops_s"]), "status": m.get("status"),
            "errors": m.get("errors"), "tput": sum(secs) / len(secs), "p50_ms": lat["p50"] / 1000,
            # None in a run made before the record (26 Dec 2026).
            "send_delay_us": m.get("send_delay_p50_us"), "from_send_us": m.get("p50_from_send_us")}


def measured_pass(text: str, path: Path) -> str:
    if MARK not in text:
        raise Missing(f"{path}: no '{MARK}' line (the native tool's measured pass)")
    return text.split(MARK, 1)[1]


def native_etcd(path: Path) -> dict:
    """etcd benchmark put (v3.4.30 pkg/report): Requests/sec and the 50 % line."""
    text = measured_pass(path.read_text(errors="replace"), path)
    rps = re.search(rf"Requests/sec:\s*({NUM})", text)
    p50 = re.search(rf"\b50% in ({NUM}) secs", text)
    if not (rps and p50):
        raise Missing(f"{path}: no 'Requests/sec' or '50% in' line in the measured pass")
    errors = "Error distribution" in text
    return {"tput": float(rps[1]), "p50_ms": float(p50[1]) * 1000, "errors": errors}


def native_paxi(path: Path) -> dict:
    """Paxi's client benchmark (6823d0b benchmark.go, stat.go): Throughput and median (ms)."""
    text = measured_pass(path.read_text(errors="replace"), path)
    tput = re.search(r"Throughput = ([0-9.]+)", text)
    p50 = re.search(r"\bmedian = ([0-9.]+)", text)
    if not (tput and p50):
        raise Missing(f"{path}: no 'Throughput =' or 'median =' line in the measured pass")
    return {"tput": float(tput[1]), "p50_ms": float(p50[1]), "errors": "[ERROR]" in text}


def within(r, band) -> str:
    return "yes" if band[0] <= r <= band[1] else "NO"


def compare(system: str, h: dict, n: dict) -> list[dict]:
    rate = h["rate"]
    rows, kept_up = [], h["tput"] >= KEPT_UP * rate and n["tput"] >= KEPT_UP * rate
    for metric, hv, nv in (("throughput_ops_s", h["tput"], n["tput"]),
                           ("median_ms", h["p50_ms"], n["p50_ms"])):
        r = hv / nv if nv > 0 else float("inf")
        note, b15, b8 = "", within(r, BAND), within(r, PLAN_BAND)
        if metric == "median_ms" and not kept_up:
            note = (f"NOT COMPARABLE: a side achieved < {KEPT_UP:.0%} of {rate:g} ops/s, so the"
                    " closed-loop tool's median is not the open-loop median")
            b15 = b8 = "n/a"
        if n["errors"]:
            note = (note + "; " if note else "") + "the native tool reported errors"
        if h["errors"]:
            note = (note + "; " if note else "") + f"the harness run had {h['errors']} errors"
        rows.append({"system": system, "metric": metric, "rate_ops_s": f"{rate:g}",
                     "harness": f"{hv:.3f}", "native": f"{nv:.3f}", "ratio": f"{r:.3f}",
                     "within_15pct": b15, "within_0.8_1.25": b8, "note": note,
                     "send_delay_ms": "", "harness_from_send": "", "ratio_from_send": ""})
        # Beside the median, for the explanation only: no limit reads these.
        if metric == "median_ms" and None not in (h["send_delay_us"], h["from_send_us"]):
            sent = h["from_send_us"] / 1000
            rows[-1].update(send_delay_ms=f"{h['send_delay_us'] / 1000:.3f}",
                            harness_from_send=f"{sent:.3f}",
                            ratio_from_send=f"{sent / nv if nv > 0 else float('inf'):.3f}")
    return rows


def report(g3: Path) -> int:
    rows = []
    params = g3 / "g3-params.txt"
    named = re.search(r"systems=(\S+)", params.read_text()) if params.exists() else None
    try:
        for s in named[1].split(",") if named else SYSTEMS:
            h = harness(g3 / "harness" / s / "baseline" / "size3" / f"g3-{s}")
            n = (native_etcd if s == "etcd" else native_paxi)(g3 / f"native-{s}.txt")
            rows += compare(s, h, n)
    except Missing as e:
        print(f"g3: {e}", file=sys.stderr)
        return 2
    cols = list(rows[0])
    with (g3 / "g3.tsv").open("w", newline="") as f:
        w = csv.DictWriter(f, cols, delimiter="\t")
        w.writeheader()
        w.writerows(rows)
    print("G3 band: within 15 % (0.85-1.15x, IMPLEMENTATION_PLAN M6.1), confirmed by"
          " the author on 22 Dec 2026; the 0.8-1.25x band of PLAN 5.4 is shown beside it")
    print("The native tools are rate-limited CLOSED loops; the harness is open loop.")
    print("Limits: below capacity the throughput ratio is ~1 by construction (it shows only"
          " that both sides kept up), so the verdict rests on the medians; one run per side,"
          " harness first, each on a fresh formation; the harness median includes its own wake"
          " lag (the park overshoot, measured 18 Dec: p50 ~80 us, a few % above 240 us), charged"
          " from the intended time.")
    for r in rows:
        print(f"{r['system']:6} {r['metric']:17} harness {r['harness']:>10}  native"
              f" {r['native']:>10}  ratio {r['ratio']:>7}  15%: {r['within_15pct']:4}"
              f" 0.8-1.25: {r['within_0.8_1.25']:4} {r['note']}")
        if r["metric"] == "median_ms":
            print(f"{'':6} for the explanation, not judged: "
                  + (f"send delay {r['send_delay_ms']} ms (median, planned moment to real send);"
                     f" harness median from the real send {r['harness_from_send']} ms,"
                     f" ratio {r['ratio_from_send']}" if r["send_delay_ms"]
                     else "send delay not recorded by this run"))
    print(f"-> {g3 / 'g3.tsv'}")
    return 0 if all(r["within_15pct"] == "yes" for r in rows) else 1


# --------------------------------------------------------------------------- selftest
ETCD_OUT = """== warmup
Summary:
  Requests/sec:\t180.0000
  50% in 0.0900 secs.
== measure
Summary:
  Total:\t120.0040 secs.
  Requests/sec:\t224.9000

Latency distribution:
  10% in 0.0010 secs.
  50% in 0.0020 secs.
  99% in 0.0090 secs.
"""
PAXI_OUT = """== warmup
[INFO] Throughput = 100.000000
median = 9.000000
== measure
[INFO] 2026/12/18 benchmark.go:180: Throughput = 224.500000
[INFO] 2026/12/18 benchmark.go:181: size = 26940
mean = 2.100000
median = 1.800000
"""


def fixture(root: Path, system: str, tput: list[float], p50_us: int, rate=225, warmup=2,
            errors=0, **manifest):
    d = root / "harness" / system / "baseline" / "size3" / f"g3-{system}"
    d.mkdir(parents=True)
    (d / "manifest.json").write_text(json.dumps({"rate_ops_s": rate, "warmup_secs": warmup,
                                                 "duration_secs": len(tput), "status": "complete",
                                                 "errors": errors, **manifest}))
    (d / "validity.json").write_text(json.dumps({"valid": True, "gates": []}))
    (d / "throughput.csv").write_text("".join(f"{t},{v:g}\n" for t, v in enumerate(tput)))
    (d / "latency.csv").write_text(f"metric,value_us\navg,{p50_us}\np50,{p50_us}\n")


def selftest() -> None:
    quiet = io.StringIO()
    with tempfile.TemporaryDirectory() as td, contextlib.redirect_stdout(quiet), \
            contextlib.redirect_stderr(quiet):
        g = Path(td)
        fixture(g, "etcd", [0, 0, 225, 225, 225, 225], 2100)   # warmup seconds excluded
        fixture(g, "paxos", [225, 225, 225, 220], 1700)        # [2, 4): 222.5 >= 95 %
        (g / "native-etcd.txt").write_text(ETCD_OUT)
        (g / "native-paxos.txt").write_text(PAXI_OUT)
        assert report(g) == 0, "all within 15 %"
        rows = list(csv.DictReader((g / "g3.tsv").open(), delimiter="\t"))
        e = {r["metric"]: r for r in rows if r["system"] == "etcd"}
        assert e["throughput_ops_s"]["harness"] == "225.000", e   # not the warmup zeros
        assert e["throughput_ops_s"]["native"] == "224.900", "the measured pass, not the warmup"
        assert e["median_ms"]["native"] == "2.000" and e["median_ms"]["ratio"] == "1.050", e
        p = {r["metric"]: r for r in rows if r["system"] == "paxos"}
        assert p["median_ms"]["native"] == "1.800" and p["throughput_ops_s"]["native"] == "224.500"

        # Outside 15 % but inside 0.8-1.25: exit 1, and both columns say so.
        (g / "native-etcd.txt").write_text(ETCD_OUT.replace("50% in 0.0020", "50% in 0.0025"))
        assert report(g) == 1
        e = {r["metric"]: r for r in csv.DictReader((g / "g3.tsv").open(), delimiter="\t")
             if r["system"] == "etcd"}
        assert (e["median_ms"]["within_15pct"], e["median_ms"]["within_0.8_1.25"]) == ("NO", "yes")

        # A side that fell behind its rate: the median is NOT COMPARABLE, never a verdict.
        (g / "native-etcd.txt").write_text(ETCD_OUT.replace("224.9000", "150.0000"))
        assert report(g) == 1
        e = {r["metric"]: r for r in csv.DictReader((g / "g3.tsv").open(), delimiter="\t")
             if r["system"] == "etcd"}
        assert e["median_ms"]["within_15pct"] == "n/a" and "NOT COMPARABLE" in e["median_ms"]["note"]
        assert e["throughput_ops_s"]["within_15pct"] == "NO"

        # A round for one system names it in g3-params.txt: the other is not missing.
        with tempfile.TemporaryDirectory() as td1:
            one = Path(td1)
            fixture(one, "etcd", [0, 0, 225, 225, 225, 225], 2100)
            (one / "native-etcd.txt").write_text(ETCD_OUT)
            assert report(one) == 2, "without g3-params.txt both systems are needed"
            (one / "g3-params.txt").write_text("g3 x rate=225 warmup=2 measure=4 window=9 systems=etcd\n")
            assert report(one) == 0, "a round for etcd only"
            (one / "g3-params.txt").write_text("g3 x rate=225 warmup=2 measure=4 window=9 systems=etcd,paxos\n")
            assert report(one) == 2, "a named system that is missing"

        # A native output without its measured pass, or a missing run: exit 2.
        (g / "native-etcd.txt").write_text(ETCD_OUT.split(MARK)[0])
        assert report(g) == 2
        (g / "native-etcd.txt").write_text(ETCD_OUT)
        (g / "harness" / "paxos" / "baseline" / "size3" / "g3-paxos" / "latency.csv").unlink()
        assert report(g) == 2

        # A harness run that is not complete is no comparison: exit 2.
        shutil.rmtree(g / "harness" / "paxos")
        fixture(g, "paxos", [225, 225, 225, 220], 1700)
        assert report(g) == 0
        m = g / "harness" / "etcd" / "baseline" / "size3" / "g3-etcd" / "manifest.json"
        m.write_text(m.read_text().replace('"complete"', '"failed"'))
        assert report(g) == 2

        # Review B-R8 M2: a harness run that is not valid, or has no
        # validity.json, is no comparison: exit 2.
        m.write_text(m.read_text().replace('"failed"', '"complete"'))
        assert report(g) == 0
        v = m.parent / "validity.json"
        v.write_text(json.dumps({"valid": False,
                                 "gates": [{"gate": "clock_discipline", "state": "FAIL"}]}))
        assert report(g) == 2, "a harness run that is not valid"
        v.unlink()
        assert report(g) == 2, "a harness run without validity.json"

        # M2: the harness run's own errors are named on its rows.
        shutil.rmtree(g / "harness" / "etcd")
        fixture(g, "etcd", [0, 0, 225, 225, 225, 225], 2100, errors=3)
        assert report(g) == 0
        e = {r["metric"]: r for r in csv.DictReader((g / "g3.tsv").open(), delimiter="\t")
             if r["system"] == "etcd"}
        assert "the harness run had 3 errors" in e["median_ms"]["note"], e

        # L2: etcd's --precise output prints %g, the exponent form included.
        (g / "native-etcd.txt").write_text(ETCD_OUT.replace("224.9000", "224.97512")
                                           .replace("50% in 0.0020", "50% in 2.1e-03"))
        assert report(g) == 0
        e = {r["metric"]: r for r in csv.DictReader((g / "g3.tsv").open(), delimiter="\t")
             if r["system"] == "etcd"}
        assert (e["median_ms"]["native"], e["throughput_ops_s"]["native"]) == ("2.100", "224.975"), e

        # L3: the read-out says what this comparison cannot show.
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            report(g)
        assert "by construction" in out.getvalue() and "one run per side" in out.getvalue()

        # Plan step 9 (26 Dec): the harness's own send delay is printed beside the
        # median, and changes no limit and no verdict. 2.5 ms against 2.0 ms is
        # outside 15 % although the median from the real send, 2.2 ms, is inside.
        assert e["median_ms"]["send_delay_ms"] == "", "a run made before the record has none"
        assert "not recorded" in out.getvalue()
        shutil.rmtree(g / "harness" / "etcd")
        fixture(g, "etcd", [0, 0, 225, 225, 225, 225], 2500, send_delay_p50_us=300,
                send_delay_p99_us=400, p50_from_send_us=2200)
        (g / "native-etcd.txt").write_text(ETCD_OUT)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            assert report(g) == 1, "the send delay excuses nothing"
        e = {r["metric"]: r for r in csv.DictReader((g / "g3.tsv").open(), delimiter="\t")
             if r["system"] == "etcd"}
        m = e["median_ms"]
        assert (m["ratio"], m["within_15pct"]) == ("1.250", "NO"), m
        assert (m["send_delay_ms"], m["harness_from_send"], m["ratio_from_send"]) == (
            "0.300", "2.200", "1.100"), m
        assert e["throughput_ops_s"]["send_delay_ms"] == "", "a delay is no throughput"
        assert "send delay 0.300 ms" in out.getvalue(), out.getvalue()
    print("selftest OK: 11 cases (pass, outside 15 % only, fell behind, no measured pass,"
          " missing run, run not complete, run not valid, harness errors, --precise output,"
          " the stated limits, the send delay beside an unchanged verdict)")


if __name__ == "__main__":
    if sys.argv[1:] == ["--selftest"]:
        selftest()
    elif len(sys.argv) == 3 and sys.argv[1] == "report":
        sys.exit(report(Path(sys.argv[2])))
    else:
        print(__doc__.split("Usage:")[1], file=sys.stderr)
        sys.exit(2)
