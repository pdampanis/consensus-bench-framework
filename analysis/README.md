# analysis/ — the offline analysis pipeline (M6.4 foundation)

`analyse.py` (Python 3.12, the version it is tested on; stdlib only for
the CSV tables. `pip install -r requirements.txt` adds the pooled
percentiles, `--write-meas` and the PDF figures; those pins, a full freeze,
need Python >= 3.12) turns a collected results
tree into per-run and per-cell CSV tables, the thesis figures and the
values of `thesis/data/measurements.tex`. It is the in-repo successor the
F15 finding asked for.

```bash
python3 analyse.py --selftest                 # end-to-end check, no inputs needed
python3 analyse.py ~/thesis-archives/campaign/<UTC>/results --out analysis-out
python3 analyse.py ~/thesis-archives/campaign/<UTC>/results --out analysis-out \
    --rates ~/thesis-archives/campaign/<UTC>/results/rates.json \
    --write-meas ../thesis/data/measurements.tex   # plan 3.3 / 7.1
```

`--rates FILE` is the pilot's `rates.json` (`scripts/step_test.py rates`),
the file `gen_plan.py` made the campaign plan from. Without the flag the
analysis uses `<results_root>/rates.json` when that file exists (where the
archive keeps it) and says so in a NOTE. When `SHA256SUMS` lists the
archive's `rates.json`, the file given with `--rates`, wherever it lies,
must have the same sha256, or the analysis refuses; when it lists none, a
WARNING says that nothing shows the file is unchanged. It is tied to the
archive by the r_max cells: every included
run at `rate_pct` 100 must have run at exactly the `r_max` of its system
and size, or the analysis refuses (exit, nothing about capacity written).
A malformed file (an entry without `r_max`, `window`, `p99_us`, `run_id`,
`next_rate` or `dips`, or a `next_rate` not above `r_max`) is refused too.

A run enters the tables only if all of these hold (plan task 3.1):
`environment=aws`, `status=complete`, the manifest declares
`duration_secs`, `warmup_secs` and `run_id`, `validity.json` says
`"valid": true`, `plan.tsv` lists its `run_id`, the run has `latency.csv`,
`throughput.csv` and `latency.hlog`, and `SHA256SUMS` lists every file the
analysis reads from the run (manifest, validity, latency, throughput and
both .hlog files, `metrics/node_cpu.csv`, `metrics/cmt_height.csv`,
`outcomes.csv` and the names in
`events/`) with a
matching sha256. A `plan.tsv` without a `run_id`
column is an error.

One exception (`docs/PREDICTIONS.md` 1.1, "a trial without recovery is not
lost"): a cluster that never recovers can fail the gate `fault_ground_truth`
for that reason alone. A fault run with `"valid": false` counts as a trial
that never recovered when all three hold: `fault_ground_truth` is its only
failed gate; no write commits later than 5 s after the mark (the rule below,
from `outcomes.csv`); and `events/` has a `die` event of the target
node's container (CometBFT: the node that `plan.tsv` names; etcd, where the
plan says `leader`: the container of the `docker kill` event). Every other
condition above still applies. The trial is in n and in the failover values
and gaps of its cell, and in no throughput, latency or CPU value. It is
never silent: `failover_only` in `runs.csv`, `failover_gate_n` and the
`warning` in `cells.csv`, and the source of every failover value in
`meas.csv` name it. The other excluded fault runs that have a fault mark
stay out: `excluded_fault_runs` in `cells.csv` lists each with its failed
gates, its `failover_ms`, why it does not count as never recovered and the
kill and die events, and the `warning` names those that show no recovery. The `warning` also names a trial whose
`failover_ms` is absent from the manifest, or null although writes commit
after the mark.

