# Diary of the campaign

What happened during the 279 runs, block by block. Times are UK time (= UTC); Greek time is 2 h later.
The changes and decisions before the campaign are in `docs/PILOT_CHANGES.md`.

| Block | Runs | Complete and valid | First attempts that failed | Copy on the laptop |
|---|---|---|---|---|
| 1 | 37 | 37 | 1 (event 1) | 27 Dec, 06:50 |
| 2 | 34 | 33 (`epaxos-n3-r100-b2` failed both attempts) | 2 (event 1, event 3) | 27 Dec, 09:13 |
| 3 | 35 | 34 (`epaxos-n3-r100-b3` failed both attempts) | 1 (event 1) | 27 Dec, 11:26 |
| 4 | 36 | 35 (`epaxos-n3-r100-b4` failed both attempts) | 1 (event 1) | 27 Dec, 13:49 |
| 5 | 33 | 32 (`epaxos-n3-r100-b5` failed both attempts) | 1 (event 1) | 27 Dec, 15:58 |
| 6 | 37 | 37 | 0 | 27 Dec, 18:16 |
| 7 | 32 | 30 (`epaxos-n3-r100-b7` failed both attempts; `etcd-n7-r100-b7`, event 7) | 1 (event 1) | with block 8 |
| 8 | 35 | 33 (`epaxos-n3-r100-b8` failed both attempts; `etcd-n5-r100-b8`, event 7) | 1 (event 1) | 27 Dec, 22:41 |

**The end.** The last run ended at 22:36 on 27 December. All 279 runs of the plan ran, 271 are valid. Every cell of the plan has at
least 7 valid runs of 8 (or all of its 16, 30, 40 or 48), except EPaxos at 7276 writes/s with 2 of 8. The kills are complete: etcd 30 of 30,
CometBFT 30 of 30, Paxos 3 of 3. Blocks 7 and 8 were copied together after the last run, so no copy overlapped their runs.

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

It is not the first time. With the larger load generator EPaxos ran eighteen times at 7276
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
| 27 Dec, 12:37 | campaign, block 4 | stops at second 140 | 35 % |
| 27 Dec, 13:38 | campaign, block 4, repeat | stops at second 140 | 37 % |
| 27 Dec, 14:24 | campaign, block 5 | stops at second 160 | 29 % |
| 27 Dec, 15:46 | campaign, block 5, repeat | stops at second 173 | 26 % |
| 27 Dec, 16:34 | campaign, block 6 | holds | 26 % |
| 27 Dec, 18:30 | campaign, block 7 | stops at second 165 | 29 % |
| 27 Dec, 20:09 | campaign, block 7, repeat | stops at second 162 | 30 % |
| 27 Dec, 22:25 | campaign, block 8 | stops at second 123 | 35 % |
| 27 Dec, 22:32 | campaign, block 8, repeat | stops at second 153 | 35 % |

In the repeated ladder of the pilot 9095 and 11369 writes/s stopped for good at seconds 75 and 22.
The exact place in the code of Paxi is not known. *Corrected on 27 Dec, 18:54: this line first said that the logs of Paxi
are empty. Only the output of `docker logs` is empty. Paxi writes a log file inside its container, and the file is deleted
with the container; see event 5.*

*For "nobody was logged in" below: no person and no copy. The watch program itself connects to every server about every five
minutes for a second, to read its free disk space. It did so in the whole campaign, in all runs alike.*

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

**Block 4 (12:39 and 13:40).** Both attempts of `epaxos-n3-r100-b4` stopped: 34.87 % and 34.97 % of the
measured writes did not commit. In the minute before both stops the CPU of the nodes was 48 to 75 %, and
their memory was 38 to 74 % full. Nobody was logged in to a node.

**Block 5 (14:27 and 15:49).** Both attempts of `epaxos-n3-r100-b5` stopped: 18.04 % and 8.35 % of the
measured writes did not commit. In the minute before both stops the CPU of the nodes was 53 to 78 %, and
their memory was 47 to 85 % full. Nobody was logged in to a node.

**Block 6 (16:34).** The first attempt of `epaxos-n3-r100-b6` held: every measured write committed, with a p99 of 2.7 s.
The memory of node 2 was 93 % full at the end, so an almost full memory alone does not cause a stop.

