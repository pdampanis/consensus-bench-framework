# NEXT SESSION — read this first, then `docs/PROJECT_STATE.md`

> **Stale (September text).** For the current state, decisions and open
> issues read `docs/PROJECT_STATE.md` §0 first. Updated 2026-12-22: the
> test count after the Java review fixes (D47-D49). Updated 2026-12-18: the
> verified test count and the push state (§2), the golden read-through
> (§6.1) and the canary (§6.4). §0 was corrected on 2026-12-22 (the
> old text sent you to a clone that must not be used). The rest of this file
> describes September.
>
> Written 2026-09-03 at commit `e0de6ae`. If today's date is much later,
> treat every number here as a claim to re-verify, not a fact. The commands
> to re-verify are all here.

---

## 0. Orient — 60 seconds, and do not skip it

**The canonical checkout is `~/consensus-bench-framework`, on `main`.**

```bash
cd ~/consensus-bench-framework
git worktree list                # other sessions may work in ~/cbt-* worktrees
git status --short
git log --oneline -3
```

**Do not work in, or push from, the clones under `~/Downloads`** (`cbt-main`,
`cbt-eighth`, `consensus-bench-thesis`). They are from August and September
and hold the history from before the rewrite of 2026-12-13.

If a doc and `git` disagree, **git wins — then fix the doc.**

---

## 1. What this is

A master's thesis: *Evolution and Comparison of Consensus Protocols in
Distributed Systems*. One repo holds both halves:

- **`harness/`** — a Java 21 benchmark for **seven** systems: etcd (Raft),
  Kafka KRaft, Kafka+ZooKeeper (ZAB), CometBFT (Tendermint), Paxos, EPaxos
  (both via Paxi), HotStuff. Open-loop load with coordinated-omission
  correction, HdrHistogram, an 11-gate `ValidityChecker`.
- **`thesis/`** — the bilingual LaTeX document the benchmark exists to
  produce. Chapters 1–2 written in EN and EL; the experimental chapters wait
  on the campaign. Its own checks: `thesis/README.md`.

Measurements will come from AWS VMs (D54). **Nothing has been billed yet.**

---

## 2. Verified state — every number has a command behind it

| Claim | Command |
|---|---|
| `Tests run: 540, Failures: 0, Errors: 0, Skipped: 0`, BUILD SUCCESS, 09:25, 53 classes (`566892d`, D50, 2026-12-22; 541 on `1eb8b9e`, D47-D49; 524 on `83cc079`, D47; 465 on `ab35a37`, D46, 2026-12-19; 448 on `bbf2dd2`, the merge of w/smoke, 2026-12-18; 431 on `3348c1a`, 2026-12-18; was 248 on 2026-09-03) | `cd harness && ~/tools/maven/mvn21.sh clean verify` |
| `analyse.py --selftest` OK | `python3 analysis/analyse.py --selftest` |
| Thesis checks pass (EN/EL parity, citations, corpus↔bib) | `./scripts/check_alignment.sh` |
| `main` pushed, tree clean | `git status --short && git log --oneline origin/main..main` (prints nothing) |

**`main` is pushed: on 18 Dec 2026 `origin/main` = `main` = `0127815`,
after the 13 Dec history rewrite.** The command above shows today's state.
Merge gate 6 (the golden read-through) blocks everything billed (§6.1).

---

## 3. Traps that have already cost time

1. **Default `javac` is Java 8** and cannot compile this. Use
   `/usr/lib/jvm/amazon-corretto-21.0.7.6.1/bin/javac` and `.../bin/java`.
2. **Read the test count from Maven's own `Tests run:` summary line** — never
   from arithmetic over `surefire-reports/`. That is F76: a `verify` once
   reported BUILD SUCCESS having run 90 of 177 tests. A run under 4 minutes is
   a **failed gate** until the count is confirmed. Do not pipe `verify` to
   `tail` — you will throw that line away.
