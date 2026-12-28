# Data Analysis Methodology — From Raw Measurements to Defensible Conclusions

This is the methodology for making the benchmark data *reliable* and the
conclusions *defensible*. It is written so that large parts can transfer
into the thesis methodology chapter with light editing.

---

## 1. Experimental design

Amended 2026-12-13 to the final plan (decisions D19–D23, D28; the earlier
seven-system design is in git history).

**Systems** (D19): four, measured. etcd v3.4.30 (Raft), Paxos and EPaxos in
Paxi, and CometBFT v0.38.17. Kafka (KRaft and ZooKeeper) and HotStuff are
covered from the literature: a Kafka `acks=all` write measures ISR
replication, not Raft or ZAB, and HotStuff runs its own client. Their
drivers and goldens stay in the repository, unused. **Scenarios** (D23):
`baseline` and `leader_kill` only; the other fault families stay in the
code.

**Hardware** (D21, D54, D60): one cloud shape on AWS. Seven m8id.large consensus
VMs (a fixed-performance type: 2 vCPUs, which are the 2 threads of one core,
and a local NVMe disk), an m8id.2xlarge load generator (8 vCPUs; m8id.large in the first part of
the pilot, `PILOT_CHANGES.md` C1) and a burstable
t3.medium observability VM. The CFT
systems use nodes 1–3, CometBFT nodes 1–4 (3f + 1 with f = 1), and the
scaling cells 5 or 7 nodes. CFT and BFT systems therefore run on the same
hardware class (the former D9 seam is gone). The load generator is the
instrument, and instrument jitter is a validity threat like any other
(§4.1).

**Load** (D22): every run is open loop. One generator with a bounded
in-flight window drives every driver, and latency is recorded against the
*intended* send time. This corrects coordinated omission, the classic error
where a blocked closed-loop client stops sampling exactly while the system
stalls. `r_max` per system and cluster size is the highest rate in the
pilot's step test whose achieved rate is ≥ 95 % of the offered rate with 0
errors, and that passes the campaign's `rate_adherence` gate (§4 item 1, D49).
A cell's rate is a percentage of its own system's `r_max`
(`rate_pct` in the plan and the manifest), so systems are compared at equal
relative load; the "saturation" cells run at `r_max` itself.

