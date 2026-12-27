# Replicate the campaign from any machine

From `git clone` to the tables of Chapter 6. This page gives the order and the
commands; `docs/CAMPAIGN_RUNBOOK.md` explains each step and wins if the two differ.
Everything here is free until step 6.

## What is not in this repository
| Missing | Where it comes from |
|---|---|
| The images `paxi:6823d0b`, `oracles`, `hotstuff:dc01ac8` | built in step 2 from pinned sources |
| The harness jar | built in step 3 |
| An SSH key and an AWS login | yours, step 4 |
| `deploy/inventory.env`, `infra/aws/terraform.tfstate` | written by `terraform apply`. They hold addresses and account numbers, so git ignores them. **Only the machine that has the state file can run `terraform destroy`:** apply and destroy from the same machine, or copy `infra/aws/terraform.tfstate` by hand |
| The raw results | in the archive that `collect.sh` makes (1 to 3 GB for the campaign, estimate) |

## 1. Tools
Linux, Docker, Java 21, Maven 3.9, Terraform >= 1.7, AWS CLI >= 2.32, `promtool`,
`jq`, `rsync`, Python 3.12.
```bash
git clone https://github.com/pdampanis/consensus-bench-framework && cd consensus-bench-framework
python3 -m venv ~/cbt-venv && ~/cbt-venv/bin/pip install -r analysis/requirements.txt
```

## 2. Images
```bash
docker build -t paxi:6823d0b infra/paxi
docker build -t oracles infra/oracles
docker build -t hotstuff:dc01ac8 infra/hotstuff     # only the test suite needs it
```
An image that you build has another image ID than ours; the source commits are the same.
The ID goes into the provenance of each run.

## 3. Tests and the jar
```bash
(cd harness && mvn clean verify)                    # the count is in docs/LOCAL_TESTING.md §1
sha256sum -c .goldens.sha256                        # 9 OK
~/cbt-venv/bin/python analysis/analyse.py --selftest
scripts/test_ops.sh
```

## 4. Account and key
An AWS account with a quota of at least 24 vCPUs ("Running On-Demand Standard instances",
L-1216C47A) in `eu-north-1`. A new account can need a request for this.
```bash
ssh-keygen -t ed25519 -C thesis -f ~/.ssh/aws_thesis -N ""   # answer n if it asks to overwrite
aws configure set region eu-north-1 --profile thesis
aws login --profile thesis                          # at most 12 h; needed for steps 5, 6 and 11
export AWS_PROFILE=thesis
```

## 5. Plan, free
```bash
cd infra/aws && terraform init && terraform validate
terraform plan -var expires_at=$(date -d '+12 hours' +%s)    # 30 to add
```

## 6. Servers: billing starts (USD 1.654 per hour without VAT, prices of 24 Dec 2026)
Steps 6, 8, 9 and 11 also exist as one command each. They run the same scripts, stop
at the first problem and hide the account number:
| Command | What it does |
|---|---|
| `scripts/aws/deploy.sh '+36 hours'` | checks that nothing exists, plans, applies |
| `scripts/aws/setup.sh` | the dead-man switch, monitoring, the load generator, the images, the preflight |
| `scripts/aws/run_plan.sh <plan> <out> [rates.json]` | preflight and disk check for this plan, then starts it |
| `scripts/aws/shots.sh` | the pictures of finished runs, one folder per experiment, while the servers live |
| `scripts/aws/close_session.sh <archive> ...` | verifies every archive again, destroys, proves ZERO |

By hand:
```bash
terraform apply -var expires_at=$(date -d '+12 hours' +%s)   # campaign: '+36 hours'
cd ../.. && scripts/install_deadman.sh deploy/inventory.env  # 9 times "live dry run: ok"
scripts/bootstrap_loadgen.sh deploy/inventory.env
scripts/ship_images.sh deploy/inventory.env
scripts/deploy_obs.sh deploy/inventory.env
scripts/preflight.sh deploy/inventory.env                    # 0 failed
```
The servers delete themselves after `expires_at`, the loadgen and obs 24 h later.

## 7. Canary: 7 runs, never data
```bash
python3 scripts/gen_plan.py --matrix campaign/canary.yaml --rates campaign/canary-rates.json \
    --seed 1 --out canary.tsv --inventory deploy/inventory.env
scripts/preflight.sh deploy/inventory.env canary.tsv
sed -n '/^launch() {/,/^}/p' docs/CAMPAIGN_RUNBOOK.md > /tmp/launch.sh && . /tmp/launch.sh
scripts/disk_guard.sh deploy/inventory.env && launch canary.tsv canary
REMOTE_RESULTS=canary scripts/campaign_watchdog.sh deploy/inventory.env   # its own terminal
```

## 8. Comparison with the native tools, and the pilot
Runbook §8: `scripts/g3.sh`, then the step ladders of `scripts/step_test.py`, which write
`rates.json`. The predictions (`docs/PREDICTIONS.md`) are frozen before the pilot.
The exact plans of our pilot, their order and our speeds are in `campaign/pilot-2026-12/`.

## 9. Campaign: 279 runs, about 20 to 21 h
```bash
python3 scripts/gen_plan.py --matrix campaign/matrix.yaml --rates rates.json \
    --seed <N> --out plan.tsv --inventory deploy/inventory.env
scripts/preflight.sh deploy/inventory.env plan.tsv
scripts/disk_guard.sh deploy/inventory.env && launch plan.tsv results rates.json
COLLECT_DEST=~/thesis-archives/campaign scripts/campaign_watchdog.sh deploy/inventory.env
```

## 10. Copy and check, before any destroy
```bash
scripts/collect.sh deploy/inventory.env ~/thesis-archives/campaign
scripts/verify.sh ~/thesis-archives/campaign/<UTC>            # SAFE TO DESTROY
scripts/evidence.py ~/thesis-archives/campaign/<UTC> ~/thesis-archives/evidence
```

## 11. Stop the bill
```bash
(cd infra/aws && terraform destroy -var expires_at=$(date -d '+12 hours' +%s))
scripts/zero_aws.sh                                           # ZERO
```

## 12. From the data to the thesis
```bash
~/cbt-venv/bin/python analysis/analyse.py ~/thesis-archives/campaign/<UTC>/results \
    --rates rates.json --out out --write-meas thesis/data/measurements.tex
(cd thesis && make thesis-en.pdf)
```
