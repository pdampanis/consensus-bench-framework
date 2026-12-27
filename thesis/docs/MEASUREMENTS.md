# Where your own data goes

This file answers one question: **what does the benchmark campaign have
to produce, and which sentence of the thesis is waiting for it?**

It is not a wish list. `data/measurements.tex` (the register) is the
authority for key names, and `make data` prints its list. Every key
named below is in the register (checked 2026-12-22, 136 keys), except
the names marked *not in the register*: they were planned before the
register was fixed and have no key and no analysis rule.

---

## The rule that makes this file necessary

A number that has not been measured cannot be typed into the text. It is
declared once, in `data/measurements.tex`, and the text asks for it by
name:

```latex
etcd reaches \meas{etcd.tput.n3} requests per second at three nodes.
```

Until you fill the value in, the page prints a red **[PENDING]**.
Nobody — not you at two in the morning, not an examiner — can mistake a
placeholder for a result.

```
\pendingmeasurement{etcd.tput.n3}            before
\declaremeasurement{etcd.tput.n3}{12\,400}   after
```

**Who writes the value.** `analysis/analyse.py --write-meas
thesis/data/measurements.tex` does, not you. It rewrites, in place,
every key that has an analysis rule: a key it can compute becomes
`\declaremeasurement{k}{v}`, and a key it cannot compute is reset to
`\pendingmeasurement{k}` (the reason is in `meas.csv`). So a value typed
by hand with `\declaremeasurement` on a key that has a rule is
overwritten at the next run, or reset to pending. A hand value stays
only on a key that no rule covers: `--write-meas` leaves that line as it
is and counts it as `untouched`. On 2026-12-22 every one of the 136 keys
in `data/measurements.tex` has a rule (`0 filled, 136 pending, 0
untouched`), so no hand value survives a run. The register is the
authority for key names: some keys named below (for example
`env.vm.spec` and the three `pred.*` keys) are not in it.

---

## 1. Comparability first (RQ3) — the testbed and E2, and they come first

| key | what it is |
|-----|------------|
| `env.fsync.p50`, `env.fsync.p99` | ms: the median over the nodes of each node's fsync percentile (`scripts/node_facts.sh`, measured once when the machines are built) |
| `env.rtt`         | ms: the median of every node-to-node ping average |
| `etcd.p50/p99/p999.nofsync`, `etcd.p50/p99/p999.pinned`, `etcd.timedout.nofsync/pinned` | E2: etcd n = 3 at 75 % of `r_max` with `--unsafe-no-fsync`, and with every write sent to the leader |
| `e2.delta.p50/p99.nofsync/pinned`, `e2.flushshare.p50` (`.lo`, `.hi`), `e2.delta.p50.nofsync.paxos` | E2 against the E1 etcd cell: Cliff's delta, and the share of the etcd–Paxos gap that the flush explains |

*Not in the register:* `env.vm.spec`, `env.network.rtt` (the register's
key is `env.rtt`), `env.repeats` and `env.cv.max`. The machine type is
in the plan and in `provenance/node_facts.tsv`, the repeat count in the
plan (R = 8, D56), and each run's coefficient of variation is `tp_cov`
in `analyse.py`'s `runs.csv`; none of them is a key.

**Why these come before any performance number.** The abstract already
claims that "every comparative claim carries its level of
comparability". These values are that claim's evidence. The run-to-run
spread is the one an examiner will ask about: if it is 15% and you
report that protocol A beats protocol B by 8%, you have reported noise.
Read it from the raw per-run points and the order-statistic intervals,
and if it is large, say so and widen the claim.

**Where it goes in the text:** the methodology chapter, in one short
table, before any result. A named environment is what lets the reader
decide whether your numbers and a published paper's numbers are even
about the same thing — which is the gap Chapter 1 §1.3 says the
literature has.

---

## 2. Throughput and latency (RQ4)

