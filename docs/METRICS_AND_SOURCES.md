# How Metrics Are Measured — Per System Reference

> **Note of 27 Dec 2026.** This page is older than the frozen predictions. Its "preregistered" expectations do not count:
> [PREDICTIONS.md](PREDICTIONS.md) counts, frozen on 26 Dec 2026 (short: [PREDICTIONS_SHORT.md](PREDICTIONS_SHORT.md)).
> Kafka (KRaft, ZooKeeper) and HotStuff are not measured: Kafka `acks=all` shows ISR replication, not Raft or ZAB (D19).

This document explains exactly what each number means for each system, so you can defend your methodology in the thesis and during the oral examination.

> **UPDATED 2026-07-15.** Sections 1–3 originally described the **retired v6
> probe stack** (per-system tools, 6 blocking Python threads, urllib) — the
> measurement mechanics the harness was built to replace. The per-system
> *consensus semantics* (what `acks=all` or `broadcast_tx_commit` commits)
> remain correct and are the study material; the *tool mechanics* are kept
> only where a tool survives as a **G1/G3 cross-validation oracle**, and are
> labeled so. The current measurement path is §0 below. Authority order as
> always: live code > plan + methodology > this file.

---

## 0. How measurement works now — the harness (primary instrument)

Every system is driven by **one load generator** (`WorkloadEngine`): an
open-loop schedule (or saturation mode) with a bounded in-flight window,
identical for all systems; only the transport differs per `ConsensusDriver`.
Latency is recorded against the *intended* send time (coordinated-omission
correction) into HdrHistogram (3 significant digits; true mean; full
post-warmup histogram persisted as `latency.hlog` for pooled analysis).
Throughput is real per-second committed buckets for every system — no
synthetic series anywhere. Failover time comes from `EventLog`: every
completion is timestamped on one clock, the fault mark is stamped by the
injector, and failover = first successful commit at-or-after the mark
(sub-second resolution, 30 trials for etcd and CometBFT and 3 for Paxos, reported as ECDFs). Workload: K = 1000
reused keys (Paxi Table 3), 1024 B values, conflict-ratio knob for the Paxi
pair (D7). Each run writes a v2 manifest (params, environment, image digest,
harness version, config hash, fault/failover ms) and is gated by the
validity checks (methodology §4; 13 gates in `ValidityChecker`, 27 Dec 2026).

The retired per-system tools below matter for two reasons: they document
what the old numbers meant, and three of them return at **Gate G1/G3** as
independent oracles — the harness must agree with `kafka-producer-perf-test`,
etcd's `benchmark`, and Paxi's own benchmarker within 15% on the same
cluster, or explain why.

---

## 1. Throughput (ops/s)

**Definition**: The number of write operations per second that were committed by the consensus mechanism — meaning a majority (CFT) or supermajority (BFT) of replicas acknowledged the write.

### Kafka KRaft / Kafka+ZK

**Now**: `KafkaDriver` (P2.2) — a real `kafka-clients` producer with
`acks=all`, commit timed in the send callback, driven by the shared engine.

**Retired probe / G1+G3 oracle**: `kafka-producer-perf-test.sh` (ships inside
`apache/kafka:3.9.0`; the harness uses 3.9.1). The driver must agree with it within 15% (the flaw-B
regression gate).

**Configuration** (oracle invocation; the driver uses the same broker-side
settings): `--throughput -1` (open-loop, no rate limit), `--record-size 1024` (1 KB payloads), `--producer-props acks=all` (wait for all ISR replicas to acknowledge). Replication factor 3, min.insync.replicas 2, 6 partitions.

**What `acks=all` means for consensus**: The producer does not receive a success response until all replicas in the In-Sync Replica (ISR) set have written the record to their local log. With `min.insync.replicas=2` and RF=3, at least 2 of 3 brokers must acknowledge. In KRaft mode, the Raft quorum for metadata is also majority-based. This means every "record sent" in the perf output represents a **consensus-committed** write.

**Granularity**: the harness buckets committed ops per second directly — the
old path (perf-test 5-second progress lines scraped by `parse_results.sh`)
is retired.

**What to say in the thesis**: "Throughput is measured as records committed per second with `acks=all`, ensuring each counted operation has been replicated to a quorum of brokers (at least 2 of 3 in the ISR set). This configuration exercises the full Raft consensus path for KRaft and the full ZAB replication path for Kafka+ZooKeeper."

