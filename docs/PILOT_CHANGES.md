# Changes during the pilot

One entry per change of the set-up after the freeze of the predictions
(`docs/PREDICTIONS.md`, commit `6d27db6`, 26 Dec 2026, 00:14). Times are UK time.
**OPEN** means not done or not proved. A closed entry is not rewritten: a
correction gets a date.

The rule of the author (26 Dec, 14:23): no change unless something blocks the
campaign, and every change is reported with its cause. The validity limits, the
15 % band of G3, the goldens and the frozen predictions stay as they are.

| | Change | State |
|---|---|---|
| C1 | Load generator: `m8id.large` → `m8id.2xlarge` | decided 17:44 (D60); effect on AWS **OPEN** |
| C2 | HTTP client of the harness (Paxos, EPaxos) | cause found; change ready, used only if C1 is not enough: **OPEN** |
| C3 | The ladders of etcd, Paxos and EPaxos run again | rules decided 18:11 (D61); ladders **OPEN** |
| C4 | G3 on the new load generator | **OPEN** |

## Timeline of 26 December 2026

Greek time is UK time + 2 h. The machines and all logs use UTC, which is equal
to UK time in winter.

| UK | Greece | Event |
|---|---|---|
| 00:14 | 02:14 | Predictions frozen (`6d27db6`) |
| 00:43 | 02:43 | First deployment fails: AWS has no room for the rack rule (D58) |
| 00:58 | 02:58 | Deployment 1: 9 servers up, after the change of the rack rule |
| 01:06 – 01:44 | 03:06 – 03:44 | Canary: 7 of 7 runs complete |
| 02:07 – 02:17 | 04:07 – 04:17 | G3 round 1: etcd 1.222 (outside 15 %), Paxos 1.124 |
| 02:25 – 02:36 | 04:25 – 04:36 | G3 round 2: etcd 1.194 (outside), Paxos 1.075 |
| 02:41 | 04:41 | Deployment 1 deleted, zero servers proved |
| 13:21 | 15:21 | Decision: keep the G3 band and report the miss (D59) |
| 13:36 | 15:36 | Deployment 2: 9 servers up |
| 13:44 – 13:54 | 15:44 – 15:54 | G3 round 3: etcd 1.257 (outside), Paxos 1.075 |
| 13:58 – 14:47 | 15:58 – 16:47 | First ladder of etcd n = 3: kept up to 18190, its top step |
| 14:23 | 16:23 | Decision: run the plan as it is; no change unless it blocks the campaign |
| 14:47 – 15:36 | 16:47 – 17:36 | First ladder of Paxos n = 3: kept up to 9095, its top step; load generator at 76 % |
| 15:36 – 16:25 | 17:36 – 18:25 | First ladder of EPaxos n = 3: 5821; load generator at 100 % at 7276 |
| 16:25 – 17:08 | 18:25 – 19:08 | Ladder of CometBFT n = 4: 745 |
| 17:16 – 17:18 | 19:16 – 19:18 | etcd at 22737: the harness runs out of memory and ends |
| 17:35 | 19:35 | Ladder of CometBFT n = 7 starts |
| 17:44 | 19:44 | Decision: a larger load generator (D60) |
| 18:11 | 20:11 | Decision: which ladder counts, and the addendum to the predictions (D61) |
| 18:23 | 20:23 | Ladder of CometBFT n = 7 ends: kept up to 931 |
| 18:31 | 20:31 | Deployment 2 deleted, zero servers proved |

## Decisions of the author after the freeze

| UK time, 26 Dec | Decision | Why | Record | Place in the thesis |
|---|---|---|---|---|
| 13:21 | G3 for etcd is outside the 15 % band: keep the band, report the miss, record the send delay in every run | three rounds measured it (1.222, 1.194, 1.257); part of it is the open-loop schedule | D59 | Ch. 5, the pilot; Ch. 6, calibration |
| 14:23 | Run the plan as it is, whatever the last G3 round says. No change unless something blocks the campaign. Every change and its cause is reported | results must not steer the set-up | D59 and the rule above | Ch. 5, the pilot; threats to validity |
| 17:44 | A larger load generator, to be proved on AWS before it is used | the first ladders measured the load generator, not etcd, Paxos and EPaxos | D60, C1 | Ch. 5, testbed and pilot; threats to validity |
| 18:11 | Which ladder counts, and a dated addendum to the predictions | decided before the new numbers exist | D61, C3 | Ch. 5, pilot rules; Ch. 6, both sets of ladders |

