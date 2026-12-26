package gr.thesis.bench.core;

import gr.thesis.bench.driver.ConsensusDriver;
import gr.thesis.bench.driver.OpFailure;
import gr.thesis.bench.driver.WriteOutcome;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

/**
 * Unified load generator: open-loop arrival schedule with a bounded
 * in-flight window, driven identically for every ConsensusDriver.
 *
 * Two modes, matching what the papers actually do:
 *  - targetRatePerSec > 0: open-loop at a fixed rate (the HotStuff paper's
 *    method: "varying the operation request rate until the system
 *    saturated"). Latency is recorded against the INTENDED send time,
 *    which corrects coordinated omission: if the system stalls during a
 *    leader election, the queueing delay is charged to the operations
 *    scheduled during the stall instead of silently not being sampled.
 *  - targetRatePerSec <= 0: saturation mode - submit as fast as the
 *    in-flight window allows (closed-loop with high concurrency), used to
 *    find max throughput as in Paxi ("increasing the concurrency level
 *    until the system is saturated").
 *
 * Throughput is counted per completed-second bucket (real per-second
 * series for every system - no more synthetic flat lines). Warmup-period
 * samples are recorded but flagged, so the results writer can discard
 * them exactly as analyse.py expects (t_off >= warmupSecs).
 */
public final class WorkloadEngine {

    private static final Logger log = LoggerFactory.getLogger(WorkloadEngine.class);

    /**
     * @param conflictRatio D7 knob — fraction of ops routed to the designated
     *        conflict key (id 0, exclusive to conflict traffic). 0 disables.
     * @param keySeed seed of the key sequence: op i's key is a pure function
     *        of (keySeed, i, conflictRatio) ({@link #keyFor}), so two runs with
     *        the same seed issue the same keys, op for op
     */
    public record Config(int durationSecs,
                         int warmupSecs,
                         long targetRatePerSec,
                         int maxInFlight,
                         int valueSizeBytes,
                         double conflictRatio,
                         long keySeed) {
        public Config {
            // Fail closed at construction: an out-of-range or NaN ratio would
            // silently skew every number derived from the run. The negated
            // form (!(x >= 0 && x <= 1)) rejects NaN too.
            if (!(conflictRatio >= 0.0 && conflictRatio <= 1.0)) {
                throw new IllegalArgumentException(
                        "conflictRatio must be in [0,1], got " + conflictRatio);
            }
            // A window of 0 has no permit: the first op would wait forever (CR-14).
            if (maxInFlight < 1) {
                throw new IllegalArgumentException(
                        "maxInFlight (--window) must be at least 1, got " + maxInFlight);
            }
            if (keySeed < 0 || keySeed > MAX_KEY_SEED) {
                throw new IllegalArgumentException(
                        "keySeed must be in [0, 2^53 - 1], got " + keySeed);
            }
        }

        /** The default key seed ({@link #DEFAULT_KEY_SEED}). */
        public Config(int durationSecs, int warmupSecs, long targetRatePerSec, int maxInFlight,
                      int valueSizeBytes, double conflictRatio) {
            this(durationSecs, warmupSecs, targetRatePerSec, maxInFlight, valueSizeBytes,
                    conflictRatio, DEFAULT_KEY_SEED);
        }
    }

    /** The key seed of a run that names none (local-run and endpoint-run
     *  without --key-seed, remote-run and campaign-run outside a plan). */
    public static final long DEFAULT_KEY_SEED = 0;

    /** The largest key seed, 2^53 - 1: the manifest writes the seed as a JSON
     *  number, and every JSON reader (jq, JavaScript) holds it exactly up to here. */
    public static final long MAX_KEY_SEED = (1L << 53) - 1;

    /** The one bound on every op (R3), the 5 s of the ConsensusDriver
     *  contract. The engine applies it, so every system gets the same one;
     *  the drivers keep their own 5 s as a backstop. */
    public static final long OP_BOUND_MILLIS = 5_000;

    /** How long after the end a planned slot that woke late may still be
     *  sent: 10 ms. It covers the park overshoot (p50 ~80 us, a few % above
     *  240 us, measured 18 Dec on the laptop and the fake loadgen). A slot
     *  later than this is a load generator behind its own schedule (CPU, GC,
     *  steal): UNSENT, so D22's 0-unsent rule rejects the step (review B-R8 H1). */
    static final long END_GRACE_NANOS = 10_000_000L;

