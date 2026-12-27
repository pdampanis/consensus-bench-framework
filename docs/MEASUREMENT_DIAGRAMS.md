# How a write is measured, from the client to the commit

Three things: the load generator (section 1), the machines (section 2), and the commit path of each of
the four measured systems (section 3). Animated pictures: [the four systems](assets/systems.svg),
[the machines](assets/topology.svg), [the experiments](assets/experiments/SOURCES.md).

If this page and the code differ, the code is right. Kafka and HotStuff are in the code but are not
measured (D19). The long version of this page, with both, is in git:
`git show f4dff74:docs/MEASUREMENT_DIAGRAMS.md`.

## 1. The load generator

One Java program drives all four systems with the same plan. Only the driver, the last step to the
system, is different.

```
 plan, fixed before the run:  write i is due at  t0 + i / rate
          |
          v
 [ wait for the due time ] --> [ free place in the window? ] --> [ driver.write(key, 1 KB) ]
                                  no: the plan waits                        |
                                                                            v
                                                                  the system commits
                                                                            |
          +-----------------------------------------------------------------+
          v
 committed      latency = time of the answer - DUE time, into the histogram
 rejected       the system refused the write; it was never in a log
 indeterminate  no clear answer (5 s limit, lost connection); it may still commit
```

- **Rate:** a share of `r_max`, the highest rate that the system held in the pilot. It is fixed for a run.
- **Window:** the most writes in flight at one time. A run whose window is almost full is not valid,
  because then the client is the limit.
- **Keys:** 1,000 keys, used again and again. In half of E4, 50 % of the writes go to key 0. The key of
  write i depends only on the seed, on i and on the conflict share. So two systems with the same seed
  get the same keys in the same order.
- **Time limit:** 5 s for every write, set by the load generator, equal for all systems.
- **Length:** 60 s of warm-up that do not count, then at least 120 s.
- **End:** the program waits for the outcome of every write in flight, and counts the writes that were
  due but never sent.

### Why the due time

A client that waits for each answer stops sending while the system stalls, so it records one slow
write. Here the plan goes on:

```
 due           w1    w2    w3    w4    w5    w6    w7    w8
 time     -----+-----+-----+-----+-----+-----+-----+-----+------------>
                           |====== the system stalls ======|
 answers       w1    w2                                     w3 ... w8
 latency       2 ms  2 ms        each of w3 to w8: from its due time to the end of the stall
```

### A run with a kill

```
 second   0            60                 120                                     240
          |  warm-up   |  normal operation | kill                                  |
 commits  #################################..........##############################
                                           |<------->|
                                           time without commits
```

The kill mark and every commit use one clock, that of the load generator. The failover time goes from
the mark to the first commit after it. If nothing commits any more, the field stays empty.

### What a run leaves behind

`<system>/<scenario>/size<N>/[c<conflict %>/][<variant>/]<run id>/`

| File | Content |
|---|---|
| `throughput.csv` | commits in every second, zeros included |
| `outcomes.csv` | committed, rejected and indeterminate writes per second |
| `latency.hlog` | the full histogram. `analyse.py` merges the histograms of a cell; it never averages percentiles |
| `latency_timedout.hlog` | the writes without an answer after 5 s; their time is a lower bound |
| `manifest.json` | every setting of the run, the image, the hardware, `status` |
| `metrics/*.csv` | CPU, disk, network and system values from Prometheus, every 5 s |
| `events/`, `logs/` | Docker events and logs of the nodes |
| `validity.json` | the result of each check. A run that fails one does not count |

## 2. The machines, as they ran on AWS

Since 26 Dec 2026: canary, pilot and campaign. One zone (`eu-north-1c`), one private network.

```
                     +--------------------------------------------+
                     | load generator, m8id.2xlarge (8 vCPUs)     |
                     | harness: plan, driver, results             |
                     +--------------------------------------------+
                        | writes      | SSH: start, kill, logs
                        v             v
 +-------+ +-------+ +-------+ +-------+ +-------+ +-------+ +-------+
 | node1 | | node2 | | node3 | | node4 | | node5 | | node6 | | node7 |   m8id.large (2 vCPUs, 8 GB)
 +-------+ +-------+ +-------+ +-------+ +-------+ +-------+ +-------+
 |<-- etcd, Paxos, EPaxos -->|
 |<------------- CometBFT ------------>|
 |<------- E3: etcd with 5 and 7 nodes, CometBFT with 7 nodes ------>|
                        ^
                        | reads metrics every 5 s
                     +--------------------------------------------+
                     | monitoring, t3.medium: Prometheus, Grafana |
                     +--------------------------------------------+
```

- One system runs at a time, in one container per node, on a new cluster for every run.
- Nodes 1 to 4 are on different racks. Nodes 5 to 7 can share one, because AWS had only four racks with
  this type (D58).
