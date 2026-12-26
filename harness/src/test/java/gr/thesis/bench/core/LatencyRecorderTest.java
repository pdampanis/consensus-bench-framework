package gr.thesis.bench.core;

import org.HdrHistogram.Histogram;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1.3: the recorder is now real HdrHistogram (3 significant digits — every
 * value is within 0.1% of what was recorded; the pure-JDK stand-in was ~3%).
 * These tests pin the properties the thesis statistics depend on:
 *  - deterministic, tight percentiles on a known sample set;
 *  - a TRUE mean (the old avg=p50 placeholder actively hid skew — mean is
 *    the one moment tail events move);
 *  - a full post-warmup histogram snapshot, because methodology §3 pools
 *    per-run histograms (never averages percentiles) — impossible from
 *    point percentiles.
 */
class LatencyRecorderTest {

    /** 3-significant-digit precision: value within 0.1% + 1 unit. */
    private static void assertWithinPrecision(long expected, long actual, String what) {
        double tol = expected / 1000.0 + 1;
        assertTrue(Math.abs(actual - expected) <= tol,
                what + ": expected ~" + expected + ", got " + actual);
    }

    @Test
    void percentilesAreExactOnAKnownSampleSet() {
        var rec = new LatencyRecorder();
        for (long v = 1; v <= 10_000; v++) rec.record(v, true); // uniform 1..10000 us
        assertEquals(10_000, rec.countAfterWarmup());
        assertWithinPrecision(5_000, rec.percentileMicros(50), "p50");
        assertWithinPrecision(9_500, rec.percentileMicros(95), "p95");
        assertWithinPrecision(9_900, rec.percentileMicros(99), "p99");
        assertWithinPrecision(10_000, rec.percentileMicros(100), "max");
    }

    @Test
    void meanIsTrueMeanNotMedian() {
        // 999 fast ops + 1 catastrophic one: the median ignores the outlier,
        // the mean must not. true mean = (999*100 + 1_000_000)/1000 = 1099.9
        var rec = new LatencyRecorder();
        for (int i = 0; i < 999; i++) rec.record(100, true);
        rec.record(1_000_000, true);

        assertWithinPrecision(100, rec.percentileMicros(50), "p50");
        double mean = rec.meanMicros();
        assertTrue(Math.abs(mean - 1_099.9) < 15, "true mean expected ~1099.9, got " + mean);
        assertTrue(mean > 5 * rec.percentileMicros(50), "mean must expose the skew p50 hides");
    }

    @Test
    void warmupSamplesStayOutOfEveryStatistic() {
        var rec = new LatencyRecorder();
        rec.record(1_000_000, false); // warmup outlier
        for (int i = 0; i < 100; i++) rec.record(200, true);

        assertEquals(100, rec.countAfterWarmup());
        assertWithinPrecision(200, rec.percentileMicros(100), "max excludes warmup");
        assertTrue(rec.meanMicros() < 250, "mean excludes warmup, got " + rec.meanMicros());
    }

    @Test
    void edgeWindowsHoldTheCommittedOpsOfTheLastAndFirst30sAroundTheWarmupEnd() {
        // PLAN 5.5 step 4: the median of the last 30 s of warmup against the
        // first 30 s of measurement, by INTENDED send time relative to the
        // warmup end (negative = warmup). Each bound is half-open.
        final long s = 1_000_000_000L;
        var rec = new LatencyRecorder();
        assertEquals(30, rec.edgeSecs());
        assertTrue(rec.warmupTailMedianMicros().isEmpty(), "no op yet: no median");
        assertTrue(rec.measureHeadMedianMicros().isEmpty(), "no op yet: no median");

        rec.recordAt(500_000, -30 * s - 1);          // before the tail: warmup only
        rec.recordAt(1_000, -30 * s);                // tail
        rec.recordAt(1_000, -1);                     // tail
        rec.recordAt(1_000, -1);                     // tail
        rec.recordAt(4_000, 0);                      // head, measured
        rec.recordAt(4_000, 30 * s - 1);             // head, measured
        rec.recordAt(4_000, 30 * s - 1);             // head, measured
        rec.recordAt(900_000, 30 * s);               // after the head: measured only

        assertWithinPrecision(1_000, rec.warmupTailMedianMicros().getAsLong(), "tail p50");
        assertWithinPrecision(4_000, rec.measureHeadMedianMicros().getAsLong(), "head p50");
        // The measured statistics are what record(micros, warm) gives:
        // warm <=> sent at or after the warmup end.
        assertEquals(4, rec.countAfterWarmup());
        assertWithinPrecision(900_000, rec.percentileMicros(100), "max of the measured ops");
        assertWithinPrecision(4_000, rec.percentileMicros(50), "p50 of the measured ops");
    }

