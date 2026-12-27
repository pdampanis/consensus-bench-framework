# The pilot of 26 and 27 December 2026, as it ran

The exact plans and speeds, so that the pilot can be repeated. The reasons and the
results are in `docs/PILOT_CHANGES.md`. Every plan starts with
`scripts/aws/run_plan.sh <plan> <out>`. To get a plan of your own from the same
rules, use `scripts/step_test.py` and `scripts/gen_plan.py` (`docs/REPLICATE.md`).

| Order | Plan | Results folder | What it answers |
|---|---|---|---|
| 1 | `step-plan-e3-cmt7.tsv` | `pilot-step-e3-cmt7` | the ladder of CometBFT, n = 7 (smaller load generator) |
| 2 | `step-plan-etcd-n3-ext.tsv` | `etcd-ext-oom-2026-12-26` in the archive, no valid run | higher steps of etcd; the first load generator ran out of memory (C1) |
| 3 | `acceptance.tsv`, `acceptance-kill.tsv` | `accept-1`, `accept-kill-1` | is the larger load generator enough? Test 1 (C1) |
| 4 | `acceptance2.tsv`, `acceptance-kill.tsv`, `acceptance-kill25.tsv` | `accept-2`, `accept-kill-2`, `accept-kill25-2` | test 2, with 16 HTTP clients and more ports (C2, C5) |
| 5 | `step-plan-r2.tsv` | `pilot-step-r2` | the ladders that count: etcd n = 3, 5 and 7, Paxos, EPaxos (C3) |
| 6 | `acceptance-kill.tsv`, `-kill25.tsv`, `-kill12.tsv` | `accept-kill-3`, `accept-kill25-3`, `accept-kill12-3` | the speed of the Paxos leader kill (C6, D62) |
| 7 | none: `scripts/g3.sh` | `g3/<UTC>` | the harness against the native tools (C4) |
| 8 | `etcd-size-1.tsv` to `-3.tsv` | `etcd-size-1` to `-3` | etcd above its storage limit, short runs (C7, D63) |
| 9 | `pilot-baselines.tsv` (not in this folder yet) | `pilot-baselines` | two runs per system at 75 % of r_max, one Paxos leader kill |

`rates-e1.json` holds r_max and the windows of all seven pairs of system and size.
Plans 8 and 9 and the campaign use it. The check of the load generator after a run
is `scripts/aws/accept.py`, on the load generator. The first ladders (n = 3 and
CometBFT n = 4) have no file here: their plan is `results/plan.tsv` in the archive.
