package gr.thesis.bench.results;

import gr.thesis.bench.core.Scenario;
import gr.thesis.bench.core.SystemUnderTest;
import gr.thesis.bench.core.WorkloadEngine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

/**
 * Writes the EXACT output contract the existing pipeline consumes:
 *   <root>/<system>/<scenario>/size<N>/<runId>/throughput.csv   (t_off,ops_per_sec)
 *   <root>/<system>/<scenario>/size<N>/<runId>/latency.csv      (metric,value_us)
 *   <root>/<system>/<scenario>/size<N>/<runId>/manifest.json
 *
 * Rationale: analyse.py (order-statistic CIs, Mann-Whitney U) and the React
 * visualizer were reviewed across multiple sessions and are trusted; the
 * harness replaces how numbers are PRODUCED, never how they are analysed.
 *
 * The run identity includes clusterSize in the PATH - v6's scalability
 * cells were silently skipped because size-5 runs collided with size-3
 * paths and the idempotency check ate them. Here the collision cannot
 * be expressed.
 */
public final class CsvResultsWriter {

    /** R7: a run whose non-committed fraction reaches this is failed. The
     *  same 1 % as ValidityChecker.BASELINE_ERROR_RATE_MAX (PROVISIONAL). */
    private static final double NON_COMMITTED_MAX = 0.01;

    /**
     * @param lossPercent packet-loss SEVERITY, which D14 makes a swept
     *        workload factor (5% and 30%) rather than a hidden constant. It
     *        is part of cell IDENTITY, not decoration: without it two
     *        severities of the same scenario resolve to one directory and
     *        one config_hash, so the second run silently OVERWRITES the
     *        first and {@code MatrixRunner.alreadyComplete} then skips it —
     *        the v6 collision class this record exists to make
     *        inexpressible. Meaningful only for PACKET_LOSS; the 5-arg
     *        constructor supplies 0 for every other scenario.
     */
    public record RunIdentity(SystemUnderTest system, Scenario scenario,
                              int clusterSize, double conflictRatio, int lossPercent,
                              String runId, String variant) {
        public RunIdentity {
            // The ratio becomes a path segment (c<percent>). A non-whole
            // percent would render the same segment as its rounding neighbor
            // (0.025 and 0.02 both -> "c2") and silently MERGE two different
            // cells — the v6 path-collision class. Fail closed instead.
            double pct = conflictRatio * 100.0;
            if (!(pct >= 0.0 && pct <= 100.0) || Math.abs(pct - Math.round(pct)) > 1e-9) {
                throw new IllegalArgumentException(
                        "conflictRatio must be a whole percent in [0,1], got " + conflictRatio);
            }
            // Severity is required exactly where it means something and
            // refused everywhere else: an unset PACKET_LOSS severity is the
            // F53 ambiguity again, and a severity on a leader_kill run would
            // put a meaningless segment in the results tree.
            if (scenario == Scenario.PACKET_LOSS) {
                if (lossPercent < 1 || lossPercent > 100) {
                    throw new IllegalArgumentException(
                            "PACKET_LOSS needs a severity in [1,100], got " + lossPercent);
                }
            } else if (lossPercent != 0) {
                throw new IllegalArgumentException(
                        scenario + " carries no packet-loss severity, got " + lossPercent);
            }
            // F21: the manifest is assembled by string formatting, so a runId
            // containing a quote or backslash would emit BROKEN JSON that
            // every downstream reader then fails on. Main guards its own
            // remote-run flag, but campaign-run generates ids itself and was
            // unguarded — the constraint belongs HERE, on the identity, where
            // no caller can route around it.
            // Hyphens separate a plan run_id's parts (etcd-n3-r75-nofsync-b3);
            // never leading, trailing or doubled, and still nothing to escape.
            if (!runId.matches("[a-z0-9]+(-[a-z0-9]+)*")) {
                throw new IllegalArgumentException(
                        "runId must be lowercase letters, digits and single inner hyphens"
                                + " (it is a path segment and an unescaped JSON value), got: "
                                + runId);
            }
            // A variant (durability-routing, E2) is one more path segment:
            // the same rule, plus the underscore of round_robin.
            if (variant != null && !variant.matches("[a-z][a-z0-9_-]*")) {
                throw new IllegalArgumentException(
                        "variant must be one lowercase path segment, got: " + variant);
            }
        }

        /** Every non-PACKET_LOSS cell: severity is not applicable. */
        public RunIdentity(SystemUnderTest system, Scenario scenario,
                           int clusterSize, double conflictRatio, String runId) {
            this(system, scenario, clusterSize, conflictRatio, 0, runId);
        }

        public RunIdentity(SystemUnderTest system, Scenario scenario,
                           int clusterSize, double conflictRatio, int lossPercent,
                           String runId) {
            this(system, scenario, clusterSize, conflictRatio, lossPercent, runId, null);
        }

        /**
         * .../<system>/<scenario>/size<N>[/c<percent>][/loss<percent>]/<runId>
         * The c-segment appears only for conflict runs (c > 0): the five
         * non-Paxi systems never sweep conflict, so their tree (and the
         * committed M0 reference results) keeps its layout; a c>0 run can
         * never collide with a c=0 run because the extra segment differs.
         * The loss-segment follows exactly that rule for D14's severity
         * sweep and appears only on PACKET_LOSS cells, so every other
         * scenario's tree stays byte-identical to before. The variant segment
         * (/<durability>-<routing>) follows the same rule: only a
         * non-default variant has one.
         */
        public Path dir(Path root) {
            Path p = root.resolve(system.name().toLowerCase())
                         .resolve(scenario.name().toLowerCase())
                         .resolve("size" + clusterSize);
            if (conflictRatio > 0.0) {
                p = p.resolve("c" + Math.round(conflictRatio * 100.0));
            }
            if (lossPercent > 0) {
                p = p.resolve("loss" + lossPercent);
            }
            if (variant != null) {
                p = p.resolve(variant);
            }
            return p.resolve(runId);
        }
    }

