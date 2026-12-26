package gr.thesis.bench.results;

import gr.thesis.bench.core.EventLog;
import gr.thesis.bench.core.LatencyRecorder;
import gr.thesis.bench.core.Scenario;
import gr.thesis.bench.core.SystemUnderTest;
import gr.thesis.bench.core.WorkloadEngine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the results contract:
 *  - P0.4: every run-window second written zeros included; error_rate;
 *    honest status.
 *  - P1.2: conflict runs path-separated + conflict_ratio field.
 *  - P1.3: true mean; latency.hlog round-trip.
 *  - P1.6: the manifest pins what methodology §1 SAYS it pins — load
 *    params, environment (local runs are never thesis data), image ref,
 *    harness version, a deterministic config hash — plus P1.4's fault
 *    timestamp and failover result.
 */
class CsvResultsWriterTest {

    @TempDir
    Path root;

    private static final CsvResultsWriter.RunIdentity ID =
            new CsvResultsWriter.RunIdentity(SystemUnderTest.ETCD, Scenario.BASELINE, 1, 0.0, "t1");
    private static final CsvResultsWriter.RunIdentity FAULT_ID =
            new CsvResultsWriter.RunIdentity(SystemUnderTest.ETCD, Scenario.LEADER_KILL, 3, 0.0, "t1");
    private static final WorkloadEngine.Config CFG =
            new WorkloadEngine.Config(10, 2, 100, 64, 256, 0.0);
    private static final String IMG = "quay.io/coreos/etcd@sha256:5a65b4c6test";

    private void writeRun(CsvResultsWriter.RunIdentity id, WorkloadEngine.Result r,
                          WorkloadEngine.Config cfg) throws IOException {
        new CsvResultsWriter().write(root, id, r, cfg, "local", IMG,
                Instant.EPOCH, Instant.EPOCH.plusSeconds(cfg.durationSecs()));
    }

    private static WorkloadEngine.Result result(long[] perSecond, long errors, int warmSamples) {
        var rec = new LatencyRecorder();
        for (int i = 0; i < warmSamples; i++) rec.record(1_000, true);
        return new WorkloadEngine.Result(perSecond, rec, errors);
    }

    private static long[] tenGoodSeconds() {
        long[] ps = new long[15];
        Arrays.fill(ps, 0, 10, 10L);
        return ps;
    }

    private String manifest(CsvResultsWriter.RunIdentity id) throws IOException {
        return Files.readString(id.dir(root).resolve("manifest.json"));
    }

    // ---- P0.4 ----

    @Test
    void everyRunSecondIsWrittenZerosIncluded() throws IOException {
        var cfg = new WorkloadEngine.Config(400, 5, 100, 64, 256, 0.0);
        long[] ps = new long[cfg.durationSecs() + 5];
        Arrays.fill(ps, 0, cfg.durationSecs(), 7L);
        ps[310] = 0;                        // stall second beyond the old warmup+300 cutoff
        ps[cfg.durationSecs() + 2] = 3;     // a late drain-buffer completion

        writeRun(ID, result(ps, 0, 100), cfg);
        Map<Integer, Long> rows = new HashMap<>();
        for (String line : Files.readAllLines(ID.dir(root).resolve("throughput.csv"))) {
            if (line.isBlank()) continue;
            String[] p = line.split(",");
            rows.put(Integer.parseInt(p[0]), Long.parseLong(p[1]));
        }

        assertEquals(0L, rows.get(310), "zero-commit second inside the run must be present");
        for (int t = 0; t < cfg.durationSecs(); t++) {
            assertTrue(rows.containsKey(t), "missing run-window second t=" + t);
        }
        assertEquals(3L, rows.get(cfg.durationSecs() + 2), "nonzero drain-buffer second kept");
        assertFalse(rows.containsKey(cfg.durationSecs() + 4), "zero drain-buffer second dropped");
    }

    @Test
    void manifestOfCleanRunIsCompleteWithZeroErrorRate() throws IOException {
        writeRun(ID, result(tenGoodSeconds(), 0, 100), CFG);
        assertTrue(manifest(ID).contains("\"status\": \"complete\""));
        assertTrue(manifest(ID).contains("\"error_rate\": 0.0000"));
    }

    @Test
    void majorityErrorRunMayNotClaimComplete() throws IOException {
        writeRun(ID, result(tenGoodSeconds(), 900, 100), CFG); // 100 commits vs 900 errors
        assertTrue(manifest(ID).contains("\"error_rate\": 0.9000"));
        assertTrue(manifest(ID).contains("\"status\": \"failed\""),
                "90% errors is a failed run, not a complete one");
    }

    @Test
    void zeroOpsRunIsFailed() throws IOException {
        writeRun(ID, result(new long[15], 0, 0), CFG);
        assertTrue(manifest(ID).contains("\"status\": \"failed\""));
    }

    // ---- P1.2 ----

    @Test
    void conflictRunGetsItsOwnPathSegmentAndManifestField() throws IOException {
        var id = new CsvResultsWriter.RunIdentity(
                SystemUnderTest.PAXOS, Scenario.BASELINE, 3, 0.10, "t1");
        assertTrue(id.dir(root).toString().endsWith("paxos/baseline/size3/c10/t1"),
                "conflict runs must be path-separated: " + id.dir(root));

        writeRun(id, result(tenGoodSeconds(), 0, 100), CFG);
        assertTrue(manifest(id).contains("\"conflict_ratio\": 0.10"));
    }

    @Test
    void zeroConflictKeepsTheLegacyPathShape() {
        assertTrue(ID.dir(root).toString().endsWith("etcd/baseline/size1/t1"),
                "unexpected path: " + ID.dir(root));
    }

    @Test
    void nonWholePercentConflictRatioFailsClosed() {
        assertThrows(IllegalArgumentException.class,
                () -> new CsvResultsWriter.RunIdentity(
                        SystemUnderTest.PAXOS, Scenario.BASELINE, 3, 0.025, "t1"));
    }

    // ---- P1.3 ----

