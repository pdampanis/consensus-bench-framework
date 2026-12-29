# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

A master's thesis in one repo: a Java benchmark harness that drives consensus
systems through one open-loop load model, and the bilingual LaTeX thesis in
`thesis/`. Four systems are measured: etcd, Paxos and EPaxos (both in Paxi) and
CometBFT. The code and goldens for Kafka (KRaft, ZooKeeper) and HotStuff stay
in the tree but are unused; the thesis covers those from the literature (D19).

The campaign is finished (AWS, 27 Dec 2026: 279 runs, 271 valid) and the servers
are deleted. The published numbers come from archives outside the repo, so a
change to `harness/` or `analysis/` must not change what those archives give.

> `~/Downloads/CLAUDE.md` belongs to a DIFFERENT project (Release Note
> Generator): ignore it. Old parts of `docs/PROJECT_STATE.md` name
> `~/Downloads/consensus-bench-thesis` as the repo path: use this checkout instead.

## Read first
`docs/PROJECT_STATE.md` is the single source of truth for where the project
stands. Read §0 (newest update first), §4 (decisions, D-numbers) and §5.0
(open issues); most of the rest is dated history. `docs/README.md` says which
document answers which question and which ones are history
(`docs/NEXT_SESSION.md` is). The full F1–F76 findings ledger is in
`docs/archive/` (code comments cite those numbers).

**Git is the repo; docs describe it.** If a doc disagrees with
`git log` / `git status`, git wins, and fix the doc.

## Authority order (when sources conflict)
live code > IMPLEMENTATION_PLAN + DATA_ANALYSIS_METHODOLOGY >
PROJECT_STATE > other docs > docs/archive (history only).

## Working agreement (PROJECT_STATE §9, non-negotiable)
1. **Execute, don't assert.** If it can be compiled, run or parsed, do it and
   show the evidence before you say it works.
2. **TDD, strictly.** Failing test first, red for the right reason.
3. **One increment per session step.** Stop at checkpoints with
   done / evidence / not verified / next.
4. **Honest review.** Separate verified from assumed, every time.
5. **Respect gates G1/G2/G3.** The evidence must exist. G2's human
   read-through of the SSH goldens is the author's and is never skipped.
6. After a change to `harness/`, `analysis/` or `corpus/`, run
   `scripts/check_alignment.sh` and say which chapters it affects; "no thesis
   impact" is a finding too. The three couplings: `corpus/` to `thesis/bib`,
   measured values to `thesis/data`, English to Greek.
7. Update `docs/PROJECT_STATE.md` at session end.

## Hard safety rules
- **Never `terraform apply`** (G2 gate). `validate` and dummy-token `plan`
  are fine.
- Laptop numbers are functional evidence only, never thesis data
  (`environment=local` runs are excluded by `analyse.py`).
- The goldens in `harness/src/test/resources/goldens/` (nine, locked in
  `.goldens.sha256`) are the spec for
  `RemoteSshProvider`: written first, matched verbatim. They are FINAL text
  for the author's G2 read-through, so a change to any golden must be called
  out explicitly. The pre-commit hook refuses one without
  `ALLOW_GOLDEN_UPDATE=1` and an updated lock. It also refuses Terraform state,
  `.env` files and keys. Install it once per clone: `scripts/hooks/install.sh`.
- `docs/PREDICTIONS.md` is frozen since 26 Dec 2026 (`6d27db6`): never edit a
  frozen line, only add a dated addendum that the author approved.
- **Never widen a gate to make a build pass.** If a gate is wrong, argue it
  from measured evidence and change it deliberately (F68 is the example).

## Branches and worktrees
- `main` is the only branch on GitHub. Parallel work happens in local
  worktrees (`git worktree add ../cbt-<topic> -b w/<topic>`), one session
  per checkout, and is merged into `main` in dependency order.
- Targeted tests per task; the full gate (`mvn21 clean verify`) runs once,
  on `main`, when all code changes are in.
- The history was rewritten twice, on 2026-12-13 and 2026-12-26. Clones,
  worktrees and local branches from before 26 Dec hold the old history: never
  merge or push them. Test: `git merge-base --is-ancestor 17a6db5 <branch>`
  fails for an old branch.

