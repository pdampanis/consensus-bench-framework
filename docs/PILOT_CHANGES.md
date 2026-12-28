# Changes during the pilot

**In short** (27 Dec 2026). The rule was: no change unless something blocks the campaign.

- **Load generator:** from 2 to 8 vCPUs. The first one reached its own limit before etcd, Paxos and
  EPaxos did (C1). Its HTTP client and its ports changed too (C2, C5).
- **Ladders:** these three systems repeated their steps. Only the new r_max values count (C3).
- **Paxos kills:** at 12.5 % of r_max, not 50 %. At 50 and 25 % a Paxi node ran out of memory and the
  runs were not valid (C6).
- **Nine extra etcd runs:** a look at a higher rate. They set no r_max and gave no answer about
  the cluster size (C7).
- **Not changed:** the predictions and their thresholds, the limits of the checks, the 279 runs of the
  plan.

One entry per change of the set-up after the freeze of the predictions
(`docs/PREDICTIONS.md`, commit `6d27db6`, 26 Dec 2026, 00:14). Times are UK time.
**OPEN** means not done or not proved. A closed entry is not rewritten: a
correction gets a date.

The rule of the author (26 Dec, 14:23): no change unless something blocks the
campaign, and every change is reported with its cause. The validity limits, the
15 % band of G3, the goldens and the frozen predictions stay as they are.

| | Change | State |
|---|---|---|
| C1 | Load generator: `m8id.large` → `m8id.2xlarge` | decided 17:44 (D60); in use since 18:32; accepted with C2 (test 2) |
| C2 | HTTP client of the harness (Paxos, EPaxos): 16 clients | in `main`; works on AWS (test 2) |
| C3 | The ladders of etcd, Paxos and EPaxos run again | rules decided 18:11 (D61); ladders done 27 Dec, 01:24 |
| C4 | G3 on the new load generator | Paxos outside 15 %, cause found in the client, reported, nothing changed (D64) |
| C5 | More local ports on the load generator, freed after 1 s | works on AWS (leader kills of test 3) |
| C6 | Memory of the Paxi nodes | found; the Paxos leader kill runs at 1137 writes/s (D62) |
| C7 | etcd reaches its storage limit before its speed limit | found, nothing changed; 9 extra short runs (D63): 5 hold, 4 fail, no statement about the size |
| C8 | The limits of the checks and the warm-up after the nine baselines | all nine valid, nothing changed (D65) |
| C9 | The self-delete switch of the servers | proved, both parts |

## Timeline of 26 December 2026

Greek time is UK time + 2 h. The machines and all logs use UTC, which is equal
to UK time in winter.

