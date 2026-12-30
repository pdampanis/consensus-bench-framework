# PROJECT STATE — the single driving document

**This is the only document that drives the project.** Decisions, open
issues, pending work, and the route to `main` all live here. Everything else
in `docs/` is *reference* — consulted when this file sends you there, never
the thing you plan from. If this file and a reference file disagree about
what to DO, this file wins; if they disagree about a METHOD, the reference
wins (see §8).

## 0. State on 2026-12-25 (read this first; §4 and §5.0 are current, the rest of §§2–6 predates it)

**Update 2026-12-30: Chapters 5 to 8 and both appendices were reviewed again and
corrected.** Each had an outside review, a check of every point against the
source, and a second review by a fresh reader. What changed in substance: the
results that stood in Chapter 5 moved to Chapter 6; Table 6.11 has 14 rows (five
agree, six differ, three cannot be compared); the series of Buchman with 32 vCPUs
ran in a global network (list of figures of that source, p. x), which Chapters 4,
6, 7 and 8 now say; Example B of Chapter 7 says that no run tested a restart
after a power cut; Chapter 8 is about a quarter shorter; the picture of the AWS
console is now in Appendix A. `scripts/audit/` checks an archive with code that
is separate from `analyse.py`. No measured value and no outcome changed. The
copies of Chapters 1 to 4 that the supervisor received on 29 Dec hold the older
sentence on Buchman (Chapter 4).
Later the same day one reader read all 171 pages in one go and found no wrong
number. Corrected after it: both abstracts and Section 7.1 name the debug log of
Paxi beside its data in memory; the highest rate of Paxos is called a lower bound
everywhere; Table 6.2 marks the first ladder of EPaxos with ≥; Section 6.5 gives
δ for the pair at f = 2; the Greek cover has the surname of the supervisor as her
own CV writes it. Open on the front pages: two committee members and the date of
the examination.
An outside review of the whole thesis followed (`49f2a6c`, 171 pages). Corrected
after it: Table 7.3 names the source for the two phases of PBFT and counts one
silent leader; Section 6.2 says when the memory of node 2 filled up after the
Paxos kill of block 8; Chapter 3 names partial synchrony. No measured value and no
outcome changed. The supervisor receives the thesis chapter by chapter: Chapters 1
to 4 were sent on 29 Dec, Chapter 5 is next.

**Update 2026-12-29: Chapters 1 to 4 were reviewed again and corrected
(`474eb6f`, 175 pages).** Each chapter had an outside review, a check of every
point against the source, and a second review by a fresh reader. What changed in
substance: the replicas of Paxi's EPaxos can execute conflicting writes in
different orders and end with different values, shown by a test on the pinned
source, so Chapters 3, 5, 7 and 8 now say it (how often it happened in the E4
runs was not measured); etcd proposes each request on its own and the entries
share a flush; PaxiBFT was measured with 4 to 20 nodes; the lock of
Tendermint follows Buchman 2016. No measured value changed. The copies of
Chapters 1 and 2 that the supervisor received on 24 Dec hold the older
sentences, and six runs per configuration where the campaign made eight.

**Update 2026-12-28 (evening): the measurements are finished and the English
thesis is complete.** The campaign ran on AWS on 27 Dec (279 runs, 271 valid),
the last tests ended on 28 Dec, and all AWS resources were deleted on 28 Dec,
06:54:09 UTC. The results are in Chapter 6, the deviations in
`docs/PILOT_CHANGES.md`, and the way to repeat everything in
`docs/REPLICATE.md`. Chapters 1 to 8 and Appendices A and B were reviewed one
by one and then read once from start to end (`42e3a34`, 176 pages). Still open:
the comments of the supervisor and the author, the examination committee and
date, the Greek chapters (after 15 Jan 2027, D26), and how a reader gets the raw
data. (30 Dec: no source of the English text is marked U any more. Little 1961
was read. For the tests, Arcuri and Briand 2011 and Demšar 2006, both read, are
cited instead of Mann and Whitney 1947 and Holm 1979, which could not be
opened.) The paragraphs below are older and stay as history.

**Update 2026-12-25: all cloud runs move from Hetzner to AWS (D54, §4).** The
account limits are no longer an open step: the AWS quota is 32 vCPUs and the
shape needs 18 (24 since 26 Dec, D60). The AWS Terraform and scripts are on `main` (D54, D55). Still
open before anything is billed: the account steps (G2 was accepted on
26 Dec, and the predictions are frozen since 26 Dec, `6d27db6`; the list
"Left before the AWS canary" below).

**The canary ran on real AWS on 26 Dec 2026** (`eu-north-1c`, 01:06–01:44 UK,
jar of `2fdd276`, seed 20261226; functional evidence, never thesis data). Three
applies had failed before it (D58). Preflight 66 of 66. 7 of 7 runs complete, 0
retries, every gate PASS or NA; 289 files collected and checked, `SAFE TO
DESTROY`; `analyse.py` read 7 runs and excluded 0. Seven equal nodes (Xeon
6975P-C), `fsync` median 107–130 µs, round trips 0.25–0.44 ms, no network limit
reached. `clock_sync` = 1 in all 3186 samples, estimated error at most 0.023 ms
(so D35 is applied). After the Paxos kill nothing committed (17,990 writes timed
out) and the two other nodes ran at 99 % CPU until the teardown, as on the
laptop; its log collection took about 9 minutes.

**G3 ran three times and missed the 15 % band for etcd each time (26 Dec:
twice after the canary, 02:07–02:39 UK, and at the start of the pilot session,
13:44–13:57). After the first two the author decided to go on (13:21 UK, D59): the band stays, the
miss is reported, and every run records its own send delay.** All six
harness runs are valid. All rounds are reported:

| Round (UTC) | etcd p50, harness / native | Paxos p50, harness / native | Throughput ratios |
|---|---|---|---|
| 02:06:58 | 0.968 / 0.792 ms = **1.222** | 0.836 / 0.744 ms = 1.124 | 0.999, 1.000 |
| 02:25:35 | 1.001 / 0.839 ms = **1.194** | 0.700 / 0.651 ms = 1.075 | 1.000, 1.000 |
| 13:44:25 | 1.080 / 0.859 ms = **1.257** | 0.825 / 0.768 ms = 1.075 | 1.000, 1.000 |

Round 3 is also outside 0.8–1.25 for etcd. It is the first with the send delay in
the run: p50 0.073 ms (etcd) and 0.066 ms (Paxos). Counted from the real send,
Paxos matches its own tool (0.758 / 0.768 = 0.987) and etcd stays 16 % above
(0.998 / 0.859 = 1.162). So the schedule explains the whole Paxos gap and 0.08 of
the 0.22 ms of etcd. The rest points to the Java client at a low rate: on the
laptop, against one local cluster with its data in memory (functional evidence
only), its median from the real send was 0.05–0.08 ms above that of etcd's tool
at 225 writes/s and 0.06 ms below it at 2,000/s. The mechanism is not known. G3
runs once more at 75 % of etcd's measured maximum.

Rounds 1 and 2: the etcd gap is there at every percentile (p10 +0.12 to +0.13 ms, p99 +0.25 to
+0.26 ms). Measured cause: the schedule thread wakes late, p50 0.098 ms (p10
0.070, p99 0.172), measured on the AWS loadgen with a separate probe of the same
loop at 225/s, not inside a run. About 0.07 ms of the etcd gap has no proven
cause; Paxos has no such rest. So the harness adds more to etcd (0.16–0.18 ms)
than to Paxos (0.05–0.09 ms), which can bias H-CFT-2 (b), the one prediction that
divides by the etcd–Paxos gap. Archives: `~/thesis-archives/g3/`, 99 files each,
sealed; round 1 ran with the jar of `2fdd276`, round 2 with that of D35. Neither
jar recorded the send delay, so `g3.py` prints "not recorded" for these rounds.

**Last verified: 2026-12-26.** `mvn21 clean verify` on `e075c31` plus the send
delay record (D59), finished 13:35 UK: **`Tests run: 550, Failures: 0,
Errors: 0, Skipped: 0`**, BUILD SUCCESS, 06:39, shaded jar built; all nine
goldens unchanged and matching `.goldens.sha256`. Before it, `5edf4dd` plus the
stricter clock gate (D35): 546 tests, 0 failures.
**The pilot and the campaign need a jar with the clock gate of D35:** an older
jar judges the clock by the kernel offset only.