**Blocks 7 and 8.** All four attempts stopped: 14.80, 16.98, 49.02 and 24.38 % of the measured writes did not commit. The highest
memory use of a node was 82 to 87 %.

**A pattern before the stops.** In the eleven campaign runs at 7276 writes/s of blocks 1 to 6, also in the two that held, the
committed rate dips again and again. The time between two dips grows from about 4 s to about 14 s: it is always
about a tenth of the time since the start of the load. The dips grow from 1 s to 5 to 7 s. Each stop begins in or
right after such a dip: the rate falls and does not come back. The runs at 5457 writes/s have the same dips with the same
rule, but shorter, and they recover from each one. This is where their high p99 comes from: 35 to 877 ms without
conflicts (22 runs, 16 of them above 300 ms) and 106 to 1001 ms with 50 % conflicts (15 runs), blocks 1 to 6.
Runs of Paxos at 9095 writes/s, in the same program, do not show the pattern.
A likely cause is the memory cleaning (garbage collection) of Go, the language of Paxi: it runs again each
time the memory has grown by a fixed share, so the time between two runs grows with the memory. This is not proven. A
test after the last run can show it (the same load with the trace of the garbage collector on).

**What was done.** Nothing was changed. The plan repeats a run that is not `complete` once, at the end
of its block. In block 1 the repeat (06:39:04) is complete and valid, with a p99 of 2.9 s. The failed
first attempts are kept in `failed-attempts/`.

**For the thesis.** 7276 writes/s is at the edge of what EPaxos holds: with the final client it held in
3 of 17 attempts, and in 2 of 15 in the campaign. Chapter 6 gives the number of attempts beside the results
of this cell, because the repeats alone would hide the stops. The cell needs 6 valid runs of 8 and has
2: **the cell ends below its minimum.** It is reported with the
runs it has, as the frozen predictions say, and no runs are added.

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

**Block 8 (21:04).** The same again after `paxos-n3-lk-r12-b8`, for longer. The load ended at 21:02:55, node 2 had 0.14 GB of memory left
at 21:04:00, answered no scrape from 21:05:00, and was normal again at 21:12:15, after Linux had ended the process. The run is valid.
The logs of nodes 2 and 3 are lost and were not saved by hand. The next run, `epaxos-n3-r75-b8-1`, started at 21:11:41 while node 2
was still slow. It is valid, and its median (0.69 ms) and p99 (592 ms) lie inside those of its kind. **In all three Paxos kills no
write committed after the kill.**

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

## Event 4. One etcd election took six refused rounds (27 Dec, 13:10)

**What happened.** In `etcd-n3-lk-r50-b4-3` the leader (node 3) was killed at 13:10:57. The first write after
the kill committed 9.48 s later. The 15 other kills of blocks 1 to 4 took 0.93 to 2.08 s.

**Cause.** The rule of Raft that only a server with an up-to-date log can win an election. When the leader
stopped, the log of node 1 ended at entry 1,706,382 and the log of node 2 at entry 1,706,391. Node 1 asked for votes
first, and node 2 refused, because the log of node 1 was 9 entries shorter. This happened six times, in terms 3 to 8
(13:10:58 to 13:11:04). Each request carries a higher term and makes node 2 a follower again, so node 2 did not start
its own election. At 13:11:05 node 2 did, in term 9, and won at once. The logs of all 16 kills agree:

| Refused votes | Trials | Time to the first commit |
|---|---|---|
| 0 | 13 | 0.93 to 1.72 s |
| 1 | 2 | 1.95 and 2.08 s |
| 6 | 1 | 9.48 s |

**Effect on the data.** None: the run is valid and counts. It is the behaviour that the experiment measures.
The median of the 16 trials is 1.31 s, inside the predicted 0.5 to 3 s.

**Block 6 (17:58).** It happened again, shorter: in `etcd-n3-lk-r50-b6-4` node 1 refused node 2 three times, because the log of
node 2 was 5 entries shorter (1,706,406 against 1,706,411). The first write committed after 5.50 s. The logs of all 23 kills of
blocks 1 to 6 give two different causes of a refused vote:

