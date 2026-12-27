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

The repeated ladder of the pilot saw the same: at 9095 and 11369 writes/s the last commit came at
seconds 74 and 21, and none followed. (In the first ladder 7276 and 9095 also stopped for a minute or
more, but there the load generator itself was full.) The logs of Paxi are empty, so the exact place in its code is not known.

**What was done.** Nothing was changed. The plan repeats a run that is not `complete` once, at the end
of its block. The repeat (06:39:04) is complete and valid, with a p99 of 2.9 s. The first attempt is
kept in `failed-attempts/`.

**For the thesis.** 7276 writes/s is at the edge of what EPaxos holds. Chapter 6 gives the number of
attempts beside the results of this cell, because the repeats alone would hide the stops. The cell needs
6 valid runs of 8.