| keys | shape |
|------|-------|
| `etcd.tput.n3/n5/n7`, `paxos.tput.n3`, `epaxos.tput.n3`, `tendermint.tput.n4/n7` | ops/s in the `r_max` cell: they show that `r_max` held, not capacity |
| `pilot.rmax.<system>.n<N>`, `pilot.window.<system>.n<N>` (7 each) | the capacity, from the pilot's step test (`rates.json`) |
| `etcd/paxos/epaxos.p50/p99/p999.n3`, `tendermint.p50/p99/p999.n4` | ms at 75 % of `r_max` (E1), median and tail |
| `etcd.p50/p99.n3/n5/n7.rmax`, `tendermint.p50/p99.n4/n7.rmax` | ms at `r_max` itself (E1 100 %, E3) |
| `<system>.timedout.n<N>` and `.n<N>.rmax` | % of the operations that timed out, beside the percentiles |

*Not in the register:* `hotstuff.tput.n4/n7`, `hotstuff.p50.n4` and
`hotstuff.p99.n4`. HotStuff is covered from the literature, not measured
(D19). The E1 supporting keys (`<system>.tpcpu.n<N>.rmax`,
`tendermint.blockintvl.n4`, `paxos.cpu.leader/follower.n3.rmax`,
`e1.delta.cpu.paxos.leader`, and the Cliff's deltas
`e1.delta.p50/p99.<a>.<b>`) are in the register too.

**The diagram this becomes.** One `dgbarchart`, throughput per
implementation, grouped by cluster size — the same standard as
`figures/src/fig-scaling.tex`, which means the same palette, the same
width, the same fonts. Do not invent a chart type for it; the standard
exists precisely so that the reader who has understood Figure 1.3 does
not have to learn a second visual language on page 60.

**A second diagram, and this one matters more.** Median *and* tail in
one picture: p50 and p99 as two series over cluster size. The median is
what a protocol advertises; the tail is what a user experiences. A
figure that shows the two diverging is worth more than a paragraph
saying they do.

**Which existing claim it tests.** Chapter 1 §1.3 argues that published
comparisons do not transfer between papers. Your own p50/p99 pair, taken
on one instrument, is the constructive half of that argument: here is
what the comparison looks like when the environment *is* held fixed.

**The honest caveat that has to travel with it.** What you measure is an
implementation at a named version and configuration, not the protocol.
The abstract already says this. Repeat it in the caption of the figure,
not only in the surrounding prose — captions travel, prose does not.

---

## 3. What a leader failure costs (RQ4) — 7 values

| keys | what it is |
|------|------------|
| `etcd.failover.p50/p95`, `tendermint.failover.p50/p95` | ms from the kill to the first commit, median and p95 over 30 trials (E5); `.p50.lo` and `.p50.hi` are the ends of the 95 % interval of the median |
| `etcd.failover.gap`, `tendermint.failover.gap`, `paxos.failover.gap` | the longest gap with no commit; for Paxos (3 trials, no failure detector in Paxi) it records the stall, not a recovery |

*Not in the register:* `etcd.failover.ms`, `tendermint.failover.ms`,
`hotstuff.failover.ms` and `*.failover.losspct`.

**Why this is the most valuable measurement in the campaign.**
Chapter 1 §1.2 and Table 1.1 discuss view-change cost as
$O(n)$ versus $O(n^2)$, from the literature, with the reservation that
the source itself states. That is a complexity class. A complexity class
does not tell a reader whether a failover is invisible or whether it
stalls their service for four seconds. These seven numbers turn the
formula into an experience, and no source in the corpus gives them for
your environment.

**The diagram this becomes.** A `dgdata` time series: throughput against
time, with the failure marked. One line per implementation, the standard
`dgcycle` giving each its own mark and dash so the figure survives being
printed in black and white. The dip *is* the finding; a bar chart of
mean failover time hides exactly the thing worth showing.

**Which existing claim it tests.** Table 1.1 reproduces four positions
on the view-change axis from a preprint marked `\prep`, together with
the reservation that the same source states. Your measurement is the
first evidence in this thesis that is not secondary. Say so plainly —
that is a contribution, and understating it is as dishonest as
overstating it.

---

## 4. Scaling (RQ5) — 2 values, and the pairs behind them

