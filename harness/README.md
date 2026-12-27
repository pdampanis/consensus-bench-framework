# harness/

The benchmark program (Java 21, Maven). It sends writes at a fixed rate, also when the system
is slow. It counts latency from the planned send time, so a stall shows in the slow end. A write
counts only when consensus committed it.

## Steps
You need Docker and the two local images (`infra/README.md` step 1). Run in `harness/`.
1. Build and test everything: `mvn clean verify`. You see `BUILD SUCCESS` and a `Tests run:`
   line with no failure (the expected count is in `docs/LOCAL_TESTING.md`).
2. Run one test class: `mvn -Dtest='ArgParserTest' -DfailIfNoTests=false test`
3. One command on the laptop (fresh etcd cluster, run, clean up):
   `java -jar target/consensus-bench-0.1.0-SNAPSHOT.jar local-run --size 3 --rate 100 --duration 6 --warmup 2 -v`
   You see `errors=0`, `results -> results-local/etcd/baseline/size3/local001` and
   `teardown complete`.
4. On real servers, do not call the jar by hand: use `scripts/aws/run_plan.sh`.

The jar has these commands: `local-run`, `remote-run` (one run on servers), `campaign-run`
(a plan; `--dry-run` prints it without running) and `oracle-run` (a native tool, for `scripts/g3.sh`).
An unknown option stops the program. If a test fails, read `target/surefire-reports/<Class>.txt`.
Per system: `docs/PER_ALGORITHM_TEST_GUIDE.md`.

## Files
| Path | What it is |
|---|---|
| `src/main/java/gr/thesis/bench/core/` | the load generator and the latency records |
| `.../driver/` | one client per system |
| `.../topology/` | starts clusters, locally or over SSH, and injects faults |
| `.../campaign/` | runs plans on the servers |
| `.../results/` | writes the run folders and exports the metrics |
| `.../validity/` | the checks that decide if a run counts |
| `src/test/resources/goldens/` | the exact server commands the program must send |
| `results/` | early example output from a laptop, not data |
