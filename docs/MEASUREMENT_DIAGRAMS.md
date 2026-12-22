# Measurement Architecture — Engine Core and Per-System Diagrams

One diagram set for the engine core and one per consensus system: topology,
commit path, what a completed `write()` *means*, how it is tested, how it is
measured, where the numbers land, and why they are reliable. Written from the
live code (2026-08-14, suite 204 tests green) and the corpus papers the design
mirrors (Paxi SIGMOD'19 workload model, HotStuff PODC'19 rate method, Tene on
coordinated omission, Hoefler & Belli SC'15 reporting rules). Authority order
unchanged: **live code > plan + methodology > this file**.

Status marks: ✅ built and test-verified · 🔶 designed, not built (task id).

---

## 1. The engine core — one load model for every system ✅

The deepest methodological fix of this thesis: **every system is driven by
the same open-loop generator through one SPI**; only the transport differs
per driver. The retired probes measured each system with a different client
stack (6 blocking Python threads ≠ pipelined perf-test ≠ rate-limited fab
client) — the load model varied more than the protocols did.

### 1.1 Inputs and outputs

```
INPUT  Config(durationSecs, warmupSecs, targetRatePerSec, maxInFlight,
              valueSizeBytes, conflictRatio)     one ConsensusDriver
                                                 one LatencyRecorder
                                                 EventLog (fault runs only)
OUTPUT Result(committedPerSecond[], latencies, errors, firstError, events)
       → CsvResultsWriter → results tree (§2)
```

### 1.2 The main loop (WorkloadEngine.run)

```
            OPEN-LOOP MODE (rate R > 0)                . SATURATION (R <= 0)
                                                       .
  intended send times fixed BEFORE the run:            .  no schedule: issue
  t0, t0+1/R, t0+2/R, ...  (the "schedule")            .  as fast as the
            │                                          .  window allows
            ▼                                          .  (closed loop, deep
 ┌─────────────────────────┐   window full?            .  concurrency — Paxi's
 │ wait until next intended│   (Semaphore              .  saturation-search
 │ time (parkNanos)        │    maxInFlight)           .  method)
 └───────────┬─────────────┘        │
             ▼                      ▼
      ┌─────────────────────────────────────┐
      │ inFlight.acquire()  ← BOUNDED WINDOW │  backpressure, never unbounded
      └───────────┬─────────────────────────┘
                  ▼
      ┌───────────────────────────────┐    keyFor(seed, i, c), op i:
      │ driver.write(keyId, value)    │◄── P(c)   → key 0 (conflict key,
      │ async, returns CompletionStage│    P(1−c) → uniform [1,1000)
      └───────────┬───────────────────┘    K=1000 REUSED keys (Paxi Table 3)
                  │                        pure function: same seed → same
                  │                        keys, op for op, every system
                  │ completes ONLY on consensus commitment,
                  │ exceptionally on failure/timeout (≤5 s, F18 contract)
                  ▼ (driver's IO thread)
      ┌────────────────────────────────────────────────────┐
      │ whenComplete(v, err):                              │
      │   events.append(now, ok)          ← fault runs     │
      │   err? → errors++, firstError CAS, release, return │
      │   latency = completed − INTENDED   ← CO correction │
      │   recorder.record(latency, warm?)  ← HdrHistogram  │
      │   perSecondCommits[second]++       ← real series   │
      │   finally: inFlight.release()      ← release LAST: │
      │            the drain barrier must not see a permit │
      │            before the sample is recorded           │
      └────────────────────────────────────────────────────┘
  ...open loop (D = durationSecs): loop until all R·D slots are sent,
     or until a slot comes after the end with the window full or more than
     END_GRACE (10 ms) late; saturation: loop until durationSecs. Then:
      inFlight.acquire(maxInFlight)   ← DRAIN BARRIER: run() returns only
                                        when EVERY issued op is completed
                                        AND recorded (no lost samples)
```

The schedule, exactly: slot i is due at t0 + ⌊i·10⁹/R⌋ ns, for i = 0 …
R·D − 1, so a run plans exactly R·D slots (`WorkloadEngine.slotOffsetNanos`).
The loop runs by slot index, and it parks again after an early wakeup, so no
op goes before its slot. A slot whose wake comes after the end by at most
`END_GRACE_NANOS` (10 ms; the park overshoot is p50 ~80 µs) is still sent,
and its latency is charged from its intended time. Every other slot not sent
by the end is unsent (`omitted_by_schedule`): when the window is still full
at the end, or when its wake comes more than 10 ms after the end (a load
generator that cannot keep its rate: CPU, GC, steal; review B-R8 H1). D22's
0-unsent rule then rejects that step. Until 18 Dec the engine added a truncated ⌊10⁹/R⌋
per slot. At a rate that does not divide 10⁹ (225, 781, 1562 ops/s ...) it
planned one slot or more beyond R·D, the last due a few µs before the end.
When the park overshoot (tens to hundreds of µs) carried that slot's wake
past the end, it was counted unsent (`omitted_by_schedule` = 1, so a
step-test step did not qualify). At 225 ops/s in a 180 s run the slot was
due 18 µs before the end, and more than 99 % of parks overshoot by more than
that (measured on the laptop and the fake loadgen, 18 Dec); at 781 and 1562
ops/s it was due 103 and 243 µs before the end, so a share of the runs lost
it.

### 1.3 Case: a stall (leader election, GC pause) — coordinated omission

The classic error: a blocked closed-loop client stops *sampling* exactly
while the system stalls — the tail a failover study exists to measure never
enters the data. The engine charges latency against the **intended** time:

```
 schedule   │ op₁   op₂   op₃   op₄   op₅   op₆   op₇   op₈    (fixed, 1/R apart)
 (intended) │  ▼     ▼     ▼     ▼     ▼     ▼     ▼     ▼
 time ──────┼──┬─────┬─────┬─────┬─────┬─────┬─────┬─────┬──────────────►
            │  │     │     │   ╔═════ STALL (election) ═════╗
 completes  │  ▼     ▼     ▼   ║                            ║ ▼▼▼▼  (burst)
            │ ok    ok    ok   ╚════════════════════════════╝
 charged    │ 2ms  2ms   2ms   op₄: stallEnd−t₄  ← each op scheduled DURING
 latency    │                  op₅: stallEnd−t₅    the stall is charged its
            │                  ...  (queueing delay: the tail spreads up to
            │                       the full stall length — nothing hidden)
```

Pinned by `stallLatencyIsChargedAgainstIntendedTime` (a scripted 1 s stall
must charge ~100 scheduled ops their queueing delay: p50 fast, p90 ≥ 300 ms,
max ≈ full stall — a CO-blind measurement would show ONE slow op).

### 1.4 Case: fault run — failover measurement (EventLog) ✅

```
                 one clock domain: System.nanoTime in the harness JVM
 workload   commits ██████████████░░░░░░░░ ERRORS ░░░░░░██████████████
 (EventLog)                        ▲                    ▲
                                   │                    │
 injector thread ──── kill ────────┤                    │
                 faultInjectedNow()│                    │first successful
                                   │◄── failoverMillis ►│commit AT/AFTER mark
                                   │                    │
 manifest.json      fault_injected_at_ms          failover_ms
```

Events ride the main workload (no separate probe lane — a second traffic
class would perturb what it measures). Preallocated `long[]`, lock-free slot
claim; overflow **counts** dropped events (validity evidence), never crashes.
No recovery ⇒ empty Optional — an absent number, never a fabricated one.
Resolution: per completion (bounded by op rate), 30 trials for etcd and CometBFT, 3 for Paxos → ECDF (F4).

### 1.5 Case: dead / quorum-less cluster — fail closed

```
 write() ──► completes exceptionally (engine bound 5 s, driver backstop 6 s: jetcd orTimeout,
             HTTP request timeout, Kafka delivery.timeout — F18 contract)
        ──► errors++, firstError kept, ZERO latency samples, ZERO commits
        ──► manifest: status=failed when ops==0 or error_rate>0.5
```

The drain barrier always resolves because completion is bounded — one
unbounded op would hang the whole fault run (measured before the fix: a
quorum-lost jetcd put was bounded only by etcd's ~7 s server-side grace).

### 1.6 Why the engine's numbers are reliable (invariant → test)

| Invariant | Pinned by |
|---|---|
| Open-loop rate adherence (±few %) | `openLoopAchievesTargetRate` |
| No sample lost at drain | `drainAccountsForEveryIssuedOp` |
| Buckets == histogram count | `perSecondBucketsSumToRecordedCommits` |
| CO correction (stall → tail) | `stallLatencyIsChargedAgainstIntendedTime` |
| K=1000 reused keyspace | `keySpaceIsBoundedAndReused` (the old unique-key bug measured 778k distinct keys / 778k ops) |
| Conflict fraction == configured c | `conflictFractionMatchesConfigured` (±0.015 at n≥10⁴ ≈ 5σ) |
| Key 0 exclusive to conflict traffic | `zeroConflictNeverTouchesTheConflictKey` |
| Whole-instrument self-consistency | `littlesLawSelfConsistency` (saturation: throughput × mean ≈ window — three independently measured quantities) |
| Dead cluster ⇒ errors, not data | `deadClusterYieldsErrorsNotFabricatedData` |
| Failover gap exact on one clock | `failoverGapIsRecoveredFromAScriptedStall` (±150 ms vs scripted truth) |
| Error causes never swallowed | `firstErrorCauseIsSurfacedNotSwallowed` |
| Warmup outside every statistic | `warmupSamplesStayOutOfEveryStatistic` |

---

## 2. Where the numbers land — and how they become analysis ✅

```
                    loadgen (or laptop for dev runs)
 WorkloadEngine.Result ──► CsvResultsWriter ──► <root>/<system>/<scenario>/size<N>[/c<pct>]/<runId>/
                                                 ├─ throughput.csv   t,ops — EVERY second, zeros kept
                                                 │                   (a zero second is stall evidence)
                                                 ├─ latency.csv      avg(true mean)/p50/p95/p99/p99.9/max
                                                 ├─ latency.hlog     FULL HdrHistogram (HistogramLogWriter
                                                 │                   v1.3) — the POOLING input: per-run
                                                 │                   histograms are MERGED, percentiles
                                                 │                   are never averaged (methodology §3)
                                                 ├─ manifest.json    v2: params, environment(local|compose|hetzner),
                                                 │                   image digest, harness_version,
                                                 │                   config_hash (12-hex SHA-256 over every
                                                 │                   cell-defining input), error_rate,
                                                 │                   fault_injected_at_ms, failover_ms,
                                                 │                   honest status
                                                 ├─ metrics/*.csv ✅ PrometheusExporter (P4.2): query_range
                                                 │                   over export_queries.txt, ±15 s pad
                                                 └─ validity.json ✅ ValidityChecker (M5.5, hardened
                                                                     2026-07-21): 13 gates, per-system
                                                                     fault witnesses, empty-series-fails
                                                                     meta-rule; RemoteRunner calls
                                                                     check(runDir) after every run
 collect.sh → laptop (SHA256SUMS + manifest count; verify.sh BEFORE destroy) →
 analyse.py ✅ (pooled histograms, order-statistic CIs, Cliff's δ, Mann–Whitney
 + Holm for the E4 pair only, ECDFs, validity filtering) → 5 figures
```

Reliability chain: the manifest makes each cell individually reproducible
(same config_hash ⇒ same experiment); `environment=local` runs are never
thesis data; the hlog makes distribution pooling possible instead of the
percentile-averaging most reports get wrong; validity gates reject rather
than average-in broken runs (no silent outlier removal, ever).

---

## 3. Topologies — what the harness drives (updated 2026-07-21, true to code)

### 3a. LOCAL — Docker dev substrate ✅ (functional evidence ONLY, never thesis data)

```
┌──────────────────────────────── laptop ────────────────────────────────────┐
│  mvn21 clean verify (204 tests)          java -jar … local-run (etcd only) │
│        │                                        │                          │
│        ▼                                        ▼                          │
│  LocalDockerProvider (Testcontainers): digest-pinned images, one Docker    │
│  network per cluster, thesis-* names, parallel start, Ryuk teardown        │
│   ├─ etcd 1|3      /health quorum gate            (P0.2, jetcd driver)     │
│   ├─ KRaft 1       testcontainers kafka module    (P2.2)                   │
│   ├─ CometBFT 1    kvstore, max_subscription 2000 (P2.3)                   │
│   └─ Paxi 3        committed-probe-write gate     (P2.4, paxi:6823d0b)     │
│  FORMATION TESTS (execution-proof BEFORE each remote golden):              │
│   KRaft×3 · Kafka+ZK×3 colocated · CometBFT×4 · HotStuff×4 (static-IP      │
│   subnet 172.29.5.0/24, upstream client) · KafkaJmxAgentTest (real broker  │
│   + pinned jmx agent 1.0.1 + repo rules → :7071 serves the 2 JMX names)    │
│  Goldens: RecordingSshExecutor records every remote command verbatim —     │
│  src/test/resources/goldens/*.txt = the G2 human-review artifact           │
└────────────────────────────────────────────────────────────────────────────┘
```

### 3b. CAMPAIGN — Hetzner VMs ✅ code+golden-verified · ⛔ NOT yet applied (G2/canary gate)

```
 LAPTOP: terraform apply/destroy · docker save|ssh load (paxi, hotstuff)
         · rsync results · scripts/collect.sh          — never measures
────────────────────────────────────────────────────────────────────────────
 Hetzner private net 10.0.0.0/24 · spread placement · public FW: SSH only
┌─ loadgen .20 (ccx13, D11) ────────────────────────────────────────────────┐
│ harness uber-jar: remote-run / campaign-run (MatrixRunner: seeded shuffle,│
│ manifest-resume, failure-continues)                                       │
│  ├─ SshjExecutor (pooled, 30 s bound) ──ssh──► every node                 │
│  ├─ WorkloadEngine ──driver──► leader/entry endpoints (measurement path)  │
│  ├─ SshFaultInjector: docker kill · netem on RESOLVED iface · pairwise    │
│  │   iptables DROP (loadgen→leader path SURVIVES) · host stress-ng;       │
│  │   heal LIFO in finally; mark = injection COMPLETE (F47)                │
│  ├─ HotStuff exception: upstream client container HERE is the loadgen;   │
│  │   RemoteLogs (chunked dd|base64) → HotStuffLogAnalyzer → summary.txt  │
│  └─ results/<sys>/<scen>/size<N>[/c<pct>]/<runId>/ (+ validity.json when │
│      M5.4 wires ValidityChecker.check per run)                           │
└───────────────────────────────────────────────────────────────────────────┘
┌─ node1..N .11+ (ccx13; BFT phase ccx23) — ONE SUT container per VM ───────┐
│ RemoteSshProvider (per-system branch, golden-matched verbatim):           │
│  pre-clean sweeps thesis-* on ALL nodes (F29) → image/jar gates (F33/F46) │
│  → --network host start with REAL private IPs → readiness gates           │
│  etcd     :2379 client │:2380 peer │:2381 metrics        (F46)            │
│  KRaft    :9092 client │:9093 ctrl │:7071 JMX agent      (F46/P4.3)       │
│  Kafka+ZK :9092 broker + thesis-zk :2181/:2888/:3888/:7000 ZK metrics     │
│  CometBFT :26657 RPC   │:26656 p2p │:26660 metrics       (F46)            │
│  Paxi     :8080 http   │:1735 tcp  │ (no server metrics — documented)     │
│  HotStuff :26000 cons  │:26001 tx  │:26002 mempool (no metrics — logs)    │
│  every VM: node_exporter :9100 (cloud-init) · chrony · stress-ng ·        │
│            /opt/thesis/jmx_prometheus_javaagent.jar (pinned download)     │
└───────────────────────────────────────────────────────────────────────────┘
┌─ obs .21 (cpx21) ─────────────────────────────────────────────────────────┐
│ Prometheus (5 s scrape: :9100 all VMs · :2381 · :7071 · :7000 · :26660 ·  │
│ harness :9400 when M5.3 lands) + Grafana dashboards-as-code;              │
│ M5.4 exporter reads query_range → per-run metrics/*.csv; TSDB snapshot    │
│ collected pre-destroy (offline replay: observability/offline/)            │
└───────────────────────────────────────────────────────────────────────────┘
 Phases (one main.tf): A 3×ccx13 CFT · B 7×ccx13 D8 · C 4×ccx23 BFT —
 one system at a time, serial blocks; destroy between phases.
```

The local→campaign deltas the goldens encode (why laptop faults would be
WRONG on the servers): --network host means native ports on real private
IPs, no mapped ports; netem shapes the iface RESOLVED from `ip -o route
get <peer>` (Hetzner's public/private NICs differ — a wrong iface is a
silent no-op fault); partitions are pairwise node-IP DROP rules, never a
subnet block, so the loadgen→leader path (the measurement itself) survives;
inter-node RTT moves from loopback-µs to real-NIC 0.2–0.3 ms (D1), so only
cluster numbers are thesis data. The one thing goldens CAN'T prove — real
sudo/tc/iptables/cloud-init behavior — is exactly the P3.4 canary's job.

---

## 4. Per-system: commit path, driver, tests, caveats

Every system gets the same schedule, the same K=1000 keyId stream, the same
window semantics, the same results contract. What differs — and what each
diagram shows — is **what must happen inside the system before the driver's
stage completes**.

### 4.1 etcd (Raft) — ✅ production driver (P2.1 + F18)

```
 TOPOLOGY (size 3)          COMMIT PATH (one write)
 ┌──────┐ peers ┌──────┐    client ──put──► LEADER
 │etcd1 │◄─────►│etcd2 │                      │ append to own log + WAL fsync
 └──┬───┘ :2380 └──┬───┘                      ├─ AppendEntries ─► follower A ─ fsync ─┐
    │   ┌──────┐   │                          └─ AppendEntries ─► follower B ─ fsync ─┤
    └──►│etcd3 │◄──┘                          majority (2/3) persisted ──► commit     │
        └──────┘                              apply to KV store ──► RESPONSE ◄────────┘
 clients :2379              write() completes = Raft-committed AND applied
```

- **Driver**: `EtcdDriver` — jetcd native async gRPC `put`, 5 s per-op
  deadline (`orTimeout`); `EtcdHttpDriver` (v3 JSON gateway, pure JDK) is
  the fallback and the same-cluster cross-check — both write the SAME keys
  (`bench/k<id>`, pinned identical by test).
- **Leader detection**: every endpoint's maintenance status; the member
  whose own id equals the leader id it reports; endpoint order = node order.
  Cross-validated against the independent HTTP stack (two client stacks
  agreeing — not circular).
- **Tested**: committed gRPC write; leader kill → NEW leader ≤30 s and
  writes keep committing on 2/3; kill 2/3 → writes FAIL within the deadline
  (never fabricate, never hang); zero leftover containers.
- **Reliable because**: response ⇒ majority-fsynced Raft commit (the PUT
  carries raft_term); one keyspace across both drivers enables G3
  cross-checking; election visible in `etcd_server_leader_changes_seen_total`
  (validity gate 3 corroboration).

### 4.2 KRaft (Kafka, combined controller+broker) — ✅ driver (P2.2), single-node substrate

```
 CONTROL PLANE (KRaft quorum)          DATA PLANE (what we measure)
 ┌────────────────────────────┐        producer ──record(key,value)──► partition LEADER
 │ controller quorum: Raft    │                                          │ append to local log
 │ (metadata, leader election)│        follower brokers FETCH (pull) ◄───┤
 │ replaces ZooKeeper —       │        ISR replica A appended ───────────┤
 │ same nodes, combined mode  │        ISR replica B appended ───────────┤
 └────────────────────────────┘        high-watermark advances past offset
                                       (acks=all + min.insync.replicas=2:
                                        ≥2 of 3 ISR have the record)
                                       ──► send CALLBACK fires = commit
```

- **Driver**: `KafkaDriver` — real kafka-clients producer, `acks=all`,
  commit timed in the send callback; `delivery.timeout.ms=6000` (F18, CR-18);
  metadata warmed at `connect()` so `send()` never blocks the issue loop.
  Key = UTF-8 integer string → murmur2 → same keyId, same partition —
  contention deterministic. Topic `bench`, 6 partitions (the retired
  probe's shape, kept for comparability), RF=cluster size, min.insync=2
  when RF=3.
- **Leader**: partition-0 leader mapped to node index by advertised
  host:port; an unmappable leader THROWS (never kill the wrong node).
  P3.3 must preregister which leader "leader_kill" means on a 3-broker
  cluster (partition leaders spread).
- **Tested**: committed write; leader detection; dead broker → write fails
  <8 s asynchronously (send() does not block — cached metadata). G1 flaw-B
  regression: saturation within the order-of-magnitude band of
  `kafka-producer-perf-test` on the same broker (measured 0.95x final run;
  the symmetric 15% comparison is M6.1's, on the cluster).
- **Caveats**: durability is replication-first (OS-level flush policy, not
  per-record fsync) — part of D6's documented asymmetry discussion; local
  substrate is single-node (multi-broker KRaft lands with the campaign
  provider).

### 4.3 Kafka + ZooKeeper (ZAB) — 🔶 substrate (D10), driver ✅ (same KafkaDriver)

```
 THE F6 COMPARISON: same 3 VMs, same data plane — only the coordination
 machinery differs.                     ┌──────────── VM i ────────────┐
 KRaft:    controller quorum in-process │  broker container            │
 Kafka+ZK: ZK ensemble colocated (D10)  │  zk container (ZAB, :7000)   │
                                        └──────────────────────────────┘
 DATA PLANE: identical to 4.2 (ISR replication, acks=all)
 CONTROL PLANE: controller elected via ZK ephemeral node (session timeout
 ~18 s dominates failover); metadata in ZK, ZAB-replicated:
   leader proposes ─► quorum ACK ─► COMMIT broadcast (primary-backup ZAB)
```

- **Why colocated**: ZK on separate VMs would give Kafka+ZK more hardware
  than KRaft and un-mirror the comparison; the symmetric contention is
  stated in the figure caption (D10).
- **Measured difference vs KRaft (expected, preregistered)**: failover
  dominated by ZK session timeout vs KRaft's Raft election; ZAB commit path
  visible via ZK's :7000 Prometheus metrics (names verified at P4.3).
- **Driver**: the SAME `KafkaDriver` (constructor takes KAFKA_ZK) — the
  data path is identical by design; that identity IS the point of F6.

### 4.4 CometBFT / Tendermint — ✅ driver + single-node substrate (P2.3)

```
 TOPOLOGY: 4 validators (n=3f+1, f=1)   COMMIT PATH (one height, happy path)
                                        proposer(round-robin, known in advance)
 client ──broadcast_tx_commit──► node    │ PROPOSE block (batches mempool txs)
        (returns only on block           ├─► PREVOTE   — wait >2/3 validators
         inclusion + DeliverTx)          ├─► PRECOMMIT — wait >2/3 validators
                                         └─► COMMIT: block finalized, txs applied
 latency = mempool wait + BLOCK INTERVAL (~1 s) + 3 voting phases
                          ^^^^^^^^^^^^^^ structurally inside every sample —
                          compared in absolute terms ONLY with that caveat
```

- **Driver**: pooled async `broadcast_tx_commit` (java.net.http), 5 s
  bounded completion. Probed facts encoded (v0.38.17): HTTP 200 ≠ commit —
  success = no JSON-RPC error AND check_tx.code==0 AND tx_result.code==0;
  txs carry an ASCII-hex nonce (mempool rejects duplicate bytes; kvstore's
  CheckTx demands exactly-two-'='-parts); the provider raises
  `rpc.max_subscription_clients` 100→2000 (each concurrent caller holds a
  subscription — measured 99/250 at the default). **Flaw-A acceptance
  green: 602 tx/s sustained (100× the retired 6-thread probe's ~6 tx/s
  ceiling), p50 = 1.09 s ≈ the block interval.**
- **Reliable because**: a completed stage ⇒ ≥2/3 precommits ⇒ full BFT
  cycle for that tx (codes checked, never just HTTP status);
  height/rounds/block-interval scraped at :26660 corroborate faults
  (round jumps on proposer kill).
- **Caveats**: O(n²) message complexity (vote gossip) — the preregistered
  expectation vs HotStuff's O(n); block-interval wait dominates latency.

### 4.5 Paxos (Paxi) — ✅ driver + leader detection (P2.4b), local 3-node substrate (P2.4a)

```
 TOPOLOGY: 3 replicas (Paxi framework)  COMMIT PATH (stable leader)
 client ──HTTP PUT /<intKey>──► paxi1    │ (Phase 1 ran ONCE at election)
                                         ├─ Phase 2a ACCEPT ─► replica B ─┐
   if paxi1 not leader: forwards         └─ Phase 2a ACCEPT ─► replica C ─┤
   internally (hop inside the sample,    majority (incl. self) accepted ──┤
   documented)                           ──► commit ──► HTTP 200 ◄────────┘
 write() completes = majority-quorum committed (IN-MEMORY store — D6)
```

- **Driver**: `PaxiDriver` — pooled async java.net.http, integer key in the
  URL path (Paxi Atoi-parses it; the typed int contract exists because a
  byte-blob key would have failed every op). F24 pinned by test: PAXOS
  writes pin to ONE endpoint (single client entry; forwarding internal —
  in practice the provider's probe-write gate elects node 0, so the entry
  IS the leader); the endpoint list stays node-ordered for index identity.
- **Leader detection**: the `Ballot` response header of a committed write
  (F22: paxi has no `/state`; format `"<n>.<zone>.<node>"`, ID part = the
  leader — authoritative from ANY entry because a forwarding follower
  relays the leader's reply). Fail-loud on multi-zone/malformed ballots.
- **Tested**: 4 unit contracts (ballot parsing incl. fail-loud shapes,
  endpoint strategy) + acceptance vs real Docker (paxi:6823d0b built from
  pinned source): committed write; leader corroborated through an
  independent stack AND entry; follower-kill → commits continue on 2/3.
  Paxi's own benchmarker returns at G3 as the cross-validation oracle (D4).
- **Fault caveat (F26, source-verified; mechanism re-read 2026-12-13 at
  paxi 6823d0b)**: stock paxi has NO failure detector and no timers. What a
  leader kill does depends on the client's entry node:
  - entry = a **follower** (the F26 wedge): the follower keeps forwarding
    to the dead leader. The send error is only logged (`transport.go:105-116`)
    and the HTTP handler waits for the reply with no timeout
    (`http.go:99-101`, `node.go:165-172`). Every write hangs until our 5 s
    client bound and ends INDETERMINATE, with no recovery.
  - entry = the **leader** (today's default: the probe write makes the
    entry node the leader): the kill removes the client's only entry. New
    writes fail at once with a connection refusal (REJECTED, never sent).
    This measures "the only entry is dead", not the wedge.

  So the campaign's Paxos leader_kill runs enter through node 2, a
  follower, and every PUT carries a unique command id, so that concurrent
  forwards cannot share one reply slot in the follower's forward map
  (plan F9(b)). The paxi leader_kill design is preregistered at P3.3
  (adaptive-wedge vs ephemeral_leader vs Crash(t)).
- **Caveats**: in-memory commit — no disk in the path (the Paxi authors
  compared against etcd by DISABLING its persistence; we refuse and
  document instead). Absolute numbers are compared with that asymmetry
  stated every time.

### 4.6 EPaxos (Paxi) — ✅ driver + engine-exercised + D7 sweep (P2.4c)

```
 LEADERLESS: every replica is a command leader for the keys it receives —
 the driver round-robins ALL endpoints (the retired probe's single-endpoint
 traffic could never exercise this).

 FAST PATH (no conflict):                SLOW PATH (conflict detected):
 client ─► replica X                     client ─► replica X
   │ PreAccept ─► fast quorum            │ PreAccept: dependency mismatch
   │ (N=3,f=1 → 2 incl. self)            │ ─► Phase 2 Accept ─► majority
   └─► commit in ONE round trip          └─► commit in TWO round trips
 deps recorded per command; interference = same key touched concurrently

 WHY THE D7 KNOB EXISTS: with c=0 (and the old unique-key bug) EPaxos
 measures identically to Paxos — the fast path never has to arbitrate.
 Routing fraction c to the shared key 0 forces interference ≈ c, so the
 fast→slow degradation (the paper's core trade-off) becomes measurable:
   c ∈ {0, 2%, 10%}  (Paxi paper sweeps c; Charapko '21 to 10%;
                      EPaxos-Revisited controls conflict directly)
```

- **Reliable because**: the realized conflict fraction equals c BY
  CONSTRUCTION (key 0 is excluded from the uniform range — no (1−c)/K
  bias), pinned at 5σ tolerance; same engine, same schedule as Paxos, so
  the EPaxos−Paxos delta isolates the protocol difference.
- **Tested (P2.4c, vs real Docker)**: the engine's round-robin drove all
  three replicas at 150 ops/s with ZERO errors (a non-committing entry
  would surface as ~1/3 errors); the c=10% run committed clean and carried
  its identity end-to-end (`.../size3/c10/...` + manifest
  `conflict_ratio: 0.10` from a run against the real system).
- **Caveats**: same in-memory store as Paxos (D6); result path gains the
  `c<pct>` segment so conflict cells can never collide with baseline;
  local runs are functional evidence only — the fast-vs-slow-path
  performance question is answered on the campaign cluster.

### 4.7 HotStuff (asonnino build) — ✅ SUMMARY parser (P2.5), 🔶 substrate (Phase C)

```
 TOPOLOGY: 4 replicas + rate-limited    CHAINED PIPELINE (one view per block):
 client (the fab benchmark client        view v:   block Bₖ   ─ QC ─┐
 IS the load source; the harness         view v+1: block Bₖ₊₁ ─ QC ─┤ leader rotates
 parses its SUMMARY output)              view v+2: block Bₖ₊₂ ─ QC ─┤ each view;
                                         commit rule: consecutive QC  │ O(n) votes
 paper = 3-chain (PODC'19);              chain finalizes the block ◄──┘ per view
 asonnino build = 2-chain variant        (responsiveness: leader waits for
                                          n−f actual votes, not a timeout)
```

- **Why a boundary, honestly**: no Prometheus metrics, mean-heavy client
  output — the SUMMARY parser (`HotStuffSummary`, P2.5 DONE: strict
  fail-closed parse, missing fields named, duplicate blocks refused,
  fixture verbatim from upstream logs.py) is the only metrics source, so
  per-block SUT logs are collected per P4.5 ("its logs ARE its metrics"),
  and every figure it appears in carries the caveat. The fixture is
  format-derived; re-pin against a real fab.log when Phase C's substrate
  first runs.
- **Config requirement**: tx size MUST be set to 1024 B (the old 512 B
  default breaks the cross-system value-size contract).
- **Caveats**: client caps input rate (saturation = raise `HS_RATE` until
  TPS plateaus); D9 hardware seam — BFT nodes are upsized (ccx23), so
  BFT-vs-CFT comparisons are within-family/directional only.

---

## 5. The gates that make any of this trustworthy

```
 G1 (drivers): Kafka + CometBFT acceptance = the regression tests for the
     two probe flaws that motivated the harness (flaw B: within band of
     perf-test — local order-of-magnitude ✅, 15% at M6.1; flaw A: >300 tx/s).
 G2 (before billing): SSH golden tests HUMAN-reviewed + <€0.10 canary —
     the gate v6 never had.
 G3 (before campaign): harness vs native tools (perf-test, etcd benchmark,
     Paxi benchmarker) on the REAL cluster — ≤15% or explained, deltas
     documented in the thesis.
```