`scaling.etcd.dropn3n7pct` and `scaling.tendermint.dropn4n7pct`: the
percentage of the smaller size's `r_max` lost as the cluster grows, from
the pilot (not from the throughput of the `r_max` cells). Beside them:
`pilot.ratio.<system>.n<small>n<large>` and
`pilot.verdict.<system>.n<small>n<large>` (a capacity difference is
claimed only when the two `r_max` are at least one pilot step apart),
and `e3.delta.p50/p99.<system>.n<small>n<large>`.

*Not in the register:* `scaling.hotstuff.dropn4n7pct` (D19).
E4 (command conflicts, `paxos/epaxos.p50/p99/timedout.c0/c50`,
`e4.delta.*`, `e4.pholm.*`) has no section here; its keys are in the
register.

**This one is aimed at an existing figure.** `fig-scaling` currently
shows percentage degradation for seven Byzantine protocols in two
deployment topologies, taken from the literature. Your three numbers are
the same quantity, measured by you, on two implementations. They
belong **beside** that figure, not instead of it — the interesting
sentence is the comparison between the published shape and yours.

**State the limit before an examiner does.** Chapter 1 already concedes
that "the range of cluster sizes examined experimentally is small
relative to the scales at which asymptotic behaviour appears". Three to
seven nodes cannot confirm or refute an asymptotic claim. What it can do
is show the *direction* and whether a knee appears early. Claim that,
and nothing more.

---

## 5. The predictions — and the timing is the point

*Not in the register:* `pred.tput.ranking`, `pred.scaling.shape` and
`pred.failover.ranking`. The register's header says why: the
predictions are not measurements, so they have no key; they go into
`PREDICTIONS.md`, committed before the campaign (frozen on 26 Dec
2026, commit `6d27db6`).

The abstract says: *"Predictions are registered before the measurements
are taken."* That sentence is a claim about **process**, and it is
checkable in exactly one way: the git history of this repository.

So:

1. Design the campaign.
2. Write the predictions into `PREDICTIONS.md`, and **commit them on
   their own**, with a message that says what they are.
3. Only then run the experiments.

A prediction committed in the same commit as the results it "predicts"
is worth nothing, and an examiner who thinks to check will find it in
thirty seconds. Done properly, this is one of the strongest things in
the thesis: very few student projects can point at a timestamp.

If a prediction turns out wrong, **keep it and say so**. A wrong
registered prediction that you then explain is evidence of method. A
quietly deleted one is the opposite.

---

## 6. What must change in the text once the data exist

| where | what happens |
|-------|--------------|
| Abstract (both languages) | the marked placeholder becomes 2-3 sentences of findings. `make check` reports the word count; the Guidelines want 250-300 |
| §1.5 contribution (c) | already promises "pre-registered predictions" — it becomes true, and can point at the chapter |
| Table 1.1 | gains a column, or a companion table, with your own failover numbers next to the literature's complexity classes |
| `fig-scaling` | gains a companion figure with your three measured drops |
| Methodology chapter | the testbed values (`env.*`), in a table, before anything else |
| Evaluation chapter | the four figures described above |
| Conclusions | what the data support, and what they do not |

`make data` will tell you when the last `[PENDING]` is gone. Until then
it is the honest state of the work, and there is nothing wrong with
handing a supervisor a draft that says [PENDING] in red — that is a
draft that cannot lie to them.

---

## 7. Two things to decide before measuring, not after

**Open loop or closed loop.** The abstract commits to both: open loop
for throughput and latency tails, closed loop for the saturation search.
This is the right choice, and `schroeder2006openclosed`
(marked `\unver` — its bibliographic data were taken from another work's
reference list) is the source for why the two differ. Make sure the load
generator actually does what the abstract says it does. If it does not,
change the abstract, not the description of the experiment.

**What counts as "the same workload".** Three systems with different
APIs cannot run an identical client. Write down, before you measure,
what you are holding fixed — request size, key distribution, read/write
ratio — and what you are letting differ. That paragraph is what makes
the comparison defensible, and it is much harder to write honestly
afterwards.