3. **Not installed here:** `pandoc`, so `make docx` fails. `terraform`,
   `promtool`, `latexmk` and `xelatex` are installed (checked
   2026-12-22). The AWS CLI (`aws`) is not (checked 2026-12-25).
4. **Background `mvn verify` was killed twice** in the 2026-09-03 session,
   surfacing as
   `SurefireBooterForkException: The forked VM terminated without properly
   saying goodbye`. It was **not** a test failure and **not** an OOM (no
   `.dump` files, nothing in `dmesg`). Run `verify` in the **foreground**.
5. **Disk was at 88% (4.5 GB free on `/`)** on 2026-09-03. The build spins
   Docker containers. Check `df -h /` before a long run.

---

## 4. The rules — non-negotiable, from `PROJECT_STATE` §9

1. **Execute, don't assert.** If it compiles, runs or parses, do it and show
   the output before claiming anything.
2. **TDD strictly.** Failing test first, watched red *for the right reason*. A
   compile error is a weak red; get a behavioural one.
3. **Never `terraform apply`**, and never call the AWS API. `validate` and
   `terraform test` in `infra/aws` are fine. This is the G2 gate.
4. **Laptop numbers are functional evidence only — never thesis data.**
5. **§9.7 — thesis alignment.** Every change to `harness/`, `analysis/` or
   `corpus/` requires a thesis review **in the same session**. Run
   `./scripts/check_alignment.sh` and say which chapters you checked.
   *"No thesis impact"* is a finding you must write down; it is not the same
   as not looking.
6. **Never widen a gate to make a build pass.**

---

## 5. The September to-do list — history

**The current list is `PROJECT_STATE.md` §0, "Left before the AWS canary,
pilot and campaign".** Do not start work from the table below.

`PROJECT_STATE` §6 is the full plan with acceptance criteria. Remaining:

| # | Step | Note |
|---|---|---|
| **0.1 + 0.5b** | **C1 + C2 together** | Do them as one increment. C1 alone makes HotStuff `valid:true` and still yields a cell of `{n:1}`, because `analyse.py` never opens `summary.txt` |
| 0.2 | **M2** — route `tendermint` to the gauge witness | Discards every CometBFT `kill`/`double_kill` today |
| 0.4 | **N-20** — etcd backend quota | **The only golden-touching item.** Must land before G2 |
| 0.5 | **C4** — remove the Kafka RF cap at 3 | Client-side; verify the size-3 golden is unchanged by running it |
| 0.6 + 0.7 | `deploy_obs.sh` and `render_obs_config.sh` | **The campaign-killer pair.** Without them every run is `valid:false` and the whole campaign is discarded — while billing in full |
| 0.8 + 0.9 | `main.tf` and cloud-init hardening | Patches in the handoff pack apply clean |
| 0.10 + 0.11 | Circuit breaker, disk guard, watchdog | The shipped breaker patch is **stale** — re-implement |
| 0.12 | M5/M8/M9 | Grade **A** is currently unreachable |
| 0.14 | Doc corrections | Listed in §6 |
| 0.15 | `bootstrap_loadgen.sh` | B-1/B-2/B-3 — the loadgen cannot run the harness without it |

**Suggested first increment:** 0.1 + 0.5b. It is the largest single recovery
of data (all of HotStuff), and it is pure code with no infrastructure.

---

## 6. WHAT ONLY YOU CAN DO — the manual list

Nothing below can be delegated to a model. Items 1–3 block the paid work.

### 1. G2 — the golden read-through  ⛔ BLOCKS EVERYTHING BILLED
Read all nine files in `harness/src/test/resources/goldens/` against the
checklist in each header, then sign and date it. Four are new or changed
since August (`PROJECT_STATE.md` §0, item 1, lists them with their
commits); Phase 0.4 (N-20, `4874d14`) has landed. This is merge gate 6,
and no `terraform apply` happens before it.

### 2. AWS account and login (D54)
- The quota is 32 vCPUs and the shape needs 18 (read 25 Dec 2026). The account
  is on the Paid plan with the advanced features active, so it has no spend
  limit; the author makes a budget of 100 USD, which only sends an email.