| UK | Greece | Event |
|---|---|---|
| 00:14 | 02:14 | Predictions frozen (`6d27db6`) |
| 00:43 – 00:54 | 02:43 – 02:54 | The first three attempts to deploy fail: AWS has no room for the rack rule (D58) |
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
| 18:32 | 20:32 | Deployment 3: 9 servers up, with the larger load generator |
| 18:41 – 19:02 | 20:41 – 21:02 | Acceptance test 1, jar of the first ladders: etcd passes, Paxos fails at 11369, EPaxos at 7276 |
| 19:02 – 19:06 | 21:02 – 21:06 | Acceptance test 1, Paxos leader kill at 4548: not valid |
| 19:19 – 19:41 | 21:19 – 21:41 | Acceptance test 2, with C2 and C5: passes at the three named speeds |
| 19:41 – 20:01 | 21:41 – 22:01 | Acceptance test 2, Paxos leader kill at 4548 and at 2274: both not valid |
| 20:05 | 22:05 | The ladders of etcd, Paxos and EPaxos start again |
| 20:09 | 22:09 | `tcp_fin_timeout = 1` on the load generator (C5), during the etcd step at 1250 |
| 20:20 | 22:20 | Author decides the rule for the speed of the Paxos leader kill (D62, see C6) |
| 21:08 | 23:08 | etcd n = 3 ladder done |
| 22:22 | 00:22 | Paxos n = 3 ladder done |
| 23:14 | 01:14 | EPaxos n = 3 ladder done |
| 00:18 | 02:18 | etcd n = 5 ladder done (27 Dec) |
| 01:24 | 03:24 | etcd n = 7 ladder done, all repeated ladders done (27 Dec) |
| 01:25 – 01:53 | 03:25 – 03:53 | Test 3, Paxos leader kill at 4548, 2274 and 1137: only 1137 is valid, so D62 applies |
| 01:57 – 02:25 | 03:57 – 04:25 | G3 rounds 4 to 6: etcd within 15 % at 21316, outside at 225; Paxos outside at both |
| 02:02 | 04:02 | The author adds 9 short etcd runs (D63); they start at 02:25 |
| 02:25 – 02:52 | 04:25 – 04:52 | The 9 short etcd runs: 5 hold, 4 fail; no statement about the size (C7) |
| 02:54 – 03:34 | 04:54 – 05:34 | The nine pilot baselines: all valid (C8). The runs of the pilot are finished |
| 03:44 – 04:01 | 05:44 – 06:01 | The pilot nodes delete themselves at a deadline moved forward: both parts of the switch work (C9) |
| 04:02:16 | 06:02:16 | All pilot servers deleted, ZERO left |
| 04:02:56 | 06:02:56 | The nine servers of the campaign are up (same types, zone and versions; the nodes end by 28 Dec, 16:02 UK) |
| 04:12:17 | 06:12:17 | **The campaign starts:** 279 runs, seed 20261228, 66 of 66 checks passed |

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
- E5, Paxos leader kill, at 50 % of r_max: about 6 s of writes hang, each on its
  own connection. The request ends only after 6 s, so from an r_max of about
  9410 these are more than the 28,232 local ports. Then "no commit" can come from the client and not from Paxos
  (H-CFT-1 (b), all 3 trials needed). Test 1 below measured it; see C5.

### Acceptance test: passed in test 2

Script: `~/thesis-archives/acceptance/accept.py`, sha256
`0e711353d22098a21b65db6dbbe03063f0f214c540004fb8e40941cb7898b2d1`, written
before any run on the new machine. It also prints the open connections, the
writes in flight and the median, without a limit. Same jar as the first ladders (`d3dec62f…`).

**Test 1, 26 Dec, 18:41 to 19:12, larger load generator, jar `d3dec62f…`**
(archives `~/thesis-archives/accept-1/2026-12-26T191217Z` and
`accept-kill-1/2026-12-26T191256Z`):

| Run | Mean CPU, peak | Busiest core | CPU, first / last 30 s | Send delay p99 | Open connections at the end | CPU of the nodes | Result |
|---|---|---|---|---|---|---|---|
| etcd 22737 | 18 % | 27 % | 17 / 18 % | 0.07 ms | 20 | 72 to 87 % | pass |
| etcd 28422 (1) | 20 % | 29 % | 18 / 19 % | 0.07 ms | 20 | 70 to 87 % | pass |
| Paxos 7276 | 21 % | 22 % | 21 / 21 % | 0.08 ms | 1,354 | 72, 22, 20 % | pass |
| Paxos 9095 | 27 % | 27 % | 25 / 26 % | 0.08 ms | 1,533 | 81, 24, 24 % | pass |
| Paxos 11369 (1) | 98 % | 98 % | 57 / 97 % | 67 s | 27,336 at the peak | 39, 7, 6 % | **fail** |
| EPaxos 5821 | – | – | – | – | – | – | did not start: no local port, 1 s after Paxos 11369 |
| EPaxos 7276 | 63 % | 46 % | 24 / 45 % | 0.4 ms | 65,177 | 52, 66, 52 % | **fail** |
| EPaxos 9095 (1) | – | – | – | – | – | – | skipped by the ladder rule |

(1) One step above the named speeds, for information.

The Paxos leader kill at 4548 was not valid: the load generator reached 97 %,
160,368 writes got no local port, and node 2 ran out of memory (C6).

**So:** the larger machine is enough for etcd. For Paxos and EPaxos, C2 and C5
are needed too. In Paxos 11369 the writes in flight jumped to 14,842 while the
load generator was at 35 % and node 1 at 89 %. After that the load generator
went to 97 % and node 1 fell to about 25 %. So the first stall did not come from
the load generator, but it kept the run from recovering.

