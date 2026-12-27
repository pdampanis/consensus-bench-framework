#!/usr/bin/env python3
"""capture.py — timestamped pictures of the live AWS benchmark deployment.

Usage: capture.py <stage> <start UTC> <end UTC|now>      e.g. capture.py canary 2026-12-26T01:06Z now
       capture.py --selftest

Writes ~/thesis-archives/evidence/live/<stage>/<UTC stamp>/: CloudWatch graphs, the live Grafana
dashboards, one table of the servers, index.csv and SHA256SUMS. The pictures only illustrate; no number
of the thesis comes from them.

Read-only: AWS describe/get calls only; one SSH tunnel to the obs server (never to a node or the loadgen);
the local proxy in front of Grafana passes GET and the data query only. For the figures the proxy shows each
private address as the server's name, leaves out the help-text panels, draws the panels taller so that the
legends fit, and closes the side menu. It changes no value and nothing on the server.
Grafana's program files are kept in ~/.cache/capture-grafana, so only the first run downloads them: the
download shows in the obs server's network lines.

Exit 0: every picture is there and has data. 1: a named picture is missing, empty or without data.
~/thesis-archives/evidence/live/instance-map.json holds instance ids and private addresses: keep it local.
"""
from __future__ import annotations

import base64
import csv
import hashlib
import html
import http.client
import http.server
import json
import os
import re
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
DASHBOARDS = REPO / "observability/grafana/provisioning/dashboards"
OUT = Path.home() / "thesis-archives/evidence/live"
MAP = OUT / "instance-map.json"
CACHE = Path.home() / ".cache/capture-grafana"      # Grafana's program files, keyed by its version
REGION = "eu-north-1"
# The first good deployment. Servers launched before it are failed attempts with the same names.
FLOOR = datetime(2026, 12, 26, 0, 57, tzinfo=timezone.utc)
RESERVED_PORTS = {3000, 3900, 9090, 9900}

# file, metric, statistic, period s, y axis, title. Basic monitoring: one point per 5 minutes
# (status checks: one per minute). A 5 minutes that is not finished has only some of its samples, so a sum
# would look like a drop: the graphs stop before it.
GRAPHS = [
    ("cpu", "CPUUtilization", "Average", 300, "percent", "CPU utilisation, 5-min average"),
    ("network_in", "NetworkIn", "Sum", 300, "bytes per 5 min", "Network in, bytes per 5 min"),
    ("network_out", "NetworkOut", "Sum", 300, "bytes per 5 min", "Network out, bytes per 5 min"),
    ("disk_write_instance_store", "DiskWriteBytes", "Sum", 300, "bytes per 5 min",
     "Instance store writes, bytes per 5 min"),
    ("disk_write_ebs", "EBSWriteBytes", "Sum", 300, "bytes per 5 min", "EBS volume writes, bytes per 5 min"),
    ("status_check_failed", "StatusCheckFailed", "Maximum", 60, "1 = a check failed", "Status check failed, per minute"),
]
COLOURS = ["#1f77b4", "#ff7f0e", "#2ca02c", "#d62728", "#9467bd", "#8c564b", "#e377c2", "#7f7f7f", "#bcbd22",
           "#17becf"]
# dashboard uid -> the Prometheus expression that says "this dashboard has something to show in the window".
# Paxi has no metrics of its own: a Paxos or EPaxos run is "the harness measures and no other system is up".
PAXI = ('up{job="harness"} == 1 unless on() '
        '(max_over_time(up{job=~"etcd|cometbft|kafka-jmx|zookeeper"}[30s]) == 1)')
PRESENT = {"cb-campaign": 'up{job="node"} == 1', "node-overview": 'up{job="node"} == 1',
           "cb-etcd": 'up{job="etcd"} == 1', "cb-cometbft": 'up{job="cometbft"} == 1',
           "cb-kafka": 'up{job="kafka-jmx"} == 1', "cb-paxi-hs": PAXI}


class Problem(Exception):
    pass


def utc(text: str) -> datetime:
    t = datetime.fromisoformat(text)
    return t.astimezone(timezone.utc) if t.tzinfo else t.replace(tzinfo=timezone.utc)


