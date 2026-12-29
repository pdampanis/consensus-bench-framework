# consensus-bench-framework

**To repeat the deployment and the runs, follow [docs/REPLICATE.md](docs/REPLICATE.md)**: every step from `git clone`
to the results, on your own computer or on AWS.

Databases and blockchains keep the same data on several machines, and a consensus algorithm makes
the machines agree. **How do real consensus systems behave under load, and what happens when their
leader dies?**

This Java 21 framework measures it on real servers. It starts a cluster, sends writes at a fixed
rate, kills a node in the failure tests, and records what a client sees. One load generator
drives four systems in the same way: **etcd** (Raft), **Paxos**, **EPaxos** and **CometBFT**
(Byzantine). It is the measuring part of a master's thesis.

What keeps the numbers honest:
- **A stall cannot hide.** Latency counts from the time a write was planned, not from the time it was sent.
- **A write counts only when the system has committed it.**
- **Automatic checks judge every run.** A run that fails one is left out, and the reason is listed.
- **The [predictions](docs/PREDICTIONS_SHORT.md) were frozen before the pilot**, each with the result that would refute it ([frozen file](docs/PREDICTIONS.md)).

<img src="docs/assets/experiment.svg" width="800" alt="Animation of one experiment. The load machine sends a write to the leader of three etcd nodes. The leader copies it to the other two. When two of three nodes have it on disk, it is committed. Then the leader is killed, no write commits during the election, and writes commit again with the new leader.">

The client uses the three nodes in turn. A write that reaches a follower goes on to the leader.

## What we found

On 27 December 2026, 279 runs measured the four systems on AWS, and 271 of them are valid.

| System (nodes) | Highest rate held, writes/s ¹ | Median latency ² | 99th percentile ² | After one node was killed |
|---|---|---|---|---|
| etcd (3) | 28,422 | 2.06 ms | 28.9 ms | commits again after 1.32 s (median of 30 trials, longest 9.48 s) |
| Paxos in Paxi (3) | at least 9,095 | 0.535 ms | 8.96 ms | never commits again (3 trials) |
| EPaxos in Paxi (3) | 7,276 ³ | 0.713 ms | 618 ms | not tested, it has no leader |
| CometBFT (4) | 745 | 1,130 ms | 1,720 ms | keeps going, but pauses for about 6 s every 11 s (30 trials) |

¹ Found in the pilot. For etcd and Paxos it is a limit of this set-up: etcd filled its storage limit of 8 GiB, and Paxi's
debug log used the full write speed of the disk. Without that log, Paxos held at least 27,756 writes/s, with one run per step.<br>
² At 75 % of the highest rate of that system, so the loads differ.<br>
³ Only 2 of 15 attempts of the campaign held this rate.

- **Default settings weigh a lot.** The wait for the disk makes about 79 % of the gap between the medians of etcd and Paxos,
  each at 75 % of its own highest rate. In a repeat after the campaign without Paxi's debug log, the 99th percentile of EPaxos
  fell from 499 to 1.74 ms at 5,457 writes/s. At 9,095 writes/s it was high again (818 ms, one run).
- **At the same rate, 5,457 writes/s, EPaxos was slower than Paxos**, also without a shared hot key.
- **The order in normal operation did not predict what a failure does.**
- **The predictions:** of 12 parts, 8 are supported and 2 refuted. 1 shows no clear difference, and 1 cannot be tested.

<img src="docs/assets/results/e1-latency.svg" width="760" alt="Two plots of the latency of every valid run at 25, 75 and 100 percent load, on a logarithmic axis. Paxos and EPaxos have medians between 0.5 and 1 ms, etcd between 1 and 6 ms, CometBFT near 1000 ms. The 99th percentile of EPaxos rises from under 2 ms to over 2000 ms.">

**Do not read this as a ranking of protocols.** etcd and CometBFT write to disk before they reply. Paxi is a research program
that keeps its data in memory. All runs used one datacenter, 3 to 7 nodes and writes of 1 KiB, without reads.

**[The campaign report](campaign/campaign-2026-12/REPORT.md)** has each test with its commands, dashboards, result and meaning.