**Test 2, 26 Dec, 19:19 to 19:41, with C2 and the first two settings of C5, jar
`56715a49…`** (archive `~/thesis-archives/accept-2/2026-12-26T200130Z`):

| Run | Mean CPU, peak | Busiest core | CPU, first / last 30 s | Send delay p99 | Open connections, peak | CPU of the nodes | Result |
|---|---|---|---|---|---|---|---|
| EPaxos 5821 | 18 % | 18 % | 18 / 17 % | 0.08 ms | 3,743 | 49, 59, 50 % | pass |
| EPaxos 7276 | 26 % | 26 % | 23 / 26 % | 0.10 ms | 43,955 | 55, 70, 56 % | pass (2) |
| EPaxos 9095 (1) | 99 % | 99 % | 67 / 97 % | 1.8 ms | 57,649 | 13, 17, 14 % | **fail** |
| Paxos 9095 | 26 % | 26 % | 25 / 26 % | 0.09 ms | 1,670 | 80, 23, 23 % | pass |
| Paxos 11369 (1) | 100 % | 100 % | 57 / 99 % | 0.09 ms | 43,509 | 19, 4, 3 % | **fail** |
| Paxos 14211 (1) | 100 % | 100 % | 100 / 99 % | – | 36,834 | 5 % | **fail** |

(1) Above the named speeds, for information. (2) The load generator passes; the
run itself is `failed`, because EPaxos did not keep up. So 7276 is above the
limit of EPaxos, and not of the load generator. *Later: in the repeated ladder the
same step was valid, so 7276 is at the edge (C3).*

**So:** the load generator is accepted at the three named speeds. At the steps
that fail, the system stalls first, with the load generator at 25 to 32 % CPU.
Then the ports run out and the load generator goes to 100 %. C5 has the cause.

---

## C2. The HTTP client of the harness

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

**What changed.** `PaxiDriver` takes turns over 16 HTTP clients (commit
`4e1211f`; test first: red with 1 connection, green with 16). An independent
review found no error in it. Every ladder and run of Paxos and EPaxos from now
on uses it. The driver of CometBFT does not change: it keeps one client, with
the same weakness, at rates and connection counts where the load generator
stayed under 20 % CPU. Raw output of the laptop tests:
`~/thesis-archives/paxi-client-laptop-2026-12-26`.

**Why not the limit of the JDK itself.** `jdk.httpclient.connectionPoolSize` is
one setting for the whole JVM, and one JVM runs all systems. It would change the
client of CometBFT too, and its ladders would then have to run again.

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

**Result**, 26 Dec 20:05 to 27 Dec 01:24, jar `56715a49…`, 85 steps run, 5 skipped
by the ladder rule. "Next step" is the first step that failed.

| Ladder | First r_max | New r_max | Load generator CPU at r_max / next step | Why the next step failed |
|---|---|---|---|---|
| etcd n = 3 | at least 18190 | 28422 | 20 / 24 % | storage limit after 175 s (C7) |
| etcd n = 5 | not measured | 28422 | 21 / 24 % | storage limit after 175 s (C7) |
| etcd n = 7 | not measured | 28422 | 22 / 25 % | storage limit after 175 s (C7) |
| Paxos n = 3 | at least 9095 | 9095 | 28 / 99 % (a) | the leader stalls after 70 s, then runs out of memory (C6) |
| EPaxos n = 3 | 5821 | 7276 (b) | 27 / 49 % | the nodes stall, then all three run out of memory (C6) |

(a) The stall of Paxos at 11369 starts with the load generator at 33 % and node 1
at 88 %. The load generator passes 70 % only after it. By rule 6 the text still
says: r_max is a lower bound.
*Added on 27 Dec, 18:54: the first stall at 11369 is explained. Paxi writes a debug log of every message, and at this rate
the log needs more than the disk of the leader can take (`campaign/campaign-2026-12/DIARY.md`, event 5).*
(b) At the edge. The same step failed in both acceptance tests, with 82 % and 89 %
of the writes in time. In the ladder it had 100 %. The rule was set before, so
7276 counts. The 100 % cell of the campaign needs 6 valid runs of 8.