    /**
     * @param environment "local" (dev laptop), "compose" (the fake cloud,
     *                    from the inventory's ENVIRONMENT) — both NEVER
     *                    thesis data; analysis filters them out — or
     *                    "aws" or "hetzner" (a real cluster).
     * @param imageRef    digest-pinned image the cluster ran, or null when
     *                    unknown (endpoint-run against a cluster we didn't
     *                    start) — an honest null, never a guessed value.
     */
    public void write(Path root, RunIdentity id, WorkloadEngine.Result r,
                      WorkloadEngine.Config cfg, String environment, String imageRef,
                      Instant started, Instant ended) throws IOException {
        final int durationSecs = cfg.durationSecs();
        final int warmupSecs = cfg.warmupSecs();
        Path dir = id.dir(root);
        Files.createDirectories(dir);
        // The manifest is written last and vouches for every file beside it:
        // an earlier write's must not survive a write that fails (CR-5).
        Files.deleteIfExists(dir.resolve("manifest.json"));

        // Every second of the configured run window is written, ZEROS
        // INCLUDED — a zero-commit second is stall evidence the fault
        // analysis needs, never noise to drop. Only the drain-buffer tail
        // (t >= duration, completions that landed after the load stopped)
        // is filtered to nonzero.
        StringBuilder tp = new StringBuilder();
        long[] ps = r.committedPerSecond();
        for (int t = 0; t < ps.length; t++) {
            if (t < durationSecs || ps[t] > 0) tp.append(t).append(',').append(ps[t]).append('\n');
        }
        Files.writeString(dir.resolve("throughput.csv"), tp.toString());

        // R6: the same second buckets, split by outcome class. A file of its
        // own, so throughput.csv keeps the two columns its readers parse.
        // due_committed (D46) is by the second an op was DUE: the input of
        // the rate_adherence gate.
        var o = r.outcomes();
        StringBuilder oc = new StringBuilder("t_off,committed,rejected,indeterminate,due_committed\n");
        for (int t = 0; t < ps.length; t++) {
            long rej = t < o.rejectedPerSecond().length ? o.rejectedPerSecond()[t] : 0;
            long ind = t < o.indeterminatePerSecond().length ? o.indeterminatePerSecond()[t] : 0;
            if (t < durationSecs || ps[t] + rej + ind > 0) {
                oc.append(t).append(',').append(ps[t]).append(',').append(rej)
                  .append(',').append(ind)
                  .append(',').append(at(o.dueCommittedPerSecond(), t)).append('\n');
            }
        }
        Files.writeString(dir.resolve("outcomes.csv"), oc.toString());

        var lat = r.latencies();
        String latencyCsv = "metric,value_us\n"
                + "avg,"   + Math.round(lat.meanMicros()) + "\n" // TRUE mean (P1.3)
                + "p50,"   + lat.percentileMicros(50.0) + "\n"
                + "p95,"   + lat.percentileMicros(95.0) + "\n"
                + "p99,"   + lat.percentileMicros(99.0) + "\n"
                + "p99_9," + lat.percentileMicros(99.9) + "\n"
                + "max,"   + lat.percentileMicros(100.0) + "\n";
        Files.writeString(dir.resolve("latency.csv"), latencyCsv);

        // Full post-warmup histogram in standard .hlog format (readable by
        // HdrHistogram tooling and analyse.py v2). This is what makes the
        // methodology's pooled-distribution analysis (§3: merge histograms,
        // never average percentiles) possible — latency.csv above is a
        // human-readable summary, latency.hlog is the analysis input.
        writeHlog(dir.resolve("latency.hlog"),
                "consensus-bench post-warmup latency, unit=microseconds",
                lat.warmSnapshot(), started, ended, warmupSecs);
        // R4: the ops the engine's bound ended, intended -> give-up time.
        // Each value is a lower bound (right-censored at the bound). Pooled
        // with latency.hlog it gives the headline tail (p99_all below).
        writeHlog(dir.resolve("latency_timedout.hlog"),
                "consensus-bench post-warmup timed-out ops, intended to give-up time"
                        + " (lower bounds), unit=microseconds",
                lat.timedOutSnapshot(), started, ended, warmupSecs);

        long opsAfterWarmup = lat.countAfterWarmup();
        // error_rate is the whole-run failure fraction of the ISSUED ops
        // (committed + failed); kept as a field, it no longer decides status.
        // The outcome count, not the bucket sum: a commit outside the bucket
        // array is still a commit (one committed total per manifest).
        long attempts = r.outcomes().committed() + r.errors();
        double errorRate = attempts == 0 ? 0.0 : r.errors() / (double) attempts;
        // R7 (F6): the non-committed fraction of the scheduled ops in the
        // measurement window [warmup, end): every op except those that ended
        // in a warmup second. An op never sent did not commit either
        // (review-O-M1 finding 7), so a stall at the end cannot hide in the
        // backlog; an op with no completion second stays in the window.
        long warmOk = 0, warmFailed = 0;
        for (int t = 0; t < warmupSecs; t++) {
            warmOk += at(ps, t);
            warmFailed += at(o.rejectedPerSecond(), t) + at(o.indeterminatePerSecond(), t);
        }
        long failedInWindow = o.rejected() + o.indeterminate() + o.unsent() - warmFailed;
        long scheduledInWindow = o.committed() - warmOk + failedInWindow;
        Double nonCommitted = scheduledInWindow <= 0 ? null
                : round6(failedInWindow / (double) scheduledInWindow);

        // Fault instrumentation (P1.4): explicit nulls for baseline runs —
        // an absent measurement is null, never zero.
        String faultAt = "null", failover = "null", censored = "null";
        boolean faultFired = r.events() != null && r.events().faultMarkMillis().isPresent();
        boolean failoverResolved = false;
        if (faultFired) {
            faultAt = Long.toString(r.events().faultMarkMillis().getAsLong());
            failoverResolved = r.events().failoverMillis().isPresent();
            failover = failoverResolved
                    ? Long.toString(r.events().failoverMillis().getAsLong()) : "null";
            // R8: true when the client's full window, not the system, held
            // the first commit after the mark back (F7).
            censored = r.events().failoverCensored().map(String::valueOf).orElse("null");
        }
        // F70: the EventLog drops silently past capacity and only COUNTS the
        // drops — a number that, until now, no production code read. It is
        // written here because it is the single fact that separates two
        // opposite readings of the same manifest, and null (not 0) when there
        // was no event log: a baseline run did not measure zero drops, it did
        // not measure drops at all.
        String eventsDropped = r.events() == null ? "null" : Long.toString(r.events().dropped());

        // F50: a fault-scenario run that cannot evidence its fault is VOID as
        // that scenario, however clean the measurement looks. The mark is
        // stamped only after FaultInjector.apply() RETURNS, so "mark present"
        // <=> "the fault demonstrably fired"; its absence means the injection
        // threw, or stalled past the runner's join, and what was actually
        // measured is an undisturbed cluster wearing a leader_kill label.
        // Recording that here — rather than in the caller — is what makes the
        // campaign's resume check, the ValidityChecker and analyse.py all read
        // one truth, and keeps the trap disarmed for any future caller.
        boolean faultNeverFired = id.scenario() != Scenario.BASELINE && !faultFired;

        // F70, the same principle one layer down: a fault run whose event
        // record OVERFLOWED cannot distinguish "the system never recovered"
        // (a real, preregistered result — the F26 paxi wedge) from "we lost
        // the commit that proves it did". Both write failover_ms: null.
        // The rule is deliberately narrow — drops alone do not void a run:
        // if the recovery commit was recorded BEFORE the buffer filled, the
        // failover number is real and discarding it would throw away a good
        // measurement to punish a late overflow. Only the combination
        // "fault fired + evidence dropped + no failover resolved" is void.
        boolean faultEvidenceLost = id.scenario() != Scenario.BASELINE
                && faultFired && !failoverResolved
                && r.events().dropped() > 0;
        // R7: a fault run is judged before its fault only; failures after
        // the mark are the fault's own evidence, never a failure criterion
        // (the Paxos wedge fails half its ops by design, N1).
        Double preMark = id.scenario() != Scenario.BASELINE && faultFired
                ? preMarkNonCommitted(ps, o, warmupSecs, r.events().faultMarkMillis().getAsLong())
                : null;
        // No op in the judged window is no evidence, not clean data
        // (coordinator decision 2): e.g. a kill at or before the warmup end.
        Double judged = id.scenario() == Scenario.BASELINE ? nonCommitted : preMark;
        String status = (opsAfterWarmup > 0
                && judged != null && judged < NON_COMMITTED_MAX
                && !faultNeverFired && !faultEvidenceLost)
                ? "complete" : "failed";

        String manifest = """
                {
                  "system": "%s",
                  "scenario": "%s",
                  "cluster_size": %d,
                  "conflict_ratio": %s,
                  "key_seed": %d,
                  "run_id": "%s",
                  "environment": "%s",
                  "image": %s,
                  "harness_version": "%s",
                  "config_hash": "%s",
                  "started_at": "%s",
                  "ended_at": "%s",
                  "duration_secs": %d,
                  "warmup_secs": %d,
                  "rate_ops_s": %d,
                  "window": %d,
                  "value_size_bytes": %d,
                  "ops_after_warmup": %d,
                  "errors": %d,
                  "error_rate": %s,
                  "non_committed_rate": %s,
                  "pre_mark_non_committed_rate": %s,
                  "committed": %d,
                  "rejected": %d,
                  "indeterminate": %d,
                  "omitted_by_schedule": %d,
                  "timed_out_after_warmup": %d,
                  "p50_warmup_last30_us": %s,
                  "p50_measure_first30_us": %s,
                  "p99_success": %s,
                  "p50_all": %s,
                  "p99_all": %s,
                  "send_delay_p50_us": %s,
                  "send_delay_p99_us": %s,
                  "p50_from_send_us": %s,%s
                  "loss_percent": %s,
                  "fault_injected_at_ms": %s,
                  "failover_ms": %s,
                  "failover_censored": %s,
                  "events_dropped": %s,
                  "status": "%s",
                  "harness": "consensus-bench-java"
                }
                """.formatted(id.system().name().toLowerCase(),
                              id.scenario().name().toLowerCase(),
                              id.clusterSize(),
                              String.format(java.util.Locale.ROOT, "%.2f", id.conflictRatio()),
                              // The keys issued are a pure function of it
                              // (WorkloadEngine.keyFor); not in config_hash:
                              // it names a replicate, not the cell.
                              cfg.keySeed(),
                              id.runId(),
                              environment,
                              imageRef == null ? "null" : "\"" + imageRef + "\"",
                              harnessVersion(),
                              configHash(id, cfg, imageRef),
                              started, ended, durationSecs, warmupSecs,
                              cfg.targetRatePerSec(), cfg.maxInFlight(), cfg.valueSizeBytes(),
                              opsAfterWarmup, r.errors(),
                              String.format(java.util.Locale.ROOT, "%.4f", errorRate),
                              rate6(nonCommitted), rate6(preMark),
                              // R6: whole-run count per outcome class;
                              // omitted_by_schedule is the UNSENT class (M4).
                              // R4: p99 in us, success-only; p50 and p99 merged.
                              r.outcomes().committed(), r.outcomes().rejected(),
                              r.outcomes().indeterminate(), r.outcomes().unsent(),
                              lat.timedOutCountAfterWarmup(),
                              // PLAN 5.5 step 4: null unless the whole window
                              // lies in its phase and holds an op that
                              // committed or timed out.
                              edgeMedian(lat.warmupTailMedianMicros(),
                                      warmupSecs >= lat.edgeSecs()),
                              edgeMedian(lat.measureHeadMedianMicros(),
                                      durationSecs - warmupSecs >= lat.edgeSecs()),
                              // Absent, not zero, when the histogram is empty.
                              lat.countAfterWarmup() == 0 ? "null"
                                      : Long.toString(lat.percentileMicros(99.0)),
                              allPercentile(lat, 50.0), allPercentile(lat, 99.0),
                              // G3: what the open-loop clock adds to the
                              // latency, and the median without it.
                              orNull(lat.sendDelayMicros(50.0)), orNull(lat.sendDelayMicros(99.0)),
                              orNull(lat.fromSendMicros(50.0)),
                              // R6: absent, not null, while a class is empty.
                              firstCause("first_cause_rejected", o.firstRejected())
                                      + firstCause("first_cause_indeterminate",
                                              o.firstIndeterminate()),
                              // Absent, not zero, where severity has no meaning.
                              id.lossPercent() > 0 ? Integer.toString(id.lossPercent()) : "null",
                              faultAt, failover, censored, eventsDropped,
                              status);
        Files.writeString(dir.resolve("manifest.json"), manifest);
    }