Earlier changes after the freeze, before the first ladder step (13:58): D58
(placement of nodes 5 to 7), D35 (stricter clock check) and D59 (every run
records its send delay; two metric exports fixed). They are in
`docs/PROJECT_STATE.md` §4.

---

## C1. A larger load generator

**What we saw.** First ladders, load generator with 2 vCPUs and 8 GB. "CPU" is
the peak of `loadgen_cpu`, the value that the check reads (limit 70 %).

| Ladder | Highest qualifying step | CPU | Next step | CPU | Nodes at the next step |
|---|---|---|---|---|---|
| etcd n = 3 | 18190 | 43.6 % | 22737: harness died, `OutOfMemoryError` | 90 to 100 % (1) | 1 to 9 % (1) |
| Paxos n = 3 | 9095 (run not valid: CPU) | 76.2 % | none ran | – | – |
| EPaxos n = 3 | 5821 (p99 577 ms) | 44.8 % | 7276: failed | 100 % | 50 to 69 %, then about 2 % |
| CometBFT n = 4 | 745 (p99 1858 ms) | 9.7 % | 931: failed | 12.9 % | 40 to 65 % |
| CometBFT n = 7 | 931 (p99 1949 ms) | 12 % | 1164: failed | 17.7 % | 40 to 66 % |

(1) Read in Prometheus. The snapshot in `pilot-step-e3-cmt7` covers 13:38 to
18:29 UK, so it holds this moment.

Archives: `~/thesis-archives/pilot-step/2026-12-26T171419Z`,
`~/thesis-archives/pilot-step-e3-cmt7/2026-12-26T182934Z`,
`~/thesis-archives/etcd-ext-oom-2026-12-26`.

**Cause.**
- *Proved:* the CPU of the load generator was over its limit at these steps of
  Paxos and EPaxos, and the harness ran out of heap at etcd 22737. So these
  steps do not show the limit of the system.
- *Proved:* CometBFT n = 4 stopped by itself. The first rejected write of 931
  says "mempool is full" (5,000 transactions), and the chain went from about 15
  to about 4 blocks per 20 s.
- *Inferred:* that etcd, Paxos and EPaxos can do more. EPaxos may stop near the
  same rate: its writes in flight grew before its nodes went idle.
- *Not known:* why the CPU climbs during a Paxi run at a constant rate (C2).

**What changed.** Load generator with 8 vCPUs and 32 GB (`w/loadgen`,
`ad4173c`). The consensus nodes, the jar, the load model and all limits stay.
Two things change with the machine, without a change of code:
- the Java heap limit, a quarter of the memory: about 2 → about 8 GB;
- the threads that complete HTTP requests: `Main` sets 2 on a machine with at
  most 2 CPUs. With 8 CPUs, Java's own default applies (7).

The number of local ports does not change (Linux default: 28,232 per target).

**Repeated:** the ladders of etcd, Paxos and EPaxos (C3), G3 (C4).
**Kept:** CometBFT n = 4 and n = 7: the load generator stayed under 20 % CPU in
both ladders. The canary stays as a test of the chain.
**Not affected:** the 9 baseline runs. They had not run yet.

**Predictions touched.** None is edited.
- H-CFT-4: a higher r_max of etcd at n = 3 makes a fall easier to show. With
  the first machine, r_max at n = 3 did not exist (the ladder never ended).
- H-CFT-5: the shared rate of E4 is 75 % of the smaller r_max, so it can change.
- H-CFT-1, H-CFT-2, H-CFT-3, H-BFT-1: their rates are shares of r_max, so the
  absolute rates can change. The rules do not.
- H-BFT-2, H-BFT-3: their r_max and rates do not change.

**To watch.**
- The CPU check reads the mean of all vCPUs. One busy thread is 50 % of 2 vCPUs
  and 12.5 % of 8. So on the new machine a low value does not prove that the
  client is not the limit. For the step above each r_max, note also the busiest
  core (Prometheus), the send delay p99 (manifest) and the CPU of the nodes.