## Harness: build and test
```bash
cd harness
mvn21 clean verify                                        # full gate + shaded jar; the only "done" signal (~5-7 min)
mvn21 -Dtest='ArgParserTest' -DfailIfNoTests=false test   # one class
mvn21 -Dtest='KafkaDriverTest,KraftMultiBrokerFormationTest' test   # several
java -jar target/consensus-bench-0.1.0-SNAPSHOT.jar \
  local-run --size 3 --rate 100 --duration 6 --warmup 2 -v   # one-command local loop
```
- `mvn21` is a shell alias for `~/tools/maven/mvn21.sh` (Maven 3.9.11 with
  JAVA_HOME pinned to Corretto 21). Non-interactive shells do not have the
  alias, so call the script.
- The suite needs Docker and BOTH local images, built once per machine (they
  exist in no registry):
  `docker build -t paxi:6823d0b infra/paxi` and
  `docker build -t hotstuff:dc01ac8 infra/hotstuff`.
- Expected test count: `docs/LOCAL_TESTING.md` §1 (551 at 2026-12-28). Read it
  from Maven's own `Tests run:` line; a run under 4 min is a failed gate
  (F76).
- When a test fails, read `harness/target/surefire-reports/<Class>.txt` first.
  Every harness container is named `thesis-*`. Per-system test selections and
  debugging: `docs/PER_ALGORITHM_TEST_GUIDE.md`.
- Other checks: `python3 analysis/analyse.py --selftest` (5 s; pooled
  percentiles need `pip install -r analysis/requirements.txt`, without them it
  still passes and prints a NOTE) and `scripts/test_ops.sh` (under 2 min, needs
  PyYAML). Run both after a change to `analyse.py`, because the scripts import
  it. Terraform and promtool commands: `docs/LOCAL_TESTING.md` §3–4.

## Harness architecture (`gr.thesis.bench`)
Diagrams of the load generator, the machines and each commit path:
`docs/MEASUREMENT_DIAGRAMS.md`.
- `Main`: hand-rolled, fail-closed CLI. No subcommand = endpoint-run;
  `local-run`, `remote-run`, `campaign-run`, and `oracle-run` (G3: one native
  benchmark tool against the same cluster).
- `core.WorkloadEngine`: open-loop schedule, bounded in-flight window.
  Latency is charged from the *intended* send time (coordinated-omission
  correction). Keys come from a fixed set of K=1000 with a conflict knob (D7).
  `LatencyRecorder` (HdrHistogram) and `EventLog` (failover timing).
- `driver.ConsensusDriver` SPI, one driver per system. A write completes ONLY
  on consensus commit. HotStuff has no driver: its upstream client runs and
  `HotStuffLogAnalyzer` (a port of upstream `logs.py`) parses the logs.
- `topology.ClusterProvider` SPI: `LocalDockerProvider` (Testcontainers) and
  `RemoteSshProvider` (sshj, command scripts pinned by the goldens), plus
  `SshFaultInjector`.
- `campaign`: `Inventory`, `RemoteRunner` (one cell on real VMs),
  `MatrixRunner` (one system block, seeded shuffle, manifest resume).
- `results.CsvResultsWriter`: writes
  `<system>/<scenario>/size<N>[/c<pct>]/<runId>/` with `throughput.csv`,
  `latency.csv`, `latency.hlog` and `manifest.json` (v2, honest `status`).
  `analysis/analyse.py` reads this tree.
- `validity.ValidityChecker`: the per-run validity gates (methodology §4).
  `RemoteRunner` calls it after every remote run and writes `validity.json`.

