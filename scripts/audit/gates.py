"""Three validity checks of every run, computed again from the raw files and compared with
validity.json (docs/DATA_ANALYSIS_METHODOLOGY.md, section 4). Exit code 1 on a difference.

gates.py ARCHIVE
"""
import json
import sys

from common import runs, seconds, table, throughput


def compute(m, folder):
    """{check: (passed, the number that its text in validity.json must hold)}."""
    begin, end, rate = m["warmup_secs"], m["duration_secs"], m["rate_ops_s"]
    start, load_end = seconds(m["started_at"]), float("inf")
    due_end = end
    if m["scenario"] != "baseline":                         # a fault run counts up to the kill only
        end = min(end, m["fault_injected_at_ms"] // 1000, m["fault_at_secs"])
        due_end = end - 5
        load_end = start + m["fault_injected_at_ms"] / 1000

    on_time = sum(int(row["due_committed"]) for row in table(folder + "/outcomes.csv") if begin <= int(row["t_off"]) < due_end)
    share = on_time / (rate * (due_end - begin))
    commits, behind, backlog = throughput(folder), 0, {}
    for t in range(begin - 10, end):
        behind += rate - commits.get(t, 0)
        backlog[t] = behind
    growth = (min(backlog[t] for t in range(end - 10, end)) - min(backlog[t] for t in range(begin - 10, begin))) / (rate * (end - begin))

    in_flight = max(float(row["value"]) for row in table(folder + "/metrics/harness_inflight.csv")
                    if start + begin <= int(row["t_unix"]) <= load_end)
    cpu = max(float(row["value"]) for row in table(folder + "/metrics/loadgen_cpu.csv"))
    return {"rate_adherence": (share >= 0.99 and growth <= 0.01, f"{on_time} of"),
            "window_headroom": (in_flight < 0.95 * m["window"], f"{in_flight:.0f}/{m['window']}"),
            "loadgen_cpu": (cpu < 0.7, f"peak {100 * cpu:.1f}%")}


found, different = runs(sys.argv[1]), 0
for m, folder in found:
    with open(folder + "/validity.json") as f:
        stored = {gate["gate"]: gate for gate in json.load(f)["gates"]}
    wrong = [f"{name}: here {'PASS' if passed else 'FAIL'}, {number}; stored {stored[name]['state']}, {stored[name]['detail'][:120]}"
             for name, (passed, number) in compute(m, folder).items()
             if passed != (stored[name]["state"] == "PASS") or number not in stored[name]["detail"]]
    different += bool(wrong)
    if wrong:
        print("DIFFERENT", m["run_id"], *wrong)
print(f"{len(found)} runs, {different} different")
sys.exit(different > 0)
