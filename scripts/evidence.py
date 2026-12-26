#!/usr/bin/env python3
"""evidence.py — a readable record of a collected archive, with pictures.

For every run in <archive>/results and <archive>/failed-attempts it writes one
line with the exact times (UTC): start, end of the warm-up, kill, end; whether
the run counts and which checks failed; and where its raw metrics, logs and
Docker events are. For each run it also takes two pictures of the Grafana
dashboards over exactly that time window (20 s before the start to 20 s after
the end).

The pictures come from the Prometheus snapshot in the archive, replayed on the
laptop (observability/offline). No server is touched and no run is disturbed.
They illustrate; every number of the thesis comes from analyse.py.

Writes into <out dir>, never into the archive: pictures/*.png, index.csv,
index.html, SHA256SUMS. Run it again after the next collection with the same
<out dir>: it takes only the missing pictures.

Usage:
  scripts/evidence.py <archive> <out dir>   exit 0: every run has its
                                            pictures; 1: some are missing or
                                            show no data
  scripts/evidence.py --selftest
Needs Docker (compose) and google-chrome. Grafana replay on localhost:3900.
"""
from __future__ import annotations

import csv
import hashlib
import html
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
GRAFANA, PROMETHEUS = 3900, 9900      # not 3000/9090: the tunnel to the live obs uses 3000
MARGIN = timedelta(seconds=20)
DASHBOARD = {"etcd": "cb-etcd", "tendermint": "cb-cometbft", "paxos": "cb-paxi-hs", "epaxos": "cb-paxi-hs"}
OVERVIEW = "cb-campaign"
FIELDS = ["start_utc", "warmup_end_utc", "kill_utc", "end_utc", "run_id", "system", "scenario", "size",
          "rate_ops_s", "conflict", "environment", "status", "counts", "failed_checks", "folder",
          "manifest_sha256", "pictures"]


def when(text: str) -> datetime:
    """An ISO instant with up to nine decimals, as Java writes it."""
    head, _, frac = text.rstrip("Z").partition(".")
    return datetime.fromisoformat(head).replace(tzinfo=timezone.utc, microsecond=int((frac + "000000")[:6]))


def stamp(t: datetime | None) -> str:
    return t.strftime("%Y-%m-%dT%H:%M:%S.") + f"{t.microsecond // 1000:03d}Z" if t else ""


def read_runs(archive: Path) -> list[dict]:
    """One row per run directory, in time order; a run without times comes last."""
    dirs = {m.parent for m in archive.glob("results/**/manifest.json")}
    dirs |= {d for d in archive.glob("failed-attempts/*") if d.is_dir()}
    rows = []
    for d in dirs:
        failed = d.parent.name == "failed-attempts"
        row = dict.fromkeys(FIELDS, "") | {"run_id": d.name, "folder": str(d.relative_to(archive)), "counts": "no"}
        reasons = ["failed attempt, repeated"] if failed else []
        try:
            text = (d / "manifest.json").read_bytes()
            m = json.loads(text)
            start = when(m["started_at"])
            row |= {"start_utc": stamp(start), "end_utc": stamp(when(m["ended_at"])),
                    "warmup_end_utc": stamp(start + timedelta(seconds=m["warmup_secs"])),
                    "system": m["system"], "scenario": m["scenario"], "size": m["cluster_size"],
                    "rate_ops_s": m["rate_ops_s"], "conflict": m["conflict_ratio"], "environment": m["environment"],
                    "status": m["status"], "manifest_sha256": hashlib.sha256(text).hexdigest()}
            if m.get("fault_injected_at_ms") is not None:      # counted from started_at, as in ValidityChecker
                row["kill_utc"] = stamp(start + timedelta(milliseconds=m["fault_injected_at_ms"]))
        except (OSError, ValueError, KeyError) as e:
            row["status"] = "no manifest" if isinstance(e, FileNotFoundError) else f"unreadable manifest: {e}"
        try:
            v = json.loads((d / "validity.json").read_text())
            reasons += [g["gate"] for g in v["gates"] if g["state"] == "FAIL"]
            row["counts"] = "yes" if v["valid"] is True and row["status"] == "complete" and not failed else "no"
        except (OSError, ValueError, KeyError):
            reasons += [] if failed else ["not checked"]
        row["failed_checks"] = ", ".join(reasons)
        rows.append(row)
    return sorted(rows, key=lambda r: (r["start_utc"] == "", r["start_utc"], r["run_id"]))