Invariants the tests pin: every driver-based system gets the same load model
and, for one key seed, the same key sequence op for op (op i's key is a pure
function of the seed, i and c; a plan row's seed comes from the plan's seed,
its block and its rep only (rep = its replicate index among the block's rows
of the same system and cell), so the k-th replicates of the systems' cells in
a block share keys and replicates of one cell do not; the manifest records
`key_seed` and `rep`), so only the transport
differs (HotStuff's upstream client makes its own requests); a stall inflates
the tail and never hides it; a run that lost quorum or had mostly errors
reports `failed`, never data.

## From a plan to a number in the thesis
1. `scripts/gen_plan.py` turns a matrix (`campaign/*.yaml`) and the pilot's
   rates file into `plan.tsv`, one row per run in execution order.
2. `campaign-run` executes the plan on the load generator
   (`scripts/aws/run_plan.sh` starts it) and writes the result tree.
3. `scripts/collect.sh` copies everything into one dated archive on the laptop;
   `scripts/verify.sh` must print `SAFE TO DESTROY` before servers go.
4. `analysis/analyse.py` drops runs that fail a gate (with the reason) and,
   with `--write-meas`, fills `thesis/data/measurements.tex`.
5. The chapters print those values with `\meas{key}`.

`scripts/rebuild_results.sh <archives>` repeats steps 4 and 5 and the plots; an
empty `git status` afterwards proves that the thesis prints what the archives
give. `docs/REPLICATE.md` has every step with its machine and expected output.

Around the harness: `infra/aws/` (the Terraform that was used; `infra/main.tf`
is the unused Hetzner version), `infra/fakecloud/` (containers that act as the
servers, to rehearse the deploy scripts without cost), `infra/cloud-init.yaml`,
pinned Dockerfiles for paxi and hotstuff, `campaign/` (matrices, plans and the
campaign report), `observability/` (Prometheus + Grafana as
code, offline replay), `scripts/` (bootstrap, deploy, `collect.sh` +
`verify.sh`, watchdog, dead-man switch), `corpus/` (list of the source papers; the PDFs stay on your own disk).

## Thesis (`thesis/`)
```bash
cd thesis
make                # both PDFs (XeLaTeX via latexmk)
make docx           # both .docx files (needs the PDFs first)
make check          # every check; reports only, always exits 0
make check-en       # the English edition only; its exit code counts
make check-strict   # both editions, stops at the first failure; fails while the Greek is behind
make figure FIG=fig-smr   # one drawing as its own PDF
make sync           # which Greek blocks are behind the English
make clean          # deletes the build files AND both PDFs
docker build -t thesis-tex docker && docker run --rm --user "$(id -u):$(id -g)" -v "$PWD:/thesis" thesis-tex make
```
- `tools/`, `truth/`, `skills/`, `docs/SYNC.md`, `docs/REVIEW.md` and `data/quote-allow.tsv` are
  local links, not in the repository (author, 28 Dec 2026). The `check*`, `sync` and `data`
  targets work only where they exist. `python3 tools/truth-check.py chN` checks
  a chapter against its list of claims and sources.
- XeLaTeX only (fontspec; pdflatex fails). Never build with `-outdir`: the
  `\include`d chapters write `.aux` files into subfolders TeX cannot create.
  `make` prints no `file:line`; find errors with `grep -n -A1 '^!' thesis-en.log`.
  Editor and preview setup (VS Code + LaTeX Workshop, `latexmk -pvc`, Docker):
  `thesis/build-guide.html`.
- English (`content/en/`) is the master; Greek (`content/el/`) follows. Text
  is in `%%blk <id>` blocks, and each Greek block stores `from=<hash>` of its
  English source. Edit the English first. After you translate a block, run
  `python3 tools/sync.py --stamp --id <BLOCKID>`. A new Greek block starts as
  `%%blk <id> from=PLACEHOLDER`; `python3 tools/sync.py --new` lists untranslated
  ids. A new chapter needs an `\include` at the same place in `main-en.tex` and
  `main-el.tex` (`make check` compares the page orders). Details: `thesis/docs/SYNC.md`.
- No number that was not measured: declare it in `data/measurements.tex` and
  use `\meas{key}` (prints [PENDING] until filled; `make data` lists the ones
  still missing). `analyse.py --write-meas` fills the values, not a hand edit. An unverified source is
  marked `\unver` at every use; `cite-check.py` enforces this.
- PDFs, LaTeX by-products and `docx/build/` are gitignored. Do not commit them.
  Exception: the VS Code preview writes `main-en.pdf` / `main-el.pdf`, which are
  not ignored.
- Writing guidance for thesis prose is in `thesis/skills/*/SKILL.md` (English
  STE, plain technical Greek, LaTeX and references, explanation, diagrams).
  Claude Code does not load these automatically; read the relevant one first.

## Study pages (`docs/study/`)
`phase-a.html` (theory) and `phase-b.html` (theory mapped onto the code) are
built single-file pages. Do not edit the HTML: the sources and build scripts live
outside the repo, in `~/Downloads/consensus-sites-2026-11-18/` (`*/src/content.json`,
`*/build/build.py`). Phase B's code links are pinned to commit 121cf05, so a code
change can make its statements stale.
