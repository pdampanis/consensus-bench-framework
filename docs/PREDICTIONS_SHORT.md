# The predictions on one page

A summary of [PREDICTIONS.md](PREDICTIONS.md). **If they differ, that frozen file counts.** It was frozen on
26 Dec 2026, 00:14 UK time ([commit `6d27db6`](https://github.com/pdampanis/consensus-bench-framework/commit/6d27db6411bc4f3b85aff3b33b1af43363fe88ef)).
The pilot began at 13:58, the campaign on 27 Dec at 04:12. Results: after the campaign.

- **r_max:** the highest write rate that a system held in the pilot, in steps of about 1.25 times. Each load is a share of the system's own r_max.
- **Clearly:** the 95 % intervals of the two medians do not overlap. With 6 to 8 runs per side, every run of one
  side is beyond every run of the other.
- **Nodes:** 3, and 4 for CometBFT, unless a row says otherwise.

| Id | Expected | [Test](../README.md#the-tests), load | Supported if | Refuted if |
|---|---|---|---|---|
| H-CFT-1 (a) | The Paxos leader uses the most CPU. | E1, 100 % | clearly above the busier follower | a follower clearly above it |
| H-CFT-1 (b) | Paxos stops for good when its leader is killed. | E5, 3 kills | no commit later than 5 s after any kill command | a commit later than 5 s |
| H-CFT-2 (a) | etcd is faster without the disk flush. | E2, 75 % | median latency clearly lower | clearly higher |
| H-CFT-2 (b) | The flush explains much, not all, of the latency gap to Paxos. | E1, E2, 75 % | at least 50 % of the gap, and etcd without flush clearly slower than Paxos | below 50 %, or etcd without flush clearly faster |
| H-CFT-2 (c) | etcd is faster when all writes go to its leader. | E2, 75 % | median latency clearly lower | clearly higher |
| H-CFT-3 | etcd recovers alone from a leader kill in about 1 s, its election timeout. | E5, 50 %, 30 kills | all valid kills recover, median time to the first commit 0.5 to 3 s | one never recovers, or median outside |
| H-CFT-4 | From 3 to 7 nodes, etcd holds a lower rate, with higher latency. | E1, E3, 100 % | r_max a step or more lower, and median latency clearly higher | r_max a step or more higher, or latency clearly lower |
| H-CFT-5 (a) | Without key conflicts, EPaxos is at least as fast as Paxos. | E4, both at 75 % of the smaller r_max, 20 runs each | median and 99th-percentile latency clearly lower | either clearly higher |
| H-CFT-5 (b) | With 50 % of writes on one key, EPaxos is slower. | E4, as above | both clearly higher | either clearly lower |
| H-BFT-1 | CometBFT has the highest median latency: a write waits for the next block. | E1, 25, 75, 100 % | clearly above the other three at each load, and 0.5 to 1.5 block intervals at 25 and 75 % | a system clearly above it, or outside 0.5 to 1.5 |
| H-BFT-2 | From 4 to 7 nodes, CometBFT holds a slightly lower rate, with higher latency. | E1, E3, 100 % | r_max one step lower, and median latency clearly higher | r_max a step or more higher, or over one step lower, or latency clearly lower |
| H-BFT-3 | With one node killed, CometBFT continues, with pauses of about 5 s, the sum of its timeouts. | E5, 50 %, 30 kills | all valid kills recover, median longest pause at most 7.5 s | one never recovers, or median above 7.5 s |

## How a verdict is made

- **Enough runs:** 6 valid of 8 in E1 to E3. In E5, 20 valid kills of 30; for Paxos, 3 of 3.
- **Two other outcomes:** "No clear difference" (neither column is met) and "Not testable" (too few valid runs, or no value).
- **A run that fails a check** is reported and does not count. No run is added. A cluster that never recovers counts, even if that fails a check.
- **E4** also needs a Mann-Whitney p-value below 0.05 (Holm-adjusted).
- **Parts:** one refuted part refutes the whole. H-CFT-5 is supported if (b) is and (a) is supported or not clear.

## What they cannot show

- Absolute speeds, or a ranking of etcd, Paxos and EPaxos in E1. None is predicted.
- Paxos and EPaxos in general: only the Paxi prototype is measured, and it does not detect a dead leader.
- A change of r_max below one step. Even one step can be chance.
- ZooKeeper, KRaft, PBFT and HotStuff. They are not measured.

## After the freeze

No prediction, threshold or rule changed. The dated addenda:
- **26 Dec, 00:28:** the author had seen laptop tests before the freeze, also leader kills. They are not data.
- **26 Dec, 18:11:** the load generator passed its 70 % CPU limit and grew from 2 to 8 CPUs. etcd, Paxos and
  EPaxos repeated their steps. Only the new ones count. The author had seen the first.
- **27 Dec, 01:53:** the Paxos kills run at 12.5 % of r_max (1137 writes/s), not 50 %. At 25 and 50 % a node ran out of memory.

The [pilot's r_max](../campaign/pilot-2026-12/rates-e1.json) decides the rate part of H-CFT-4 and H-BFT-2. etcd met a
storage limit at the same step with 3, 5 and 7 nodes, so H-CFT-4 can no longer be supported ([PILOT_CHANGES.md](PILOT_CHANGES.md), C7).