def window(row: dict) -> tuple[datetime, datetime]:
    return when(row["start_utc"]) - MARGIN, when(row["end_utc"]) + MARGIN


def record(archive: Path, out: Path, camera, jobs: int = 1) -> list[str]:
    """Take the missing pictures and write the index; returns the pictures that are still missing."""
    pictures = out / "pictures"
    pictures.mkdir(parents=True, exist_ok=True)
    rows, wanted, missing = read_runs(archive), [], []
    for row in rows:
        row["pictures"] = []
        for uid in (DASHBOARD.get(row["system"]), OVERVIEW) if row["end_utc"] else ():
            start, end = window(row)
            name = f"{when(row['start_utc']):%Y%m%dT%H%M%SZ}_{row['run_id']}_{uid}.png"
            query = {"from": int(start.timestamp() * 1000), "to": int(end.timestamp() * 1000),
                     "timezone": "utc", "theme": "light"}
            row["pictures"].append(name)
            wanted.append((f"http://localhost:{GRAFANA}/d/{uid}/x?{urllib.parse.urlencode(query)}", pictures / name))
    with ThreadPoolExecutor(jobs) as pool:
        list(pool.map(lambda w: camera(*w), [w for w in wanted if not w[1].exists()]))
    for row in rows:
        missing += [n for n in row["pictures"] if not (pictures / n).exists()]
        row["pictures"] = " ".join(n for n in row["pictures"] if (pictures / n).exists())
    write_index(archive, out, rows)
    return missing


def commits_line(folder: Path, kill: float | None) -> str:
    """The run's committed operations per second (throughput.csv) as a small line; the kill in red."""
    try:
        points = [tuple(map(float, line.split(","))) for line in (folder / "throughput.csv").read_text().split()]
        end, top = max(x for x, _ in points) or 1, max(y for _, y in points) or 1
    except (OSError, ValueError):
        return ""
    line = " ".join(f"{160 * x / end:.1f},{40 - 40 * y / top:.1f}" for x, y in points)
    mark = f'<path d="M{160 * kill / end:.1f} 0V40" stroke="red"/>' if kill is not None else ""
    title = f"0 to {top:g} commits/s, 0 to {end:g} s" + (f", kill at {kill:g} s" if kill is not None else "")
    return (f'<svg width="240" height="60" viewBox="0 -2 160 44"><title>{title}</title>{mark}'
            f'<polyline fill="none" stroke="#06c" points="{line}"/></svg><br>{title}')


def write_index(archive: Path, out: Path, rows: list[dict]) -> None:
    with (out / "index.csv").open("w", newline="") as f:
        w = csv.DictWriter(f, FIELDS)
        w.writeheader()
        w.writerows(rows)
    cell = lambda x: f"<td>{html.escape(str(x))}</td>"
    lines = []
    for r in rows:
        paths = [html.escape(f"pictures/{n}") for n in r["pictures"].split()]
        links = "".join(f'<a href="{p}"><img loading="lazy" src="{p}"></a>' for p in paths)
        kill = (when(r["kill_utc"]) - when(r["start_utc"])).total_seconds() if r["kill_utc"] else None
        lines.append("<tr>" + "".join(cell(r[k]) for k in FIELDS[:-2])
                     + f"<td>{commits_line(archive / r['folder'], kill)}</td><td>{links}</td></tr>")
    head = "".join(f"<th>{html.escape(k)}</th>" for k in [*FIELDS[:-2], "commits per second", "pictures"])
    counted = sum(r["counts"] == "yes" for r in rows)
    (out / "index.html").write_text(
        "<!doctype html><meta charset=utf-8><title>Record of the runs</title><style>"
        "body{font:14px sans-serif;margin:20px}table{border-collapse:collapse}td,th{border:1px solid #ccc;"
        "padding:4px 6px;vertical-align:top;text-align:left}th{position:sticky;top:0;background:#eee}"
        "img{height:130px;margin-right:4px}td:last-child{white-space:nowrap}</style><h1>Record of the runs</h1>"
        f"<p>Archive: <code>{html.escape(str(archive))}</code>. {len(rows)} run folders, {counted} count. "
        "All times are UTC. The pictures are the Grafana dashboards over the time of the run, from the stored "
        "monitoring data. They illustrate; the numbers come from the analysis script.</p>"
        f"<table><tr>{head}</tr>{''.join(lines)}</table>\n")
    files = ["index.csv", "index.html", *(f"pictures/{p.name}" for p in sorted((out / "pictures").glob("*.png")))]
    (out / "SHA256SUMS").write_text(
        "".join(f"{hashlib.sha256((out / f).read_bytes()).hexdigest()}  {f}\n" for f in files))