### etcd

**Now**: `EtcdDriver` (P2.1, done) — jetcd's native async gRPC put with a 5 s
per-op deadline; a completed put passed the full Raft commit path (majority
replication + WAL fsync + apply). `EtcdHttpDriver` (v3 JSON gateway) is the
fallback and the same-cluster cross-check.

**Retired probe / G3 oracle**: `benchmark put` from
`quay.io/coreos/etcd:v3.5.15` (`--conns=6 --clients=6 --val-size=1024`); G3 used v3.4.30, the measured version (`infra/oracles`).
Each completed PUT is a Raft-committed write — that semantic claim still
holds and is why it works as an oracle.

**Granularity**: the old tool reported only an aggregate `Requests/sec`, so
v6's throughput.csv was *synthetically generated* by repeating that value —
a documented limitation then, **fixed now**: the harness produces a real
per-second committed series for etcd like every other system.

### CometBFT (Tendermint)

**Now**: `CometBftDriver` (P2.3) — pooled async `broadcast_tx_commit` with an
in-flight window ≥ 200. Its acceptance test (sustained > 300 tx/s) is the
regression gate for **flaw A**: the retired probe below capped measurable
throughput at ~6 tx/s.

**Retired probe**: `cmt_bench.py` (6 *blocking* threads on
`broadcast_tx_commit`; with a ~1 s block interval the ceiling is
clients ÷ block time ≈ 6 tx/s — it measured the client's thread count, not
the protocol). Not an oracle; it is the bug the harness exists to fix.

**What `broadcast_tx_commit` means for consensus**: This RPC does not return until the transaction has been included in a **committed block** — meaning ≥2/3 of validators have pre-committed and committed the block in the Tendermint consensus round (Propose → Prevote → Precommit → Commit). A returned 200 means the full BFT consensus cycle completed for that transaction.

**Block-interval effect on throughput**: CometBFT batches transactions into blocks at ~1-second intervals. Throughput is therefore bounded by `(max_tx_per_block / block_interval)`. This is fundamentally different from Kafka/etcd, which commit individual operations as they arrive. The measured throughput reflects the protocol's batching design, not just the consensus message complexity.

### Paxi (Paxos / EPaxos)

**Now**: `PaxiDriver` — pooled async HTTP (java.net.http), integer key in the
URL path, round-robin over **all** replica endpoints for EPaxos (leaderless
design actually exercised), one endpoint for Paxos (forwarding is internal).
Paxi's own benchmarker returns at G3 as the cross-validation oracle.

**Retired probe**: `paxi_bench.py` (6 blocking threads; `urllib` opened a
new TCP connection per PUT — **flaw B**: a handshake inside every latency
sample, all traffic through paxi1 only).

**Paxos path**: The PUT goes to paxi1. If paxi1 is the leader, it runs Phase 2 (Accept) to a majority and responds. If not, Paxi forwards to the leader internally. Each 200 response means the value was committed by majority quorum.

**EPaxos path**: The PUT goes to paxi1, which acts as the command leader for that key. On the fast path (no conflict with concurrent commands), paxi1 collects a "fast quorum" of ⌊3N/4⌋ responses and commits in one round-trip. On the slow path (conflict detected), a second round-trip resolves the dependency. Either way, a 200 response means the value is committed.

**Single-endpoint limitation — fixed**: the retired probe sent all traffic
through paxi1, which for EPaxos never exercised the leaderless
multi-entry-point design (throughput conservatively understated). The
harness round-robins EPaxos writes across every replica; Paxos keeps one
endpoint by design. The D7 conflict knob (0 and 50 % of ops, D28, on a designated
shared key) is what lets EPaxos's fast path actually differ from Paxos.

### HotStuff (asonnino)

**Still the boundary**: HotStuff is the one system the engine does not drive
directly — asonnino's `fab` benchmark client remains the load source and the
harness parses its SUMMARY block (P2.5); its client is already open-loop
rate-limited, which the engine now matches for everyone else.

**Configuration**: `HS_RATE` (target input rate), and **the tx size MUST be
configured to 1024 B for the campaign** — the old `HS_TX_SIZE=512` default
mismatched the 1024 B contract every other system uses (methodology §1).
This is a P2.5 configuration requirement, not an accepted asymmetry.