- Log in to the project account that has this quota, not to the management
  account of the organization.
- `ssh-keygen -t ed25519 -C thesis -f ~/.ssh/aws_thesis -N ""`
- Install the AWS CLI, then `aws login --profile thesis` and
  `export AWS_PROFILE=thesis` (runbook §2). There is no token.

### 3. The stock check — free, and a STOP gate
`m8id.large`, `m8id.2xlarge` and `t3.medium` must all be offered in the chosen zone. The
command is in runbook §2, "Before the apply". The prices there come from the
AWS price list of December 2026.

### 4. The first deployment — the canary
`docs/CAMPAIGN_RUNBOOK.md` §8 step 0: the 7 runs of `campaign/canary.yaml`
on the one shape (7 × m8id.large + loadgen m8id.2xlarge + obs t3.medium,
1.654 USD/h without VAT, runbook §2). In `infra/aws/` you type
`terraform apply -var expires_at=$(date -d '+12 hours' +%s)`; no model does.
Expect `Plan: 30 to add`. AWS bills per second. `docs/FIRST_MANUAL_DEPLOY.md`
(the September n=3 hand canary) is superseded.

### 5. Decisions — one closed, one still open
- **0.13 — CLOSED 2026-12-13** (`PROJECT_STATE.md` §5, N2 / D-9). The
  signed application PDF was purged from every branch by a history rewrite;
  every commit SHA changed, and clones made before that date must never
  push. GitHub may still serve cached views of old commits by SHA until
  GitHub Support purges them. History: the question was whether to purge
  it from `corpus/` history, since it was already on GitHub (initial commit
  `6289132`).
- **D-4** — a date for the E-CTRL deadline. Chapters 5 and 8 cannot be
  scheduled without it.

### 6. Thesis judgement calls
- Fill the **12 blank `bibkey` cells** in `corpus/MANIFEST.tsv`. Six bib
  entries claim `VERIFIED-PDF` with no file mapped to them; `corpus.py verify`
  names both lists.
- **8 of 9 `note` fields in `thesis/bib/references.bib` are in Greek**, and
  `note` is language-neutral in BibTeX — they render verbatim in the English
  PDF. Entries: `[7] [9] [17] [18] [19] [28] [34]`.
- **`corpus/Accountable_Tendermint___DSN_2022.pdf` is not that paper.** It is
  byte-identical to *Revisiting Tendermint: Design Tradeoffs*. Rename it
  before anyone cites it by its filename.
- §1.3 *"Why the comparison is still an open question"* does not engage
  **Sondhi's** empirical comparison of consensus algorithms, which is in your
  own corpus. That is the first prior work an examiner will ask about.

---

## 7. Where to read further

| File | What it is |
|---|---|
| **`docs/PROJECT_STATE.md`** | **THE DRIVER.** §5 open issues, §6 the six phases, §7 the merge runbook, §9 the working agreement |
| `docs/CAMPAIGN_RUNBOOK.md` | The canary, pilot and campaign, command by command (§8) |
| `docs/FIRST_MANUAL_DEPLOY.md` | Superseded: the September n=3 hand canary on Hetzner (history) |
| `docs/HANDOFF_REVIEW_2026-09-02.md` | Evidence ledger — §7 says what was *not* verified |
| `CLAUDE.md` | Session rules, the thesis-alignment rule, the build |
| `thesis/README.md` | The LaTeX build and its checks |
| [Understanding Consensus Bench](https://claude.ai/code/artifact/52a65d7d-10e1-4032-b5a8-92568e08a4a1) | **Start here if the codebase is new to you.** A six-stage reading path, novice level; source `docs/learn/index.html` |
| [The plan as one page](https://claude.ai/code/artifact/466a87d7-247c-4dbd-a128-752d0bf33c46) | Published summary; source `docs/artifact/plan.html` |

`docs/archive/` is **history, not guidance** — but code comments cite its
F-numbers, so it stays.