def chrome(url: str, png: Path) -> None:
    """One picture. A failure leaves no file, so the next pass tries again."""
    with tempfile.TemporaryDirectory() as profile:
        part = Path(profile) / "shot.png"
        subprocess.run(["google-chrome", "--headless=new", f"--user-data-dir={profile}", "--no-first-run",
                        "--hide-scrollbars", "--window-size=1400,1300", "--virtual-time-budget=15000",
                        f"--screenshot={part}", url], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=90)
        if part.exists():
            shutil.move(part, png)


def series(row: dict) -> int:
    """How many scrape targets have samples in the run's window (0: the pictures are empty)."""
    start, end = window(row)
    query = urllib.parse.urlencode({"query": f"count(count_over_time(up[{int((end - start).total_seconds())}s]))",
                                    "time": end.timestamp()})
    with urllib.request.urlopen(f"http://localhost:{PROMETHEUS}/api/v1/query?{query}", timeout=30) as r:
        result = json.load(r)["data"]["result"]
    return int(result[0]["value"][1]) if result else 0


def main(archive: Path, out: Path) -> int:
    archive, out = archive.resolve(), out.resolve()
    if not (archive / "results").is_dir() or not (archive / "prometheus-snapshot").is_dir():
        sys.exit(f"{archive} has no results/ and prometheus-snapshot/: give one dated folder of collect.sh")
    if out == archive or archive in out.parents:
        sys.exit("the out dir must not be inside the archive")
    out.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=out, prefix=".replay-") as tmp:    # Prometheus writes beside the blocks
        snapshot = Path(tmp) / "snapshot"
        subprocess.run(["cp", "-r", "--no-preserve=mode", archive / "prometheus-snapshot", snapshot], check=True)
        env = os.environ | {"REPLAY_UID": str(os.getuid()), "SNAPSHOT_DIR": str(snapshot),
                            "GRAFANA_PORT": str(GRAFANA), "PROMETHEUS_PORT": str(PROMETHEUS)}
        compose = ["docker", "compose", "--progress", "quiet", "-p", "evidence", "-f",
                   REPO / "observability/offline/docker-compose.yml"]
        try:
            subprocess.run([*compose, "up", "-d", "--quiet-pull"], env=env, check=True)
            for url in (f"http://localhost:{GRAFANA}/api/health", f"http://localhost:{PROMETHEUS}/-/ready"):
                for _ in range(60):
                    try:
                        urllib.request.urlopen(url, timeout=2).close()
                        break
                    except OSError:
                        time.sleep(1)
                else:
                    sys.exit(f"no answer from {url}")
            empty = [r["run_id"] for r in read_runs(archive) if r["end_utc"] and series(r) == 0]
            missing = record(archive, out, chrome, jobs=3)
        finally:
            subprocess.run([*compose, "down", "-v", "-t", "2"], env=env)
    rows = list(csv.DictReader((out / "index.csv").open()))
    print(f"{len(rows)} run folders, {sum(r['counts'] == 'yes' for r in rows)} count; "
          f"{len(list((out / 'pictures').glob('*.png')))} pictures -> {out / 'index.html'}")
    for run in empty:
        print(f"NO MONITORING DATA in the window of {run}: its pictures are empty")
    for name in missing:
        print(f"MISSING {name}")
    return 1 if empty or missing else 0


