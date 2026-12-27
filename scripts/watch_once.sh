#!/usr/bin/env bash
# watch_once.sh — one light look at a running plan: ONE login on the loadgen,
# because it has one core and every login takes time from a measurement.
# campaign_watchdog.sh calls it on every 4th poll; a person can, at any time.
# heartbeat.json counts only runs that THREW as failed. This reads the journal
# and the validity.json files, so it also sees runs that end and do not count.
# Prints one STATUS line, then one line "ALARM <key>: <text>" per problem.
# Usage: scripts/watch_once.sh <inventory.env> [results folder on the loadgen]
# Exit: 0 no alarm, 1 alarms, 2 the loadgen did not answer.
set -euo pipefail
. "$(dirname "$0")/inv.sh" "$1"
rc=0
on "$PUBLIC_LOADGEN" "python3 - '${2:-results}'" <<'PY' || rc=$?
import collections, csv, glob, json, os, re, shutil, subprocess, sys, time

R, now, alarms = sys.argv[1], time.time(), []
def alarm(key, text): alarms.append(f"ALARM {key}: {text}")
def lines(path): return open(path, errors="replace").read().splitlines() if os.path.exists(path) else []

plan = list(csv.DictReader(lines(f"{R}/plan.tsv"), delimiter="\t"))
by_design = {l.split("\t")[0] for l in lines(f"{R}/skipped.tsv")[1:]}
last, tries, secs = {}, collections.Counter(), []
for l in lines(f"{R}/journal.jsonl"):
    try: e = json.loads(l)
    except ValueError: continue                       # a line cut by a kill; the runner judges it
    r, o = e.get("run_id"), e.get("outcome")
    if o == "skipped" and r not in by_design: o = "ran" if "complete" in e.get("detail", "") else "spent"
    last[r] = o
    tries[r] += o == "started"
    if o != "started" and e.get("duration_s"): secs.append(e["duration_s"])
log = "\n".join(lines(f"{R}.log")).rsplit("== launch ", 1)[-1]     # the newest launch only
ended = "plan done" in log
status = {}
for p in plan:
    r = p["run_id"]; o = last.get(r)
    status[r] = ("design" if r in by_design else "complete" if o == "ran" else "left" if o in (None, "started")
                 else "failed" if o == "spent" or tries[r] > 1 or ended or p["exp"] == "STEP" else "left")
n = collections.Counter(status.values())
for r, s in status.items():                            # one key each: the watchdog announces a key once
    if s == "failed": alarm(f"failed-{r}", "no attempt left")

bad, group = set(), collections.defaultdict(lambda: [0, collections.Counter()])
info = {p["run_id"]: p for p in plan}
verdicts = [f for f in glob.glob(f"{R}/**/validity.json", recursive=True) if os.path.basename(os.path.dirname(f)) in info]
for f in verdicts:
    r = os.path.basename(os.path.dirname(f)); p = info[r]
    try: v = json.load(open(f))
    except ValueError: continue                       # being written
    if v["valid"] is not True: bad.add(r)
    if p["exp"] != "STEP":                            # a step above saturation fails by design
        g = group[p["system"], p["scenario"]]; g[0] += 1
        g[1].update(x["gate"] for x in v["gates"] if x["state"] == "FAIL")
for (system, scenario), (runs, gates) in sorted(group.items()):
    for g, k in gates.items():
        if k >= 3 and 2 * k >= runs: alarm(f"gate-{g}-{system}-{scenario}", f"{g} fails in {k} of {runs} {system} {scenario} runs: a common cause, they do not count")
cells = collections.defaultdict(list)
for p in plan:
    if p["exp"] in ("E1", "E2", "E3", "E4", "E5"):
        cells["-".join(p.get(c) or "" for c in ("exp", "system", "size", "rate_pct", "conflict", "durability", "routing"))].append(p["run_id"])
for cell, ids in cells.items():
    lost = [r for r in ids if r in bad or status[r] == "failed"]
    need = 6 if info[ids[0]]["exp"] != "E5" else 3 if info[ids[0]]["system"] == "paxos" else 20      # PREDICTIONS.md 1.1
    if len(ids) >= need > len(ids) - len(lost): alarm(f"cell-{cell}", f"cell {cell} can keep only {len(ids) - len(lost)} valid runs of the {need} it needs: {' '.join(lost)}")

if "ABORTED" in log: alarm("aborted", "the plan stopped and the servers still cost money")
quiet = now - os.path.getmtime(f"{R}.log") if log else 0
alive = subprocess.run(["pgrep", "-f", "^java -jar consensus-bench.jar"], stdout=subprocess.DEVNULL).returncode == 0
if log and not ended:
    if quiet > 1800: alarm("silent", f"the log is silent for {quiet / 60:.0f} min")
    if not alive: alarm("dead", "the runner is gone and the plan is not done; the same launch resumes it")
free = shutil.disk_usage(os.path.abspath(R) if os.path.isdir(R) else ".").free / 2**30
need = n["left"] * (sum(secs) / len(secs) + 30) / 3600 if secs else 0
d = subprocess.run("thesis-deadman --dry-run", shell=True, capture_output=True, text=True).stdout
m = re.search(r"ends itself in (-?\d+) s", d)
nodes = int(m[1]) / 3600 - 24 if m else None           # the loadgen lives 24 h longer than the nodes
if nodes is None: alarm("deadline", "the deadline cannot be read (thesis-deadman --dry-run)")
elif n["left"] and nodes < 1.2 * need + 1: alarm("deadline", f"the nodes end in {nodes:.1f} h, the runs left need about {need:.1f} h")
lost = len(re.findall("could not collect logs of", log))
print(f"STATUS {time.strftime('%d %b %H:%M', time.gmtime(now))} UTC: plan {len(plan)} = {n['complete']} complete + {n['failed']} failed + {n['design']} skipped by design + {n['left']} left;"
      f" {len(verdicts)} judged, {len(bad)} not valid; {sum(k > 1 for k in tries.values())} retried; {'plan done' if ended else 'running' if alive else 'not running'};"
      f" needs {need:.1f} h, nodes end in {'?' if nodes is None else f'{nodes:.1f}'} h; {free:.0f} GiB free; log {quiet:.0f} s old; {lost} container logs lost")
print("\n".join(alarms), end="\n" if alarms else "")
sys.exit(1 if alarms else 0)
PY
[ "$rc" -le 1 ] || { echo "the loadgen did not answer (exit $rc)" >&2; exit 2; }
exit "$rc"