**What it measures**: The asonnino client submits transactions at the target rate to the 4-validator cluster. The SUMMARY block reports "End-to-end TPS" — the number of transactions that achieved consensus commitment, including mempool batching, proposal, and the 2-chain QC pipeline. This is the client-observed committed throughput.

**Rate-limiting effect**: HotStuff's client caps the *input* rate, so a
measured throughput at a given `HS_RATE` is a lower bound if the system could
handle more — the saturation search must raise `HS_RATE` until TPS plateaus,
mirroring what the engine's saturation mode does for the other systems.
(Historical: ~966 tx/s at rate=1000 on a local cluster suggested
near-saturation there.)

---

## 2. Latency (microseconds)

**Definition**: The time from when the client issues a write to when the client receives confirmation that the write is committed by consensus.

### What each system's latency includes

| System | Includes | Does NOT include |
|---|---|---|
| Kafka | Producer → Leader receive → ISR replication → ACK back to producer | Consumer-side delivery |
| etcd | Client → Raft leader → Majority append → ACK back to client | Read latency |
| CometBFT | Client → Proposer → Prevote → Precommit → Commit → Block finalize → ACK | **Includes block-interval wait** (~1s). This dominates. |
| Paxi | Client HTTP → Leader/command-leader → Quorum → HTTP response | Internal forwarding is included |
| HotStuff | Client → Mempool → Propose → 2-chain QC → Commit → ACK | Only mean is available |

**Critical note for the thesis**: CometBFT latency is structurally higher than Kafka/etcd latency because it includes the time waiting for the transaction to be batched into a block. A CometBFT p99 of 2000ms does not mean the consensus messages take 2 seconds — it means the transaction waited up to one block interval plus three consensus phases. This distinction matters when comparing CFT and BFT protocols.

### Percentile computation

For every harness-driven system (all except HotStuff): one code path —
HdrHistogram at 3 significant digits (every recorded value within 0.1%),
percentiles from the post-warmup histogram only, plus the true mean.
Per-run histograms are persisted (`latency.hlog`) and **merged** for pooled
distributions; percentiles are never averaged across runs (methodology §3).
Latency is charged against the *intended* send time, so a stall inflates
the tail instead of silently not being sampled (coordinated omission).