def selftest() -> None:
    def run(root: Path, rel: str, validity: dict | None, **m) -> None:
        d = root / rel
        d.mkdir(parents=True)
        base = {"run_id": d.name, "system": "etcd", "scenario": "baseline", "cluster_size": 3, "rate_ops_s": 150,
                "conflict_ratio": 0.0, "environment": "aws", "status": "complete", "warmup_secs": 30,
                "fault_injected_at_ms": None}
        (d / "manifest.json").write_text(json.dumps(base | m))
        if validity is not None:
            (d / "validity.json").write_text(json.dumps(validity))

    with tempfile.TemporaryDirectory() as tmp:
        a, out = Path(tmp) / "archive", Path(tmp) / "out"
        run(a, "results/etcd/leader_kill/size3/k1",
            {"valid": False, "gates": [{"gate": "clock_discipline", "state": "FAIL"}, {"gate": "x", "state": "PASS"}]},
            started_at="2027-01-02T10:00:00.250000001Z", ended_at="2027-01-02T10:05:00Z",
            scenario="leader_kill", fault_injected_at_ms=120500)
        (a / "results/etcd/leader_kill/size3/k1/throughput.csv").write_text("0,0\n1,200\n2,100\n")
        run(a, "results/paxos/baseline/size3/p1", {"valid": True, "gates": []},
            started_at="2027-01-02T09:00:00Z", ended_at="2027-01-02T09:03:00.5Z", system="paxos")
        run(a, "failed-attempts/k1-1", None, started_at="2027-01-02T09:30:00Z", ended_at="2027-01-02T09:31:00Z",
            status="failed")
        (a / "failed-attempts/k2-1/logs").mkdir(parents=True)     # killed before it wrote a manifest

        rows = read_runs(a)
        assert [r["run_id"] for r in rows] == ["p1", "k1-1", "k1", "k2-1"], "in time order, a run without times last"
        p, f, k, dead = rows
        assert (k["start_utc"], k["warmup_end_utc"], k["kill_utc"], k["end_utc"]) == (
            "2027-01-02T10:00:00.250Z", "2027-01-02T10:00:30.250Z", "2027-01-02T10:02:00.750Z",
            "2027-01-02T10:05:00.000Z"), k
        assert p["kill_utc"] == "" and p["counts"] == "yes" and p["failed_checks"] == ""
        assert k["counts"] == "no" and k["failed_checks"] == "clock_discipline"
        assert f["counts"] == "no" and f["failed_checks"] == "failed attempt, repeated"
        assert dead["counts"] == "no" and dead["status"] == "no manifest" and dead["start_utc"] == ""
        assert k["folder"] == "results/etcd/leader_kill/size3/k1"

        shots: list[tuple[str, str]] = []

        def camera(url: str, png: Path) -> None:
            shots.append((url, png.name))
            if "cb-paxi-hs" not in url:            # one dashboard gives no picture
                png.write_bytes(b"png " + url.encode())

        missing = record(a, out, camera)
        assert len(shots) == 6, "two pictures per run that has times"
        url, name = next(s for s in shots if s[1].startswith("20270102T100000Z_k1_cb-etcd"))
        q = urllib.parse.parse_qs(urllib.parse.urlparse(url).query)
        assert int(q["from"][0]) == int(when("2027-01-02T09:59:40.25Z").timestamp() * 1000), q
        assert int(q["to"][0]) == int(when("2027-01-02T10:05:20Z").timestamp() * 1000), q
        assert q["timezone"] == ["utc"]
        assert missing == ["20270102T090000Z_p1_cb-paxi-hs.png"], missing
        index = list(csv.DictReader((out / "index.csv").open()))
        assert [r["run_id"] for r in index] == ["p1", "k1-1", "k1", "k2-1"]
        assert index[0]["pictures"] == "20270102T090000Z_p1_cb-campaign.png", "only pictures that exist"
        page = (out / "index.html").read_text()
        assert page.count("<svg") == 1 and 'points="0.0,40.0 80.0,0.0 160.0,20.0"' in page, "commits per second of k1"
        assert "<title>0 to 200 commits/s, 0 to 2 s, kill at 120.5 s</title>" in page
        assert "clock_discipline" in page and "pictures/20270102T100000Z_k1_cb-etcd.png" in page
        sums = dict(reversed(line.split("  ", 1)) for line in (out / "SHA256SUMS").read_text().splitlines())
        assert set(sums) == {"index.csv", "index.html"} | {f"pictures/{x.name}" for x in (out / "pictures").iterdir()}

        shots.clear()
        record(a, out, camera)
        assert [n for _, n in shots] == ["20270102T090000Z_p1_cb-paxi-hs.png"], "a second pass takes only what is missing"
        assert not [x for x in a.rglob("*") if x.suffix in (".png", ".html")], "the archive is never written"
    print("selftest OK: times, kill, checks, failed attempts, pictures, second pass, checksums")


if __name__ == "__main__":
    if sys.argv[1:] == ["--selftest"]:
        selftest()
    elif len(sys.argv) == 3:
        sys.exit(main(Path(sys.argv[1]), Path(sys.argv[2])))
    else:
        sys.exit(__doc__)