def iso(t: datetime) -> str:
    return t.strftime("%Y-%m-%dT%H:%M:%SZ")


def human(t: datetime) -> str:
    return t.strftime("%Y-%m-%d %H:%M:%S")


def span(start: datetime, end: datetime) -> str:
    """The window for a title; the date of the end only when it differs."""
    last = "%H:%M" if start.date() == end.date() else "%Y-%m-%d %H:%M"
    return f"{start:%Y-%m-%d %H:%M} to {end.strftime(last)} UTC"


def aws(*args: str):
    r = subprocess.run(["aws", *args, "--region", REGION, "--output", "json"], capture_output=True, text=True,
                       timeout=60, env=os.environ | {"AWS_PROFILE": "thesis", "AWS_PAGER": ""})
    if r.returncode:
        raise Problem(f"aws {args[0]} {args[1]}: {r.stderr.strip()[-300:]}")
    return json.loads(r.stdout)


# ---- servers ----------------------------------------------------------------------------------------------

def read_servers(now: datetime) -> dict[str, dict]:
    """Instance id -> facts, merged into the saved map, so a deleted server keeps its name."""
    known = json.loads(MAP.read_text()) if MAP.exists() else {}
    answer = aws("ec2", "describe-instances", "--filters", "Name=tag:campaign,Values=thesis")
    listed = {i["InstanceId"]: i for r in answer["Reservations"] for i in r["Instances"]
              if utc(i["LaunchTime"]) >= FLOOR}
    types = sorted({i["InstanceType"] for i in listed.values()})
    store = {}
    if types:
        answer = aws("ec2", "describe-instance-types", "--instance-types", *types)
        store = {t["InstanceType"]: t["InstanceStorageSupported"] for t in answer["InstanceTypes"]}
    for key, i in listed.items():
        old = known.get(key, {})
        known[key] = {"name": next(t["Value"] for t in i["Tags"] if t["Key"] == "Name"), "type": i["InstanceType"],
                      "zone": i["Placement"]["AvailabilityZone"], "state": i["State"]["Name"],
                      "launch": i["LaunchTime"],
                      "vcpus": i["CpuOptions"]["CoreCount"] * i["CpuOptions"]["ThreadsPerCore"],
                      "private_ip": i.get("PrivateIpAddress") or old.get("private_ip"),
                      "instance_store": store[i["InstanceType"]], "read_at": iso(now)}
    for key in known.keys() - listed.keys():
        known[key]["listed"] = False
    MAP.parent.mkdir(parents=True, exist_ok=True)
    part = MAP.with_suffix(".tmp")
    part.touch(mode=0o600)
    part.write_text(json.dumps(known, indent=1))
    part.replace(MAP)
    return known


# ---- CloudWatch -------------------------------------------------------------------------------------------