    /**
     * R7: the non-committed fraction of the ops that ended in completion
     * seconds [warmup, mark second), from the per-second outcome buckets.
     * Null when that window holds no op (a mark at or before the warmup end).
     */
    private static Double preMarkNonCommitted(long[] committedPerSecond,
                                              WorkloadEngine.Outcomes o,
                                              int warmupSecs, long markMillis) {
        long ok = 0, failed = 0;
        for (int t = warmupSecs; t < markMillis / 1_000; t++) {
            ok += at(committedPerSecond, t);
            failed += at(o.rejectedPerSecond(), t) + at(o.indeterminatePerSecond(), t);
        }
        return ok + failed == 0 ? null : round6(failed / (double) (ok + failed));
    }

    private static String edgeMedian(java.util.OptionalLong median, boolean wholeWindow) {
        return wholeWindow ? orNull(median) : "null";
    }

    /** A value as the manifest writes it; absent stays null, never zero. */
    private static String orNull(java.util.OptionalLong v) {
        return v.isPresent() ? Long.toString(v.getAsLong()) : "null";
    }

    private static long at(long[] perSecond, int t) {
        return t < perSecond.length ? perSecond[t] : 0;
    }

    /** A percentile of the all-outcomes histogram (committed + timed out,
     *  R4) in us; null when both are empty (absent, not zero). */
    private static String allPercentile(gr.thesis.bench.core.LatencyRecorder lat, double p) {
        return lat.countAfterWarmup() + lat.timedOutCountAfterWarmup() == 0 ? "null"
                : Long.toString(lat.percentileAllMicros(p));
    }