**Rehearsed on the fake cloud with the AWS scripts** (25 Dec, 21:55–22:16 UK;
functional evidence only; `/space/cbt-rehearsal-out/aws-2026-12-25/`), with a
jar from before D55 and while the scripts of `a529a11` were being committed:
the 7 canary runs, collected and checked: 281 files match, 7 of 7 runs, `SAFE TO DESTROY`. All 7 runs FAIL
`clock_discipline` (9.3–11.2 ms, limit 5 ms: the laptop's clock).
`tendermint-n4-r75-b1` ended as failed twice (errors 10.17 % and 1.37 %).

**Repeated from `main` at `3d94862` with its own jar** (25 Dec, 23:07–23:26 UK;
`/space/cbt-rehearsal-out/main-2026-12-25/`): 289 files match, 7 of 7 runs
complete, `SAFE TO DESTROY`; `clock_est_error.csv` in every run and
`host_state.txt` for all 9 VMs. All 7 runs FAIL `clock_discipline` (13.2–19.6 ms,
the laptop's clock); the kill runs of etcd and Paxos FAIL `loadgen_cpu` (9 VMs
share one laptop). Two rows needed their retry: 2.37 % (etcd, before the kill)
and 1.64 % (CometBFT) of the writes did not commit. After the Paxos kill run the
teardown of two containers timed out (30 s), as on 17 Dec; the next run swept
them.

The gate before it: `mvn21 clean verify` on `566892d` (D50, the
infrastructure review), 19:32–19:41 UK: **`Tests run: 540, Failures: 0,
Errors: 0, Skipped: 0`**, BUILD SUCCESS, 09:25, 53 test classes, shaded jar
built; all nine goldens unchanged and matching `.goldens.sha256`. D50 removed
one test (the Kafka agent download); the gate on `1eb8b9e` (all Java review
fixes, D47–D49) had 541.
Four independent reviews of D47–D49 (CR-A to CR-D);
their MUST and SHOULD points are fixed.

**Changed after that gate, on 22 Dec** (scripts and analysis only, no Java): the analysis
fixes and the 5 s rule (D51, D52), and the review of the Hetzner steps:
`collect.sh` works after the dead-man switch has deleted the nodes,
`install_deadman.sh` names a VM whose SSH call dropped. Checks after a change
in `analysis/` or `scripts/`: `python3 analysis/analyse.py --selftest` (with
and without hdrhistogram) and `scripts/test_ops.sh`; the second also covers
`step_test.py`, which imports `analyse.py`.

**Rehearsed on the fake cloud with the jar of 22 Dec** (22 Dec, 18:04–18:42 UK;
functional evidence only; `/space/cbt-rehearsal-out/d47/`):
- A plan of 5 runs in 2 blocks, all complete, 4 valid; the etcd kill run
  FAILs only `clock_discipline` (6.0 ms, the laptop's clock).
- `remote-run` beside the live plan was refused (cluster lock). The JVM was
  killed in the etcd `leader_kill` run; the relaunch skipped the finished
  run and repeated the cut one (retry, attempt 2 of 2). The kill came before
  the attempt had written files, so nothing moved to `failed-attempts/`.
- The watchdog collected each block once, at its end, with no false alarm.
- CometBFT ladder at the pilot's window (60 + 120 s): 80 ops/s qualifies
  (100 % on schedule, backlog growth 0.00 %), 200 does not (129 errors), 250
  does not (47 % achieved); `r_max` 80. One healthy step, not a rate of false
  refusals (D49).
- `packet_loss` 5 % on etcd: `container_restarts` passes (D48), and
  `fault_ground_truth` FAILs, because no leader changed. HotStuff n = 4 at
  1000 tx/s: a summary, `client_rate_misses` 0, logs kept.
- `verify.sh`: SAFE for the ladder; NOT SAFE for the plan, only for its
  check 3: this plan was written by hand, without a `rates.json`. The files,
  the 5 rows and the Prometheus snapshot are ok.

The E5 median failover time has an order-statistic 95 % interval (10th to
21st of 30 trials), the author's decision of 22 Dec; the reviewed thesis
chapters 1–5, 7 and 8 were merged at `20e80fb`.

The gate before it: `mvn21 clean verify` on `83cc079` (D47 alone), 22 Dec:
`Tests run: 524`, 0 failures, 08:51.

The gate before it: `mvn21 clean verify` on `ab35a37` (the rate
gate, D46), 13:14–13:21 UK: **`Tests run: 465, Failures: 0, Errors: 0,
Skipped: 0`**, BUILD SUCCESS, 07:12, 49 test classes, shaded jar built; all
nine goldens match `.goldens.sha256`. (A jar older than D46 writes no
`due_committed`, so every fixed-rate run would FAIL `rate_adherence`.) The
run before it, on `b63ce5d`, had 1 failure in 456, the known laptop flake
N3 (`KafkaPerfTestParityTest`).

The gate before it: `mvn21 clean verify` on `bbf2dd2` (the merge of
w/smoke: the exact open-loop schedule with its 10 ms end grace, D44, and G3,
D45), 22:16–22:22 UK on 18 Dec: `Tests run: 448`, 0 failures, 06:39.

The gate before it: `mvn21 clean verify` on `3348c1a` with the
calibration test of task 1.11 cut, 16:50–16:58 UK: **`Tests run: 431,
Failures: 0, Errors: 0, Skipped: 0`**, BUILD SUCCESS, 08:08, 48 test
classes (surefire reports), shaded jar built. Count read from Maven's own
summary line (F76). The two runs before it on the same tree (16:29, 16:43)
each had 1 error, the known laptop flake N3: `KafkaPerfTestParityTest` timed
out in `connect()`'s 10 s topic creation under load; the class alone on a
settled machine passed (1.34x). On the same tree: `analyse.py --selftest`
OK, `step_test.py --selftest` 31 cases, `gen_plan.py --selftest` 245 runs
and 23 cells, `test_ops.sh` all cases pass, and all nine goldens match
`.goldens.sha256`. (The run before the cut, on `main` at `3d2d6c6`: 432
tests, the one skip being that calibration test.)

Decisions taken since 14 Dec are D34–D52 and D54–D61 in §4. Open issues are in §5.0.

**Merged since 14 Dec** (`git log --first-parent --oneline 24b9069..main`):
- `f00fc76` `collect.sh` keeps failed attempts as evidence beside
  `results/`, with their own SHA256SUMS.
- `a7ca3da`, `9a05584` thesis only: Chapters 1–2 rewrite and final edits.
  `59f1883` docs only.
- `c6b1ef6` the pilot step test: `scripts/step_test.py plan` and `rates`,
  one D22 rule in Java and Python, ladder early stop, the `skipped.tsv`
  ledger, by-design skips in `verify.sh` (D37; review B-P fixes in).
- `89268a9` the seeded key stream; `key_seed` and `rep` in the manifest
  (D36; review B-K fixes in).
- `23be840` the pilot baselines (`campaign/pilot-baselines.yaml`),
  `step_test.py readout` (PROVISIONAL gate values and N1), runbook §8 pilot
  commands.
- `8f72041` the canary plan: `campaign/canary.yaml` and the fixed stand-in
  `campaign/canary-rates.json` (7 runs through `gen_plan.py`), runbook §8
  step 0.
- `3aeff8e` analysis for Chapter 5: equal-f pairing at every load level,
  capacity from the pilot `rates.json` with the one-step rule, leader CPU,
  flush share, CometBFT block interval, testbed fsync and RTT keys (D38;
  review B-A2 fixes in).
- `0b831af` the warm-up latency drift (edge medians, read-out) and
  `results/rates.json` in the archive, checked by `verify.sh` (D38, D39;
  review B-P6 fixes in).
- `d00d91a` the Compose smoke fixes 2.5-1 to 2.5-17, the retry budget across
  resumes, the tree lock, `analyse.py` lists planned runs with no data,
  `verify.sh` prints the missing row's journal reason (D34, D35, D41–D43;
  reviews B-S and B-R7 fixes in). **Two golden changes:** `3d7a4bc` and
  `f58c32b`.
- `3d2d6c6` the window from the largest qualifying p99 (`p99_step` in
  `rates.json` and `capacity.csv`), exact refusal-hint commands
  (`plan --ladder`) (D40; review B-R7 fixes in).
- `70b98c4` (after the gate; `scripts/step_test.py` only) `plan` refuses a
  `--ladder` it cannot use as given (review B-R7 R1, R3).

**Not on `main`:** `w/ch5` holds the Chapter 5 draft and the
`docs/PREDICTIONS.md` draft.

**The Compose smoke test (Phase 2.5) and the dress rehearsal (PLAN 4.1)
passed** on the fake cloud: 9 containers (loadgen, obs, 7 nodes), 17–18 Dec.
Laptop numbers are functional evidence only, never thesis data:
`analyse.py` excludes every run as `environment=compose`.
- **Smoke:** one baseline and one `leader_kill` per measured system at the
  campaign sizes, 12 rows. Every run directory has the manifest,
  `metrics/`, `logs/`, `events/` and `validity.json` with no gate SKIP.
  `verify.sh` printed SAFE TO DESTROY. The Paxos `leader_kill` run has 0
  commits after the kill (the registered F26 wedge). Many runs are invalid
  on the laptop (shared-disk stalls, loadgen CPU); the gates flagged them as
  designed.
- **Rehearsal:** a step test on Compose (with the "top step qualified"
  extension) → `rates.json` → `gen_plan.py` (31 rows: E1 at R = 2, one
  `leader_kill` per system with a leader, one run per E4 cell; warmup 10 s,
  measure 30 s) → `campaign-run --plan` → the loadgen JVM killed mid-row and
  launched again → collect → verify → analyse. Results: no row ran again
  after a complete attempt; `verify.sh` SAFE, check 3 (`rates.json`)
  included; `analyse.py` excluded every run by default and built all five
  figures with `--include-env compose`; a forced systemic failure
  (`--ssh-user nobody`) made the breaker abort with exit 2; `key_seed` and
  `rep` in all 31 manifests; `clock_sync` = 1 in every sample.
- **After the rehearsal**, the retry budget (D41) and the tree lock (D42)
  were each shown on the fake cloud: a row killed twice is skipped with
  "retry budget spent"; `verify.sh` says NOT SAFE for that row only, and one
  `accepted-missing.txt` line makes it SAFE; a second launch on one tree
  exits 1.
- **Rehearsal again on `9c676a3`, 19 Dec 00:31–02:40 UTC** (jar sha256
  `e8284a51…`, with the Java parts of D41–D44; D40 is in the scripts of the
  same commit), in the order of the campaign guide, with the compose
  inventory, warmup 10 s and measure 30 s: bring-up (bootstrap, images, obs,
  dead-man fixture dry run, preflight 42 passed, 0 failed, 8 skipped; 43, 0
  and 7 when it gets a plan), canary (7 runs, archive SAFE, all 7 invalid on
  `clock_discipline`), G3 (its defaults: 225 ops/s, 60 s + 120 s), the four
  E1 ladders at their default rates (12 of 14 steps per ladder do not divide
  10⁹), the CometBFT replan with a lower start, `rates`, `gen_plan.py` (31
  rows), `launch`, the JVM killed twice in one row and launched again,
  collect, verify, analyse. Results: etcd `r_max` 2441 (1562, 1953 and 2441
  have 0 unsent: D44 holds in the real flow); the second kill gives "retry
  budget spent (resume): 2 attempts", and the archive is SAFE after one
  `accepted-missing.txt` line (D41); a second `launch` and a second
  `campaign-run` on one tree each exit 1 (D42); every complete run has
  `omitted_by_schedule` 0; `analyse.py` excludes all 31 planned runs by
  default (29 as `environment=compose`, 1 failed, 1 missing). With
  `--include-env compose` it builds 4 of the 5 figures: no `leader_kill` run
  was valid. G3 exited 2 because the laptop's clock offset (6.1 and 8.5 ms)
  failed `clock_discipline`. **Not run:** the pilot baselines (9 runs,
  planned only) and the E3 ladders; G3 gave no valid comparison. Evidence:
  `/space/cbt-rehearsal-out/`.
- **Follow-up on the same jar, 19 Dec 10:46–12:13 UTC**, for three gaps of
  that rehearsal (fake cloud, functional evidence only):
  1. *Failover to the figure.* 8 `leader_kill` rows in the E5 shape (60 s
     warmup, kill at 120 s, 240 s). etcd and CometBFT have 2 valid runs each,
     and `analyse.py --include-env compose` writes `failover_ecdf.csv` and the
     failover figure with both curves. Both Paxos runs are invalid on
     `loadgen_cpu` (87.7 and 88.6 %): the fake cloud's nodes share one
     machine's CPU, and both survivors log EOF in a loop after the kill. 2 of
     the 4 final CometBFT runs failed `rate_adherence` (one by a
     block at the window's edge, one by that and 4 timed-out ops; the gate
     changed since, D46); one of them, and one Paxos run, also failed `clock_discipline`.
  2. *G3 with the clock offset inside the 5 ms gate.* Exit 1. Throughput
     ratios 1.000 and 1.000; median ratios 1.143 (etcd) and 1.740 (Paxos,
     outside 15 % and outside 0.8–1.25).
  3. *The runbook §8 replan for "no qualifying step"*
     (`--ladder tendermint=41,51,64,80`). With both trees, `rates` gives
     `r_max` 80, `next_rate` 100 and no dips.
- **Paxos `leader_kill` logs** (same follow-up): each survivor's docker log
  passes 2 GB about 4 min after the kill and rotates. The run folder is
  104–109 MB, and the log collection takes 6–8 min. The slowest dump took
  274 to 295 s, and the harness stops a dump at 295 s (`LOG_DUMP_DEADLINE`
  5 min, less 5 s). A stopped dump loses that log file, not the run, and no
  gate or analysis step reads it. Not known: the same figures on the cloud VMs.
  Evidence for both bullets: `/space/cbt-rehearsal-out/followup/`.

**Left before the AWS canary, pilot and campaign.** The order and the
gates are fixed; the planned dates are not deadlines (author, 22 Dec: each
step as soon as the one before it is done).
1. **G2, the author's read-through** of the four new or changed goldens
   (D18). **Accepted by the author on 26 Dec 2026**, at
   `17a6db5`, for the six files of the campaign: `etcd-size3-start-stop`,
   `etcd-size3-nofsync-start-stop`, `tendermint-size4-start-stop`,
   `tendermint-size7-start-stop`, `etcd-size3-faults` (only the leader kill) and
   `paxos-size3-start-stop`. How: an explanation of the six files, `etcd-size3-start-stop`
   in detail, then an independent check of all 400 commands (26 Dec, "safe to
   run", no must-fix; `sha256sum -c .goldens.sha256`: 9 OK). kraft, kafka_zk
   and hotstuff: not used (D19). A change to any of the six needs a new
   acceptance. The files that changed in December (D54 changes none):
   - `etcd-size3-start-stop.txt`, changed: N-20 quota and compaction
     (`4874d14`);
   - `etcd-size3-nofsync-start-stop.txt`, new (`d4e254f`);
   - `tendermint-size4-start-stop.txt`, changed: `--user root` on every
     cometbft `docker run` (`3d7a4bc`), and the header cites the probe of
     each step (`f58c32b`);
   - `tendermint-size7-start-stop.txt`, new (`e8ef9aa`), then changed by
     `3d7a4bc`.

2. **The AWS setup (D54).** **Solved: the account limits.** The quota is 32
   vCPUs (read on the author's screen, 25 Dec) and the shape needs 18
   (8 × m8id.large and 1 × t3.medium; since 26 Dec 24: 7 × m8id.large, 1 × m8id.2xlarge, 1 × t3.medium, D60), so H-CFT-4 and H-BFT-2 keep their
   n = 7. The account is on the Paid plan with the advanced features active
   (25 Dec, cannot be undone). They removed the spend limit, so the dead-man
   switch and `scripts/zero_aws.sh` are the protection against a forgotten
   deployment; a budget only sends an email. The servers run in the project
   account that has the quota, not in the management account.
   **Open:**
   - **Done on 25 Dec:** the code on `main`, with `terraform test`,
     `scripts/test_ops.sh` and the full gate green, and the deploy scripts run
     once on the fake cloud (D24); the AWS CLI and the SSH key on the laptop.
   - The author: `aws login --profile thesis`. The key is `~/.ssh/aws_thesis`
     (`ssh-keygen -t ed25519 -C thesis -f ~/.ssh/aws_thesis -N ""`: no
     passphrase. The scripts' SSH runs with `BatchMode=yes`
     (`scripts/inv.sh`) and cannot ask for one, and `bootstrap_loadgen.sh`
     copies the key to the loadgen, where the harness loads it with no
     password).
   - `m8id.large` and `t3.medium` offered in the chosen zone (the command is
     in runbook §2).

   `terraform apply` and `terraform destroy`: on 26 Dec 2026 the author handed
   both to the tooling for the canary, the pilot and the campaign, after G2 and
   the freeze. The login stays with the author.
3. **The predictions freeze, before the pilot** (D51). **Done on 26 Dec 2026, 00:14 UK, on the author's word: commit
   `6d27db6` on `main`.** `docs/PREDICTIONS.md` is append-only from there: a
   later change is a dated addendum. H-CFT-4 and H-BFT-2 are judged on the pilot's `r_max`, so a later
   freeze would have registered a result that is already known.
4. **The canary** (7 runs, runbook §8 step 0) with its clock-sync check
   (D35), then G3, then the pilot. It is also the first test of what D54
   lists as not verified on real AWS.
5. **The pilot read-out settles the PROVISIONAL thresholds.**
   `scripts/step_test.py readout` prints, per system, the worst kept value of
   each one next to the threshold in force:
   - `baseline_error_rate`: non-committed fraction < 0.01;
   - `window_headroom`: peak in-flight occupancy after the warmup < 0.95 of
     the window;
   - `convergence`: |head − tail| / tail ≤ 0.20;
   - the warm-up drift limit 0.10 (D39; reported, not a gate).

   The author sets each threshold. A constant change in `ValidityChecker` is
   test-first and lands before the campaign. N1 is read from the same
   read-out: the Paxos `leader_kill` line must say `kept`.
6. **The CometBFT block edge in `rate_adherence`: changed (D46).** At the
   canary and the pilot, read the gate's detail of every CometBFT run (the
   command is in runbook §8): the share on schedule and the growth of the
   backlog are judged, the completion rate is not.
7. The campaign, after the threshold decisions of point 5.

**Known red check:** `check_alignment.sh --strict` still fails at the
bilingual parity step only (33 parity problems, 252 untranslated blocks;
run on 18 Dec). Goldens and corpus pass. Greek follows after 15 Jan (D26).

### State on 2026-12-14 (history)

**Last verified: 2026-12-14.** `mvn21 clean verify` on `main` at `24b9069` (all lanes merged): **`Tests run: 377, Failures: 0, Errors: 0, Skipped: 1`** (the skip is the opt-in Ctrl-Z calibration test of task 1.11), BUILD SUCCESS, 07:18, 48 test classes, shaded jar built. Count read from Maven's own summary line (F76). The later merge `f00fc76` changed only `scripts/` and `docs/`.

Since 13 Dec the work follows a lean execution plan kept with the author
(outside the repo). Its decisions are D19–D33 in §4. Sections 2, 5 and 6
below describe the September state and the six-phase route; where they
disagree with this section, this section and `git log` win.

**On `main` (all merged, reviewed in batches before each merge):**
- **B1, every write gets one honest outcome** (lane outcomes + drivers):
  engine-level bound, outcome classes committed / rejected / indeterminate /
  unsent, per-second outcomes, `p50_all`/`p99_all`, status and validity gate
  on one 6-decimal non-committed fraction, CometBFT writes as POST.
- **B2, a campaign runs end to end:** interleaved plan (`gen_plan.py`,
  `plan.tsv`, `campaign-run --plan`, 245 runs), durability and routing in
  every manifest, E2 variants wired (etcd no-fsync, leader-pinned),
  hardware provenance (validity gate 12), etcd N-20 quota and compaction,
  CometBFT n = 7, fail-fast cloud-init, the fake cloud, bootstrap, obs
  deploy, image shipping, `collect.sh` + `verify.sh`, preflight, watchdog,
  disk guard, `zero.sh` and the dead-man switch (D25).
- **B3, measured numbers reach the thesis:** `analyse.py --write-meas`,
  PDF figures, lower bounds and timed-out shares, failover gaps with
  censoring, E4 on its own runs, the E5 post-mark counts and every gap;
  methodology amended to R = 6.
- **Thesis:** Chapters 1–4 (English) with review fixes and proofreading;
  Chapter 4 is a draft for the author's read-through. Greek follows after
  15 Jan (D26).

**Goldens:** nine, locked in `.goldens.sha256`. Four are new or changed
since `692d36d`, the locked text before the December changes (no G2
sign-off has been recorded): `etcd-size3-start-stop.txt` (N-20 flags),
`etcd-size3-nofsync-start-stop.txt` (new), `tendermint-size7-start-stop.txt`
(new, then changed by `--user root`, `3d7a4bc`) and
`tendermint-size4-start-stop.txt` (changed: `--user root` on every cometbft
`docker run`, `3d7a4bc`; header evidence, `f58c32b`). G2 (the author's
read-through) is due 19–20 Dec.

**Known red check:** `check_alignment.sh --strict` fails at the bilingual
parity step only, because the Greek chapters lag the English (D26).

**Next:** the Compose smoke test (Phase 2.5) and the dress rehearsal; then
G2, the Hetzner canary, G3 and the pilot (the author runs `terraform
apply`); the predictions freeze 23–24 Dec; the campaign on 26 Dec.

**Open, decided at the pilot:** if CometBFT's measured `r_max` at n = 4 is
900 ops/s or more, its E5 cell at 50 % fails the window check after the
kill (`gen_plan.py` T12 with n − 1 live nodes): lower that cell's rate or
raise CometBFT's RPC connection limit (a golden change).

### September state (history)

**Last verified: 2026-09-03.** `mvn21 clean verify` → **`Tests run: 248,
Failures: 0, Errors: 0`, BUILD SUCCESS, 05:24**, on `fbf51fe` in
`~/Downloads/cbt-main`. 243 was the count on the merge commit `38eb11f`; the
five tests added by M1, M3 and the forensics-ordering fix account for the
difference. 37 test classes ran against 37 on disk. Count read from Maven's own summary line, never from arithmetic over
report files (F76) — which did **not** recur.

> **This closes the one gate that was open on the merge.** `38eb11f` was
> recorded as "started and KILLED mid-run… it has NEVER been green". It is
> green now, so §7.2 gate 1 holds for the tree that would be published.
> Gate 6 (goldens re-read) is still open and now has *more* to cover: §6
> Phase 0 changes two further goldens deliberately, **before** G2, so the
> signature is given once against final text.

> **2026-09-02 — the handoff pack was reviewed against this tree.**
> `thesis-handoff-2026-08-21` (which supersedes `-08-20` entirely) read the
> repo at `main @ 9e9fbdd`, **30 commits behind**. Every finding was
> re-verified here; the ledger is `docs/HANDOFF_REVIEW_2026-09-02.md`. Six
> blocking defects survive and are now §5's first table — two of them
> (**C1**, **M2**) silently discard *all* HotStuff and *all* CometBFT fault
> data while the suite stays green, and C1 is proven end-to-end by
> execution.

> **2026-09-03 — three further blockers found, none of them in any plan.**
> The loadgen cannot run the harness as provisioned: **no JRE** in
> `cloud-init.yaml`, **no private SSH key** on the loadgen (Terraform installs
> only the public one), and **nothing ships the jar**. See §5's `B-1/2/3` row.
> Phase 2 is also rewritten: the canary is now performed **by hand at n=3**,
> per `docs/FIRST_MANUAL_DEPLOY.md`, and the two are one session.
> **Superseded (2026-12-18):** the canary is runbook §8 step 0
> (`campaign/canary.yaml`, §0 item 4); `FIRST_MANUAL_DEPLOY.md` is history.

---

## 1. What this project is

A master's thesis: *Evolution and Comparison of Consensus Protocols in
Distributed Systems*. Theoretical analysis plus an experimental benchmark of
**seven systems** (four are measured: etcd, Paxos, EPaxos, CometBFT, D19) — KRaft, Kafka+ZooKeeper (ZAB), etcd (Raft), CometBFT
(Tendermint), Paxos, EPaxos (both via Paxi), and HotStuff. Metrics:
consensus latency, throughput, fault tolerance, scalability.

The experiment is a **unified Java harness** (`consensus-bench`) driving all
seven through ONE async load model, on a **multi-VM AWS cluster** (D54), with
Prometheus/Grafana as the explanation-and-validity layer.

**Why it was rebuilt, because it explains every rule below.** The previous
approach died twice: *measurement flaws* (each system measured by a different
client stack — CometBFT capped at ~6 tx/s by 6 blocking clients; every HTTP
probe doing a TCP handshake inside the latency sample), and a *"v6" deploy
layer shipped unverified* that would have failed at first contact. The lesson
encoded into everything: **execute and verify, never assert.**

---

## 2. Where it stands

### Done and verified by execution

- **P0/P1** — the measurement instrument: open-loop engine with
  coordinated-omission correction, real HdrHistogram (`latency.hlog` for
  §3 pooling), `EventLog` failover instrumentation, manifest v2, typed
  K=1000 key contract, D7 conflict knob.
- **P2 (Gate G1 signed off 2026-07-16)** — all drivers: etcd (jetcd),
  Kafka (KRaft + ZK), CometBFT, Paxi (Paxos/EPaxos), HotStuff SUMMARY
  parser.
- **P3.3** — the whole remote layer: `RemoteSshProvider` serves **7/7
  systems**, every recipe verified by a real formation run BEFORE its
  golden, `SshFaultInjector` with all five fault primitives.
- **M3.3** — `remote-run` (one cell) and `campaign-run` (one system block:
  seeded shuffle, manifest-resume, failure-continues, `--dry-run`).
- **M5 observability, complete as of this session** — `PrometheusExporter`
  (M5.4), `ValidityChecker` **wired into the run flow**, harness
  self-metrics on :9400 (M5.3), docker-events audit (P4.5), Grafana
  dashboards, offline replay.
- **The evidence layer** — named simulations published as
  `simulation.json`, per-simulation `journal.jsonl`, per-cell
  `grades.csv`, and `analyse.py` failing closed.

### The number that matters most

**Validity gates that actually evaluate: 1 of 10 → 9 of 11.**

At the start of that session `ValidityChecker` was a library *nothing
called*, so **no campaign run produced a `validity.json` at all**, and a run
measured against it evaluated ONE gate and still reported `valid: true`.
Measured again on 2026-08-15 with the full collector set: **9 of 11
evaluate**.

> **That figure is true in the test harness and NOT yet true of a deployed
> campaign** (updated 2026-09-03). **M3 is fixed** — `finishRun` now collects
> the metrics export, the logs and the `events/` audit *before*
> `writeResultsAndCheck`, so the two gates that SKIPped on a directory that
> did not exist yet now evaluate on the first pass, not only when
> `gradeCells` re-runs the check at block end. What still stands between the
> figure and reality is **N-16 + N-5**: nothing deploys Prometheus and
> nothing substitutes `prometheus.yml`'s placeholders, so on real VMs every
> metric series is empty and the §4 meta-rule turns each one into a **FAIL**.
> The honest figure until those land is *"9 of 11 in a test fixture;
> unproven on a VM"*. Canary check 2.9/2.13 is what converts it.

### Not built yet

- `S4.2` report generator (queue #18 — deliberately last; delete it if
  unread after the pilot).
- `M6.4` analysis v2: pooled histograms, Holm–Bonferroni, ECDFs, the 8
  figures (queue #21 — the largest single build left).
- HotStuff fault scenarios (queue #26 — needs preregistration decisions
  first; HotStuff is BASELINE-only today).
- `M1.3` picocli CLI (see F75 below).

### Never done, and gating everything billed

**No `terraform apply` had run when this was written.** Since then: G2 accepted on 26 Dec 2026, and four deployments on AWS (canary, two for the pilot, campaign; timeline in `PILOT_CHANGES.md`).

---

## 3. How work happens here (the flow)

```
  ┌─ read THIS file → pick the top unblocked queue item (§6)
  │
  ├─ 1. failing test FIRST, watched red for the RIGHT reason
  ├─ 2. minimum code that passes it
  ├─ 3. mvn21 clean verify  → count from Maven's summary line, ≥ the §0 count
  ├─ 4. update §5/§6 of this file with evidence
  ├─ 5. commit (message states the red, the reasoning, the gate result)
  └─ 6. push to the working branch
         │
         └─ when the branch is done → §7 merge runbook → main
```

### Where the work lives — VERIFY THIS, do not trust it

Work on this project has lived on more than one branch and worktree at once,
so the first question of any session is "am I looking at all of it?".
**Answer it by executing, not by reading the table below** — the table is a
snapshot with a date on it, git is the truth:

```bash
git worktree list                     # checkouts and their branches
git branch -vv --all                  # every branch, local and remote
for b in $(git for-each-ref --format='%(refname:short)' refs/heads); do
  printf '%-28s %s ahead of main\n' "$b" "$(git rev-list --count origin/main..$b)"
done                                  # unmerged work on OTHER branches
```

If what you find disagrees with this table, **git wins — then fix the table.**
A stale coordination map is worse than none, because it is trusted.

**Snapshot, 2026-09-03.** `cbt-main` now also carries `thesis/` (the
bilingual LaTeX source, brought in by `git subtree` at `c1fee56`, its four
commits intact) and the branch is pushed. The 2026-09-02 table below is
otherwise still accurate.

**Snapshot, 2026-09-02** (the 2026-08-15 table below was already wrong on
two counts — there are **three** worktrees, not two, and the merge to `main`
exists locally):

| Worktree | Branch | State |
|---|---|---|
| `~/Downloads/cbt-main` | `main` → `ninth-review-handoff` | **CANONICAL.** Holds the merge `38eb11f` (30 ahead of `origin/main`, **not pushed**) and this review's branch |
| `~/Downloads/cbt-eighth` | `eighth-review-tier1` | Tree-identical to the merge; pushed |
| `~/Downloads/consensus-bench-thesis` | `seventh-review-tier1` | **STALE** — opening the repo at its natural path lands you here, on a superseded `PROJECT_STATE.md`. Carries **one commit not in `main`** (`81794f7`, `SESSION_CLOSE_2026-08-15.md`), so §7.1's "strict subset" claim is false and §7.3's branch deletion would lose that file |

**Superseded snapshot, 2026-08-15:**

| Worktree | Branch | Ahead of `main` | What is on it |
|---|---|---|---|
| `~/Downloads/cbt-eighth` | `eighth-review-tier1` | **28** | **All current work.** The eighth read-through (F70–F76), decisions D12–D15, the S0–S5 increments, the full validity layer, the doc consolidation |
| `~/Downloads/consensus-bench-thesis` | `seventh-review-tier1` | 7 | The seventh review (F50–F69) — **idle since 2026-08-14 and a strict SUBSET of the branch above**, so it needs no separate merge. Kept only as an independent copy until the merge lands |

**Expected state after §7's merge:** one worktree, on `main`, and both
branches deleted. If you are reading this and `git worktree list` still shows
two, the merge has not happened yet — it is queue item §6 #1–#3.

**Why two existed at all:** two Claude sessions worked concurrently on
2026-08-14 sharing ONE checkout, where the failure mode is a *silent lost
update* (a whole-file overwrite), not a merge conflict git could catch. Git
refuses one branch in two worktrees, so the *mid-increment* session kept its
path and the other moved. A third concurrent session gets
`git worktree add ../cbt-<topic> -b <topic>` — never a second session in an
existing checkout.

### Handing over mid-increment

If a session stops in the middle of something, **record it here** before
stopping: what is in flight, on which branch and worktree, what was verified,
and what the next step was. The alternative is the next session re-deriving
it from commit messages — or redoing it. Nothing is in flight as of
2026-08-15; the tree is clean on both worktrees and every branch is pushed.

**Build:**
```bash
cd harness && mvn21 clean verify      # ~/tools/maven/mvn21.sh if no alias
# Needs Docker + BOTH local images, once per machine:
#   docker build -t paxi:6823d0b infra/paxi
#   docker build -t hotstuff:dc01ac8 infra/hotstuff
```

---

## 4. Locked decisions (do not relitigate without cause)

Rationale for each lives in `MASTER_PLAN.md` §1. Index only:

| # | Decision |
|---|---|
| D1 | Multi-VM on Hetzner (AWS since D54); one consensus node per VM |
| D2 | Docker is per-VM *packaging*, not topology (host networking, pinned digests) |
| D3 | Dedicated vCPU (CCX13; since D54 a fixed-performance type, m8id.large) for consensus nodes — shared vCPU is a validity threat |
| D4 | The Java harness is the load generator; Paxi is a system under test **and** a cross-validation oracle, never the harness |
| D5 | Harness = primary instrument; Prometheus = explanation + validity |
| D6 | Paxi's in-memory commit vs fsync-backed etcd is **documented, not equalized**. Kafka does not fsync per write by default (`log.flush.interval.messages` = Long.MAX_VALUE in 3.9.1); D19 leaves Kafka to the literature |
| D7 | Conflict ratio (0/2/10%; 0 and 50 % since D28) is a workload factor for the Paxi pair |
| D8 | Raft scalability {3,5,7} on 7 provisioned VMs |
| D9 | BFT nodes upsized (CCX23/33) — the CFT/BFT hardware seam is an accepted, documented threat |
| D10 | Kafka+ZK runs ZooKeeper **colocated** on the broker nodes, so F6 holds hardware constant |
| D11 | Loadgen on dedicated vCPU (since D54 a fixed-performance type) — the instrument must not sit on shared cores |
| — | **No Ansible** — Terraform owns infra, cloud-init owns first boot, the harness owns dynamic orchestration |
| **D12** | A simulation is a **typed Java record**, published as `simulation.json`. **No framework adopted** — Gatling, Drools, Jepsen and Chaos Toolkit surveyed and refused with reasons; four *artifacts* copied instead |
| **D13** | Result confidence is an **ordinal grade adapted from GRADE** (Guyatt et al., BMJ 2008), never a numeric score. Grades a **CELL** (n=5), not a run. `VOID` is our addition — GRADE has no level for "cannot evidence its own claim" |
| **D14** | Packet-loss severity is a **workload factor swept at 5% and 30%**; severity is part of run identity |
| **D15** | Fault semantics settled: partition is pairwise IP DROP preserving the loadgen→leader path; slow_node is host `stress-ng` with a **run-shape-derived** timeout; failover trials use the runbook's 180+180 shape; EPaxos/CometBFT targeting is fixed for cells and **rotated** for failover trials |
| **D16** | **The campaign runs the runbook's shape, NOT `--simulation standard`.** `Simulations.standard` emits a full Cartesian product — measured, **120 runs** at four rates — while `EXECUTION_AND_COST_MODEL` §"per-system budget" plans **76 runs ≈ 12.0 h** (sat-search 30 min + sat 5×10 + rate-sweep 15×10 + faults 25×10 + failover 30×8). **The cost model is right and the code does not implement it.** The saving is modest (≈12 h → ≈11.5 h); the point is *correctness of shape*, not budget — `standard` spends 60 extra runs on fault×rate combinations no planned figure consumes. Beware the units: 120 **runs** = 24 **cells** at n=5, and the "71 h" in the cost model is *hours*, not runs (handoff N-1/D-6; evidence in `HANDOFF_REVIEW_2026-09-02.md` §6) |
| **D17** | **n=20 for Paxos vs EPaxos at TWO conflict rates**, n=5 everywhere else. The registered prediction is a *crossover*, so one rate tests neither end; at n=5 Mann–Whitney bottoms out at p≈0.008 and is decorative. Marginal ≈10 machine-hours, ≈€3–6. Elsewhere: effect sizes, bootstrap CIs and printed raw points, **no significance tests** (Kalibera & Jones). The load memo's original n=10 request and its reduction to n=5 are recorded in Appendix Δ rather than silently declined |
| **D18** | **Any change to golden text lands BEFORE the G2 read-through.** The signature is given once, against final text. **Exactly one open item touches golden text: N-20** (the etcd quota). C4 does **not** — `RemoteSshProvider.java:352` already computes `rf = Math.min(3, clusterSize)` and `txnMinIsr`, which at size 3 is byte-identical to `kraft-size3-start-stop.txt`; the partition count is client-side in `KafkaDriver`. Everything else in Phase 0 is there for the older rule — *do first whatever cannot be fixed after the VMs are billed* |
| **D19** | Measure etcd, Paxos, EPaxos and CometBFT. Kafka (KRaft, ZK) and HotStuff are covered from the literature: Kafka `acks=all` measures ISR replication, not Raft/ZAB; HotStuff runs its own client. Their code and goldens stay, unused |
| **D20** | R = 6 (since D56: R = 8 in 8 blocks). A base cell runs once in each of 6 blocks, in a seeded order across systems. Extra runs (E4, failover trials) are spread over the blocks |
| **D21** | One cloud shape: 7 × ccx13 + loadgen ccx13 + obs (since D54: 7 × m8id.large + loadgen m8id.large + obs t3.medium). CFT uses nodes 1–3, CometBFT 1–4, scaling cells 5 or 7 |
| **D22** | Every run is open loop. `r_max` per system and size = the highest pilot step-test rate with status complete, 0 errors, 0 unsent, achieved ≥ 95 % of offered, and both D46 conditions over its measurement window (D49). Steady run: warmup 60 s, measure `max(120 s, 15000 / rate)`. Failover run: warmup 60, fault at 120, duration 240 |
| **D23** | Only `baseline` and `leader_kill` are run; the other faults stay in the code |
| **D24** | A Docker Compose fake cloud runs every deploy script before any apply |
| **D25** | A dead-man switch on every VM deletes the cluster through the Hetzner API at a deadline; the watchdog only alerts. Changed by D54: on AWS each server deletes itself, and schedules inside AWS back it up; no server holds a token |
| **D26** | English edition first; Greek after 15 Jan. Until then `check-en` replaces `check-strict` |
| **D27** | The downloaded review kit is not installed; only its golden checksum lock and a pre-commit guard are taken |
| **D28** | Statistics: medians with order-statistic CIs, Cliff's δ and raw points; Mann-Whitney U with Holm only for the Paxos–EPaxos pair. E4 uses conflict {0 %, 50 %} |
| **D29** | Every write ends in one class: committed, rejected (never sent), indeterminate or unsent; only a commit is a success. A run's status judges the non-committed fraction (unsent included) over [warmup, end) for a baseline and [warmup, mark) for a fault run, at < 1 %, with the validity gate on the same written number. The engine's 5 s bound governs; the drivers' 6 s backstop is a safety net |
| **D30** | E4: each of its four cells (Paxos, EPaxos × c = 0 %, 50 %) has 20 runs of its own at one shared absolute rate (75 % of the smaller `r_max`), never pooled with E1; the test uses each run's all-outcomes p50/p99. The plan has 245 runs (279 since D56) |
| **D31** | `failover.gap` = the median of each trial's longest zero-commit gap, with its order-statistic CI and the raw points; a gap that reaches the window's end is censored and printed as ≥. A pooled percentile that falls in timed-out values prints as ≥X with the timed-out share |
| **D32** | Claim rule (confirmed by the author, 22 Dec): a direction is claimed only when the order-statistic CIs do not overlap, with Cliff's δ beside it; E4 also needs Holm-adjusted p < 0.05 |
| **D33** | Fault targets: Paxos `leader_kill` kills node 1 and the client enters via node 2; EPaxos `leader_kill` is refused; a leader-pinned client runs baseline only. CometBFT E5 keeps round-robin routing: the 0.2–0.5 % of post-kill writes sent to the stopped validator are reported, not avoided |
| **D34** | Gate 3 (fault witness): a metric witness counts only when it moves in [mark, mark + 60 s] (F-S8, `4303925`). A counter is compared with its last sample before the mark. Since D47 every witness is compared that way, and `node_up` is none. CometBFT passes on a rise of `cmt_rounds` in that window, or of `cmt_missing_vals` for at least 3 consecutive samples (15 s at the 5 s scrape; `75424e2`). Paxos and EPaxos have no server metric: the run's docker-events audit stays their witness (`ValidityChecker.gateFaultGroundTruth`) |
| **D35** | Every run exports the kernel clock-sync flag: `clock_sync` = `node_timex_sync_status`, 1 = synchronised (F-S6, `cb4c987`). It is not a gate. Gate 6 requires `clock_sync` = 1 only after the canary shows that chrony sets it (runbook §5 item 7; the gate change is test-first, before the pilot). **Done 26 Dec 2026:** the canary on AWS showed `clock_sync` = 1 in all 3186 samples of the 9 VMs and an estimated error of at most 0.023 ms, so gate 6 now needs `clock_sync` = 1 and `clock_est_error` < 5 ms beside the offset (4 new tests, 546 in all). The canary ran before this change; its values meet the new gate |
| **D36** | Seeded key stream (`89268a9`): op i's key = `keyFor(keySeed, i, c)` (`WorkloadEngine`). A plan row's key seed = `keySeedFor(planSeed, block, rep)`; rep is the row's replicate index among the block's rows of the same system and cell (`Plan.parse`). So the k-th replicates of the systems' cells in a block share keys, and the replicates of one cell do not. The manifest records `key_seed` and `rep`; `key_seed` is not in `config_hash`. A run without a plan uses key seed 0. HotStuff's upstream client makes its own keys |
| **D37** | Pilot step test (`c6b1ef6`): step rows (exp STEP) are never retried. A ladder stops after 2 consecutive non-qualifying steps; its remaining steps go to the `skipped.tsv` ledger, and `verify.sh` accepts them as skipped by design. A step's errors are counted on [warmup, end). The D22 qualifying rule is one rule in Java (`StepLadder.notQualifying`) and Python (`step_test.py`), pinned by the shared cases in `harness/src/test/resources/step-qualification/cases.tsv`. Since D49 the rule includes `rate_adherence` |
| **D38** | Capacity is judged on the pilot `r_max` with the one-step rule: "higher" only when one `r_max` reaches the step at which the other ladder failed (its `next_rate`; ladders rise ×1.25), else "within one step" (`analyse.py capacity_verdict`, `3aeff8e`). `rates.json` is archived as `results/rates.json`, and `verify.sh` check 3 requires it for a plan with E1–E5 rows (`1383e87`). The analysis pairs systems at equal f (CFT n = 2f + 1, BFT n = 3f + 1) at every load level (`pairing`) |
| **D39** | Warm-up drift: \|head − tail\| / head ≤ 0.10, where tail and head are the p50 of the last 30 s of warmup and of the first 30 s of measurement. They come from two edge histograms (committed and timed-out ops, by intended send time; manifest `p50_warmup_last30_us`, `p50_measure_first30_us`). `step_test.py readout` reports the drift; it is not a gate. The 0.10 is PROVISIONAL until the pilot (`0b831af`) |
| **D40** | Window = ⌈2 × `r_max` × p99⌉, with p99 the largest over every replicate of every qualifying step ≤ `r_max`, across all step trees given to `rates` (a dip never counts). `rates.json` and `capacity.csv` record `p99_step` (`4b92d9e`, `5db18ce`). A rerun cannot lower the window. Open: an outlier window (§5.0) |
| **D41** | Retry budget (`e8ec1f7`): a plan row gets at most 2 attempts in all, across loadgen kills and resumes, counted from the `started` lines of `journal.jsonl`. An attempt with no outcome counts. A `started` line that cannot be written stops the plan (`f6adfd8`). A row whose budget is spent stays missing: `verify.sh` says NOT SAFE until the operator records it in `accepted-missing.txt` with a reason, and `analyse.py` lists it in `excluded.csv` (`df871ef`). A run without `validity.json` was cut while it collected its evidence: a resume runs it again within the budget, and the grading never judges it (D47); a STEP row is never rerun (D37; runbook §8, NOT SAFE for a step). Block mode (no `--plan`) has no budget; the runbook launches `--plan` only |
| **D42** | One `campaign-run` per `--out` (`1108330`): `FileChannel.tryLock` on `<out>/.lock`, plus a guard in the runbook's `launch()` that stops when a harness JVM is alive on the loadgen. Since D47 `campaign-run`, `remote-run` and `oracle-run` first take an OS lock on `<inventory>.lock`, one harness process per cluster; a dry run takes none. Two copies of one inventory, or two machines, do not exclude each other. Failed attempts move to `<out>/../failed-attempts/<out name>/`, outside the results tree, one folder per tree; `collect.sh` archives only its tree's (`6b51488`) |
| **D43** | CometBFT containers run `--user root` on the VMs (F-S2, `3d7a4bc`; golden change in `tendermint-size4` and `tendermint-size7`). SUT logs are dumped detached and gzip'd on the node, as `logs/<container>.log.gz` (F-S3, `630d854`) |
| **D44** | Open-loop schedule (`4e81edc`, `5d913dd`; reviews B-R8 and its re-check): a run plans exactly R·D slots, slot i due at t0 + ⌊i·10⁹/R⌋ ns; the loop runs by slot index and parks again after an early wake. A slot whose wake comes after the end is still sent only within `END_GRACE_NANOS` = 10 ms, charged from its intended time; every other slot not sent is unsent (`omitted_by_schedule` = planned − issued). So D22's and D37's "0 unsent" means: the window was not full at the end and the generator was never more than 10 ms behind at the end. Until 18 Dec a rate that does not divide 10⁹ (225, 781, 1562, 156 ...) planned one slot too many and usually lost it, so such a step could not qualify and a ladder could stop early with a false low `r_max`. The fake-cloud step rehearsal used only divisor rates and missed it. Saturation mode is unchanged |
| **D45** | G3, harness against the native tools (`9ce89d8`, `6f733c5`; PLAN 5.4): `oracle-run` starts a fresh formation with remote-run's provider and runs one command on the loadgen; `scripts/g3.sh` runs etcd n = 3 (etcd v3.4.30 `benchmark put --precise`) and Paxos n = 3 (the Paxi client) at 225 ops/s after the canary, and `scripts/g3.py` prints harness/native for throughput and p50. Both native tools are rate-limited closed loops; a median is compared only when both sides reach ≥ 95 % of the rate. Band: 15 % (IMPLEMENTATION_PLAN M6.1), with 0.8–1.25× (PLAN 5.4) beside it (confirmed by the author, 22 Dec). Exit 0 within, 1 outside, 2 no comparison (a harness run not complete or not valid, a missing pass), 3 a run failed. The output lies outside every results tree. Kafka has no G3 run (D19) |
| **D46** | `rate_adherence` no longer uses the plain completion count (approved by the author, 19 Dec; tightened after review D46). Two conditions, 1 % each: (1) ≥ 99 % of the ops planned in the window commit within 5 s (the per-op bound) of their planned send time, counted by the second an op was **due** (new column `due_committed` in `outcomes.csv`; a run without it FAILs); failed, later and unsent ops count against the run. (2) The backlog (ops due minus ops committed) grows by ≤ 1 % of the planned ops, read at each end of the window as its lowest value in the last 10 s. **Why:** CometBFT completes ops in blocks; on 19 Dec the old count read 98.1 % on a kill run that lost no op before the kill, and the measured blocks alone would exclude about 22 % of the E5 CometBFT trials (review R2). **Why (2):** with (1) alone the gate was looser: a run 3 % too slow passes for as long as it is under 5 s behind (review D46). **Evidence** (`rule-compare`, simulated, 60 s windows, blocks of 1.0 to 2.5 s): good runs excluded 0 to 2.5 % (old gate 9 to 31 %); runs that fall 2 % behind caught 91 to 100 % (old gate 68 to 91 %). A 60 s window slid over the 5 measured E5 CometBFT attempts fails (2) at 1 % of its positions (old gate 24 %). With the new jar on the fake cloud (19 Dec, 13:24–13:53 UK; functional evidence only): 4 of 4 CometBFT kill runs and 2 baselines at 125 and 200 ops/s valid, with 100 % on schedule; the first attempts of 2 of them, which timed out 11 and 16 % of their ops, FAILed both conditions. No run there failed (2) alone, so only the tests show that. On a fault run the window ends at the planned fault time (manifest `fault_at_secs`; the mark came up to 2.1 s later), and for (1) 5 s earlier: 34 to 58 ops per CometBFT run were in flight at 120 s, the kill failed 5 to 14 of them, and the gate allows 18 in 60 s. **Weak point:** a stall made good inside the window (as before), a stall of up to about 5 s at its end (the old gate saw that one) and a constant lag under 5 s pass; the latency, charged from the planned send time, shows all three. In E5 a CometBFT run that stalls just before the kill passes, and its failover time includes the stall: read the completion rate in the gate's detail for a long failover. The pilot's steps are judged by the same two conditions since D49, so `r_max` is a rate that passes the gate. Rejected: a kill at 180 s (about 1 h more, still 4–7 % excluded, no help for the baselines); a least-squares rate (fails more good runs) |
| **D47** | Java review of 22 Dec (findings CR-1 to CR-14, CR-17 for the driver path, CR-21 to CR-27; approved by the author). **Gates:** a fault witness must change against its last sample before the mark; `node_up` is no witness; a kill run holds exactly its planned container deaths; the docker-events audit needs one file per node (a failed read is tried 3 times); `window_headroom` ignores the warmup of a baseline too, and `step_test.py readout` follows it. `packet_loss` and `network_partition`, not in the campaign (D23), have no witness of their own if they return. Evidence: on 243 distinct rehearsal and smoke runs, old and new checker differ in one gate state (`window_headroom` of one etcd baseline pinned only in its warmup) and in no verdict. That alone is weak, because 235 of them predate D46's `due_committed` and fail `rate_adherence` under both; with that gate left out, both find the same 115 runs valid (review CR-A). **Runs:** a resume repeats a run without `validity.json` (its evidence was cut); a histogram cut by a write error fails the run; a load that throws still leaves its logs and docker events; the connect probes of CometBFT and Paxi are bounded; a window below 1 is refused. **CLI:** one harness process per cluster (OS lock `<inventory>.lock`, before D42's); `remote-run` refuses a directory that holds a complete run; an option without its value is refused; `--simulation` refuses the flags it fixes; a plan row that can never be valid is refused (size, HotStuff fault, `fault_at` ≤ warmup + 5 s). **Grades:** a cell needs max(6, planned) runs, and cells are keyed by `exp` and `rate_pct` too. **Watchdog:** `cells_done` leaves out rows whose retry is pending; every abort writes the heartbeat and raises its own alert. **Teardown** tries every container |
| **D48** | The findings that D47 left open, approved by the author on 22 Dec ("do all"). **Gates:** `packet_loss`, `network_partition` and `slow_node` need zero container deaths (before, a clean run failed for want of one); for Paxos and EPaxos `fault_ground_truth` SKIPs there, because the run holds no evidence that the fault was applied (to add before such a run is measured: `tc -s qdisc`, `iptables -L -v -n` and `pgrep -a stress-ng` on the target, before the heal); `baseline_error_rate` SKIPs for HotStuff, whose client counts no failed operation. **HotStuff:** its logs are on disk before the analysis can fail; a window with no end-to-end sample throws, not 0 ms; the manifest counts the bursts the client sent late (`client_rate_misses`, a record, not a gate). **Reruns:** block mode and a repeated `remote-run` move a failed attempt to `failed-attempts/` first, as plan mode does; `remote-run` refuses a plan's tree and a run id that names a folder of other runs. On the 243 recorded runs (baselines and leader kills) no gate changed. **Kafka:** `delivery.timeout.ms` is the 6 s driver backstop; it counts from the batch's creation, so at 5 s nearly all timed-out writes missed `latency_timedout.hlog` (single laptop runs: 6 % counted before, 100 % now at 1000 ops/s; still only about two thirds at 50 ops/s). **Teardown:** the pre-clean tries every node, then fails the start. **Watchdog:** one disk alert per VM. **Plan:** a rate of 0 or below is refused |
| **D49** | A pilot step qualifies only if it also passes the campaign's `rate_adherence` gate (D46); approved by the author, 22 Dec. **Why:** a step more than 1 % too slow could set an `r_max` at which the 100 % cells then fail the gate. Java calls the gate itself, `step_test.py` has the same calculation, and the shared cases pin both; no threshold changed. `rates` refuses a tree without `due_committed` (a harness before D46). **Evidence:** the backlog condition changes no verdict and no `r_max` on the 67 recorded steps (10 + 30 s, 8 of them 10 + 50 s); none has `due_committed`, so the on-schedule condition is tested on synthetic steps only. Simulated healthy CometBFT steps (blocks of 1 to 2.5 s) are rejected 1.4 to 19.6 % of the time at 10 + 30 s and 0.0 % at 10 + 90 s and at the pilot's 60 + 120 s, where a true lag of 1.5 % is caught at least 94 % of the time. With a commit lag of 1.5 s on top, 10 + 90 s still refuses about 13 % (review CR-C); 60 + 120 s refuses at most 0.1 %. So a short rehearsal uses `--measure 90` and may still lose a step. On the fake cloud (22 Dec) one real healthy step at 60 + 120 s and 80 ops/s passed with a backlog growth of 0.00 % |
| **D50** | Infrastructure review of 22 Dec (points 1–6 and 8–10; an independent review of the fixes found one more bug, fixed). **Billing:** `install_deadman.sh` runs first after the apply; it waits up to 10 min for SSH and jq, not for the end of cloud-init, and a VM that is not ready does not keep the switch from the others. **Data:** `ignore_changes` on `user_data` and `ssh_keys`: an edited `cloud-init.yaml` or another SSH key no longer replaces a running server on a second apply. A new `location` or a smaller node count still does. **First boot:** every image pull is tried 5 times; Ubuntu's apt timers and `unattended-upgrades` are stopped and masked (an upgrade of docker.io restarts every measured container); the Kafka JMX agent is not downloaded (D19), so `KafkaJmxAgentTest` has 2 tests, not 3, and a Kafka remote run needs the jar by hand. **Also:** `SSH_KEY` keeps `~/` when the shell expanded the key path; the HotStuff image builds from a committed `Cargo.lock`. No golden command changed; the header comment of `kraft-size3-start-stop.txt` (not used, D19) still says that cloud-init downloads the agent. Point 7 is open (§5.0) |
| **D51** | How the predictions are frozen and counted (author, 22 Dec; the text is in `docs/PREDICTIONS.md`). **Order:** the freeze comes before the pilot, because H-CFT-4 and H-BFT-2 are judged on the pilot's `r_max`. **Hidden non-recovery:** `fault_ground_truth` needs a leader change (etcd) or a round change (CometBFT), so a trial that never recovers can be excluded by that gate and never reach H-CFT-3 or H-BFT-3. Such a trial counts as never recovered when that gate is the only one that failed, nothing commits after the kill, and the Docker events show that the target died; the gate stays as it is. It then enters the failover statistics of its cell (n, the minimum, median, p95, ECDF, longest gap) and no other statistic, and it stays marked (`failover_only`, `failover_gate_n`). **H-CFT-1 (b):** commits only within 5 s of the kill are writes in flight, so the trial counts as no recovery; a commit that cannot be placed before or after the limit leaves it undecided. **Too few valid trials:** a rule "any valid trial …" refutes also below the minimum; a limit on a median still needs it (20 of 30; Paxos 3 of 3) |
| **D52** | Six rules that give every prediction exactly one outcome (author, 22 Dec, 21:13 UK; the text is in `docs/PREDICTIONS.md`). **(1)** H-BFT-1: the band of 0.5–1.5 block intervals decides at 25 and 75 % of `r_max`; at 100 % the ratio is only reported. **(2)** A prediction with parts is refuted if any part is and supported only if every part is (H-CFT-5 has its own rule); the Paxos stall counts only in H-CFT-1 (b). **(3)** H-BFT-3: a median gap that is only a lower bound is Not testable at 7 s or less and refutes at 8 s or more. **(4)** H-CFT-3: the 0.5–3 s limit is tested on `failover_ms`, from the return of the kill command, with that delay reported beside it. **(5)** Commits only within 5 s of the mark are not a recovery in etcd and CometBFT either (extends D51); an undecided trial enters no failover value, no gap and not the minimum. In `analyse.py`: `recovery`, columns `recovery` (`runs.csv`) and `failover_undecided_n` (`cells.csv`). **(6)** A capacity verdict needs at least one valid campaign run at the `r_max` of each of its two sizes; with none it is Not testable |
| **D54** | AWS replaces Hetzner for ALL runs: canary, G3, pilot and campaign (author, 25 Dec 2026). **Why:** the new Hetzner account is limited to 8 dedicated vCPUs and the D21 shape needs 16. The AWS account allows 32 vCPUs (quota read on the author's screen, 25 Dec) and the shape needs 18. **Servers (the types of D21 change, its topology does not):** region eu-north-1 (Stockholm), one availability zone (`eu-north-1a` by default). The 7 nodes and the loadgen are `m8id.large`: 2 vCPUs (1 core of an Intel Xeon, 2 threads), 8 GB, fixed performance, a local NVMe disk. So D11 stays: the loadgen is not on burstable CPUs. obs is `t3.medium` (burstable, off the measured path). On the nodes the local disk is mounted on `/var/lib/docker`, `/var/lib/containerd` (where Docker 29 keeps the containers' own files, etcd's log included), `/root` and `/var/tmp`, so the data of the systems and the fsync probe use it. There are two spread placement groups (nodes; loadgen and obs), because AWS allows 7 servers per zone in one group. Clock: Amazon Time Sync through chrony. The private IPs, the plans and the goldens do not change. **Dead-man switch (changes D25):** no token on any server. (1) A timer from the first boot reads the server's own `expires` tag every 10 min and powers the server off after the deadline, and power-off deletes it: the nodes at `expires`, loadgen and obs 24 h later. (2) For a server that hangs, 9 one-time EventBridge schedules, made by Terraform, terminate each server 15 min after its own deadline. An apply with a new `expires_at` (at most 72 h ahead) extends both and replaces no server. **Label:** `ENVIRONMENT=aws` in the inventory and in every manifest, and the only environment that `analyse.py` admits (`ca8ce0d`). Never mix providers in one campaign. `infra/main.tf` (Hetzner) stays in the repo and is not used. D53 (Hetzner nbg1, cpx22) exists only on the unmerged branch `w/nbg1-cpx22`; D54 makes it unnecessary. **Cost** (AWS price list, Dec 2026, without VAT): 1.238 USD/h for the full shape, 56.96 USD for the planned 46 h. **Not verified on real AWS:** launch and stock, disk speed (fsync), CPU steal, clock offset, the IAM rights of this account type, the schedules, and whether the credit pays VAT |
| **D55** | Fixes from three independent reviews of the AWS branch (25 Dec 2026). (1) etcd's log lay on the network disk, because Docker 29 keeps the container layers in `/var/lib/containerd`; that folder is now on the NVMe disk and in the preflight. (2) On 2 CPUs Java completed every HTTP request on a new thread, so Paxos, EPaxos and CometBFT paid extra latency and CPU that etcd did not (reviewer's test on the laptop with 2 CPUs, Paxos at 1,000 writes/s: median 481 to 593 µs before, 376 to 438 µs after); `Main` now gives the common pool 2 threads there. (3) AWS drops a TCP connection after 350 silent seconds on this server type: the harness and the scripts now send a small message every 60 s and 30 s. (4) `step_test.py rates` warns when the load generator, not the system, can have set `r_max`. (5) With chrony, gate 6 cannot fail (the kernel offset is 0 by construction): `clock_est_error` is exported, and the author decides at the canary, together with D35. (6) `collect.sh` keeps each VM's network limits, clock and disk cache in `host_state.txt`. (7) `watch_once.sh` and the watchdog report runs that end and do not count. E1 to E3 had exactly 6 runs per cell and the analysis needs 6 valid ones: solved by D56 |
| **D56** | R = 8 (author, 25 Dec 2026): each of the 17 base cells of E1 to E3 has 8 planned runs, and a base cell runs once in each of 8 blocks; E4 (20 per cell) and E5 (30, 30, 3) stay and spread over the 8 blocks. 279 runs instead of 245. **Why:** the analysis needs 6 valid runs (`MIN_R`, unchanged) and never repeats an invalid one, so with 6 planned runs one invalid run emptied a cell; if 2 % of the runs are invalid, all 17 cells survive with a probability of 13 % at 6 runs and 99 % at 8. **Every valid run counts**; the interval stays the range (coverage 96.9 % at 6, 98.4 % at 7, 99.2 % at 8), so for cells that lose no run a claim gets harder, not easier (simulated chance of a claim at a true shift of 3 standard deviations: 59 % at 8 against 8, 71 % at 6 against 6). A cell can now lose two runs and still support a claim, so a claim names the valid runs and the failed checks, all 279 rows are run, and no run is added later (PREDICTIONS 1.2). Decided before the freeze and before any cloud run. Time: about 20 to 21 h, at worst about 32 h; the campaign's deadline is +36 h |
| **D57** | `KafkaPerfTestParityTest` is removed (author, 26 Dec 2026). **Why:** Kafka and KRaft are covered from the literature only (D19), so no measured number depends on it, and it failed under laptop load several times (N3, the last time on 26 Dec beside another job). What it checked for the measured systems, the harness against a native tool, is G3 (etcd and Paxos, on the campaign servers). The suite has 542 tests. The class and its javadoc are last in `3902734` |
| **D58** | Only nodes 1 to 4 are in the spread placement group; nodes 5 to 7 have no group; the default zone is `eu-north-1c` (26 Dec 2026, the author left the choice to the tooling: "decide what"). **Why:** the first three applies failed with `InsufficientInstanceCapacity`. With all 7 nodes on different racks AWS placed 3 of 7 nodes in `eu-north-1a`, 3 of 7 in `eu-north-1b`, 4 of 7 in `eu-north-1c` (00:43 to 00:54 UK). A test reservation of 4 more `m8id.large` in `eu-north-1b` without the group was given at once, so the racks were the limit, not the servers (EC2 user guide: a launch in a spread group fails when there is "insufficient unique hardware"). **Effect:** the 7 canary runs and 255 of the 279 campaign runs use nodes 1 to 4 only and keep the design of D54. In the 24 runs of E3 two nodes can share a rack or a host; Chapter 5 names this limitation. No frozen prediction, golden, server type or price changed |
| **D59** | G3 outside the band for etcd (author, 26 Dec 2026, 13:21 UK): go on to the pilot, **keep the 15 % band, report the miss**; no frozen prediction changes. Every run now records what the open-loop clock adds: `send_delay_p50_us`, `send_delay_p99_us` (planned moment to real send) and `p50_from_send_us` (the median timed from the real send, as the native tools time it) in `manifest.json`, over the committed post-warmup ops, `null` when there is none. No reported latency changes. `g3.py` prints them beside the median; no limit and no exit code reads them. They are stated next to H-CFT-2 (b), the one prediction that divides by the etcd–Paxos gap. G3 runs again in the pilot, once at 225 ops/s and once at 75 % of etcd's measured maximum; all rounds are reported. After round 3 the author confirmed (26 Dec): the campaign runs whatever the last round says, the etcd client is not changed, and the thesis reports every round and its cause; a change only for what blocks the campaign. **Also:** `harness_rate` and `harness_errors` use `[30s]`: with `[5s]` over a 5 s scrape both files were empty in all 11 AWS runs (replayed on the canary's snapshot: 0 samples before, 35 after, 225.0 ops/s); a test now refuses a rate window shorter than four scrapes |
| **D60** | A larger load generator for the rest of the pilot and for the campaign: `m8id.2xlarge` (8 vCPUs, 32 GB) instead of `m8id.large` (2 vCPUs, 8 GB) (author, 26 Dec 2026, 17:44 UK). **Why:** in the first ladders the load generator was at its own limit. etcd: the harness ran out of memory at 22737 writes/s while the etcd nodes were at 1 to 9 % CPU. Paxos: 76.2 % CPU at 9095 (limit 70 %). EPaxos: 100 % at 7276 while its nodes fell to about 2 %. CometBFT n = 4 reached its own limit (745) with the load generator at about 10 %. **Not changed:** the consensus nodes, the load model, the check limits, the goldens, the frozen predictions. **Proof before use:** the steps that failed run first on the new machine, against limits fixed before (`docs/PILOT_CHANGES.md` C1); the result is still OPEN. Quota: 24 of 32 vCPUs. 1.238 → 1.654 USD per hour without VAT |
| **D61** | Which ladder counts when a ladder is repeated (author, 26 Dec 2026, 18:11 UK, before the first repeated step). One criterion for all systems: a ladder is repeated only if the CPU of the load generator passed 70 % at its highest qualifying step or at the next one, so etcd, Paxos and EPaxos, not CometBFT. The new ladder has the same steps from the first one, and it alone sets `r_max` and the window, also when it is lower. All sizes of one system use one load generator and one jar. The thesis reports both sets. If the load generator is again the limit, `r_max` is reported as a lower bound. **Why:** the choice is made before the new numbers exist, so it cannot follow them. Dated addendum in `docs/PREDICTIONS.md`; no frozen line changes. `step_test.py rates` gets the new trees and only the `tendermint` folder of the first tree |
| **D62** | The speed of the three Paxos leader kills of the campaign (author, 26 Dec 2026, 20:20 UK, before the retest): 50 % of r_max as planned; if that kill is not valid, the highest of the tested speeds 4548, 2274 and 1137 that gives a valid run. **Why:** the node that forwards the writes keeps each of them in memory and can run out of it. No check changes. **Outcome (27 Dec 2026, 01:53 UK):** 4548 and 2274 are not valid, 1137 is, so 12.5 % of r_max in `campaign/matrix.yaml` and `pilot-baselines.yaml`; dated addendum in `PREDICTIONS.md`. Details: `PILOT_CHANGES.md` C6 |
| **D63** | Nine extra short etcd runs in the pilot (author, 27 Dec 2026, 02:02 UK): 44409 writes/s, 120 s, n = 3, 5 and 7, three each. **Why:** the 8 GiB storage limit of etcd ends the ladder at the same step for every size, so the ladder cannot show an effect of the size. Extra observation only: no r_max, no window, no prediction changes. The way to read them was written before the first run: `PILOT_CHANGES.md` C7 |
| **D64** | The harness reads the median of Paxos about 0.17 ms and that of etcd about 0.08 ms higher than the native tools at 75 % of r_max; nothing changes for the campaign (27 Dec 2026, 02:37 UK; independent review and orchestrator, by the author's rule "no changes unless it is blocking"). After the last run: G3 at the campaign's rates and a test of the CPU sleep states, on the same servers. Details and the effect on each result: `PILOT_CHANGES.md` C4 |
| **D65** | The provisional limits of the checks (not committed < 1 %, window < 95 %, convergence <= 20 %, warm-up drift <= 10 %) are the limits of the campaign, and the warm-up stays (27 Dec 2026, 03:40 UK, by the author's rule "no changes unless it is blocking"). The nine baselines pass every check; the largest warm-up drift is 4.3 %. Details: `PILOT_CHANGES.md` C8 |

---

## 5. Open issues

### 5.0 Open on 2026-12-22 (current)

The tables after this subsection are the September state, kept as history.
Most of their rows were closed by B1–B3 before 14 Dec (§0), or dropped by
D19 (C1, C1b, C2, C4, N-18). They were not re-checked row by row for this
update.

**Open:**

| # | Issue | Next |
|---|---|---|
| **Outlier window** | One outlier p99 at any qualifying step sets the campaign window (D40), for example a first step that hits JIT or a leader election. No tool path lowers it: `rates` keeps the largest p99 over all trees, so a rerun does not help (runbook §8, `afa4ea5`). For CometBFT a large window can trip `gen_plan.py`'s T12 refusal (window per live node ≥ 900; a `leader_kill` row has n − 1 live nodes). The refusal is loud, not silent | Read `p99_step` before `gen_plan`. Decide only if the T12 refusal trips in the pilot, for example with a named, recorded run exclusion in `rates` |
| **Java review 22 Dec, left open** | Outside the measured campaign (D19, D23): Paxos and EPaxos runs with a fault that kills nothing carry no evidence of it (D48); a timed-out Kafka write at a low rate can still miss `latency_timedout.hlog` (D48). HotStuff keeps no logs when its client does not start, and no docker events. Small: the host-fault sweep at start-up stops at the first node that SSH cannot reach (the start still fails closed) | After the campaign |
| **SSH from anywhere** (infrastructure review, point 7) | The security group admits port 22 from every address. Since D54 no VM holds a cloud token, but the loadgen holds the private thesis key. The login needs the author's key. Closing it to the author's own address can lock them out when that address changes | The author decides before the apply: leave it, or an `admin_cidrs` variable |
| **Logs of a failed cluster start** (G2 check, 26 Dec) | When a cluster does not start, no container log is collected and the next run's sweep removes the containers: `RemoteRunner` calls `startCluster` outside its evidence step. Only the exception text stays | No measurement is at risk. If a start fails on AWS, read `docker logs` on the nodes before the next launch |
| **`loadgen_cpu` judges the warmup** | As `window_headroom` did before D47. On the laptop 6 of its 32 FAILs come from the warmup alone, and all 6 runs fail another gate too (review CR-A). A change relaxes the gate | The author decides at the pilot read-out |
| **CometBFT T12 at E5** | If CometBFT's `r_max` at n = 4 is 900 ops/s or more, its E5 cell at 50 % fails T12 after the kill (open since 14 Dec) | **Closed 26 Dec 2026:** r_max is 745, E5 runs at 372 with 2232 / 3 = 744 writes in flight per live node. Before: Decide at the pilot: lower that cell's rate, or raise CometBFT's RPC connection limit (a golden change, read again at G2) |
| **PROVISIONAL thresholds** | `baseline_error_rate` 0.01, `window_headroom` 0.95, `convergence` 0.20, and the warm-up drift limit 0.10 (D39) are not yet set from measured data | **Closed 27 Dec 2026 (D65):** they are the limits of the campaign. Before: The author sets each from the pilot read-out (§0); a constant change is test-first, before the campaign |
| **Clock-sync gate (F-S6)** | DONE 26 Dec 2026: gate 6 needs `clock_sync` = 1 and `clock_est_error` < 5 ms (D35) | none |
| **N1** | A fault run's status is its pre-mark window (D29), so no `error_rate > 0.5 ⇒ failed` rule remains. `step_test.py readout` prints one N1 line per `leader_kill` run (`e251f67`) | At the pilot: the Paxos `leader_kill` line says `kept`. If it says EXCLUDED, decide before the campaign |
| **Mixed-jar tree** (review B-R7 R2) | Attempts set aside by a jar older than `6b51488` are in the flat `/root/failed-attempts/`, and `collect.sh` no longer copies them. `verify.sh` does not check them | Deploy a new jar only on a fresh tree. The pilot and the campaign use fresh VMs and one jar |
| **Plan-done line** (review B-R7 L1) | A row whose budget is spent is counted under "skipped (resume)" in the plan-done line and the heartbeat. The runbook says so, and `verify.sh` prints the row's journal reason | Optional: count spent rows apart |
| **Analysis follow-ups** (review B-A2) | `capacity_pairs.csv` lists entries that no run ties to the archive (L5). H-BFT-2's step count is not computed: it is counted by hand from the two `r_max` values, rounded to whole steps. The flush-share threshold is decided: on the point share (author, 22 Dec) | Nothing before the pilot |

**Closed by the merges since 14 Dec:**

| # | Issue | Closed by |
|---|---|---|
| F-S1 | The metrics export read its window before the last scrape, so `rate()` extrapolated and gate 1 failed on an invented loadgen CPU | `12a3b17` |
| F-S2 | Every CometBFT row failed on the VMs: the image runs as non-root and cannot write the testnet directory | `3d7a4bc` (D43; golden change) |
| F-S3 | The Paxos survivors' hot-loop log (≈ 300 MB) overran the 30 s SSH bound: two logs lost, temp files left on the nodes | `630d854`, `36e69ae` (D43) |
| F-S5 | CometBFT's gate 3 missed a real kill: the extra round is shorter than one 5 s scrape | `eb1b260`, `75424e2` (D34) |
| F-S7 | Convergence judged a fault run on post-fault seconds | `77feba3`, `0fb8dc5` |
| F-S8 | Gate 3's ±60 s window accepted a witness that moved before the fault | `4303925`, `048d4a4` (D34) |
| Collect | A killed attempt with no file gave an empty SHA256SUMS, and `collect.sh` failed | `be29e1a` |
| Launch | The runbook's `launch()` held the laptop until the plan ended; it needed a hard-coded inventory | `ca1934a`, `3588fa2` |
| Retry budget | A resume reset the retry budget: up to 3 attempts across one kill. A glued or unwritten journal line lost the count | `e8ec1f7`, `f6adfd8` (D41) |
| Tree lock | Two `campaign-run` JVMs could run one plan on one tree | `1108330` (D42) |
| Calibration test 1.11 | `OpenLoopPauseCalibrationTest` (the opt-in Ctrl-Z check, the gate's one skipped test) | Cut by the author on 18 Dec 2026. `WorkloadEngineTest.stallLatencyIsChargedAgainstIntendedTime` still pins the coordinated-omission correction |
| Optional harness additions | (a) the Paxos leader from the Ballot in the manifest would have recorded which node led each steady run; (b) the sha256 of `node_facts.tsv` in the manifest would have tied the `env.*` keys to the exact testbed record; (c) the CometBFT proposer at the kill would have made H-BFT-3's rotation dependence computable | Decided by the author on 18 Dec 2026: not done |
| Missing rows | `analyse.py` did not name a planned run with no manifest | `df871ef` (D41) |
| Failed attempts | One `failed-attempts/` folder served every tree on the loadgen | `6b51488` (D42) |
| Exports | `cmt_block_intvl` was empty (a histogram base name); no etcd leader flag was exported | `71fd245` |
| Window | The window came from one p99 sample at `r_max` (36 for EPaxos on Compose) | `4b92d9e` (D40) |
| Hints | A `rates` refusal hint left out the ladder's options, and its rungs drifted by 1 op/s | `80ea46d`, `0f0b9f4` |
| `--ladder` checks (review B-R7 R1, R3) | `step_test.py plan --ladder` built a default ladder for a misspelt system and ignored a system outside `--only` or given twice; a malformed value ended in a traceback. It now refuses each with exit 2. R4 (a hint made from a hint-made tree drifts 1–2 op/s, above every existing rung) is a documented limit | `70b98c4` |
| Step test | No tool found `r_max` (D22) or wrote `rates.json`; a step plan ran and retried every step | `c6b1ef6` (D37) |
| Key stream | "The same key stream" was false: keys came from an unseeded `ThreadLocalRandom` | `89268a9` (D36) |
| Run length | No tool checked the warm-up length | `0b831af` (D39) |
| Archive | A campaign archive did not carry its `rates.json` | `1383e87` (D38) |
| Doc defects | The query count in `README.md` and `LOCAL_TESTING.md` (now 26, as in `export_queries.txt`); `baseline_error_rate` absent from the methodology | `099cefd`, `71fd245`; the second was closed before 14 Dec (`1f309fc`) |

### September state (history)

Closed findings F1–F76 with their evidence live in
`docs/archive/FINDINGS_LEDGER_F1-F76.md` — the audit trail, kept because code
comments reference F-numbers. The 2026-09-02 review of the
`thesis-handoff-2026-08-21` pack is in `docs/HANDOFF_REVIEW_2026-09-02.md`,
which carries the evidence. **Read that file's §7 before trusting this
table**: C4, C3, M1, M4, M6 were accepted from the handoff author's registry
and re-verified at file:line by a later review pass, but the *rest* of §5's
rows are backed by an executed command and these five were not, originally.
Only what is still OPEN is here.

### Blocking — proven, and each one silently destroys data or money

| # | Issue | Proof | Fix |
|---|---|---|---|
| **C1** | Every **HotStuff** run is discarded. Its manifest carries no `error_rate`; `gateBaselineErrorRate` FAILs on a missing field; HotStuff's scenario is always `baseline`, so the SKIP never fires | **Executed**: `valid=false`, then `analyse.py` → `0 runs, 1 excluded (baseline_error_rate)` | SKIP for the systems that have no engine-measured error rate, via the existing `hasNoThroughputSeries` seam; add `window`, which *is* available from `spec.window()`. **An `error_rate` field is NOT implementable** — `HotStuffSummary`'s nine fields carry no error or failed-op count, so the SKIP branch is the only real option |
| **C2** | **Fixing C1 alone still gives Chapter 11 nothing.** `analyse.py` never opens `summary.txt`; every number it builds comes from `read_throughput`/`read_latency`, and HotStuff writes neither | **Executed** with C1 patched: `valid=true`, and `cells.csv` → `hotstuff,baseline,4,0.0,1000,1` — an `n` and nothing else | Add a `summary.txt` reader and a **separate** HotStuff table. No shared latency figure (Level Γ) |
| **M2** | **CometBFT `kill`/`double_kill` fault runs are discarded.** `cmt_rounds` is a *gauge* that returns to 0 on commit, checked as a counter (`last > first`) | `export_queries.txt:38` + `ValidityChecker.java:592-594`. **Not "every" fault run** — `:593` also passes on a `node_up` drop, which rescues partition and packet_loss; kill and double_kill are the bite, and the gate's own javadoc says `node_up` cannot witness a `docker kill` | Route `tendermint` to `seriesExceedsZeroInWindow`, the branch `kafka_urp` already uses. **M1 made this bite harder**: before the 2026-09-03 fix the cross-series comparison gave the gauge an *accidental* chance of passing (different nodes resting at different round numbers); grouping by series removed the accident |
| **C1b** | **HotStuff's verdict is a formality.** `runHotStuff` calls `ValidityChecker.check` (via `writeHotStuffResults`) but never calls `exportMetrics` or `collectDockerEvents`, so gate 4 and every metric gate SKIP **by construction** — for every HotStuff cell, forever. Pre-existing; found by the 2026-09-03 audit, not caused by M3 | `RemoteRunner.java` — `runHotStuff` has neither call; `writeHotStuffResults` has the check | Fold the collectors into the HotStuff path too, or state in the methodology that HotStuff cells are graded on the harness gates alone. Gate 4 asks about *unexpected* restarts, which is exactly a baseline concern, and HotStuff is baseline-only |
| **N-16** | **Nothing deploys the observability stack.** One `cloud-init.yaml` for all roles; no `docker compose up`, no copy of `observability/` | `main.tf:157`; nothing in `scripts/` does it — `collect_block.sh` only copies results *back* | Write `scripts/deploy_obs.sh` |
| **N-5** | **`prometheus.yml` placeholders are never substituted**, and `NODE4` is hardcoded at n=3 | No writer anywhere in `scripts/ infra/ harness/src/main/` | Install `patches/scripts/render_obs_config.sh` |
| **N-7** | `MatrixRunner` has **no failure ceiling** — a systemic fault bills all night and produces nothing | `MatrixRunner.java:322` | Re-implement the breaker (the shipped patch is stale, §6 P0.9) |
| **B-1/2/3** | **The loadgen cannot run the harness at all.** Three things nothing provisions: (1) **no JRE** — `cloud-init.yaml`'s package list has no JDK and `grep -rniE 'jdk\|openjdk' infra/ scripts/` returns **0** hits, yet `RemoteRunner` SSHes to `10.0.0.11+` and so can only run **on** loadgen; (2) **no private key on loadgen** — Terraform installs only the public key (`main.tf:43`) while `Inventory` hands `SSH_KEY=~/.ssh/hetzner_thesis` to `SshjExecutor`; (3) **nothing ships the jar** — no script copies it, and `RemoteRunner.java:412` reads `observability/export_queries.txt` relative to CWD while its javadoc credits `collect_block.sh`, which only copies results *back*. | Greps + file:line, this review. (2) is recorded **only** in `docs/archive/HONEST_REVIEW_V6.md:36-39`, i.e. in a DEPRECATED file, and appears in no current plan | `scripts/bootstrap_loadgen.sh` — §6 Phase 0.15 |

**N-16 + N-5 together are the campaign-killer.** With no Prometheus, the
exporter writes header-only files, `hasMetrics` is true, and the §4 meta-rule
turns every empty series into a **FAIL** — so every run is `valid: false`,
every cell grades **C**, and `analyse.py` excludes the entire campaign. The
run still bills in full.

### Serious — correctness of what gets recorded

| # | Issue | Fix |
|---|---|---|
| **C4** | E-SCALE does not measure what it claims. **The finding as written is half wrong** — `KafkaDriver.java:95` already does `rf = Math.min(3, bootstrap.size())`, so RF is not "pinned at 3". The two real defects are the **cap at 3** (so a size-5 or size-7 scalability cell still replicates to 3 and E-SCALE compares nothing) and **`PARTITIONS = 6`** (`KafkaDriver.java:61`), which measures six Raft groups against etcd's one | Remove the cap; `min.insync.replicas = ⌊n/2⌋+1`; 1 partition for E-SCALE plus one *declared* 6-partition production-shaped cell. **Client-side only — does NOT touch goldens** |
| **N-20** | etcd runs on its **default 2 GiB backend quota** with no auto-compaction; ~1.95 M writes at 1 KB exhausts it, so any cell above ~4,000 ops/s for 480 s trips `NOSPACE` mid-run | Set the quota and auto-compaction in the etcd recipe. **Touches goldens.** Measure `etcd_mvcc_db_total_size_in_bytes` on the canary |
| **C3** | Operations that hit the 5 s driver bound leave the histogram entirely — unevenly (Paxi loses ~100 % of its tail mass, etcd a few percent) | Second histogram at the bound; report `p99_success` **and the timed-out count** in the manifest and every fault caption |
| **M4** | Accumulated open-loop backlog is discarded at loop exit — understates p99/max, worst for the system that stalled most, i.e. for the ranking itself | Record the remainder as `omitted_by_schedule` |
| **M6** | Warmup is judged by *completion* time while latency is charged to *intended* time | Judge by intended. One line |
| **M5/M8/M9** | `events_dropped` is written and no gate reads it; grade **A** is unreachable (`durability` always SKIPs); the SKIP set is read from `reports.get(0)` only | Three small fixes; see also §5 note below |
| **N-6** | No free-disk check anywhere | `patches/scripts/disk_guard.sh` |
| **N-17** | `analyse.py` never merges `.hlog` histograms, so figure **F3** cannot be produced and the methodology's headline latency claim is half-made | Implement the merge with a `--selftest` case first |
| **N-18** | `runHotStuff` throws `UnsupportedOperationException` for every non-BASELINE cell — three in a row would trip the new breaker on a by-design refusal | Count unsupported cells as *skipped*, never *failed* |

### Carried from before, unchanged

| # | Issue | Next |
|---|---|---|
| **F75** (half) | `picocli` declared, shaded, used by nothing | Spend it (M1.3) or drop it. P3.11b |
| **F76** | A `verify` once ran 90 of 177 tests and still reported success | **Watch.** Did **not** recur on 2026-09-02 (37 of 37 classes, 5:48). If it returns, capture `target/surefire-reports/` *before* re-running |
| **N1** | `error_rate > 0.5 ⇒ failed` could exclude the preregistered paxi wedge and DOUBLE_KILL | Verify at the pilot. Superseded by §5.0's N1 row |
| **N2 / D-9** | **CLOSED 2026-12-13.** The signed application PDF was purged from every branch (history rewritten with `git filter-branch`, all commit SHAs changed; old→new map kept outside the repo). `corpus/*-signed*` is now in `.gitignore`. Clones made before 2026-12-13 hold the old history: never push from them. GitHub may still serve cached views of old commits by SHA until GitHub Support purges them. |

**Two documentation defects found in this review** (both CLOSED: see
§5.0, "Doc defects"), both cheap: the
`baseline_error_rate` gate is enforced but appears in **no** methodology
document (its `GateSpec` cites "§4.1 / F52"; neither string exists in
`DATA_ANALYSIS_METHODOLOGY.md` or `METRICS_AND_SOURCES.md` — the mirror of
F40), and `export_queries.txt` has **23** queries where `README.md:59` and
`LOCAL_TESTING.md:430` say 25 — the latter as *expected output*, so following
that doc shows a false failure.

**Decisions the author still owes** — each blocks a queue item:

- **P2.6 scope** — the durability oracle. The one gate that SKIPs for want of
  a *decision*, and the reason grade **A** is unreachable.
- **HotStuff fault preregistration** — target semantics, the `faults` field,
  and whether the upstream client survives a mid-run kill.
- **D-11** — Phase C on `ccx23` (2 physical cores) or `ccx33` (4), against
  HotStuff's published 8. ≈ €9 gross. Decide *after* the pilot measures
  whether HotStuff is crypto-bound here.
- **D-4** — the E-CTRL deadline. If controller failover is not merged and
  green by that date, Ch. 5 and Ch. 8 become analytical chapters with a
  stated reason. Write that sentence *before* the deadline.

---

## 6. The plan — six phases to the campaign

> D54: AWS, see §4. The Hetzner commands, types and prices in this section are
> the September state (history).

> **Published as one page:** [https://claude.ai/code/artifact/466a87d7-247c-4dbd-a128-752d0bf33c46](https://claude.ai/code/artifact/466a87d7-247c-4dbd-a128-752d0bf33c46)
> — §5's blockers and this section's six phases, with the evidence behind each.
> Source: `docs/artifact/plan.html`. Republish from that path to keep the URL.


**The organising constraint, and it governs the whole ordering:** *anything
that changes golden text must land before the G2 read-through.* The handoff
pack's own plan puts C4 after G2, which would invalidate the signature the
moment it is given — §7.2 gate 6 exists for exactly this. Phase 0 therefore
absorbs every golden-touching change.

The second constraint is the old one: **do first whatever cannot be fixed
after the VMs are billed.**

Phases 0–1 cost **€0**. Phase 2 costs about the price of a coffee. Nothing is
billed before Phase 2.

### Phase 0 — free, and blocking. Everything that must precede the goldens.

TDD throughout: failing test first, `mvn21 clean verify` green with the count
read from Maven's own summary line, one commit per step.

| # | Step | Touches goldens? | Done when |
|---|---|---|---|
| **0.1** | **C1** — the gate SKIPs for systems with no engine-measured error rate (`error_rate` is **not** derivable from the HotStuff SUMMARY); add `window` from `spec.window()` | no | A HotStuff-shaped manifest reaches `valid: true`; a red test first, on the manifest **production actually writes**. **Not done until 0.5b too** — `valid: true` alone still yields a cell of `{n: 1}` |
| **0.2** | **M2** — `tendermint` uses the gauge witness | no | A recovered-chain fixture (rounds 0→2→0) passes gate 3 |
| ~~0.3~~ ✅ | **M3 — DONE 2026-09-03.** `finishRun` gathers the metrics export, the SUT/aux logs and the docker-events audit, and only then calls `writeResultsAndCheck`. Red first, on the production string: `"container_restarts", "state": "SKIP", "detail": "no events/ dir"` | no | ✅ `RemoteRunnerTest#faultRunIsJudgedAgainstTheEventsAuditItJustCollected` |
| ~~0.3b~~ ✅ | **M1 — DONE 2026-09-03.** `counterIncreasesInWindow` groups by series and requires the increase *within* one. Confirmed at file:line first: `PrometheusExporter.java:177-179` writes series-major rows; `ValidityChecker.java:657-663` compared `s.get(0)` to `s.get(size-1)` across all of them; the `node_up` rescue at `:593` does not fire for a `docker kill` | no | ✅ Three tests — a fixture where no series moves but ordering fakes a rise (was PASS), one where a real increment was masked by a higher-resting node (was FAIL), and one in the exporter's real four-column layout |
| **0.4** | **N-20** — etcd backend quota + auto-compaction. **The only golden-touching item in the plan.** Size it from published guidance now and accept that canary 2.16 may revise it (see the note under Phase 3) | **YES** | Golden updated first as the spec, provider matches verbatim |
| **0.5** | **C4** — remove `KafkaDriver`'s RF cap at 3, set `min.insync.replicas = ⌊n/2⌋+1`, 1 partition for E-SCALE plus one declared 6-partition cell | no — client-side | A size-5 cell replicates to 5; `kraft-size3` golden **unchanged** (verify by running the golden test, do not assume) |
| **0.5b** | **C2** — `analyse.py` reads `summary.txt`; HotStuff gets its own table | no | A HotStuff cell yields real numbers, not `{n: 1}` |
| **0.6** | **N-16** — write `scripts/deploy_obs.sh`: scp `observability/` + the rendered config to obs → `docker compose up -d` → wait `/-/ready` → assert **every target `up`** | no | Runs against a local Prometheus; refuses to return 0 with any **expected** target down. **"every target up" is unachievable as written**: `prometheus.yml` declares jobs for all seven systems while only one SUT runs, and the `harness` job (:9400) is live only *during* a cell. Scope the assertion to the `node` job plus the active SUT's job |
| **0.7** | **N-5** — install `patches/scripts/render_obs_config.sh` | no | Renders for n=2, 3, 4, 7; `promtool check config` green (install promtool) |
| **0.8** | **`main.tf` hardening** — `cpx21`→`cx33`, `ccx33` 0.1923→0.2219, IPv4 line item, **cost fails closed** on an unpriced type. Patch applies clean (`infra/`, `-p1`) | no | `terraform validate`, `fmt -check`, and the 8 `tftest` runs green — install `patches/tests/` **in the same commit** |
| **0.9** | **cloud-init hardening** — docker-daemon readiness, log ceiling, `fio`/`iperf3`/`ethtool`/`rsync`. Patch applies clean | no | `cloudinit_lint.py` exit 0 |
| **0.10** | **N-7 + N-18** — **re-implement** the circuit breaker (the shipped patch is stale: 2/3 and 2/2 hunks fail). Abort on 3 consecutive or >25 % of ≥8 attempted; `heartbeat.json` after every cell; exit 2 | no | Breaker unit tests; `journal(...)` and `gradeCells(...)` preserved; unsupported cells counted as **skipped** |
| **0.11** | **N-6 + collection hardening** — `disk_guard.sh`, `campaign_watchdog.sh`, `collect_block-hardening.patch` (clean), one `REMOTE_RESULTS` name shared by harness and scripts | no | The watchdog is **seen to fire once** |
| **0.12** | **M5/M8/M9** — a gate reads `events_dropped`; the SKIP set aggregates across *all* reports, not `reports.get(0)`; grade **A** made reachable | no | A cell with heterogeneous SKIPs grades correctly — the case no test covers today |
| **0.13** | **D-9 / N2** — purge `corpus/` of the signed application PDF, **from history**. Regenerate `corpus/MANIFEST.tsv` **in the same commit**, or `corpus.py verify` fails on a manifest row with no file. (It is an administrative form, not a source: the corpus is 41 papers + 1 form) | no | `git log --all -- corpus/<file>` empty; `corpus.py verify` exit 0; force-push while private |
| **0.15** | **B-1/2/3** — `scripts/bootstrap_loadgen.sh`: install `openjdk-21-jre-headless` + `rsync`, push the private key to `/root/.ssh/`, push the jar, `deploy/inventory.env` and `observability/export_queries.txt` into the CWD the harness runs from. Add the JRE to `cloud-init.yaml` in the same commit (it is the cheaper half). Fix `RemoteRunner.java:412`'s javadoc, which names the wrong script | no | `java -version` and a loadgen→node SSH both succeed on a freshly applied cluster |
| **0.14** | Doc corrections: query count 23, P3.4's `< €0.10`, P3.5's type list, VAT, `hcloud primary-ip list` in runbook §7, N-11's phantom `logs/`, the `baseline_error_rate` clause into the methodology | no | — |

**Exit criteria:** `mvn21 clean verify` green with the count on Maven's own
line and ≥ 4 minutes; `terraform validate` + `tofu/terraform test` green;
every golden-touching change landed.

### Phase 1 — free. The gate and the dress rehearsal.

| # | Step | Owner |
|---|---|---|
| **1.1** | **G2 — read all nine goldens against their header checklists (four are new or changed in B2: etcd-size3-start-stop, etcd-size3-nofsync-start-stop, tendermint-size4-start-stop, tendermint-size7-start-stop; §0 item 1) and sign off, dated.** Phase 0 changed the etcd and Kafka goldens on top of the three already changed (F69 sweep, derived `slow_node` timeout, packet-loss severity) | **AUTHOR** |
| **1.2** | **Canary Stage 0 — €0.** `hcloud server-type list` · `hcloud server-type describe cx33` · **`hcloud server-type list -o json | jq '.[].prices'`** (net *and* gross per location, straight from the API; `hcloud pricing` is a recent-CLI convenience and may not exist on your version) · `hcloud location list` · `terraform plan -var consensus_node_count=2` | **AUTHOR** |
| **1.3** | **P3.5** — transcribe every price from `hcloud pricing` into `local.hourly_eur`. **Any disagreement with the handoff's cost model resolves in favour of `hcloud pricing`** | **AUTHOR** |
| **1.4** | `preflight.sh` green; one real boot of `cloud-init.yaml` under multipass/QEMU (closes N-10); record `df -h /` on the booted VM as the disk baseline | either |

**Pass criteria:** `cx33` appears and **`cpx21` does not** — confirming the
blocking finding at zero cost. `terraform plan` shows **`6 + N_vms`**
resources (6 singletons + one `hcloud_server` per VM), so the canary's
`consensus_node_count=2` → 4 VMs → **10 to add**. `LOCAL_TESTING.md §3.3`
records the formula by execution: 11 at n=3, 15 at n=7, 12 at n=4. **Do not
expect 12** — that figure belongs to the 6-VM Phase-C shape.
**If Stage 0 fails, stop.** A wrong type here is a five-minute edit; the same
type at Stage 1 is a failed apply on the day you first spend money.

### Phase 2 — the canary, driven BY HAND. ≈ €1.10 gross. First contact.

> **Superseded (2026-12-18):** the canary is now the 7 runs of
> `campaign/canary.yaml` on the D21 shape, `docs/CAMPAIGN_RUNBOOK.md` §8
> step 0 (§0 item 4). The text below is kept as history.

**Revised 2026-09-03 — the canary is performed manually, at n=3, and the two
are the same session.** Running a hand-driven walk *and* a scripted canary
would pay twice for one answer. The step-by-step commands are
**`docs/FIRST_MANUAL_DEPLOY.md`**; the 18 checks below stay exactly as they
are and serve as its checklist.

**n=3, not n=2.** Quorum on two nodes is two, so `LEADER_KILL` at n=2 leaves
*zero* quorum — check 2.14 could only ever prove fault *mechanics* there
(the caveat is spelled out in its row). At n=3 the survivors re-elect,
`throughput.csv` shows the gap and the recovery, and the SSH sequence is
diffable line-for-line against `goldens/etcd-size3-start-stop.txt`. The cost
of the difference is ≈€0.26. `terraform plan` then shows **11**, not 10 —
`6 + N_vms` with 5 VMs, the figure `LOCAL_TESTING.md §3.3` already records by
execution at n=3.

**Phase 0.15 is a hard prerequisite** — or its three steps are done by hand
in the session (`FIRST_MANUAL_DEPLOY.md` S7), which is the point of doing it
manually once.

Original n=2 shape, kept for reference: **Phase-A topology with `consensus_node_count=2`** — 2×`ccx13` + loadgen
+ obs = 4 servers. **€0.2203/h for the VMs alone; €0.2230/h once Phase 0.8's
patch adds the primary-IPv4 line item**, which is what `terraform plan` will
print — expect the second number, not the first. Two hours ≈ €0.45 net /
€0.55 gross; **budget three hours = €0.67 net / €0.83 gross** and plan for
that, not for the two-hour figure. Every euro here depends on prices this
project has **never read from Hetzner** — Phase 1.3 replaces them all. The repo's old `< €0.10` is unachievable — Hetzner rounds
partial hours **up**, so any apply at all costs one full hour.

**Set a phone timer for three hours the moment you press apply.**

| # | Check |
|---|---|
| 2.1 | `terraform apply -var consensus_node_count=2` succeeds; **10** resources (`6 + N_vms`, see Phase 1) |
| 2.2 | `deploy/inventory.env` correct; `CONSENSUS_NODE_COUNT=2` |
| 2.3 | SSH from the laptop, no password prompt |
| 2.4 | `cloud-init status --wait` → `done`, no failed units |
| 2.5 | `docker chrony stress-ng xxd jq curl fio iperf3 ethtool` all resolve |
| 2.6 | The four pinned digests are pre-pulled |
| 2.7 | **`sudo` semantics** — one real `tc` and one real `iptables` as the harness runs them |
| 2.8 | Private-net routing; **record the interface name** `ip -o route get` resolves |
| 2.9 | **`deploy_obs.sh` brings Prometheus up and every target reports `up`** — the N-16/N-5 regression check |
| 2.10 | `up{role="consensus"}` and `up{role="loadgen"}` both non-empty |
| 2.11 | `chronyc tracking` inside the 5 ms gate on every node |
| 2.12 | No provider command approaches the 30 s SSH bound |
| 2.13 | **One real etcd cell end-to-end** → all four artifacts, `environment == "hetzner"`, **and `validity.json` with the metric gates actually PASSing**. **`--size 2` is mandatory and is not the default**: `Main.java:101` defaults `--size` to `SystemUnderTest.ETCD.defaultClusterSize()` = 3, and `RemoteSshProvider.java:126` then throws `clusterSize must be 1..2 (provisioned nodes), got 3`. Verified by execution against a 2-IP inventory |
| 2.14 | **Each fault type does what it claims — MECHANICS ONLY at n=2.** Quorum on two nodes is two, so `kill` leaves *zero* quorum and `partition` gives a 1\|1 split with no majority: "the loadgen→leader path still works" is vacuous here, because the leader can commit nothing. `DOUBLE_KILL` would kill both. This checks that the rules are installed and healed, **not** the D15 semantics — those wait for Phase 4's smokes at size 3. Verify the *effect*, not the exit code: `kill` → container gone and `up{}` drops · `packet_loss` → netem on the *resolved* iface, ping loss visible · `partition` → pairwise DROP rules **and the loadgen→leader path still works** · `slow_node` → `stress-ng` running, node CPU rises. Then `heal()` and confirm every rule is gone |
| 2.15 | **`node_facts.sh` on all four VMs, committed.** fsync p50/p99, single-core scalar, inter-node RTT matrix, threads-per-core. **This expires** — after the campaign the hardware is gone and unrecoverable |
| 2.16 | **N-20 measurement** — `etcd_mvcc_db_total_size_in_bytes` across the cell, to size the quota with evidence |
| 2.17 | **N-15 measurement** — bytes of SUT log per node per second, and the gzip ratio, to close the one unmeasured volume term |
| 2.18 | `terraform destroy`; **`hcloud server list` AND `hcloud primary-ip list` both empty**; record the actual cost from the console |

**Green** = 2.1–2.18 pass, evidence kept in the canary's archive
(`~/thesis-archives/canary/<UTC>`, runbook §8 step 0) and the result written
in §0, cluster destroyed. **Amber** (understood, local fix) — destroy, fix, re-run;
a second canary is another €0.44 and that is the whole point of spending
€0.55. **Never carry an amber into a €14 phase.** **Red** in the fault
injector or the private network — destroy immediately and treat it as a code
task.

### Phase 3 — free. What the canary taught, plus what changes the record.

Only now, with real numbers in hand.

| # | Step |
|---|---|
| **3.1** | **Only if canary 2.16 contradicts 0.4's figure**: resize the etcd backend quota. This is the one place the plan can be forced to break **D18**, and pretending otherwise would be worse than saying it: 0.4 must pick a quota before anyone has measured `etcd_mvcc_db_total_size_in_bytes`. Mitigation — size 0.4 generously enough that measurement is expected to *confirm* it; if it does not, the etcd golden is re-read and **re-signed**, and that is a known, bounded cost, not a surprise |
| **3.2** | **C3** — second histogram at the driver bound; timed-out count into the manifest |
| **3.3** | **M4** — `omitted_by_schedule` into the manifest |
| **3.4** | **M6** — warmup judged by intended time |
| **3.6** | **Hardware provenance** — `node_facts.sh` wired per apply, a 12-char `hw_fingerprint` in every manifest, and two gates: **12** intra-run homogeneity (fail-closed) and **13** cross-block continuity (warn + downgrade) |
| **3.7** | **N-17 / M7** — implement `.hlog` merging in `analyse.py`, `--selftest` case first. Without it there is no F3 and the methodology's headline claim is half-made |
| **3.8** | `docs/PREDICTIONS.md`, append-only, committed **before** any campaign run |

### Phase 4 — G3 and the pilot. First real billing.

| # | Step |
|---|---|
| **4.1** | Per-system remote smokes, one short cell each |
| **4.2** | **G3** — harness vs `kafka-producer-perf-test`, `etcd benchmark`, Paxi's benchmarker. A ratio table with an explanation for every value outside 15 % (band confirmed by the author, 22 Dec); 0.8–1.25× is printed beside it |
| **4.3** | **M6.2 pilot** — n=2 baseline per system; fix **every** `PROVISIONAL` threshold numerically from pilot variance |
| **4.4** | Decide **D-11** (`ccx23` vs `ccx33`) on the pilot's evidence, not on taste |
| **4.5** | Re-check **N1** — does `error_rate > 0.5 ⇒ failed` delete the preregistered paxi wedge? |

**Exit:** no `PROVISIONAL` constant remains.

### Phase 5 — the campaign. ≈ €80 gross, hard cap €100.

**Run the runbook's shape (D16), not `--simulation standard`.** Measured on
the shipped jar: `standard` at four rates emits **120 runs** (D14's severity
sweep doubles PACKET_LOSS), ≈20 h/system. `EXECUTION_AND_COST_MODEL`'s
per-system budget plans **76 runs ≈ 12.0 h** and already counts both
packet-loss severities. The code does not implement the plan; the plan is
right. Units matter: 120 **runs** = 24 **cells** at n=5.

**The saturation search comes first and is not optional** — the sweep rates
R1..R4 are 25/50/75 % of a *measured* saturation, which is why
`Simulations.java` keeps rates an operator input. Budget it:

```bash
# block 0 — saturation search, THEN saturation at n=5. R1..R4 are derived
#           from its result (25/50/75% + saturation). ~30 min + 5x10 min.
campaign-run --system <s> --scenarios baseline --rates 0 --reps 5

# block 1 — baseline across the derived rate sweep              → 15 runs
campaign-run --system <s> --scenarios baseline --rates R1,R2,R3 --reps 5
# block 2 — every fault at ONE rate (packet_loss x2 severities) → 25 runs
campaign-run --system <s> --rates R2 --reps 5 \
  --scenarios packet_loss,network_partition,slow_node,double_kill
# block 3 — the failover distribution                           → 30 runs
campaign-run --system <s> --simulation failover --rates R2
```

That is 5 + 15 + 25 + 30 = **75 runs ≈ 11.5 h**, against the cost model's 76
≈ 12.0 h — i.e. this reproduces the plan the repo already costed, which is
the point. It is **not** a budget saving; `--simulation standard`'s extra 45
runs buy fault×rate combinations no figure consumes.

Plus **n=20 for Paxos vs EPaxos at two conflict rates** (D17) — the only cell
pair that yields a *finding*, and the registered prediction is a crossover, so
one rate tests neither end. Marginal ≈10 machine-hours, ≈€3–6.

**No block runs without the breaker and the watchdog armed**, and the watchdog
must have been seen to fire once (0.11).

**If time runs short, cut in this order:** the 6-partition cell → PACKET_LOSS
at 30 % → sizes 5 and 7 for KRaft → DOUBLE_KILL. **Never cut** the Level Α
conflict sweep, the failover trials, or the baseline.

**The real financial risk is not the campaign — it is a forgotten cluster.**
Phase C at ≈€19/day costs €133 in a week, more than the entire planned
campaign. Destroy discipline is the only cost lever that matters.

### Phase 6 — analysis and writing.

`M6.4` analysis v2 (pooled histograms, Holm–Bonferroni, ECDFs, the eight
figures), then the chapters. **Five chapters and two tables are writeable
before any measurement exists** — the handoff's `02-THESIS-SKELETON.md §5` is
the reference, and Ch. 9 first needs the Castro & Liskov PDFs, which are not
in `corpus/`.

### What is deliberately NOT in this plan

`S4.2` report generator (delete it if unread after the pilot) · `M1.3` picocli
· HotStuff fault scenarios (needs the preregistration decisions in §5) ·
`P2.6` durability oracle (needs the scope decision) · `F8/P2.0` scheduler
scaling (build **only** if G3 shows achieved < 99 % of target).

## 7. Merge runbook — `eighth-review-tier1` → `main`

> **STATUS, 2026-09-02 — read this before the runbook below, which was
> written when the merge had not happened.** Three of its statements are now
> false:
>
> 1. **The merge already exists**, locally, as `38eb11f` in
>    `~/Downloads/cbt-main` — so §7.1's "`main` has **not** moved" and
>    §7.3's steps 0–2 describe work that is done. It is **not pushed**
>    (`origin/main` is still `9e9fbdd`, 30 behind).
> 2. **Gate 1 now holds.** `mvn21 clean verify` on `38eb11f` → 243 tests,
>    BUILD SUCCESS, 05:48, 37/37 classes. See the §0 header.
> 3. **`seventh-review-tier1` is NOT a strict subset.**
>    `git log main..seventh-review-tier1` → `81794f7`
>    (`docs/SESSION_CLOSE_2026-08-15.md`). §7.3's step 5 deletes both
>    branches; doing that as written **loses that file**. Cherry-pick it
>    first, or accept the loss knowingly — its substance (F76 and the
>    read-the-count-from-Maven mitigation) is already carried in §5 and
>    §7.2 gate 1, so the loss is of the record, not the knowledge.
>
> **What still blocks the push:** gate 6, the goldens. Do not push `main`
> and do not delete any branch until §6 Phase 0 is complete and Phase 1.1
> (G2) is signed — Phase 0 deliberately changes two more goldens (N-20,
> C4), so signing now would mean signing twice. Keep a `pre-merge-eighth`
> tag until the canary is green: a deleted rollback target is not a
> rollback target.

### 7.1 The situation as of 2026-08-15 (superseded — see the status note above)

```
main  9e9fbdd ────────────────────────────────────────────►  (has NOT moved)
        └── seventh-review-tier1  172d1f0   (7 commits, IDLE)
                └── eighth-review-tier1  e8561f6   (27 commits total)
```

- `eighth-review-tier1` is a **strict superset** of `seventh-review-tier1`
  — `git log seventh..eighth` is empty in the "unique to seventh"
  direction (verified: 0 commits). Merging eighth brings both.
- `main` has **not advanced** since the branch point, so the merge is
  **conflict-free by construction**, not by luck.
- Both worktrees are clean; both branches are pushed to `origin`.

### 7.2 The gate — all nine must hold before merging

Full detail in `GIT_WORKFLOW.md`; summarised so this runbook stands alone.

| # | Gate | How |
|---|---|---|
| 1 | **Suite green, count verified** ✅ **2026-09-03** | `cd harness && mvn21 clean verify` → BUILD SUCCESS with the count read from Maven's **`Tests run:` summary line**, ≥ 248. A suspiciously fast run (<4 min) is a FAILED gate until the count is confirmed — that is F76. **Held on `fbf51fe`: 248, 05:24, 37/37 classes.** Re-run after Phase 0 |
| 2 | **Environment could run the tests** | Docker up; `docker images \| grep -E 'paxi:6823d0b\|hotstuff:dc01ac8'` shows both |
| 3 | **Findings ledgered with evidence** | §5 above + the archived ledger |
| 4 | **This file updated** | §0 date, §2 state, §6 queue |
| 5 | **TDD evidence stated** | each behaviour-changing commit names its red |
| 6 | **Goldens re-read if touched** | ⚠ **THEY WERE.** Queue #1 is a hard precondition of this merge |
| 7 | **No `terraform apply`** | `hcloud server list` empty / no `infra/` state change |
| 8 | **Doc authority sweep** | done — see §8 |
| 9 | **Branch pushed** | ✅ `ninth-review-handoff` at `e0de6ae` on `origin`, working tree clean. `main` is deliberately NOT pushed — gate 6 blocks it |

> **Gate 6 is the one that blocks today.** The F69 host-sweep block, the
> derived `slow_node` timeout, and packet-loss severity all changed golden
> text after the ledger last called the goldens FINAL. **Do not merge before
> queue #1.**

### 7.3 The merge, step by step

```bash
# 0. From the eighth worktree, confirm the gate
cd ~/Downloads/cbt-eighth/harness
mvn21 clean verify                      # read "Tests run:" — expect >= 243
cd ~/Downloads/cbt-eighth
git status --short                      # must be empty

# 1. Confirm main has still not moved (if it HAS, see 7.5)
git fetch origin
git log --oneline eighth-review-tier1..origin/main   # expect: empty

# 2. Merge with --no-ff, so the review pass stays visible as a unit
git checkout main
git merge --no-ff eighth-review-tier1 -m "merge: eighth review — \
simulation specs, rules-as-record, confidence grading, full validity layer"

# 3. Re-verify ON main. Merging cannot break a test, but gate 1 is about
#    the tree you are about to publish, not the one you tested.
cd harness && mvn21 clean verify
cd ..

# 4. Publish
git push origin main

# 5. Retire the branches. WARNING (2026-09-02): `seventh` is NOT contained
#    in the merge — it carries 81794f7 (docs/SESSION_CLOSE_2026-08-15.md).
#    Check first, and cherry-pick or accept the loss deliberately:
git log --oneline main..seventh-review-tier1     # must be EMPTY before deleting
git push origin --delete eighth-review-tier1 seventh-review-tier1
git branch -d eighth-review-tier1 seventh-review-tier1
```

### 7.4 Retiring the second worktree

The `seventh-review-tier1` worktree at `~/Downloads/consensus-bench-thesis`
has been idle since 2026-08-14 and its branch is fully contained in the
merge. **Do not delete it before the merge lands** — it is the only
independent copy if something goes wrong.

```bash
# AFTER step 4 above succeeds:
cd ~/Downloads/cbt-eighth
git worktree remove ~/Downloads/consensus-bench-thesis
git worktree list        # should show cbt-eighth only
```

Then decide where the canonical checkout lives. `~/Downloads/cbt-eighth` is
a working name for a review branch, not for the project — either rename the
directory or re-clone to a stable path and delete both. Whichever you pick,
update `GIT_WORKFLOW.md`'s "Local:" line, which currently names the old path.

### 7.5 If `main` HAS moved (it has not, but for next time)

`git merge origin/main` into the branch FIRST, resolve there, re-run the
full gate, then merge to main. Never resolve conflicts on `main` — a
half-merged `main` is the one state no one can reason about, and this
project's whole history is about not creating states like that.

### 7.6 What this merge delivers to `main`

27 commits. In one sentence each:

- **Correctness that would have corrupted data:** F70 (an overflowed event
  log can no longer pose as a measurement), F69 (a leaked netem/iptables
  fault can no longer outlive the JVM that injected it), F52 (a baseline
  that failed 49% of its ops is no longer `valid`), F53/D14 (two packet-loss
  severities no longer share one directory and one hash).
- **The validity layer, made real:** `ValidityChecker` wired in, the
  Prometheus exporter, harness self-metrics, the docker-events audit — 1 of
  10 gates evaluating became 9 of 11.
- **The evidence layer:** named simulations published as JSON, rules and
  false-positive triage written into every verdict, the per-simulation
  journal, GRADE-adapted cell grades, and `analyse.py` failing closed.
- **Confidence before the VMs:** fault effects proven on real containers,
  the export path proven against a real Prometheus, the host toolchain's
  exit codes measured on the campaign's own OS.

---

## 8. Document map

**One driver, many references.** This file is the driver. Everything else is
consulted, not planned from.

| Document | Role |
|---|---|
| **`PROJECT_STATE.md`** (this file) | **THE DRIVER** — decisions, issues, queue, merge plan |
| `MASTER_PLAN.md` | Decision rationale D1–D15 |
| `DATA_ANALYSIS_METHODOLOGY.md` | **Wins on methodology.** Statistics, validity gates, threats to validity |
| `IMPLEMENTATION_PLAN.md` | **Wins on acceptance criteria.** Milestones M0–M6, gates G1–G3 |
| `CAMPAIGN_RUNBOOK.md` · `EXECUTION_AND_COST_MODEL.md` | Campaign operations, phases, cost, retrieval protocol |
| `GIT_WORKFLOW.md` | Branch convention, the 9-item gate, concurrent-session protocol |
| `SIMULATION_AND_RULES_ANALYSIS.md` | Prior-art survey with citations + the S0–S5 design. **§9 is thesis material** — the answer to "why not Jepsen/Gatling?" |
| `METRICS_AND_SOURCES.md` · `OBSERVABILITY_AND_EXPECTATIONS.md` | Preregistered expectations and false-positive catalogue |
| `LOCAL_TESTING.md` · `PER_ALGORITHM_TEST_GUIDE.md` · `MONITORING_GUIDE.md` | Operator guides |
| `MEASUREMENT_DIAGRAMS.md` · `JAVA_HARNESS_ASSESSMENT.md` | Architecture and rationale |
| `examples/` · `SSH_SETUP.md` | Sample data, planned SSH switch |
| **`learn/index.html`** | **The onboarding curriculum.** Six stages, 22 stops through the code in dependency order, with the prerequisite concept per stage, self-check questions, and external references (papers, videos, visualisations). Published: [https://claude.ai/code/artifact/52a65d7d-10e1-4032-b5a8-92568e08a4a1](https://claude.ai/code/artifact/52a65d7d-10e1-4032-b5a8-92568e08a4a1) |
| **`NEXT_SESSION.md`** | **The session handoff.** Orientation (including which worktree is stale), verified state with the command behind each number, the environment traps, the next increment, and what only the author can do |
| **`FIRST_MANUAL_DEPLOY.md`** | **Superseded (2026-12-18): the canary is `CAMPAIGN_RUNBOOK.md` §8 step 0.** History: the September Phase 2 session, command by command. The author's hand-driven canary at n=3: tooling, key, token, price gate, apply, loadgen bootstrap, obs by hand, one baseline + one `leader_kill` cell, collection, analysis, destroy |
| `HANDOFF_REVIEW_2026-09-02.md` | **Evidence ledger** for the `thesis-handoff-2026-08-21` review: every finding's verdict against *this* tree, what was executed, and what was not |
| **`../thesis/`** | **The document this benchmark produces.** Bilingual LaTeX, its own checks, its own README. Governed by §9.7: no code or corpus change lands without an alignment review |
| `../scripts/check_alignment.sh` · `../corpus/MANIFEST.tsv` | The alignment check and the corpus index it reads |
| `archive/` | **History, not guidance.** Includes the full F1–F76 findings ledger |

**Authority when they conflict:** live code > `IMPLEMENTATION_PLAN` +
`DATA_ANALYSIS_METHODOLOGY` > this file > other docs > `archive/`. This file
wins on *what to do next*; those two win on *how it must be done*.

**Archived in this consolidation** (moved to `archive/`, not deleted):
`PENDING_TASKS.md` → `FINDINGS_LEDGER_F1-F76.md` (the evidence trail),
`WORK_QUEUE.md` and `HOW_TO_CONTINUE.md` (folded into §6 and §3),
`CONTINUATION_PROMPT.md` (superseded by this file being self-contained).

---

## 9. Working agreement

1. **Execute, don't assert.** If a claim can be compiled, run, or parsed,
   do it and show the evidence. Every "verified" in this file has a command
   behind it.
2. **TDD, strictly.** Failing test first, red for the *right* reason.
3. **One increment per session-step.** Stop at checkpoints with done /
   evidence / not-verified / next.
4. **Honest review every time.** Separate verified from assumed; name what
   was not tested. Skipped verification is this project's documented primary
   failure mode.
5. **Respect the gates.** G1 (done) / G2 (blocked on queue #1) / G3. Never
   advance on confidence — the evidence must exist.
6. **Never `terraform apply`** before G2. Laptop numbers are never thesis
   data.
7. **Every change to `harness/`, `analysis/` or `corpus/` is followed by a
   thesis-alignment review, in the same session.** `thesis/` is the document
   this benchmark exists to produce, not a separate concern. Run
   `./scripts/check_alignment.sh`, then state which chapters you checked and
   what you found — *"no thesis impact"* is a finding and must be written
   down; it is not the same as not looking. The three couplings and what the
   script cannot see are in `CLAUDE.md`.
8. **Update this file at session end.** It is the only thing a fresh session
   reads first.