def last_full(end: datetime, now: datetime) -> datetime:
    """The end of a 5-minute graph: before the first 5 minutes that may still get samples (2 min delay)."""
    unfinished = datetime.fromtimestamp((now.timestamp() - 120) // 300 * 300, timezone.utc)
    return min(end, unfinished - timedelta(seconds=1))


def datapoints(servers, graphs, start: datetime, end: datetime) -> dict[tuple[str, str], list[float]]:
    """(metric, instance id) -> the values CloudWatch has in the window."""
    pairs, queries = [], []
    for _, metric, stat, period, _, _ in graphs:
        for key in servers:
            queries.append({"Id": f"q{len(pairs)}", "MetricStat": {"Stat": stat, "Period": period, "Metric": {
                "Namespace": "AWS/EC2", "MetricName": metric,
                "Dimensions": [{"Name": "InstanceId", "Value": key}]}}})
            pairs.append((metric, key))
    values: dict[tuple[str, str], list[float]] = {p: [] for p in pairs}
    for first in range(0, len(queries), 500):
        answer = aws("cloudwatch", "get-metric-data", "--metric-data-queries", json.dumps(queries[first:first + 500]),
                     "--start-time", iso(start), "--end-time", iso(end))
        for result in answer["MetricDataResults"]:
            values[pairs[int(result["Id"][1:])]] += result["Values"]
    return values


def cloudwatch(servers, order, start, end, now, stage, out, problems) -> list[list[str]]:
    cut = last_full(end, now)
    values = {(g[1], k): [] for g in GRAPHS for k in servers}
    values |= datapoints(servers, [g for g in GRAPHS if g[3] == 60], start, end)
    if cut > start:
        values |= datapoints(servers, [g for g in GRAPHS if g[3] == 300], start, cut)
    # A server that is gone and has no point at all in the window was not alive in it.
    alive = [k for k in order if (servers[k]["state"] == "running" and servers[k].get("listed", True))
             or any(values[m, k] for _, m, *_ in GRAPHS)]
    if not alive:
        problems.append("cloudwatch: no server of the deployment was alive in the window")
        return []
    rows = []

    def one(graph):
        file, metric, stat, period, axis, title = graph
        wanted = [k for k in alive if metric != "DiskWriteBytes" or servers[k]["instance_store"]]
        empty = [servers[k]["name"] for k in wanted if not values[metric, k]]
        if len(empty) == len(wanted):
            problems.append(f"{file}.png: no CloudWatch datapoint in the window (not written)")
            return
        if empty:
            problems.append(f"{file}.png: no datapoint for {', '.join(empty)} (their lines are missing)")
        if metric == "StatusCheckFailed" and not any(v for k in wanted for v in values[metric, k]):
            title += f": 0 at every point, all {len(wanted) - len(empty)} lines overlap"
        axis_y = {"min": 0, "label": axis, "showUnits": False}
        axis_y |= {"StatusCheckFailed": {"max": 1}, "CPUUtilization": {"max": 100}}.get(metric, {})
        if period == 300:
            left_out = "; the unfinished 5 min is left out" if cut < end else ""
            title += f" (a point marks the start of its 5 min{left_out})"
        widget = {
            "width": 1400, "height": 700, "start": iso(start), "end": iso(cut if period == 300 else end),
            "timezone": "+0000",
            "view": "timeSeries", "stacked": False, "period": period, "legend": {"position": "right"},
            "title": f"{title}. {stage}, {span(start, end)}",
            "yAxis": {"left": axis_y},
            "metrics": [["AWS/EC2", metric, "InstanceId", k,
                         {"label": servers[k]["name"], "stat": stat,
                          "color": COLOURS[order.index(k) % len(COLOURS)]}] for k in wanted],
        }
        png = base64.b64decode(aws("cloudwatch", "get-metric-widget-image", "--metric-widget",
                                   json.dumps(widget))["MetricWidgetImage"])
        (out / f"{file}.png").write_bytes(png)
        shown = json.dumps(widget, separators=(",", ":"))
        for k in wanted:
            shown = shown.replace(k, f"<id of {servers[k]['name']}>")
        rows.append([f"{file}.png", "AWS CloudWatch get-metric-widget-image", shown])

    with ThreadPoolExecutor(6) as pool:
        list(pool.map(one, GRAPHS))
    return rows


# ---- pictures with Chrome ---------------------------------------------------------------------------------

def chrome(url: str, png: Path, width: int, height: int, tmp: str) -> None:
    profile = tempfile.mkdtemp(dir=tmp)
    env = {k: v for k, v in os.environ.items() if k not in ("DISPLAY", "WAYLAND_DISPLAY")} | {"TZ": "UTC"}
    proc = subprocess.Popen(
        ["google-chrome", "--headless=new", f"--user-data-dir={profile}", "--no-first-run", "--password-store=basic",
         "--disable-extensions", "--disable-background-networking", "--disable-breakpad", "--hide-scrollbars",
         f"--window-size={width},{height}", "--force-device-scale-factor=1.5", "--virtual-time-budget=15000",
         f"--screenshot={png}", url],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, env=env, start_new_session=True)
    try:
        proc.wait(90)
    except subprocess.TimeoutExpired:
        pass
    finally:
        try:
            os.killpg(proc.pid, signal.SIGKILL)     # our own process group only
        except ProcessLookupError:
            pass
        proc.wait()


def deployment(servers, order, now, out, tmp) -> list[str]:
    heads = ["name", "type", "zone", "state", "launch time (UTC)", "vCPUs"]
    lines = []
    for k in order:
        s = servers[k]
        state = s["state"] if s.get("listed", True) else f"no longer listed (was {s['state']} at {s['read_at']})"
        lines.append("<tr>" + "".join(f"<td>{html.escape(str(x))}</td>" for x in
                                      [s["name"], s["type"], s["zone"], state, human(utc(s["launch"])), s["vcpus"]])
                     + "</tr>")
    page = Path(tmp) / "deployment.html"
    page.write_text(
        "<!doctype html><meta charset=utf-8><style>body{margin:0;padding:24px;width:952px;background:#fff;"
        "font:16px sans-serif}h1{font-size:21px;margin:0 0 14px}table{border-collapse:collapse;width:100%}"
        "th,td{border:1px solid #bbb;padding:0 10px;height:34px;text-align:left;white-space:nowrap}th{background:#eee}"
        "p{color:#333;margin:12px 0 0;font-size:14px}</style>"
        f"<h1>Benchmark deployment: {len(order)} servers, AWS region {REGION}</h1>"
        f"<table><tr>{''.join(f'<th>{h}</th>' for h in heads)}</tr>{''.join(lines)}</table>"
        f"<p>Rendered from the AWS API (describe-instances), read {human(now)} UTC.</p>\n")
    chrome(page.as_uri(), out / "deployment.png", 1000, 140 + 35 * (len(order) + 1), tmp)
    return ["deployment.png", "Rendered from the AWS API (describe-instances)",
            "aws ec2 describe-instances --filters Name=tag:campaign,Values=thesis (launched after "
            f"{iso(FLOOR)})"]


# ---- Grafana ----------------------------------------------------------------------------------------------

def rename(text: str, names: dict[str, str]) -> str:
    """Each private address as the server's name (10.0.0.1 must not match inside 10.0.0.11)."""
    if not names:
        return text
    pattern = r"(?<![\d.])(" + "|".join(map(re.escape, names)) + r")(?!\.?\d)"
    return re.sub(pattern, lambda m: names[m[1]], text)


def figure_layout(panels: list[dict]) -> list[dict]:
    """For a figure: no help-text panels, and panels 1.6 times taller so that every legend entry shows."""
    texts = [p["gridPos"] for p in panels if p["type"] == "text"]
    kept = []
    for p in panels:
        if p["type"] != "text":
            at = p["gridPos"]
            above = sum(t["h"] for t in texts if t["y"] < at["y"])
            kept.append(p | {"gridPos": at | {"y": round((at["y"] - above) * 1.6), "h": round(at["h"] * 1.6)}})
    return kept


class Proxy(http.server.ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, grafana_port: int, password: str, names: dict[str, str]):
        super().__init__(("127.0.0.1", 0), Handler)
        self.grafana_port, self.names = grafana_port, names
        with urllib.request.urlopen(f"http://127.0.0.1:{grafana_port}/api/health", timeout=10) as r:
            self.version = json.load(r)["version"]
        self.auth = "Basic " + base64.b64encode(f"admin:{password}".encode()).decode()
        self.seen: dict[str, dict] = {}
        self.lock = threading.Lock()


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        if self.path.startswith("/api/live"):
            return self.send_error(404)
        self.forward(None)

    def do_POST(self):
        if not self.path.startswith("/api/ds/query"):
            return self.send_error(403)             # nothing that could change Grafana
        self.forward(self.rfile.read(int(self.headers.get("Content-Length", 0))))

    def forward(self, body):
        data_query = body is not None
        dashboard = self.path.startswith("/api/dashboards/uid/")
        page = self.path.startswith("/d/")
        headers = {k: v for k, v in self.headers.items()
                   if k.lower() not in ("connection", "authorization", "content-length", "if-none-match")
                   and not ((data_query or dashboard or page) and k.lower() == "accept-encoding")}
        headers["Authorization"] = self.server.auth
        stored = None
        if self.path.startswith("/public/"):
            key = f"{self.server.version} {self.path} {headers.get('Accept-Encoding')}"
            stored = CACHE / hashlib.sha256(key.encode()).hexdigest()
        if stored and stored.exists():
            head, data = stored.read_bytes().split(b"\n", 1)
            status, out_headers = 200, json.loads(head)
        else:
            conn = http.client.HTTPConnection("127.0.0.1", self.server.grafana_port, timeout=40)
            try:
                conn.request(self.command, self.path, body, headers)
                answer = conn.getresponse()
                status, data = answer.status, answer.read()
                out_headers = [(k, v) for k, v in answer.getheaders()
                               if k.lower() not in ("connection", "content-length", "transfer-encoding")]
            except OSError:
                return self.send_error(502)
            finally:
                conn.close()
            if stored and status == 200:
                part = stored.with_suffix(f".{threading.get_ident()}")
                part.write_bytes(json.dumps(out_headers).encode() + b"\n" + data)
                part.replace(stored)
        if data_query:
            data = rename(data.decode(), self.server.names).encode()
            self.count(status, data)
        elif dashboard and status == 200:
            answer = json.loads(data)
            answer["dashboard"]["panels"] = figure_layout(answer["dashboard"]["panels"])
            answer["dashboard"]["timezone"] = "utc"
            data = json.dumps(answer).encode()
        elif page and status == 200:            # a browser preference: the side menu stays closed
            data = data.replace(b"<head>", b"<head><script nonce=''>localStorage.setItem("
                                           b"'grafana.navigation.docked','false')</script>", 1)
        try:
            self.send_response(status)
            for k, v in out_headers:
                self.send_header(k, v)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def count(self, status, data):
        """What each dashboard really got: panels that asked, series with points, errors."""
        uid = self.headers.get("X-Dashboard-Uid", "?")
        try:
            results = json.loads(data).get("results", {})
        except ValueError:
            results = {}
        with self.server.lock:
            seen = self.server.seen.setdefault(uid, {"panels": set(), "series": 0, "errors": []})
            seen["panels"].add(self.headers.get("X-Panel-Id"))
            if status != 200:
                seen["errors"].append(f"HTTP {status}")
            for result in results.values():
                if result.get("error"):
                    seen["errors"].append(result["error"][:100])
                seen["series"] += sum(1 for f in result.get("frames", [])
                                      if f.get("data", {}).get("values") and f["data"]["values"][0])


def free_port() -> int:
    while True:
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            port = s.getsockname()[1]
        if port not in RESERVED_PORTS:
            return port


def open_tunnel(tmp: str):
    """Two tries: a connection to the obs server was once still not there after 30 s."""
    try:
        return try_tunnel(tmp)
    except Problem:
        return try_tunnel(tmp)


def try_tunnel(tmp: str):
    env = (REPO / "deploy/inventory.env").read_text()
    ip = re.search(r"^PUBLIC_OBS=(\S+)$", env, re.M)[1]
    grafana, prometheus = free_port(), free_port()
    errors = open(Path(tmp) / "ssh.err", "w+")
    proc = subprocess.Popen(
        ["ssh", "-F", "/dev/null", "-o", "IdentitiesOnly=yes", "-o", "IdentityAgent=none",
         "-o", f"UserKnownHostsFile={REPO}/deploy/inventory.known_hosts", "-i", str(Path.home() / ".ssh/aws_thesis"),
         "-N", "-L", f"127.0.0.1:{grafana}:localhost:3000", "-L", f"127.0.0.1:{prometheus}:localhost:9090",
         f"root@{ip}"],
        stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=errors, start_new_session=True)
    last = "no answer in 30 s"
    for _ in range(60):
        if proc.poll() is not None:
            break
        try:
            urllib.request.urlopen(f"http://127.0.0.1:{grafana}/api/health", timeout=3).close()
            urllib.request.urlopen(f"http://127.0.0.1:{prometheus}/-/ready", timeout=3).close()
            return proc, grafana, prometheus
        except OSError as e:
            last = str(e)
            time.sleep(0.5)
    stop(proc)
    errors.seek(0)
    reason = re.sub(r"(\d{1,3}\.){3}\d{1,3}", "<ip>", errors.read().strip()[-200:])
    raise Problem(f"tunnel to the obs server: {reason or last}")


def stop(proc) -> None:
    proc.terminate()
    try:
        proc.wait(10)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait()


def has_data(port: int, expr: str, start: datetime, end: datetime) -> bool:
    query = urllib.parse.urlencode({"query": f"count(count_over_time(({expr})[{int((end - start).total_seconds())}s:5s]))",
                                    "time": end.timestamp()})
    with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/v1/query?{query}", timeout=30) as r:
        return bool(json.load(r)["data"]["result"])


def grafana(servers, order, start, end, out, tmp, problems) -> list[list[str]]:
    password = re.search(r"GF_SECURITY_ADMIN_PASSWORD:\s*(\S+)",
                         (REPO / "observability/docker-compose.yml").read_text())[1]
    names = {servers[k]["private_ip"]: servers[k]["name"] for k in order if servers[k]["private_ip"]}
    layout = {d["uid"]: d for d in (json.loads(p.read_text()) for p in DASHBOARDS.glob("*.json"))}
    proc, grafana_port, prometheus_port = open_tunnel(tmp)
    proxy, rows = None, []
    try:
        wanted = [uid for uid, expr in PRESENT.items() if has_data(prometheus_port, expr, start, end)]
        for uid in ("cb-campaign", "node-overview"):
            if uid not in wanted:
                problems.append(f"grafana_{uid}.png: Prometheus has no data in the window (not written)")
        CACHE.mkdir(parents=True, exist_ok=True)
        proxy = Proxy(grafana_port, password, names)
        threading.Thread(target=proxy.serve_forever, daemon=True).start()
        # no kiosk mode: the top bar shows the dashboard's name and the time window
        query = (f"from={int(start.timestamp() * 1000)}&to={int(end.timestamp() * 1000)}"
                 "&timezone=utc&theme=light&refresh=")

        def one(uid):
            panels = figure_layout(layout[uid]["panels"])
            height = max(p["gridPos"]["y"] + p["gridPos"]["h"] for p in panels) * 38 + 140
            data_panels = sum(1 for p in panels if p.get("targets"))
            png = out / f"grafana_{uid}.png"
            for attempt in (1, 2):
                proxy.seen.pop(uid, None)
                png.unlink(missing_ok=True)
                chrome(f"http://127.0.0.1:{proxy.server_port}/d/{uid}/x?{query}", png, 1600, height, tmp)
                seen = proxy.seen.get(uid, {"panels": set(), "series": 0, "errors": []})
                if png.exists() and len(seen["panels"]) == data_panels and seen["series"] and not seen["errors"]:
                    break
            if not png.exists():
                problems.append(f"{png.name}: Chrome wrote no picture")
                return
            if len(seen["panels"]) != data_panels:
                problems.append(f"{png.name}: only {len(seen['panels'])} of {data_panels} panels asked for data")
            if not seen["series"]:
                problems.append(f"{png.name}: no series with data")
            if seen["errors"]:
                problems.append(f"{png.name}: query error: {seen['errors'][0]}")
            rows.append([png.name, "Grafana on the obs server (server names for private addresses, no help-text "
                                   "panels, taller panels)",
                         f"/d/{uid}?{query} ; shown because: {PRESENT[uid]}"])

        if wanted:
            one(wanted[0])                  # fills the cache of program files before the others ask for them
        with ThreadPoolExecutor(3) as pool:
            list(pool.map(one, wanted[1:]))
    finally:
        if proxy:
            proxy.shutdown()
            proxy.server_close()
        stop(proc)
    return rows


# ---- main -------------------------------------------------------------------------------------------------

def main(stage: str, start_text: str, end_text: str) -> int:
    now = datetime.now(timezone.utc).replace(microsecond=0)
    if not re.fullmatch(r"[A-Za-z0-9_-]+", stage):
        sys.exit("stage: letters, digits, - and _ only")
    start, end = utc(start_text), now if end_text == "now" else utc(end_text)
    if not start < end <= now:
        sys.exit("the window must start before it ends, and end not after now")
    out = OUT / stage / now.strftime("%Y%m%dT%H%M%SZ")
    out.mkdir(parents=True)
    problems: list[str] = []
    rows: list[list[str]] = []

    def part(label, work):
        try:
            work()
        except (Problem, OSError, subprocess.SubprocessError, ValueError, KeyError, TypeError) as e:
            problems.append(f"{label}: {e}")

    with tempfile.TemporaryDirectory(prefix="capture-", ignore_cleanup_errors=True) as tmp:
        servers: dict[str, dict] = {}
        part("servers", lambda: servers.update(read_servers(now)))
        # launched before the window ended; names that repeat (a second deployment) get the launch time
        order = sorted((k for k, s in servers.items() if utc(s["launch"]) <= end),
                       key=lambda k: (servers[k]["name"], servers[k]["launch"]))
        all_names = [servers[k]["name"] for k in order]
        for k in order:
            if all_names.count(servers[k]["name"]) > 1:
                servers[k]["name"] += f" ({utc(servers[k]['launch']):%d %b %H:%M})"
        if order:
            part("cloudwatch", lambda: rows.extend(cloudwatch(servers, order, start, end, now, stage, out, problems)))
            part("deployment.png", lambda: rows.append(deployment(servers, order, now, out, tmp)))
            part("grafana", lambda: rows.extend(grafana(servers, order, start, end, out, tmp, problems)))
        else:
            problems.append(f"servers: none launched between {iso(FLOOR)} and the end of the window")

    kept = []
    for row in sorted(rows):
        png = out / row[0]
        if png.exists() and png.read_bytes()[:8] == b"\x89PNG\r\n\x1a\n" and png.stat().st_size > 5000:
            kept.append([*row, iso(start), iso(end), iso(now)])
        else:
            problems.append(f"{row[0]}: missing or empty file")
    with (out / "index.csv").open("w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["file", "source", "query_or_dashboard", "window_start_utc", "window_end_utc", "captured_utc"])
        w.writerows(kept)
    files = ["index.csv", *sorted(p.name for p in out.glob("*.png"))]
    (out / "SHA256SUMS").write_text(
        "".join(f"{hashlib.sha256((out / f).read_bytes()).hexdigest()}  {f}\n" for f in files))
    print(f"{len(kept)} pictures -> {out}")
    for p in problems:
        print(f"PROBLEM {p}")
    return 1 if problems else 0


def selftest() -> None:
    names = {"10.0.0.1": "thesis-node1", "10.0.0.11": "thesis-node2"}
    assert rename('"10.0.0.11" rx 10.0.0.1 enp 10.0.0.1:9100 110.0.0.1 10.0.0.2', names) == (
        '"thesis-node2" rx thesis-node1 enp thesis-node1:9100 110.0.0.1 10.0.0.2')
    assert utc("2026-12-26T01:06Z") == utc("2026-12-26T01:06") == utc("2026-12-26T03:06+02:00")
    assert span(utc("2026-12-26T00:57Z"), utc("2026-12-26T01:15Z")) == "2026-12-26 00:57 to 01:15 UTC"
    assert span(utc("2026-12-26T23:00Z"), utc("2026-12-27T01:00Z")) == "2026-12-26 23:00 to 2026-12-27 01:00 UTC"
    assert last_full(utc("2026-12-26T01:26Z"), utc("2026-12-26T01:26Z")) == utc("2026-12-26T01:19:59Z")
    assert last_full(utc("2026-12-26T01:28Z"), utc("2026-12-26T01:28Z")) == utc("2026-12-26T01:24:59Z")
    assert last_full(utc("2026-12-26T01:12Z"), utc("2026-12-26T03:00Z")) == utc("2026-12-26T01:12Z")
    assert free_port() not in RESERVED_PORTS
    at = lambda y, h, kind="timeseries": {"type": kind, "gridPos": {"x": 0, "y": y, "w": 24, "h": h}}
    assert [p["gridPos"]["y"] for p in figure_layout([at(0, 7, "text"), at(7, 8), at(15, 8)])] == [0, 13]
    print("selftest OK: names for addresses, UTC times, free port, figure layout")


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))     # so the tunnel and profiles are removed
    if sys.argv[1:] == ["--selftest"]:
        selftest()
    elif len(sys.argv) == 4:
        sys.exit(main(*sys.argv[1:]))
    else:
        sys.exit(__doc__)
