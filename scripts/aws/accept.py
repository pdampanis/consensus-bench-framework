#!/usr/bin/env python3
"""Is the load generator, not the system, the limit? Judges finished runs.
Runs ON the loadgen (reads the run folders and Prometheus on 10.0.0.21).
Usage: accept.py <results dir> [run_id ...]
Limits, fixed on 26 Dec 2026 before the first run on the 8-vCPU machine:
 A mean CPU of all cores: peak < 70 % in the measured window (the harness's own limit)
 B busiest single core: < 90 % (20 s rate, 30 s mean) in the measured window: a mean hides one full thread
 C no climb: mean CPU of the last 30 s <= 1.25 x that of the first 30 s of the measured window
 D send delay p99 < 1 ms (missing = fail)
Also printed, without a limit: open connections and writes in flight (first/last/peak). A client that
collects connections can slow the writes while its CPU stays under 70 % (laptop test, 26 Dec 2026).
A run whose manifest is missing fails. The system may saturate; then the nodes' CPU is printed."""
import calendar, glob, json, os, sys, time, urllib.parse, urllib.request
def q(e, a, b):
    u = f"http://10.0.0.21:9090/api/v1/query_range?query={urllib.parse.quote(e)}&start={a}&end={b}&step=5"
    return json.load(urllib.request.urlopen(u, timeout=20))["data"]["result"]
def ts(s): return calendar.timegm(time.strptime(s[:19], "%Y-%m-%dT%H:%M:%S"))
def vals(r): return [float(v) * 100 for _, v in r["values"]]
bad = 0
root, want = sys.argv[1], set(sys.argv[2:])
runs = sorted(glob.glob(root + "/**/manifest.json", recursive=True), key=os.path.getmtime)
seen = set()
for m in runs:
    j = json.load(open(m)); rid = j["run_id"]
    if want and rid not in want: continue
    seen.add(rid)
    e = ts(j["ended_at"]); s = e - j["duration_secs"]; a, b = s + j["warmup_secs"] + 10, e - 3   # the rates look back 20 s
    mean = vals(q('1-avg(rate(node_cpu_seconds_total{mode="idle",instance=~"10.0.0.20.*"}[20s]))', a, b)[0])
    cores = {r["metric"]["cpu"]: vals(r) for r in q('1-rate(node_cpu_seconds_total{mode="idle",instance=~"10.0.0.20.*"}[20s])', a, b)}
    busy = max(max(sum(v[i:i+6]) / len(v[i:i+6]) for i in range(max(1, len(v) - 5))) for v in cores.values())
    first, last = sum(mean[:6]) / 6, sum(mean[-6:]) / 6
    nodes = {r["metric"]["instance"][:9]: round(sum(vals(r)) / len(vals(r))) for r in q('1-avg by(instance)(rate(node_cpu_seconds_total{mode="idle",instance=~"10.0.0.1[1-7].*"}[20s]))', a, b)}
    d99 = j.get("send_delay_p99_us")
    raw = lambda x: ([int(float(v)) for _, v in q(x, a, b)[0]["values"]] if q(x, a, b) else [0])
    sock, fl = raw('node_sockstat_TCP_alloc{instance=~"10.0.0.20.*"}'), raw("bench_inflight_current")
    fails = [n for n, x in (("A mean", max(mean) >= 70), ("B core", busy >= 90), ("C climb", last > 1.25 * first), ("D send delay", d99 is None or d99 >= 1000)) if x]
    bad += bool(fails)
    print(f"{rid}: {'FAIL ' + ', '.join(fails) if fails else 'PASS'} | cores {len(cores)} mean peak {max(mean):.0f} % busiest core {busy:.0f} % | first/last 30 s {first:.0f}/{last:.0f} % | send delay p99 {d99} us | p99 {j.get('p99_all')} us | p50 {j.get('p50_all')} us | open connections {sock[0]}/{sock[-1]}/{max(sock)} | in flight {fl[0]}/{fl[-1]}/{max(fl)} | status {j['status']} | nodes % {[v for v in nodes.values() if v > 1]}")
for r in want - seen: bad += 1; print(f"{r}: FAIL no manifest (the run died or never ran)")
sys.exit(1 if bad else 0)