---

## C4. G3, harness against the native tools: reported, nothing changed (D64)

Rounds 1 to 3 ran at 225 ops/s with the first load generator, on both sides of
the comparison. They stay in the report, for that machine: etcd 1.222, 1.194 and
1.257, Paxos 1.124, 1.075 and 1.075 (harness / native median). They do not say
what the harness adds on the new one. H-CFT-2 (b) divides by the gap between
etcd and Paxos, so this value is needed for the machine and the jar of the
campaign: one round at 225 ops/s and the round at 75 % of the r_max of etcd (D59).

The second round was planned at 75 % of the r_max of etcd for both. That is 21316,
more than twice the r_max of Paxos, so each system ran at 75 % of its own r_max.
Medians in ms, harness / native, with 8 vCPUs (`m8id.2xlarge`), 27 Dec, 01:57 to 02:25 UK:

| Round | System | Rate | Harness | Native | Difference | Ratio | Within 15 % |
|---|---|---|---|---|---|---|---|
| 4 | etcd | 225 | 1.419 | 1.014 | 0.405 | 1.399 | no |
| 4 | Paxos | 225 | 1.393 | 0.863 | 0.530 | 1.614 | no |
| 5 | etcd | 21316 | 2.121 | 2.041 | 0.080 | 1.039 | yes |
| 6 | Paxos | 6821 | 0.620 | 0.447 | 0.173 | 1.386 | no |

All sides kept their rate. At 225 writes/s the difference is larger than in rounds
1 to 3 (0.05 to 0.22 ms), which had the smaller load generator.

**Cause** (independent review of the raw files, 27 Dec):
- *Proved:* a part is the send delay, 0.03 to 0.10 ms from the planned moment to the
  real send. The harness counts it, the native tool does not.
- *Strong evidence, one round per rate:* the rest arises in the Java client on the
  load generator, and not in the nodes or the network. From round 3 to 4 the fastest
  tenth of the Paxos writes got 0.45 ms slower in the harness, 0.08 ms in the tool.
- *Likely:* the HTTP client of Java hands each write over between threads about four
  times, and each time a sleeping CPU can have to wake up (170 to 210 us from the
  deepest sleep). With more writes the CPUs sleep less, and the difference shrinks.
- *Not the cause at 7276 and 9095:* the 16 HTTP clients (C2). Same machine: 0.631 and
  0.662 ms with the old jar, 0.589 and 0.627 with the new one.
- *Not known:* why the slow end of etcd at 21316 is slower in the harness (p90 / p99
  17.5 / 30.0 ms against 5.6 / 13.0 ms). No verdict uses it.

**What it changes in the results:**

| Result | Effect |
|---|---|
| Throughput, r_max | none: both sides kept every rate |
| CometBFT | none in practice: its median is about 1 s |
| Two cells with the same client (etcd sizes, flush on and off, Paxos against EPaxos) | the difference cancels to a large part |
| Median of Paxos and EPaxos against etcd | Paxos reads about 0.17 ms too high, etcd 0.08 ms |
| H-CFT-2 (b), the share of the flush in the gap | reads about 1.06 times too high: 50 % means 47 % |

**Decision D64** (27 Dec, 04:37 Greek time; review and orchestrator, by the rule of the
author "no changes unless it is blocking"): nothing changes for the campaign. After its last
run and the copy of the data, on the same servers: G3 at the rates of the campaign
(Paxos 2274, 6821, 9095; etcd 7105, 21316, 28422) and a test with the deep sleep of
the load generator switched off. The thesis reports the difference beside the
medians. If the share of H-CFT-2 (b) lands between 47 and 53 %, the text says that
the difference of the client can decide it.
Raw files: `~/thesis-archives/g3/2026-12-27T015716Z`, `…T021101Z`, `…T021800Z`.

---

## C5. The local ports of the load generator

**What we saw.** After a leader kill of Paxos every write waits on a connection
of its own until it times out (6 s). In test 1, 160,368 writes got no local port.
They were never sent, so "no commit" came partly from the client.