- E5, Paxos leader kill, at 50 % of r_max: about 5 s of writes hang, each on its
  own connection. From an r_max of 11369 these are 28,420 writes, more than the
  local ports. Then "no commit" can come from the client and not from Paxos
  (H-CFT-1 (b), all 3 trials needed). *Computed, not measured.* The Paxos kill
  of the baselines, at the new rate, shows it: read `first_cause_rejected`.

### Acceptance test: **OPEN**

Script: `~/thesis-archives/acceptance/accept.py`, sha256
`0e711353d22098a21b65db6dbbe03063f0f214c540004fb8e40941cb7898b2d1`, written
before any run on the new machine. It also prints the open connections, the
writes in flight and the median, without a limit. Same jar as the first ladders (`d3dec62f…`).

| Limit | etcd 22737 | Paxos 9095 | EPaxos 7276 |
|---|---|---|---|
| Mean CPU, peak < 70 % | | | |
| Busiest core < 90 % | | | |
| CPU, last 30 s ≤ 1.25 × first 30 s | | | |
| Send delay p99 < 1 ms | | | |

One Paxos leader kill at 4548 writes/s (50 % of 9095) runs too. It passes if the
run is valid by the harness's own checks and no write lacked a local port.

Result: ______  Date: ______  If one step fails, no ladder starts before the
cause is known.

---

## C2. The HTTP client of the harness: **OPEN**

**What we saw.** At a constant rate, the CPU of the load generator climbs during
a run of Paxos (9095: 38 → 76 %) and EPaxos (7276: 47 → 100 %). In etcd at 18190
it stays flat. The failed EPaxos steps end with "Cannot assign requested
address": no local port was left.
In the same runs the open connections of the load generator climb too
(Prometheus, `node_sockstat_TCP_alloc`, start to end of the run):

| Run | Open connections | CPU |
|---|---|---|
| etcd 18190 | 20 to 21 | flat, about 40 % |
| Paxos 5821 | 90 to 665 | 28 to 37 % |
| Paxos 9095 | 121 to 1,943 | 46 to 77 % |
| EPaxos 7276 | 124 to 66,127 | 38 to 100 % |

**Cause.**
- *Proved on the laptop:* the HTTP client of Java 21 keeps every connection that
  a short stall opened, and for each request it walks the list of all idle ones,
  under one lock. 87 % of the Java samples after a stall were in these two
  methods. With only these two methods patched, the CPU stayed at 48 to 57 %
  instead of 80 %, with as many connections.
- *Inferred for AWS:* connections and CPU rise together there. No profile was
  taken there.
- *Not known:* what starts the first stall on AWS.

**It can also slow the writes while the CPU check passes.** Laptop, client on 4
CPUs with 8 GB of heap, stub server, one stall, one run per case:

| Rate, stall | Client | Median | CPU at the end |
|---|---|---|---|
| 5821, 1 s | as in the pilot | 3.5 ms | 42 % |
| 5821, 1 s | 16 clients | 0.88 ms | 24 % |
| 7276, 1.5 s | as in the pilot | 726 ms | 49 % |
| 7276, 1.5 s | 16 clients | 0.91 ms | 41 % |

**After a leader kill** (4548 writes/s, a server that never answers again), 16
clients alone are not enough: CPU 99 %, 5,505 writes without a local port. With
two kernel settings on the load generator as well
(`net.ipv4.ip_local_port_range = 1024 65535`, `net.ipv4.tcp_tw_reuse = 1`) the
CPU peaked at 62 %, and no write lacked a port.

**Change that is ready, not merged:** `PaxiDriver` takes turns over 16 HTTP
clients (`w/paxi-client`, test first). The driver of CometBFT does not change.
It goes in only if the acceptance test of C1 fails for Paxos or EPaxos, and then
every ladder and run of both systems uses it.

