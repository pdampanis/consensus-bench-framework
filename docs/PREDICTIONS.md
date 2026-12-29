# Predictions registered before the pilot and the campaign

> **FROZEN by the author before the pilot.** After the freeze the file is append-only
> (PROJECT_STATE task 3.8): a later change is a dated addendum, and it never
> edits a frozen line. Only the empty fields of the freeze record are filled in later.

This file states, for each research question and each measured system, what
the thesis expects **before** the pilot and any campaign run, and what result would refute
it. The statements come from the prediction subsections of Chapter 3
(H-CFT-1 to H-CFT-5) and Chapter 4 (H-BFT-1 to H-BFT-3), and the
research-question map of Chapter 1 (Table 1.1). Chapter 5 gives the method;
Chapter 6 tests each prediction against this file.

Draft of 17 Dec 2026, from main `9a05584` plus the Chapter 5 draft
(branch `w/ch5`); revised the same day after review T4
(`reviews/review-T4-ch5.md`, P1–P7 and H1, M2, M4, M5), and again after main
`0b831af` (the pilot as built; the analysis outputs of review B-A2, C3–C7).
Wording of each prediction is quoted from the chapter block named in its
"Source" line; if the chapter changes before the freeze,
this file follows it. Each "Statement" reproduces the text of its
prediction item word for word, without the LaTeX markup and the citation
numbers, with cross-references printed as numbers. Last compared with the
chapters on 26 Dec 2026, at the freeze.

---

## 1. Rules that apply to every prediction

### 1.1 Outcome of a test

Each prediction, or each part of one, ends in exactly one of these outcomes:

| Outcome | Meaning |
|---|---|
| **Supported** | The predicted direction meets the claim rule (1.2), and every threshold of the prediction is met. |
| **Refuted** | The opposite direction meets the claim rule, or a threshold of the prediction is violated. A threshold on a difference between two cells is violated only by a result that meets the claim rule. A threshold that is tested on one value (the share of H-CFT-2 (b), the medians of E5, the mechanism check of H-BFT-1, the number of pilot steps) is violated by that value alone. |
| **No clear difference** (at six to eight runs; at 20 in E4) | None of the other outcomes applies: the predicted direction does not meet the claim rule in every comparison that the prediction needs, and nothing refutes it. The prediction is not supported, and it is not refuted. |
| **Not testable** | Too few valid runs (a cell with fewer than six valid runs is reported with its lower coverage), or fewer valid E5 trials than **20 of 30** for etcd and for CometBFT (the cut-order minimum) or than **3 of 3** for Paxos (set by the author, 22 Dec 2026), or the metric has no value (for example, no all-outcomes percentile for E4). |

The outcomes are tested in this order, and the first that applies is the
outcome: Refuted, Not testable, Supported, No clear difference. A capacity
verdict comes from the pilot, so it can refute a prediction also when a
campaign cell has fewer than six valid runs. At least one valid run at r_max
must exist for each of the two sizes that the verdict compares, because it ties the pilot's file to the archive;
with none, the prediction is Not testable. A comparison of two cells, or a
median, cannot refute below its minimum number of runs or trials.

A prediction with several parts (H-CFT-1, H-CFT-2, H-CFT-5) gets one outcome
per part. As a whole it is refuted if any part is refuted, and supported only
if every part is supported. H-CFT-5 has its own rule for "supported"
(section 3). In every other case the text gives the outcomes of the parts and
no outcome for the whole.

Three rules for the E5 trials (author, 22 Dec 2026):

- **One counterexample is enough.** A threshold of the form "any valid trial
  ..." refutes its prediction also when the cell has fewer valid trials than
  the minimum above. A threshold on a median still needs the minimum. The
  text then reports both facts: the limit on the median is Not testable, and
  the named trial refutes the prediction.
- **A trial without recovery is not lost.** In etcd and CometBFT, the check
  "fault ground truth" needs a server metric that moves within 60 s after the
  kill (for etcd, a leader change). A cluster that never recovers can fail
  this check for that reason alone. Such a trial counts as a valid trial that
  never recovered when three conditions hold: this check is the only one that
  failed, no write commits later than 5 s after the mark (next rule), and the
  Docker events show that the container of the target node died. The text
  names each such trial. In etcd, the target node is the one that the Docker
  kill event names. The trial counts in the failover times, the gaps and the
  minimum number of trials, and in no other statistic.
- **Commits only within 5 s are not a recovery.** In etcd and CometBFT, as in
  H-CFT-1 (b), a trial whose only commits after the kill come no later than
  5 s after the mark counts as a trial that never recovered: these writes can
  have been in flight at the kill. The mark is the return of the kill command,
  and a commit between the kill and the mark is one of these commits. In the
  failover times, such a trial stands after every measured time. Commits are
  counted in whole seconds. If the last commits fall in the second that
  contains the limit, and the exact failover time does not show on which side
  of the limit they fall, the trial is undecided: it does not refute the
  prediction, and it does not count towards the minimum number of trials. It
  enters no failover time and no gap, and "every valid trial" in H-CFT-3 and
  H-BFT-3 means every trial that is not undecided. The text names each
  undecided trial. A trial whose files contradict each other (no failover
  time, but commits later than 5 s after the mark) is undecided too.