| Refused votes | Trials | Time to the first commit | Cause |
|---|---|---|---|
| 0 | 18 | 0.93 to 1.72 s | |
| 1 | 3 | 1.95 to 2.08 s | both servers asked at the same time and had voted for themselves; their logs were equal |
| 3 and 6 | 2 | 5.50 and 9.48 s | the server that asked had the shorter log |

The median of the 23 trials is 1.30 s.

**All 30 kills (blocks 1 to 8).** The median is 1.33 s, the shortest 0.93 s, the longest 9.48 s. (The thesis says 1.32 s: it takes the 15th of the
30 values, and this diary the mean of the 15th and the 16th.) The refused votes explain every slow trial:

| Refused votes | Trials | Time to the first commit | Cause |
|---|---|---|---|
| 0 | 21 | 0.93 to 1.72 s | |
| 1 | 4 | 1.95 to 2.08 s | both servers asked at the same time and had voted for themselves; their logs were equal |
| 1 | 1 (`b7-4`) | 2.29 s | the server that asked had the shorter log, by 2 entries |
| 2 | 2 (`b7-3`, `b8-1`) | 3.85 and 4.17 s | the shorter log, by 10 and 3 entries |
| 3 | 1 (`b6-4`) | 5.50 s | the shorter log, by 5 entries |
| 6 | 1 (`b4-3`) | 9.48 s | the shorter log, by 9 entries |

**What was done.** Nothing was changed.

**For the thesis.** Give the longest time beside the median, with this cause. The source of etcd
3.4.30 confirms it (read on 27 Dec, tag `v3.4.30`): a vote request with a higher term makes the receiver a follower and
restarts its election timer before it decides on the vote (`raft/raft.go`, lines 843 to 872 and 610 to 619), and `pre-vote`
is off by default (`embed/config.go`, line 444). One exception: a server that heard from a leader less than one
election timeout ago ignores the request.

## Event 5. Paxi writes a debug log of every message (found 27 Dec, 18:40)

**What was found.** A review of the metrics saw that the Paxi servers write a lot to their disks, although they keep their
data in memory. The start command does not set `-log_level`, and the default of Paxi is DEBUG. So each server writes every
message to `/paxi-server.<id>.log` in its container, with the 1 KB value as hexadecimal text. It was so in the pilot and in
all runs of the campaign.

| Run (blocks 1 to 6) | Written to the disk per 1 KB write | In total |
|---|---|---|
| Paxos, leader, 9095 writes/s | 11.0 KB | 100 MB/s |
| Paxos, each follower, 9095 writes/s | 0.1 KB | 1 MB/s |
| EPaxos, each server, 7276 writes/s | 6.5 to 6.6 KB | 48 MB/s |

**Effect on Paxos.** The local disk of a server sustains about 113 MB/s. At 11.0 KB for each write this is about 10,250
writes/s, between the last step that held in the pilot (9095) and the first that failed (11369). In all three pilot runs at
11369 the disk of the leader stayed at 113 MB/s, the data that waited for the disk grew, and the rate fell after 69 to 71
seconds. So 9095 writes/s is the limit of Paxos **with this log on these servers**. The limit without the log is not known.

**Effect on EPaxos.** No link between the log and the dips was found: the disk is about 7 % busy, and the disk and memory
values in the dips are like those at random moments. The log also costs CPU time. How much on these servers is not measured.

**Effect on etcd and CometBFT.** None from this log: they do not use Paxi. But etcd with three nodes reaches the same limit
of the disk with its own data: at 21316 and 28422 writes/s its leader writes about 112 MB/s.

**Effect on the data.** The runs are valid and alike: every run of Paxos and EPaxos had the same log.

**What was done.** Nothing was changed: blocks 7 and 8 run with the same command as blocks 1 to 6.

**For the thesis.** Say that Paxi ran with its default log level. "In memory" is true for its data, not for its disk use.
The maximum rate of Paxos is a value for this setup. The comparisons of Paxos with etcd and with EPaxos include the cost of
the log.

## Event 6. The automatic copy ran during measured runs (found 27 Dec, 18:32)

