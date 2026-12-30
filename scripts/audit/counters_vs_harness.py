"""The commit counter of the system itself against the commits that the harness counted, for
every complete steady run of etcd and CometBFT. Paxi has no such counter.
Exit code 1 when a run is over the limit or has no counter, 3 when there is no such run.

counters_vs_harness.py URL ARCHIVE
"""
import sys

from common import ask, nodes, runs, seconds, throughput

# system: (counter in Prometheus, limit in % that Chapter 5 states)
COUNTERS = {"etcd": ("etcd_server_proposals_committed_total", 0.1),
            "tendermint": ("cometbft_consensus_total_txs", 2.0)}

url, archive = sys.argv[1:]
steady = [(m, folder) for m, folder in runs(archive) if m["status"] == "complete" and m["scenario"] == "baseline"]
bad, result = 0, []
for system, (counter, limit) in COUNTERS.items():
    largest, count = 0, 0
    for m, folder in steady:
        if m["system"] != system:
            continue
        # Prometheus: the rate over the 110 s before second 178. Harness: seconds 65 to 174.
        at = round(seconds(m["started_at"]) + 178)
        rates = [float(r["value"][1]) for r in
                 ask(url, "query", query=f'rate({counter}{{instance=~"{nodes(m["cluster_size"])}"}}[110s])', time=at)]
        commits = throughput(folder)
        harness = sum(commits.get(t, 0) for t in range(65, 175)) / 110
        if len(rates) != m["cluster_size"]:
            print("PROBLEM", m["run_id"], f"the counter of {len(rates)} of {m['cluster_size']} nodes")
            bad += 1
            continue
        apart = max(100 * abs(rate / harness - 1) for rate in rates)
        if apart > limit:
            print("PROBLEM", m["run_id"], f"{apart:.3f} % apart")
            bad += 1
        largest, count = max(largest, apart), count + 1
    if count:
        result.append(f"{system} {count} runs, at most {largest:.2f} % apart (limit {limit} %)")
print(*result, sep="; ")
sys.exit(1 if bad else 0 if result else 3)
