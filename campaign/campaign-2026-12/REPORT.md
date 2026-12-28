# Campaign report, December 2026

What ran, from which machine, what was measured, and what each result means. All times are UTC. The values
are those of Chapter 6 of the thesis.

## The answer on one page

On 27 December 2026, 279 runs measured four systems on AWS, and 271 of them are valid.

| System (nodes) | Highest rate held, writes/s | Median at 75 % of it | 99th percentile at 75 % | After one node was killed |
|---|---|---|---|---|
| etcd (3) | 28,422 | 2.06 ms | 28.9 ms | commits again after 1.32 s (median), 9.48 s in the longest of 30 trials |
| Paxos in Paxi (3) | at least 9,095 | 0.535 ms | 8.96 ms | never, in 3 of 3 trials |
| EPaxos in Paxi (3) | 7,276, at its edge | 0.713 ms | 618 ms | not tested, because it has no leader |
| CometBFT (4) | 745 | 1,130 ms | 1,720 ms | commits in 30 of 30 trials, with a pause of about 6 s every 11 s |

The rows cannot be ranked as protocols. etcd and CometBFT write to disk before they reply. Paxi is a research
program that keeps its data in memory. Each system also runs at 75 % of its own highest rate, so the loads differ.
The highest rates come from the pilot. For etcd and Paxos they are limits of this set-up: etcd filled its storage limit of
8 GiB, and Paxi's debug log used the full write speed of the disk. Without that log, Paxos held at least 27,756 writes/s, with one run per step.

1. **In each program, one default setting makes a large part of a measured value.** etcd waits for the disk, Paxi
   writes a debug log of every message, and CometBFT waits 1 s before each new block. We switched off the first two in
   a test. The third is known only from the configuration.
2. **At the same rate, 5,457 writes/s, EPaxos was slower than Paxos**, with and without a shared key. Without the debug log,
   only the 99th percentile shows this clearly.
3. **The order in normal operation did not predict what a failure does.** Paxos had the lowest median at 75 % load, and
   it never committed again after the kill.

Before the pilot, the [predictions](../../docs/PREDICTIONS.md) were frozen in 12 parts. 8 are supported, 2 are
refuted, 1 shows no clear difference and 1 cannot be tested.

## The machines

<img src="../../docs/assets/topology.svg" width="800" alt="One load machine, one monitoring server and seven nodes in one private network.">

| Machine | AWS type | Private address | Job |
|---|---|---|---|
| Load generator | m8id.2xlarge, 8 vCPUs, 32 GiB | 10.0.0.20 | runs the Java program, sends every write, starts and kills the nodes |
| Nodes 1 to 7 | m8id.large, 2 vCPUs, 8 GiB, local NVMe disk | 10.0.0.11 to 10.0.0.17 | one consensus server each, in a Docker container |
| Monitoring | t3.medium, 2 vCPUs, 4 GiB | 10.0.0.21 | Prometheus and Grafana |

All nine are in one availability zone in Stockholm (`eu-north-1c`). etcd, Paxos and EPaxos use nodes 1 to 3, and
CometBFT uses nodes 1 to 4. The size tests use 5 or 7 nodes. Only one cluster runs at a time. The laptop
creates the servers and starts the plan. No write passes through it.

## What ran, and from where