**What was found.** After each block the watch program copied the data to the laptop while the next run was measured. Seven
valid runs of blocks 1 to 6 overlap a copy. Six of them look like the other runs of their cell. The seventh,
`etcd-n7-r100-b4`, is different: its median is 6.4 ms (other blocks 3.4 to 3.7 ms), and 1 % of its writes left the load
generator 3 ms late or more (all other valid runs: 0.3 ms or less).

**Cause.** Not proven. The copy ran in seconds 12 to 122 of that run. But its leader also made half the usual number of disk
syncs per second after the copy had ended, so the copy alone does not explain the run.

**Effect on the data.** All seven runs passed every check and stay in the data.

**What was done.** No copy between blocks 7 and 8: everything is copied after the last run. Only the watch program on the
laptop was changed.

**For the thesis.** Name this run where E3 shows the single runs of etcd with seven nodes.

## Event 7. Two etcd runs reached the limit of open requests (27 Dec, 19:54 and 22:20)

**What happened.** `etcd-n7-r100-b7` and `etcd-n5-r100-b8` committed their full rate with no error, but at one moment as many requests
were open as the window allows (1442 and 1983). A run that reaches its window is not valid (check `window_headroom`). At 28422 writes/s a
pause of 51 and 70 ms is enough. The samples of every 5 s show the full window once in each run, at seconds 180 and 155, and after the warm-up at most 993
and 790 open requests at all others.

**Cause.** Not found. The time of the disk flushes shows nothing at these moments.

**Effect on the data.** Both cells have 7 valid runs of 8, more than the 6 they need. A complete run is not repeated.

## Observation 1. The median of etcd at 28422 writes/s has two levels (noted after block 5, continued after block 6)

**What was seen.** At the 100 % level with three nodes the median latency was 5.4 to 5.6 ms in blocks 1 to 4 and
3.2 ms in block 5. Prometheus shows the leader of each run: node 1 in blocks 1 to 4, node 2 in block 5. With
five nodes (leaders 5, 2, 2, 2, 3) the median was 3.3 to 4.0 ms. With seven nodes it was 3.4 to 3.7 ms (leaders 6, 4, 3
and 3) and once 6.4 ms (block 4, leader node 2). At 21316 writes/s it stayed at 2.0 to 2.1 ms with each leader.
The CPU of the leader was 87 to 93 % in all fifteen runs at the full rate.

**Block 6.** Three nodes: 3.1 ms, with node 2 as the leader, as in block 5. Five nodes: 3.3 ms (leader node 4). Seven nodes:
3.5 ms (leader node 1).

**Blocks 7 and 8.** Three nodes: 4.9 ms (leader node 1) and 3.1 ms (node 2). Five nodes: 3.3 ms (node 3) and 3.6 ms (node 2). Seven nodes:
5.2 ms (node 2) and 3.5 ms (node 1). So with three nodes the runs led by node 1 were slow (4.9 to 5.6 ms, 5 runs) and those led by node 2 fast
(3.1 to 3.2 ms, 3 runs). With seven nodes the two runs led by node 2 were slow (6.4 and 5.2 ms) and the six others fast (3.4 to 3.7 ms).

**What it means.** Not explained yet. For a given cluster size the level goes with the place of the leader, but node 1 is slow with three nodes
and fast with seven, and node 2 the other way round, so it is not simply a slower server. All 24 runs held their rate; two are not valid (event 7).

**For the thesis.** The comparison of the cluster sizes at the full rate (E3) must show the single runs beside
the median, because the level of a run can weigh more than the size of the cluster. Nothing was changed.

## Tests after the campaign (27 Dec 22:43 to 28 Dec 06:27 UTC, same servers)

These tests are not campaign data. No campaign value was changed. Tests 1 to 3 were decided after
the campaign data was seen. The comparison with the native tools (G3) and the test of the sleep states were planned before the campaign (D64).
The rules for reading the runs without the log were written before the first of them, and G3 keeps its band of 15 %. For the garbage collections
only the question was written down before the runs; the limits (95 % of the rate, 0.5 s) were chosen while reading the data. (Corrected 28 Dec.)