**Before it is accepted.** The harness runs all systems in one JVM, and CometBFT
uses the same Java HTTP client. A setting of the whole JVM (for example
`jdk.httpclient.connectionPoolSize`) therefore changes the client of CometBFT
too. Its ladders would then come from another client than its campaign runs.
Chapter 5 says that a changed CometBFT driver repeats these ladders. The frozen
H-BFT-2 says that the pilot measures r_max once per size. So, in this order:
1. If the acceptance test of C1 passes without the fix, do not add it.
2. If the fix is needed, show that CometBFT does not change: the limit must be
   above its largest window (4 × 899 = 3,596 at n = 4, 7 × 899 = 6,293 at n = 7).
3. If that is not possible, repeat both CometBFT ladders and say so in an
   addendum. The author decides.

---

## C3. Which ladder counts: decided by the author, 26 Dec, 18:11 (D61)

Decided before the first repeated step. Rule:
1. A ladder is repeated if the CPU of the load generator passed 70 % at its
   highest qualifying step or at the next one. The same rule for all systems.
2. A repeated ladder replaces the first one, also when its r_max is lower. No
   step of the first ladder sets r_max, `next_rate` or a window.
3. The repeated ladder has the same steps as the first, from the first step.
4. All sizes of one system use one load generator and one jar.
5. Chapter 6 gives the first ladders beside the new ones.
6. If a new ladder also ends with the CPU over 70 %, its r_max is a lower bound
   and the text says so. For H-CFT-4, such a bound at n = 3 can only hide a
   fall. At n = 7 it could show a fall that is not there.

**Procedure.** `step_test.py rates` joins all trees that it gets, and a step
that failed once counts as failed. Tested on 26 Dec with the real first tree and
a made-up EPaxos ladder with r_max 7276:

| Trees given to `rates` | EPaxos r_max | Window | Message |
|---|---|---|---|
| new trees + `<first tree>/results` | 5821 (old) | 6724 (old) | a warning only |
| new trees + `<first tree>/results/tendermint` | 7276 (new) | 437 (new) | none |

So give only the `tendermint` folder of the first tree. `docs/CAMPAIGN_RUNBOOK.md`
§8 says "give both trees": that is right for an extension, not for a repeat.

| Ladder | First r_max | New r_max | Load generator at the last two steps |
|---|---|---|---|
| etcd n = 3 | at least 18190 | | |
| Paxos n = 3 | at least 9095 | | |
| EPaxos n = 3 | 5821 | | |

---

## C4. G3, harness against the native tools: **OPEN**

Rounds 1 to 3 ran at 225 ops/s with the first load generator, on both sides of
the comparison. They stay in the report, for that machine: etcd 1.222, 1.194 and
1.257, Paxos 1.124, 1.075 and 1.075 (harness / native median). They do not say
what the harness adds on the new one. H-CFT-2 (b) divides by the gap between
etcd and Paxos, so this value is needed for the machine and the jar of the
campaign: one round at 225 ops/s and the round at 75 % of the r_max of etcd (D59).

| Round | Load generator | Rate | etcd | Paxos |
|---|---|---|---|---|
| 4 | `m8id.2xlarge` | 225 | | |
| 5 | `m8id.2xlarge` | 75 % of r_max of etcd | | |

---

## What the archive does not record

No archive file names the type of the load generator. `inventory.env` has only
`CONSENSUS_NODE_TYPE`, `node_facts.tsv` only the nodes, and the manifest
nothing. Until the code records it, save by hand at every collection, in
`provenance/`: the output of `lscpu` and `free -m` on the load generator, and
its instance type.

## Text to change when C1 is accepted

`docs/DATA_ANALYSIS_METHODOLOGY.md` §1 ("an m8id.large load generator") and §7
("generous heap": the first machine had about 2 GB and died);
`docs/PROJECT_STATE.md` (D60; D21 and D54 name the old type);
`docs/CAMPAIGN_RUNBOOK.md` §2 (type, price) and §8 (C3); the price of 1.238 USD
in `EXECUTION_AND_COST_MODEL.md`, `FIRST_MANUAL_DEPLOY.md`, `LOCAL_TESTING.md`,
`MONITORING_GUIDE.md`, `NEXT_SESSION.md` and `REPLICATE.md`.

## Addendum to `docs/PREDICTIONS.md`

Added at the end of that file on 26 Dec, 18:11, with the yes of the author,
before the first repeated step. No frozen line changed.