| When | Command | Runs on | What it does |
|---|---|---|---|
| 27 Dec, 04:02 | `scripts/aws/deploy.sh '+36 hours'` | laptop | Terraform creates the nine servers. The nodes delete themselves at the deadline, the other two 24 hours later |
| then | `scripts/aws/setup.sh` | laptop, over SSH | installs the program, the images, Prometheus and Grafana, then checks everything |
| 04:10:56 | `scripts/aws/run_plan.sh campaign/campaign-2026-12/campaign.tsv campaign campaign/pilot-2026-12/rates-e1.json` | laptop, over SSH | 66 of 66 checks pass, then it starts the plan on the load generator at 04:12:16 |
| 04:12 to 22:36 | `java -jar consensus-bench.jar campaign-run --plan campaign.tsv --inventory deploy/inventory.env --out campaign` | load generator | makes the 279 runs, one after the other |
| in each run | `docker run ...`, and in E5 `docker kill <container>` | nodes, sent by the load generator over SSH | starts a new cluster for each run, and kills one node in E5 |
| all day | `REMOTE_RESULTS=campaign COLLECT_DEST=<archives>/campaign scripts/campaign_watchdog.sh deploy/inventory.env` | laptop, over SSH | raises an alarm when the plan stops, and copies finished blocks |
| after the last run | `scripts/collect.sh`, then `scripts/verify.sh` | laptop, over SSH | copies all results and compares the checksums |
| 28 Dec, 06:54 | `scripts/aws/close_session.sh <archives>` | laptop | checks the archives again, deletes the servers, and proves that nothing is left |

The order of the runs is in [campaign.tsv](campaign.tsv): 8 blocks, shuffled across the systems with seed 20261228.
The speeds come from the [pilot](../pilot-2026-12/) of 26 and 27 December. The pilot used three earlier sets of servers, each
deleted after use. What changed between them, and why: [PILOT_CHANGES.md](../../docs/PILOT_CHANGES.md).

**One run, second by second.** The harness removes the old cluster, starts a new one, and waits until it can commit.
Then it sends writes of 1 KiB at a fixed rate for 180 s. The first 60 s are warm-up and do not count. In E5 the run
lasts 240 s, and one node is killed at second 120.

## Where a number comes from

| What | Measured by | File in the folder of the run |
|---|---|---|
| Latency, from the planned send time | the harness, for each write | `latency.hlog` |
| Committed writes per second, longest gap | the harness | `throughput.csv` |
| Time from the kill to the first commit | the harness | `manifest.json`, field `failover_ms` |
| CPU, disk, network, block height | Prometheus, every 5 s | `metrics/*.csv` |
| What the servers did | their own logs, and the events of Docker | `logs/`, `events/` |
| Does the run count? | the automatic checks | `validity.json` |

**Grafana explains a result, but it never decides one.** It ran on the monitoring server. We opened it on the laptop
through an SSH tunnel, so it was not open to the internet. It has one point every 5 s and cannot show the latency of a client.
All statistics come from [analyse.py](../../analysis/analyse.py), which reads only valid runs from the cloud.

**The rule for a claim.** A result is the median of the runs of a group, with its 95 % interval. Two groups differ only
when their intervals do not overlap. E4 also needs an adjusted p-value below 0.05.

## The five experiments

### E1. How fast is normal operation?

- **Ran:** all four systems, each at 25, 75 and 100 % of its own highest rate, 8 runs per group. 90 of 96 are valid.
- **Files:** `latency.hlog`, `metrics/node_cpu.csv`, `metrics/cmt_height.csv`.
- **In Grafana:** "Block interval" of the CometBFT dashboard. Each block takes about 1.3 s, so a write waits for its block.
- **Result at 75 %:** medians of 0.535 ms (Paxos, 6,821 writes/s), 0.713 ms (EPaxos, 5,457), 2.06 ms (etcd, 21,316) and
  1,130 ms (CometBFT, 559). At the highest rate, the Paxos leader used 80.6 % of its CPU and the busier follower 25.4 %.
  Waiting for the disk counts as busy here. Without the debug log it was 49.1 against 24.7 %, in one run.
- **Verdict:** the leader of Paxos is its busiest node: **supported**. CometBFT is the slowest at every load: **not
  testable**, because EPaxos has only 2 valid runs at its highest rate and the rule needs 6. The other 8 of 9 comparisons agree.
- **What it means:** with its default settings, a write to CometBFT takes about one second, in one datacenter. Most of it is
  a setting, the commit timeout of 1 s. So this is not the measured price of protection against a node that lies.