**First change** (commit `001a535`, test first), on the load generator only:
`net.ipv4.ip_local_port_range = 10000 65535` instead of 32768 to 60999, and
`net.ipv4.tcp_tw_reuse = 1`. The range starts above ports 9100 and 9400, where
node_exporter and the harness listen.

**It was not enough** (test 2, valid = the checks of the harness):

| Paxos leader kill | Valid | Load generator, peak CPU | Writes without a port | Commits more than 5 s after the kill | Node 2 |
|---|---|---|---|---|---|
| 4548, test 1 | no | 97 % | 160,368 | 0 | out of memory after 119 s |
| 4548, test 2 | no | 99 % | 489,703 | 0 | out of memory after 60 s |
| 2274, test 2 | no | 99 % | 54,578 | 0 | 7.1 of 8 GB at the end |
| 4548, test 3 | no | 35 % | 0 | 0 | out of memory after 22 s |
| 2274, test 3 | no | 15 % | 0 | 0 | out of memory after 66 s |
| **1137, test 3** | **yes** | 9 % | 0 | 0 | 6.7 of 8 GB at the end |

Test 3 is with the second change below. Node 2 dies sooner than in test 2 because
now all writes reach it.

**Cause.** A stuck server does not close its side of the connection. Linux then
keeps the port for `tcp_fin_timeout`, 60 s by default, and `tcp_tw_reuse` does not
take it. All 55,535 ports were blocked. The CPU of the load generator was 98 %
*system* time and 1 to 4 % user time, so it was the kernel and not the harness.
The search for a free port fits this; *it was not profiled.*

**Proof of the cause**, 10 ports in a separate network on the monitoring server
(Linux 7.0) and on the laptop (6.8), same result on both. Connections that work
again 2.5 s after the client closed all 10:

| Case | Work again |
|---|---|
| The server closes too | 10 of 10 |
| The server never closes, 60 s (default) | 0 of 10, "Cannot assign requested address" |
| The server never closes, 1 s (Linux 7.0 only) | 10 of 10 |

**Second change** (commit `fc35e5b`, test first): `net.ipv4.tcp_fin_timeout = 1` on
the load generator only. *Computed:* 6 s of waiting plus 1 s fit in the ports up to
about 7,900 writes/s. Test 3 shows it: no write without a port, at most 35 % CPU.

**Effect on the other systems:** none expected. etcd uses about 20 connections
that stay open. CometBFT used at most about 8,400.

---

## C6. Memory of the Paxi nodes: the Paxos leader kill moves to 1137 writes/s (D62)

*Title corrected on 27 Dec. It said "found, nothing changed".*

Read in the source of the pinned commit `6823d0b` (copy with checksums:
`~/thesis-archives/paxi-source-6823d0b`). These are properties of the Paxi
prototype, not of Paxos or EPaxos:

| What the code does | Where | What we measured |
|---|---|---|
| EPaxos never deletes an entry of its log | `epaxos/replica.go`, no `delete` | memory grows about 4 KB per write on every node |
| Paxos deletes each executed entry | `paxos/paxos.go:364` | memory stays at 0.7 GB |
| A node that forwards writes keeps every one of them | `node.go:169`, map `forwards`, no `delete` | leader kill: node 2 grows before the kill too |
| A write without an answer is held for ever | `http.go`, `reply := <-req.c`, no time limit | the server never closes the connection (C5) |
| A lost connection is read again without a pause | `transport.go`, `continue` after an error | nodes 2 and 3 at 98 to 99 % CPU after the kill, logs over 1 GB |

More load generators would not change any of this. Peak memory of the nodes
(8 GB each, about 0.7 GB at the start), runs of 180 s:

| Run | Peak memory | Growth per write |
|---|---|---|
| EPaxos 2980 | 2.6 GB | 3.5 to 3.8 KB |
| EPaxos 5821 | 5.4 GB | 3.8 to 4.7 KB |
| EPaxos 7276, test 1 | 6.4 GB | 3.8 to 4.6 KB |
| EPaxos 7276, test 2 | 6.9 GB | 3.9 to 5.0 KB |
| Paxos 9095 | 0.8 GB | under 0.1 KB |

