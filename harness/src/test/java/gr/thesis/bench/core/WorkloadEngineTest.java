package gr.thesis.bench.core;

import gr.thesis.bench.driver.ConsensusDriver;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Characterization tests for the engine (P1.5): pin the open-loop schedule,
 * the coordinated-omission correction, the drain barrier, per-second buckets,
 * warmup flagging, and the fail-not-fabricate error path BEFORE P1.1/P1.2
 * modify the engine.
 *
 * Timing tolerances are deliberately generous (laptop-grade): every assertion
 * discriminates correct from broken behavior by an order of magnitude, not by
 * a few percent — these tests must never be flaky.
 */
class WorkloadEngineTest {

    @Test
    void openLoopAchievesTargetRate() throws Exception {
        var driver = FakeDriver.responding(1);
        var cfg = new WorkloadEngine.Config(2, 0, 200, 64, 8, 0.0); // 2 s @ 200 ops/s
        var rec = new LatencyRecorder();
        var r = new WorkloadEngine(driver, cfg, rec).run();

        assertEquals(0, r.errors());
        long issued = driver.issued();
        assertTrue(issued >= 320 && issued <= 410, "expected ~400 issued, got " + issued);
    }

    @Test
    void drainAccountsForEveryIssuedOp() throws Exception {
        // Service time 200 ms means ops issued just before the 1 s deadline
        // are still in flight when the load loop ends. run() must not return
        // until every one of them is completed AND recorded: the Result must
        // account for exactly what was issued — no lost samples at drain.
        var driver = FakeDriver.responding(200);
        var cfg = new WorkloadEngine.Config(1, 0, 100, 256, 8, 0.0);
        var rec = new LatencyRecorder();
        var r = new WorkloadEngine(driver, cfg, rec).run();

        assertEquals(0, r.errors());
        assertEquals(driver.issued(), rec.countAfterWarmup(),
                "every issued op must be recorded by the time run() returns");
        assertEquals(driver.issued(), Arrays.stream(r.committedPerSecond()).sum(),
                "per-second buckets must also be complete at drain");
    }