The retired probes computed percentiles per-tool (perf-test summary lines,
etcd's internal histogram, Python sort-and-index) — one reason cross-system
comparison was apples-to-oranges.

For HotStuff: only mean is available from the SUMMARY output. All percentile
fields contain the mean. Do not compare HotStuff percentile columns with
other systems — every figure it appears in says so.

---

## 3. Leader-Election Failover Time (seconds)

**Definition**: Time from leader kill to the first successful client write after recovery.

**Measurement method (harness, P1.4)**: failover events ride the main
workload — no separate probe lane, so the measurement doesn't perturb the
load it measures. Every completion is timestamped into `EventLog`
(lock-free, preallocated); the injector stamps the fault mark on the same
`System.nanoTime` clock; failover = first successful commit at-or-after the
mark. Resolution is per-completion (sub-millisecond clock, bounded by the
op rate), repeated over 30 trials (etcd, CometBFT; Paxos 3) and reported as a full ECDF. A run with
no post-fault commit reports **no number**, never a fabricated one.
(Retired method: a separate `le_probe.py` container writing at 50 Hz —
a second traffic class with 20 ms resolution.)

**What this measures**: The complete client-visible recovery, including leader detection timeout (typically 1–10s depending on election timeout configuration), candidate election, new leader establishment, and client reconnection. This is the metric that matters for application-level SLA compliance.

### Per-system leader-election mechanisms being measured

**KRaft**: Raft election timeout `controller.quorum.election.timeout.ms` = 1000 ms by default, with `controller.quorum.fetch.timeout.ms` = 2000 ms before a voter becomes a candidate (Kafka 3.9.1 `QuorumConfig`); then a vote round, and the new leader catches up from the latest committed offset.

**Kafka+ZK**: ZooKeeper session timeout (default 18s), controller failover via ZK ephemeral node watch, new controller elected from ISR.

**etcd**: Raft election timeout `--election-timeout` = 1000 ms by default (heartbeat 100 ms, pre-vote off; etcd v3.4.30 `embed/config.go`, and the provider sets no timing flags). A follower that hears no heartbeat starts an election after a timeout randomized within [electionTimeout, 2×electionTimeout) = [1, 2) s.

**CometBFT**: Tendermint round timeout (default `timeout_propose = 3s`), followed by Prevote/Precommit rounds for the new proposer. The deterministic rotation means the next proposer is already known.

**Paxos**: No re-election in practice. Paxi (commit 6823d0b) has no failure detector and no timers, so no replica ever starts a new Phase 1 after the leader dies. A follower keeps forwarding to the dead leader and its HTTP handler waits with no timeout: writes through a follower hang until the client's 5 s bound (the F26 wedge), and writes through the dead leader fail at once with a connection refusal. The measurement records the stall, not a recovery time.

**EPaxos**: No leader election, and no client-side rerouting today. The driver sends round-robin over all replicas with no retry (`PaxiDriver.java:80-81`), so after a replica dies it keeps sending 1/n of the writes to the dead endpoint for the rest of the run; each one fails at once with a connection refusal (REJECTED). The run therefore shows a permanent 1/n error floor, not a failover time. Plan F8 (eject an endpoint for 1 s after a connection failure) changes this. EPaxos is not in the failover experiment (E5).

**HotStuff**: View-change protocol. The pacemaker detects the leader timeout and triggers a new-view with the next rotating leader. The new leader collects new-view messages from n−f replicas and resumes. Expected: sub-second.

---

## 4. Fault Tolerance Scenarios

### baseline
No fault injected. Measures steady-state performance. This is the primary comparison point.

### leader_kill
Kill the consensus leader (or proposer/primary), detected at injection time
(F13/F19 — never a guessed index). Measures failover behavior: does
throughput recover, and how fast? Expected: throughput drops to zero
briefly, then recovers after election.

**Targeting for the leaderless/rotating systems (D15.5, decided
2026-08-14).** EPaxos has no leader and CometBFT's proposer rotates every
height, so there is nothing to detect. Rather than "a random replica" (the
earlier wording) or replica 0 forever, the rule is split by purpose:

- **n = 5 fault cells → deterministic replica 0.** The cell stays
  individually reproducible from its `config_hash`, as methodology §1
  requires.
- **≥ 30 failover trials → seeded rotation across replicas**, derived from
  the block seed, so the order is reproducible. This makes the failover
  distribution *test* the leaderless-symmetry assumption instead of
  asserting it — if position matters, the ECDF will show it.

**Paxos exception (F26, unchanged):** stock paxi has no failure detector, so
a hard leader kill is a preregistered liveness WEDGE with no failover point
— a documented absence, never a fabricated recovery time.

### double_kill
Kill 2 nodes simultaneously. For 3-node CFT clusters (KRaft, ZK, etcd, Paxos, EPaxos): 2 of 3 dead means no quorum (need ⌈(3+1)/2⌉ = 2, but only 1 remains). Expected: zero throughput, cluster is unavailable. For 4-node BFT clusters (CometBFT, HotStuff): 2 of 4 dead means only 2 remain, below the BFT liveness threshold of 3f+1−f = 3. Expected: zero throughput.

This scenario validates that the system correctly becomes unavailable when quorum is lost, rather than proceeding unsafely.

### packet_loss
Random packet loss on the leader's PRIVATE network interface via netem
(hand-rolled `tc`, iface resolved at runtime from `ip -o route get <peer>` —
never an assumed eth0; bound by the golden tests). The remaining quorum is
unaffected.

**Severity is swept at two points (D14, decided 2026-08-14 — F53).** Both
expectations are preregistered here BEFORE the campaign runs; changing a
prediction after seeing data would void the preregistration.

- **5%** — expected: *modest* throughput degradation (retransmissions,
  higher latency) with **continued availability** and no leader change.
  Systems with longer retry timeouts show larger drops. This is the point
  that tests whether the protocols degrade gracefully.
- **30%** — expected: degradation turns **qualitative**, not merely larger.
  Preregistered directions: for Raft/ZAB (etcd, KRaft, Kafka+ZK) heartbeat
  loss at this rate is expected to approach or cross the election timeout,
  so leader changes become plausible and the run may look like an
  intermittent `leader_kill`; for CometBFT, expect rounds ≫ height (proposer
  timeouts) rather than a clean throughput drop; for Paxi, expect the F26
  no-failure-detector property to dominate. A leader change at 30% is a
  RESULT, not a failed run — but gate 3's witness must corroborate it, and
  the deviation must be attributed (measurement artifact vs implementation
  vs genuine protocol behaviour) per §7.

Note the documented asymmetry with `network_partition` (F55–F57): netem
shapes the interface carrying the measurement path too, while the partition
rules deliberately preserve loadgen→leader. The two faults are therefore not
a severity continuum of one another.

### network_partition
**Mechanism (D15.1, corrected 2026-08-14).** Pairwise `iptables` DROP rules
between the LEADER and each other node's private IP, in both directions —
**never a subnet block and never full isolation**. The loadgen→leader path
is preserved deliberately: observing the partitioned leader *is* the
measurement, and blocking the subnet would also cut the instrument off from
the thing it measures.

**Preregistered expectation (REWRITTEN 2026-08-14, before any run).** The
previous prediction — "throughput continues at a lower level (one fewer
replication target), but no unavailability" — was **wrong**, and describes
partitioning a *follower*, not the leader. Isolating the leader from its
peers means it can no longer reach quorum, so:

