# Reproduce the campaign, step by step

This guide goes from `git clone` to the values and plots of Chapter 6. Each step names the machine, the
command, the time, what you should see, and what to do when it fails. The failures in this guide happened to us.
Steps 1 to 5 are free. **Servers cost money from step 6 until step 18.**

| Machine | What it is | What you do on it |
|---|---|---|
| **Your computer** | Linux with Docker | every command of this guide, unless a step says another machine |
| **Load generator** | one server, `m8id.2xlarge` | nothing by hand. It runs the Java program, which sends all writes and starts and kills the nodes |
| **Nodes 1 to 7** | seven servers, `m8id.large` | nothing. **Do not log in to them while a plan runs** |
| **Monitoring server** | one server, `t3.medium` | nothing. You look at its Grafana through a tunnel |

## Choose your path

| You want | Steps | Time on servers | Cost, computed ¹ |
|---|---|---|---|
| to see the program work | 1 to 3 | none | 0 |
| one experiment, for example the etcd leader kill | 1 to 9, then [Only one experiment](#only-one-experiment) | about 40 min | about 1 USD |
| the 279 runs at our speeds | 1 to 10, 13 to 15, 17 to 19 | about 20 h | about 33 USD |
| the same, with speeds measured on your servers | 1 to 15, 17 to 19 | about 28 h | about 46 USD |
| the tests after the campaign, on top | 16 | about 5.5 h more | about 9 USD more |

¹ Our price of 1.654 USD per hour for all nine servers, times the hours. Prices of 24 December 2026, without VAT.
We have not seen an invoice, so compare with your own.

## 1. Install the tools

**Goal:** the same tools on your computer. **Time:** depends on what you have.

| Tool | Needed | We used |
|---|---|---|
| Linux with GNU tools | yes; macOS and Windows are not tested | Linux 6.8 |
| Docker with Compose | yes | 29.9.0 |
| Java (JDK) | 21 | Amazon Corretto 21.0.7 |
| Maven | 3.9 | 3.9.11 |
| Python | 3.12 or newer | 3.12.3 |
| Terraform | 1.7 or newer | 1.17.3 |
| AWS CLI | 2.32 or newer, for `aws login` | 2.44.8 |
| `promtool` | yes, it is part of the Prometheus download | 3.17.0 |
| `jq`, `rsync`, `ssh`, `git` | yes | from the distribution |
| `google-chrome` | only for the pictures of step 17 | |

```bash
git clone https://github.com/pdampanis/consensus-bench-framework && cd consensus-bench-framework
python3 -m venv ~/cbt-venv && . ~/cbt-venv/bin/activate
pip install -r analysis/requirements.txt pyyaml
```

Run every command of this guide from the root of the repository. Activate the environment again in each new
terminal: `. ~/cbt-venv/bin/activate`.

**If it fails:** `No module named 'yaml'` in a later step means that the environment is not active, or that `pyyaml` is missing.

## 2. Build the images

**Goal:** the images that no registry has. **Time:** a few minutes.

```bash
docker build -t paxi:6823d0b infra/paxi             # Paxos and EPaxos
docker build -t oracles infra/oracles               # the systems' own benchmark tools: step 7 copies them, step 11 uses them
docker build -t hotstuff:dc01ac8 infra/hotstuff     # only the tests need it
```

Each Dockerfile fixes the commit of its source. Your image gets another ID than ours, and the source is the same.
The image of etcd (3.4.30) and of CometBFT (0.38.17) comes from a registry, fixed by its digest.

**Check:** `docker images` lists the three names.

## 3. Test and build the program

**Goal:** a tested jar. **Time:** about 7 minutes for the full suite.

```bash
(cd harness && mvn clean verify)
sha256sum -c .goldens.sha256
python3 analysis/analyse.py --selftest
scripts/test_ops.sh
```

**You should see:**

```text
Tests run: 551, Failures: 0, Errors: 0, Skipped: 0
```

Then 9 times `OK`, `selftest OK` (about 1 minute) and `all ops cases pass` (about 2 minutes). The jar is
`harness/target/consensus-bench-0.1.0-SNAPSHOT.jar`, 77 MB. To build it without the tests:
`(cd harness && mvn -DskipTests package)`.

**One run on your computer:** the same program, with three real etcd nodes in Docker.

```bash
java -jar harness/target/consensus-bench-0.1.0-SNAPSHOT.jar local-run --size 3 --rate 100 --duration 6 --warmup 2
```

```text
local-run run=local001 system=etcd size=3 mode=100 ops/s open-loop duration=6s warmup=2s window=64 valsize=256 conflict=0.0
committed(after warmup)=400 errors=0 throughput=100.0 ops/s
latency us: p50=6979 p95=121023 p99=269823 p99.9=298751 max=298751
results -> results-local/etcd/baseline/size3/local001
teardown complete ...
```

Your latency will differ: ours was 3.7 ms on one day and 7.0 ms on another. The analysis refuses such a run,
because its `manifest.json` says `"environment": "local"`.

**If it fails:**
- An error about an image: build the images of step 2.
- `client version 1.32 is too old`: Docker 29 needs Testcontainers 1.21.4 or newer. The repository has it, so pull again.
- The suite ends in less than 4 minutes: not all tests ran. Look for containers of an earlier run
  (`docker ps -a --filter name=thesis-`).
- One test fails: read `harness/target/surefire-reports/<Class>.txt`. More in [LOCAL_TESTING.md](LOCAL_TESTING.md).

## 4. Prepare the AWS account, the key and the login

**Goal:** an account that can start nine servers. **Time:** minutes, or days if AWS must raise a limit.

1. Use an account that has nothing else in the region `eu-north-1` (Stockholm). The scripts demand an empty region.
   Log in as a user who may create IAM roles, for example an administrator: Terraform makes one role for the automatic deletion.
2. Use the Paid plan, as we did. The Free plan probably does not allow these server types.
3. Open Service Quotas, then Amazon EC2, then "Running On-Demand Standard instances" (`L-1216C47A`).
   You need at least 24 vCPUs: 7 x 2, 8 and 2. Ours was 32. A new account can have 5, so ask AWS for more.
4. Create a budget with an email alarm under Billing, Budgets. **A budget stops nothing**, and its data is 8 to 12 hours late.
   The servers' own deadline is the only automatic stop (step 6).
5. Make a key for this project only. The scripts refuse a personal key (`~/.ssh/id_*`).

```bash
ssh-keygen -t ed25519 -C thesis -f ~/.ssh/aws_thesis -N ""   # answer n if it asks to overwrite
aws configure set region eu-north-1 --profile thesis
aws login --profile thesis                                   # opens the browser
export AWS_PROFILE=thesis                                    # in each new terminal
```

**Check:** `aws sts get-caller-identity` prints your account.

**A login lasts at most 12 hours.** You need it for steps 5, 6 and 18, and to change the deadline, but not while a plan runs. Log in
again before you delete the servers. If `env | grep AWS_ACCESS_KEY_ID` prints something, run
`unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN`: it would win over the profile.

## 5. Look at the plan of the servers, without cost

**Goal:** see what Terraform will create. **Time:** 1 minute.

```bash
cd infra/aws
terraform init
terraform validate
terraform test                                               # simulated AWS, needs no login
terraform plan -var expires_at=$(date -d '+12 hours' +%s)    # reads your account, creates nothing
cd ../..
```

**You should see** `Success! 13 passed, 0 failed.` and `Plan: 30 to add, 0 to change, 0 to destroy.` The output
`hourly_cost_estimate_usd` gives the price per hour.

**If it fails:** `unpriced instance type` means that you changed a server type. Add its price to `hourly_usd` in
[infra/aws/main.tf](../infra/aws/main.tf).

**Rehearse without AWS (optional).** Containers can act as the servers. The header of
[infra/fakecloud/compose.yml](../infra/fakecloud/compose.yml) has the commands. The scripts of steps 7 to 17 then take
`deploy/inventory.compose.env` in place of `deploy/inventory.env`. For `run_plan.sh`, write `INV=deploy/inventory.compose.env` in
front. **Never run `close_session.sh` in a rehearsal:** it deletes the real servers. Such runs are never data.

## 6. Create the servers

**Goal:** nine servers that delete themselves. **Time:** less than 1 minute. **Billing starts here: 1.654 USD per hour.**

```bash
scripts/aws/deploy.sh '+36 hours'
```

The argument is the life of the nodes, at most 72 hours. Take `'+12 hours'` for one experiment, `'+36 hours'` for the 279 runs at our
speeds, and `'+60 hours'` if you also do step 12 or 16. Leave time for your own breaks: nothing runs while you sleep between two plans.
A later deadline costs nothing if you delete the servers yourself. If you forget them, `'+36 hours'` costs about 74 USD in total and
`'+60 hours'` about 114 USD.

**What it does:** it checks that the region is empty, makes the plan, and stops if the plan is not exactly "30 to add".
Then it creates the servers. It writes their addresses to `deploy/inventory.env`, which git ignores.

**You should see** (our times of 27 December):

```text
ZERO: no instances, no volumes, no Elastic IPs, no schedules
Plan: 30 to add, 0 to change, 0 to destroy.
apply starts 04:02:34 UTC, the nodes end <date and time> UTC
apply rc 0, 04:02:56 UTC
Apply complete! Resources: 30 added, 0 changed, 0 destroyed.
```

**The deadline.** Each node reads its own deadline every 10 minutes and deletes itself after it. The load generator and the
monitoring server do this 24 hours later. AWS also deletes a server that hangs, 15 minutes after its deadline. We
tested both parts: the nodes were gone 1 to 4 and 16 minutes after the deadline.

**To get more time,** run this **before** the old deadline. The hours count **from now**, not from the old deadline, so a small number
makes the life shorter. You need a valid login. Type `yes` only if the plan says `0 to add, 18 to change, 0 to destroy`:

```bash
(cd infra/aws && AWS_PROFILE=thesis terraform apply -var expires_at=$(date -d '+48 hours' +%s))
scripts/watch_once.sh deploy/inventory.env campaign          # "nodes end in ... h" shows the new deadline
```

**If the deadline comes while a plan runs,** the nodes and their disks are gone, the plan stops with `ABORTED`, and the missing runs cannot
be made. The finished runs stay on the load generator for 24 hours: copy them at once (step 17). `verify.sh` then lists the missing runs,
and you accept them in `accepted-missing.txt`. Do not use the command above after the deadline. It would create seven new, empty nodes.

**Keep `infra/aws/terraform.tfstate`.** Only the computer that has this file can delete the servers with Terraform.

**If it fails:**
- `apply rc` is not 0, after 150 seconds without an error text: AWS has no room for the servers (`InsufficientInstanceCapacity`). Our
  first three attempts ended like this. Some servers may exist. Delete them with
  `(cd infra/aws && AWS_PROFILE=thesis terraform destroy -var expires_at=$(date -d '+2 hours' +%s))`, then check with
  `scripts/zero_aws.sh`. Try again later. Nodes 1 to 4 need four separate racks. On 26 December 2026 only `eu-north-1c`, the default, had
  four; `eu-north-1a` and `eu-north-1b` had three. To try another zone, set for example `location = "eu-north-1b"` in
  `infra/aws/terraform.tfvars` before the first apply, never while servers exist: a new zone replaces all servers.
- `not zero: nothing started`: something from before still exists, or the login has expired.
- More in [CAMPAIGN_RUNBOOK.md](CAMPAIGN_RUNBOOK.md), section 2.

## 7. Set up the servers

**Goal:** the program, the images and the monitoring on the servers. **Time:** about 8 minutes, with step 8.

```bash
scripts/aws/setup.sh
```

**What it does,** one script after the other. You can also run each one by hand with `deploy/inventory.env` as its argument:

| Order | Script | What it does |
|---|---|---|
| 1 | `scripts/install_deadman.sh` | checks on all nine servers that the deadline is active |
| 2 | `scripts/bootstrap_loadgen.sh` | copies the jar, the addresses and the key to the load generator, and sets its network options |
| 3 | `scripts/ship_images.sh` | copies `paxi:6823d0b` to the nodes and `oracles` to the load generator |
| 4 | `scripts/deploy_obs.sh` | starts Prometheus and Grafana (runs beside 2 and 3) |
| 5 | `scripts/preflight.sh` | the checks of step 8 |

**You should see:**

```text
dead-man switch rc 0: 9 servers ok
load generator rc 0: jar sha256 <hash> (both ends)
images rc 0
monitoring rc 0
preflight: 65 passed, 0 failed, 1 skipped
preflight rc 0
```

Each line starts with the time. One line `SKIP  plan dry run` is normal here, because there is no plan yet.

**What is installed where:**

| Where | What | Installed by |
|---|---|---|
| all nine | Ubuntu 24.04, Docker, Java 21 (JRE), `chrony` with the clock of Amazon, `jq`, `rsync`, `fio`, `iperf3`, `stress-ng` | first boot ([cloud-init.yaml](../infra/cloud-init.yaml)) |
| all nine | `node_exporter` 1.8.2 on port 9100, the timer of the deadline, automatic updates switched off | first boot |
| all nine | the images of etcd 3.4.30 and CometBFT 0.38.17 | first boot |
| nodes 1 to 7 | the local NVMe disk under `/var/lib/docker`, `/var/lib/containerd`, `/root` and `/var/tmp` | first boot |
| nodes 1 to 7 | the image `paxi:6823d0b` | `ship_images.sh` |
| load generator | `/root/consensus-bench.jar`, `/root/deploy/inventory.env`, the SSH key, the list of queries | `bootstrap_loadgen.sh` |
| load generator | network options: ports 10000 to 65535, `tcp_tw_reuse = 1`, `tcp_fin_timeout = 1` | `bootstrap_loadgen.sh` |
| load generator | the image `oracles` | `ship_images.sh` |
| monitoring server | Prometheus 2.53.0 (one value every 5 s) and Grafana 11.1.0, in `/root/obs` | `deploy_obs.sh` |

No consensus system runs yet. The Java program starts a new cluster for each run and removes it at the start of the next.

**If it fails:** the script stops at the first problem. The full text is in `~/.cache/cb-session/`: `deadman.log`,
`bootstrap.log`, `images.log`, `obs.log` and `preflight.log`. You can run `setup.sh` again.
`Host key verification failed`: delete `deploy/inventory.known_hosts`.

## 8. Check the servers before a run

**Goal:** no plan starts on a bad server. **Time:** 1 to 2 minutes.

```bash
scripts/preflight.sh deploy/inventory.env campaign/campaign-2026-12/campaign.tsv
scripts/disk_guard.sh deploy/inventory.env
```

**What it does:** it checks the tools, the clock, the images, the disk and the monitoring of each server. With a plan, it
also makes a dry run of the plan on the load generator. `disk_guard.sh` wants 20 GiB free on each server.

**You should see:**

```text
PASS  node1: chrony in sync with the Amazon time source
PASS  node1: images etcd, cometbft (by digest), paxi:6823d0b
PASS  node1: docker, containerd, /root and /var/tmp on the local NVMe disk
preflight: 66 passed, 0 failed, 0 skipped
disk_guard: PASS (floor 20 GiB)
```

Without a plan it says 65 passed and 1 skipped. `scripts/aws/run_plan.sh` (step 10) makes both checks again by itself.

**If it fails:** read the line that starts with `FAIL`. It names the server and what is missing.

## 9. Open Grafana

**Goal:** see the servers while they work. **Machine:** the monitoring server, seen from your computer.

Run this in its own terminal and leave it open:

```bash
( . scripts/inv.sh deploy/inventory.env; ssh "${SSH_OPTS[@]}" -N -L 3000:localhost:3000 "root@$PUBLIC_OBS" )
```

Open `http://localhost:3000`. The user is `admin`, the password `thesis-obs`. From outside, the servers accept only SSH and ping.

| Dashboard (folder "consensus-bench") | Use it for | Healthy |
|---|---|---|
| Campaign overview: health and faults | every run | all nodes up; CPU of the load generator below 70 %; CPU steal below 1 % |
| etcd (Raft): protocol metrics | etcd | each member has a leader (value 1). "Leader changes seen" rises once more after a kill. "WAL fsync p99" near 1 ms |
| CometBFT: protocol metrics | CometBFT | the height always rises. "Block interval" about 1.3 s, and about 3 s after one validator is killed |
| Paxi (Paxos and EPaxos): node metrics | Paxos, EPaxos | Paxos: node 1 is the busiest. EPaxos: nodes 1 to 3 all work. Paxi has no metrics of its own |
| Node overview: CPU, memory and network | one server in detail | memory does not reach 100 % |

The Kafka dashboard stays empty, because the campaign does not measure Kafka. Between two runs the panels of a
system are empty too. **Grafana explains a run. It never decides whether the run counts.**

**If it fails:** if port 3000 is in use, write `-L 3300:localhost:3000` and open `http://localhost:3300`. How to
read a graph: [MONITORING_GUIDE.md](MONITORING_GUIDE.md).

## 10. Run the canary: 7 short runs

**Goal:** prove that each system works on your servers, also after a kill. **Time:** 38 minutes for us.
The runs are never data.

```bash
python3 scripts/gen_plan.py --matrix campaign/canary.yaml --rates campaign/canary-rates.json \
    --seed 1 --out canary.tsv --inventory deploy/inventory.env          # 7 runs in 1 blocks
scripts/aws/run_plan.sh canary.tsv canary
REMOTE_RESULTS=canary scripts/campaign_watchdog.sh deploy/inventory.env  # in its own terminal; stop it with Ctrl-C
```

**What it does:** `run_plan.sh <plan> <name> [rates.json]` repeats the checks of step 8. Then it starts the plan **on the
load generator** and returns. The plan goes on when you close your computer. Its log is `/root/<name>.log` and its results are in `/root/<name>/`.

**You should see:**

```text
preflight: 66 passed, 0 failed, 0 skipped
disk_guard: PASS (floor 20 GiB)
preflight rc 0, disk rc 0
```

and in the log, for each run, `VALID (10 pass, 0 fail, 0 skip)`, or 12 passes after a kill.

**Check,** when the log says `plan done`:

```bash
REMOTE_RESULTS=canary scripts/collect.sh deploy/inventory.env ~/thesis-archives/canary
scripts/verify.sh ~/thesis-archives/canary/<UTC>                        # SAFE TO DESTROY
python3 scripts/step_test.py readout ~/thesis-archives/canary/<UTC>/results
```

`<UTC>` is the folder that `collect.sh` has just made. Its last lines print the full path. `readout` must say `kept` for all 7 runs.

**This looks wrong and is right:**
- After the Paxos leader kill, nothing commits. Paxi does not notice a dead leader.
- That run took almost 14 minutes. The two servers that are left write one error line without end, so the copy of their logs is slow.
- `9 of 27 queries returned no samples`: the metrics of the other systems do not exist in this run.

## 11. Compare with the systems' own tools

**Goal:** know what our program adds to a latency. **Time:** 10 to 11 minutes for both systems at one rate.

```bash
scripts/g3.sh deploy/inventory.env ~/thesis-archives/g3                          # 225 writes/s
SYSTEMS=etcd  scripts/g3.sh deploy/inventory.env ~/thesis-archives/g3 21316 60 120 2103
SYSTEMS=paxos scripts/g3.sh deploy/inventory.env ~/thesis-archives/g3 6821 60 120 865
```

The numbers are writes per second, warm-up seconds, measured seconds, and the most open writes. The script runs our program and then
etcd's `benchmark` or Paxi's client, at the same rate, each on a fresh cluster.

**You should see** one line per value. Our medians, on the final load generator:

| System | Writes/s | Our program | Own tool | Ratio |
|---|---|---|---|---|
| etcd | 21,316 | 2.121 ms | 2.041 ms | 1.039 |
| Paxos | 6,821 | 0.620 ms | 0.447 ms | 1.386 |

**If it fails:** exit code 1 means that a ratio is outside 15 %. This happened to us on the final load generator: at 225 writes/s for both systems, and at
every rate for Paxos. We changed nothing and we report it ([PILOT_CHANGES.md](PILOT_CHANGES.md), C4). Exit code 3 means that a run failed.
Do not give this folder to `verify.sh` or `analyse.py`.

## 12. Find the highest rates of your servers

**Goal:** `rates.json`, the highest rate (r_max) of each system and size. **Time:** about 6.7 hours for us.
**Skip this step** if you use our server types and want the same 279 runs. Then `campaign/pilot-2026-12/rates-e1.json` is your file.

A ladder raises the rate by 25 % per step and stops after two failed steps in a row. We use the plan that gave our numbers,
because the default ladder of etcd ends at 18,190 writes/s, below its highest rate here:

```bash
scripts/aws/run_plan.sh campaign/pilot-2026-12/step-plan-r2.tsv ladders      # etcd 3, 5, 7; Paxos; EPaxos: 5 h 19 min
```

When its log says `plan done`:

```bash
python3 scripts/step_test.py plan --only tendermint:4 --only tendermint:7 \
    --out cometbft-ladders.tsv --inventory deploy/inventory.env              # 28 runs in 2 ladders
scripts/aws/run_plan.sh cometbft-ladders.tsv ladders-cometbft                # about 1 h 25 min
```

Then copy both and compute the file:

```bash
REMOTE_RESULTS=ladders          scripts/collect.sh deploy/inventory.env ~/thesis-archives/ladders
REMOTE_RESULTS=ladders-cometbft scripts/collect.sh deploy/inventory.env ~/thesis-archives/ladders-cometbft
python3 scripts/step_test.py rates ~/thesis-archives/ladders/<UTC>/results \
    ~/thesis-archives/ladders-cometbft/<UTC>/results --out rates.json
```

**You should see** one line per step with `qualifies` or the reason why not, and at the end `7 system/size pairs -> rates.json`.
Our result, in writes per second:

| etcd, 3, 5 and 7 nodes | Paxos, 3 | EPaxos, 3 | CometBFT, 4 | CometBFT, 7 |
|---|---|---|---|---|
| 28,422 | 9,095 | 7,276 | 745 | 931 |

**Check that you measured the system and not the load generator:**

```bash
( . scripts/inv.sh deploy/inventory.env; on "$PUBLIC_LOADGEN" "python3 - /root/ladders" < scripts/aws/accept.py )
```

It judges each run by the CPU of the load generator: below 70 %, no core above 90 %, and no climb. Also, 99 % of the
sends must leave less than 1 ms late. Read only the lines up to your highest rate. The one or two steps above it can say `FAIL`: there the
system stops first, and then the load generator fills up.

**If it fails:**
- `rates` refuses because a ladder never failed: it prints the command for the next steps. Run them under a new name and give `rates` all folders.
- You repeat a whole ladder: do **not** give `rates` the old folder of that system. A step that failed once counts as failed.
- `alarm NOSPACE` in the log of etcd: its storage limit of 8 GiB is full, after about 6.2 million writes. For a run of 180 s this
  sets the highest rate of etcd. It is not its speed limit.
- The load generator reaches 100 % CPU or runs out of memory: it is too small. We had this with `m8id.large` and changed to `m8id.2xlarge`.
- `Cannot assign requested address`: the load generator has no local port left. Check its network options (step 7).
- Paxos fails at 11,369 writes/s: its debug log uses the full write speed of the disk (about 113 MB/s). See step 16.

## 13. Make the plan of the campaign

**Goal:** the list of 279 runs, shuffled in 8 blocks. **Time:** 1 second.

```bash
python3 scripts/gen_plan.py --matrix campaign/matrix.yaml --rates campaign/pilot-2026-12/rates-e1.json \
    --seed 20261228 --out campaign.tsv --inventory deploy/inventory.env
cmp campaign.tsv campaign/campaign-2026-12/campaign.tsv && echo "the same plan as ours"
```

**You should see** `279 runs in 8 blocks`. With our rates and our seed the file is identical to ours, byte for byte. With your own
rates, give `--rates rates.json`, choose your own seed, and skip `cmp`.

**The five experiments:** E1 normal load, E2 etcd without the wait for the disk and with writes to the leader, E3 larger clusters, E4
writes to one shared key, E5 a killed node. A block is one eighth of the plan. More in the [README](../README.md).

**Before you use your own rates,** look at the kill of the Paxos leader. It runs at 12.5 % of r_max, because at 25 and 50 % of our r_max
node 2 ran out of memory and the run did not count.

## 14. Run the campaign

**Goal:** 279 measured runs. **Time:** 18 h 24 min for us. **Machine:** started from your computer, runs on the load generator.

```bash
scripts/aws/run_plan.sh campaign.tsv campaign campaign/pilot-2026-12/rates-e1.json
```

The third argument is the rates file that made the plan. The program puts it beside the results, and step 17 checks it.

**What happens in one run:** the program removes the old cluster, starts a new one over SSH, and waits until it commits. It sends writes of
1 KiB at a fixed rate for 180 s, and the first 60 s do not count. In E5 the run lasts 240 s, and `docker kill` stops one node at
second 120. Then the program copies logs, events and metrics, and judges the run. With the start and the copy, a run takes about
3.5 minutes, a kill 4.5 minutes, and a kill of the Paxos leader 11.5 minutes.

**If it fails:**
- `nothing started`: a check failed, or another plan is still running. The lines above say which.
- The program on the load generator died: run the same command again. It continues where it stopped and does not repeat a complete run.
  It died once in our pilot, because the first load generator had too little memory.
- The log says `ABORTED`: 3 attempts in a row failed, or more than 25 % did. Look at the servers first. Then run the same command.
- A run that does not complete is repeated once, at the end of its block. After two attempts it stays failed. Do not repeat it under a new name.

## 15. Watch the campaign

**Goal:** learn early that something is wrong. Run this in its own terminal, for as long as the plan runs:

```bash
REMOTE_RESULTS=campaign scripts/campaign_watchdog.sh deploy/inventory.env
```

It looks every 5 minutes. It raises an alarm when the load generator does not answer or the plan stops. It also reports a disk that is nearly
full and a run that does not count. For one look, or for the last lines of the log:

```bash
scripts/watch_once.sh deploy/inventory.env campaign
( . scripts/inv.sh deploy/inventory.env; on "$PUBLIC_LOADGEN" "tail -n 5 /root/campaign.log" )
```

**You should see:**

```text
[14:04:31Z] ok etcd n=3 1/56 cells, 0 failed, heartbeat 140s old
STATUS 28 Dec 05:19 UTC: plan 279 = 273 complete + 6 failed + 0 skipped by design + 0 left; 279 judged, 8 not valid; 8 retried; plan done; ...
```

**Alarms, and what they mean.** We had all of them except the first:

| Alarm | Cause | What to do |
|---|---|---|
| `deadline: the nodes end in ... h, the runs left need about ... h` | the servers will be deleted before the plan ends | **act now:** log in and set a later deadline (step 6) |
| `failed-epaxos-...-r100-...: no attempt left` | EPaxos at 7,276 writes/s stops for good. In 13 of our 15 attempts | nothing, the plan goes on |
| `UNREACHABLE` or `DISK CHECK FAILED` for node 2 | after a kill of the Paxos leader the memory of node 2 fills up. It came back after 4 and after 7 minutes | nothing. The run stays valid |
| `LOADGEN UNREACHABLE` for some minutes | the connection. The plan does not need your computer | wait for `recovered` |
| container logs lost | the log of a Paxi server after a kill is over 1 GB, and the copy has a limit of 5 minutes | nothing. **Do not log in to save it** |
| `HEARTBEAT STALE` after the last run | the plan has ended | go to step 17 |

**Two mistakes that we made:**
- We logged in to a node to save a log. The EPaxos run of that moment stopped and had to be repeated.
- We set `COLLECT_DEST`, so the watchdog copied the results after each block, while the next run was measured. Seven runs overlapped a copy, and
  one of them was slow. Copy once, after the last run. The price: until then the only copy is on the load generator.

## 16. Tests after the campaign (optional)

**Goal:** the two questions that the campaign left open. **Time:** about 5.5 hours for the two tests below. Copy the campaign first (step 17).

**What does our program add at the rates of the campaign?** Run `scripts/g3.sh` as in step 11, with these rates:
etcd at 7105, 21316 and 28422 with 2103 open writes, and Paxos at 2274, 6821 and 9095 with 865.

**What do Paxos and EPaxos do without the debug log of Paxi?** Paxi writes a debug log of every message by default, also in our
campaign. This gives nodes 1 to 3 the same program with a quieter log, under the same image name:

```bash
( . scripts/inv.sh deploy/inventory.env
  for ip in "$PUBLIC_NODE1" "$PUBLIC_NODE2" "$PUBLIC_NODE3"; do
    on "$ip" 'set -e
      docker tag paxi:6823d0b paxi:campaign
      c=$(docker create paxi:campaign)
      docker commit --change "ENTRYPOINT [\"/usr/local/bin/paxi-server\",\"-log_level\",\"info\"]" $c paxi:loginfo
      docker rm $c
      docker tag paxi:loginfo paxi:6823d0b'
  done )
awk -F'\t' 'NR==1 || $5=="E4"' campaign.tsv > e4-nolog.tsv                    # the 80 runs of E4, unchanged
scripts/aws/run_plan.sh e4-nolog.tsv e4-nolog campaign/pilot-2026-12/rates-e1.json
```

When the log says `plan done`, **copy these runs too. Step 18 deletes them:**

```bash
REMOTE_RESULTS=e4-nolog scripts/collect.sh deploy/inventory.env ~/thesis-archives/e4-nolog
scripts/verify.sh ~/thesis-archives/e4-nolog/<UTC>
```

To go back, run `docker tag paxi:campaign paxi:6823d0b` on the same nodes. **The result files do not show this change**, so write it
down and never mix these runs with the campaign.

**You should see** at 5,457 writes/s without conflicts: a 99th percentile of 1.74 ms for EPaxos, against 499 ms with the log.

## 17. Copy and check the data

**Goal:** a complete copy on your computer before you delete anything. **Time:** about 2 minutes. Our campaign has 620 MB.

```bash
REMOTE_RESULTS=campaign scripts/collect.sh deploy/inventory.env ~/thesis-archives/campaign
scripts/verify.sh ~/thesis-archives/campaign/<UTC>
```

**What it does:** the load generator computes a checksum for each file. The script copies the results, the failed attempts, the database of Prometheus and
the versions of all parts into one dated folder, and checks each file again on your computer.

**You should see:**

```text
11431 files check, 279 manifests on both ends
plan rows 279: 279 with all files, 0 skipped by design (skipped.tsv), 0 accepted as missing
SAFE TO DESTROY
```

**What one run has** (`results/etcd/leader_kill/size3/etcd-n3-lk-r50-b1-1/`):

| File | What it holds |
|---|---|
| `manifest.json` | what ran, when, and `failover_ms`, the time from the kill to the next commit |
| `validity.json` | each check with `PASS`, `FAIL`, `SKIP` (no data) or `NA` (does not apply) |
| `latency.hlog`, `latency.csv` | the latency of all writes, from the planned send time |
| `throughput.csv`, `outcomes.csv` | committed, rejected and unknown writes per second |
| `metrics/` | CPU, disk, network and protocol values from Prometheus |
| `logs/`, `events/` | the log of each container, and the events of Docker with the kill |

**Pictures of Grafana for each run** (optional, needs Docker and `google-chrome`):
`scripts/evidence.py ~/thesis-archives/campaign/<UTC> ~/thesis-archives/evidence`.
To look at the dashboards yourself after the servers are gone: [observability/README.md](../observability/README.md), step 3.

**If it fails:** `NOT SAFE` names the runs with a missing file. If you know the reason, add the line `<run_id> <reason>` to
`accepted-missing.txt` in the archive, and check again. Until then, do not delete the servers.

## 18. Delete the servers and prove it

**Goal:** the bill stops. **Time:** 41 seconds for us. **This deletes all data on the servers.**

```bash
aws login --profile thesis                                   # the old login has expired
export AWS_PROFILE=thesis
scripts/aws/close_session.sh ~/thesis-archives/campaign/<UTC>
```

**The script checks only the archives that you name. It does not know about results that you never copied, and it deletes them.** So before
you run it, list the result folders on the load generator and compare them with your archives:

```bash
( . scripts/inv.sh deploy/inventory.env; on "$PUBLIC_LOADGEN" "ls -d /root/*/" )
```

Then name every archive, one after the other. The script refuses when a run is still going, or when an archive is not safe. The folders
`g3-*` are already on your computer, and `verify.sh` cannot check them.

**You should see:**

```text
safe: <archive>
destroy rc 0, 06:54:09 UTC: Destroy complete! Resources: 30 destroyed.
ZERO: no instances, no volumes, no Elastic IPs, no schedules
```

**Check again** some minutes later with `scripts/zero_aws.sh`, and look at the bill in the next days. The script looks only at `eu-north-1`.

**If it fails:**
- `no login`: log in again. If you cannot, the deadline of step 6 deletes the nodes, and the other two servers 24 hours later.
- `NOT SAFE`: go back to step 17. Nothing was deleted.
- `a run is still going, or the load generator does not answer: nothing deleted`: look with `scripts/watch_once.sh`. If the load generator is
  gone or does not come back, and your copies are safe, use the command below.
- `destroy rc` is not 0, or `NOT ZERO`: `close_session.sh` can refuse now, because it needs the load generator. Delete the rest with Terraform:

  ```bash
  (cd infra/aws && AWS_PROFILE=thesis terraform destroy -var expires_at=$(date -d '+2 hours' +%s))
  AWS_PROFILE=thesis scripts/zero_aws.sh
  ```

- You lost `terraform.tfstate`: delete the servers in the AWS console, then run `scripts/zero_aws.sh`.

## 19. From the data to the values and plots

**Goal:** the tables, the plots and the values of the thesis. **Machine:** your computer, no servers. **Time:** about 1 minute.

**With your own data:**

```bash
python3 analysis/analyse.py ~/thesis-archives/campaign/<UTC>/results --out analysis-out
```

**You should see** `analysed 271 runs into 24 cells (8 excluded ...)`. These are our numbers.

| Output | What it holds |
|---|---|
| `runs.csv`, `excluded.csv` | each valid run, and each run that does not count, with its reason |
| `cells.csv` | median and 95 % interval of each group (E1 to E5) |
| `comparisons.csv` | each comparison of two groups |
| `capacity.csv`, `capacity_pairs.csv` | the highest rates |
| `failover_ecdf.csv` | the time of each trial with a kill (E5) |
| `figures/` | plots as PDF |

With `--write-meas thesis/data/measurements.tex` it also writes the values that the thesis prints. This changes a file in git, so use a branch.

**With our raw data,** one command rebuilds every value and plot of Chapter 6: `scripts/rebuild_results.sh <archives>`. We ran it on 28 December
2026 in a fresh clone. It took 77 seconds, and no file of the thesis changed. The data is not in the repository, and the script names the
folder of our campaign, so it does not work with other data. The method is in [DATA_ANALYSIS_METHODOLOGY.md](DATA_ANALYSIS_METHODOLOGY.md).

**To check an archive again** with separate code: `scripts/audit/check_archive.sh <archive> <archive>/results/plan.tsv` ([what it checks](../scripts/audit/README.md)).

## Only one experiment

You do not need the whole campaign. This example kills the etcd leader four times. It takes 18 minutes of runs, and about 40 minutes with the
set-up and the copy. Do steps 1 to 9 first, with `scripts/aws/deploy.sh '+12 hours'`.

**1. Take the rows from our plan.** Column 3 is the block, 5 the experiment, 6 the system:

```bash
awk -F'\t' 'NR==1 || ($5=="E5" && $6=="etcd" && $3==1)' campaign/campaign-2026-12/campaign.tsv > etcd-kill.tsv
```

| Experiment | Condition for `awk` | Runs | Time, about |
|---|---|---|---|
| etcd leader kill, one block | `$5=="E5" && $6=="etcd" && $3==1` | 4 | 18 min |
| etcd leader kill, all | `$5=="E5" && $6=="etcd"` | 30 | 2 h 15 min |
| CometBFT validator kill, all | `$5=="E5" && $6=="tendermint"` | 30 | 2 h 20 min |
| etcd without disk wait, and with writes to the leader | `$5=="E2"` | 16 | 1 h |
| Paxos against EPaxos, with and without conflicts | `$5=="E4"` | 80 | 4 h 45 min |

`tendermint` is CometBFT. For a question of your own, write a small matrix in place of the rows. Step 13 turns it into a plan:

```yaml
blocks: 1
cells:
  - {exp: E5, system: etcd, size: 3, scenario: leader_kill, rate_pct: 50, reps: 4}
```

**2. Run, watch, copy, check:**

```bash
scripts/aws/run_plan.sh etcd-kill.tsv etcd-kill campaign/pilot-2026-12/rates-e1.json
scripts/watch_once.sh deploy/inventory.env etcd-kill                          # until it says "plan done"
REMOTE_RESULTS=etcd-kill scripts/collect.sh deploy/inventory.env ~/thesis-archives/etcd-kill
scripts/verify.sh ~/thesis-archives/etcd-kill/<UTC>
```

**3. Read the result:**

```bash
python3 analysis/analyse.py ~/thesis-archives/etcd-kill/<UTC>/results --out etcd-kill-out
find ~/thesis-archives/etcd-kill/<UTC>/results -name manifest.json -exec jq -r '[.run_id, .failover_ms] | @tsv' {} +
```

In our campaign these four runs gave 945, 1186, 1287 and 1320 ms. The analysis warns `under the minimum of 20`: four trials are enough to see
the effect, and not enough for a claim.

**4. Delete the servers:** `scripts/aws/close_session.sh ~/thesis-archives/etcd-kill/<UTC>`.

**One single run, without a plan.** It runs on the load generator, and the connection must stay open:

```bash
( . scripts/inv.sh deploy/inventory.env; on "$PUBLIC_LOADGEN" "cd /root && java -jar consensus-bench.jar remote-run \
    --system etcd --scenario leader_kill --size 3 --rate 14211 --window 85266 \
    --warmup 60 --duration 240 --out single --run r001" )
```

The kill comes 60 s after the warm-up. The result is in `/root/single` on the load generator. Copy it before you delete the servers:
`REMOTE_RESULTS=single scripts/collect.sh deploy/inventory.env ~/thesis-archives/single`. `verify.sh` says `NOT SAFE` for it and the
analysis leaves it out, because no plan lists it. So read `manifest.json` yourself, and do not give this folder to `close_session.sh`.

**Fewer servers.** Three nodes are enough for etcd, Paxos and EPaxos: 5 servers for 1.061 USD per hour. CometBFT needs four: 6
servers for 1.209 USD. `deploy.sh` accepts only the full set, so use Terraform by hand. First run `scripts/zero_aws.sh`: it must say `ZERO`. Then:
`(cd infra/aws && AWS_PROFILE=thesis terraform apply -var consensus_node_count=3 -var expires_at=$(date -d '+12 hours' +%s))`. Give
`consensus_node_count` again each time you change the deadline; the plan then says `10 to change` (12 with four nodes). We checked the plan
(22 parts for three nodes), but we never ran such a cluster on AWS.

## What to expect

**Our numbers** are in the [report](../campaign/campaign-2026-12/REPORT.md). Compare the order and the size of an effect, not the last digit.
This is what we know about the spread:

| What | Our runs | Why it can differ for you |
|---|---|---|
| Median at 75 % load | Paxos 0.535 ms, EPaxos 0.713 ms, etcd 2.06 ms, CometBFT 1,130 ms | other servers, disks or network |
| etcd at 28,422 writes/s, 3 nodes | 5 runs at 4.9 to 5.6 ms, 3 runs at 3.1 to 3.2 ms | the level changes with the node that leads. The cause is not known |
| etcd at 28,422 writes/s, 7 nodes | 3.4 to 3.7 ms, and twice 5.2 and 6.4 ms | the same. One of the two runs overlapped a copy |
| etcd, time after a kill | 0.93 to 9.48 s, median 1.32 s | 21 of 30 trials had no refused vote and stayed below 1.8 s |
| CometBFT, time after a kill | median 0.484 s, then a pause of about 6 s every 11 s | depends on the moment of the kill in a block |
| Paxos after a kill | never commits again (3 of 3) | a property of Paxi |
| EPaxos at 7,276 writes/s | held in 2 of 15 attempts | this rate is at its edge |
| EPaxos, 99th percentile at 5,457 writes/s, no conflicts | 35 to 877 ms per run in blocks 1 to 6 | pauses of the program, which come with its debug log |
| Our program against the systems' own tools | etcd +2 to +14 %, Paxos +0.11 to +0.27 ms | small differences between two systems are not safe |
| Valid runs | 271 of 279 | 6 failed runs are EPaxos at its edge. 2 are etcd runs whose limit of open writes was full |

**With other server types** the highest rates change, so do step 12 first. In our set-up the storage limit of etcd and the disk of the Paxos
leader decided the highest rate, and not the protocol. We measured on one type of node only.

**In another month** AWS can give you other hardware behind the same name. `provenance/node_facts.tsv` in the archive shows the hardware of your nodes.
The image of Ubuntu is fixed. If AWS no longer has it, set `ami_id` in `infra/aws/terraform.tfvars` to a newer Ubuntu 24.04 image.

## What this repository cannot give you

| Missing | What you can do |
|---|---|
| Our raw data (9.2 GB with the pilot) | read the values in the [report](../campaign/campaign-2026-12/REPORT.md) and in `thesis/data/measurements.tex`, or run the campaign |
| The images `paxi:6823d0b`, `oracles`, `hotstuff:dc01ac8` | build them (step 2). The base images can change with time, so the ID differs |
| An AWS account, a key and a login | yours (step 4) |
| `deploy/inventory.env`, `infra/aws/terraform.tfstate` | step 6 writes them. They hold addresses and account data, so never commit them |

**Not tested by another person.** The author ran all this, with one computer and one AWS account. On 28 December 2026 we checked these parts again in a
fresh clone: the plans, the offline tests, the simulated Terraform, one local run, and the way from the archive to Chapter 6. We did
not create servers again.

## Where to read more

- [CAMPAIGN_RUNBOOK.md](CAMPAIGN_RUNBOOK.md): each cloud step in depth.
- [PILOT_CHANGES.md](PILOT_CHANGES.md): what failed in the pilot, the cause, and what we changed.
- [DIARY.md](../campaign/campaign-2026-12/DIARY.md): every event of the campaign, with times.
- [scripts/README.md](../scripts/README.md): what each script does.