    @Test
    @Timeout(30)
    void commitInSecondDurationPlusBoundStaysInTheBuckets() throws Exception {
        // F23 under R3. The engine's 5 s bound starts when write() RETURNS, so
        // a commit can still land in second duration+5: here the last op
        // (intended at 0.9 s) returns 400 ms late and commits 4.75 s after
        // that, at >= 6.05 s, inside the bound. The bucket array needs that
        // second (duration + bound + 1), or the commit vanishes from
        // throughput.csv while the histogram keeps it (review-O-M1 finding 3).
        var exec = Executors.newSingleThreadScheduledExecutor();
        ConsensusDriver driver = new ConsensusDriver() {
            private long connectNanos;
            @Override public SystemUnderTest system() { return SystemUnderTest.ETCD; }
            @Override public void connect() { connectNanos = System.nanoTime(); }
            @Override public CompletionStage<Void> write(int keyId, byte[] value) {
                var f = new CompletableFuture<Void>();
                if (System.nanoTime() - connectNanos < 850_000_000L) {
                    exec.schedule(() -> f.complete(null), 1, TimeUnit.MILLISECONDS);
                    return f;
                }
                try {
                    Thread.sleep(400); // the last op: write() returns late
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                exec.schedule(() -> f.complete(null), 4_750, TimeUnit.MILLISECONDS);
                return f;
            }
            @Override public Optional<Integer> currentLeaderIndex() { return Optional.of(0); }
            @Override public void close() { exec.shutdownNow(); }
        };
        try {
            var cfg = new WorkloadEngine.Config(1, 0, 10, 64, 8, 0.0); // ops at 0.0 .. 0.9 s
            var rec = new LatencyRecorder();
            var r = new WorkloadEngine(driver, cfg, rec).run();

            assertEquals(0, r.errors(), "4.75 s after write() returns is inside the bound");
            long[] ps = r.committedPerSecond();
            assertTrue(ps.length > 6 && ps[6] > 0,
                    "the late commit lands in second duration+5: " + Arrays.toString(ps));
            assertEquals(rec.countAfterWarmup(), Arrays.stream(ps).sum(),
                    "a commit the drain barrier waited for must never vanish from the buckets");
        } finally {
            driver.close();
        }
    }

    @Test
    void perSecondBucketsSumToRecordedCommits() throws Exception {
        var driver = FakeDriver.responding(1);
        var cfg = new WorkloadEngine.Config(2, 0, 100, 64, 8, 0.0);
        var rec = new LatencyRecorder();
        var r = new WorkloadEngine(driver, cfg, rec).run();

        assertEquals(rec.countAfterWarmup(), Arrays.stream(r.committedPerSecond()).sum(),
                "warmup=0: histogram count and throughput buckets see the same ops");
    }

    @Test
    void warmupSamplesAreFlaggedOutOfTheMeasurementWindow() throws Exception {
        var driver = FakeDriver.responding(1);
        var cfg = new WorkloadEngine.Config(2, 1, 100, 64, 8, 0.0); // 1 s of 2 s is warmup
        var rec = new LatencyRecorder();
        var r = new WorkloadEngine(driver, cfg, rec).run();

        long total = Arrays.stream(r.committedPerSecond()).sum();
        long measured = rec.countAfterWarmup();
        assertTrue(total >= 170 && total <= 210, "expected ~200 total commits, got " + total);
        assertTrue(measured >= 80 && measured <= 130,
                "expected ~100 post-warmup commits, got " + measured);
    }

    @Test
    void edgeMediansSeparateASlowWarmupEndFromAFastMeasurementStart() throws Exception {
        // PLAN 5.5 step 4 with 1 s edges: 4 s at 100 ops/s, warmup 2 s. The
        // driver holds every completion in [1 s, 2 s) until 2 s, so the ops
        // SENT in the warmup's last second wait up to 1 s (median ~0.5 s,
        // charged from the intended send time); those sent in [2 s, 3 s)
        // take ~1 ms.
        var driver = FakeDriver.stalling(1, 1_000, 2_000);
        var cfg = new WorkloadEngine.Config(4, 2, 100, 1024, 8, 0.0);
        var rec = new LatencyRecorder(1);
        var r = new WorkloadEngine(driver, cfg, rec).run();

        assertEquals(0, r.errors());
        assertTrue(rec.warmupTailMedianMicros().isPresent(), "the engine fills the warmup tail");
        assertTrue(rec.measureHeadMedianMicros().isPresent(), "the engine fills the measurement head");
        long tail = rec.warmupTailMedianMicros().getAsLong();
        long head = rec.measureHeadMedianMicros().getAsLong();
        assertTrue(tail >= 300_000 && tail <= 700_000, "tail median ~0.5 s, got " + tail + "us");
        assertTrue(head < 100_000, "head median stays fast, got " + head + "us");
        // The stalled ops are warmup ops: the measured statistics never see them.
        assertTrue(rec.percentileMicros(99) < 100_000,
                "measured p99 excludes the warmup stall, got " + rec.percentileMicros(99) + "us");
    }

    @Test
    void timeoutsInTheWarmupTailShowInItsMedian() throws Exception {
        // review-B-P6 L1, 1 s edges and a 300 ms bound: 4 s at 100 ops/s,
        // warmup 2 s. Writes sent in [1.0 s, 1.6 s) never complete, so ~60 %
        // of the tail's ops time out (>= 300 ms each) and the rest commit in
        // ~1 ms. The tail median must be a timed-out value, not the
        // survivors' 1 ms; the head stays fast.
        var driver = FakeDriver.responding(1).blackholing(1_000, 1_600);
        var cfg = new WorkloadEngine.Config(4, 2, 100, 1024, 8, 0.0);
        var rec = new LatencyRecorder(1);
        var r = new WorkloadEngine(driver, cfg, rec, null, 300).run();

        assertTrue(r.errors() >= 40, "the black hole ends ~60 ops by the bound, got " + r.errors());
        long tail = rec.warmupTailMedianMicros().getAsLong();
        long head = rec.measureHeadMedianMicros().getAsLong();
        assertTrue(tail >= 300_000, "tail median is a timed-out op's, got " + tail + "us");
        assertTrue(head < 100_000, "head median stays fast, got " + head + "us");
        assertEquals(0, rec.timedOutCountAfterWarmup(), "warmup timeouts stay out of timedOut");
    }

    @Test
    void stallLatencyIsChargedAgainstIntendedTime() throws Exception {
        // 3 s run @ 100 ops/s; the driver holds every completion arriving in
        // [1.0 s, 2.0 s) until 2.0 s — a 1 s leader-election-like pause. With
        // coordinated-omission correction, the ~100 ops SCHEDULED during the
        // stall are each charged their queueing delay, so the recorded tail
        // spreads up to ~1 s. A CO-blind (send-time) measurement would show
        // at most one slow op — that is the difference these three
        // percentile assertions pin.
        var driver = FakeDriver.stalling(1, 1_000, 2_000);
        var cfg = new WorkloadEngine.Config(3, 0, 100, 1024, 8, 0.0); // window >> held ops
        var rec = new LatencyRecorder();
        var r = new WorkloadEngine(driver, cfg, rec).run();

        assertEquals(0, r.errors());
        long p50 = rec.percentileMicros(50);
        long p90 = rec.percentileMicros(90);
        long max = rec.percentileMicros(100);
        assertTrue(p50 < 100_000, "most ops unaffected: p50 stays fast, got " + p50 + "us");
        assertTrue(p90 >= 300_000, "the charged queueing delay must dominate p90, got " + p90 + "us");
        assertTrue(max >= 800_000, "the op at stall start is charged ~the full stall, got " + max + "us");
    }

    @Test
    void keySpaceIsBoundedAndReused() throws Exception {
        // The workload model is Paxi's: K=1000 REUSED keys. A keyspace that
        // grows with the op count means zero contention forever and no
        // conflict knob (D7) can ever fire — the exact bug this test pins.
        var driver = FakeDriver.responding(0);
        var cfg = new WorkloadEngine.Config(1, 0, 0, 8, 8, 0.0); // 1 s saturation
        var r = new WorkloadEngine(driver, cfg, new LatencyRecorder()).run();

        assertEquals(0, r.errors());
        assertTrue(driver.issued() >= 10_000,
                "need enough ops to exercise the keyspace, got " + driver.issued());
        assertTrue(driver.distinctKeys() <= 1_000,
                "K=1000 REUSED keys expected, got " + driver.distinctKeys()
                        + " distinct over " + driver.issued() + " ops");
        // Uniform draw over 10k+ ops covers essentially all 1000 buckets
        // (expected misses ≈ 1000·e^(-n/1000) < 0.1) — 950 is ultra-safe.
        assertTrue(driver.distinctKeys() >= 950,
                "uniform coverage of the keyspace expected, got " + driver.distinctKeys());
    }

    @Test
    void conflictFractionMatchesConfigured() throws Exception {
        // D7: fraction c of ops must hit the designated conflict key (id 0).
        // Statistical tolerance, sized to never flake: at n >= 10^4 the
        // binomial std of the realized fraction is sqrt(c(1-c)/n) <= 0.003,
        // so +-0.015 is a >=5-sigma band for both sweep points tested.
        for (double c : new double[]{0.02, 0.10}) {
            var driver = FakeDriver.responding(0);
            var cfg = new WorkloadEngine.Config(1, 0, 0, 8, 8, c); // 1 s saturation
            var r = new WorkloadEngine(driver, cfg, new LatencyRecorder()).run();

            assertEquals(0, r.errors());
            long n = driver.issued();
            assertTrue(n >= 10_000, "need a large sample, got " + n);
            double realized = driver.countFor(0) / (double) n;
            assertTrue(Math.abs(realized - c) <= 0.015,
                    "configured c=" + c + " but realized " + realized + " over " + n + " ops");
        }
    }

    @Test
    void zeroConflictNeverTouchesTheConflictKey() throws Exception {
        // The conflict key is EXCLUSIVE to conflict traffic: if uniform
        // traffic could land on key 0, the realized conflict fraction would
        // be biased by (1-c)/K and c=0 would not mean zero contention.
        var driver = FakeDriver.responding(0);
        var cfg = new WorkloadEngine.Config(1, 0, 0, 8, 8, 0.0);
        new WorkloadEngine(driver, cfg, new LatencyRecorder()).run();

        assertTrue(driver.issued() >= 10_000);
        assertEquals(0, driver.countFor(0),
                "c=0 must mean ZERO writes to the conflict key");
    }

    @Test
    void invalidConflictRatioFailsClosedAtConstruction() {
        for (double bad : new double[]{-0.01, 1.01, Double.NaN}) {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> new WorkloadEngine.Config(1, 0, 0, 8, 8, bad),
                    "conflictRatio=" + bad + " must be rejected");
        }
    }

    @Test
    void configRejectsAWindowThatLetsNoOpThrough() {
        // CR-14: a semaphore with no permits blocks the first op forever.
        for (int bad : new int[]{0, -1}) {
            var e = assertThrows(IllegalArgumentException.class,
                    () -> new WorkloadEngine.Config(1, 0, 100, bad, 8, 0.0),
                    "maxInFlight=" + bad + " must be rejected");
            assertTrue(e.getMessage().contains("maxInFlight") && e.getMessage().endsWith("got " + bad),
                    e.getMessage());
        }
        new WorkloadEngine.Config(1, 0, 100, 1, 8, 0.0);
    }