    /** How the open-loop schedule waits for a slot: {@link
     *  java.util.concurrent.locks.LockSupport#parkNanos(long)} in a run. A
     *  test injects one that wakes late, like the park overshoot of a loaded
     *  machine. */
    interface Parker {
        void parkNanos(long nanos);
    }

    private final ConsensusDriver driver;
    private final Config cfg;
    private final long boundMillis;
    private final Parker parker;
    private final LatencyRecorder recorder;
    private final EventLog events; // null = event recording off (baseline runs)
    private final AtomicLongArray perSecondCommits;
    private final AtomicLongArray perSecondRejected;
    private final AtomicLongArray perSecondIndeterminate;
    private final AtomicLongArray perSecondDueCommits;   // by due second (D46)
    // One counter per outcome class (R1); every issued op ends in exactly one.
    private final LongAdder committed = new LongAdder();
    private final LongAdder rejected = new LongAdder();
    private final LongAdder indeterminate = new LongAdder();
    /** Issued operations, for the M5.3 self-metrics. A LongAdder increment on
     *  the issue path costs a couple of nanoseconds against an operation that
     *  takes microseconds-to-milliseconds over a network — the same trade the
     *  error counter beside it already makes, and the alternative (deriving
     *  it) cannot see the warmup window the histogram excludes. */
    private final LongAdder submitted = new LongAdder();
    // First failure's cause — an error COUNT alone is undebuggable (learned
    // from a 551-error run that gave zero clue). One CAS attempt per error,
    // error path only; the success hot path is untouched.
    private final java.util.concurrent.atomic.AtomicReference<Throwable> firstError =
            new java.util.concurrent.atomic.AtomicReference<>();
    // R6: the first cause of each failure class, not only of the first failure.
    private final java.util.concurrent.atomic.AtomicReference<Throwable> firstRejected =
            new java.util.concurrent.atomic.AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicReference<Throwable> firstIndeterminate =
            new java.util.concurrent.atomic.AtomicReference<>();
    private volatile long startNanos;
    /** The live window, published for the M5.3 self-metrics gauge. Read by
     *  the scrape thread only; the per-op path never touches this reference,
     *  so instrumenting the instrument costs the measurement nothing. */
    private volatile Semaphore inFlightWindow;

    public WorkloadEngine(ConsensusDriver driver, Config cfg, LatencyRecorder recorder) {
        this(driver, cfg, recorder, null);
    }

    /** Fault-run variant: completions are additionally timestamped into
     *  {@code events} (P1.4) so failover gaps resolve sub-second. */
    public WorkloadEngine(ConsensusDriver driver, Config cfg, LatencyRecorder recorder,
                          EventLog events) {
        this(driver, cfg, recorder, events, OP_BOUND_MILLIS);
    }

    /** Tests shorten the bound so a run that waits on it stays short. */
    WorkloadEngine(ConsensusDriver driver, Config cfg, LatencyRecorder recorder,
                   EventLog events, long boundMillis) {
        this(driver, cfg, recorder, events, boundMillis,
                java.util.concurrent.locks.LockSupport::parkNanos);
    }

    /** Tests also inject the {@link Parker}, to wake the schedule late. */
    WorkloadEngine(ConsensusDriver driver, Config cfg, LatencyRecorder recorder,
                   EventLog events, long boundMillis, Parker parker) {
        this.driver = driver;
        this.cfg = cfg;
        this.boundMillis = boundMillis;
        this.parker = parker;
        this.recorder = recorder;
        this.events = events;
        // Capacity must strictly EXCEED duration + grace + the per-op bound
        // (R3): an op sent up to END_GRACE after the end, plus timeout-callback
        // slop, can complete in second duration+bound, and a commit the drain
        // barrier waited for must never vanish from the buckets (F23).
        // 5 s + 10 ms -> +7.
        final int buckets = cfg.durationSecs()
                + (int) Math.ceil((boundMillis + END_GRACE_NANOS / 1_000_000.0) / 1_000.0) + 1;
        this.perSecondCommits = new AtomicLongArray(buckets);
        this.perSecondRejected = new AtomicLongArray(buckets);
        this.perSecondIndeterminate = new AtomicLongArray(buckets);
        this.perSecondDueCommits = new AtomicLongArray(buckets);
    }