**1. Paxos and EPaxos without Paxi's debug log.** Paxi writes one debug line or more for each write (event 5). First 9 runs, then all 80 runs of E4 again,
with the same keys, order, rate (5457 writes/s), windows and program; only `-log_level info` was added. 80 of 80 runs are valid.

| Median of 20 runs, ms | EPaxos | Paxos | EPaxos in the campaign, with the log | Paxos in the campaign, with the log |
|---|---|---|---|---|
| no conflicts, p50 | 0.578 | 0.495 | 0.729 | 0.536 |
| no conflicts, p99 | 1.74 | 0.89 | 499 | 2.18 |
| 50 % conflicts, p50 | 0.569 | 0.509 | 0.793 | 0.539 |
| 50 % conflicts, p99 | 2.29 | 0.89 | 731 | 2.51 |

The order is the same with and without the log: EPaxos is slower in all four. The size of the difference in the tail belongs to the log.

**2. The highest rate without the log**, one run per step: Paxos held 9095, 11369, 14211, 17764, 22205 and 27756 writes/s and failed at 34695.
With the log its limit was 9095. EPaxos held 7276, 9095 and 11369 (the last two with a p99 of 0.8 and 1.2 s) and failed at 14211.
In the four failed steps the writes stopped first (Paxos after 2 to 3 s, EPaxos after 84 and 29 s); 40 to 59 s later the kernel killed the servers
because their memory was full. So the full memory is not the cause of the stop. The cause is not known.

**3. Why EPaxos pauses.** Two campaign rows, with the log and with one line for each garbage collection of the Go runtime. Each second with less than
95 % of the offered writes lies inside a collection of node 2 that lasted longer than 0.5 s: 31 of 31 seconds at 7276 writes/s (before the run
stopped for good), 5 of 5 at 5457. The first attempt at 7276, which also stopped for good, has 32 of 34.
These collections cover 38 % and 27 % of the time from second 60 on (first attempt: 37 %). With nodes 1 and 3 there is no such match. The heap grew to 4.5 GB and one collection took up to 5.5 s.
This is a coincidence in time, not a test with the collector switched off. Why node 2 is the slow one is not known.

**4. The harness against the systems' own tools, at the campaign's rates.**

| System | Writes/s | Harness, median ms | Own tool, median ms | Ratio |
|---|---|---|---|---|
| etcd | 7105 | 0.963 | 0.918 | 1.05 |
| etcd | 21316 | 2.119 | 1.861 | 1.14 |
| etcd | 28422 | 3.183 | 3.119 | 1.02 |
| Paxos | 2274 | 0.639 | 0.370 | 1.73 |
| Paxos | 6821 | 0.488 | 0.376 | 1.30 |
| Paxos | 9095 | 0.495 | 0.376 | 1.32 |

etcd is inside the limit of 15 %. Paxos is not: 0.11 to 0.27 ms more. The harness counts from the planned time of a write, which explains about 0.06 ms.
The sleep states of the load machine explain a part (0.04 to 0.10 ms with them off). The rest is not explained.

**End.** All data was copied and compared file by file with the servers, and reviewed. The servers were deleted on 28 Dec at 06:54 UTC; a check of the account found nothing left.

## After the reviews of 28 Dec
Two independent reviews computed the values again and opened every source. All 12 outcomes stayed. Facts that they added:
- **CometBFT, step 931 with four validators (pilot).** The full queue was not the first event. A proposal missed the propose timeout at
  second 22, its block came 7.2 s after the one before, and `mempool is full` came first at second 38. One late block in one run decides H-BFT-2.
- **CometBFT, equal rate.** At 745 writes/s the one run of the pilot with seven validators has a median of 1,149 ms, below all nine runs with
  four (1,244 to 1,323 ms). The rise of the median in E3 comes with the higher rate.
- **E2.** With the flush, the disk of the leader writes 113 MB/s, its limit. The share of 79 % holds at this load only.
- **E5, CometBFT.** By the logs of the validators the longest pause is 6.07 to 6.24 s in all 30 trials.
- **Paxos.** By rule 6 of `docs/PILOT_CHANGES.md` C3, its highest rate is a lower bound. Chapter 6 says so now.
- **Tests.** The full suite ran again on the code of the campaign, 28 Dec, 10:04 UTC: 551 tests, no failure.