Commits only within 5 s of the mark are not a recovery (`docs/PREDICTIONS.md`
1.1, for every system): they can have been in flight at the kill. Such a
trial counts as never recovered, also when it has a `failover_ms`. When the
files do not show on which side of the limit the last commits fall, the trial
is undecided: it is in no failover value and no gap, and not in the minimum
number of trials. `recovery` in `runs.csv` gives the end of each fault trial
(`recovered`, `censored`, `never`, `undecided`), and the `warning` names every
trial that this rule decides or leaves undecided.
`plan.tsv` and `SHA256SUMS` are read from the results root, else from its
parent (the archive directory). `--include-env ENV` (repeatable) also admits
runs of another environment, e.g. `compose` for the dress rehearsal. Never
use it for thesis figures.

A run first deletes its own output files (the ones listed below) from
`--out`, so the same command can run again and an old table or figure never
looks new. Every other file in the folder stays.

Outputs in `--out` (statistics per D28):
- `runs.csv` — one row per included run: identity, throughput mean + CoV,
  latency.csv percentiles, `timedout_n` and `timedout_share` (from the two
  .hlog files; 3 significant figures), the manifest's outcome fields
  (`committed`, `rejected`, `indeterminate`, `omitted_by_schedule`,
  `timed_out_after_warmup`, `p99_success`, `p99_all`, `non_committed_rate`,
  `first_cause_*`, `failover_censored`; blank = not measured), failover_ms,
  and for fault runs `fault_injected_at_ms` (the mark: the return of
  `docker kill`), `kill_to_mark_ms` (the lag: the mark minus the docker kill
  event of `events/`. The event has whole seconds, so the true lag is up to
  1 s smaller. `failover_ms` starts at the mark, so it does not include the lag,
  and commits between the kill and the mark are in no `post_*` column), the longest
  zero-commit gap of the fault and the count of such gaps in
  [warmup, duration), `zero_gap_censored` (no commit follows the last
  gap, so the longest gap is only a lower bound; a gap still open at the
  end of the window ends at the first drain-tail second with a commit),
  `zero_gaps_s`
  (every gap of the fault in time order as `start:length` in seconds, a
  censored last one marked `>=`), `zero_gaps_premark_s` (the gaps that end
  before the second of the kill: they are not gaps of the fault
  and enter none of the other gap columns; a gap that reaches the kill's
  second does, with its whole length. The second of the kill is that of the
  docker kill event, not before the manifest's `fault_at_secs` and not after
  the mark. Without the event it is `fault_at_secs`, else the mark, and the
  cell's `warning` names the run), `zero_gap_note` (the resolution:
  the gaps count whole seconds without a commit, so k s stand for a stall
  of more than k and less than k + 2 s, and a lower bound `>=k` for one of
  more than k s; it says when the longest gap is
  below `failover_ms`, which is exact to the ms) and, from
  `outcomes.csv` with the manifest's `fault_injected_at_ms`, the outcome
  classes after the mark, to the end of the file, drain tail included
  (blank without `outcomes.csv`). The file has whole seconds; with s the
  second that contains the mark: `post_mark_rejected` /
  `_indeterminate` count from second s on (the complement of R7's
  pre-mark window), `mark_second_committed` is second s alone (its commits
  can be from before the kill), `post_mark_committed` counts from second
  s + 1 on, `post_5s_second_committed` is second s + 5 alone (it contains
  mark + 5 s, so its commits can be on either side of it) and
  `post_5s_committed` counts from second s + 6 on: every one of these is
  more than 5 s after the mark (H-CFT-1b).
  `cpu_agg_pct` and `tpcpu` (plan 3.4, a supporting
  metric): the aggregate CPU % of the cluster's consensus nodes from
  `metrics/node_cpu.csv` (per node the busy fraction averaged over its own
  vCPUs, so 100 % = one whole node; summed over nodes), using only the
  samples whose 30 s rate window lies wholly in the measured window
  (t in [start + warmup + 30, start + duration]), and the mean throughput
  per CPU %. The cluster's nodes are the hosts named by
  `events/<host>.txt` (the harness writes one per SUT node; the host is the
  node's private IP, Prometheus's `instance <ip>:9100`). Blank (unknown,
  never a partial sum) when there is no CSV, `events/` does not name
  `cluster_size` hosts, or a node has under 80 % of the window's expected
  samples (one per 5 s export step). Per node (H-CFT-1a): `cpu_node_pct`
  (`host=CPU %` for every consensus node, same window and rule),
  `cpu_busiest_host` / `_pct`, and where the leader is known
  `cpu_leader_host`, `cpu_leader_pct` and `cpu_follower_max_pct` (the
  busier follower); `cpu_leader_basis` says how the leader was found or
  why not. Only Paxos's leader is known: node 1 (the probe write makes
  endpoint 0 the leader; D33), and node k is the k-th lowest private IP
  (infra/aws/main.tf); a `thesis-<sys><k>` container name in `events/` that
  contradicts that order leaves it unknown. etcd's leader is
  in `metrics/etcd_is_leader.csv` (exported since 17 Dec), which the
  analysis does not read, EPaxos has none, CometBFT's
  proposer rotates: for them only the busiest node is reported.
  `block_interval_ms` (H-BFT-1, CometBFT steady runs): the mean block
  interval over the measured window, from `metrics/cmt_height.csv`. Per
  series (one validator of one chain) the blocks between its first and
  last sample in [start + warmup, start + duration] over their time
  span; the run's value is the median over the series that cover the
  window to within one 5 s step at both ends and grew. Resolution: one
  block at each end. (`cmt_block_intvl.csv` is the mean block interval
  per validator over each 30 s window, `rate(_sum[30s]) / rate(_count[30s])`
  of CometBFT's `block_interval_seconds` histogram; a window with no block
  gives 0/0, which PromQL returns as NaN. The analysis does not read it.)
