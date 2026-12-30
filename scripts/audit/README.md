# scripts/audit/

These scripts check a collected archive again. They are the checks of Chapter 5, "Why the numbers can
be trusted". They contact no server and change nothing in the archive.

```bash
scripts/audit/check_archive.sh ARCHIVE [PLAN]    # about 20 s
scripts/audit/prove_fail.sh ARCHIVE              # about 3 minutes
```

- `ARCHIVE` is a folder that `scripts/collect.sh` made. The raw data of the campaign is not in the repository.
- `PLAN` is the plan of the runs. Without it, the script takes the plan of the campaign of December 2026.
  For another archive, give its own plan: `ARCHIVE/results/plan.tsv`.
- You need Docker (image `prom/prometheus:v2.53.0`), `curl` and Python 3.11 or newer. No Python package is necessary.
- Exit code 0: all checks passed. Exit code 1: at least one line starts with `FAIL`. A file or a value that is
  missing is a `FAIL`. A line with `none` says that the archive has no run of this kind.

## The checks
| Check | File | It looks for | It does not show |
|---|---|---|---|
| 1 | `check_archive.sh` | a file that changed after the copy (checksums) | a file that is not in the list, or a change before the list was made |
| 2 | `files_gaps.py` | a planned run, a file or a log that is missing; more than 15 s without a metric | if the content is right |
| 3 | `recompute.py` | another percentile, count, rate or gap than in `manifest.json`, `latency.csv` and the `runs.csv` of `analyse.py` | an error of the harness when it wrote the raw files: both programs read the same files. The failover time is checked to the second only |
| 4 | `gates.py` | another result for three validity checks: planned rate, window, CPU of the load generator | the other validity checks |
| 5 | `snap_check.py` | a hole over 30 s in the Prometheus snapshot, or a machine that is not there | anything between two samples (5 s) |
| 6 | `prom_vs_csv.py` | a metric file that differs from the snapshot, for the first run, the last run and one run per system | the other runs |
| 7 | `counters_vs_harness.py` | a commit counter of etcd more than 0.1 % from the harness, or of CometBFT more than 2 % | Paxos and EPaxos: Paxi has no such counter |
| 8 | `cpu_vs_grafana.py` | a CPU value of the busiest node more than 1.2 points from the formula of the Grafana panels | an error of the samples: both use the same ones |
| 9 | `failover_vs_logs.py` | fewer than 24 of 30 CometBFT trials (80 %) where the client and the logs of the validators agree within 0.03 s | etcd: its logs give the election in whole seconds only |

- **Check 2** knows two trials of Paxos with incomplete logs (event 2 of the [diary](../../campaign/campaign-2026-12/DIARY.md)).
  It prints them as `known`.
- **Check 3** runs `analysis/analyse.py` first. With the package `hdrhistogram`, it also compares the share of timed-out writes.
- **Check 8** rounds the difference to one decimal, because the limit and `runs.csv` have one decimal.
- **Check 9** uses the definition of `thesis/figures/results/plot_results.py`: the kill is the first lost connection in
  the logs of the other validators, about 0.02 s before the mark of the harness. Counted from the mark, 23 trials agree and not 24.

`prove_fail.sh` copies six runs and damages the copy in eight ways, one at a time. The good copy must pass, and the
right check must refuse each damaged one. No damage is made for checks 7 to 9 alone. `scripts/test_ops.sh` tests
checks 2, 3 and 9 on small made-up runs. All this finds damage, not a wrong setup of the experiment.

## What they print on the archive of the campaign
```
ok    1 checksums of results/: 11431 files match
ok    1 checksums of failed-attempts/: 320 files match
ok    2 every planned run is there: 279 rows, 279 have a run, 0 do not
ok    2 every run has its files, no gap in its metrics: 279 runs, 0 problems, 2 known
ok    3 analyse.py runs on the archive: analysed 271 runs into 24 cells (8 excluded — see excluded.csv)
ok    3 values computed again: 279 runs, 4478 values compared, 0 different
ok    4 validity checks computed again: 279 runs, 0 different
ok    5 the snapshot opens in Prometheus: Prometheus Server is Ready.
ok    5 the snapshot covers all runs: 9 of 9 machines, 0 holes over 30 s, 0 machines do not cover all runs
ok    6 export queries = CSV files: 6 runs x 27 queries, 28843 values, 0 different, 0 only on one side
ok    7 commit counters = harness: etcd 56 runs, at most 0.07 % apart (limit 0.1 %); tendermint 32 runs, at most 1.99 % apart (limit 2.0 %)
ok    8 CPU of the busiest node = Grafana formula: 208 runs, at most 1.20 points apart (limit 1.2)
ok    9 failover times = logs of the validators: 24 of 30 trials within 0.03 s (limit 80%)
PASS  ARCHIVE
```
```
accepted  the undamaged copy
refused   one byte of a log changed: check 1
refused   latency.hlog deleted: check 2 3
refused   one second of throughput.csv changed: check 3
refused   p99 in the manifest 1 % higher: check 3
refused   a validity check turned from PASS to FAIL: check 4
refused   30 s cut out of metrics/node_cpu.csv: check 2 6
refused   one value of metrics/node_mem_used.csv changed: check 6
refused   the newest block of the snapshot deleted: check 5 6 7
PROVED: accepts the good copy, refuses the eight damaged ones
```