    /** A fraction rounded to the 6 decimals the manifest writes. Status
     *  judges this value, so it and the validity gate, which reads the
     *  manifest, judge the same number (review-B1 S3). */
    private static double round6(double v) {
        return Math.round(v * 1e6) / 1e6;
    }

    /** A fraction as the manifest writes it; null stays null (absent, not zero). */
    private static String rate6(Double v) {
        return v == null ? "null" : String.format(java.util.Locale.ROOT, "%.6f", v);
    }

    /** The manifest line of a class's first cause, or "" while it is empty.
     *  The innermost cause is written (class + message): the completion and
     *  OpFailure wrappers would spend the 200 chars (review-B1 S1). */
    private static String firstCause(String key, Throwable cause) {
        if (cause == null) return "";
        Throwable inner = cause;
        while ((inner instanceof java.util.concurrent.CompletionException
                || inner instanceof java.util.concurrent.ExecutionException
                || inner instanceof gr.thesis.bench.driver.OpFailure)
                && inner.getCause() != null) {
            inner = inner.getCause();
        }
        return "\n  \"" + key + "\": " + jsonString(String.valueOf(inner)) + ",";
    }

    /** A JSON string literal of at most 200 chars of {@code s}: quote and
     *  backslash escaped, every control char as \\u00XX, so no driver
     *  message can break the hand-assembled manifest (F21's class). */
    private static String jsonString(String s) {
        int end = Math.min(s.length(), 200);
        if (end < s.length() && Character.isHighSurrogate(s.charAt(end - 1))) end--;
        StringBuilder b = new StringBuilder(end + 2).append('"');
        for (int i = 0; i < end; i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (Character.isISOControl(c)) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    /** One post-warmup histogram in standard .hlog format. A PrintStream
     *  swallows every write error, so it is asked after the close: a cut
     *  histogram must fail the run, not hide in a complete one (CR-5). */
    private static void writeHlog(Path file, String comment, org.HdrHistogram.Histogram h,
                                  Instant started, Instant ended, int warmupSecs)
            throws IOException {
        var hlogStream = new java.io.PrintStream(Files.newOutputStream(file));
        try (hlogStream) {
            var w = new org.HdrHistogram.HistogramLogWriter(hlogStream);
            w.outputComment(comment);
            w.outputLogFormatVersion();
            w.outputStartTime(started.toEpochMilli());
            w.outputLegend();
            w.outputIntervalHistogram(
                    started.getEpochSecond() + warmupSecs,   // measurement start
                    ended.getEpochSecond(),                  // run end
                    h);
        }
        if (hlogStream.checkError()) {
            throw new IOException("could not write the whole histogram (disk full?): " + file);
        }
    }

    /** Implementation-Version from the shaded jar's manifest; "dev" when
     *  running from classes (tests, IDE) — an honest tag, not a guess.
     *  Public because HotStuff's manifest is assembled OUTSIDE this class
     *  (its metrics come from log parsing, not the engine) and was, until
     *  F58, the only cell shape missing these two reproducibility fields. */
    public static String harnessVersion() {
        String v = CsvResultsWriter.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }

    /**
     * 12 hex chars of SHA-256 over every input that defines the cell —
     * methodology §1's "configuration hash, making any cell individually
     * reproducible": two runs with the same hash ran the same experiment.
     * Canonical '|'-joined string, so any param change changes the hash.
     */
    public static String configHash(RunIdentity id, WorkloadEngine.Config cfg, String imageRef) {
        String canonical = String.join("|",
                id.system().name(), id.scenario().name(),
                Integer.toString(id.clusterSize()), Double.toString(id.conflictRatio()),
                // D14/F53: without severity, a 5% and a 30% packet_loss cell
                // hash identically and §1's "any cell individually
                // reproducible" is false for that scenario.
                Integer.toString(id.lossPercent()),
                Integer.toString(cfg.durationSecs()), Integer.toString(cfg.warmupSecs()),
                Long.toString(cfg.targetRatePerSec()), Integer.toString(cfg.maxInFlight()),
                Integer.toString(cfg.valueSizeBytes()),
                imageRef == null ? "unknown" : imageRef);
        // Q2: a durability/routing variant (E2) is another experiment, so it
        // hashes apart; a default run has no variant and keeps its old hash,
        // as it keeps its old path.
        if (id.variant() != null) {
            canonical += "|" + id.variant();
        }
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(12);
            for (int i = 0; i < 6; i++) hex.append(String.format("%02x", d[i]));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e); // JVM-guaranteed algorithm
        }
    }
}