## The machines

<img src="docs/assets/topology.svg" width="800" alt="One load machine (m8id.2xlarge), one monitoring server (t3.medium) and seven nodes (m8id.large) in one private network. etcd, Paxos and EPaxos use nodes 1 to 3, CometBFT nodes 1 to 4, the scaling tests 5 or 7 nodes.">

Terraform creates the servers, and they delete themselves after a deadline. CometBFT has a fourth
node because it must also survive a node that lies. It needs more than two thirds of the votes.

<details>
<summary><b>How each system commits a write, and what a failure does</b> (animated)</summary>
<br>
<img src="docs/assets/systems.svg" width="800" alt="Four animations. etcd: one leader, commits when 2 of 3 nodes have the write on disk, elects a new leader after a kill. Paxos in Paxi: one leader, in memory, elects no other leader after a kill, so writes stop. EPaxos: no leader, one round trip, or two when writes touch the same key. CometBFT: blocks that need 3 of 4 votes in two rounds, continues with one node killed.">

- Paxos and EPaxos run in [Paxi](https://github.com/ailidani/paxi), a research program. It does not
  notice that a leader died. This is a property of Paxi, not of the Paxos algorithm.
- By design, CometBFT waits for a timeout each time it is the dead node's turn to propose a block.
- More detail: [docs/MEASUREMENT_DIAGRAMS.md](docs/MEASUREMENT_DIAGRAMS.md).
</details>

## The tests

| | Question | What changes | Systems | Runs |
|---|---|---|---|---|
| E1 | How fast is normal operation? | load: 25, 75, 100 % of r_max | all four | 96 |
| E2 | What do disk and routing cost? | no disk wait; direct to leader | etcd | 16 |
| E3 | What does a larger cluster cost? | 5 nodes (etcd), 7 nodes (both) | etcd, CometBFT | 24 |
| E4 | What do writes to one key cost? | 0 or 50 % of writes to one key | Paxos, EPaxos | 80 |
| E5 | How long do writes stop? | leader or validator killed | etcd, CometBFT, Paxos | 63 |

Each test, step by step, as an animated picture: [E1](docs/assets/experiments/e1-load.svg), [E2](docs/assets/experiments/e2-disk-routing.svg), [E3](docs/assets/experiments/e3-cluster-size.svg), [E4](docs/assets/experiments/e4-one-key.svg), E5 with [etcd](docs/assets/experiments/e5-etcd.svg), [CometBFT](docs/assets/experiments/e5-cometbft.svg) and [Paxos](docs/assets/experiments/e5-paxos.svg).

The runs are shuffled across the systems, so a slow hour in the cloud does not hit one system only.
The exact list, in its order: [campaign.tsv](campaign/campaign-2026-12/campaign.tsv), made from [matrix.yaml](campaign/matrix.yaml).

## The numbers that matter

- **Committed writes per second:** what the system confirmed, not what the client sent.
- **Latency p50, p99, p99.9:** 50, 99 and 99.9 % of the writes are faster, from the planned send time.
- **Time without commits:** how long no write commits after the kill.
- **r_max:** the highest rate that a system holds. Loads are set as a share of it, for a fair comparison.
- **Valid or not:** for example, 99 % of the planned writes commit on time (in E5: until the kill),
  the load machine stays under 70 % CPU, and every clock is less than 5 ms off.

<details>
<summary><b>Why the planned send time?</b> (picture)</summary>
<br>
<img src="docs/assets/latency.svg" width="800" alt="The system stops for 600 ms. With a fixed plan of one write every 100 ms, six late writes are recorded. A client that waits for each answer records one, because the other five were never sent.">

The common mistake is called coordinated omission. All checks and statistics:
[docs/DATA_ANALYSIS_METHODOLOGY.md](docs/DATA_ANALYSIS_METHODOLOGY.md).
</details>

## Reproduce it

There are three ways. The [full guide](docs/REPLICATE.md) has every step with its machine, its command, what you should see, and
what to do when it fails. It also shows how to run [only one experiment](docs/REPLICATE.md#only-one-experiment), for about 1 USD.

### On your computer, without a cloud (a few minutes)

You need Linux, Docker, Java 21 and Maven 3.9.

```bash
git clone https://github.com/pdampanis/consensus-bench-framework && cd consensus-bench-framework
docker build -t paxi:6823d0b infra/paxi              # only for Paxos and EPaxos
(cd harness && mvn -DskipTests package)              # builds the program
java -jar harness/target/consensus-bench-0.1.0-SNAPSHOT.jar local-run --size 3
```

`local-run` starts three real etcd nodes in Docker, sends 200 writes per second for 10 seconds, prints the latency and
removes the nodes. You see `errors=0` and `teardown complete`. The other systems start through their tests:

```bash
cd harness
mvn -Dtest=PaxiDriverTest test                       # Paxos, 3 nodes
mvn -Dtest=PaxiConflictSweepTest test                # EPaxos, 3 nodes
mvn -Dtest='CometBft*Test' test                      # CometBFT, 1, 4 and 7 nodes
```

The full suite (`mvn clean verify`) has 551 tests and takes about 7 minutes. It needs one more image: [step 2](docs/REPLICATE.md#2-build-the-images).
Laptop numbers only show that the program works. They are never thesis data.

**See Grafana:** `docker compose -f observability/local-demo/docker-compose.yml up -d`, then `http://localhost:3000` (user `admin`, password
`demo-only`). The dashboards are those of the campaign, but they show your own computer. The monitoring data of the campaign is not in
this repository. Stop it with the same command and `down`.

### The full campaign on AWS (about 20 hours, about 33 USD)

**This costs money from step 3 to step 9:** 1.654 USD per hour for nine servers, without VAT, at the prices of 24 December 2026. The seven
nodes delete themselves after the deadline, and the other two servers 24 hours later. Delete them yourself in step 9. You type every command on your own computer. The runs go on when you close it.

| | Command | Time | You should see |
|---|---|---|---|
| 1 | install the [tools](docs/REPLICATE.md#1-install-the-tools), build the [images](docs/REPLICATE.md#2-build-the-images) and the [jar](docs/REPLICATE.md#3-test-and-build-the-program) | 7 min for the tests | `Tests run: 551, Failures: 0` |
| 2 | `aws login --profile thesis` and `export AWS_PROFILE=thesis`, after the [account, the key](docs/REPLICATE.md#4-prepare-the-aws-account-the-key-and-the-login) and the [free check](docs/REPLICATE.md#5-look-at-the-plan-of-the-servers-without-cost) | minutes; days for a higher limit | `Plan: 30 to add` |
| 3 | [`scripts/aws/deploy.sh '+36 hours'`](docs/REPLICATE.md#6-create-the-servers) | 1 min | `30 added` |
| 4 | [`scripts/aws/setup.sh`](docs/REPLICATE.md#7-set-up-the-servers) | 8 min | `preflight: 65 passed, 0 failed` |
| 5 | [canary](docs/REPLICATE.md#10-run-the-canary-7-short-runs): 7 short runs | 40 min | 7 runs `kept` |
| 6 | [`scripts/aws/run_plan.sh campaign/campaign-2026-12/campaign.tsv campaign campaign/pilot-2026-12/rates-e1.json`](docs/REPLICATE.md#14-run-the-campaign) | 18 h 24 min | `66 passed`, then `plan done` |
| 7 | [`REMOTE_RESULTS=campaign scripts/campaign_watchdog.sh deploy/inventory.env`](docs/REPLICATE.md#15-watch-the-campaign), beside 6 | | one line every 5 min |
| 8 | [`REMOTE_RESULTS=campaign scripts/collect.sh deploy/inventory.env ~/thesis-archives/campaign`](docs/REPLICATE.md#17-copy-and-check-the-data) | 2 min | 279 manifests |
| 9 | [`scripts/aws/close_session.sh ~/thesis-archives/campaign/<UTC>`](docs/REPLICATE.md#18-delete-the-servers-and-prove-it), after a new `aws login` | 1 min | `30 destroyed`, then `ZERO` |

The load generator runs the program and sends every write. The nodes run the systems. Our speeds fit our server types only. With others,
[find the highest rates](docs/REPLICATE.md#12-find-the-highest-rates-of-your-servers) first (about 7 hours more).

**What to expect:** the same order and size of the effects, not the same digits. In our own runs the median of etcd at its highest rate had two
levels: 3.1 to 3.2 ms and 4.9 to 5.6 ms. [How far numbers can differ, and why](docs/REPLICATE.md#what-to-expect). What the pilot changed: [docs/PILOT_CHANGES.md](docs/PILOT_CHANGES.md).

### From the data to every number and plot (about 1 minute)

```bash
python3 analysis/analyse.py ~/thesis-archives/campaign/<UTC>/results --out analysis-out
```

This gives the tables and the plots of your runs. Our raw data is not in this repository. With it, `scripts/rebuild_results.sh` rebuilds every
value of Chapter 6. [Step 19](docs/REPLICATE.md#19-from-the-data-to-the-values-and-plots) has the details.

<details>
<summary><b>All options of <code>local-run</code></b></summary>

| Option | Default | Meaning |
|---|---|---|
| `--size` | 1 | nodes, 1 or 3 |
| `--rate` | 200 | writes per second; 0 = as fast as possible |
| `--duration` | 10 | seconds, with the warm-up |
| `--warmup` | 2 | seconds at the start that are not counted |
| `--window` | 64 | the most writes that wait for an answer at one time |
| `--valsize` | 256 | bytes per write |
| `--conflict` | 0 | share of the writes that use one shared key, 0 to 1 |
| `--key-seed` | 0 | the same seed gives the same keys in the same order |
| `--out` | `results-local` | folder for the results |
| `--run` | `local001` | name of this run |
| `-v` | off | shows each phase and a count per second |

An unknown option stops the program. `local-run` first removes old containers named `thesis-*`.
</details>

<details>
<summary><b>Every system with the Java program, on servers</b></summary>

On the load generator, after [step 7](docs/REPLICATE.md#7-set-up-the-servers) of the guide:

```bash
java -jar consensus-bench.jar remote-run --system etcd       --size 3 --rate 300
java -jar consensus-bench.jar remote-run --system paxos      --size 3 --rate 300
java -jar consensus-bench.jar remote-run --system epaxos     --size 3 --rate 300 --conflict 0.5
java -jar consensus-bench.jar remote-run --system tendermint --size 4 --rate 100
java -jar consensus-bench.jar remote-run --system etcd --scenario leader_kill --size 3 --rate 300
```

`tendermint` is CometBFT. A second run of the same kind needs a new name (`--run r002`). One run
takes 8 minutes of load unless you set `--duration` and `--warmup`. The campaign does not use single commands: `scripts/aws/run_plan.sh` runs a whole plan.
The program also knows `kraft`, `kafka_zk` and `hotstuff`; the campaign does not measure them.

Without AWS, [infra/fakecloud/compose.yml](infra/fakecloud/compose.yml) starts containers that act
as the servers, for a rehearsal with the same scripts. Tests and debugging for each system:
[docs/PER_ALGORITHM_TEST_GUIDE.md](docs/PER_ALGORITHM_TEST_GUIDE.md).
</details>

## Folders

| Folder | What is in it |
|---|---|
| [harness/](harness/README.md) | the Java program and its tests |
| [campaign/](campaign/README.md) | which runs to make, at which speeds, and the [report](campaign/campaign-2026-12/REPORT.md) |
| [scripts/](scripts/README.md) | start the servers, run, collect, stop |
| [infra/](infra/README.md) | the servers as Terraform, and the container images |
| [deploy/](deploy/README.md) | the generated list of server addresses (not in git) |
| [observability/](observability/README.md) | Prometheus and Grafana |
| [analysis/](analysis/README.md) | from collected results to tables, figures and thesis numbers |
| [thesis/](thesis/README.md) | the thesis text, English and Greek (LaTeX) |
| [docs/](docs/README.md) | decisions, method, runbook, history |
| [corpus/](corpus/README.md) | the list of the source papers, with links |

If two documents disagree, the code wins. License: [MIT](LICENSE).
