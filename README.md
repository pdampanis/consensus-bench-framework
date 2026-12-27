# consensus-bench-framework

A Java benchmark harness that measures consensus systems on AWS, and the master's thesis
(LaTeX, English and Greek) that reports the results. The campaign measures four systems:
etcd (Raft), Paxos and EPaxos (both through the Paxi framework) and CometBFT. The harness
can also run KRaft, Kafka with ZooKeeper and HotStuff; the campaign does not measure them.

**Status, 27 Dec 2026:** the pilot is running on AWS. The campaign (279 runs) has not started. There are no results yet.

## Folders
| Folder | What it is for | README |
|---|---|---|
| `harness/` | the benchmark program (Java 21) and its tests | [harness](harness/README.md) |
| `campaign/` | which runs to make, and at which speeds | [campaign](campaign/README.md) |
| `scripts/` | start the servers, run, collect, stop | [scripts](scripts/README.md) |
| `infra/` | the servers as Terraform, and the container images | [infra](infra/README.md) |
| `deploy/` | the generated list of server addresses (not in git) | [deploy](deploy/README.md) |
| `observability/` | Prometheus and Grafana | [observability](observability/README.md) |
| `analysis/` | from collected results to tables, figures and thesis numbers | [analysis](analysis/README.md) |
| `thesis/` | the thesis text and its checks | [thesis](thesis/README.md) |
| `docs/` | decisions, method, runbook, history | [docs](docs/README.md) |
| `corpus/` | the source papers | [corpus](corpus/README.md) |

## Run it on a laptop
You need Linux, Docker, Java 21 and Maven 3.9.
1. Build the two images that no registry has:
   `docker build -t paxi:6823d0b infra/paxi && docker build -t hotstuff:dc01ac8 infra/hotstuff`
2. Build and test: `cd harness && mvn clean verify`. You see `BUILD SUCCESS`.
3. In `harness/`, run a three-node etcd cluster on the laptop:
   `java -jar target/consensus-bench-0.1.0-SNAPSHOT.jar local-run --size 3 --rate 100 --duration 6 --warmup 2`
   You see `errors=0`, `results -> ...` and `teardown complete`.

Laptop numbers only show that the program works. They are never thesis data.

## Repeat it on AWS
Follow [docs/REPLICATE.md](docs/REPLICATE.md) from step 1. Servers cost money from step 6.
The exact plans of the pilot are in [campaign/pilot-2026-12](campaign/pilot-2026-12/README.md).
What the pilot changed, and why: [docs/PILOT_CHANGES.md](docs/PILOT_CHANGES.md).

## Analyse collected results
1. `python3 -m venv ~/cbt-venv && ~/cbt-venv/bin/pip install -r analysis/requirements.txt`
2. `~/cbt-venv/bin/python analysis/analyse.py --selftest`. You see `selftest OK`.
3. `~/cbt-venv/bin/python analysis/analyse.py <archive>/results --out out`.
   You find `runs.csv`, `cells.csv` and `excluded.csv` (every run left out, with its reason) in `out/`.

## Build the thesis
`cd thesis && make`. You get `thesis-en.pdf` and `thesis-el.pdf`. Details: [thesis/README.md](thesis/README.md).

## Which document decides
The code wins. Then `docs/IMPLEMENTATION_PLAN.md` and `docs/DATA_ANALYSIS_METHODOLOGY.md`,
then `docs/PROJECT_STATE.md` (current state, decisions, open issues), then the rest.
License: see `LICENSE`.