- EPaxos: *computed*, a run of 180 s fills a node at about 9,000 writes/s. If its
  ladder ends there, the memory of the prototype can be the reason, not the
  protocol. Read the memory and `events/` of its last two steps.
- Paxos leader kill: the clients enter through node 2, which forwards to the
  leader. Its memory grew to about 4.6 GB before the kill, and 119 s after the
  kill the kernel ended it (out of memory). The check `container_restarts` then
  fails, and H-CFT-1 (b) needs all three trials. At 2274 node 2 lived to the
  end with 7.1 GB, but part of the writes never reached it (C5). The
  kill ran again after the ladders (test 3 in C5), at 4548, 2274 and 1137.

**Decision D62** (author, 26 Dec, 20:20 UK, 22:20 Greek time, before those runs): the
three Paxos leader kills of the campaign run at 50 % of r_max, as planned. If the
kill is not valid there, they run at the highest of the tested speeds that gives
a valid run. The checks and the text of H-CFT-1 (b) do not change. If the lower
speed is used, `PREDICTIONS.md` gets a dated addendum. If no speed gives a valid
run, the author decides again.

**Outcome**, 27 Dec, 01:53 UK: 4548 and 2274 are not valid, 1137 is. So the three
kills of the campaign and the one of the pilot baselines run at 1137 writes/s,
12.5 % of r_max (`campaign/matrix.yaml`, `campaign/pilot-baselines.yaml`).
`PREDICTIONS.md` has the addendum. The margin is small: node 2 ended with 6.7 of
8 GB. In all seven Paxos leader kills so far, at four speeds, no write committed more
than 5 s after the kill (at 4548, test 3, 986 writes committed in the second of the kill).
*Only the two valid ones, at 150 in the canary and at 1137, count as evidence.*

---

## C7. etcd reaches its storage limit before its speed limit: nothing changed

**What we saw.** At 35527 writes/s etcd failed with 96.24 to 96.26 % of the writes in
time at n = 3, 5 and 7. The number was the same, so the size was not the cause.
**Cause.** The log of etcd says `applying raft message exceeded backend quota` and
`alarm NOSPACE`. Our limit is 8 GiB (`--quota-backend-bytes 8589934592`, N-20,
part of the goldens). It is full after about 6.2 million writes. The automatic
compaction does not run within the 180 s of a run.

| Rate | n = 3 | n = 5 | n = 7 |
|---|---|---|---|
| 28422 | valid | valid | valid |
| 35527, share committed in s 60 to 135 | 99.97 % | 100 % | 99.98 % |
| 35527, limit reached at | 175 s | 175 s | 175 s |
| 44409, share committed in s 60 to 135 | 99.02 % | 14 % (falls from 20 s on) | 99.92 % |
| 44409, limit reached at | 142 s | not reached | 141 s |

**What it means.**
- r_max = 28422 is the highest step that a run of 180 s holds with 8 GiB of
  storage. It is not the speed limit of etcd, which is higher and not measured.
  Every text about r_max of etcd must say this.
- H-CFT-4: the capacity verdict is "within one pilot step", so "No clear
  difference". The storage limit ends all sizes at the same step, so this ladder
  could not show a fall. The runs at 44409 show none between n = 3 and n = 7. The
  fall at n = 5 is one run and has no known cause.
  *Correction, 27 Dec:* the verdict only rules out "Supported". The campaign can still refute
  H-CFT-4, if the median latency at n = 7 is clearly lower than at n = 3.
- At "100 %", etcd is not at saturation, and Paxos and EPaxos are close to it.
  A comparison of the latency at 100 % must say so.

