# Diary of the campaign

What happened during the 279 runs, block by block. Times are UK time (= UTC); Greek time is 2 h later.
The changes and decisions before the campaign are in `docs/PILOT_CHANGES.md`.

| Block | Runs | Complete and valid | First attempts that failed | Copy on the laptop |
|---|---|---|---|---|
| 1 | 37 | 37 | 1 (event 1) | 27 Dec, 06:50 |
| 2 | 34 | 33 (`epaxos-n3-r100-b2` failed both attempts) | 2 (event 1, event 3) | 27 Dec, 09:13 |
| 3 | 35 | 34 (`epaxos-n3-r100-b3` failed both attempts) | 1 (event 1) | 27 Dec, 11:26 |

**Chapter 5 during the campaign.** The method is frozen at commit `1455a01`. On 27 Dec Figures 5.4 to 5.8,
one per experiment, and one paragraph that points to them were added. No existing sentence, number or table of the
chapter changed. Chapters 3, 6 and 7 now say 12.5 % for the Paxos leader kill, as Chapter 5 and the plan do (D62).

## Event 1. EPaxos stops at 7276 writes/s (27 Dec, 06:05)

**What happened.** The first attempt of `epaxos-n3-r100-b1` started at 06:02:55. It committed its full
rate, with dips to about 4000 writes/s, until second 155. From second 156 to the end no write
committed: 21.7 % of the measured writes were lost, and the run is `failed`.

**Cause.** The stop is in EPaxos (Paxi) and not in the load generator or in the hardware of the nodes:

- the CPU of the three nodes fell from 56, 72 and 57 % to 7, 10 and 7 % within 40 s;
- no container stopped, no node ran out of memory (highest use 85 %), and the clocks were in step;
- the load generator used 34 % of its CPU at most, and the window was 82 % full at most.

It is not the first time. With the larger load generator EPaxos has now run nine times at 7276
writes/s on AWS:

| Start (UK) | Run | Result | Peak CPU of the load generator |
|---|---|---|---|
| 26 Dec, 18:59 | acceptance test 1 (old client) | stops at second 163 | 73 % (over its limit of 70 %) |
| 26 Dec, 19:23 | acceptance test 2 | stops at second 170 | 36 % |
| 26 Dec, 23:04 | repeated ladder of the pilot | holds | 27 % |
| 27 Dec, 06:02 | campaign, block 1 | stops at second 156 | 34 % |
| 27 Dec, 06:39 | campaign, block 1, repeat | holds | 28 % |
| 27 Dec, 07:12 | campaign, block 2 | stops at second 172 | 28 % |
| 27 Dec, 08:59 | campaign, block 2, repeat | stops at second 161 | 30 % |
| 27 Dec, 09:37 | campaign, block 3 | stops at second 116 | 36 % |
| 27 Dec, 11:18 | campaign, block 3, repeat | stops at second 167 | 28 % |

In the repeated ladder of the pilot 9095 and 11369 writes/s stopped for good at seconds 75 and 22.
The logs of Paxi are empty, so the exact place in its code is not known.

**Block 2 (07:15 and 09:01).** Both attempts of `epaxos-n3-r100-b2` stopped in the same way: 8.75 % and
17.85 % of the measured writes did not commit. The row has no attempt left and stays `failed`. In the
minute before each of the three stops of the campaign the CPU of the nodes was normal (51 to 82 %), and
nobody was logged in to a node by hand. The memory of node 2 was between 76 and 91 % at the stops.
Whether the memory has a part in the stop was not tested.

**Block 3 (09:38 and 11:21).** Both attempts of `epaxos-n3-r100-b3` stopped too: 54.95 % and 13.48 % of the
measured writes did not commit. The CPU of the nodes was normal in the minute before both stops (53 to 80 %),
and nobody was logged in to a node. In that minute before the first stop the memory of the nodes was only 28 to
59 % full, so a full memory is not needed for a stop. The watchdog's short check every five minutes came 42 to
251 s before the stops of the campaign, at no fixed distance.

**What was done.** Nothing was changed. The plan repeats a run that is not `complete` once, at the end
of its block. In block 1 the repeat (06:39:04) is complete and valid, with a p99 of 2.9 s. The failed
first attempts are kept in `failed-attempts/`.

**For the thesis.** 7276 writes/s is at the edge of what EPaxos holds: with the final client it held in
2 of 8 attempts, and in 1 of 6 in the campaign. Chapter 6 gives the number
of attempts beside the results of this cell, because the repeats alone would hide the stops. The cell needs 6 valid runs of 8. After block 3 it has 1, so each
of the five rows that are left must succeed. If it ends with fewer, it is
reported with the runs it has, as the frozen predictions say, and no runs are added.

## Event 2. Node 2 out of memory after a Paxos leader kill (27 Dec, 07:41)

**What happened.** In `paxos-n3-lk-r12-b2` the load ended at 07:40:09. At 07:40:55 node 2 had 0.2 GB of
memory left, from 07:41 it answered no login and no scrape, and the watchdog raised an alarm at 07:44:25.
At 07:45:04 Linux ended the Paxi process, and the node was normal again.

**Cause.** After the leader is killed, the two surviving Paxi servers try to reach it in an endless loop.
Their memory grows until it is full (C6 in `docs/PILOT_CHANGES.md`), and each writes more than 20 million
times the same line, `transport.go: EOF`. Block 1 had the same end, 51 s after its load
(04:50:06), but there the node stayed reachable.

**Effect on the data.** None on the measurement: the memory filled up after the load had ended, and the
run is valid (12 checks passed, 0 failed). The harness could not save the log of `thesis-paxi2` within
its limit of 5 minutes. What was left of that log is in
`campaign-extra/paxos-n3-lk-r12-b2-thesis-paxi2-without-EOF.log` of the archive: 42,177 lines
"write: broken pipe", and a count of the repeated line.

**A mistake of our own followed from this:** see event 3.

**What was done.** Nothing was changed. One more Paxos leader kill follows, in block 8. If its log is
lost too, it is not saved by hand.

## Event 3. Our own log copy stopped an EPaxos run (27 Dec, 07:47)

**What happened.** The first attempt of `epaxos-n3-r75-b2-1` (5457 writes/s) started at 07:47:32. It
committed its rate for about 14 s and made its last commit in second 18, at 07:47:50. All
654,840 measured writes were lost, and the run is `failed`.

**Cause.** Most likely our own action. To save the log of event 2 by hand, a program that reads the
whole log ran on node 2 from 07:46:17 to 07:47:50, while the plan went on. Node 2 was at 98 to 100 % CPU
from 07:47:00 to 07:47:50; nodes 1 and 3 were at 20 to 39 % when the commits stopped. All other EPaxos runs
at 5457 writes/s up to the end of block 2 are valid (11 of 11, with the repeat of this one). The rule of
the campaign is that nobody logs in to a node while a plan runs. It was broken here.

**Effect on the data.** No valid run was lost. The plan repeated the run at 09:02:42 with nobody on the
nodes: complete and valid, 654,840 measured writes and no error. Its median (0.69 ms) and p99
(628 ms) lie inside those of the six other runs of its kind (0.68 to 0.75 ms, 179 to 659 ms). The failed attempt is kept in
`failed-attempts/` and is not counted as a failure of EPaxos.

**What was done.** No manual login to nodes 1 to 7 until the last run has ended, for any reason. A log
that is lost stays lost.

**For the thesis.** EPaxos did not recover after one of its three servers was short of CPU for some
seconds, although all three servers were up. This is one observation and not an experiment.