<img src="../../docs/assets/results/e1-latency.svg" width="760" alt="Two plots of the latency of every valid run of E1 at 25, 75 and 100 percent load, on a logarithmic axis. Medians: Paxos and EPaxos lie between 0.5 and 1 ms, etcd between 1 and 6 ms, CometBFT near 1000 ms. 99th percentiles: EPaxos rises from under 2 ms to over 2000 ms, the others rise less.">

One point is one run, and the line is the median. The axis is logarithmic.

<img src="../../thesis/figures/results/graf-e1.png" width="640" alt="Grafana panel. The block interval of the four CometBFT validators over one run at 75 percent load, steady at about 1.3 seconds.">

The Grafana panel "Block interval" of the run `tendermint-n4-r75-b1`.

### E2. What do the disk and the extra hop cost etcd?

- **Ran:** etcd with 3 nodes at 21,316 writes/s, 8 runs without the wait for the disk and 8 with every write sent
  to the leader. All 16 are valid. They are compared with etcd and Paxos in E1.
- **Files:** `latency.hlog`.
- **In Grafana:** "WAL fsync p99" of the etcd dashboard. It shows 99 % of the disk waits at 1 ms or less, which is its smallest step.
- **Result:** the median falls from 2.06 to 0.853 ms without the disk wait, and to 1.58 ms with writes sent to the leader.
  The disk wait explains 79.3 % of the gap between etcd and Paxos, each at 75 % of its own highest rate (21,316 and 6,821
  writes/s). This holds at this load only, because the disk of the etcd leader is at its limit there.
- **Verdict:** all three parts **supported**.
- **What it means:** at this load, durability costs etcd more than half of its median. A client that writes to the leader
  saves about a quarter.

<img src="../../thesis/figures/results/graf-e2.png" width="640" alt="Grafana panel. The 99th percentile of the etcd disk waits over one run, flat at 1 millisecond.">

The Grafana panel "WAL fsync p99" of the run `etcd-n3-r75-b1`.

### E3. What does a larger cluster cost?

- **Ran:** etcd with 5 and 7 nodes and CometBFT with 7, each at its own highest rate. 22 of 24 are valid.
- **Files:** the ladders of the pilot, where the rate rose in steps of 25 % until a system failed, and `latency.hlog`.
- **In Grafana:** "Member CPU busy" of the etcd dashboard. With 7 nodes the leader uses about 90 % of its CPU, the followers 60 to 70 %.
- **Result:** etcd held 28,422 writes/s with 3, 5 and 7 nodes. CometBFT held 745 with 4 nodes and 931 with 7.
- **Verdict:** the highest rate of etcd falls with more nodes: **no clear difference**. The highest rate of CometBFT falls:
  **refuted**, on thin evidence, because one late block in one pilot run decides it. Its median rose by about 5 %, but at a
  higher rate.
- **What it means:** choose the size by the number of failures to survive. These tests do not show the price of more
  nodes. etcd reached its storage limit first, at every size.

<img src="../../thesis/figures/results/graf-e3.png" width="640" alt="Grafana panel. CPU use of the seven etcd members over one run at the highest rate. The leader is near 90 percent, the followers at 60 to 70 percent.">

The Grafana panel "Member CPU busy" of the run `etcd-n7-r100-b1`.

### E4. Does EPaxos fall behind when writes touch the same key?

- **Ran:** Paxos and EPaxos at the same 5,457 writes/s, with 0 and 50 % of the writes on one shared key, 20 runs per
  group. All 80 are valid. The same 80 runs were repeated later without Paxi's debug log.
- **Files:** `latency.hlog`.
- **In Grafana:** "Node CPU busy" of the Paxi dashboard. All three EPaxos nodes work, because there is no leader.
- **Result:** p50 is the median, and p99 the 99th percentile.