**Why nothing changes.** The campaign is not blocked: 28422 for 180 s is 5.1 million
writes and 14211 for 240 s is 3.4 million, both under the limit. A larger limit
changes the goldens, and 8 GB is the maximum that etcd itself suggests.
**Decision D63: 9 extra short runs** (author, 27 Dec, 02:02 UK, 04:02 Greek time).
etcd at 44409 writes/s for 120 s (60 s warm-up, 60 s measured), three runs each at
n = 3, 5 and 7, in three rounds with a rotating order. A run writes 7.4 GB, so it
ends before the storage limit. They are an extra observation, planned after the
ladders were seen. They set no r_max and no window, and they do not change the
verdict of H-CFT-4. **How they are read, written before the first one runs:** a run
"holds" if its checks `rate_adherence`, `baseline_error_rate` and `loadgen_cpu` pass.
- All nine hold: no fall with the size is visible up to 44409.
- All three hold at n = 3 and none at n = 7: a fall is visible at this step.
- Anything else: the counts per size are reported, with no statement about the size.

**Result** (27 Dec, 02:25 to 02:52 UK; order of the runs in each round from left to right):

| Round | First | Second | Third |
|---|---|---|---|
| 1 | n = 3 **fails** | n = 5 holds | n = 7 holds |
| 2 | n = 5 **fails** | n = 7 holds | n = 3 **fails** |
| 3 | n = 7 **fails** | n = 3 holds | n = 5 holds |

Runs that hold: 1 of 3 at n = 3, 2 of 3 at n = 5, 2 of 3 at n = 7. By the rule above
this is "anything else": **no statement about the size.**
- *The first run of each round failed, at each size once.* Each round is a new start of
  the harness. In the first second only 342, 40 and 72 writes committed, against 23703
  to 44119 in the other six runs. So the start of the harness is the likely cause, and
  not the size. In round 1 one node also ran out of memory (02:27:23 UK).
- *One warm run failed too* (n = 3, round 2): it held 44000 writes/s for about 10 s and
  then fell. The run at n = 5 in the ladder had the same shape. Cause not known. At
  this rate etcd holds a run or falls, and that differs from run to run.
- *For the campaign:* its highest etcd rate is 28422, which held at all three sizes. One
  start of the harness makes all runs, so only the first run (and the first after a
  restart) is cold. A run that does not complete is repeated once at the end of its block.

**Correction:** a first reading in the night named the CPU of the leader (88 %) as the
limit. The log shows that it was the storage.

---

## C8. The limits of the checks and the warm-up after the baselines: nothing changed (D65)

Two runs per system at 75 % of r_max and one Paxos kill at 1137 writes/s, 27 Dec, 02:54 to
03:34 UK. All nine are complete and pass every check. The worst value of each system:

| System | Not committed (limit 1 %) | Window in use (limit 95 %) | Convergence (limit 20 %) | Warm-up drift (limit 10 %) |
|---|---|---|---|---|
| etcd | 0 % | 27.2 % | 0.0 % | 1.0 % |
| Paxos | 0 % | 1.0 % | 0.0 % | 2.4 % |
| EPaxos | 0 % | 4.4 % | 0.0 % | 3.2 % |
| CometBFT, n = 4 | 0 % | 33.1 % | 3.3 % | 4.3 % |

**Decision D65** (27 Dec, 05:40 Greek time, by the rule of the author "no changes unless it
is blocking"): the provisional limits become the limits of the campaign, and the warm-up
stays at 60 s of the 180 s of a run. The Paxos kill is valid: 136504 writes committed before the
kill and none after it, and the other 136376 are "unknown", as H-CFT-3 expects.
Raw files: `~/thesis-archives/pilot-baselines/2026-12-27T033507Z`.

---

## C9. The self-delete switch, proved on the pilot's servers

The account has no spending limit, and the login ends before the runs do, so the switch
(D25) is the only automatic stop of the bill. After all pilot data was copied and checked,
the deadline of the nodes was moved to 03:44:54 UK on 27 Dec (plan: 0 to add, 18 to change,
0 to destroy). The first part of the switch is a timer on each server. On node 1 it was
stopped before, so that only the second part, a schedule of AWS 15 minutes later, could
delete that node.

| Servers | Part of the switch | Gone at (UK) | After the deadline |
|---|---|---|---|
| nodes 2 to 7 | the timer on the server | 03:46:08 to 03:48:54 | 1 to 4 min |
| node 1 | the schedule of AWS | 04:00:57 | 16 min |
| load generator, monitoring | none: they live 24 h longer | stayed, as planned | |

Both parts work. The campaign uses the same switch.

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