    public Result run() throws Exception {
        final boolean openLoop = cfg.targetRatePerSec() > 0;
        // Open loop: exactly rate x duration slots; slot i is due at
        // start + slotOffsetNanos(i). i x 1e9 must fit a long for every slot,
        // or the slot times would wrap: refused before anything connects.
        long planned = 0L;
        if (openLoop) {
            try {
                planned = Math.multiplyExact((long) cfg.durationSecs(), cfg.targetRatePerSec());
                Math.multiplyExact(planned, 1_000_000_000L);
            } catch (ArithmeticException e) {
                throw new IllegalArgumentException("the schedule does not fit ns arithmetic: "
                        + cfg.targetRatePerSec() + " ops/s x " + cfg.durationSecs()
                        + " s x 1e9 overflows a long", e);
            }
        }
        final long plannedSlots = planned;
        log.debug("phase: connect ({} driver)", driver.system());
        driver.connect();
        final Semaphore inFlight = new Semaphore(cfg.maxInFlight());
        this.inFlightWindow = inFlight;
        final byte[] value = new byte[cfg.valueSizeBytes()];
        final long endNanos;
        startNanos = System.nanoTime();
        endNanos = startNanos + cfg.durationSecs() * 1_000_000_000L;
        if (events != null) events.start(startNanos); // one clock domain for events + fault mark

        final long boundNanos = TimeUnit.MILLISECONDS.toNanos(boundMillis);
        final long warmupNanos = cfg.warmupSecs() * 1_000_000_000L;

        log.debug("phase: warmup start (mode={}, duration={}s, warmup={}s, window={})",
                openLoop ? cfg.targetRatePerSec() + " ops/s open-loop" : "saturation",
                cfg.durationSecs(), cfg.warmupSecs(), cfg.maxInFlight());
        final Thread reporter = startDebugReporter();

        // Ops issued so far. Open loop: also the slot index, so the loop runs
        // by slot, not by wall time. Op i gets keyFor(seed, i, c).
        long opIndex = 0;

        try {
            while (openLoop ? opIndex < plannedSlots : System.nanoTime() < endNanos) {
                final long slotNanos = openLoop
                        ? startNanos + slotOffsetNanos(opIndex, cfg.targetRatePerSec()) : 0L;
                if (openLoop) {
                    // Open loop: wait until the schedule says this op departs.
                    // Park again after an early return (a spurious wakeup, a
                    // stale permit): an op never goes before its slot (B-R8 L1).
                    long now;
                    while ((now = System.nanoTime()) < slotNanos) {
                        parker.parkNanos(slotNanos - now);
                    }
                }
                boolean waited = false;
                if (!inFlight.tryAcquire()) {             // bounded window
                    // Full: the schedule waits on the client, not the SUT.
                    // A wait after a fault mark censors the failover (F7, R8).
                    final long waitFrom = System.nanoTime();
                    inFlight.acquire();
                    if (events != null) events.windowWait(waitFrom, System.nanoTime());
                    waited = true;
                }
                final long sinceEnd = System.nanoTime() - endNanos;
                if (sinceEnd >= 0 && (waited || !openLoop || sinceEnd > END_GRACE_NANOS)) {
                    // The run ended while this op waited for a permit, or the
                    // loop is more than END_GRACE behind its schedule: it and
                    // every later slot are the backlog (M4), counted below,
                    // never sent late. A planned slot that only woke late by
                    // the park overshoot (within END_GRACE) is sent, and
                    // charged from its intended time.
                    inFlight.release();
                    break;
                }
                submitted.increment();
                final long intended = openLoop ? slotNanos : System.nanoTime();
                final int key = keyFor(cfg.keySeed(), opIndex++, cfg.conflictRatio());
                final long issued = System.nanoTime();

                // R3: the engine bounds every stage itself, so every system
                // gets the same bound. orTimeout fails the stage, not the
                // call: the SUT may still commit the op, so it is INDETERMINATE.
                driver.write(key, value).toCompletableFuture()
                        .orTimeout(boundMillis, TimeUnit.MILLISECONDS)
                        .whenComplete((v, err) -> {
                    final long completed = System.nanoTime();
                    try {
                        if (events != null) events.append(completed, err == null);
                        final int second = (int) ((completed - startNanos) / 1_000_000_000L);
                        // M6: warm by INTENDED send time, the clock latency is
                        // charged from. By completion time, a stall before the
                        // boundary would push warmup ops into the measurement.
                        // The recorder takes warm as sinceWarmupEnd >= 0.
                        final long sinceWarmupEnd = intended - startNanos - warmupNanos;
                        if (err != null) {
                            firstError.compareAndSet(null, err);
                            if (OpFailure.outcomeOf(err) == WriteOutcome.REJECTED) {
                                rejected.increment();
                                firstRejected.compareAndSet(null, err);
                                countIn(perSecondRejected, second);
                                return;
                            }
                            indeterminate.increment();
                            firstIndeterminate.compareAndSet(null, err);
                            countIn(perSecondIndeterminate, second);
                            // Unanswered for the whole bound, whether our timer
                            // or a driver's equal backstop gave up first: the
                            // op's latency is at least this (R4, censored).
                            if (completed - issued >= boundNanos) {
                                recorder.recordTimedOutAt((completed - intended) / 1_000L, sinceWarmupEnd);
                            }
                            return;
                        }
                        committed.increment();
                        // Coordinated-omission-corrected latency: completion minus
                        // INTENDED start, not minus actual send.
                        final long latencyMicros = (completed - intended) / 1_000L;
                        recorder.recordAt(latencyMicros, sinceWarmupEnd);
                        // The same latency, split at the real send: how much
                        // of it is the client's own schedule (G3).
                        recorder.recordSendAt((issued - intended) / 1_000L,
                                (completed - issued) / 1_000L, sinceWarmupEnd);
                        countIn(perSecondCommits, second);
                        // D46: the same commit in the second its op was DUE,
                        // if it landed within the bound of that time. A
                        // system that commits in blocks then shows no edge,
                        // and a client later than the bound still shows.
                        if (completed - intended <= boundNanos) {
                            countIn(perSecondDueCommits,
                                    (int) ((intended - startNanos) / 1_000_000_000L));
                        }
                    } finally {
                        // Released LAST: the drain barrier in run() acquires every
                        // permit, so releasing after recording guarantees the
                        // Result is complete — no samples lost in a race between
                        // the final callbacks and the snapshot.
                        inFlight.release();
                    }
                });
            }
            log.debug("phase: load end, draining in-flight window");
            // Drain the window before reporting.
            inFlight.acquire(cfg.maxInFlight());
            // …and hand the permits straight back. The barrier's job is done
            // the instant it completes, and HOLDING them would leave
            // availablePermits() at zero — which currentInFlight() reads as a
            // FULL window when in truth nothing is in flight at all. A
            // Prometheus scrape landing on the drain would then record a
            // spurious peak and FAIL window_headroom on a clean run (M5.3).
            inFlight.release(cfg.maxInFlight());
        } finally {
            if (reporter != null) reporter.interrupt();
        }
        // M4: the planned slots the loop never sent (the window was full at
        // the end, or the loop was past END_GRACE) are UNSENT
        // (omitted_by_schedule), not dropped.
        final long unsent = openLoop ? plannedSlots - opIndex : 0;
        var result = new Result(snapshot(perSecondCommits), recorder,
                new Outcomes(committed.sum(), rejected.sum(), indeterminate.sum(), unsent,
                        snapshot(perSecondRejected), snapshot(perSecondIndeterminate),
                        snapshot(perSecondDueCommits),
                        firstRejected.get(), firstIndeterminate.get()),
                events, firstError.get());
        log.debug("phase: run complete ({} committed after warmup, {} errors)",
                recorder.countAfterWarmup(), result.errors());
        if (result.errors() > 0) {
            // Never silent: the count goes in the results, the CAUSE goes in
            // the log — a run report saying "551 errors" with no exception
            // sends whoever reads it on a blind chase.
            log.warn("{} ops failed ({} rejected, {} indeterminate, {} timed out after warmup);"
                            + " first cause: {}", result.errors(), result.outcomes().rejected(),
                    result.outcomes().indeterminate(), recorder.timedOutCountAfterWarmup(),
                    String.valueOf(firstError.get()));
        }
        return result;
    }