**Run length** (D22). A steady run discards a 60 s warmup and then measures
max(120 s, 15 000 / rate), so every run measures at least 15 000 operations
(the floor that gives p99.9 at least 15 samples above it). A failover run
uses `--warmup 60 --fault-at 120 --duration 240`: 60 s measured before the
kill and 120 s after it. The convergence gate (§4.5) still checks that the
end of the warmup agrees with the start of the measurement. The pilot also
checks the warmup length on latency (PLAN 5.5 step 4): each manifest has the
median latency of the ops sent in the last 30 s of warmup
(`p50_warmup_last30_us`) and in the first 30 s of measurement
(`p50_measure_first30_us`): committed ops, and timed-out ops at their
lower-bound value as in `p50_all`, so a warmup that ends in timeouts shows
as drift; null when a window is not whole or holds no such op; `scripts/step_test.py readout` reports |head − tail| / head (the warmup's
end within 10 % of the measurement's start) against 0.10. A larger drift lengthens the warmup; it is not a per-run gate.

**What the open-loop clock adds** (D59). Every reported latency counts from the
planned send time. Each manifest also has the delay from the planned to the real
send (`send_delay_p50_us`, `send_delay_p99_us`: the schedule thread's wake lag,
and any wait for the window) and the median counted from the real send
(`p50_from_send_us`), over the committed post-warmup ops; null when there is
none. They explain a comparison with a tool that times from its own send (G3)
and are stated next to H-CFT-2 (b). No test and no gate reads them.

**Campaign matrix** (plan, D20–D23, D28):

| Exp | Question | Base cells (× 8) | Extra runs |
|---|---|---|---|
| E1 | Steady state | 4 systems × {25, 75, 100} % of `r_max` (CFT n = 3, CometBFT n = 4) = 12 | — |
| E2 | Durability and client routing | etcd @ 75 %: no-fsync; leader-pinned = 2 | — |
| E3 | Scaling | @ `r_max` of that size: etcd n = 5, 7; CometBFT n = 7 = 3 | — |
| E4 | Conflicts (D17, D28) | — | Paxos, EPaxos × c ∈ {0, 50 %} at one absolute rate = 4 cells × 20 runs, all labelled E4 |
| E5 | Failover | — | `leader_kill`: etcd 30 and CometBFT 30 @ 50 %, Paxos 3 @ 12.5 % (D62; 50 % until 26 Dec 2026) |

**Repetitions and order** (D20, D56): R = 8, and a cell needs six valid runs.
Every base cell runs once in each of eight blocks, and the order inside a block is a seeded shuffle across ALL
systems, not a shuffle inside one system's block. This avoids the ordering
trap (Duplyakin et al., *Avoiding the Ordering Trap in Systems Performance
Measurement*, USENIX ATC '23): with systems run one after another,
time-correlated drift in a shared cloud lands on one system and looks like
a protocol effect. Extra runs (E4's 20 runs per cell, the failover trials)
are spread over the blocks, at most one apart per block. The plan generator
(`scripts/gen_plan.py`, plan 1.7) writes the order into `plan.tsv`, and
each row names the one experiment that asked for it. The experiment is
part of a cell's identity, so E4 is never pooled with E1: where Paxos's E4
rate equals its E1 75 % rate, its 8 E1 runs and its 20 E4 runs are two
cells. The key sequence follows the blocks: op i's key is a pure function
of a key seed, i and c (`WorkloadEngine.keyFor`, SplitMix64), and a row's
key seed is a fixed function of the plan's seed, its block and its rep
only. The rep is the row's replicate index in its block: the number of
earlier rows of that block with the same system and cell (exp, size,
scenario, rate, conflict, durability, routing), counted in plan order
when the plan is read; it is not the run_id's trailing number. So in a
block the k-th replicate of a cell and the k-th replicate of another
system's matching cell write the same keys in the same order, conflict-key
ops included (E4's Paxos and EPaxos runs pair this way where both systems
have a k-th replicate in the block: 32 to 40 of 40, 36 on average, over 200 seeds), while
two replicates of one cell, in one block (E4's extra runs, the failover
trials) or in two, never share a sequence. The manifest records `key_seed`
and `rep`.

**Command conflicts** (E4, D28): conflict ratio c ∈ {0 %, 50 %}, applied to
the Paxi pair Paxos/EPaxos (the knob EPaxos's fast path depends on), to
test the predicted crossover. Both systems run at ONE absolute rate, 75 % of
the smaller `r_max` of the two. Each E4 run records that absolute rate
(`rate_ops_s`) and `rate_pct`, the true percentage of its own system's
`r_max` (e.g. 56.3 % for the faster system); the E4 pair is matched on the
absolute rate. Implementation detail that matters for
interpretation: fraction *c* of operations is routed to one designated
conflict key that is *excluded* from the uniform range (uniform traffic
draws over the remaining 999 keys), so the realized conflict fraction equals
*c* by construction rather than *c* + (1−*c*)/K. The manifest records the
configured *c* per run. The value payload is fixed at 1024 B over a reused
K = 1000 keyspace (Paxi Table 3).

Two further design controls protect against confounds. First, every
scenario that mutates the cluster gets a fresh cluster per repetition —
enforced STRUCTURALLY rather than by discipline, though not, as this
sentence once claimed, by the type system: `RemoteRunner` constructs a fresh
provider and calls `start()` for EVERY cell unconditionally, which is
stronger than `Scenario.mutatesCluster()` requires (F72, corrected
2026-08-14 — the flag itself has no production caller and documents intent
rather than enforcing it). The guarantee is therefore real, but it lives in
the runner's control flow, and anyone optimising "skip the recycle for
baseline reps" would face no compile-time or runtime objection. Second,
each run's manifest pins the image digests, harness version, and
configuration hash, making any cell individually reproducible.

## 2. Metric definitions and their sources

Primary metrics come from the harness because only the client observes what
users observe. **Committed throughput** is completed-with-commit operations
per one-second bucket (real per-second series for every system). **Commit
latency** is intended-send to commit-acknowledgment, held in HdrHistogram;
reported as p50/p95/p99/p99.9 plus mean and max. **Failover time** is the
gap from injected kill to first subsequent successful commit, over 30
trials for etcd and CometBFT. Paxos has 3 trials: Paxi has no failure
detector, so its trials record the stall, reported as the zero-commit gap
(§3). **Recovery profile** is the throughput time series in a ±60 s window
around the fault, aligned on the injection timestamp.

Secondary metrics come from Prometheus and exist to explain and to verify,
never to headline: node CPU/memory/disk/network and CPU-steal
(node_exporter, every VM); protocol internals where the system exposes
them — etcd's proposals committed/pending/failed, leader_changes, WAL fsync
duration; Kafka's request queue times, ISR shrink/expand,
under-replicated partitions via JMX; CometBFT's height, rounds, block
interval, txs per block. Paxi and asonnino-HotStuff expose no server
metrics; for them the server-side account is node_exporter plus parsed logs,
and every figure that touches them says so.

One derived metric joins them as a **supporting** number (E1, plan 3.4):
**CPU-normalized throughput**, the run's committed ops/s divided by the
aggregate CPU % of the cluster's consensus nodes over the measured window,
from node_exporter's `node_cpu` series. The unit: per node, the busy
fraction averaged over the node's own vCPUs, so 100 % is one whole
2-vCPU node; the aggregate is the sum over the nodes that ran the system.
The sum is comparable across systems because every node has the one D21
shape. Only samples whose 30 s rate window lies wholly inside the measured
window count, and every node needs at least 80 % of its expected samples
(one per 5 s export step). The value per system is the median over the
runs of the r_max cell. It shows how much work each protocol does per
commit on the same hardware; it explains throughput, it never replaces it,
and a run without a complete CPU series has no value (never a partial
sum).

One definitional caveat carries through all reporting: CometBFT latency
structurally includes block-interval wait, so its latency is compared in
absolute terms only alongside that explanation; and Paxi commits to an
in-memory store while etcd fsyncs its WAL before it acknowledges a write — a
durability asymmetry the Paxi authors resolved by disabling etcd's
persistence, which we refuse to do; we document it instead.
Kafka does not fsync per write by default (`log.flush.interval.messages`
defaults to Long.MAX_VALUE, and no recipe here sets `log.flush.*`): an
`acks=all` write is acknowledged when the in-sync replicas have it in the
page cache, so its durability comes from replication, not from the disk.

## 3. Statistical treatment

Estimation is primary; hypothesis testing is secondary (D28, which
replaces D17's bootstrap CIs). Per cell we report the median with a
distribution-free **order-statistic 95 % CI** and the raw per-run points.
With R = 6, 7 or 8 valid runs the interval is [min, max], at 96.9, 98.4 or 99.2 % coverage; a 20-run E4 cell
gives [x₍₆₎, x₍₁₅₎] at 95.9 %. A cell with R < 6 has no 95 % interval: it is
reported with a warning and its lower coverage, never hidden. Comparisons
report **Cliff's δ** over the per-run values of a percentile (p50, p99), with
the raw points; δ = P(a > b) − P(a < b), so δ > 0 means a has the higher
latency. **Mann–Whitney U** is computed ONLY for the D17 pair, Paxos vs
EPaxos in E4, with **Holm–Bonferroni correction** over that pair's two
tests (p50, p99) at each conflict rate; the null distribution is exact
when the values have no ties, else the normal approximation with tie and
continuity correction. A test at R = 6 to 8 would add little: the
smallest two-sided p of 6 against 6 runs is 2/924 ≈ 0.0022, whereas 20
against 20 can reach 1.45 × 10⁻¹¹. No bootstrap and no mean is a summary:
the percentile bootstrap undercovers at this n, and the order-statistic
interval is exact. The per-run p50 and p99 of a comparison are the
all-outcomes values (the manifest's `p50_all` / `p99_all`, else computed
from the run's two merged histograms) when every run of both cells has
them; otherwise committed operations only, and `comparisons.csv` names the
source of each row. The E4 test and E4's keys and figure never use
committed-only values: without the all-outcomes values there is no test.

Latency requires special handling that most benchmark reports get wrong:
percentiles are never averaged across runs. Per-run HdrHistograms are
*merged* into a pooled histogram for the headline distribution (with the
harness's nearest-rank rule), and per-run p99 values are shown separately
as a spread to expose inter-run variability. The headline is the
all-outcomes distribution: operations that timed out at the client's
timeout bound are merged in as lower bounds, and the timed-out share stands
beside every pooled percentile. A pooled percentile that lands on
timed-out operations is reported as a lower bound (≥ X), never as a
latency.
Distributions are presented whole — CDFs and HDR-style percentile plots —
not as isolated point percentiles.

Each run's throughput series gets its coefficient of variation over the
measurement window [warmup, duration) (`tp_cov` in `runs.csv`). It is
reported, not a gate: the validity gate on the series is convergence (§4
item 5, warmup tail against measurement head), so a drift inside the
measurement window shows in `tp_cov` and the raw per-second points and
does not by itself exclude a run. Failover results are
reported as full ECDFs with median and p95 annotated. Both are read off the
ECDF over the n decided trials as its inverse: the ⌈q·n⌉-th smallest time. For an
even n the median is therefore the lower of the two middle trials, not their
mean. A trial that never recovered, or whose recovery was censored
(`failover_censored`: the client's window was full at some time between the
mark and the first commit, so the client could not send), counts as +∞. The two are counted
apart: a trial with no commit later than 5 s after the mark never recovered,
whatever its `failover_ms` and `failover_censored` say, because commits within
the 5 s can have been in flight at the kill (`docs/PREDICTIONS.md` 1.1). A
trial whose last commits the files cannot place before or after that limit is
undecided: it enters no failover value and no gap.
A quantile that lands on either is reported as `inf` in the tables and as
"unknown" in the thesis, never as a time. The median has its
order-statistic CI (`failover_ci_lo_ms`, `failover_ci_hi_ms`; at 30 trials
the 10th and the 21st time, coverage 95.7 %). Every fault run also
reports every zero-commit gap of the fault in the measured window (start
and length, in time order, with
the longest and their count) and, from `outcomes.csv`, its rejected and
indeterminate operations after the fault mark. The mark is the return of
`docker kill`, which came up to 3.8 s after the kill in the rehearsals, so the
gaps count from the second of the docker kill event (`events/`; not before the
planned fault time, because the event has whole seconds, and not after the
mark). A gap that ends before that second is a stall from before the kill: it
is listed in a column of its own and enters neither the longest gap nor the
count. A gap that reaches it counts with its whole length. Without the event
the planned fault time stands in, else the mark, with a warning. `runs.csv`
has the lag from the event to the mark (`kill_to_mark_ms`; the event has whole
seconds, so it is up to 1 s too long; the logs of the other servers give about
0.02 s for etcd and CometBFT, `plot_results.py`): `failover_ms` does
not include it, "later than 5 s after the mark" is later than 5 s plus the lag
after the kill, and the commits between the kill and the mark are in no count
after the mark. The gaps
count whole seconds without a commit, so a gap of k s stands for a stall of
more than k and less than k + 2 s, and the longest gap can be below
`failover_ms`, which is exact to the millisecond: `zero_gap_note` says both
beside the number. The commits
after the mark are counted in whole seconds too. With s the second that
contains the mark, the commits of second s can be from before the kill, so
they stand apart; those of second s + 5, which contains mark + 5 s, are
undecided, unless `failover_ms` places the only one before
the limit; those of second s + 6 and later are more than 5 s
after the mark. A trial whose only commits come within the 5 s counts as no
recovery. `failover_ms`, exact to the millisecond, decides more: a
trial without one has no commit after the mark (if `outcomes.csv` has one
later than 5 s, the two files contradict each other and the trial is
undecided), and one above 5000 is a first commit later than 5 s. Per fault cell the whole
gap distribution (every gap of every decided trial) stands beside the summary
below. Per fault cell the gap is the median over trials of each
trial's longest gap (the ⌈n/2⌉-th smallest), with its order-statistic CI
where R allows and the raw points; a gap still open at the end of the
window ends at the first second of the drain tail with a commit, and only
a gap that no commit follows is censored, and a median that lands on censored trials is reported
as a lower bound with the censored count (E5 Paxos, 3 trials and no
failure detector, gives three censored values; its fixed trial count has
no R ≥ 6 rule).

The outlier policy is: no silent removal, ever. A run is excluded only by
failing an automated validity check (§4), and every exclusion is listed with
its reason in the results appendix.

The retry rule: a planned run that fails is retried once, at the end of its
block, and a run gets at most two attempts in all, across loadgen restarts
(the journal counts them). A run that fails both attempts is missing data,
never rerun, and is listed with its cause (`excluded.csv`,
`accepted-missing.txt`).

The anchors for this section, citable in the thesis: Hoefler & Belli's SC'15
rules for scientific benchmarking of parallel systems (report distributions,
never bare means; state everything needed to reproduce), Kalibera & Jones on
rigorous benchmarking with repetition-level variance, Jain's classic text
for experimental design, Tene on coordinated omission (the HdrHistogram
rationale), and the Paxi/PaxiBFT/HotStuff papers for the domain-specific
methodology this design mirrors. Two further anchors added 2026-08-14:
**Nosek et al., *The preregistration revolution*, PNAS 2018;115(11):2600–2606**
— the standard source for the practice §1/§7 already follow under another
name. Its argument is precisely ours: preregistration separates *prediction*
from *postdiction*, constrains researcher degrees of freedom, and guards
against **HARKing** (hypothesising after results are known) and p-hacking.
That is what makes expected-vs-observed with deviation attribution a method
rather than a habit, and it is why a preregistered prediction may not be
revised after seeing the data (see D14's two packet-loss points, both fixed
before any run). And **Guyatt et al., GRADE, BMJ 2008;336:924–926** — the
parent scheme for D13's ordinal confidence grade: a body of evidence rated
on ordinal levels, downgraded for *named* reasons (imprecision,
inconsistency, indirectness, risk of bias), never a numeric score. GRADE's
unit is a body of evidence, so the grade attaches to a **cell** (6 valid runs of 8, D56),
never to a single run.

## 4. Validity checks — automated, per run

The harness's ValidityChecker evaluates the six checks below and writes
them into `validity.json` beside the run's CSVs as **13 named gates**, each
PASS, FAIL, SKIP or NA with a reason. A run is *valid* when no gate FAILs.
The checks map onto the gates as follows:

| Check | Gates in `validity.json` |
|---|---|
| 1 Client-not-bottleneck | `rate_adherence`, `baseline_error_rate`, `window_headroom`, `loadgen_cpu`, `loadgen_steal` |
| 2 Durability | `durability` (always NA, see item 2) |
| 3 Fault ground truth | `fault_ground_truth`, `event_log` (a fault run's event buffer did not hide the recovery, F70) |
| 4 Environment stationarity | `node_cpu_steal`, `container_restarts`, `hw_fingerprint` (every node matches its apply-time `node_facts.tsv` record, PLAN 1.9) |
| 5 Convergence | `convergence` |
| 6 Clock discipline | `clock_discipline` |

One meta-rule governs every gate that reads a Prometheus series: **an
empty metric series fails the gate that needs it** — an empty result means
the retrieval path is broken (wrong label, dead target), which is exactly
when a gate must not pass by default. (A run with no `metrics/` directory
at all SKIPs those gates, with the reason.)

1. **Client-not-bottleneck**: loadgen CPU below 70% and loadgen CPU-steal
   ≈ 0 (fixed-performance type, D11) for the whole window; for fixed-rate runs,
   the run held its rate (`rate_adherence`, D46), in two conditions.
   (1) At least 99% of the operations planned in the measurement window
   committed within 5 s (the per-operation bound) of their planned send
   time (`due_committed` in `outcomes.csv`); an operation that failed, came
   later or was never sent counts against the run. (2) The backlog
   (operations due minus operations committed) grew by at most 1% of the
   planned operations. The backlog at each end of the window is its lowest
   value in the last 10 s. Both avoid the plain completion count, because
   CometBFT completes operations in blocks: a block just outside a 60 s
   window moved that count by up to 4 % with every operation on time. On a
   fault run the window ends at the planned fault time (the mark comes after
   the kill returns), and for (1) 5 s earlier, because an operation due later
   can be in flight at the fault. The gate does not see a stall that is
   made good inside the window, a stall of up to about 5 s at its end, or a
   constant lag under 5 s; the latency does, because it is charged from the
   planned send time. For an E5 run with a long failover, read the
   completion rate in the gate's detail: a stall that began before the kill
   is part of that failover time.
   The step test that sets `r_max` applies the same two conditions (D49).
   The pilot's 60 s + 120 s suits CometBFT; over 10 s + 30 s, block timing
   alone can fail a healthy run.
   Also: the in-flight window not pinned at its
   ceiling, judged from the warmup's end (D47: a baseline to the end of the
   exported series, because a sample is up to 5 s old and a stall in the last
   seconds shows only after the end; a fault run to the mark); and for a `baseline` run, fewer than 1 % of the operations
   failed (`baseline_error_rate`, F52; final since 27 Dec 2026, D65). A
   baseline run with no `error_rate` in its manifest fails the gate (an
   unmeasured error rate is not zero). A fault run is judged on the part
   before the fault instead: fewer than 1 % of the operations that ended in
   [warmup, fault mark) failed (`pre_mark_non_committed_rate`, R7), and a
   fault run without that field fails the gate. Failures after the mark are
   the observation and are never judged.
2. **Durability**: not judged per run. The `durability` gate is NA by
   design (P2.6 default): durability is a manifest label (`durability`,
   1.8: `fsync`, `no-fsync` or `in-memory`), not a probe, so a durability claim
   rests on the label and its recipe. No per-system correctness probe
   (Kafka end offsets vs sent count; etcd key-scan; CometBFT height/tx
   audit) is implemented.
3. **Fault ground truth**: for injected faults, Prometheus corroborates —
   per-system witnesses (etcd leader-change counter; CometBFT round
   numbers, or a missing validator: `missing_validators` above its last
   sample before the mark, in one series for at least 3 consecutive samples,
   15 s, since single noisy samples occur in runs with no fault; Kafka
   under-replicated partitions). `node_up` is not a witness (D47): a
   `docker kill` never silences the host's node_exporter, and it dropped to 0
   by itself in 6 of 243 rehearsal and smoke runs. A missing witness series fails the
   gate as broken retrieval. Paxi and
   HotStuff expose no server metrics (§2): their witness is the
   docker-events audit (P4.5), a die/kill of the container in the run.
   `packet_loss`, `network_partition` and `slow_node` kill no container: for
   these systems nothing in the run shows them, so the gate SKIPs (D48). A
   "leader_kill" whose witness did not move is reclassified, not averaged
   in, with one exception (`docs/PREDICTIONS.md` 1.1): a cluster that never
   recovers can leave the witness still for that reason alone. When this gate
   is the only one that failed, no write commits later than 5 s after the
   mark, and the docker events show that the target node's container died,
   the analysis counts the run as a trial that never recovered, in the
   failover values and gaps only, and names it. The verdict in
   `validity.json` does not change. The witness must move in [mark, mark + 60 s] (F-S8): a move before
   the mark is not evidence of the fault. Every witness is compared, within
   one series, with its last sample before the mark (without one, with its
   first sample after it), so a value that was already there is no evidence
   (D47).
   Mark semantics (F47): the manifest's `fault_injected_at_ms` is
   stamped when the injection COMPLETED — for multi-command faults
   (partition = four iptables rules) the fault may bite mid-apply, so
   `failover_ms` is a lower bound on fault-effect→recovery; an earlier
   mark would let a pre-fault commit fake a ~0 failover.
4. **Environment stationarity**: CPU-steal below 1% on consensus nodes
   (a fixed-performance type should show ~0; a violation means a platform problem);
   no unexpected container restarts (`docker events` audit). A kill run
   holds exactly its own deaths (`leader_kill` 1, `double_kill` 2, in
   different containers), and the audit needs one file per node: a node that
   could not be read is not a quiet one (D47). The other faults must show no
   death at all (D48).
5. **Convergence**: warmup-tail vs measurement-head throughput agreement
   within the pilot-derived threshold. For a fault run the head is
   [warmup, mark) (R8, F-S7), as for rate and error rate in item 1: what
   the fault does to throughput is not a ramp. A mark that leaves no whole
   second between the warmup's end and the fault fails the gate (no
   pre-fault window to judge).
6. **Clock discipline**: on all VMs `clock_sync` = 1 in every sample, and
   both `node_timex_offset_seconds` and `clock_est_error` (chrony's own
   estimate) under 5 ms. With chrony the offset is 0 by construction (chrony
   steers by frequency), so alone it proves nothing; the other two became
   part of the gate after the canary of 26 Dec 2026 (D35; `clock_sync` = 1 in
   all 3186 samples, estimate at most 0.023 ms). Latency is
   measured on a single clock (the client's), so skew cannot corrupt it;
   skew only affects cross-node event alignment, and 5 ms is ample for the
   60 s fault window.

## 5. Presentation plan — each figure answers one question

The figures are the ones `analysis/analyse.py` builds (`figures/`):

| # | Figure (file) | Question it answers | Source |
|---|--------|--------------------|--------|
| F1 | Throughput against the pooled all-outcomes p99, per system (E1: 25, 75, 100 % of `r_max`; `fig-tput-latency`) | How does each protocol trade latency for load? | pooled histograms |
| F2, F7 | The `r_max` cells (E1 at n = 3/4 and E3 at n = 5, 7; `fig-saturation`): each run's achieved rate as a % of `r_max` beside the offered 100 %, and each run's all-outcomes p99 with the median as a bar. No absolute throughput: the pilot's step test, not these cells, measures capacity (H1, `capacity.csv`) | Did `r_max` hold in every run, and what is the tail latency there, per system and quorum size? | harness |
| F3 | HDR percentile plot of the pooled all-outcomes latency at 75 % of each system's own `r_max` (E1; `fig-latency-percentiles`) | Tail latency at a comparable relative load | pooled histograms |
| F4 | Failover ECDF over all decided trials (etcd and CometBFT 30, Paxos 3; `fig-failover-ecdf`) | How fast does each recover from leader loss? | harness |
| F5 | (dropped: not built; the fault runs' zero-commit gaps are in `runs.csv` and `cells.csv`) | — | — |
| F6 | (dropped, D19: KRaft vs Kafka+ZK is covered from the literature in ch3) | — | — |
| F8 | (dropped: not built; node CPU appears in CPU-normalized throughput, §2, and in the validity gates, §4) | — | — |
| F9 | Per-run all-outcomes p50 of Paxos and EPaxos against the conflict rate (E4; `fig-e4-conflict`) | How do Paxos and EPaxos latencies change with conflicts? | harness |

A latency that lands on timed-out operations is drawn as an open marker
(a lower bound), and a non-zero timed-out share is in the series label.

Grafana serves live monitoring during the campaign and appendix
screenshots/defense demo; every numbered thesis figure renders from exported
CSVs so it is versioned and regenerable.

## 6. Drawing conclusions — the claim framework

A comparative claim enters the conclusions chapter only if it clears three
gates. It must be **estimated**, not just significant (the claim rule,
confirmed by the author on 22 Dec 2026; `docs/PREDICTIONS.md` 1.2): a
directional claim ("A
is faster than B") only when the 95 % order-statistic CIs of the two
medians do not overlap, with Cliff's δ beside it; otherwise the text says
"no clear difference at six to eight runs". In E4 the claim also needs a Holm-adjusted
Mann–Whitney p < 0.05. It must be **mechanistically
consistent**: explainable by protocol structure — message pattern
(CometBFT's all-to-all voting rounds against the single leader's appends in
Raft and Multi-Paxos), critical-path length (PaxiBFT Table I), quorum
sizes, batching design — and corroborated by the Prometheus explanation
layer where it can be (e.g., a leader-CPU ceiling for single-leader
protocols, which the Paxi paper predicts). And it must **survive its
caveats**: any claim touching CometBFT latency or Paxi durability carries
its caveat in the same sentence, not in a footnote.

Published results are a context check, not a gate (the author, 22 Dec 2026;
`docs/PREDICTIONS.md` 1.2): where a published measurement of the same system
exists, the text reports beside the claim whether its direction agrees, and
explains a disagreement. It never decides the claim (Paxi/PaxiBFT figures
serve as sanity anchors for direction and order of magnitude, never
absolute comparison — environments differ).

Claims that clear fewer gates are reported as observations, not conclusions.

## 7. Threats to validity (drafted for the thesis)

The list as of the final plan (2026-12-13, D19–D28). Each item names its
mitigation; what is left stays in the thesis's validity section.

**Internal**:
- Residual cloud variability even on a fixed-performance type. Mitigated by CPU-steal
  monitoring (§4.4), R = 8, and the seeded cross-system blocks (D20, D56), so
  drift cannot land on one system (the ordering trap, §1).
- Fault injection via `docker kill` is process death, not hardware failure
  (standard practice, but named). Only `leader_kill` is run (D23).
- The harness JVM shares the loadgen with nothing else, yet its own GC can
  perturb tails (mitigated: HdrHistogram allocation-free recording, generous
  heap, loadgen CPU and steal gates §4.1).
- The client's 5 s bound. A write that does not complete within it ends
  indeterminate, and its latency enters the all-outcomes histogram as a lower
  bound; the timed-out share is printed beside every percentile. A recovery
  during which the hung writes filled the client's window is censored
  (`failover_censored`) and counts as +∞ in the failover ECDF, never as a
  time.
- `r_max` is a pilot estimate (D22). The 100 % cells run at the edge of
  sustainable load, so their spread is larger; the 75 % cells are the
  comparison point (E1 and E2 share that load; E4 runs both Paxi systems at
  one absolute rate, 75 % of the smaller `r_max`).
- The CometBFT `leader_kill` target rotates over the validators (D15.5), so
  the killed validator is the current proposer in some trials only. The
  CometBFT failover distribution mixes the two cases.
- CometBFT E5 has client-side artifacts; the driver is not changed for them
  (decision, 13 Dec). The B2 review measured them with the real
  `CometBftDriver` against four local fake RPC servers, not a real CometBFT
  cluster. About rate × latency / n writes in flight on the killed node end
  INDETERMINATE at once (a POST is never re-sent; some may still commit,
  because they were gossiped). After that, about 1–5 writes per second
  probe the dead node when its 1 s endpoint ejection ends, and each ends
  REJECTED within milliseconds (connection refused, never retried).
  Together they are about 0.2–0.5 % of the post-kill writes. The stall is
  CometBFT's own and it recurs: each time the dead validator's turn to
  propose comes (about every n heights), round 0 waits for
  `timeout_propose` (3 s by default) for the rest of the run, so the first
  or the longest gap is not the whole story. The analysis therefore
  reports each fault run's rejected and indeterminate counts after the
  mark, every zero-commit gap per run, and the whole gap distribution per
  cell. The recurrence is from CometBFT's design and the B2 review; the
  canary and pilot runs are its first measurement on real CometBFT.
- etcd's WAL lives in the container's own filesystem (no volume in the
  golden), not on a bind mount: a small cost on the fsync path, the same in
  every etcd run. Changing it would rewrite a FINAL golden.

**Hardware** (D21): one cloud shape for all four systems, so CFT and BFT
results share a hardware class. The comparison holds the *tolerated
faults* equal (f = 1: three CFT nodes against four CometBFT validators),
not the node count; E3's pairs follow the same rule (f = 2: 5 against 7).

**Fault-model seam (Paxi, preregistered — F26, source-verified 2026-07-16;
mechanism re-read 2026-12-13):** stock Paxi ships **no failure detector** and
no timers — a follower forwards client requests to the last-known leader
indefinitely. When the leader dies, the follower only logs the send error,
and its HTTP handler waits for the reply with no timeout. So a hard leader
kill (`docker kill`, the same fault the CFT/BFT systems get) produces a
LIVENESS WEDGE, not a failover — **when the client enters through a
follower**. When the client enters through the leader, the kill removes the
client's only entry node instead: new writes fail at once with a connection
refusal (never sent), which measures "the only entry is dead", not the
wedge. The default setup is the second case (the provider's probe write
makes the entry node the leader), so the campaign's Paxos `leader_kill` runs
enter through node 2, a follower (plan F9(b)). We run Paxi in its default
adaptive mode and report this honestly: the *expected* observation for Paxi
`leader_kill` is that writes wedge (each write hangs until the client's 5 s
bound and ends indeterminate) with **no recovery**, which is an
implementation property of this research framework, not a property of the
Paxos protocol — the contrast with etcd's Raft re-election (election timeout
1 s, randomized over [1, 2) s) is itself a result. Consequence for reporting: Paxi
contributes no point to the failover ECDF (F4) — a documented absence,
never a fabricated recovery time — and its zero-commit gap, censored at
the end of the window because no commit follows it, shows the wedge. (Rejected alternatives, recorded: `-ephemeral_leader`
would give a comparable failover but changes the *baseline* semantics too,
so every Paxi cell would run non-default; Paxi's own `/crash?t=` primitive
is a socket pause, not process death, a different fault class from the
other systems' `docker kill`.)

**Construct**:
- Client-observed commit is the measured object — protocol-internal
  consensus latency is inferred, not measured, except where server metrics
  expose it.
- Durability tiers differ: Paxi commits to an in-memory store, etcd fsyncs
  its WAL before it acknowledges a write. E2's no-fsync etcd cell measures
  the size of that gap instead of hiding it. CometBFT's built-in `kvstore`
  application keeps its application state in memory (ch1 cites the v0.38
  documentation).
- Client routing differs: jetcd sends writes round-robin over all nodes, so
  most of them take an extra forward hop to the leader; Paxos enters
  through one node. E2's leader-pinned etcd cell measures the hop.
- CometBFT latency includes the wait for block inclusion (§2).
- The systems are compared at equal *relative* load (`rate_pct`), not at an
  equal absolute rate, except in E4, where Paxos and EPaxos share one
  absolute rate.
- CPU-normalized throughput (§2) is a supporting metric: it explains
  throughput and is correlational, never a cause.

**External**:
- One datacenter, one VM class, 3–7 node clusters — results generalize to
  LAN deployments of small clusters, and the thesis says exactly that; WAN
  behavior is discussed via the papers (PaxiBFT's WAN results), not claimed
  from our data.
- Four systems are measured (D19). Kafka (KRaft and ZooKeeper) and HotStuff
  are covered from the literature, so no number of ours speaks for them.
- One implementation per protocol: a result is about etcd v3.4.30, Paxi's
  Paxos and EPaxos, and CometBFT v0.38.17, and about the protocol only
  through them.

**Statistical conclusion**: R = 6 to 8 gives wide intervals by design, so the
claims rest on effect sizes (Cliff's δ) with raw points and order-statistic
CIs, not on p-values; the only test is E4's, at 20 runs per cell (§3).

---

## Honest review of this methodology

Its strongest elements are the ones borrowed from people who got burned
before us: coordinated-omission correction, histogram pooling instead of
percentile averaging, automated validity gating with corroborated fault
ground truth, and estimation-first statistics at small n. Its known
weaknesses: R = 6 to 8 keeps a hypothesis test nearly decorative even with
Holm correction, so only E4 (20 runs per cell) is tested (the CIs carry the load — if the pilot shows high variance,
the honest responses are more runs before the campaign starts, or wider claims, not smaller p-values);
the saturation-search procedure has a stopping-rule subjectivity that the
pilot must pin down numerically before the campaign; the fault-ground-truth
check depends on scrape intervals (5 s), so failover *validation* is coarse
even though failover *measurement* is client-side and finer — it is the time
from the fault mark to the first commit after it, so its resolution is the
open-loop inter-arrival time 1/rate (there is no separate probe lane), and
when hung writes fill the in-flight window it is set by our own 5 s client
bound, not by the system (plan R8 records this as `failover_censored`) — the
two roles must not be conflated when writing; and the Prometheus
explanation layer's story is correlational — the thesis may say "consistent with a
leader CPU bottleneck," not "caused by," unless a targeted follow-up run
(e.g., leader pinned to a smaller instance) is added. Finally, this document
inherits the plan's honest dependency: none of it produces reliable data
until the WS3 calibration gate — harness vs established tools on the same
cluster — has been passed and its deltas written down.