    // ---- Lane K: one key sequence for every system, op for op ----

    @Test
    void theKeyOfOpIIsAPureFunctionOfSeedIndexAndRatio() {
        // Computed on many threads in reverse order, the keys must equal the
        // keys computed in order on one thread: no shared state, no order.
        final int n = 50_000;
        int[] inOrder = new int[n];
        for (int i = 0; i < n; i++) inOrder[i] = WorkloadEngine.keyFor(42, i, 0.10);
        int[] parallel = new int[n];
        java.util.stream.IntStream.range(0, n).parallel().map(i -> n - 1 - i)
                .forEach(i -> parallel[i] = WorkloadEngine.keyFor(42, i, 0.10));
        assertArrayEquals(inOrder, parallel);
    }

    @Test
    void theDrawsAreTheSplittableRandomStreamOfTheSeed() {
        // keyFor's comment says op i uses draws 2i+1 (the coin) and 2i+2 (the
        // key) of java.util.SplittableRandom(seed): replay that stream.
        for (long seed : new long[]{0, 42, WorkloadEngine.MAX_KEY_SEED}) {
            var r = new java.util.SplittableRandom(seed);
            for (int i = 0; i < 10_000; i++) {
                double coin = r.nextDouble();
                long draw = r.nextLong();
                int expected = coin < 0.10 ? 0
                        : 1 + (int) Long.remainderUnsigned(draw, ConsensusDriver.KEY_SPACE - 1);
                assertEquals(expected, WorkloadEngine.keyFor(seed, i, 0.10), "seed " + seed + " op " + i);
            }
        }
    }

    @Test
    @Timeout(30)
    void twoEnginesWithTheSameKeySeedIssueTheSameKeysOpForOp() throws Exception {
        // Two engines (two systems) run at the same time, and each completes
        // its writes on a thread pool after random delays: scheduling and
        // completion order differ between them, the keys they issue must not.
        final long seed = 12_345;
        var cfg = new WorkloadEngine.Config(1, 0, 2_000, 64, 8, 0.10, seed);
        var a = new KeyRecordingDriver();
        var b = new KeyRecordingDriver();
        var both = Executors.newFixedThreadPool(2);
        try {
            var ra = both.submit(() -> new WorkloadEngine(a, cfg, new LatencyRecorder()).run());
            var rb = both.submit(() -> new WorkloadEngine(b, cfg, new LatencyRecorder()).run());
            assertEquals(0, ra.get().errors());
            assertEquals(0, rb.get().errors());
        } finally {
            both.shutdownNow();
            a.close();
            b.close();
        }
        int n = Math.min(a.count(), b.count());
        assertTrue(n >= 1_000, "need a sample, got " + n);
        int[] expected = new int[n];
        for (int i = 0; i < n; i++) expected[i] = WorkloadEngine.keyFor(seed, i, 0.10);
        assertArrayEquals(expected, a.keys(n), "engine A issues keyFor(seed, i, c) as op i");
        assertArrayEquals(expected, b.keys(n), "engine B issues the same keys, op for op");
        long conflictOps = Arrays.stream(expected).filter(k -> k == 0).count();
        assertTrue(conflictOps > 0, "the shared sequence includes the conflict-key ops");
    }

    @Test
    void differentKeySeedsGiveDifferentKeySequences() {
        int same = 0;
        for (int i = 0; i < 10_000; i++) {
            if (WorkloadEngine.keyFor(1, i, 0.10) == WorkloadEngine.keyFor(2, i, 0.10)) same++;
        }
        // Two independent sequences agree where both hit key 0 (c^2 = 1 %)
        // or both draw the same uniform key (~0.08 %): ~110 ops, never 300.
        assertTrue(same < 300, same + " of 10000 ops got the same key under seeds 1 and 2");
    }

    @Test
    void theRealizedConflictFractionStaysWithinABinomialBoundForEverySeed() {
        // The key-0 count over n ops is binomial(n, c): the realized fraction
        // stays within 5 standard deviations, sqrt(c(1-c)/n), of c.
        final int n = 100_000;
        for (long seed = 0; seed < 20; seed++) {
            for (double c : new double[]{0.02, 0.10, 0.50}) {
                long hits = 0;
                for (int i = 0; i < n; i++) if (WorkloadEngine.keyFor(seed, i, c) == 0) hits++;
                double realized = hits / (double) n;
                double sigma = Math.sqrt(c * (1 - c) / n);
                assertTrue(Math.abs(realized - c) <= 5 * sigma, "seed " + seed + ": configured c="
                        + c + ", realized " + realized + " over " + n + " ops");
            }
        }
        for (int i = 0; i < 1_000; i++) {
            assertEquals(0, WorkloadEngine.keyFor(3, i, 1.0), "c=1: every op hits the conflict key");
        }
    }

    @Test
    void theUniformKeysCoverOneToKMinusOneEvenly() {
        final int k = ConsensusDriver.KEY_SPACE;
        final int n = (k - 1) * 1_000;               // 1000 expected per key at c = 0
        long[] counts = new long[k];                  // an out-of-range key throws here
        for (int i = 0; i < n; i++) counts[WorkloadEngine.keyFor(7, i, 0.0)]++;
        assertEquals(0, counts[0], "c=0: the conflict key is never written");
        double chi2 = 0;
        for (int key = 1; key < k; key++) chi2 += Math.pow(counts[key] - 1_000, 2) / 1_000;
        // 998 degrees of freedom: mean 998, sd sqrt(2 * 998) = 44.7, so 1300 is > 6 sd.
        assertTrue(chi2 < 1_300, "keys 1..999 are not uniform: chi-square " + chi2);
    }

