# docs/

Find the document for your question. If two documents disagree, the code wins, then
`IMPLEMENTATION_PLAN.md` and `DATA_ANALYSIS_METHODOLOGY.md`, then `PROJECT_STATE.md`.

## Current
| Question | Document |
|---|---|
| Where does the project stand? Decisions (D numbers), open issues | `PROJECT_STATE.md` |
| What did the campaign show, and what ran where? | [the campaign report](../campaign/campaign-2026-12/REPORT.md) |
| How do I repeat the campaign, or one experiment, from a clone? | [REPLICATE.md](REPLICATE.md) |
| What does each cloud step do, and what can go wrong? | `CAMPAIGN_RUNBOOK.md` |
| What did the pilot change, and why? | `PILOT_CHANGES.md` |
| What did we expect before any result? | [PREDICTIONS_SHORT.md](PREDICTIONS_SHORT.md) (one page); [PREDICTIONS.md](PREDICTIONS.md) (frozen, the one that counts) |
| Which statistics, which runs count? | `DATA_ANALYSIS_METHODOLOGY.md` |
| What must each task deliver? The gates | `IMPLEMENTATION_PLAN.md` |
| What happens inside each system on a write? | `MEASUREMENT_DIAGRAMS.md` |
| What happens in each experiment, step by step? (animated pictures) | [assets/experiments/](assets/experiments/SOURCES.md) |
| What does each metric mean? | `METRICS_AND_SOURCES.md` |
| What should each system show? | `OBSERVABILITY_AND_EXPECTATIONS.md` |
| How do I check everything on a laptop? | `LOCAL_TESTING.md` |
| How do I test or debug one system? | `PER_ALGORITHM_TEST_GUIDE.md` |
| Do the replicas of Paxi's EPaxos execute conflicting writes in the same order? (a test) | [infra/paxi/order-test](../infra/paxi/order-test/README.md) |
| How do I watch a run? | `MONITORING_GUIDE.md` |
| What does a result folder look like? | [examples/](examples/README.md) |
| Theory, then theory mapped on the code (open in a browser) | `study/phase-a.html`, `study/phase-b.html` |
| A guide to the project for a new reader | `learn/index.html` |

`study/phase-b.html` points at an older version of the code.

## History: do not follow these
| Document | Why it is here |
|---|---|
| `NEXT_SESSION.md` | working notes, mostly of September |
| `MASTER_PLAN.md` | why the early decisions were made (written for Hetzner) |
| `EXECUTION_AND_COST_MODEL.md` | the older cost model |
| `FIRST_MANUAL_DEPLOY.md` | a hand deployment on Hetzner, superseded |
| `JAVA_HARNESS_ASSESSMENT.md`, `SIMULATION_AND_RULES_ANALYSIS.md` | why the harness is built this way |
| `HANDOFF_REVIEW_2026-09-02.md`, `artifact/` | a review and a plan of September |
| `GIT_WORKFLOW.md`, `SSH_SETUP.md` | early git notes |
| `archive/` | retired documents; code comments cite the F numbers of its findings list |