    @Test
    void timedOutOpsEnterTheEdgeWindowsAndLeaveTheMainHistogramsAsTheyWere() {
        // review-B-P6 L1: a warmup tail where most ops time out must show as
        // drift. A timed-out op enters its edge window at the value the
        // all-outcomes path uses (intended send -> give-up, a lower bound).
        var rec = new LatencyRecorder();
        rec.recordAt(1_000, -1);                     // tail: 1 commit
        rec.recordTimedOutAt(5_000_000, -2);         // tail: 2 timed out (warmup ops)
        rec.recordTimedOutAt(5_000_000, -3);
        rec.recordAt(1_000, 0);                      // head: 2 commits
        rec.recordAt(1_000, 1);
        rec.recordTimedOutAt(5_000_000, 2);          // head: 1 timed out (measured)

        assertWithinPrecision(5_000_000, rec.warmupTailMedianMicros().getAsLong(), "tail p50");
        assertWithinPrecision(1_000, rec.measureHeadMedianMicros().getAsLong(), "head p50");
        // Main histograms: as recordTimedOut(micros, warm) and record(micros, warm) left them.
        assertEquals(2, rec.countAfterWarmup());
        assertEquals(1, rec.timedOutCountAfterWarmup(), "warmup timeouts stay out of timedOut");
        assertWithinPrecision(1_000, rec.percentileMicros(100), "success max");
    }

    @Test
    void anEdgeWindowCanBeShorterForTests() {
        final long s = 1_000_000_000L;
        var rec = new LatencyRecorder(1);
        assertEquals(1, rec.edgeSecs());
        rec.recordAt(7_000, -s);
        rec.recordAt(9_000, s - 1);
        rec.recordAt(1, s);
        assertWithinPrecision(7_000, rec.warmupTailMedianMicros().getAsLong(), "tail p50");
        assertWithinPrecision(9_000, rec.measureHeadMedianMicros().getAsLong(), "head p50");
    }

    @Test
    void theSendDelayAndTheLatencyFromTheRealSendAreKeptApartFromTheReportedLatency() {
        // G3 (26 Dec 2026): the harness charges from the planned moment, the
        // native tools from the real send. The difference is recorded, so the
        // reported latency can stay as it is.
        var rec = new LatencyRecorder();
        assertTrue(rec.sendDelayMicros(50).isEmpty(), "no op yet: absent, not zero");
        assertTrue(rec.fromSendMicros(50).isEmpty(), "no op yet: absent, not zero");

        rec.recordAt(9_000, -1);
        rec.recordSendAt(8_000, 1_000, -1);          // a warmup op: not kept
        for (int i = 0; i < 99; i++) {
            rec.recordAt(1_000, i);
            rec.recordSendAt(100, 900, i);
        }
        rec.recordAt(1_000, 100);
        rec.recordSendAt(0, 1_000, 100);             // sent on the dot: a real 0

        assertWithinPrecision(100, rec.sendDelayMicros(50).getAsLong(), "send delay p50");
        assertEquals(0, rec.sendDelayMicros(0).getAsLong(), "0 is a value, not clamped to 1");
        assertWithinPrecision(900, rec.fromSendMicros(50).getAsLong(), "p50 from the real send");
        assertEquals(100, rec.countAfterWarmup(), "the reported histogram is untouched");
        assertWithinPrecision(1_000, rec.percentileMicros(50), "the reported p50 is untouched");
    }

    @Test
    void snapshotMergingEqualsPoolingTheRawSamples() {
        // The methodology's pooling path: per-run histograms are MERGED, and
        // the pooled distribution must equal a histogram of all raw samples.
        var runA = new LatencyRecorder();
        var runB = new LatencyRecorder();
        var truth = new LatencyRecorder();
        for (long v = 1; v <= 5_000; v++) { runA.record(v, true); truth.record(v, true); }
        for (long v = 100_000; v <= 104_999; v++) { runB.record(v, true); truth.record(v, true); }

        Histogram pooled = runA.warmSnapshot();
        pooled.add(runB.warmSnapshot());

        assertEquals(truth.countAfterWarmup(), pooled.getTotalCount());
        for (double p : new double[]{50, 95, 99, 99.9}) {
            assertWithinPrecision(truth.percentileMicros(p),
                    pooled.getValueAtPercentile(p), "pooled p" + p);
        }
    }
}