| Shared key | Debug log | Paxos p50 | EPaxos p50 | Paxos p99 | EPaxos p99 |
|---|---|---|---|---|---|
| 0 % | on (campaign) | 0.536 ms | 0.729 ms | 2.18 ms | 499 ms |
| 0 % | off (repeat) | 0.495 ms | 0.578 ms | 0.887 ms | 1.74 ms |
| 50 % | on (campaign) | 0.539 ms | 0.793 ms | 2.51 ms | 731 ms |
| 50 % | off (repeat) | 0.509 ms | 0.569 ms | 0.893 ms | 2.29 ms |

- **Verdict:** EPaxos is at least as fast without conflicts: **refuted**. EPaxos is slower at 50 %: **supported**.
  The campaign decides both. The repeat has the same order, but its medians differ by less than the known error of our tool
  (0.11 ms). Only its 99th percentile supports a statement.
- **What it means:** the EPaxos of Paxi brought no gain with three nodes in one datacenter. The long tail at this rate comes with
  the debug log. The authors of EPaxos measured the opposite with their own code, so this is not a verdict on the published protocol.

<img src="../../docs/assets/results/e4-conflicts.svg" width="760" alt="Two plots of every run of E4. Left the median, right the 99th percentile on a logarithmic axis, each with the campaign and the repeat without the debug log. EPaxos lies above Paxos in all eight pairs. Its 99th percentile falls from hundreds of milliseconds to about 2 ms without the log.">

<img src="../../thesis/figures/results/graf-e4.png" width="640" alt="Grafana panel. CPU use of the nodes over one run of EPaxos with 50 percent conflicts. Nodes 1 to 3 work, nodes 4 to 7 are idle.">

The Grafana panel "Node CPU busy" of the run `epaxos-n3-r75-c50-b1-1`.

### E5. How long do writes stop when a node dies?

- **Ran:** `docker kill` on the leader of etcd (30 trials), on one CometBFT validator (30), and on the leader of Paxos (3).
  All 63 are valid. etcd and CometBFT ran at 50 % of their highest rate. Paxos ran at 12.5 %, because at 25 and 50 % a node
  ran out of memory after the kill and the run did not count.
- **Files:** `manifest.json`, `throughput.csv`, `outcomes.csv`, `events/`, `logs/`.
- **In Grafana:** "Leader changes seen" rises once after the kill in etcd. "Block interval" of CometBFT rises from about 1.3 to
  about 3 s. "Node CPU busy" of the two Paxos nodes that are left goes to almost 100 %, and nothing commits.

| | etcd | CometBFT | Paxos in Paxi |
|---|---|---|---|
| Trials that recovered | 30 of 30 | 30 of 30 | 0 of 3 |
| First commit after the kill, median | 1.32 s | 0.484 s, mostly the wait for the next block | none |
| Longest time without a commit, median | under 2 s | 6 s | at least 119 s |
| Writes after the kill that missed their limit of 5 s | 1.11 % | 22.3 % | 100 % |

- **Why:** etcd elects a new leader. In all 9 trials slower than 1.8 s, a server had refused a vote. CometBFT
  waits each time it is the dead node's turn to propose a block, so its pause returns. Paxi has no code that notices a dead leader.
- **Verdict:** all three parts **supported**.
- **What it means:** with etcd, plan for one stop of 1 to 2 s in most cases. The worst of our 30 trials took almost 10 s, and
  this is no proven limit. With CometBFT, expect repeated pauses while the node is down. Do not run Paxi as a product.

<img src="../../docs/assets/results/e5-kill.svg" width="640" alt="Share of the trials that committed again within a given time after the kill. CometBFT reaches 87 percent at 1.2 s and 100 percent at about 6.5 s. etcd starts near 1 s, reaches 83 percent at about 2 s and 100 percent at 9.5 s. Paxos has no curve.">

<img src="../../thesis/figures/results/graf-e5.png" width="640" alt="Grafana panel. The number of leader changes seen by the etcd members over one trial. It rises at the start and again after the kill of the leader.">

The Grafana panel "Leader changes seen" of the trial `etcd-n3-lk-r50-b1-1`. The kill was at 04:21:29.

## Tests after the campaign

