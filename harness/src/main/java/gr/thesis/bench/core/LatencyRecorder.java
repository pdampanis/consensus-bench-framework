package gr.thesis.bench.core;

import org.HdrHistogram.ConcurrentHistogram;
import org.HdrHistogram.Histogram;

import java.util.OptionalLong;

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
 * Two edge histograms around the warmup end, by intended send time (PLAN
 * 5.5 step 4: is the warmup long enough?):
 *   warmupTail  - the last {@link #EDGE_SECS} s of warmup, [warmup - 30 s, warmup);
 *   measureHead - the first {@link #EDGE_SECS} s of measurement, [warmup, warmup + 30 s).
 * all and warm hold COMMITTED ops only; the edge windows hold committed AND
 * timed-out ops (each timed-out op at its timedOut value below, as p50_all
 * does for the measurement window), so a warmup tail whose ops time out
 * shows as drift instead of a median of its survivors (review-B-P6 L1).
 * A fifth, timedOut, holds the post-warmup ops
 * the engine's bound ended (R4): intended send to give-up time. Such an op
 * may still commit later, so each value is a lower bound (right-censored at
 * the bound) — kept apart, so the success statistics stay what they were.
 * Two more split the latency of the ops in warm at the real send (G3, 26 Dec
 * 2026): sendDelay (planned moment to real send: the schedule thread's wake
 * lag, and any wait for the window) and fromSend (real send to completion,
 * what a tool that times from its own send reports). No reported latency
 * comes from them.
 *
 * ConcurrentHistogram: wait-free recording from the driver completion
 * threads (the per-op hot path), no locks, no allocation per record.
 * Auto-resizing, because CO-corrected latencies during a long stall can
 * reach tens of seconds and a fixed ceiling would throw mid-run — losing
 * the exact samples a failover study exists to capture.
 */
public final class LatencyRecorder {

    private static final int SIGNIFICANT_DIGITS = 3;

    /** The length of each edge window (PLAN 5.5 step 4). */
    public static final int EDGE_SECS = 30;

    private final ConcurrentHistogram all  = new ConcurrentHistogram(SIGNIFICANT_DIGITS);
    private final ConcurrentHistogram warm = new ConcurrentHistogram(SIGNIFICANT_DIGITS);
    private final ConcurrentHistogram timedOut = new ConcurrentHistogram(SIGNIFICANT_DIGITS);
    private final ConcurrentHistogram warmupTail = new ConcurrentHistogram(SIGNIFICANT_DIGITS);
    private final ConcurrentHistogram measureHead = new ConcurrentHistogram(SIGNIFICANT_DIGITS);
    private final ConcurrentHistogram sendDelay = new ConcurrentHistogram(SIGNIFICANT_DIGITS);
    private final ConcurrentHistogram fromSend = new ConcurrentHistogram(SIGNIFICANT_DIGITS);
    private final int edgeSecs;
    private final long edgeNanos;

    public LatencyRecorder() {
        this(EDGE_SECS);
    }

    /** Tests shorten the edge windows so a run that fills them stays short. */
    LatencyRecorder(int edgeSecs) {
        this.edgeSecs = edgeSecs;
        this.edgeNanos = edgeSecs * 1_000_000_000L;
    }

    /** A committed op, by its INTENDED send time relative to the warmup end
     *  (negative = warmup): measured when at or after it, and in an edge
     *  window when within {@link #edgeSecs()} of it. The engine's one call. */
    public void recordAt(long micros, long sinceWarmupEndNanos) {
        record(micros, sinceWarmupEndNanos >= 0);
        recordEdge(micros, sinceWarmupEndNanos);
    }

    /** A timed-out op, by its intended send time relative to the warmup end:
     *  what {@link #recordTimedOut} keeps, and its edge window, warmup ops
     *  included. The engine's one call for a timed-out op. */
    public void recordTimedOutAt(long micros, long sinceWarmupEndNanos) {
        recordTimedOut(micros, sinceWarmupEndNanos >= 0);
        recordEdge(micros, sinceWarmupEndNanos);
    }

    /** The two parts of a committed op's {@link #recordAt} latency, post-warmup
     *  only: planned moment to real send, and real send to completion. */
    public void recordSendAt(long sendDelayMicros, long fromSendMicros, long sinceWarmupEndNanos) {
        if (sinceWarmupEndNanos < 0) return;
        sendDelay.recordValue(Math.max(0, sendDelayMicros));
        fromSend.recordValue(Math.max(1, fromSendMicros));
    }

    private void recordEdge(long micros, long sinceWarmupEndNanos) {
        if (sinceWarmupEndNanos < -edgeNanos || sinceWarmupEndNanos >= edgeNanos) return;
        (sinceWarmupEndNanos < 0 ? warmupTail : measureHead).recordValue(Math.max(1, micros));
    }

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

    public int edgeSecs() {
        return edgeSecs;
    }

    /** Median of the last {@link #edgeSecs()} s of warmup (committed and
     *  timed-out ops); empty when no op sent then ended so. */
    public OptionalLong warmupTailMedianMicros() {
        return median(warmupTail);
    }

    /** Median of the first {@link #edgeSecs()} s of measurement (committed
     *  and timed-out ops); empty when no op sent then ended so. */
    public OptionalLong measureHeadMedianMicros() {
        return median(measureHead);
    }

    /** Percentile of the planned moment to real send delay of the committed
     *  post-warmup ops; empty when there is none. */
    public OptionalLong sendDelayMicros(double p) {
        return percentile(sendDelay, p);
    }

    /** Percentile of their real send to completion time; empty when there is none. */
    public OptionalLong fromSendMicros(double p) {
        return percentile(fromSend, p);
    }

    private static OptionalLong median(Histogram h) {
        return percentile(h, 50.0);
    }

    private static OptionalLong percentile(Histogram h, double p) {
        return h.getTotalCount() == 0 ? OptionalLong.empty()
                : OptionalLong.of(h.getValueAtPercentile(p));
    }

    /** Copy of the post-warmup timed-out histogram (latency_timedout.hlog). */
    public Histogram timedOutSnapshot() {
        return timedOut.copy();
    }
}