- **CFT (etcd, KRaft, Kafka+ZK, Paxos):** writes issued to the isolated
  leader FAIL (it cannot commit), while the surviving 2 of 3 elect a new
  leader and resume. Expect a throughput gap on the order of the election
  timeout, then recovery — qualitatively similar to `leader_kill`, but with
  the old leader still running (and, for Raft, stepping down on its own
  once it misses heartbeats). The distinguishing observation vs
  `leader_kill` is that the isolated node stays *alive*, so a system with a
  weak failure detector may behave very differently here than under a kill.
- **Paxos (paxi):** the F26 wedge applies for the same reason it applies to
  `leader_kill` — no failure detector, no re-election.
- **BFT (CometBFT, HotStuff) at n=4:** 3 of 4 remain, above the 2f+1
  liveness threshold, so the chain should continue; expect elevated round
  numbers while the partitioned validator's votes are missing.

The honest note this correction earns: the earlier text is why
preregistration has to be *checked* against the implementation, not just
written. Changing it now is legitimate precisely because no data exists yet
(HARKing — Nosek et al. 2018, methodology §3).

### slow_node
**Mechanism (D15.2/D15.3).** HOST-level `stress-ng --cpu 2` on the target
node (cloud-init installs it) — **not** Pumba and not `yes > /dev/null`. The
consensus container shares the host CPU, so this throttles the node without
touching the data path. The process is backgrounded with `nohup` and stream
redirection (F28: without the redirect sshd holds the exec channel open and
the injection itself stalls), and its `--timeout` is **derived from the run
shape** so the fault lasts as long as every other scenario's while still
self-ending if the campaign JVM dies (D15.3 — a fixed 120 s left slow_node
faulted for a shorter slice of the measurement window than the others, a
confound in the F5 recovery figure).

**Preregistered expectation:** throughput drops moderately when the slow
node is the leader (it is on the critical path of every commit); markedly
less when it is a follower, since a majority quorum can commit without the
slowest replica. Systems whose commit path waits on *all* replicas rather
than a majority should degrade more — that contrast is the point of the
scenario.

---

## 5. Scalability (cluster size)

The July plan: only KRaft and etcd at sizes 3, 5, and 7. The campaign: etcd at 3, 5 and 7, CometBFT at 4 and 7 (E3).

