package gr.thesis.bench.core;

import org.HdrHistogram.ConcurrentHistogram;
import org.HdrHistogram.Histogram;

/**
 * Thread-safe latency recorder on real HdrHistogram (Gil Tene) — the
 * industry standard used by YCSB, Cassandra, and Kafka's own tooling.
 * Replaces the pure-JDK log-bucket stand-in (same API, ~3% error) that
 * carried the skeleton until Maven was verified; at 3 significant digits
 * every recorded value is within 0.1% of what was measured.
 *
 * Two histograms, matching what the analysis needs:
 *   all  - every sample, kept for debugging warmup behavior;
 *   warm - post-warmup only. Every reported statistic and the persisted
 *          .hlog come from THIS one — the measurement window is the only
 *          window that produces thesis figures.
 * Both hold COMMITTED ops only. A third, timedOut, holds the post-warmup ops
 * the engine's bound ended (R4): intended send to give-up time. Such an op
 * may still commit later, so each value is a lower bound (right-censored at
 * the bound) — kept apart, so the success statistics stay what they were.
 *
 * ConcurrentHistogram: wait-free recording from the driver completion
 * threads (the per-op hot path), no locks, no allocation per record.
 * Auto-resizing, because CO-corrected latencies during a long stall can
 * reach tens of seconds and a fixed ceiling would throw mid-run — losing
 * the exact samples a failover study exists to capture.
 */
public final class LatencyRecorder {

    private static final int SIGNIFICANT_DIGITS = 3;

    private final ConcurrentHistogram all  = new ConcurrentHistogram(SIGNIFICANT_DIGITS);
    private final ConcurrentHistogram warm = new ConcurrentHistogram(SIGNIFICANT_DIGITS);
    private final ConcurrentHistogram timedOut = new ConcurrentHistogram(SIGNIFICANT_DIGITS);

    public void record(long micros, boolean afterWarmup) {
        long v = Math.max(1, micros); // clamp sub-us artifacts of clock math
        all.recordValue(v);
        if (afterWarmup) warm.recordValue(v);
    }

    /** An op the bound ended: {@code micros} from intended send to give-up.
     *  Warmup ops are not kept: no statistic reads them. */
    public void recordTimedOut(long micros, boolean afterWarmup) {
        if (afterWarmup) timedOut.recordValue(Math.max(1, micros));
    }

    /** Percentile over post-warmup samples only (the measurement window).
     *  p in [0,100]; p=100 is the exact observed maximum. */
    public long percentileMicros(double p) {
        return warm.getValueAtPercentile(p);
    }

    /** TRUE arithmetic mean over post-warmup samples — the one statistic
     *  tail events always move (replaces the old avg=p50 placeholder). */
    public double meanMicros() {
        return warm.getMean();
    }

    public long countAfterWarmup() {
        return warm.getTotalCount();
    }

    /** Copy of the post-warmup histogram — the input to methodology §3's
     *  pooling (per-run histograms are MERGED via Histogram.add, never
     *  percentile-averaged) and to the persisted latency.hlog. A copy, so
     *  no caller can mutate the recorder's live state. */
    public Histogram warmSnapshot() {
        return warm.copy();
    }

    /** Percentile over committed AND timed-out post-warmup ops: R4's
     *  headline tail (p99_all). The timed-out values are lower bounds, so the
     *  result is a lower bound on the true percentile. Results time only. */
    public long percentileAllMicros(double p) {
        Histogram merged = warm.copy();
        merged.add(timedOut);
        return merged.getValueAtPercentile(p);
    }

    public long timedOutCountAfterWarmup() {
        return timedOut.getTotalCount();
    }

    /** Copy of the post-warmup timed-out histogram (latency_timedout.hlog). */
    public Histogram timedOutSnapshot() {
        return timedOut.copy();
    }
}