- `cells.csv` — one row per cell. A cell is (system, scenario, size,
  conflict, rate, rate_pct, durability, client_routing, warmup, duration,
  environment, exp): a variant, a different run length, another
  environment or another experiment (plan.tsv's `exp`) is never pooled
  with the default. E4's runs at Paxos's E1 rate are therefore their own
  cell. Columns: n
  and a `warning` when R < 6, when planned runs are missing or when builds
  are mixed; for throughput, per-run p50, per-run
  `p99_success` (latency.csv) and, when every run has them, per-run
  `p50_all` and `p99_all` (R4's all-outcomes values: the manifest's, else
  from the run's two .hlog files) the median, its order-statistic 95% CI (`ci_coverage` is the exact coverage; R = 6 to 8
  gives [min, max] at 96.9 to 99.2%) and the raw points; the **pooled** percentiles
  `lat_*` from the merged `latency.hlog` files (percentiles are never
  averaged), then `lat_all_*` (merged with `latency_timedout.hlog`;
  timed-out values are lower bounds), `timedout_n` and `timedout_share`;
  `tpcpu_*` (median, CI, points) when every run has it;
  `cpu_busiest_*` when every run has per-node CPU, and `cpu_leader_*` /
  `cpu_follower_max_*` when every run also names its leader;
  `block_interval_*_ms` when every run has a block interval; failover
  counts (`failover_reported_n`: recovered; `failover_censored_n`: a
  recovery time that the client's full window set; `failover_unreported_n`:
  never recovered, i.e. no write committed later than 5 s after the mark,
  whatever `failover_censored` says; `failover_undecided_n`: undecided, in
  none of the values that follow),
  median and p95 (the ⌈q·n⌉-th smallest over
  the decided trials, so the median of an even n is the lower middle one; `inf`
  when that trial never recovered), and `failover_ci_lo_ms` /
  `failover_ci_hi_ms`, the order-statistic 95 % CI of the median (at 30
  trials the 10th and the 21st time, coverage 95.7 %; an end that lands on
  a trial without a recovery time is `inf`; blank with fewer than 6
  trials). A censored failover
  (`failover_censored` with a time) is never shown as a
  recovery time. The longest zero-commit gap of the fault over trials:
  `zero_gap_median_s` (the ⌈n/2⌉-th smallest), `zero_gap_ci_lo_s` /
  `_hi_s` (the order-statistic 95 % CI, blank when R gives none),
  `zero_gap_points_s`, `zero_gap_censored_n` and `zero_gap_note` (the
  resolution, and how many trials have a longest gap below their
  `failover_ms`); a value that is only a
  lower bound is marked `>=`. `zero_gaps_all_s` / `zero_gaps_all_n`: the
  whole gap distribution, every gap of the fault of every decided trial, sorted (CometBFT stalls
  at each turn of the dead proposer, not once). H-CFT-1b:
  `post_5s_trials_n`, the trials that commit a write more than 5 s after
  the mark (`post_5s_committed` > 0, or `failover_ms` > 5000);
  `post_5s_undecided_n`, the trials that the files cannot decide (their
  only later commits are in second s + 5 and `failover_ms` does not place
  them, or no `outcomes.csv`); every other trial counts as no recovery,
  also when writes commit within the 5 s; `post_5s_committed_points`, the count per trial (`?` =
  unknown). A trial with no `failover_ms` and no such commit is in neither. A fault cell has its planned trial count
  (E5 Paxos: 3), so it gets no R < 6 warning. Every cell with fewer
  analysed runs than `plan.tsv` schedules for it says so in `warning`
  (`n=7 of 20 planned runs`), and a fault cell below the minimum of
  `docs/PREDICTIONS.md` 1.1 (20 trials for etcd and CometBFT, 3 for Paxos)
  adds "a limit on the median is Not testable". Beside it stands every
  trial that refutes a threshold "any valid trial ...", because one is
  enough below the minimum too: "k of n trials never recovered" (etcd,
  CometBFT) or "commit later than 5 s after the mark" (Paxos). Runs of one cell that differ in `harness_version`,
  `image` or `config_hash` are pooled, with a `warning` that names the
  values and counts ("mixed image: ..."); `runs.csv` has the three fields
  of each run. (Two builds of the harness with one version string look the
  same here.)
- `comparisons.csv` — every pair of cells that differs in exactly one of
  system, conflict, durability, client_routing: Cliff's delta and the raw
  points of per-run p50 and p99. Two systems pair at equal tolerated
  faults f (crash-fault n = 2f + 1, Byzantine n = 3f + 1: etcd, Paxos and
  EPaxos at n = 3 with CometBFT at n = 4; etcd n = 5 with CometBFT n = 7),
  within E1 or E3, with the load matched on `rate_pct` at every load level
  (% of each system's own r_max; the absolute rate when a cell has none),
  or within E4, at the one shared absolute rate (`basis`); routing,
  durability, size, run length (max(120 s, 15000/rate) follows the rate)
  and the field that does not match the load differ by design and show as
  `<field>_a` / `<field>_b`. Other
  factors pair only when every other field is equal, within one experiment
  or for an E2 variant against E1's cell. `source` is `all` when
  every run of both cells has an all-outcomes percentile (the manifest's
  `p50_all` / `p99_all`, else computed from the run's `latency.hlog` +
  `latency_timedout.hlog`), else `success` (latency.csv). The E4 test
  never uses `success`: a pair without all-outcomes values gets a
  `warning` row ("E4 test refused") instead of a test. Mann–Whitney U with
  Holm correction only for Paxos vs EPaxos in E4 (the `exp` column of
  plan.tsv); the Holm family is that pair's two tests
  (p50, p99); p-values carry 3 significant figures. `timedout_share_a/_b`
  stand beside the percentiles. An E4 cell with no partner gets a
  `warning` row, also printed to stderr.
- `capacity.csv` (with `--rates`) — one row per system and size of
  `rates.json`: `f`, `r_max`, `next_rate` (the first ladder step above it,
  which did not qualify), `window`, `p99_us` (the p99 the window was
  computed from: the largest over the qualifying steps, so it can come
  from a step below `r_max`), `p99_step` (the step it came from; empty for
  a `rates.json` written before `step_test.py` recorded it), the pilot
  `run_id` (the run at `r_max`), `dips`,
  `checked_runs` (included campaign runs that held this r_max),
  `ratio_to_smallest` (r_max over the r_max of the smallest size of the
  same system, RQ5) and `vs_smallest`, the one-step verdict. Capacity
  comes from the pilot only: in a valid run at 100 % at least 99 % of the
  planned ops commit on schedule and the backlog grows by at most 1 % of
  them (the rate check), so the campaign's r_max cells show that r_max held and cannot compare capacities (review H1).
- `capacity_pairs.csv` (with `--rates`) — each larger size against the
  smallest size of its system (`kind` size) and two systems at equal f
  (`kind` equal f): both r_max and next_rate, the ratio and the `verdict`
  of a against b. A capacity difference is claimed (`higher` / `lower`)
  only when the two r_max are at least one ladder step apart: the larger
  r_max is at or above the other ladder's `next_rate`, so the two limits
  cannot be equal. Otherwise `within one step`. (The ladder rounds to
  whole ops/s, so one step is not always x 1.25: 1250 -> 1562.)
- Not computed (H-BFT-3): how the CometBFT failover time depends on the
  stopped validator's place in the proposer rotation. The harness does not
  record which validator was the proposer at the kill, so the spread of
  the failover ECDF and the spacing of the gaps are descriptive only.
- `failover_ecdf.csv` — the failover ECDF per fault cell; an unrecovered
  or censored trial counts as +inf, so the curve stops below 1.
- `excluded.csv` — every excluded run WITH its reason. Nothing is dropped
  silently, ever. Two directories that claim the same `run_id` are both
  excluded ("duplicate run_id"). A `plan.tsv` row with no `manifest.json`
  under the tree (killed, or skipped once its retry budget was spent) is
  listed too: `<run_id>: no run directory ...` with an empty `dir`, or
  `<run_id>: planned, no manifest.json ...` with its partial directory.
  The journal (`journal.jsonl`) says what happened to it. A planned cell
  none of whose runs was analysed has no `cells.csv` row, so it is a
  WARNING ("planned cell ...: no analysed run").
- `figures/*.pdf` (needs matplotlib) — `fig-saturation` (the r_max cells
  of E1 and E3: left, each run's achieved rate as a % of r_max beside the
  offered 100 %, so it shows that r_max held in every run; right, each
  run's all-outcomes p99 at r_max with the median as a bar, open where it
  is a lower bound; a cell with an unknown value is left out with a NOTE.
  It shows no absolute throughput and compares no capacities), `fig-failover-ecdf`,
  `fig-e4-conflict` (per-run all-outcomes p50 against the conflict rate;
  a cell is left out, with a NOTE, when a run's value or its lower-bound
  status is unknown); with hdrhistogram also `fig-tput-latency` (E1
  throughput against the pooled all-outcomes p99) and
  `fig-latency-percentiles` (the pooled E1 distribution at 75 % of each
  system's own r_max). A latency that lands on timed-out operations is an
  open (white) marker, explained in the legend, and a non-zero timed-out
  share is in the series label. With `--include-env` every figure carries
  "NOT THESIS DATA (<env>)".
- `meas.csv` (with `--write-meas`) — one row per register key: `filled`
  with its value and the cell it came from, `pending` with the reason, or
  `untouched` (no rule).

`--write-meas FILE` rewrites, in place, every register line whose key has
an analysis rule, keeping the rest of the line: a key it computes becomes
`\declaremeasurement{k}{v}` (a rerun rewrites the value), and a key it
cannot compute becomes (or stays) `\pendingmeasurement{k}`, its reason in
`meas.csv`. A value typed by hand on a key with a rule is therefore
overwritten, or reset to pending; only a key no rule covers is left as it
is (`untouched`). It never adds or removes a line, so
no key is declared twice. It reads the register as `thesis/tools/data-check.py`
does (every declaration on every line, comments stripped, `\%` kept) and
refuses, with the file untouched, a declaration not at column 0, two on
one line, a value whose braces do not close on its line, or a key
declared twice. Values have 3 significant figures; latency keys
are the pooled all-outcomes percentiles in ms, printed as a lower bound
`\ensuremath{\geq}X` when the percentile lands on timed-out operations
(at or above the smallest timed-out value); `.timedout` keys the timed-out
share of the same pooled histograms, in %; `.tput` keys the median of
the per-run mean throughput in the r_max cell (it shows that r_max held,
not capacity); `pilot.rmax` and `pilot.window` keys the pilot's values,
exact integers (`--rates`); `pilot.ratio.<system>.n<small>n<large>` the
r_max of the larger size over that of the smaller, 3 significant
figures, its one-step verdict in `meas.csv`'s source;
`pilot.verdict.<system>.n<small>n<large>` that verdict as text: "lower by
at least one pilot step", "higher by at least one pilot step" or "within
one pilot step" (the larger size against the smaller);
`scaling.<system>.dropn<small>n<large>pct` the fall of the pilot's r_max
from the smaller size to the larger, in % of the smaller (never the r_max
cells' throughput: the load generator never offers more than r_max). A pilot key is
pending without `--rates`, or when no included campaign run held that
r_max; `.tpcpu` keys the median
of the per-run `tpcpu` in the r_max cell; `<sys>.cpu.leader|follower.n<k>.rmax`
the median of the leader's / busier follower's CPU % in the r_max cell,
and `e1.delta.cpu.<sys>.leader` Cliff's delta of the leader against the
busier follower (pending unless every run has per-node CPU and a known
leader); `<sys>.blockintvl.n<k>[.rmax]` the median of the per-run mean
block interval in ms (pending unless every run has one); `delta` keys Cliff's delta
over the per-run percentiles (`e2.delta.<m>.nofsync.paxos`: E2's
no-fsync etcd against E1's Paxos); `pholm` the Holm-corrected E4 p-value;
`env.fsync.p50` / `env.fsync.p99` / `env.rtt` the testbed, in ms, from
`<archive>/provenance/node_facts.tsv` (scripts/node_facts.sh, measured
once when the machines are built): the median over the nodes of each
node's fsync percentile, and the median of every node-to-node ping
average. That file lies outside SHA256SUMS (collect.sh seals results/
only), so these keys fill only when every included run's manifest
`hw_fingerprint_record` matches the file's fingerprint of each node, and
no value is NA; `e2.flushshare.<m>` (H-CFT-2b) the share, in %, of the gap between etcd
and Paxos (E1, 75 %) that E2's no-fsync etcd closes, (etcd - no-fsync) /
(etcd - Paxos) on the medians of the per-run values (all outcomes when
every run of the three cells has them, else committed), and `.lo` /
`.hi` its interval: the extremes of the share when each of the three
medians moves within its order-statistic CI (etcd's median takes one value
at a time in both gaps); the three CIs hold together with probability at least
1 - 3 x 2/64 = 90.6 % at R = 6, 97.7 % at R = 8 (Bonferroni; not a 95 % interval). The
share is pending when etcd's median is not above Paxos's, and `.lo` /
`.hi` when the CI of that gap reaches 0 (the share is unbounded).
Each key reads the cell of its own experiment (plan.tsv's `exp`). A key stays
pending, with its reason in `meas.csv`, when no cell or several cells
match, or R < 6 (not for `failover.gap`: E5's planned trial counts, Paxos 3).
`<sys>.failover.p50` and `.p95` are the median and the 95th percentile of
the failover time over all decided trials, in ms, and `<sys>.failover.p50.lo` /
`.hi` the median's order-statistic 95 % CI (`failover_ci_*_ms` of
`cells.csv`). One of them that lands on a trial
that never recovered or was censored (`inf` in `cells.csv`) is a result:
it prints `unknown`, and its source in `meas.csv` counts those trials.
`failover.gap`
keys carry their unit: `3\,s`, or `\ensuremath{\geq}120\,s (3 of 3
censored)` when the median is only a lower bound, or `\ensuremath{<}2\,s`
when it is 0 (every whole second from the kill on has a commit, so the stall
is shorter than 2 s; the CSV tables and the source keep the counted 0). It refuses `--include-env` (only
aws runs are thesis data) and a results tree from which no run was
included (the wrong folder would reset every key), and needs hdrhistogram.

The committed sample (`../docs/examples/sample-results`) is a laptop run
with no `validity.json`, `plan.tsv` or `SHA256SUMS`, so the rules above
exclude it — that is the point: laptop data never enters a figure.
