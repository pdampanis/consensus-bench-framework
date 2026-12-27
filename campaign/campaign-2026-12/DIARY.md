# Diary of the campaign

What happened during the 279 runs, block by block. Times are UK time (= UTC); Greek time is 2 h later.
The changes and decisions before the campaign are in `docs/PILOT_CHANGES.md`.

| Block | Runs | Complete and valid | First attempts that failed | Copy on the laptop |
|---|---|---|---|---|
| 1 | 37 | 37 | 1 (event 1) | 27 Dec, 06:50 |

## Event 1. EPaxos stops at 7276 writes/s (27 Dec, 06:05)

**What happened.** The first attempt of `epaxos-n3-r100-b1` started at 06:02:55. It committed its full
rate, with dips to about 4000 writes/s, until second 155. From second 156 to the end no write
committed: 21.7 % of the measured writes were lost, and the run is `failed`.

**Cause.** The stop is in EPaxos (Paxi) and not in the load generator or in the hardware of the nodes:

- the CPU of the three nodes fell from 56, 72 and 57 % to 7, 10 and 7 % within 40 s;
- no container stopped, no node ran out of memory (highest use 85 %), and the clocks were in step;
- the load generator used 34 % of its CPU at most, and the window was 82 % full at most.

It is not the first time. With the larger load generator EPaxos has now run five times at 7276
writes/s on AWS:

| Start (UK) | Run | Result | Peak CPU of the load generator |
|---|---|---|---|
| 26 Dec, 18:59 | acceptance test 1 (old client) | stops at second 163 | 73 % (over its limit of 70 %) |
| 26 Dec, 19:23 | acceptance test 2 | stops at second 170 | 36 % |
| 26 Dec, 23:04 | repeated ladder of the pilot | holds | 27 % |
| 27 Dec, 06:02 | campaign, block 1 | stops at second 156 | 34 % |
| 27 Dec, 06:39 | campaign, block 1, repeat | holds | 28 % |

In the repeated ladder of the pilot 9095 and 11369 writes/s stopped for good at seconds 75 and 22.
The logs of Paxi are empty, so the exact place in its code is not known.

**What was done.** Nothing was changed. The plan repeats a run that is not `complete` once, at the end
of its block. The repeat (06:39:04) is complete and valid, with a p99 of 2.9 s. The first attempt is
kept in `failed-attempts/`.

**For the thesis.** 7276 writes/s is at the edge of what EPaxos holds: with the final client it held in
2 of 4 attempts. Chapter 6 gives the number of attempts beside the results of this cell, because the
repeats alone would hide the stops. The cell needs 6 valid runs of 8. If it ends with fewer, it is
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

**A disturbance of our own.** Saving that log kept one CPU-bound reader on node 2 until 07:47:50, which
is 18 s into the 60 s warm-up of the next run, `epaxos-n3-r75-b2-1`. The warm-up is not measured. The
analysis compares this run with the other runs of its cell.

**What was done.** Nothing was changed. One more Paxos leader kill follows, in block 8. If its log is
lost too, it is not saved by hand.