    @Test
    void aRowsKeySeedIsAFixedFunctionOfPlanSeedBlockAndRep() {
        long s = WorkloadEngine.keySeedFor(2512, 1, 0);
        assertEquals(s, WorkloadEngine.keySeedFor(2512, 1, 0), "fixed");
        assertNotEquals(s, WorkloadEngine.keySeedFor(2512, 2, 0), "another block, another stream");
        assertNotEquals(s, WorkloadEngine.keySeedFor(2512, 1, 1), "another rep, another stream");
        assertNotEquals(s, WorkloadEngine.keySeedFor(2513, 1, 0), "another plan, another stream");
        var seen = new java.util.HashSet<Long>();
        for (int block = 1; block <= 30; block++) {
            for (int rep = 0; rep < 30; rep++) {
                long seed = WorkloadEngine.keySeedFor(2512, block, rep);
                assertTrue(seed >= 0 && seed <= WorkloadEngine.MAX_KEY_SEED,
                        "block " + block + " rep " + rep + ": " + seed + " is not exact in JSON");
                assertTrue(seen.add(seed), "block " + block + " rep " + rep + " repeats a seed");
            }
        }
        // Independent sequences: (block 1, rep 1) and (block 2, rep 0) are not
        // (block 1, rep 0) moved by a few ops (as an added seed would give).
        for (long other : new long[]{WorkloadEngine.keySeedFor(2512, 2, 0),
                WorkloadEngine.keySeedFor(2512, 1, 1)}) {
            for (int shift = -3; shift <= 3; shift++) {
                int same = 0;
                for (int i = 3; i < 10_003; i++) {
                    if (WorkloadEngine.keyFor(s, i, 0.10)
                            == WorkloadEngine.keyFor(other, i + shift, 0.10)) same++;
                }
                assertTrue(same < 300, "shift " + shift + ": " + same + " of 10000 keys equal");
            }
        }
    }