**Why these two**: Both are Raft implementations, so the scalability comparison isolates the implementation-level differences (Kafka's JVM overhead, etcd's Go efficiency, Kafka's partition-based parallelism) from the protocol itself.

**What changes with cluster size**: Raft requires a majority quorum: ⌈(N+1)/2⌉. At N=3, quorum=2. At N=5, quorum=3. At N=7, quorum=4. More nodes means the leader must wait for more followers to acknowledge, increasing commit latency and reducing throughput. The degree of degradation measures how well the implementation handles the increased fan-out.

**Expected results**: Throughput decreases with cluster size. etcd likely degrades more gracefully (lighter processes, lower memory, Go's goroutine scheduling) than KRaft (heavier JVM, higher base memory). But KRaft may sustain higher absolute throughput due to Kafka's batching and partition parallelism.

---

## Sources to Study Per Algorithm

### Paxos
- **Primary**: Lamport, "The Part-Time Parliament" (1998) and "Paxos Made Simple" (2001). The latter is the accessible version.
- **In your bundle**: `3299869_3319893.pdf` — Ailidani et al., Paxi framework with Multi-Paxos and EPaxos benchmarks. Read sections on the Paxos implementation and performance evaluation.
- **Key concept to understand**: The distinction between Phase 1 (Prepare — leader establishment) and Phase 2 (Accept — value commitment). In steady state with a stable leader, only Phase 2 runs — one round-trip.

### Raft
- **Primary**: `atc14paperongaro.pdf` — Ongaro & Ousterhout, USENIX ATC 2014. Read the entire paper; it is designed for understandability. Focus on §5 (Raft basics), §5.2 (leader election), §5.3 (log replication), §5.4 (safety).
- **Secondary**: `2723872_2723876.pdf` — Howard et al., Raft refloated. Contains independent evaluation and analysis of Raft's correctness and performance characteristics, including leader election timing analysis.
- **Key concept**: Strong leadership — all log entries flow from leader to followers. Leader election uses randomized timeouts to break ties.

### ZAB
- **Primary**: `279227_279229.pdf` — Junqueira, Reed, Serafini, "Zab: High-performance broadcast for primary-backup systems." Read §3 (protocol specification) and §4 (properties).
- **Key concept**: ZAB separates crash recovery from normal operation (message broadcasting). The epoch-based model: each leader owns an epoch; epoch changes trigger a recovery protocol. This is the design Kafka+ZooKeeper builds on.

### KRaft
- **Primary**: `2023397.pdf` — Wang et al., "Building a Replicated Logging System with Apache Kafka." Covers Kafka's replication design including ISR semantics.
- **Secondary**: KIP-500 (online) — the design document for removing ZooKeeper from Kafka. Explains why KRaft (Kafka's internal Raft) replaces ZAB for metadata management.
- **Key concept**: KRaft does not replace ZAB for data replication — Kafka still uses ISR-based replication for topic partitions. KRaft replaces ZooKeeper's role in controller election and metadata storage.

### EPaxos
- **Primary**: Moraru, Andersen, Kaminsky, "There Is More Consensus in Egalitarian Parliaments" (SOSP 2013). Not in your bundle but cited. The Paxi paper (`3299869_3319893.pdf`) covers the implementation you are using.
- **Key concept**: Leaderless — any replica can propose and commit in one round-trip (fast path) if the command does not conflict with concurrent commands. Conflict detection uses command interference relations. The fast quorum is ⌊3N/4⌋, larger than Paxos's ⌈(N+1)/2⌉.

### Tendermint
- **Primary**: `Buchman_Ethan_201606_Msater_thesis.pdf` — Buchman's master thesis. Read Chapter 4 (Tendermint consensus algorithm) thoroughly. This is the reference description.
- **Secondary**: `Accountable_Tendermint___DSN_2022.pdf` — extends Tendermint with accountability (detecting which validators misbehaved).
- **Key concepts**: (1) Three-phase voting: Propose → Prevote → Precommit, with 2/3 supermajority required at each phase. (2) Lock mechanism: once a validator precommits a block, it is "locked" on that block for the current round. (3) Deterministic proposer rotation: no election needed, just round-robin. (4) Synchrony-bound: round timeouts govern progress, so latency includes timer waits even when the network is fast.

### HotStuff
- **Primary**: `HotStuff_BFT_Consensus_with_Linearity_and_Responsi.pdf` — Yin, Malkhi, Reiter, Gueta, Abraham, PODC 2019. Read §4 (Basic HotStuff phases) and §5 (Chained HotStuff with pipelining).
- **Secondary**: `1803_05069v6.pdf` — arXiv version with more detail. `2010_11454v10.pdf` — Fast-HotStuff analysis. `2309_17245v1.pdf` — broader BFT protocol comparison.
- **Secondary**: `2103_04234v4.pdf` — PaxiBFT framework paper, implements and compares PBFT, Tendermint, HotStuff, Streamlet under identical conditions. Very relevant to your thesis methodology.
- **Key concepts**: (1) Linearity: O(n) authenticators per decision via QC aggregation, vs O(n²) for PBFT/Tendermint. (2) Responsiveness: leader waits only for n−f actual responses, not a worst-case timeout. (3) Three-chain commit rule: a block is committed when three consecutive QC-chained blocks exist. (4) View-change is identical in structure to normal operation (just pick the highest QC), eliminating the complex view-change protocol of PBFT.
