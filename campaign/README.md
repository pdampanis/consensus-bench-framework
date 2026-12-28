# campaign/

The inputs of the runs. A **matrix** (`.yaml`) lists the cells: system, cluster size, scenario
and load. `scripts/gen_plan.py` turns a matrix and a **rates file** into a **plan** (`.tsv`),
one row per run. **r_max** is the highest speed (writes per second) that a system holds; a matrix
gives each load as a percentage of it. A **window** is the most writes that wait at one time.

## Steps
Run from the repository root. Choose any whole number for `<N>`; it sets the run order.
`--inventory deploy/inventory.env` exists after the servers are up (`docs/REPLICATE.md`).

1. Canary (a first test on new servers, never data):
   `python3 scripts/gen_plan.py --matrix campaign/canary.yaml --rates campaign/canary-rates.json --seed <N> --out canary.tsv --inventory deploy/inventory.env`
   You see `7 runs in 1 blocks`.
2. Step ladders, to find r_max (rising speeds until the system does not keep up):
   `python3 scripts/step_test.py plan --only etcd:3 --only paxos:3 --only epaxos:3 --only tendermint:4 --out step-plan-e1.tsv`
   You see `56 runs in 4 ladders`. After the runs, write the rates file:
   `python3 scripts/step_test.py rates <archive>/results --matrix campaign/pilot-baselines.yaml --out rates-e1.json`
   The campaign also needs ladders for `etcd:5`, `etcd:7` and `tendermint:7`. Then give `rates`
   both results folders and no `--matrix`. The default ladder of etcd ends at 18190 writes/s, below our
   r_max of 28422. `pilot-2026-12/step-plan-r2.tsv` goes higher (`docs/REPLICATE.md`, step 12).
3. Pilot baselines:
   `python3 scripts/gen_plan.py --matrix campaign/pilot-baselines.yaml --rates campaign/pilot-2026-12/rates-e1.json --seed <N> --out pilot-baselines.tsv --inventory deploy/inventory.env`
   You see `9 runs in 2 blocks`.
4. Campaign:
   `python3 scripts/gen_plan.py --matrix campaign/matrix.yaml --rates campaign/pilot-2026-12/rates-e1.json --seed <N> --out plan.tsv --inventory deploy/inventory.env`
   You see `279 runs in 8 blocks`.
5. Start a plan on the servers:
   `scripts/aws/run_plan.sh <plan.tsv> <out> [rates.json]`. Give the rates file for steps 3 and 4.

`rates-e1.json` holds the speeds of our pilot. On other servers, make your own with step 2.

## Files
| File | What it is |
|---|---|
| `canary.yaml`, `canary-rates.json` | the canary and its fixed speeds (not measured) |
| `pilot-baselines.yaml` | two runs per system at 75 % of r_max, one Paxos leader kill |
| `matrix.yaml` | the campaign: 279 runs in 8 blocks |
| [pilot-2026-12/](pilot-2026-12/README.md) | the plans and speeds of the pilot, in the order they ran |
| [campaign-2026-12/](campaign-2026-12/README.md) | the campaign: its plan, its diary and its [report](campaign-2026-12/REPORT.md) |