- In the first part of the pilot the load generator was an m8id.large (2 vCPUs). It was too small:
  [PILOT_CHANGES.md](PILOT_CHANGES.md), C1.
- Measured on the canary's nodes: 0.25 to 0.44 ms for a round trip between nodes, 107 to 130 µs
  (median) for a disk flush.
- A laptop runs the same program with Docker (`local-run`). Its numbers are never data.

## 3. The commit path of each system

A write counts only when the system says that it is committed. The question is what must happen before.

| | etcd v3.4.30 | Paxos (Paxi) | EPaxos (Paxi) | CometBFT v0.38.17 |
|---|---|---|---|---|
| Nodes | 3, 5, 7 | 3 | 3 | 4, 7 |
| A write enters at | all nodes in turn | node 1, the leader (in E5: node 2) | all nodes in turn | all nodes in turn |
| Committed when | a majority has it on disk | a majority has it in memory | a majority has it in memory | more than 2/3 of the validators voted for its block, in two votes |
| Protocol | gRPC | HTTP | HTTP | HTTP (RPC) |
| Driver | `EtcdDriver` | `PaxiDriver` | `PaxiDriver` | `CometBftDriver` |
| After a kill | elects a new leader | no new leader, writes stop | not tested | goes on, with pauses |

**Not equal by design:** etcd waits for the disk, Paxos and EPaxos in Paxi do not. The thesis says this
at every comparison and does not equalize it (D6). E2 measures etcd without the flush.

### etcd (Raft)

```
 client --put--> any node --forward--> LEADER --entry--> follower A: flush to disk --ok--+
                                         |  \---entry--> follower B: flush to disk --ok--+
                                         +-- flush to its own disk ----------------------+
                                                                                         v
 client <--answer-- the node that got the put, after it applied the entry <-- 2 of 3: committed
```

- With 3 nodes, two of three writes first reach a follower, which adds one hop. The E2 variant sends
  every write to the leader.
- For a kill, the harness asks every member who leads and kills that one. A follower waits for the
  election timeout (1 s by default, plus a random part), then asks for votes.

### Paxos (Paxi)

```
 client --PUT--> node 1 = LEADER --accept--> node 2 --ok--+
                        |        \--accept--> node 3 --ok--+
                        v                                  v
 client <--200-- node 1 executes the command <-- 2 of 3, with itself: committed
```

- The first write of the start-up check makes node 1 the leader. The harness reads the leader from the
  `Ballot` header of an answer.
- **Paxi has no failure detector.** In E5 the client enters at node 2, which goes on forwarding to the
  dead leader, and each write ends after 5 s without an answer. This is a property of Paxi, not of
  Paxos.

### EPaxos (Paxi)

```
 client --PUT--> any node = leader of this write --pre-accept--> the two others
     no conflict:  the answer agrees              --> committed, ONE round trip
     conflict:     the answer adds a dependency   --accept--> majority --> committed, TWO round trips
```

- No fixed leader, so the client uses all three nodes.
- With 50 % of the writes on one key, some of them meet and need the second round trip.
- Paxi keeps every entry in memory for the whole run (PILOT_CHANGES, C6).

### CometBFT (Tendermint)

```
 client --tx--> any validator --> waiting list of every validator
                                         |
                                         v
 one height:  PROPOSER sends a block --> prevote (3 of 4) --> precommit (3 of 4) --> committed
                                                                                        |
 client <--answer-- the validator that got the tx, after it executed the block <--------+
                                                                                        |
 next height, next proposer <--------------------------- wait 1 s for late votes <------+
```

- A write waits for the next block, and each height ends with a wait of 1 s (`timeout_commit`). The
  prediction H-BFT-1 says that this wait sets the latency.
- HTTP 200 is not enough: the driver also checks that both result codes of the transaction are 0.
- With one of four validators dead, three votes are still enough. When it is the turn of the dead one,
  the others wait for `timeout_propose` (3 s) and `timeout_precommit` (1 s) before the next proposer.

## 4. Why the numbers can be trusted

| Statement | Test in `WorkloadEngineTest` |
|---|---|
| The planned rate is kept | `openLoopAchievesTargetRate` |
| No write is lost at the end | `drainAccountsForEveryIssuedOp` |
| A stall of 1 s is in the tail | `stallLatencyIsChargedAgainstIntendedTime` |
| The conflict share is the planned one | `conflictFractionMatchesConfigured` |
| A dead cluster gives errors, not data | `deadClusterYieldsErrorsNotFabricatedData` |
| The failover time is right | `failoverGapIsRecoveredFromAScriptedStall` |

On AWS, the harness was also compared with the tools of etcd and Paxi (G3). Some results are outside
the 15 % band: [PILOT_CHANGES.md](PILOT_CHANGES.md), C4, gives them and the cause. The checks of each run:
[DATA_ANALYSIS_METHODOLOGY.md](DATA_ANALYSIS_METHODOLOGY.md), section 4.