Four tests ran on the same servers from 27 December, 22:43, to 28 December, 06:27. The first
three were decided after we had seen the data of the campaign. None of them changes a verdict.

| Question | Result |
|---|---|
| Does the debug log decide E4? | No. The order stays the same. The long tail of EPaxos disappears at this rate, but one run at 9,095 writes/s had it again (818 ms) |
| What does Paxi hold without the log? | Paxos at least 27,756 writes/s and EPaxos 11,369, with one run per step |
| Why does EPaxos pause? | In three runs, 68 of 70 slow seconds fall inside long memory clean-ups of node 2. This is a match in time and not a proof |
| How much does our tool add? | For etcd it reads 2 to 14 % more than etcd's own tool, inside the limit of 15 %. For Paxos it reads 0.11 to 0.27 ms more, which is outside |

## What to choose

These are the three examples of Chapter 7. Their limits (100 ms, 10 s, 50 ms) are examples, written before the pilot. The needs
of the service decide first, and then the measurements.

| Service | Choice | Why | Weak point |
|---|---|---|---|
| Configuration store that must survive a power cut | etcd, 3 or 5 nodes, disk wait on | keeps each write on disk, and 99 % of the writes took less than 100 ms at every load | the longest stop was 9.48 s, with 3 nodes, just under the limit of 10 s. ZooKeeper is also a candidate, but it was not measured |
| Ledger between organizations that do not trust each other | CometBFT, 4 or 7 nodes | works with a node that lies, by its design, and is the only such system whose storage on disk we confirmed | between regions, a crash can come close to the limit of 10 s (8.4 s for a block in a published study). We measured in one datacenter only, and no test had a node that lies |
| Session store in one datacenter | etcd | recovers by itself, and its 99th percentile is far under 50 ms at 7,106 writes/s | ZooKeeper is also a candidate, but it was not measured |

## What went wrong, and what stays open

- **EPaxos at 7,276 writes/s** stopped for good in 13 of 15 attempts. The cause is not known.
- **Our own log copy** probably stopped one EPaxos run. The plan repeated it, and the repeat is valid.
- **Our automatic copies** ran during seven valid runs. Six look like the other runs of their group. The seventh, etcd with
  seven nodes, was slow (6.38 ms, the other valid ones 3.4 to 3.7 ms), and the copy alone does not explain it. One valid EPaxos
  run also started beside a node that was still recovering.
- **Two etcd runs** do not count, because their window of open requests was full for a moment.
- **etcd at 28,422 writes/s** has a fast and a slow level, which go with the node that leads. The cause is not known.
- **The debug log of Paxi** was found during the campaign and was not changed. It limits the highest rate of Paxos here.
- **Not covered:** more than one datacenter, reads, other write sizes, more than 7 nodes, and a node that lies.

Every event, with times and causes: [DIARY.md](DIARY.md).

## The data, and how to compute it again

The raw results are not in this repository. In the archive, each run has one folder:

```text
results/<system>/<scenario>/size<N>/<run name>/
results/etcd/leader_kill/size3/etcd-n3-lk-r50-b1-1/      an example
```

`tendermint` is the folder of CometBFT, and `c50` marks 50 % of the writes on one key. With the archive on your disk, one
command computes every value and plot of Chapter 6 again:

```bash
scripts/rebuild_results.sh <archives>
```

| Output of the analysis | What it holds |
|---|---|
| `runs.csv`, `excluded.csv` | each valid run, and each run that does not count, with the reason |
| `cells.csv` | the median and the interval of each group (E1 to E5) |
| `comparisons.csv` | each comparison of two groups (E1 to E4) |
| `capacity.csv`, `capacity_pairs.csv` | the highest rates, and how they change with the size (E3) |
| `failover_ecdf.csv` | the time of each trial with a kill (E5) |

The three plots of this page are the plots of Chapter 6 (Python, matplotlib), turned into SVG with `pdftocairo -svg`.
The Grafana pictures are those of Chapter 6, taken after the campaign from a copy of the monitoring database.