    @Test
    void aKeySeedOutsideTheJsonExactRangeFailsClosed() {
        for (long bad : new long[]{-1, WorkloadEngine.MAX_KEY_SEED + 1, Long.MAX_VALUE}) {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> new WorkloadEngine.Config(1, 0, 0, 8, 8, 0.0, bad),
                    "keySeed=" + bad + " must be rejected");
        }
        new WorkloadEngine.Config(1, 0, 0, 8, 8, 0.0, 0);
        new WorkloadEngine.Config(1, 0, 0, 8, 8, 0.0, WorkloadEngine.MAX_KEY_SEED);
    }

    /** Records every key in write() order and completes each write on a
     *  pool of four threads after a random 0-2 ms delay. */
    private static final class KeyRecordingDriver implements ConsensusDriver {
        private final int[] keys = new int[1_000_000];
        private final java.util.concurrent.atomic.AtomicInteger count =
                new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.concurrent.ScheduledExecutorService exec =
                Executors.newScheduledThreadPool(4);

        int count() { return count.get(); }

        int[] keys(int n) { return Arrays.copyOf(keys, n); }

        @Override public SystemUnderTest system() { return SystemUnderTest.ETCD; }
        @Override public void connect() { }
        @Override public CompletionStage<Void> write(int keyId, byte[] value) {
            keys[count.getAndIncrement()] = keyId;
            var f = new CompletableFuture<Void>();
            exec.schedule(() -> f.complete(null),
                    java.util.concurrent.ThreadLocalRandom.current().nextInt(2_000),
                    TimeUnit.MICROSECONDS);
            return f;
        }
        @Override public Optional<Integer> currentLeaderIndex() { return Optional.of(0); }
        @Override public void close() { exec.shutdownNow(); }
    }

    @Test
    void eventsAreOffUnlessAnEventLogIsSupplied() throws Exception {
        // Baseline / rate-sweep runs never pay for event recording: the
        // 3-arg constructor keeps the hot path event-free.
        var driver = FakeDriver.responding(1);
        var cfg = new WorkloadEngine.Config(1, 0, 100, 64, 8, 0.0);
        var r = new WorkloadEngine(driver, cfg, new LatencyRecorder()).run();
        assertTrue(r.events() == null, "no EventLog supplied -> none recorded");
    }

    @Test
    void everyCompletionIsAnEventWhenEnabled() throws Exception {
        var driver = FakeDriver.responding(1);
        var cfg = new WorkloadEngine.Config(1, 0, 100, 64, 8, 0.0);
        var events = new EventLog(10_000);
        var r = new WorkloadEngine(driver, cfg, new LatencyRecorder(), events).run();

        assertTrue(r.events() == events);
        assertEquals(driver.issued(), events.commitCount(),
                "every committed op must be a timestamped event (drain-guaranteed)");
        assertEquals(0, events.errorCount());
        assertEquals(0, events.dropped());
    }

    @Test
    void failoverGapIsRecoveredFromAScriptedStall() throws Exception {
        // The F4 measurement end-to-end: driver stalls in [1.0s, 2.0s);
        // the "fault" is marked from another thread mid-stall. Both the
        // fault mark and the completion events use System.nanoTime, so
        // expected = (recovery at ~2.0s) - (mark time), exact on one clock.
        var driver = FakeDriver.stalling(1, 1_000, 2_000);
        var cfg = new WorkloadEngine.Config(3, 0, 100, 1024, 8, 0.0);
        var events = new EventLog(10_000);
        var engine = new WorkloadEngine(driver, cfg, new LatencyRecorder(), events);

        var exec = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var running = exec.submit(() -> engine.run());
            Thread.sleep(1_400); // inside the stall window
            long markRelMs = events.faultInjectedNow();
            assertTrue(markRelMs > 1_000 && markRelMs < 2_000,
                    "mark must land inside the stall, got " + markRelMs + " ms");

            var r = running.get(30, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(0, r.errors());
            long expected = 2_000 - markRelMs; // recovery lifts at the 2.0 s mark
            long failover = events.failoverMillis().orElseThrow();
            assertTrue(Math.abs(failover - expected) < 150,
                    "failover " + failover + " ms should be ~" + expected + " ms");
        } finally {
            exec.shutdownNow();
        }
    }

    /** F7: 3 s at 200 ops/s with a 1 s bound; the kill is marked at 1.0 s
     *  after connect. Writes sent in [0.99, 1.3) s hang (the dead leader's
     *  lost proposals, X5e); the system serves again from 1.3 s. */
    private static EventLog failoverRunWithHungOps(int window) throws Exception {
        var driver = FakeDriver.responding(1).blackholing(990, 1_300);
        var cfg = new WorkloadEngine.Config(3, 0, 200, window, 8, 0.0);
        var events = new EventLog(10_000);
        var engine = new WorkloadEngine(driver, cfg, new LatencyRecorder(), events, 1_000);
        var exec = Executors.newSingleThreadExecutor();
        try {
            var running = exec.submit(engine::run);
            while (!events.isStarted()) Thread.sleep(1);
            long kill = driver.connectNanos() + 1_000_000_000L;
            while (System.nanoTime() < kill) Thread.sleep(1);
            events.faultInjectedAt(kill);
            running.get(30, TimeUnit.SECONDS);
            return events;
        } finally {
            driver.close();
            exec.shutdownNow();
        }
    }

    @Test
    @Timeout(60)
    void failoverIsCensoredWhenHungOpsPinTheWindow() throws Exception {
        // F7 (R8). Window 20: the hung ops fill it ~0.1 s after the kill, and
        // nothing is sent until the bound frees a slot at ~1.99 s. The first
        // commit comes then: failover is our bound, not the system's 0.3 s.
        var pinned = failoverRunWithHungOps(20);
        long f = pinned.failoverMillis().orElseThrow();
        assertTrue(f >= 900, "the window held the first commit back to the bound: " + f + " ms");
        assertEquals(Optional.of(true), pinned.failoverCensored(), "failover " + f + " ms");

        // Window 400: the ~62 hung ops never fill it, so the first op sent
        // after the recovery commits: failover ~0.3 s, the system's own.
        var free = failoverRunWithHungOps(400);
        f = free.failoverMillis().orElseThrow();
        assertTrue(f < 600, "the system recovered at +0.3 s: " + f + " ms");
        assertEquals(Optional.of(false), free.failoverCensored(), "failover " + f + " ms");
    }

    @Test
    void deadClusterProducesErrorEventsAndNoFailoverNumber() throws Exception {
        var driver = FakeDriver.failing();
        var cfg = new WorkloadEngine.Config(1, 0, 100, 64, 8, 0.0);
        var events = new EventLog(10_000);
        new WorkloadEngine(driver, cfg, new LatencyRecorder(), events).run();

        events.faultInjectedNow();
        assertEquals(0, events.commitCount());
        assertTrue(events.errorCount() > 0, "failures must be timestamped events too");
        assertTrue(events.failoverMillis().isEmpty(),
                "no recovery -> no fabricated failover number");
    }

    @Test
    void littlesLawSelfConsistency() throws Exception {
        // M0 found this corroboration by luck; here it becomes a permanent
        // self-test. In saturation the window is always full, so Little's
        // Law fixes the relationship  L = λ·W  between three INDEPENDENTLY
        // measured quantities: window (config), throughput (commit buckets),
        // mean latency (histogram). If the engine's window accounting or the
        // recorder's mean drifts, this equality breaks — a whole-instrument
        // consistency check, not a unit check.
        final int window = 32;
        final long serviceMillis = 50;
        var driver = FakeDriver.responding(serviceMillis);
        var cfg = new WorkloadEngine.Config(3, 1, 0, window, 8, 0.0); // saturation
        var rec = new LatencyRecorder();
        var r = new WorkloadEngine(driver, cfg, rec).run();

        assertEquals(0, r.errors());
        // throughput over the measurement window (skip warmup + drain tail)
        long committed = 0;
        int secs = 0;
        for (int t = 1; t < 3; t++) { committed += r.committedPerSecond()[t]; secs++; }
        double throughput = committed / (double) secs;           // ops/s
        double meanSecs = rec.meanMicros() / 1_000_000.0;        // s
        double predictedWindow = throughput * meanSecs;          // Little's Law

        assertTrue(throughput > 0, "saturation must commit");
        assertTrue(Math.abs(predictedWindow - window) / window < 0.25,
                "Little's Law: throughput*mean=" + predictedWindow
                        + " should approximate window=" + window);
    }

    @Test
    void deadClusterYieldsErrorsNotFabricatedData() throws Exception {
        var driver = FakeDriver.failing();
        var cfg = new WorkloadEngine.Config(1, 0, 100, 64, 8, 0.0);
        var rec = new LatencyRecorder();
        var r = new WorkloadEngine(driver, cfg, rec).run();

        assertTrue(r.errors() > 0, "a dead cluster must surface as errors");
        assertEquals(driver.issued(), r.errors(), "every issued op fails");
        assertEquals(0, rec.countAfterWarmup(), "no fabricated latency samples");
        assertEquals(0, Arrays.stream(r.committedPerSecond()).sum(), "no fabricated throughput");
        // A fast INDETERMINATE failure was not unanswered for the bound: it is
        // no timed-out value, or it would pull p99_all DOWN and hide a stall.
        assertEquals(0, rec.timedOutCountAfterWarmup(),
                "only an op unanswered for the whole bound is a timed-out value");
        // The send delay describes the ops of the reported latency: none here.
        assertTrue(rec.sendDelayMicros(50).isEmpty(), "no commit, no send delay");
    }

    @Test
    void firstErrorCauseIsSurfacedNotSwallowed() throws Exception {
        // An error COUNT with no cause is undebuggable — proven in the field:
        // a 551-error Kafka saturation run gave zero clue why. The engine
        // must keep the first failure's exception for the run report.
        var driver = FakeDriver.failing();
        var cfg = new WorkloadEngine.Config(1, 0, 100, 64, 8, 0.0);
        var r = new WorkloadEngine(driver, cfg, new LatencyRecorder()).run();

        assertTrue(r.errors() > 0);
        assertTrue(r.firstError() != null, "errors without a cause are undebuggable");
        assertTrue(String.valueOf(r.firstError()).contains("cluster down"),
                "the surfaced cause must be the driver's real exception, got " + r.firstError());
    }

    @Test
    void cleanRunHasNoFirstError() throws Exception {
        var driver = FakeDriver.responding(1);
        var cfg = new WorkloadEngine.Config(1, 0, 100, 64, 8, 0.0);
        var r = new WorkloadEngine(driver, cfg, new LatencyRecorder()).run();
        assertEquals(0, r.errors());
        assertTrue(r.firstError() == null, "no errors -> no fabricated cause");
    }

    @Test
    @Timeout(30) // without the engine bound, the drain waits on a swallowed op forever
    void everyIssuedOpEndsInExactlyOneOutcomeClass() throws Exception {
        // R1-R3 (F1): 3 s @ 100 ops/s with a 300 ms engine bound. Writes sent
        // in [0.5, 1.0) s are swallowed and never answered (a dead leader,
        // E6); writes sent in [1.5, 2.0) s are refused before ordering. The
        // window (1024) never fills, so the schedule is never held back.
        final long boundMillis = 300;
        var driver = FakeDriver.responding(1).blackholing(500, 1_000).rejecting(1_500, 2_000);
        var cfg = new WorkloadEngine.Config(3, 0, 100, 1024, 8, 0.0);
        var rec = new LatencyRecorder();
        var r = new WorkloadEngine(driver, cfg, rec, null, boundMillis).run();

        var o = r.outcomes();
        assertTrue(driver.blackholed() > 0 && driver.refused() > 0,
                "both windows must be hit: " + driver.blackholed() + "/" + driver.refused());
        assertEquals(driver.issued(), o.committed() + o.rejected() + o.indeterminate(),
                "every issued op ends in exactly one class: " + o);
        assertEquals(driver.blackholed(), o.indeterminate(),
                "only the engine bound ends a swallowed op, and it ends as INDETERMINATE");
        assertEquals(driver.refused(), o.rejected(), "a proven refusal is REJECTED");
        assertEquals(o.committed(), rec.countAfterWarmup(),
                "the success histogram holds COMMITTED ops only");
        assertEquals(o.indeterminate(), rec.timedOutCountAfterWarmup(),
                "every op the bound ended is in the timed-out histogram");
        var timedOut = rec.timedOutSnapshot();
        // HdrHistogram reports a bucket's lowest value (3 significant digits),
        // so the bound is compared at the same resolution.
        assertTrue(timedOut.getMinValue() >= timedOut.lowestEquivalentValue(boundMillis * 1_000),
                "a timed-out value is censored at >= the bound, got min "
                        + timedOut.getMinValue() + " us");
        assertEquals(o.rejected() + o.indeterminate(), r.errors(),
                "errors = every issued op that did not commit");
        // R6: the per-second split adds up, and each class keeps its own cause.
        assertEquals(o.rejected(), Arrays.stream(o.rejectedPerSecond()).sum());
        assertEquals(o.indeterminate(), Arrays.stream(o.indeterminatePerSecond()).sum());
        assertTrue(String.valueOf(o.firstRejected()).contains("connection refused"),
                "first REJECTED cause: " + o.firstRejected());
        assertTrue(o.firstIndeterminate() instanceof java.util.concurrent.TimeoutException,
                "first INDETERMINATE cause is the bound: " + o.firstIndeterminate());
    }

    @Test
    void backlogAtLoopExitIsCountedAsOmittedBySchedule() throws Exception {
        // M4 (F3): 5 s @ 200 ops/s schedules 1000 ops. Every write sent in
        // [3, 5) s is held until 5 s, so the window (10) fills at ~3.05 s and
        // the schedule backs up behind it. What was never sent by the end is
        // the backlog: counted as omitted_by_schedule (UNSENT), never dropped
        // silently, and never sent late after the run has ended.
        var driver = FakeDriver.stalling(1, 3_000, 5_000);
        var cfg = new WorkloadEngine.Config(5, 0, 200, 10, 8, 0.0);
        var engine = new WorkloadEngine(driver, cfg, new LatencyRecorder());
        var r = engine.run();

        long submitted = engine.submittedCount();
        long omitted = r.outcomes().unsent();
        assertTrue(omitted > 0, "the backlog at loop exit must be counted, got " + omitted);
        assertTrue(Math.abs(submitted + omitted - 1_000) <= 1,
                "submitted + omitted = the 1000 scheduled ops: " + submitted + " + " + omitted);
        assertTrue(driver.lastIssueMillis() < 5_000,
                "no op is sent after the run ends, last at " + driver.lastIssueMillis() + " ms");
    }

    // ---- The schedule's slots (review of G3, 18 Dec): exactly rate x duration ----

    @ParameterizedTest
    @ValueSource(longs = {225, 781, 1562, 156})
    void aRateThatDoesNotDivideASecondPlansAndSendsExactlyRateTimesDuration(long rate)
            throws Exception {
        // 1e9 / rate is not an integer. A truncated, accumulated inter-arrival
        // (k x floor(1e9 / rate)) schedules one slot more than rate x duration,
        // due a few ns to us before the end; the park overshoot (tens of us)
        // wakes after the end and the slot was counted unsent: every such run
        // had omitted_by_schedule 1, and a step test step did not qualify.
        var driver = FakeDriver.responding(0);
        var cfg = new WorkloadEngine.Config(1, 0, rate, 1024, 8, 0.0);
        var engine = new WorkloadEngine(driver, cfg, new LatencyRecorder());
        var r = engine.run();

        assertEquals(0, r.outcomes().unsent(), "the window had room: nothing is unsent");
        assertEquals(rate, driver.issued(), "1 s at " + rate + " ops/s sends exactly " + rate);
        assertEquals(rate, r.outcomes().committed());
    }

    @Test
    void aRateThatDividesASecondIsUnchanged() throws Exception {
        var driver = FakeDriver.responding(0);
        var r = new WorkloadEngine(driver, new WorkloadEngine.Config(1, 0, 200, 1024, 8, 0.0),
                new LatencyRecorder()).run();
        assertEquals(0, r.outcomes().unsent());
        assertEquals(200, driver.issued());
    }

    @Test
    void slotIIsDueAtIBillionNanosOverTheRateWithoutAccumulatedTruncation() {
        // The campaign shape: 180 s. Slot i is due at floor(i x 1e9 / rate) ns:
        // the last planned slot (i = rate x 180 - 1) is due before the end, and
        // the next one would be due exactly at the end, so it is not planned.
        for (long rate : new long[]{225, 781, 1562, 156, 200, 18190}) {
            long planned = rate * 180;
            long last = WorkloadEngine.slotOffsetNanos(planned - 1, rate);
            assertTrue(last < 180_000_000_000L, rate + ": the last slot is due before the end");
            assertEquals(180_000_000_000L, WorkloadEngine.slotOffsetNanos(planned, rate),
                    rate + ": slot rate x duration is due at the end itself");
        }
        // 225 ops/s: the accumulated truncated step put slot 40499 17.6 us early.
        assertEquals(179_995_555_555L, WorkloadEngine.slotOffsetNanos(40_499, 225));
    }

    /** A parker that wakes {@code lateMillis} after the deadline it is given. */
    private static WorkloadEngine.Parker late(long lateMillis) {
        return nanos -> java.util.concurrent.locks.LockSupport.parkNanos(
                nanos + lateMillis * 1_000_000L);
    }

    @Test
    @Timeout(30)
    void aLateWakeIsRecordedAsSendDelayAndStaysInTheReportedLatency() throws Exception {
        // 2 s at 10 ops/s, 1 s of warmup, a service time of 5 ms and a parker
        // that wakes 40 ms late: every measured op leaves 40 ms after its slot.
        // The reported latency still counts from the slot (coordinated
        // omission); the 40 ms are now also a number of their own.
        var driver = FakeDriver.responding(5);
        var cfg = new WorkloadEngine.Config(2, 1, 10, 1024, 8, 0.0);
        var rec = new LatencyRecorder();
        new WorkloadEngine(driver, cfg, rec, null, WorkloadEngine.OP_BOUND_MILLIS, late(40)).run();

        assertEquals(10, rec.countAfterWarmup());
        long delay = rec.sendDelayMicros(50).getAsLong();
        long fromSend = rec.fromSendMicros(50).getAsLong();
        long reported = rec.percentileMicros(50);
        assertTrue(delay >= 39_900 && delay < 80_000, "the wake is 40 ms late, got " + delay);
        assertTrue(fromSend >= 4_900 && fromSend < 35_000, "the service takes 5 ms, got " + fromSend);
        assertTrue(reported >= 44_800, "the reported p50 counts from the slot, got " + reported);
    }

    @Test
    @Timeout(30)
    void aSlotWhoseWakeComesWithinTheGraceAfterTheEndIsSent() throws Exception {
        // 1 s at 4 ops/s: slots due at 0, 250, 500 and 750 ms. The parker wakes
        // 255 ms late: slot 1 at 505 ms (slot 2 goes at once), slot 3 at
        // ~1005 ms, 5 ms after the end. That is park overshoot, inside
        // END_GRACE: the slot is sent, and charged from its intended 750 ms.
        var driver = FakeDriver.responding(0);
        var rec = new LatencyRecorder();
        var r = new WorkloadEngine(driver, new WorkloadEngine.Config(1, 0, 4, 64, 8, 0.0),
                rec, null, WorkloadEngine.OP_BOUND_MILLIS, late(255)).run();

        assertEquals(4, driver.issued(), "every planned slot is sent");
        assertEquals(0, r.outcomes().unsent());
        assertTrue(driver.lastIssueMillis() >= 1_000,
                "the last slot went out after the end, at " + driver.lastIssueMillis() + " ms");
        assertTrue(rec.percentileMicros(100) >= 250_000,
                "a late wake is charged from the intended time, max " + rec.percentileMicros(100));
    }

    @Test
    @Timeout(30)
    void aSlotWhoseWakeComesAfterTheGraceIsUnsent() throws Exception {
        // The same run, the parker 300 ms late: slot 3 wakes at ~1050 ms, 50 ms
        // after the end and past END_GRACE. A load generator that late is
        // behind its own schedule: the slot is UNSENT, as before 18 Dec.
        var driver = FakeDriver.responding(0);
        var r = new WorkloadEngine(driver, new WorkloadEngine.Config(1, 0, 4, 64, 8, 0.0),
                new LatencyRecorder(), null, WorkloadEngine.OP_BOUND_MILLIS, late(300)).run();

        assertEquals(3, driver.issued());
        assertEquals(1, r.outcomes().unsent(), "planned 4, sent 3");
        assertTrue(driver.lastIssueMillis() < 1_000, "nothing went out after the end");
    }

    @Test
    @Timeout(60)
    void aLoadGeneratorThatCannotKeepItsRateEndsOnTimeWithTheBacklogUnsent() throws Exception {
        // Review B-R8 H1: write() costs 1 ms of CPU, so the generator issues
        // ~1000 ops/s of the 4000 planned. Its backlog is the instrument's
        // failure, not the SUT's: the run must still end on time, with the
        // backlog UNSENT (D22's 0-unsent rule then rejects the step), and no
        // commit may fall outside the buckets (F23).
        ConsensusDriver driver = new ConsensusDriver() {
            @Override public SystemUnderTest system() { return SystemUnderTest.ETCD; }
            @Override public void connect() { }
            @Override public CompletionStage<Void> write(int keyId, byte[] value) {
                long t0 = System.nanoTime();
                while (System.nanoTime() - t0 < 1_000_000L) Thread.onSpinWait();
                return CompletableFuture.completedFuture(null);
            }
            @Override public Optional<Integer> currentLeaderIndex() { return Optional.of(0); }
            @Override public void close() { }
        };
        var rec = new LatencyRecorder();
        var engine = new WorkloadEngine(driver, new WorkloadEngine.Config(2, 0, 4_000, 4_096, 8, 0.0),
                rec);
        long t0 = System.nanoTime();
        var r = engine.run();
        long elapsedMillis = (System.nanoTime() - t0) / 1_000_000L;

        long unsent = r.outcomes().unsent();
        assertTrue(unsent > 1_000, "the backlog is unsent, got " + unsent);
        assertEquals(8_000, engine.submittedCount() + unsent, "sent + unsent = the planned slots");
        assertTrue(elapsedMillis < 3_000, "a 2 s run ends near 2 s, took " + elapsedMillis + " ms");
        assertEquals(r.outcomes().committed(), Arrays.stream(r.committedPerSecond()).sum(),
                "every commit is in the per-second buckets");
    }

    @Test
    @Timeout(30)
    void anEarlyWakeParksAgainUntilTheSlotIsDue() throws Exception {
        // Review B-R8 L1: parkNanos may return early (a spurious wakeup, a
        // stale permit). Here the first park returns at once. The op must
        // still go at its slot, not early: 1 s at 4 ops/s sends at 0, 250,
        // 500 and 750 ms.
        var sentMillis = new java.util.concurrent.ConcurrentLinkedQueue<Long>();
        ConsensusDriver driver = new ConsensusDriver() {
            long connectNanos;
            @Override public SystemUnderTest system() { return SystemUnderTest.ETCD; }
            @Override public void connect() { connectNanos = System.nanoTime(); }
            @Override public CompletionStage<Void> write(int keyId, byte[] value) {
                sentMillis.add((System.nanoTime() - connectNanos) / 1_000_000L);
                return CompletableFuture.completedFuture(null);
            }
            @Override public Optional<Integer> currentLeaderIndex() { return Optional.of(0); }
            @Override public void close() { }
        };
        var firstCall = new java.util.concurrent.atomic.AtomicBoolean(true);
        WorkloadEngine.Parker earlyOnce = nanos -> {
            if (!firstCall.getAndSet(false)) java.util.concurrent.locks.LockSupport.parkNanos(nanos);
        };
        new WorkloadEngine(driver, new WorkloadEngine.Config(1, 0, 4, 64, 8, 0.0),
                new LatencyRecorder(), null, WorkloadEngine.OP_BOUND_MILLIS, earlyOnce).run();

        var sent = sentMillis.stream().toList();
        assertEquals(4, sent.size(), "sent " + sent);
        for (int i = 0; i < sent.size(); i++) {
            assertTrue(sent.get(i) >= i * 250L, "op " + i + " went at " + sent.get(i) + " ms: " + sent);
        }
    }

    @Test
    void aScheduleTooLongForNanosecondArithmeticFailsClosed() {
        // rate x duration x 1e9 must fit a long, or slot times would wrap.
        var driver = FakeDriver.responding(0);
        var engine = new WorkloadEngine(driver,
                new WorkloadEngine.Config(1, 0, 10_000_000_000L, 64, 8, 0.0),
                new LatencyRecorder());
        var e = assertThrows(IllegalArgumentException.class, engine::run);
        assertTrue(e.getMessage().contains("10000000000 ops/s x 1 s"), e.getMessage());
        assertEquals(0, driver.issued(), "refused before the first op, not after the run");
    }

    @Test
    void warmupIsJudgedByIntendedSendTime() throws Exception {
        // M6 (F4): 3 s @ 100 ops/s, warmup 2 s. Every write sent in
        // [1.5, 2.5) s is held until 2.5 s, so the ops intended in
        // [1.5, 2.0) s complete after the warmup boundary. They are warmup
        // ops all the same: the boundary is judged by intended send time.
        var driver = FakeDriver.stalling(1, 1_500, 2_500);
        var cfg = new WorkloadEngine.Config(3, 2, 100, 1024, 8, 0.0); // window >> held ops
        var rec = new LatencyRecorder();
        var r = new WorkloadEngine(driver, cfg, rec).run();

        assertEquals(0, r.errors());
        // Intended times are exact multiples of 10 ms, so exactly 200 issued
        // ops (k = 0..199) are intended before 2 s; every other one is warm.
        assertEquals(driver.issued() - 200, rec.countAfterWarmup(),
                "post-warmup count = ops intended at >= 2 s (issued " + driver.issued() + ")");
    }

    @Test
    void aCommitIsAlsoCountedInTheSecondItsOpWasDue() throws Exception {
        // D46: 3 s @ 100 ops/s; every write sent in [0.5, 1.5) s commits at
        // 1.5 s, like a slow block. By completion, second 0 holds about half
        // its ops and second 1 about 150; by due second each holds its 100.
        var r = new WorkloadEngine(FakeDriver.stalling(1, 500, 1_500),
                new WorkloadEngine.Config(3, 1, 100, 1024, 8, 0.0), new LatencyRecorder()).run();

        assertEquals(0, r.errors());
        assertTrue(r.committedPerSecond()[0] < 70, "the stall moves completions out of second 0: "
                + r.committedPerSecond()[0]);
        long[] due = r.outcomes().dueCommittedPerSecond();
        assertEquals(r.committedPerSecond().length, due.length, "the same second buckets");
        for (int t = 0; t < 3; t++) assertEquals(100, due[t], "ops due in second " + t);
        assertEquals(300, Arrays.stream(due).sum(), "no op is due after the end");
    }

    @Test
    @Timeout(30)
    void aCommitLaterThanTheBoundAfterItsDueTimeIsNotOnSchedule() throws Exception {
        // D46: a window of 1 and a 20 ms service give at most 50 of the 100
        // planned ops/s, so the loop falls 10 ms further behind per op. Every
        // op commits, but past 300 ms (the bound here) after its due time it
        // no longer counts: a client that cannot keep the schedule shows.
        var r = new WorkloadEngine(FakeDriver.responding(20),
                new WorkloadEngine.Config(2, 1, 100, 1, 8, 0.0), new LatencyRecorder(),
                null, 300).run();

        assertEquals(0, r.errors(), "no op fails; the client is late");
        long[] due = r.outcomes().dueCommittedPerSecond();
        assertTrue(due[0] > 0 && due[0] < 40, "the first ~28 ops are on schedule: " + due[0]);
        assertEquals(0, due[1], "the ops due in second 1 are never sent");
    }

    @Test
    @Timeout(30)
    void aLateSendStillCountsInTheSecondItWasDue() throws Exception {
        // D46: a window of 1 and a 15 ms service send the ops due in second 0
        // until about 1.5 s. They commit within the 5 s bound, so all 100
        // count in second 0, not in the second they were sent.
        var r = new WorkloadEngine(FakeDriver.responding(15),
                new WorkloadEngine.Config(3, 1, 100, 1, 8, 0.0), new LatencyRecorder(),
                null, 5_000).run();

        assertTrue(r.committedPerSecond()[0] < 100, "the client runs late");
        assertEquals(100, r.outcomes().dueCommittedPerSecond()[0]);
    }

    @Test
    void aFailedOpIsNotCountedInItsDueSecond() throws Exception {
        // D46: 2 s @ 100 ops/s, bound 300 ms, writes sent in [0.9, 1.1) s are
        // swallowed: 10 due in second 0, 10 in second 1.
        var r = new WorkloadEngine(FakeDriver.responding(1).blackholing(900, 1_100),
                new WorkloadEngine.Config(2, 1, 100, 1024, 8, 0.0), new LatencyRecorder(),
                null, 300).run();

        long[] due = r.outcomes().dueCommittedPerSecond();
        assertEquals(90, due[0]);
        assertEquals(90, due[1]);
    }

    @Test
    @Timeout(30)
    void aTimedOutOpIsWarmByIntendedTimeToo() throws Exception {
        // R4 + M6 (review-O-M1 finding 4): 2 s @ 100 ops/s, warmup 1 s, bound
        // 300 ms. Writes sent in [0.9, 1.1) s are swallowed: 20 INDETERMINATE
        // ops. Only the 10 intended at >= 1 s are timed-out values; the 10
        // warmup ones stay out of latency_timedout, as warmup commits do.
        var driver = FakeDriver.responding(1).blackholing(900, 1_100);
        var cfg = new WorkloadEngine.Config(2, 1, 100, 1024, 8, 0.0);
        var rec = new LatencyRecorder();
        var r = new WorkloadEngine(driver, cfg, rec, null, 300).run();

        assertEquals(20, driver.blackholed(), "the ops intended in [0.9, 1.1) s are swallowed");
        assertEquals(20, r.outcomes().indeterminate(), "the bound ends every one of them");
        assertEquals(10, rec.timedOutCountAfterWarmup(),
                "only the ops intended at >= 1 s are post-warmup timed-out values");
    }

    @Test
    void selfMetricsExposeOccupancyAndCountersWithoutTouchingTheHotPath() throws Exception {
        // M5.3: the instrument measures itself. The gauge POLLS values the
        // engine already maintains — the per-op path gains one LongAdder
        // increment and nothing else, which is the same trade the error
        // counter beside it already makes.
        var driver = FakeDriver.responding(5);
        var cfg = new WorkloadEngine.Config(2, 0, 200, 32, 64, 0.0);
        var engine = new WorkloadEngine(driver, cfg, new gr.thesis.bench.core.LatencyRecorder());
        assertEquals(0, engine.currentInFlight(), "no window before the run starts");

        try (var metrics = gr.thesis.bench.core.HarnessMetrics.start(engine, 32)) {
            engine.run();
            String scrape = metrics.scrape();
            // Exactly the names observability/export_queries.txt declares.
            assertTrue(scrape.contains("bench_inflight_current"), scrape);
            assertTrue(scrape.contains("bench_inflight_max"), scrape);
            assertTrue(scrape.contains("bench_ops_submitted"), scrape);
            assertTrue(scrape.contains("bench_ops_failed"), scrape);
        }
        assertTrue(engine.submittedCount() > 0, "issued ops must be counted");
        assertEquals(0, engine.currentInFlight(), "the window drains before run() returns");
    }
}