    /**
     * Operations in flight right now — {@code window - availablePermits}.
     * Zero before the run starts. This is the input to the window_headroom
     * validity gate: a run whose occupancy sits pinned at the ceiling is
     * reporting window/latency (Little's Law), which is a fact about the
     * CLIENT, not about consensus.
     */
    /** Issued so far — live, for the :9400 endpoint. */
    public long submittedCount() {
        return submitted.sum();
    }

    /** Failed so far (REJECTED + INDETERMINATE) — live, for the :9400 endpoint. */
    public long errorCount() {
        return rejected.sum() + indeterminate.sum();
    }

    public int currentInFlight() {
        Semaphore s = inFlightWindow;
        return s == null ? 0 : cfg.maxInFlight() - s.availablePermits();
    }

    /**
     * Verbose-only companion thread: announces the warmup->measurement
     * boundary and logs each completed second's commit count. It only READS
     * the atomics the completion callbacks write and exists at all only when
     * DEBUG is enabled — the hot per-operation path is untouched either way.
     */
    private Thread startDebugReporter() {
        if (!log.isDebugEnabled()) return null;
        Thread t = new Thread(() -> {
            boolean measuring = false;
            try {
                while (true) {
                    Thread.sleep(1_000);
                    int sec = (int) ((System.nanoTime() - startNanos) / 1_000_000_000L);
                    if (!measuring && sec >= cfg.warmupSecs()) {
                        log.debug("phase: warmup end -> measurement window");
                        measuring = true;
                    }
                    int done = sec - 1; // last fully completed second
                    if (done >= 0 && done < perSecondCommits.length()) {
                        log.debug("t={}s committed={} ops", done, perSecondCommits.get(done));
                    }
                }
            } catch (InterruptedException e) {
                // Engine finished (or failed): normal shutdown of the reporter.
            }
        }, "bench-debug-reporter");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /**
     * The key of op i (i = ops issued before it), over the REUSED keyspace
     * (Paxi Table 3: K = 1000 reused keys), with the D7 conflict knob —
     * exactly Paxi's benchmark model (its `Conflicts` percentage routes ops
     * to a shared portion of the keyspace):
     *
     *   with probability c        -> key 0, the DESIGNATED conflict key
     *   with probability (1 - c)  -> uniform over [1, KEY_SPACE)
     *
     * Key 0 is exclusive to conflict traffic: if uniform traffic could also
     * land on it, the realized conflict fraction would be c + (1-c)/K — a
     * built-in bias of ~0.1% that would matter most exactly at the smallest
     * sweep point (c = 2%). Keeping the hot key out of the uniform range
     * makes the realized fraction equal c in expectation (binomial around c),
     * so the manifest value IS the truth about the workload.
     *
     * The same key sequence for every system: the key is a PURE function of
     * (keySeed, i, c), with no shared RNG, so it does not depend on the
     * thread, the system or the timing. Two runs with the same seed issue
     * the same keys op for op, conflict ops included; only the transport
     * differs. The draws are outputs 2i+1 (the conflict coin) and 2i+2 (the
     * uniform key) of the SplitMix64 stream seeded at keySeed — the
     * generator of java.util.SplittableRandom, computed directly at index i.
     * A non-conflict op's key does not depend on c, and the conflict ops at
     * a smaller c are a subset of those at a larger c. The modulo bias of
     * the uniform key is below 999 / 2^64.
     *
     * Typed int, no per-op allocation. History: a previous version appended
     * the op index, making every key globally unique — zero contention, and
     * this knob could never have fired. The int contract makes that bug
     * inexpressible. A later one drew from an unseeded ThreadLocalRandom:
     * the same key distribution for every system, not the same sequence.
     */
    static int keyFor(long keySeed, long opIndex, double conflictRatio) {
        final long base = keySeed + 2 * opIndex * GOLDEN_GAMMA;   // wraps mod 2^64, as SplitMix64
        final double coin = (mix64(base + GOLDEN_GAMMA) >>> 11) * 0x1.0p-53;   // [0, 1)
        if (coin < conflictRatio) {
            return 0;
        }
        return 1 + (int) Long.remainderUnsigned(mix64(base + 2 * GOLDEN_GAMMA),
                ConsensusDriver.KEY_SPACE - 1);
    }

    /**
     * The key seed of a campaign row: a fixed function of the plan's seed,
     * the block and the row's rep (its replicate index in the block,
     * {@code Plan.Tag#rep}) ONLY, never of the system, size or rate. So in a
     * block the k-th replicates of every system's cells issue the same key
     * sequence, and replicates (another rep or another block) are
     * independent. Mixed, not added: with a seed of planSeed + block x gamma,
     * block b+1 would draw block b's numbers, shifted by one. Shifted to 53
     * bits so the manifest's JSON number is exact.
     */
    public static long keySeedFor(long planSeed, int block, int rep) {
        final long blockSeed = mix64(planSeed + block * GOLDEN_GAMMA);
        return mix64(blockSeed + rep * GOLDEN_GAMMA) >>> 11;
    }

    /** SplitMix64's increment (the odd integer nearest 2^64 / phi). */
    private static final long GOLDEN_GAMMA = 0x9e3779b97f4a7c15L;

    /** SplitMix64's output function (Stafford's Mix13), as in SplittableRandom. */
    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    /** When slot {@code i} is due, in ns after the run's start:
     *  floor(i x 1e9 / rate), exact. Adding a truncated floor(1e9 / rate)
     *  per slot instead drifts early (17.6 us by slot 40499 at 225 ops/s)
     *  and planned one slot more than rate x duration, due a few us before
     *  the end, whenever 1e9 / rate is not an integer. */
    static long slotOffsetNanos(long i, long ratePerSec) {
        return Math.multiplyExact(i, 1_000_000_000L) / ratePerSec;
    }

    /** One more op in its completion second; a second past the array is
     *  dropped (the array is sized so that a bounded op cannot reach it). */
    private static void countIn(AtomicLongArray perSecond, int second) {
        if (second >= 0 && second < perSecond.length()) perSecond.incrementAndGet(second);
    }

    private static long[] snapshot(AtomicLongArray perSecond) {
        long[] out = new long[perSecond.length()];
        for (int i = 0; i < out.length; i++) out[i] = perSecond.get(i);
        return out;
    }

    /** How the scheduled ops ended (R1): each one in exactly one class.
     *  {@code unsent}: planned, but never issued (the window was full at the
     *  end, or the loop was more than END_GRACE behind). The per-second
     *  splits use the commits' completion-second buckets; a first cause is
     *  null while its class is empty (R6). {@code dueCommittedPerSecond}
     *  (D46) counts by the second an op was DUE instead: the ops due in it
     *  that committed within the per-op bound of their due time. */
    public record Outcomes(long committed, long rejected, long indeterminate, long unsent,
                           long[] rejectedPerSecond, long[] indeterminatePerSecond,
                           long[] dueCommittedPerSecond,
                           Throwable firstRejected, Throwable firstIndeterminate) {
        /** Without the due-second split (D46) — keeps existing callers/tests. */
        public Outcomes(long committed, long rejected, long indeterminate, long unsent,
                        long[] rejectedPerSecond, long[] indeterminatePerSecond,
                        Throwable firstRejected, Throwable firstIndeterminate) {
            this(committed, rejected, indeterminate, unsent, rejectedPerSecond,
                    indeterminatePerSecond, new long[0], firstRejected, firstIndeterminate);
        }
        /** Counts only: no per-second split, no causes. */
        public Outcomes(long committed, long rejected, long indeterminate, long unsent) {
            this(committed, rejected, indeterminate, unsent, new long[0], new long[0],
                    null, null);
        }
        /** A failure count with no class (a Result built outside the engine):
         *  every failure counts as INDETERMINATE, the fail-safe default (R2). */
        static Outcomes unclassified(long[] committedPerSecond, long errors) {
            long committed = 0;
            for (long c : committedPerSecond) committed += c;
            return new Outcomes(committed, 0, errors, 0);
        }
    }

    /** @param events     null unless the run recorded timestamped events (fault runs)
     *  @param firstError the first failed op's cause; null when errors == 0 */
    public record Result(long[] committedPerSecond, LatencyRecorder latencies, Outcomes outcomes,
                         EventLog events, Throwable firstError) {
        /** Every issued op that did not commit: REJECTED + INDETERMINATE. */
        public long errors() {
            return outcomes.rejected() + outcomes.indeterminate();
        }
        /** Shape without outcome classes (see {@link Outcomes#unclassified}) —
         *  keeps existing callers/tests. */
        public Result(long[] committedPerSecond, LatencyRecorder latencies, long errors,
                      EventLog events, Throwable firstError) {
            this(committedPerSecond, latencies,
                    Outcomes.unclassified(committedPerSecond, errors), events, firstError);
        }
        /** Fault-run shape without a captured cause — keeps existing callers/tests. */
        public Result(long[] committedPerSecond, LatencyRecorder latencies, long errors,
                      EventLog events) {
            this(committedPerSecond, latencies, errors, events, null);
        }
        /** Baseline-run shape (no event recording) — keeps existing callers/tests. */
        public Result(long[] committedPerSecond, LatencyRecorder latencies, long errors) {
            this(committedPerSecond, latencies, errors, null, null);
        }
    }
}
