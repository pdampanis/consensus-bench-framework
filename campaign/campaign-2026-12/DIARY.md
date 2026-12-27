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