    @Test
    void latencyCsvCarriesTrueMeanNotTheP50Placeholder() throws IOException {
        var rec = new LatencyRecorder();
        for (int i = 0; i < 999; i++) rec.record(100, true);
        rec.record(1_000_000, true);

        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, 0), CFG);
        String latency = Files.readString(ID.dir(root).resolve("latency.csv"));

        long avg = Long.parseLong(latency.lines()
                .filter(l -> l.startsWith("avg,")).findFirst().orElseThrow().split(",")[1]);
        long p50 = Long.parseLong(latency.lines()
                .filter(l -> l.startsWith("p50,")).findFirst().orElseThrow().split(",")[1]);
        assertTrue(Math.abs(avg - 1_100) < 20, "avg must be the true mean, got " + avg);
        assertTrue(avg > 5 * p50, "avg==p50 placeholder is back: avg=" + avg + " p50=" + p50);
    }

    @Test
    void fullHistogramIsPersistedAndReadsBack() throws IOException {
        var rec = new LatencyRecorder();
        for (long v = 1; v <= 1_000; v++) rec.record(v, true);

        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, 0), CFG);

        var hlog = ID.dir(root).resolve("latency.hlog");
        assertTrue(Files.exists(hlog), "latency.hlog must be written beside the CSVs");
        try (var reader = new org.HdrHistogram.HistogramLogReader(hlog.toFile())) {
            var h = (org.HdrHistogram.Histogram) reader.nextIntervalHistogram();
            assertEquals(1_000, h.getTotalCount(), "re-read histogram carries every sample");
            assertTrue(Math.abs(h.getValueAtPercentile(50) - 500) <= 2,
                    "re-read p50 ~500, got " + h.getValueAtPercentile(50));
        }
    }

    @Test
    void aHistogramCutByAFullDiskFailsTheRunAndLeavesNoManifest() throws IOException {
        // CR-5: PrintStream swallows write errors. /dev/full fails every
        // write with a real ENOSPC. The complete manifest of an earlier write
        // to the same directory must not vouch for the cut histogram either.
        for (String name : new String[]{"latency.hlog", "latency_timedout.hlog"}) {
            Path dir = ID.dir(root);
            writeRun(ID, result(tenGoodSeconds(), 0, 100), CFG);
            assertTrue(manifest(ID).contains("\"status\": \"complete\""));
            Files.delete(dir.resolve(name));
            Files.createSymbolicLink(dir.resolve(name), Path.of("/dev/full"));

            var e = assertThrows(IOException.class,
                    () -> writeRun(ID, result(tenGoodSeconds(), 0, 100), CFG), name);

            assertTrue(e.getMessage().contains(dir.resolve(name).toString()), e.getMessage());
            assertFalse(Files.exists(dir.resolve("manifest.json")),
                    "no manifest beside a cut " + name);
            Files.delete(dir.resolve(name));
        }
    }

    // ---- 1.3/F2: outcome classes and the censored tail (R4, R6) ----

    @Test
    void manifestCarriesOutcomeCountsAndCensoredTail() throws IOException {
        // 100 commits at 1 ms, and 5 ops the bound ended at >= 5 s. The
        // success tail stays at 1 ms; the merged tail must show the censored
        // values, and the timed-out histogram must reach the disk.
        var rec = new LatencyRecorder();
        for (int i = 0; i < 100; i++) rec.record(1_000, true);
        for (int i = 0; i < 5; i++) rec.recordTimedOut(5_000_000, true);
        var outcomes = new WorkloadEngine.Outcomes(100, 3, 5, 7);
        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, outcomes, null, null), CFG);

        var m = new com.fasterxml.jackson.databind.ObjectMapper().readTree(manifest(ID));
        assertEquals(100, m.path("committed").asLong(-1), m.toString());
        assertEquals(3, m.path("rejected").asLong(-1), m.toString());
        assertEquals(5, m.path("indeterminate").asLong(-1), m.toString());
        assertEquals(7, m.path("omitted_by_schedule").asLong(-1), m.toString());
        assertEquals(5, m.path("timed_out_after_warmup").asLong(-1), m.toString());
        long p99Success = m.path("p99_success").asLong(-1);
        long p99All = m.path("p99_all").asLong(-1);
        assertTrue(p99Success > 0 && p99All >= p99Success,
                "p99_all >= p99_success: " + p99All + " vs " + p99Success);
        assertTrue(p99Success < 2_000, "p99_success holds committed ops only: " + p99Success);
        assertTrue(p99All >= 4_990_000,
                "5 of 105 ops timed out, so p99_all is a censored value: " + p99All);

        var hlog = ID.dir(root).resolve("latency_timedout.hlog");
        assertTrue(Files.exists(hlog), "latency_timedout.hlog must be written beside latency.hlog");
        try (var reader = new org.HdrHistogram.HistogramLogReader(hlog.toFile())) {
            var h = (org.HdrHistogram.Histogram) reader.nextIntervalHistogram();
            assertEquals(5, h.getTotalCount(), "re-read timed-out histogram carries every op");
            assertTrue(h.getMinValue() >= h.lowestEquivalentValue(5_000_000),
                    "re-read values are the censored ones, got min " + h.getMinValue());
        }
    }

    @Test
    void aP99OfAnEmptyHistogramIsAbsentNotZero() throws IOException {
        // review-O-M1 finding 5. No op at all: neither p99 has a value.
        writeRun(ID, result(new long[15], 0, 0), CFG);
        var m = new com.fasterxml.jackson.databind.ObjectMapper().readTree(manifest(ID));
        assertTrue(m.has("p99_success") && m.get("p99_success").isNull(), m.toString());
        assertTrue(m.has("p99_all") && m.get("p99_all").isNull(), m.toString());

        // Timed-out ops only: no commit gives p99_success a value, but the
        // merged tail has the censored ones.
        var rec = new LatencyRecorder();
        rec.recordTimedOut(5_000_000, true);
        writeRun(ID, new WorkloadEngine.Result(new long[15], rec,
                new WorkloadEngine.Outcomes(0, 0, 1, 0), null, null), CFG);
        m = new com.fasterxml.jackson.databind.ObjectMapper().readTree(manifest(ID));
        assertTrue(m.has("p99_success") && m.get("p99_success").isNull(), m.toString());
        assertTrue(m.path("p99_all").asLong(-1) >= 4_990_000, m.toString());
    }

    @Test
    void p50AllIsTheMedianOfCommittedAndTimedOutOpsAbsentWhenBothAreEmpty() throws IOException {
        // Lane A's E4 test reads per-run p50 and p99 of the all-outcomes
        // histogram. 40 commits at 1 ms, 60 timed out at 5 s: the success
        // median is 1 ms, the all-outcomes median is a censored 5 s.
        var rec = new LatencyRecorder();
        for (int i = 0; i < 40; i++) rec.record(1_000, true);
        for (int i = 0; i < 60; i++) rec.recordTimedOut(5_000_000, true);
        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec,
                new WorkloadEngine.Outcomes(40, 0, 60, 0), null, null), CFG);
        var m = json(manifest(ID));
        assertTrue(m.path("p50_all").asLong(-1) >= 4_990_000, m.toString());

        writeRun(ID, result(new long[15], 0, 0), CFG);
        m = json(manifest(ID));
        assertTrue(m.has("p50_all") && m.get("p50_all").isNull(), m.toString());
    }

    @Test
    void theManifestCarriesTheSendDelayAndTheMedianFromTheRealSend() throws IOException {
        // G3 (26 Dec 2026): what the open-loop clock adds to the median, so a
        // comparison with a tool that times from the real send can state it.
        var rec = new LatencyRecorder();
        for (int i = 0; i < 90; i++) { rec.recordAt(1_000, i); rec.recordSendAt(100, 900, i); }
        for (int i = 0; i < 10; i++) { rec.recordAt(5_000, i); rec.recordSendAt(400, 4_600, i); }
        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, 0), CFG);
        var m = json(manifest(ID));
        assertTrue(Math.abs(m.path("send_delay_p50_us").asLong(-1) - 100) <= 1, m.toString());
        assertTrue(Math.abs(m.path("send_delay_p99_us").asLong(-1) - 400) <= 1, m.toString());
        assertTrue(Math.abs(m.path("p50_from_send_us").asLong(-1) - 900) <= 1, m.toString());

        // No committed op: absent, not zero.
        writeRun(ID, result(new long[15], 0, 0), CFG);
        m = json(manifest(ID));
        for (String key : new String[]{"send_delay_p50_us", "send_delay_p99_us", "p50_from_send_us"}) {
            assertTrue(m.has(key) && m.get(key).isNull(), key + ": " + m);
        }
    }

    @Test
    void edgeMediansAreInTheManifestNullWhenAWindowIsEmptyOrNotWhole() throws IOException {
        // PLAN 5.5 step 4: the median of the last 30 s of warmup and of the
        // first 30 s of measurement (committed ops, by intended send time).
        final long s = 1_000_000_000L;
        var rec = new LatencyRecorder();
        for (int i = 0; i < 50; i++) rec.recordAt(1_000, -10 * s);
        for (int i = 0; i < 50; i++) rec.recordAt(4_000, 10 * s);
        var whole = new WorkloadEngine.Config(90, 30, 100, 64, 256, 0.0);   // 30 s + 60 s
        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, 0), whole);
        var m = json(manifest(ID));
        assertTrue(Math.abs(m.path("p50_warmup_last30_us").asLong(-1) - 1_000) <= 2, m.toString());
        assertTrue(Math.abs(m.path("p50_measure_first30_us").asLong(-1) - 4_000) <= 5, m.toString());

        // A window with no commit has no median.
        writeRun(ID, result(tenGoodSeconds(), 0, 100), whole);
        m = json(manifest(ID));
        assertTrue(m.has("p50_warmup_last30_us") && m.get("p50_warmup_last30_us").isNull(), m.toString());
        assertTrue(m.has("p50_measure_first30_us") && m.get("p50_measure_first30_us").isNull(),
                m.toString());

        // Warmup 2 s and measurement 8 s (CFG): neither 30 s window exists,
        // so samples near the warmup end are no median of one.
        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, 0), CFG);
        m = json(manifest(ID));
        assertTrue(m.has("p50_warmup_last30_us") && m.get("p50_warmup_last30_us").isNull(), m.toString());
        assertTrue(m.has("p50_measure_first30_us") && m.get("p50_measure_first30_us").isNull(),
                m.toString());
    }

    @Test
    void eachEdgeMedianHasItsOwnWholeWindowRule() throws IOException {
        // review-B-P6 N1: one window whole, the other not, both ways round.
        final long s = 1_000_000_000L;
        var rec = new LatencyRecorder();
        for (int i = 0; i < 50; i++) rec.recordAt(1_000, -10 * s);
        for (int i = 0; i < 50; i++) rec.recordAt(4_000, 10 * s);
        // warmup 60 s, measurement 10 s: tail whole, head not.
        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, 0),
                new WorkloadEngine.Config(70, 60, 100, 64, 256, 0.0));
        var m = json(manifest(ID));
        assertTrue(Math.abs(m.path("p50_warmup_last30_us").asLong(-1) - 1_000) <= 2, m.toString());
        assertTrue(m.get("p50_measure_first30_us").isNull(), m.toString());
        // warmup 10 s, measurement 50 s: head whole, tail not.
        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, 0),
                new WorkloadEngine.Config(60, 10, 100, 64, 256, 0.0));
        m = json(manifest(ID));
        assertTrue(m.get("p50_warmup_last30_us").isNull(), m.toString());
        assertTrue(Math.abs(m.path("p50_measure_first30_us").asLong(-1) - 4_000) <= 5, m.toString());
    }

    @Test
    void errorRateCountsEveryCommitNotOnlyTheBucketedOnes() throws IOException {
        // review-O-M1 finding 6: one committed total in the manifest. A
        // commit outside the bucket array is still a commit, so error_rate
        // uses the outcome count (100), not the bucket sum (50).
        long[] ps = new long[15];
        Arrays.fill(ps, 0, 10, 5L);
        var rec = new LatencyRecorder();
        for (int i = 0; i < 100; i++) rec.record(1_000, true);
        writeRun(ID, new WorkloadEngine.Result(ps, rec,
                new WorkloadEngine.Outcomes(100, 0, 100, 0), null, null), CFG);
        assertTrue(manifest(ID).contains("\"error_rate\": 0.5000"),
                "100 failed of 200 issued: " + manifest(ID));
    }

    // ---- F6 (R7): status reads the non-committed fraction ----
    // A baseline over the whole run, UNSENT included (review-O-M1 finding 7);
    // a fault run over [warmup, mark) only: errors after the mark are data.

    private static com.fasterxml.jackson.databind.JsonNode json(String raw) throws IOException {
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(raw);
    }

    /** 10 s, warmup 2 s, kill marked at 5 s: 100 commits a second before
     *  it, none after (the Paxos wedge); INDETERMINATE ops per second. */
    private static WorkloadEngine.Result wedgeRun(long[] indeterminate) {
        return wedgeRun(indeterminate, 5_000_000_000L);
    }

    private static WorkloadEngine.Result wedgeRun(long[] indeterminate, long markNanos) {
        long[] ps = new long[15];
        Arrays.fill(ps, 0, 5, 100L);
        var events = new EventLog(16);
        events.start(0);
        events.faultInjectedAt(markNanos);
        var rec = new LatencyRecorder();
        for (int i = 0; i < 300; i++) rec.record(1_000, true);
        var outcomes = new WorkloadEngine.Outcomes(500, 0, Arrays.stream(indeterminate).sum(), 0,
                new long[15], indeterminate, null, null);
        return new WorkloadEngine.Result(ps, rec, outcomes, events, null);
    }

    @Test
    void paxosWedgeRunWithCleanPreFaultWindowIsComplete() throws IOException {
        // 50.1 % of the run fails, every failure after the mark: the old
        // whole-run "error_rate <= 0.5" rule called this preregistered
        // result failed (N1).
        long[] ind = new long[15];
        ind[5] = 101; ind[6] = 100; ind[7] = 100; ind[8] = 100; ind[9] = 101;
        writeRun(FAULT_ID, wedgeRun(ind), CFG);
        var m = json(manifest(FAULT_ID));
        assertEquals(0.5010, m.path("error_rate").asDouble(), 1e-9, m.toString());
        // Measurement window: 300 commits after warmup + the 502 failures.
        assertEquals(502 / 802.0, m.path("non_committed_rate").asDouble(), 1e-4, m.toString());
        assertEquals(0.0, m.path("pre_mark_non_committed_rate").asDouble(-1), 1e-9, m.toString());
        assertEquals("complete", m.path("status").asText(), m.toString());
    }

    @Test
    void preMarkErrorsFailAFaultRun() throws IOException {
        long[] ind = new long[15];
        ind[3] = 4; // inside [warmup, mark): 4 of 304 = 1.3 %
        writeRun(FAULT_ID, wedgeRun(ind), CFG);
        var m = json(manifest(FAULT_ID));
        assertEquals(4 / 304.0, m.path("pre_mark_non_committed_rate").asDouble(), 1e-4, m.toString());
        assertEquals("failed", m.path("status").asText(), m.toString());

        // The window is [warmup, mark): a warmup second and the mark's own
        // second are outside it.
        ind = new long[15];
        ind[1] = 50;
        ind[5] = 50;
        writeRun(FAULT_ID, wedgeRun(ind), CFG);
        m = json(manifest(FAULT_ID));
        assertEquals(0.0, m.path("pre_mark_non_committed_rate").asDouble(-1), 1e-9, m.toString());
        assertEquals("complete", m.path("status").asText(), m.toString());
    }

    @Test
    void aBaselineIsJudgedOnItsMeasurementWindow() throws IOException {
        // Coordinator decision 1 (R7): [warmup, end). 50 failures in a warmup
        // second (connect time) do not fail the run; 1 after warmup does.
        long[] ind = new long[15];
        ind[1] = 50;
        var rec = new LatencyRecorder();
        for (int i = 0; i < 80; i++) rec.record(1_000, true);
        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec,
                new WorkloadEngine.Outcomes(100, 0, 50, 0, new long[15], ind, null, null),
                null, null), CFG);
        var m = json(manifest(ID));
        assertEquals(0.0, m.path("non_committed_rate").asDouble(-1), 1e-9, m.toString());
        assertEquals("complete", m.path("status").asText(), m.toString());

        ind = new long[15];
        ind[5] = 1; // 1 of 80 commits + 1 after warmup
        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec,
                new WorkloadEngine.Outcomes(100, 0, 1, 0, new long[15], ind, null, null),
                null, null), CFG);
        m = json(manifest(ID));
        assertEquals(1 / 81.0, m.path("non_committed_rate").asDouble(), 1e-4, m.toString());
        assertEquals("failed", m.path("status").asText(), m.toString());
    }

    @Test
    void aFaultRunWithNoOpBeforeTheMarkIsFailed() throws IOException {
        // Coordinator decision 2: the kill at 2 s = the warmup end leaves
        // [warmup, mark) empty. No pre-fault evidence is not clean data.
        writeRun(FAULT_ID, wedgeRun(new long[15], 2_000_000_000L), CFG);
        var m = json(manifest(FAULT_ID));
        assertTrue(m.has("pre_mark_non_committed_rate")
                && m.get("pre_mark_non_committed_rate").isNull(), m.toString());
        assertEquals("failed", m.path("status").asText(), m.toString());
    }

    /** The baseline_error_rate verdict on a run directory the writer wrote. */
    private gr.thesis.bench.validity.ValidityChecker.State errorGate(
            CsvResultsWriter.RunIdentity id) throws IOException {
        return gr.thesis.bench.validity.ValidityChecker.check(id.dir(root)).gates().stream()
                .filter(g -> g.gate().equals("baseline_error_rate")).findFirst().orElseThrow()
                .state();
    }

    @Test
    void statusAndTheErrorGateJudgeTheSameWrittenNumber() throws IOException {
        // review-B1 S3: status judged the unrounded fraction, the gate the
        // rounded one in the manifest; near 1 % they disagreed. One rule: the
        // fraction is written with 6 decimals and status judges that value.
        var rec = new LatencyRecorder();
        for (int i = 0; i < 100; i++) rec.record(1_000, true);
        // 200 never sent of 20 100: 0.0099502 -> "0.009950", under 1 %.
        writeRun(ID, new WorkloadEngine.Result(new long[15], rec,
                new WorkloadEngine.Outcomes(19_900, 0, 0, 200), null, null), CFG);
        var m = json(manifest(ID));
        assertEquals("complete", m.path("status").asText(), m.toString());
        assertEquals(gr.thesis.bench.validity.ValidityChecker.State.PASS, errorGate(ID),
                m.toString());

        // 99 996 of 10 000 000: 0.0099996 -> "0.010000", which is 1 %.
        writeRun(ID, new WorkloadEngine.Result(new long[15], rec,
                new WorkloadEngine.Outcomes(9_900_004, 0, 0, 99_996), null, null), CFG);
        m = json(manifest(ID));
        assertEquals("failed", m.path("status").asText(), m.toString());
        assertEquals(gr.thesis.bench.validity.ValidityChecker.State.FAIL, errorGate(ID),
                m.toString());
    }

    @Test
    void unsentCountsAsNonCommitted() throws IOException {
        // 2 errors (no completion second, so in the window) against 80
        // commits after warmup: complete under the old rule, failed under R7.
        writeRun(ID, result(tenGoodSeconds(), 2, 100), CFG);
        var m = json(manifest(ID));
        assertEquals("failed", m.path("status").asText(), m.toString());
        assertTrue(m.get("pre_mark_non_committed_rate").isNull(), "a baseline has no mark: " + m);

        // No error at all, but 2 scheduled ops were never sent: 2 of the
        // 80 commits after warmup + 2.
        var rec = new LatencyRecorder();
        for (int i = 0; i < 100; i++) rec.record(1_000, true);
        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec,
                new WorkloadEngine.Outcomes(100, 0, 0, 2), null, null), CFG);
        m = json(manifest(ID));
        assertEquals(0.0, m.path("error_rate").asDouble(), 1e-9, m.toString());
        assertEquals(2 / 82.0, m.path("non_committed_rate").asDouble(), 1e-4, m.toString());
        assertEquals("failed", m.path("status").asText(), m.toString());

        // Under 1 % stays complete: 5 unsent against 800 commits after warmup.
        long[] ps = new long[15];
        Arrays.fill(ps, 0, 10, 100L);
        writeRun(ID, new WorkloadEngine.Result(ps, rec,
                new WorkloadEngine.Outcomes(1000, 0, 0, 5), null, null), CFG);
        assertEquals("complete", json(manifest(ID)).path("status").asText(), manifest(ID));

        // Nothing scheduled: no fraction, absent rather than zero.
        writeRun(ID, result(new long[15], 0, 0), CFG);
        assertTrue(json(manifest(ID)).get("non_committed_rate").isNull(), manifest(ID));
    }

    // ---- R6: per-second class counts and the first cause of each class ----

    @Test
    void outcomesCsvSplitsEverySecondByClass() throws IOException {
        long[] rejected = new long[15];
        long[] indeterminate = new long[15];
        rejected[3] = 4;
        indeterminate[4] = 2;
        indeterminate[12] = 1; // a give-up after the run window, like a late commit
        long[] due = new long[15];   // D46: by the second the op was due
        due[3] = 9;
        due[4] = 11;
        var outcomes = new WorkloadEngine.Outcomes(100, 4, 3, 0, rejected, indeterminate, due,
                null, null);
        var rec = new LatencyRecorder();
        for (int i = 0; i < 100; i++) rec.record(1_000, true);
        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, outcomes, null, null), CFG);

        var lines = Files.readAllLines(ID.dir(root).resolve("outcomes.csv"));
        assertEquals("t_off,committed,rejected,indeterminate,due_committed", lines.get(0));
        assertEquals("3,10,4,0,9", lines.get(4));
        assertEquals("4,10,0,2,11", lines.get(5));
        assertTrue(lines.contains("12,0,0,1,0"),
                "a nonzero second after the run window is kept: " + lines);
        assertEquals(1 + 10 + 1, lines.size(),
                "header + every run-window second + the nonzero late one: " + lines);
    }

    @Test
    void manifestCarriesTheFirstCauseOfEachClassJsonEscaped() throws IOException {
        var refused = new java.net.ConnectException("refused \"node 2\"\n" + (char) 1);
        var timedOut = new java.util.concurrent.TimeoutException("x".repeat(300));
        var outcomes = new WorkloadEngine.Outcomes(100, 1, 1, 0, new long[15], new long[15],
                refused, timedOut);
        var rec = new LatencyRecorder();
        for (int i = 0; i < 100; i++) rec.record(1_000, true);
        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, outcomes, null, null), CFG);

        String raw = manifest(ID);
        assertTrue(raw.contains("\\u000a") && raw.contains("\\u0001"),
                "every control char is written as \\u00XX: " + raw);
        var m = new com.fasterxml.jackson.databind.ObjectMapper().readTree(raw); // valid JSON
        assertEquals(String.valueOf(refused), m.path("first_cause_rejected").asText(), raw);
        String cause = m.path("first_cause_indeterminate").asText();
        assertEquals(200, cause.length(), "a cause is cut to 200 chars: " + cause);
        assertTrue(String.valueOf(timedOut).startsWith(cause), cause);

        // An empty class has no first cause: the key is absent, not null.
        writeRun(ID, result(tenGoodSeconds(), 0, 100), CFG);
        var clean = new com.fasterxml.jackson.databind.ObjectMapper().readTree(manifest(ID));
        assertFalse(clean.has("first_cause_rejected") || clean.has("first_cause_indeterminate"),
                clean.toString());
    }

    @Test
    void firstCauseIsTheInnermostCauseNotItsWrappers() throws IOException {
        // review-B1 S1: the stage failure arrives wrapped (CompletionException,
        // OpFailure). Written whole, the wrappers spent the 200 chars and the
        // node's own error text never reached the manifest.
        var refused = new java.util.concurrent.CompletionException(
                new gr.thesis.bench.driver.OpFailure(gr.thesis.bench.driver.WriteOutcome.REJECTED,
                        new IllegalStateException("cometbft HTTP 500: mempool is full")));
        var timedOut = new java.util.concurrent.ExecutionException(
                new java.util.concurrent.TimeoutException("bound"));
        var outcomes = new WorkloadEngine.Outcomes(100, 1, 1, 0, new long[15], new long[15],
                refused, timedOut);
        var rec = new LatencyRecorder();
        for (int i = 0; i < 100; i++) rec.record(1_000, true);
        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, outcomes, null, null), CFG);

        var m = json(manifest(ID));
        assertEquals("java.lang.IllegalStateException: cometbft HTTP 500: mempool is full",
                m.path("first_cause_rejected").asText(), m.toString());
        assertEquals("java.util.concurrent.TimeoutException: bound",
                m.path("first_cause_indeterminate").asText(), m.toString());
    }

    // ---- P1.6: the manifest pins what the methodology claims ----

    @Test
    void manifestPinsLoadParamsEnvironmentImageAndVersion() throws IOException {
        writeRun(ID, result(tenGoodSeconds(), 0, 100), CFG);
        String m = manifest(ID);
        assertTrue(m.contains("\"environment\": \"local\""), m);
        assertTrue(m.contains("\"image\": \"" + IMG + "\""), m);
        assertTrue(m.contains("\"harness_version\": "), m);
        assertTrue(m.contains("\"rate_ops_s\": 100"), m);
        assertTrue(m.contains("\"window\": 64"), m);
        assertTrue(m.contains("\"value_size_bytes\": 256"), m);
        assertTrue(m.contains("\"duration_secs\": 10"), m);
        assertTrue(m.contains("\"warmup_secs\": 2"), m);
    }

    @Test
    void configHashIsDeterministicAndSensitiveToEveryParam() throws IOException {
        Pattern hash = Pattern.compile("\"config_hash\": \"([0-9a-f]{12})\"");

        writeRun(ID, result(tenGoodSeconds(), 0, 100), CFG);
        Matcher m1 = hash.matcher(manifest(ID));
        assertTrue(m1.find(), "config_hash missing or malformed");

        writeRun(ID, result(tenGoodSeconds(), 0, 100), CFG); // same inputs again
        Matcher m2 = hash.matcher(manifest(ID));
        assertTrue(m2.find());
        assertEquals(m1.group(1), m2.group(1), "hash must be deterministic");

        var fasterCfg = new WorkloadEngine.Config(10, 2, 200, 64, 256, 0.0); // rate differs
        writeRun(ID, result(tenGoodSeconds(), 0, 100), fasterCfg);
        Matcher m3 = hash.matcher(manifest(ID));
        assertTrue(m3.find());
        assertNotEquals(m1.group(1), m3.group(1), "a changed param must change the hash");
    }

    @Test
    void manifestRecordsTheKeySeedAndReplicatesShareTheConfigHash() throws IOException {
        // Lane K: the keys a run issued are a pure function of its key seed,
        // so the manifest records it, exactly. The seed identifies a
        // replicate (like the plan's seed and block), not a cell: two
        // replicates of one cell keep one config_hash.
        var seeded = new WorkloadEngine.Config(10, 2, 100, 64, 256, 0.0,
                WorkloadEngine.MAX_KEY_SEED);
        writeRun(ID, result(tenGoodSeconds(), 0, 100), seeded);
        var m = json(manifest(ID));
        assertTrue(m.path("key_seed").isIntegralNumber(), manifest(ID));
        assertEquals(WorkloadEngine.MAX_KEY_SEED, m.path("key_seed").asLong(), manifest(ID));
        String hash = m.path("config_hash").asText();

        writeRun(ID, result(tenGoodSeconds(), 0, 100), CFG);   // the default seed
        var d = json(manifest(ID));
        assertEquals(WorkloadEngine.DEFAULT_KEY_SEED, d.path("key_seed").asLong(-1), manifest(ID));
        assertEquals(hash, d.path("config_hash").asText(),
                "the key seed is a replicate's, not the cell's: same config_hash");
    }

    @Test
    void faultFieldsAreNullForBaselineAndRealForFaultRuns() throws IOException {
        // Baseline: no events -> explicit nulls (absent number, not zero).
        writeRun(ID, result(tenGoodSeconds(), 0, 100), CFG);
        assertTrue(manifest(ID).contains("\"fault_injected_at_ms\": null"));
        assertTrue(manifest(ID).contains("\"failover_ms\": null"));

        // Fault run: EventLog carries mark + recovery -> real numbers.
        var events = new EventLog(16);
        events.start(0);
        events.append(10_000_000L, true);
        events.faultInjectedAt(25_000_000L);           // +25 ms
        events.append(95_000_000L, true);              // recovery at +95 ms
        var rec = new LatencyRecorder();
        for (int i = 0; i < 100; i++) rec.record(1_000, true);
        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, 0, events), CFG);

        assertTrue(manifest(ID).contains("\"fault_injected_at_ms\": 25"), manifest(ID));
        assertTrue(manifest(ID).contains("\"failover_ms\": 70"), manifest(ID));
    }

    @Test
    void unrecoveredFaultRunHasMarkButNullFailover() throws IOException {
        var events = new EventLog(16);
        events.start(0);
        events.append(10_000_000L, true);
        events.faultInjectedAt(25_000_000L);
        // no commit after the fault — the cluster never recovered
        var rec = new LatencyRecorder();
        for (int i = 0; i < 100; i++) rec.record(1_000, true);
        writeRun(ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, 50, events), CFG);

        assertTrue(manifest(ID).contains("\"fault_injected_at_ms\": 25"), manifest(ID));
        assertTrue(manifest(ID).contains("\"failover_ms\": null"),
                "no recovery -> null, never a fabricated number: " + manifest(ID));
    }

    @Test
    void failoverCensoredIsWrittenWithEveryMarkAndOnlyThen() throws IOException {
        // R8: failover_ms comes with failover_censored. No mark, no verdict:
        // null, not false.
        writeRun(ID, result(tenGoodSeconds(), 0, 100), CFG);
        var m = json(manifest(ID));
        assertTrue(m.has("failover_censored") && m.get("failover_censored").isNull(), m.toString());

        writeRun(FAULT_ID, markedFaultResult(), CFG);
        assertFalse(json(manifest(FAULT_ID)).path("failover_censored").asBoolean(true),
                manifest(FAULT_ID));

        var events = new EventLog(16);
        events.start(0);
        events.faultInjectedAt(25_000_000L);
        events.windowWait(30_000_000L, 90_000_000L); // the window was full until +90 ms
        events.append(95_000_000L, true);
        var rec = new LatencyRecorder();
        for (int i = 0; i < 100; i++) rec.record(1_000, true);
        writeRun(FAULT_ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, 0, events), CFG);
        assertTrue(json(manifest(FAULT_ID)).path("failover_censored").asBoolean(false),
                manifest(FAULT_ID));
    }

    // ---- F50: a fault run whose fault never fired is not a fault result ----
    // The mark is stamped only after FaultInjector.apply() RETURNS, so
    // "mark present" <=> "the fault demonstrably fired". A fault-scenario run
    // that cannot show a mark is void as that scenario, however clean its
    // measurement looks — and the manifest is where every downstream layer
    // (campaign resume, ValidityChecker, analyse.py) learns that.

    @Test
    void faultScenarioWithoutAMarkMayNotClaimComplete() throws IOException {
        // The engine started the log; the fault thread never stamped it
        // (injection threw, or stalled past the runner's join). The
        // measurement itself is pristine — which is precisely why an honest
        // status is the only thing standing between it and the leader_kill
        // figures.
        var events = new EventLog(16);
        events.start(0);
        events.append(10_000_000L, true);
        var rec = new LatencyRecorder();
        for (int i = 0; i < 100; i++) rec.record(1_000, true);
        writeRun(FAULT_ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, 0, events), CFG);

        assertTrue(manifest(FAULT_ID).contains("\"fault_injected_at_ms\": null"), manifest(FAULT_ID));
        assertTrue(manifest(FAULT_ID).contains("\"status\": \"failed\""),
                "an unmarked fault run must not claim complete: " + manifest(FAULT_ID));
    }

    @Test
    void faultScenarioWithNoEventLogAtAllIsAlsoFailed() throws IOException {
        // The baseline-shaped Result (no EventLog) can never evidence a fault.
        writeRun(FAULT_ID, result(tenGoodSeconds(), 0, 100), CFG);
        assertTrue(manifest(FAULT_ID).contains("\"status\": \"failed\""),
                "no event log means no fault evidence: " + manifest(FAULT_ID));
    }

    @Test
    void faultScenarioWithAMarkStillCompletes() throws IOException {
        // The guard against over-correcting: a fault that DID fire is a
        // perfectly good fault result. The kill is after the warmup (2 s), so
        // [warmup, mark) holds ops (decision 2).
        var events = new EventLog(16);
        events.start(0);
        events.append(10_000_000L, true);
        events.faultInjectedAt(5_025_000_000L);
        events.append(5_095_000_000L, true);
        var rec = new LatencyRecorder();
        for (int i = 0; i < 100; i++) rec.record(1_000, true);
        writeRun(FAULT_ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, 0, events), CFG);

        assertTrue(manifest(FAULT_ID).contains("\"status\": \"complete\""),
                "a marked fault run is valid data: " + manifest(FAULT_ID));
    }

    // ---- D14/F53: packet-loss SEVERITY is part of cell identity ----
    // Sweeping severity (5% and 30%) without this is worse than leaving it
    // hardcoded: RunIdentity.dir() is <system>/<scenario>/size<N>[/c<pct>]/
    // <runId> and MatrixRunner's runId is rate<R>r<NN>, so two severities of
    // the same scenario resolved to the SAME directory and the SAME
    // config_hash. The latent ambiguity would have become an active
    // overwrite — the v6 path-collision class this record's javadoc claims
    // is inexpressible.

    private static final CsvResultsWriter.RunIdentity LOSS5 =
            new CsvResultsWriter.RunIdentity(SystemUnderTest.ETCD, Scenario.PACKET_LOSS,
                    3, 0.0, 5, "t1");
    private static final CsvResultsWriter.RunIdentity LOSS30 =
            new CsvResultsWriter.RunIdentity(SystemUnderTest.ETCD, Scenario.PACKET_LOSS,
                    3, 0.0, 30, "t1");

    private static WorkloadEngine.Result markedFaultResult() {
        var events = new EventLog(16);
        events.start(0);
        events.append(10_000_000L, true);
        events.faultInjectedAt(25_000_000L);
        events.append(95_000_000L, true);
        var rec = new LatencyRecorder();
        for (int i = 0; i < 100; i++) rec.record(1_000, true);
        return new WorkloadEngine.Result(tenGoodSeconds(), rec, 0, events);
    }

    @Test
    void twoPacketLossSeveritiesGetDifferentResultDirectories() {
        assertNotEquals(LOSS5.dir(root), LOSS30.dir(root),
                "5% and 30% packet loss are different cells — sharing a directory means"
                        + " the second silently OVERWRITES the first and resume skips it");
        assertTrue(LOSS5.dir(root).toString().contains("loss5"), LOSS5.dir(root).toString());
    }

    @Test
    void twoPacketLossSeveritiesGetDifferentConfigHashes() throws IOException {
        writeRun(LOSS5, markedFaultResult(), CFG);
        writeRun(LOSS30, markedFaultResult(), CFG);
        String h5 = hashOf(manifest(LOSS5)), h30 = hashOf(manifest(LOSS30));
        assertNotEquals(h5, h30,
                "methodology §1 requires any cell individually reproducible from its"
                        + " config_hash; identical hashes make the severity invisible");
    }

    @Test
    void manifestCarriesLossPercentOnlyWhereItMeansSomething() throws IOException {
        writeRun(LOSS30, markedFaultResult(), CFG);
        assertTrue(manifest(LOSS30).contains("\"loss_percent\": 30"), manifest(LOSS30));
        // A non-packet-loss run did not measure a loss percentage of zero —
        // it has none. Absent is not zero, as with the fault fields (F70).
        writeRun(ID, result(tenGoodSeconds(), 0, 100), CFG);
        assertTrue(manifest(ID).contains("\"loss_percent\": null"), manifest(ID));
    }

    @Test
    void severityOnANonPacketLossScenarioFailsClosed() {
        assertThrows(IllegalArgumentException.class, () ->
                new CsvResultsWriter.RunIdentity(SystemUnderTest.ETCD, Scenario.LEADER_KILL,
                        3, 0.0, 30, "t1"),
                "a leader_kill run has no packet-loss severity — silently carrying one"
                        + " would put a meaningless segment in the results tree");
    }

    @Test
    void packetLossWithoutASeverityFailsClosed() {
        assertThrows(IllegalArgumentException.class, () ->
                new CsvResultsWriter.RunIdentity(SystemUnderTest.ETCD, Scenario.PACKET_LOSS,
                        3, 0.0, 0, "t1"),
                "a packet_loss cell whose severity is unset is the F53 ambiguity again");
    }

    private static String hashOf(String manifest) {
        var m = java.util.regex.Pattern.compile("\"config_hash\": \"([0-9a-f]+)\"").matcher(manifest);
        assertTrue(m.find(), "manifest carries a config_hash");
        return m.group(1);
    }

    // ---- F70: an EventLog that OVERFLOWED may not pose as a measurement ----
    // EventLog.append drops silently past capacity and only counts the drops;
    // RemoteRunner caps the buffer at 4,000,000 events, which a saturation run
    // exceeds. If the buffer fills before the fault mark, failoverMillis()
    // finds no qualifying commit and returns empty — so the run writes
    // "fault_injected_at_ms": <n> with "failover_ms": null, which is
    // INDISTINGUISHABLE from the honest "the system never recovered" (the
    // preregistered paxi wedge, F26). The distinguishing fact — that we lost
    // the record — was computed by EventLog.dropped() and then read by nobody.

    @Test
    void faultRunThatLostItsEventRecordMayNotClaimComplete() throws IOException {
        // Capacity 2, four appends: the log overflows BEFORE the mark, so the
        // recovery commit at 95 ms is dropped and never seen again.
        var events = new EventLog(2);
        events.start(0);
        events.append(1_000_000L, true);
        events.append(2_000_000L, true);
        events.append(3_000_000L, true);          // dropped
        events.faultInjectedAt(25_000_000L);
        events.append(95_000_000L, true);         // the recovery — dropped

        var rec = new LatencyRecorder();
        for (int i = 0; i < 100; i++) rec.record(1_000, true);
        writeRun(FAULT_ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, 0, events), CFG);

        String m = manifest(FAULT_ID);
        assertTrue(m.contains("\"fault_injected_at_ms\": 25"), m);
        assertTrue(m.contains("\"failover_ms\": null"), m);
        assertTrue(m.contains("\"status\": \"failed\""),
                "a fault run whose event record overflowed cannot tell 'never recovered'"
                        + " from 'we lost the evidence' — it must not claim complete: " + m);
    }

    @Test
    void manifestCarriesTheDroppedEventCount() throws IOException {
        var events = new EventLog(2);
        events.start(0);
        events.append(1_000_000L, true);
        events.append(2_000_000L, true);
        events.append(3_000_000L, true);          // dropped
        events.faultInjectedAt(25_000_000L);

        var rec = new LatencyRecorder();
        for (int i = 0; i < 100; i++) rec.record(1_000, true);
        writeRun(FAULT_ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, 0, events), CFG);

        assertTrue(manifest(FAULT_ID).contains("\"events_dropped\": 1"),
                "the drop count is the only thing that distinguishes a lost record from"
                        + " a real absence — it belongs in the manifest: " + manifest(FAULT_ID));
    }

    @Test
    void baselineRunReportsNullDroppedNotZero() throws IOException {
        // A run with no EventLog did not measure zero drops; it did not
        // measure drops at all. Absent != zero, as with the fault fields.
        writeRun(ID, result(tenGoodSeconds(), 0, 100), CFG);
        assertTrue(manifest(ID).contains("\"events_dropped\": null"), manifest(ID));
    }

    @Test
    void faultRunWithDropsButAResolvedFailoverStaysComplete() throws IOException {
        // The guard against over-correcting, and the reason the rule is not
        // simply "drops > 0 => failed": here the buffer filled AFTER the
        // recovery commit was already recorded, so the failover number is
        // real and the run is valid data. Discarding it would throw away a
        // good measurement to punish a late overflow.
        var events = new EventLog(4);
        events.start(0);
        events.append(1_000_000L, true);
        events.faultInjectedAt(5_025_000_000L);     // after the warmup (decision 2)
        events.append(5_095_000_000L, true);        // recovery, captured
        events.append(5_096_000_000L, true);
        events.append(5_097_000_000L, true);
        events.append(5_098_000_000L, true);        // dropped

        var rec = new LatencyRecorder();
        for (int i = 0; i < 100; i++) rec.record(1_000, true);
        writeRun(FAULT_ID, new WorkloadEngine.Result(tenGoodSeconds(), rec, 0, events), CFG);

        String m = manifest(FAULT_ID);
        assertTrue(m.contains("\"failover_ms\": 70"), m);
        assertTrue(m.contains("\"events_dropped\": 1"), m);
        assertTrue(m.contains("\"status\": \"complete\""),
                "drops after a captured recovery do not void the measurement: " + m);
    }
}