### 1.2 Claim rule

<!-- Confirmed by the author, 22 Dec 2026: the claim rule (PROJECT_STATE D32,
DATA_ANALYSIS_METHODOLOGY §6, Chapter 5 §5.7.2), with its capacity rule
and the published-results context check (review T4 H1, M4). -->

- A directional claim ("A has a lower median than B") is made only when the
  95 % order-statistic confidence intervals of the two cell medians do not
  overlap. A cell of E1 to E3 has eight planned runs and needs six valid ones
  (author, 25 Dec 2026, D56); every valid run counts, and none is left out.
  With six to eight runs, each interval is the range of the per-run
  values (coverage 96.9 % at six, 98.4 % at seven, 99.2 % at eight), so
  non-overlap means every run of one cell lies beyond every run of the other
  (Cliff's δ = ±1). If the cells did not differ, this would happen with a
  probability of at most 2/924, as long as no run was lost because of its
  latency. In the worst case, when each cell loses its two slowest runs, it is
  0.7 %. A claim from a cell that lost runs therefore states the number of
  valid runs (n of 8) and the checks that failed.
- **No choice after the data.** All 279 rows of the plan are run. The campaign
  ends early, or drops rows, only for a cause that does not depend on the
  results (the deadline, the cost, an outage), and the cause is recorded. No
  run is added after the first campaign run.
- Cliff's δ is always reported beside the claim.
- E4 only: the claim also needs a Holm-adjusted Mann–Whitney U p-value
  below 0.05 (two-sided; Holm family = the p50 and p99 tests of one conflict
  ratio).
- Capacity: a difference in r_max (for example its fall with the cluster size
  in E3) is claimed only when the larger r_max reaches the step at which the
  other ladder failed (`next_rate` in the pilot's `rates.json`). On one
  ladder this is a difference of at least one step, a factor of about 1.25,
  because the rates are whole numbers (`scripts/step_test.py`). The campaign's 100 % cells do not re-measure
  capacity, because the load generator never offers more than r_max. The
  rate check (at least 99 % of the planned operations commit within 5 s of
  their planned send time, and the backlog grows by at most 1 % of them)
  shows whether r_max was sustained in each block, and the cells give the
  latency at saturation.
- The capacity verdict is computed, not judged by eye: `analysis/analyse.py
  --rates` writes `capacity.csv` and `capacity_pairs.csv` (column `verdict`),
  and the register prints it in words ("lower by at least one pilot step",
  "higher by at least one pilot step" or "within one pilot step", the larger
  size against the smaller) as `pilot.verdict.etcd.n3n5`,
  `pilot.verdict.etcd.n3n7` and `pilot.verdict.tendermint.n4n7`. Each r_max
  is `pilot.rmax.<system>.n<size>`, each ratio `pilot.ratio.<system>.n<a>n<b>`.
- A claim must have a mechanism from the protocol structure, and its caveat
  in the same sentence (block interval for CometBFT, in-memory log for Paxi).
- Context check, not a gate: where a published measurement of the same system
  exists, the text reports beside the claim whether its direction agrees, and
  explains a disagreement (Chapter 5, Table 5.5, level 4). This does not
  decide the claim.

### 1.3 Metrics

- Per-run values are the run's own percentiles; the cell value is the median
  of the per-run values with its order-statistic CI.
- Comparisons use the all-outcomes percentiles (timed-out writes included as
  lower bounds) when every run of both cells has them, and the committed-only
  percentiles otherwise; one comparison never mixes the two.
- <!-- Confirmed by the author, 22 Dec 2026: the E4 metric. --> E4 uses **only** the
  per-run all-outcomes p50 and p99; if a run lacks them, the test is not
  computed (PROJECT_STATE D30; `analysis/analyse.py`, `pair_samples`,
  `strict=True`).
- Register keys (`thesis/data/measurements.tex`) are named in each
  prediction. A key prints `[PENDING]` until the analysis fills it. A latency
  key prints the cell's **pooled** all-outcomes percentile (the headline
  value); the tests use the **per-run** values, their medians and CIs, from
  `cells.csv` and `comparisons.csv` of `analysis/analyse.py`. The E1 keys
  (`<system>.p50.n3`, `e1.delta.*`) are the cells at 75 % of r_max; the
  `.rmax` and `.tput` keys are the cells at 100 %.
- The metrics that decide the predictions (Chapter 5 §5.7), by output of
  `analysis/analyse.py`:
  - `comparisons.csv`: `factor=system` rows at equal f, for E1 at 25, 75 and
    100 % (`size_a` 3, `size_b` 4: CometBFT n = 4 against each n = 3 system)
    and for E3 (etcd n = 5 against CometBFT n = 7, f = 2).
  - `runs.csv`: `cpu_node_pct`, `cpu_leader_pct`, `cpu_follower_max_pct`,
    `block_interval_ms`.
  - `cells.csv`: `cpu_leader_*`, `cpu_follower_max_*`, `block_interval_*_ms`
    (median, CI, points).
  - `capacity.csv`, `capacity_pairs.csv` (1.2).
  - Register keys: `paxos.cpu.leader.n3.rmax`, `paxos.cpu.follower.n3.rmax`,
    `e1.delta.cpu.paxos.leader`, `e2.flushshare.p50` (with `.lo` and `.hi`),
    `e2.delta.p50.nofsync.paxos`, `tendermint.blockintvl.n4`,
    `pilot.rmax.*`, `pilot.window.*`, `pilot.ratio.*`, `pilot.verdict.*`.

### 1.4 Thresholds

Where a prediction says "of the order of", "a large part" or "small", the
number that decides it is printed in bold. The author set all of these
numbers on 22 Dec 2026, before the pilot and before any campaign run.

---

## 2. Map: research questions, systems, predictions

### 2.1 By research question

| RQ | Answered by | Predictions |
|---|---|---|
| RQ1 Evolution | Analysis of primary sources | None (analytic) |
| RQ2 Common structure | Analysis | None (analytic) |
| RQ3 Comparability | E2 with E1 | H-CFT-2 |
| RQ4 Empirical behavior | E1, E4, E5 | H-CFT-1, H-CFT-3, H-CFT-5, H-BFT-1, H-BFT-3 |
| RQ5 Scaling | E3 and the literature | H-CFT-4, H-BFT-2 (measured sizes only; larger sizes from the literature, no prediction) |

### 2.2 By system

| System | Measured | Predictions |
|---|---|---|
| etcd v3.4.30 (Raft) | E1, E2, E3, E5 | H-CFT-2, H-CFT-3, H-CFT-4; comparator in H-BFT-1 |
| Multi-Paxos (Paxi 6823d0b) | E1, E4, E5 | H-CFT-1, H-CFT-3 (stall part), H-CFT-5; comparator in H-CFT-2 and H-BFT-1 |
| EPaxos (Paxi 6823d0b) | E1, E4 | H-CFT-5; comparator in H-BFT-1 |
| CometBFT v0.38.17 (Tendermint) | E1, E3, E5 | H-BFT-1, H-BFT-2, H-BFT-3 |
| Zab / ZooKeeper, KRaft (Kafka 3.9.1) | No | None — literature only (Chapter 3, block `cft.zk.pred.01`: "No prediction is registered for Zab or KRaft") |
| PBFT | No | None — literature only (Chapter 4, block `bft.pbft.pred.01`: "No prediction is registered for PBFT") |
| HotStuff, Fast-HotStuff, HotStuff-2 | No | None — literature only (Chapter 4, block `bft.hs.pred.01`) |

---

## 3. The predictions

### H-CFT-1 — a single leader in memory (Multi-Paxos in Paxi)

- **Source:** Chapter 3, block `cft.paxos.pred.01`.
- **RQ:** RQ4. **Experiments:** E1 (Paxos, n = 3, 100 % of r_max), E5 (Paxos
  leader kill, 3 trials, client enters through node 2).
- **Statement:** In the steady state, the leader carries all replication, and
  no write waits for a disk. The leader is therefore expected to limit the
  throughput, as in the measurements of Ailijiang et al. At the maximum
  sustainable rate, the leader is expected to have the highest CPU use of the
  three replicas. After a leader kill, writes are expected to stop and not to
  resume for the rest of the run.

**Part (a) — the leader has the highest CPU use at r_max.**
- Metric: per-run mean CPU busy fraction of node 1 (the leader) and of the
  busier follower, over the measured window of each E1 Paxos run at 100 %
  (`metrics/node_cpu.csv`). Keys `paxos.cpu.leader.n3.rmax`,
  `paxos.cpu.follower.n3.rmax` and `e1.delta.cpu.paxos.leader` (Cliff's δ of
  the leader against the busier follower); per run `runs.csv`
  `cpu_leader_pct`, `cpu_follower_max_pct`; per cell `cells.csv`
  `cpu_leader_*`, `cpu_follower_max_*`.
- Supported: the per-run leader values and the per-run
  busier-follower values of the cell meet the claim rule with the leader higher.
- Refuted: they meet the claim rule with a follower higher.
- Note: the leader is node 1 by design (the probe write at start-up makes it
  the leader, and every write enters through it); it is not observed in each
  run. If `events/` of any run contradicts the node order, that run has no
  leader value, the keys stay pending, and the part is **Not testable** (1.1).

**Part (b) — no recovery after a leader kill.**
- Metric: commits after the kill mark; failover time; longest gap
  (`paxos.failover.gap`); in `cells.csv`, `failover_unreported_n`,
  `post_5s_trials_n` and `post_5s_undecided_n`. The mark is the return of the
  kill command, which can come seconds after the kill.
- Supported: in every valid trial, no write commits from the kill mark to
  the end of the run (failover "unknown", gap reaching the end of the
  window, a lower bound), apart from commits within the first 5 s (below).
- Refuted: any valid trial commits a write more than **5 s** after the
  mark (the per-write bound: a write already in flight at the kill can only
  complete within it).
- Commits only within the 5 s: the trial counts as "no recovery", because
  these writes can have been in flight at the kill. Commits are counted in
  whole seconds. If a commit falls in the second that contains the limit, and
  the exact failover time does not place it, the trial is undecided. An
  undecided trial does not refute the prediction and is not one of the three
  trials that it needs, so part (b) is then **Not testable**, unless another
  trial refutes it (author, 22 Dec 2026). It also stays out of
  `paxos.failover.gap`.
- Caveat in the claim: a property of the Paxi prototype (no failure
  detector), not of Multi-Paxos.

### H-CFT-2 — durability and routing (etcd)

- **Source:** Chapter 3, block `cft.raft.pred.01`.
- **RQ:** RQ3. **Experiments:** E2a (etcd, `--unsafe-no-fsync`, 75 %), E2b
  (etcd, leader-pinned, 75 %), baseline E1 etcd at 75 %, and E1 Paxos at 75 %.
- **Statement:** Without the WAL flush (E2a), etcd is expected to have a lower
  median write latency than in E1 at the same load. The flush is expected to
  explain a large part, but not all, of the latency gap between etcd and the
  Multi-Paxos of Paxi. The gap is taken with both systems at 75% of their own
  maximum sustainable rate. The rest is expected to come from the forwarding
  hop of the default round-robin routing and from implementation costs: the
  client protocol, batching and the transport between nodes. With
  every write sent to the leader (E2b), etcd is expected to have a lower
  median write latency than with the default round-robin routing.

**Part (a) — no-fsync is faster.**
- Metric: per-run p50; keys `etcd.p50.nofsync`, `etcd.p50.n3` (E1 cell at
  75 %), `e2.delta.p50.nofsync`.
- Supported: claim rule met, E2a lower (δ of E2a against E1 = −1 at six
  to eight runs).
- Refuted: claim rule met, E2a higher.

**Part (b) — the flush explains a large part, but not all, of the gap.**
- Metric: share = (median p50 etcd E1 − median p50 etcd E2a) /
  (median p50 etcd E1 − median p50 Paxos E1), all at 75 %, key
  `e2.flushshare.p50`. The per-run p50 are the all-outcomes values when every
  run of the three cells has them. Its interval `e2.flushshare.p50.lo` /
  `.hi` takes the extremes of the share over the three order-statistic CIs;
  the three hold together with probability **at least 90.6 %** at six runs
  (Bonferroni; 97.7 % at eight), not 95 %. The "not all" part: `e2.delta.p50.nofsync.paxos`
  (Cliff's δ of E2a etcd against E1 Paxos).
- The threshold is tested on the point share `e2.flushshare.p50`; its bounds
  `.lo` and `.hi` are reported beside it with their level (decided by
  the author, 22 Dec 2026).
- Supported: share ≥ **50 %**, **and** the E2a etcd median
  stays above the E1 Paxos median under the claim rule ("not all").
- Refuted: share below the threshold, or the E2a etcd median at or below the
  Paxos median under the claim rule (the flush explains all of the gap).
- Notes: a level-3 comparison (Chapter 5, Table 5.5): different durability
  classes (E2a is page-cache, not memory-only) and different code bases.
- No value, so **Not testable** (1.1): the E1 etcd median is not above the E1
  Paxos median (no gap to explain; the key stays pending). If the CI of the
  etcd–Paxos gap reaches 0, the share has no bounds and `.lo` stays pending;
  the outcome then rests on the point share alone, and the text says so.

**Part (c) — leader-pinned is faster.**
- Metric: per-run p50; keys `etcd.p50.pinned`, `etcd.p50.n3`,
  `e2.delta.p50.pinned`.
- Supported: claim rule met, E2b lower.
- Refuted: claim rule met, E2b higher.
- Note: the etcd documentation found the opposite at 1,000 clients (Chapter 3,
  blocks `cft.raft.impl.04` and `cft.raft.pred.lead`); the prediction is for
  this load model.

### H-CFT-3 — leader failure (etcd; Paxos stall)

- **Source:** Chapter 3, block `cft.raft.pred.01`.
- **RQ:** RQ4. **Experiment:** E5 (etcd leader kill, n = 3, 50 % of r_max,
  30 trials; Paxos as in H-CFT-1 (b)).
- **Statement:** After a leader kill, etcd is expected to stop committing for
  a bounded time, of the order of its election timeout. Throughput is then
  expected to recover without help. The Multi-Paxos of Paxi is expected to
  stall with no recovery (H-CFT-1).
- Metric: failover time ECDF, median with its 95 % interval, and p95
  (`etcd.failover.p50` with `.lo` and `.hi`, `etcd.failover.p95`); longest gap (`etcd.failover.gap`); number of
  trials that never recovered (`failover_unreported_n`, of which
  `failover_gate_n` failed the check of 1.1), number of censored trials
  (`failover_censored_n`) and of undecided trials (`failover_undecided_n`).
- Failover time: from the return of the kill command to the first commit after
  it (`failover_ms`). The command can return seconds after the kill, and the
  value does not include this delay; `runs.csv` gives it per run as
  `kill_to_mark_ms`. The bound below is tested on `failover_ms`, and the text
  reports the delays beside it.
- Supported: every valid trial recovers (no unrecovered trial), and the
  median failover time lies between **0.5 s and 3 s** (0.5 to 3 times the
  configured election timeout of 1,000 ms).
- Refuted: **any** valid trial never recovers (1.1), or the median failover time
  lies outside the
  bound. A trial that never recovers counts against the prediction; a
  censored trial measures the client's window, not etcd, and makes the
  prediction **Not testable** if the median lands on it.
- Paxos part: tested and reported as H-CFT-1 (b) only. It does not enter the
  outcome of H-CFT-3.

### H-CFT-4 — cluster size (etcd)

- **Source:** Chapter 3, block `cft.raft.pred.01`.
- **RQ:** RQ5. **Experiments:** E3 (etcd n = 5 and 7 at 100 % of their own
  r_max) with the E1 etcd cell at 100 % (n = 3).
- **Statement:** As n grows from 3 to 7, the leader sends each entry to more
  followers and waits for a larger majority. The maximum sustainable rate of
  etcd is therefore expected to fall, and its latency at that rate to rise.
- Metric: the pilot's r_max per size (`pilot.rmax.etcd.n3/n5/n7`) and its
  ratio to n = 3 (`pilot.ratio.etcd.n3n5`, `pilot.ratio.etcd.n3n7`; RQ5's
  ratio to the smallest size), the one-step verdict
  (`pilot.verdict.etcd.n3n5`, `pilot.verdict.etcd.n3n7`; 1.2) and the fall in
  % (`scaling.etcd.dropn3n7pct`, from the pilot r_max); the campaign's 100 %
  cells per size (`etcd.tput.n3/n5/n7`, which confirm that r_max was
  sustained), p50 and p99 at r_max (`etcd.p50.n3.rmax` … `etcd.p99.n7.rmax`),
  `e3.delta.*.etcd.*`.
- Supported: `pilot.verdict.etcd.n3n7` is "lower by at least one pilot step",
  and the campaign's 100 % cells at both sizes are valid (r_max sustained);
  and p50 at r_max is higher at n = 7 than at n = 3 under the claim rule.
  n = 5 is reported between them; monotonicity across all three sizes is
  descriptive.
- Refuted: `pilot.verdict.etcd.n3n7` is "higher by at least one pilot step",
  or the p50 comparison meets the claim rule in the opposite direction.
- Otherwise: **No clear difference**. This covers a verdict "within one pilot
  step" and also a p50 comparison that does not meet the claim rule. The text
  reports the capacity verdict and the p50 comparison separately.
- Note: each size runs at its own r_max, so the latencies are compared at
  different absolute rates by design.

### H-CFT-5 — conflict crossover (Paxos vs EPaxos in Paxi)

- **Source:** Chapter 3, block `cft.epaxos.pred.01`; PROJECT_STATE D17, D30.
- **RQ:** RQ4. **Experiment:** E4 (Paxos and EPaxos, n = 3, one shared
  absolute rate = 75 % of the smaller r_max, c = 0 and c = 50 %, 20 runs per
  cell).
- **Statement:** The test runs on the cluster in one datacenter, with both
  protocols in Paxi. At 0% key conflict, EPaxos is expected to have a median
  and a p99 latency at least as low as those of Multi-Paxos. At 0% conflict
  the harness draws every key uniformly from a fixed set of keys, so two
  concurrent writes rarely touch the same key. The replies then seldom change
  the dependencies, the dependencies have usually committed, and Paxi takes
  the fast path for most commands. Every replica acts as a command leader. At
  50% conflict, half of the writes go to one shared key, and more EPaxos
  commands are expected to take the slow path. Paxi replies only after it
  executes the commands of each command leader in slot order. A command that
  commits on the fast path therefore also waits for any earlier command of the
  same leader that is still on the slow path. EPaxos is then expected to fall
  behind Multi-Paxos in median and p99 latency. As a supporting observation,
  EPaxos is expected to have the lower CPU-normalized throughput, as Matte et
  al. found, although they attribute the extra cost to the dependency graph,
  which Paxi does not build.
- Metric: per-run all-outcomes p50 and p99 (1.3); Mann–Whitney U, two-sided,
  Holm over {p50, p99} per conflict ratio; Cliff's δ. Keys
  `paxos.p50.c0` … `epaxos.p99.c50`, `e4.delta.{p50,p99}.{c0,c50}`,
  `e4.pholm.{p50,p99}.{c0,c50}`, timed-out shares `*.timedout.c0/c50`.

**Part (a) — c = 0: EPaxos at least as low.**
- Refuted: for p50 or p99, EPaxos higher with Holm p < 0.05 and the claim
  rule met.
- Supported (strong form): EPaxos lower for both p50 and p99 with Holm
  p < 0.05 and the claim rule met.
- Otherwise: **No clear difference**. The text adds that this is consistent
  with "at least as low", but that EPaxos is not shown to be lower in both. No equivalence
  margin is used, because no source gives one (author, 22 Dec 2026).

**Part (b) — c = 50 %: EPaxos falls behind.**
- Supported: for both p50 and p99, EPaxos higher with Holm p < 0.05 and the
  claim rule met.
- Refuted: for p50 or p99, EPaxos lower with Holm p < 0.05 and the claim rule
  met.
- Otherwise: no clear difference.

**Crossover as a whole:** supported if (b) is supported and (a) is supported
or ends in No clear difference. If (a) is Not testable, there is no outcome
for the whole.

**Supporting observation (not a test):** CPU-normalized throughput at r_max
in E1 (`epaxos.tpcpu.n3.rmax` against `paxos.tpcpu.n3.rmax`), direction only,
as in Matte, Charapko and Aghayev.

- Published result against part (a): Ailijiang, Charapko and Demirbas,
  p. 1705, report "EPaxos performing the worst in Paxi LAN experiments"
  (keys uniform over 1000 objects, much as in E4 at 0 %). One difference is
  the cluster size: the LAN clusters that they describe have 9 nodes (fast
  quorum 6, majority 5), E4 has 3 (both 2). Their 50 % reads are not
  a reason to expect another result: the pinned Paxi gives an EPaxos read
  its dependencies like a write.
  Chapter 3, block `cft.epaxos.pred.lead`, says so.
- Caveats: Paxi's EPaxos executes in slot order without the dependency graph
  (Chapter 1 §1.4). It always sends PreAccept to every replica, so at
  n = 3 it has no unconditional one-reply fast path, and it has no
  recovery of a failed command leader (Chapter 5 §5.9). E4 measures that
  implementation; conflicts can still force the slow path at n = 3.
  <!-- Decided 18 Dec (Chapter 5 §5.9): the thesis makes no claim about the
  order in which replicas apply conflicting commands of different command
  leaders. -->
- E4 runs record their true share of each system's own r_max; the system with
  the larger r_max runs below 75 %.

### H-BFT-1 — the block interval sets the latency (CometBFT)

- **Source:** Chapter 4, block `bft.tm.pred.01`.
- **RQ:** RQ4. **Experiment:** E1 (CometBFT n = 4 against etcd, Paxos and
  EPaxos at n = 3; 25, 75 and 100 % of each system's own r_max).
- **Statement:** At n = 4, the median write latency of CometBFT is expected to
  follow the block interval, not the exchange of votes. A write waits for the
  next block, and every block interval contains `timeout_commit`. The median
  of CometBFT is therefore expected to be the highest of the four measured
  systems at every load level of E1. The mechanism is checked against the
  measured block interval, which the analysis computes from the chain height
  that every validator exports.
- Metric: per-run p50. At 75 %: keys `tendermint.p50.n4` and
  `e1.delta.p50.*.tendermint` (one per pair). At 25 % and 100 %: Cliff's δ at
  equal f (CometBFT n = 4 against each n = 3 system), from the
  `comparisons.csv` `factor=system` rows (`size_a` 3, `size_b` 4; 1.3), with
  the medians and CIs of `cells.csv`.
- Supported: at each of the three load levels, the CometBFT p50 is above the
  p50 of each of the other three systems under the claim rule (9 pairs), and
  the mechanism check holds.
- Refuted: at any load level, another system's p50 is above CometBFT's under
  the claim rule, or the mechanism check fails.
- Otherwise: **No clear difference**. The text names the pairs that meet the
  rule and those that do not.
- Mechanism check ("follows the block interval"): at 25 % and at 75 %
  of r_max, the median of the per-run p50 of CometBFT (1.3) lies between **0.5 and
  1.5 times** the measured block interval, bounds included. The block interval
  of a cell is the median over its runs of the mean over the measured window,
  from the chain height that every validator exports
  (`metrics/cmt_height.csv`). At 100 %, the ratio is reported and decides
  nothing, because writes can queue there for more than one block. The check
  fails if the median is outside the band at either level that has a block
  interval and at least six valid runs. If it does not fail and one of the two
  cells has no block interval, it has no value. The band is a deduction, not a value from a
  source: a write waits half an interval on average, plus the votes. At 75 %:
  `tendermint.blockintvl.n4`;
  at 25 % and 100 %: `cells.csv` `block_interval_median_ms`.
- Caveat in the claim: the block interval, a configuration choice
  (`timeout_commit`), not the vote exchange.

### H-BFT-2 — cluster size (CometBFT)

- **Source:** Chapter 4, block `bft.tm.pred.01` (summary in `bft.summary.02`).
- **RQ:** RQ5. **Experiments:** E3 (CometBFT n = 7 at 100 % of its r_max) with
  the E1 CometBFT cell at 100 % (n = 4).
- **Statement:** From n = 4 to n = 7, each block needs five matching votes
  instead of three, and every vote reaches more peers. The maximum sustainable
  rate of CometBFT is therefore expected to fall, and its latency at that rate
  to rise. Because `timeout_commit` is the same at both sizes, the fall is
  expected to be small. This agrees with the smooth degradation that Cason et
  al. report. The pilot measures the maximum sustainable rate once per size,
  in steps of a factor of 1.25, so a fall smaller than one step cannot be told
  apart from no fall (Chapter 5).
- Metric: the pilot's r_max at n = 4 and n = 7 (`pilot.rmax.tendermint.n4`,
  `pilot.rmax.tendermint.n7`), their ratio (`pilot.ratio.tendermint.n4n7`),
  the one-step verdict (`pilot.verdict.tendermint.n4n7`; 1.2) and the fall in
  % (`scaling.tendermint.dropn4n7pct`, from the pilot r_max); the campaign's
  100 % cells (`tendermint.tput.n4`, `tendermint.tput.n7`, which confirm that
  r_max was sustained); p50 and p99 at r_max (`tendermint.p50.n4.rmax`,
  `tendermint.p50.n7.rmax`, …); `e3.delta.*.tendermint.n4n7`.
- Resolution: the pilot measures r_max once per size, in steps of a factor of
  1.25. A fall smaller than one step cannot be told apart from no fall. Each
  step runs once, so a difference of exactly one step can also arise by chance
  (Chapter 5, claim rule).
- The analysis gives only the direction ("lower", "higher" or "within
  one pilot step"). The number of steps is counted from the two `pilot.rmax`
  values, as log_1.25(r_max n=4 / r_max n=7), rounded to the nearest whole
  number. The ladder is in whole ops/s, so two neighbouring steps can give
  slightly more than 1 (244 / 195 gives 1.005); that is one step (author,
  22 Dec 2026). The verdict comes first: if it is "within one pilot step",
  the number of steps is 0.
- Supported: `pilot.verdict.tendermint.n4n7` is "lower by at least one pilot
  step", and the fall is at most **one** pilot step, a factor of about 1.25 ("small"; set by the author on 22 Dec 2026), the
  campaign's 100 % cells at both sizes are valid, and p50 at r_max is higher
  at n = 7 under the claim rule.
- Refuted: r_max at n = 7 is higher than at n = 4 by at least one step, the
  fall exceeds the threshold, or the p50 comparison meets the claim rule in the
  opposite direction.
- Otherwise: **No clear difference**. This covers the same r_max step at both
  sizes and also a p50 comparison that does not meet the claim rule. The text
  reports the capacity verdict and the p50 comparison separately.
- Pair at equal tolerated faults: f = 2 is etcd n = 5 against CometBFT n = 7
  (level-3 comparison, read next to H-CFT-4): latency in `comparisons.csv`
  (E3, `factor=system`), capacity in `capacity_pairs.csv` (`kind` "equal f").

### H-BFT-3 — validator failure (CometBFT)

- **Source:** Chapter 4, block `bft.tm.pred.01`.
- **RQ:** RQ4. **Experiment:** E5 (one CometBFT validator of four killed,
  rotating over the four, 50 % of r_max, 30 trials).
- **Statement:** After one validator of four is killed, CometBFT is expected
  to keep committing without help, because the three others still form a
  quorum. A height whose first proposer is the stopped validator is expected
  to lose its first round. The other validators wait for `timeout_propose`,
  prevote and precommit nil, and wait for `timeout_precommit` before the next
  round starts. With equal voting power, the stopped validator is the first
  proposer again every four heights, so this loss repeats for the rest of the
  run. The time from the kill to the first commit is therefore expected to
  depend on the place of the stopped validator in the rotation. The harness
  does not record the proposer at the kill, so Chapter 6 describes this
  dependence and does not test it. The longest gap without a commit is
  expected to stay bounded, of the order of the sum of `timeout_commit`,
  `timeout_propose` and `timeout_precommit`.

  Cason et al. saw the same mechanism with 128 validators: a block whose first
  proposer had crashed needed further rounds, and its latency was dominated
  by the timeouts. The writes that the client sends to the stopped validator
  fail (Section 4.2.3), and the analysis reports them beside the gaps.
- Metric: failover time ECDF, median with its 95 % interval, and p95
  (`tendermint.failover.p50` with `.lo` and `.hi`, `tendermint.failover.p95`); longest gap (`tendermint.failover.gap`); every
  gap of every decided trial; writes after the kill that ended rejected or
  indeterminate; `failover_unreported_n`, of which `failover_gate_n` failed
  the check of 1.1, and `failover_undecided_n`.
- Supported: every valid trial recovers (1.1: it commits a write later than
  5 s after the mark), and the median longest gap is at most **7.5 s**
  (1.5 times the sum of the three defaults, 1 s + 3 s + 1 s = 5 s; the factor
  is the author's choice, not a value from a source).
- Refuted: any valid trial never recovers (1.1), or the median
  longest gap above the bound.
- A median longest gap that is only a lower bound (printed with ≥) refutes the
  prediction if it is 8 s or more. If it is 7 s or less, the limit on the
  median is **Not testable**.
- Resolution: the gap is counted in whole seconds without a commit, and the
  test uses this counted value, so a median of 7 s is within the bound and a
  median of 8 s is above it. The stall itself can be almost 2 s longer than
  the counted gap (Chapter 5, block `method.exp.failover`); the text states
  this beside the value (author, 22 Dec 2026).
- Described, not tested: the dependence on the place in the rotation, and the
  repetition every four heights. The harness does not record which validator
  was the proposer at the kill, so this part is read from the spread of the
  failover ECDF and the spacing of the gaps (Chapter 5 §5.7 says the same).
  CometBFT's blocks are about 1 s apart, so a single second without a commit
  can occur without a fault; the E1 CometBFT runs give the reference.
- Caveats: `docker kill` kills a process, not a machine; a small share of
  the writes after the kill (about one each second, when the driver tries the
  stopped validator again) fail at the client (Chapter 5 §5.9). A gap of about 5 s is at the per-write bound of 5 s, so
  writes held across the gap can time out; the gap is measured from commits,
  so it is not affected, but the timed-out share is reported beside it.

---

## 4. What this file does not predict

- No absolute numbers (ops/s or ms) for any system: the testbed has not been
  measured yet, and the pilot sets r_max (Chapter 5 §5.3).
- No ranking among etcd, Paxos and EPaxos in E1: Chapter 3 registers no such
  ranking (they differ in durability class; Chapter 5, Table 5.5, level 3).
- Nothing for the systems covered from the literature (2.2).

---

## 5. Before the freeze

The author decided these points on 22 Dec 2026: the claim rule (1.2), the E4
metric (1.3) and every threshold (the numbers in bold). The order in which
Paxi's EPaxos applies conflicting commands was decided on 18 Dec (H-CFT-5
caveat). The predictions are frozen before the pilot, because the pilot's
r_max decides part of H-CFT-4 and H-BFT-2. The method (Chapter 5) is frozen
after the pilot, which sets its provisional check thresholds, and before the
campaign (author, 22 Dec 2026).

---

## Freeze record

| Field | Value |
|---|---|
| Frozen by | Panos Dampanis (author) |
| Date (Europe/London) | 26 Dec 2026, 00:14 |
| Commit of this file | `6d27db6411bc4f3b85aff3b33b1af43363fe88ef` |
| Chapter 5 commit, the method frozen after the pilot | `1455a0140fcb58e8445deeacebdfd7905b4b44b0` |
| Pilot started | 26 Dec 2026, 13:58 (first ladder step) |
| First campaign run started | 27 Dec 2026, 04:12:17 (Europe/London), plan with seed 20261228 |

---

## Addenda

**26 Dec 2026, 00:28 (Europe/London), after the freeze commit `6d27db6`.**
Before this freeze, the author had seen functional test runs on a laptop,
including leader kills. They are not data and enter no result. No run on the
cloud testbed had taken place.

**26 Dec 2026, 18:11 (Europe/London), after the first ladders of the pilot,
before any repeated ladder and before any campaign run.** The load generator
changes from `m8id.large` (2 vCPUs) to `m8id.2xlarge` (8 vCPUs) (D60). At this
time the author had seen the canary, three rounds of G3 and the first ladders:
etcd n = 3 kept up to 18190 writes/s, the top step of its ladder; Paxos to 9095,
also its top step; EPaxos to 5821; CometBFT n = 4 to 745. CometBFT n = 7 was
still running and had kept up to 477. In the ladders of etcd, Paxos and EPaxos,
the CPU of the load generator passed its limit of 70 %, which was set before the
pilot. These three ladders run again with the same steps, and only the new ones
set r_max and the windows, also when a new r_max is lower (D61). The ladders of
CometBFT stay. The ladders of etcd at n = 3, 5 and 7 all use the new machine. No
prediction, no threshold and no rule of this file changes. The thesis reports
both sets of ladders.

**27 Dec 2026, 01:53 (Europe/London), during the pilot, before any campaign
run.** The three Paxos leader kills of E5 (H-CFT-1, part (b)) run at 1137
writes/s, 12.5 % of r_max, and not at 50 %. **Why:** with a client that enters
through node 2, Paxi keeps every forwarded write in the memory of node 2. After
the kill, node 2 ran out of memory at 4548 writes/s (50 %) and at 2274 (25 %).
The check `container_restarts` then rejects the run. At 1137 the run is valid.
The author set the rule on 26 Dec, 20:20, before these three runs: the planned
50 % if it is valid, else the highest of the three tested speeds that is valid
(D62). When the author set the rule, four Paxos leader kills had run: one in the
canary at 150 writes/s and three in the acceptance test. In these four, and in
the three that followed, no write committed more than 5 s after the kill. No
prediction, no threshold and no rule of this file changes. The kills of etcd and
CometBFT stay at 50 %.

**29 Dec 2026, 22:20 (Europe/London), after the campaign and its analysis.** The
hidden comment under H-CFT-5 says that the thesis makes no claim about the order
in which replicas apply conflicting commands of different command leaders. This
decision of 18 Dec was reversed on 29 Dec 2026 (commit `4cfe63f`), after the
results were known. Chapter 3, block `cft.epaxos.impl.02`, now says that two
replicas of Paxi's EPaxos can execute such commands in different orders and end
with different values. Chapters 5, 7 and 8 repeat it. **Why:** the pinned Paxi
(`6823d0b`) records the dependencies but does not wait for them, and a test on
its code reached this state. The test is not in this repository. How often it
happened in the runs of E4 was not measured. The frozen comment stays as it is.
No prediction, no threshold, no rule and no outcome changes.
