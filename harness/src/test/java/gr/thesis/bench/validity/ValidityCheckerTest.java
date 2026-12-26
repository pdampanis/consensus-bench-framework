package gr.thesis.bench.validity;

import gr.thesis.bench.validity.ValidityChecker.GateResult;
import gr.thesis.bench.validity.ValidityChecker.Report;
import gr.thesis.bench.validity.ValidityChecker.State;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M5.5 — the 13 validity gates (methodology §4's six checks) on synthetic
 * run dirs (the plan's acceptance: "pass + each failure mode"). Every
 * fixture is a hand-built run directory, so a threshold or logic drift
 * shows as a wrong gate state.
 * The §4 meta-rule (empty series present ⇒ FAIL, whole feature absent ⇒
 * SKIP) is pinned directly.
 */
class ValidityCheckerTest {

    /** A clean fixed-rate baseline run, harness output only (no metrics/). */
    private static void baseline(Path dir, long rate, int[] throughput) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), manifest(rate, 2, 6, "baseline", null));
        perSecond(dir, throughput, throughput);
    }

    /** throughput.csv by completion second, and outcomes.csv with the ops of
     *  each DUE second that committed on schedule (D46). */
    private static void perSecond(Path dir, int[] completed, int[] dueCommitted) throws IOException {
        StringBuilder tp = new StringBuilder();
        StringBuilder oc = new StringBuilder("t_off,committed,rejected,indeterminate,due_committed\n");
        for (int t = 0; t < completed.length; t++) {
            tp.append(t).append(',').append(completed[t]).append('\n');
            oc.append(t).append(',').append(completed[t]).append(",0,0,").append(dueCommitted[t]).append('\n');
        }
        Files.writeString(dir.resolve("throughput.csv"), tp.toString());
        Files.writeString(dir.resolve("outcomes.csv"), oc.toString());
    }

    private static int[] constant(int seconds, int ops) {
        int[] a = new int[seconds];
        java.util.Arrays.fill(a, ops);
        return a;
    }

    private static String detailOf(Report r, String gate) {
        return r.gates().stream().filter(g -> g.gate().equals(gate))
                .map(GateResult::detail).findFirst().orElseThrow();
    }

    private static String manifest(long rate, int warmup, int duration, String scenario,
                                   String faultAtMs) {
        return manifest(rate, warmup, duration, scenario, faultAtMs, 0.0);
    }

    private static String manifest(long rate, int warmup, int duration, String scenario,
                                   String faultAtMs, double errorRate) {
        return "{\n"
                + "  \"system\": \"etcd\",\n"
                + "  \"scenario\": \"" + scenario + "\",\n"
                + "  \"cluster_size\": 1,\n"
                + "  \"started_at\": \"2026-08-03T14:00:00Z\",\n"
                + "  \"rate_ops_s\": " + rate + ",\n"
                + "  \"warmup_secs\": " + warmup + ",\n"
                + "  \"duration_secs\": " + duration + ",\n"
                + "  \"error_rate\": " + errorRate + ",\n"
                + "  \"non_committed_rate\": " + errorRate + ",\n"
                + "  \"fault_injected_at_ms\": " + (faultAtMs == null ? "null" : faultAtMs) + "\n"
                + "}\n";
    }

    /** A run dir with a chosen scenario and error rate, steady at `rate`. */
    private static void runWithErrorRate(Path dir, String scenario, double errorRate,
                                         String faultAtMs) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"),
                manifest(100, 2, 6, scenario, faultAtMs, errorRate));
        perSecond(dir, constant(6, 100), constant(6, 100));
    }

    private static void metric(Path dir, String name, String rows) throws IOException {
        Path md = dir.resolve("metrics");
        Files.createDirectories(md);
        Files.writeString(md.resolve(name + ".csv"), "t_unix,instance,value\n" + rows);
    }

    private static State stateOf(Report r, String gate) {
        return r.gates().stream().filter(g -> g.gate().equals(gate))
                .map(GateResult::state).findFirst().orElseThrow();
    }

    @Test
    void cleanHarnessOnlyRunIsValidWithMetricGatesSkipped(@TempDir Path dir) throws IOException {
        // rate 100, steady ~100 ops/s: rate adherence + convergence PASS,
        // metric gates SKIP (no metrics/ dir), overall VALID.
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        Report r = ValidityChecker.check(dir);
        assertTrue(r.valid(), "a clean harness-only run is valid as far as evaluated");
        assertEquals(State.PASS, stateOf(r, "rate_adherence"));
        assertEquals(State.PASS, stateOf(r, "convergence"));
        assertEquals(State.SKIP, stateOf(r, "loadgen_cpu"));
        assertEquals(State.NA, stateOf(r, "durability"),
                "durability is a manifest label (1.8), not a probe of this run");
        assertTrue(Files.exists(dir.resolve("validity.json")));
    }

    @Test
    void underRateFailsClientBottleneckGate(@TempDir Path dir) throws IOException {
        // target 100, achieving ~60 (<99%): the instrument couldn't keep up.
        baseline(dir, 100, new int[]{60, 60, 60, 60, 60, 60});
        Report r = ValidityChecker.check(dir);
        assertEquals(State.FAIL, stateOf(r, "rate_adherence"));
        assertFalse(r.valid());
    }

    @Test
    void stillRampingFailsConvergence(@TempDir Path dir) throws IOException {
        // warmup 2 s at ~40, measurement head at ~100: >20% jump = not
        // converged when measurement began.
        baseline(dir, 100, new int[]{40, 40, 100, 100, 100, 100});
        Report r = ValidityChecker.check(dir);
        assertEquals(State.FAIL, stateOf(r, "convergence"));
    }

    @Test
    void aFaultRunConvergesOnItsPreFaultWindowNotOnTheFault(@TempDir Path dir)
            throws IOException {
        // PLAN 2.5 (F-S7): Paxos leader_kill, warmup 10, fault at 20 s: the
        // tail of warmup read 200 ops/s and [10, 40) read 67 because the
        // wedge commits nothing after the kill -> "still ramping". The kill
        // is not a ramp: judge [warmup, mark), as rate_adherence does.
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"),
                manifest(100, 2, 6, "leader_kill", "4000"));
        Files.writeString(dir.resolve("throughput.csv"), "0,100\n1,100\n2,100\n3,100\n4,0\n5,0\n");
        assertEquals(State.PASS, stateOf(ValidityChecker.check(dir), "convergence"));
    }

    @Test
    void saturationRunHasNoRateToAdhereTo(@TempDir Path dir) throws IOException {
        // Coordinator decision 4: no target rate, so the gate does not apply
        // (NA, no grade cost); it was not left unevaluated (SKIP).
        baseline(dir, 0, new int[]{500, 510, 505, 500, 500, 500});
        Report r = ValidityChecker.check(dir);
        assertEquals(State.NA, stateOf(r, "rate_adherence"), "no target rate in saturation mode");
    }

    @Test
    void loadgenCpuOverSeventyPercentFails(@TempDir Path dir) throws IOException {
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        metric(dir, "loadgen_cpu", "1000,10.0.0.20,0.55\n1005,10.0.0.20,0.82\n");
        Report r = ValidityChecker.check(dir);
        assertEquals(State.FAIL, stateOf(r, "loadgen_cpu"), "peak 82% > 70%");
        assertFalse(r.valid());
    }

    @Test
    void emptySeriesWithMetricsDirPresentFailsPerMetaRule(@TempDir Path dir) throws IOException {
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        // metrics/ EXISTS (some other file) but loadgen_cpu.csv is header-only.
        metric(dir, "loadgen_cpu", "");                 // header, no data rows
        metric(dir, "loadgen_cpu_steal", "1000,x,0.0\n"); // this one has data
        Report r = ValidityChecker.check(dir);
        assertEquals(State.FAIL, stateOf(r, "loadgen_cpu"),
                "empty series with metrics/ present is a FAIL, not a SKIP (§4 meta-rule)");
    }

    @Test
    void cpuStealViolatesStationarity(@TempDir Path dir) throws IOException {
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        metric(dir, "node_cpu_steal", "1000,10.0.0.11,0.001\n1005,10.0.0.12,0.03\n");
        Report r = ValidityChecker.check(dir);
        assertEquals(State.FAIL, stateOf(r, "node_cpu_steal"), "3% steal > 1% ceiling");
    }

    @Test
    void clockOffsetOverFiveMillisFails(@TempDir Path dir) throws IOException {
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        metric(dir, "clock_offset", "1000,10.0.0.11,0.002\n1005,10.0.0.12,0.009\n");
        Report r = ValidityChecker.check(dir);
        assertEquals(State.FAIL, stateOf(r, "clock_discipline"), "9 ms > 5 ms");
    }

    /** D35: with chrony the kernel offset is 0 by construction, so gate 6 also
     *  needs the sync flag and chrony's own error estimate. null = no series. */
    private static State clockGate(Path dir, String sync, String estError) throws IOException {
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        metric(dir, "clock_offset", "1000,10.0.0.11,0\n1005,10.0.0.12,0\n");
        if (sync != null) metric(dir, "clock_sync", sync);
        if (estError != null) metric(dir, "clock_est_error", estError);
        return stateOf(ValidityChecker.check(dir), "clock_discipline");
    }

    private static final String SYNCED = "1000,10.0.0.11,1\n1005,10.0.0.12,1\n";
    private static final String SMALL_ERROR = "1000,10.0.0.11,0.000023\n1005,10.0.0.12,0.000011\n";

    @Test
    void aDisciplinedClockPasses(@TempDir Path dir) throws IOException {
        assertEquals(State.PASS, clockGate(dir, SYNCED, SMALL_ERROR));
    }

    @Test
    void oneUnsynchronisedSampleFailsTheClock(@TempDir Path dir) throws IOException {
        assertEquals(State.FAIL, clockGate(dir, "1000,10.0.0.11,1\n1005,10.0.0.12,0\n", SMALL_ERROR),
                "an unsynchronised kernel reports an offset of 0");
    }

    @Test
    void anEstimatedErrorOfFiveMillisFailsTheClock(@TempDir Path dir) throws IOException {
        assertEquals(State.FAIL, clockGate(dir, SYNCED, "1000,10.0.0.11,0.000023\n1005,10.0.0.12,0.005\n"));
    }

    @Test
    void aMissingClockEvidenceSeriesIsBrokenRetrieval(@TempDir Path noSync, @TempDir Path noEstimate)
            throws IOException {
        assertEquals(State.FAIL, clockGate(noSync, null, SMALL_ERROR));
        assertEquals(State.FAIL, clockGate(noEstimate, SYNCED, null));
    }

    @Test
    void baselineRunHasNoFaultToCorroborate(@TempDir Path dir) throws IOException {
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        metric(dir, "node_up", "1000,10.0.0.11,1\n");
        Report r = ValidityChecker.check(dir);
        assertEquals(State.NA, stateOf(r, "fault_ground_truth"),
                "no fault injected: the gate does not apply, it was not left unevaluated");
    }

    // ---- 1.4 (M5): events_dropped was written and read by no gate ----

    private static Report faultRunWithEventLog(Path dir, String eventsDropped, String failoverMs)
            throws IOException {
        faultRun(dir, "etcd");
        String m = Files.readString(dir.resolve("manifest.json"));
        Files.writeString(dir.resolve("manifest.json"), m.replace(
                "\"fault_injected_at_ms\": 3000\n",
                "\"fault_injected_at_ms\": 3000,\n  \"events_dropped\": " + eventsDropped
                        + ",\n  \"failover_ms\": " + failoverMs + "\n"));
        return ValidityChecker.check(dir);
    }

    @Test
    void aFaultRunMustAccountForItsEventLog(@TempDir Path dir) throws IOException {
        assertEquals(State.PASS, stateOf(faultRunWithEventLog(dir.resolve("a"), "0", "null"),
                "event_log"), "no event lost: even 'never recovered' is a real result");
        assertEquals(State.PASS, stateOf(faultRunWithEventLog(dir.resolve("b"), "12", "850"),
                "event_log"), "drops after a captured recovery leave the failover number real");
        assertEquals(State.FAIL, stateOf(faultRunWithEventLog(dir.resolve("c"), "12", "null"),
                "event_log"), "drops and no failover: 'never recovered' or 'evidence lost'");
        assertEquals(State.FAIL, stateOf(faultRunWithEventLog(dir.resolve("d"), "null", "850"),
                "event_log"), "a fault run with no drop count did not measure it");
    }

    @Test
    void aBaselineHasNoEventLogToJudge(@TempDir Path dir) throws IOException {
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        assertEquals(State.NA, stateOf(ValidityChecker.check(dir), "event_log"));
    }

    @Test
    void theReportCountsGatesThatDoNotApplyApartFromSkips(@TempDir Path dir) throws IOException {
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        ValidityChecker.check(dir);
        var v = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(Files.readString(dir.resolve("validity.json")));
        assertEquals(4, v.path("not_applicable").asInt(-1),
                "fault_ground_truth, event_log, hw_fingerprint (no fingerprint in the"
                        + " manifest) and durability do not apply: " + v);
    }

    @Test
    void faultRunWithoutAMarkFailsRatherThanPosingAsBaseline(@TempDir Path dir) throws IOException {
        // F50: the injection threw (or stalled past the runner's join), so no
        // mark was ever stamped — but the manifest still says leader_kill.
        // Reading ONLY the mark makes the gate answer "baseline run — N/A",
        // which is the wrong answer to the right question: the run is void as
        // a fault cell, and this gate is the last layer that can say so.
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"),
                manifest(100, 2, 6, "leader_kill", null));
        Files.writeString(dir.resolve("throughput.csv"),
                "0,100\n1,100\n2,100\n3,100\n4,100\n5,100\n");

        Report r = ValidityChecker.check(dir);
        assertEquals(State.FAIL, stateOf(r, "fault_ground_truth"),
                "a fault run carrying no injection mark is not a baseline run");
        assertFalse(r.valid(), "and it must not come out valid");
    }

    @Test
    void faultRunCorroboratedByLeaderChangePasses(@TempDir Path dir) throws IOException {
        Files.createDirectories(dir);
        // fault at 3000 ms after start 14:00:00Z -> epoch of 14:00:03.
        Files.writeString(dir.resolve("manifest.json"),
                manifest(100, 2, 6, "leader_kill", "3000"));
        Files.writeString(dir.resolve("throughput.csv"), "0,100\n1,100\n2,100\n3,0\n4,90\n5,100\n");
        long faultEpoch = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        // leader-change counter steps up across the window.
        metric(dir, "etcd_leader_chg",
                (faultEpoch - 5) + ",10.0.0.11,2\n" + (faultEpoch + 5) + ",10.0.0.11,3\n");
        Report r = ValidityChecker.check(dir);
        assertEquals(State.PASS, stateOf(r, "fault_ground_truth"), "leader changed within 60 s after the mark");
    }

    @Test
    void crossSeriesOrderingIsNotAnIncrement(@TempDir Path dir) throws IOException {
        // M1. The exporter writes SERIES-MAJOR rows (PrometheusExporter#toCsv:
        // outer loop = series, inner = that series' samples), so a 3-node etcd
        // job lands as node1's whole window, then node2's, then node3's.
        // Comparing the FIRST row to the LAST row therefore compares node1's
        // earliest sample to node3's latest — an ordering artefact, not a
        // counter increment. Here NEITHER node's leader-change counter moves;
        // only their different resting values make the flat comparison rise.
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"),
                manifest(100, 2, 6, "leader_kill", "3000"));
        Files.writeString(dir.resolve("throughput.csv"), "0,100\n1,100\n2,100\n3,0\n4,90\n5,100\n");
        long f = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        metric(dir, "etcd_leader_chg",
                (f - 5) + ",10.0.0.11,2\n" + (f + 5) + ",10.0.0.11,2\n"
              + (f - 5) + ",10.0.0.12,3\n" + (f + 5) + ",10.0.0.12,3\n");

        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "fault_ground_truth"),
                "no series increments — the rise is series ordering, not a leader change");
    }

    @Test
    void oneSeriesIncrementingIsEnoughEvenWhenAnotherSitsHigher(@TempDir Path dir)
            throws IOException {
        // M1, the direction that DISCARDS good data: node2 really does record
        // a leader change, but node1 rests at a higher value and is written
        // first, so first(5) > last(3) and the flat comparison reports "no
        // movement" on a run whose fault is corroborated.
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"),
                manifest(100, 2, 6, "leader_kill", "3000"));
        Files.writeString(dir.resolve("throughput.csv"), "0,100\n1,100\n2,100\n3,0\n4,90\n5,100\n");
        long f = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        metric(dir, "etcd_leader_chg",
                (f - 5) + ",10.0.0.11,5\n" + (f + 5) + ",10.0.0.11,5\n"
              + (f - 5) + ",10.0.0.12,2\n" + (f + 5) + ",10.0.0.12,3\n");

        assertEquals(State.PASS, stateOf(ValidityChecker.check(dir), "fault_ground_truth"),
                "10.0.0.12 stepped 2 -> 3 inside the window; that IS the witness");
    }

    @Test
    void theExporterSOwnFourColumnLayoutGroupsBySeries(@TempDir Path dir) throws IOException {
        // The fixtures above use this test's 3-column helper. PRODUCTION
        // writes four — "t_unix,t_iso,series,value" (PrometheusExporter#header)
        // — and the drift between what the exporter WRITES and what this
        // checker READS is exactly what metricValues' javadoc warns about.
        // Same M1 shape, written the way the exporter really writes it.
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"),
                manifest(100, 2, 6, "leader_kill", "3000"));
        Files.writeString(dir.resolve("throughput.csv"), "0,100\n1,100\n2,100\n3,0\n4,90\n5,100\n");
        long f = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        Files.createDirectories(dir.resolve("metrics"));
        Files.writeString(dir.resolve("metrics").resolve("etcd_leader_chg.csv"),
                "t_unix,t_iso,series,value\n"
                + (f - 5) + "," + Instant.ofEpochSecond(f - 5) + ",instance=10.0.0.11:2381,4\n"
                + (f + 5) + "," + Instant.ofEpochSecond(f + 5) + ",instance=10.0.0.11:2381,4\n"
                + (f - 5) + "," + Instant.ofEpochSecond(f - 5) + ",instance=10.0.0.12:2381,1\n"
                + (f + 5) + "," + Instant.ofEpochSecond(f + 5) + ",instance=10.0.0.12:2381,2\n");

        assertEquals(State.PASS, stateOf(ValidityChecker.check(dir), "fault_ground_truth"),
                "the :2381 series that stepped 1 -> 2 is the witness, whatever order"
                        + " the exporter wrote the series in");
    }

    @Test
    void faultRunWithoutCorroborationFailsForReclassification(@TempDir Path dir) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"),
                manifest(100, 2, 6, "leader_kill", "3000"));
        Files.writeString(dir.resolve("throughput.csv"), "0,100\n1,100\n2,100\n3,100\n4,100\n5,100\n");
        long faultEpoch = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        // Counter present but FLAT — a leader_kill that didn't change the leader.
        metric(dir, "etcd_leader_chg",
                (faultEpoch - 5) + ",10.0.0.11,2\n" + (faultEpoch + 5) + ",10.0.0.11,2\n");
        metric(dir, "node_up",
                (faultEpoch) + ",10.0.0.11,1\n");
        Report r = ValidityChecker.check(dir);
        assertEquals(State.FAIL, stateOf(r, "fault_ground_truth"),
                "no corroboration — the run must be reclassified, not averaged in");
        assertTrue(r.gates().stream().anyMatch(g -> g.gate().equals("fault_ground_truth")
                && g.detail().contains("reclassify")));
    }

    @Test
    void checkTreeCountsValidRuns(@TempDir Path root) throws IOException {
        baseline(root.resolve("etcd/baseline/size3/r01"), 100, new int[]{100, 100, 100, 100, 100, 100});
        baseline(root.resolve("etcd/baseline/size3/r02"), 100, new int[]{50, 50, 50, 50, 50, 50}); // under-rate
        assertEquals(1, ValidityChecker.checkTree(root), "one valid, one client-bound");
    }

    // ---- F40: every metric the checker consults must have a producer ----

    @Test
    void everyConsultedMetricNameExistsInTheExportQuerySet() throws IOException {
        // The cross-layer contract pin: metrics/<name>.csv files come from
        // export_queries.txt (M5.4 runs exactly those queries). A gate
        // reading a name no query produces would FAIL every run via the
        // meta-rule with a FALSE "broken retrieval" diagnosis — exactly how
        // clock_offset shipped unbacked (F40). Drift now fails HERE first.
        Path queries = Path.of("../observability/export_queries.txt");
        assertTrue(Files.exists(queries), "export_queries.txt must be in the repo at " + queries);
        var produced = Files.readAllLines(queries).stream()
                .filter(l -> !l.strip().startsWith("#") && l.contains("|"))
                .map(l -> l.substring(0, l.indexOf('|')).strip())
                .filter(n -> !n.isEmpty())
                .collect(java.util.stream.Collectors.toSet());
        for (String needed : ValidityChecker.CONSULTED_METRICS) {
            assertTrue(produced.contains(needed),
                    "checker consults metric '" + needed + "' but no export query produces it"
                            + " (defined names: " + produced + ")");
        }
    }

    // ---- F41: gate-3 corroboration is per-system, honest where a system
    //      structurally has no server-side series ----

    private static void faultRun(Path dir, String system) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"),
                manifest(100, 2, 6, "leader_kill", "3000").replace("\"etcd\"", "\"" + system + "\""));
        Files.writeString(dir.resolve("throughput.csv"), "0,100\n1,100\n2,100\n3,0\n4,90\n5,100\n");
    }

    @Test
    void kafkaFaultRunCorroboratedByUnderReplicatedPartitionsPasses(@TempDir Path dir) throws IOException {
        faultRun(dir, "kraft");
        long faultEpoch = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        // URP rises above zero inside the window: replication degraded —
        // the broker fault is corroborated (the F6 dashboards' signature).
        metric(dir, "kafka_urp",
                (faultEpoch - 5) + ",10.0.0.11,0\n" + (faultEpoch + 5) + ",10.0.0.11,4\n");
        Report r = ValidityChecker.check(dir);
        assertEquals(State.PASS, stateOf(r, "fault_ground_truth"),
                "URP > 0 within 60 s after the mark corroborates a Kafka broker fault");
    }

    @Test
    void kafkaFaultRunWithFlatUrpFailsForReclassification(@TempDir Path dir) throws IOException {
        faultRun(dir, "kafka_zk");
        long faultEpoch = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        metric(dir, "kafka_urp",
                (faultEpoch - 5) + ",10.0.0.11,0\n" + (faultEpoch + 5) + ",10.0.0.11,0\n");
        metric(dir, "node_up", faultEpoch + ",10.0.0.11,1\n");
        Report r = ValidityChecker.check(dir);
        assertEquals(State.FAIL, stateOf(r, "fault_ground_truth"),
                "flat URP = the fault left no trace — reclassify");
    }

    @Test
    void cometBftRoundsAreAGaugeSoARecoveredChainStillCorroborates(@TempDir Path dir)
            throws IOException {
        // 1.1 (M2): cmt_rounds is the CURRENT round, a gauge. A height that
        // needed extra rounds after the kill reads 0 -> 2 -> 0 once the chain
        // recovers; read as a counter (last > first) that is "no movement".
        faultRun(dir, "tendermint");
        long faultEpoch = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        metric(dir, "cmt_rounds", (faultEpoch - 5) + ",10.0.0.12,0\n"
                + (faultEpoch + 5) + ",10.0.0.12,2\n" + (faultEpoch + 15) + ",10.0.0.12,0\n");
        metric(dir, "node_up", faultEpoch + ",10.0.0.12,1\n");
        assertEquals(State.PASS, stateOf(ValidityChecker.check(dir), "fault_ground_truth"),
                "an extra round inside the window corroborates the fault");
    }

    @Test
    void cometBftKillIsSeenByMissingValidatorsWhenNoScrapeCatchesAnExtraRound(@TempDir Path dir)
            throws IOException {
        // PLAN 2.5 (F-S5), fake cloud 2026-12-17: after killing validator 0,
        // heights 14/18/22/26 needed round 1 (CometBFT logs), but round 1
        // lasts less than one 5 s scrape, so every cmt_rounds sample read 0.
        // cometbft_consensus_missing_validators went 0 -> 1 on the three
        // survivors and stayed 1: the dead validator signs no later block.
        faultRun(dir, "tendermint");
        long faultEpoch = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        metric(dir, "cmt_rounds", (faultEpoch - 5) + ",10.0.0.12,0\n"
                + (faultEpoch + 5) + ",10.0.0.12,0\n" + (faultEpoch + 15) + ",10.0.0.12,0\n");
        metric(dir, "cmt_missing_vals", (faultEpoch - 5) + ",10.0.0.12,0\n"
                + (faultEpoch + 5) + ",10.0.0.12,1\n" + (faultEpoch + 10) + ",10.0.0.12,1\n"
                + (faultEpoch + 15) + ",10.0.0.12,1\n");
        metric(dir, "node_up", faultEpoch + ",10.0.0.12,1\n");
        assertEquals(State.PASS, stateOf(ValidityChecker.check(dir), "fault_ground_truth"),
                "a validator missing from the commits after the mark corroborates the kill");
    }

    @Test
    void cometBftAtRoundZeroThroughoutFailsForReclassification(@TempDir Path dir)
            throws IOException {
        faultRun(dir, "tendermint");
        long faultEpoch = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        metric(dir, "cmt_rounds", (faultEpoch - 5) + ",10.0.0.12,0\n"
                + (faultEpoch + 5) + ",10.0.0.12,0\n");
        metric(dir, "node_up", faultEpoch + ",10.0.0.12,1\n");
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "fault_ground_truth"),
                "a chain that never left round 0 shows no trace of the fault");
    }

    @Test
    void paxiWithNoEventsAuditStillSkipsRatherThanGuessing(@TempDir Path dir) throws IOException {
        // Paxi exposes NO server-side metrics (documented §2/§7 limitation)
        // and the preregistered F26 wedge has no leader change BY DESIGN — an
        // evaluated FAIL would misread both. Until P4.5 this SKIPped naming
        // the events audit as the FUTURE source; the audit now exists, so the
        // SKIP narrowed to the case where it was not collected for this cell.
        // The behaviour changed because the dependency landed, which is the
        // right reason for a test to change.
        faultRun(dir, "paxos");
        metric(dir, "node_up", "1000,10.0.0.11,1\n");
        Report r = ValidityChecker.check(dir);
        assertEquals(State.SKIP, stateOf(r, "fault_ground_truth"));
        assertTrue(r.gates().stream().anyMatch(g -> g.gate().equals("fault_ground_truth")
                        && g.detail().contains("no events/ audit")),
                "the SKIP must say WHY nothing could corroborate it");
    }

    // ---- F42: HotStuff runs must not fail gates they structurally
    //      cannot have inputs for ----

    @Test
    void hotstuffRunSkipsThroughputGatesItStructurallyCannotHave(@TempDir Path dir) throws IOException {
        // A HotStuff run dir has summary.txt + logs/, no throughput.csv or
        // latency.csv (its client SUMMARY is the metrics source, P2.5) —
        // rate_adherence/convergence have no input BY DESIGN, not by breakage.
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"),
                manifest(100, 2, 6, "baseline", null).replace("\"etcd\"", "\"hotstuff\""));
        Files.writeString(dir.resolve("summary.txt"), "(SUMMARY placeholder)");
        Report r = ValidityChecker.check(dir);
        assertEquals(State.SKIP, stateOf(r, "rate_adherence"));
        assertEquals(State.SKIP, stateOf(r, "convergence"));
        assertTrue(r.valid(), "no evaluated gate failed — valid as far as evaluated");
    }

    // ---- F43: the two §4 gate halves with no collector yet must appear
    //      as LOUD skips, not vanish ----

    @Test
    void unimplementedGateHalvesAppearAsLoudSkips(@TempDir Path dir) throws IOException {
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        Report r = ValidityChecker.check(dir);
        assertEquals(State.SKIP, stateOf(r, "window_headroom"),
                "gate 1's window-ceiling half awaits harness self-metrics (M5.3)");
        assertEquals(State.SKIP, stateOf(r, "container_restarts"),
                "gate 4's restart-audit half awaits the docker-events audit (P4.5)");
    }

    // ---- F44: one corrupt run dir must not abort the whole tree walk ----

    @Test
    void checkTreeRecordsAnUncheckableRunAndContinues(@TempDir Path root) throws IOException {
        baseline(root.resolve("etcd/baseline/size3/r01"), 100, new int[]{100, 100, 100, 100, 100, 100});
        Path corrupt = root.resolve("etcd/baseline/size3/r02");
        Files.createDirectories(corrupt);
        Files.writeString(corrupt.resolve("manifest.json"), "{not json");
        baseline(root.resolve("etcd/baseline/size3/r03"), 100, new int[]{100, 100, 100, 100, 100, 100});
        assertEquals(2, ValidityChecker.checkTree(root),
                "the corrupt run counts as not-valid; the runs after it are still checked");
    }

    // ---- F52: error_rate was written by the writer and gated by NOBODY ----
    // status tolerates up to 50% failures and rate_adherence SKIPs for
    // saturation runs, so a baseline that failed 49% of its operations
    // reported valid: true. The gate is BASELINE-ONLY by decision (D15/F52):
    // fault runs are SUPPOSED to error, and gating them would exclude exactly
    // the preregistered failure evidence — the F26 paxi wedge and the
    // DOUBLE_KILL liveness demo (ledger note N1). F6 (R7) keeps that, and
    // gates a fault run on its pre-fault window [warmup, mark) only.

    @Test
    void baselineThatFailedHalfItsOperationsIsNotValid(@TempDir Path dir) throws IOException {
        runWithErrorRate(dir, "baseline", 0.49, null);
        Report r = ValidityChecker.check(dir);
        assertEquals(State.FAIL, stateOf(r, "baseline_error_rate"),
                "a baseline losing 49% of its ops is not a steady-state measurement");
        assertFalse(r.valid(), "a FAILed gate makes the run invalid");
    }

    @Test
    void theBaselineGateReadsTheSameFractionAsStatusUnsentIncluded(@TempDir Path dir)
            throws IOException {
        // review-B1: status judges non_committed_rate (UNSENT included, over
        // the measurement window); the gate read error_rate (no UNSENT). One
        // number for both: 0 errors but 2 % never sent FAILs the gate.
        Path unsent = dir.resolve("unsent");
        runWithErrorRate(unsent, "baseline", 0.0, null);
        Path f = unsent.resolve("manifest.json");
        Files.writeString(f, Files.readString(f).replace(
                "\"non_committed_rate\": 0.0", "\"non_committed_rate\": 0.02"));
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(unsent), "baseline_error_rate"));

        Path unmeasured = dir.resolve("unmeasured");
        runWithErrorRate(unmeasured, "baseline", 0.0, null);
        f = unmeasured.resolve("manifest.json");
        Files.writeString(f, Files.readString(f).replace("  \"non_committed_rate\": 0.0,\n", ""));
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(unmeasured), "baseline_error_rate"),
                "no non-committed fraction recorded: absent is not zero");
    }

    @Test
    void cleanBaselinePassesTheErrorGate(@TempDir Path dir) throws IOException {
        runWithErrorRate(dir, "baseline", 0.0, null);
        Report r = ValidityChecker.check(dir);
        assertEquals(State.PASS, stateOf(r, "baseline_error_rate"));
        assertTrue(r.valid());
    }

    @Test
    void aBaselineJustUnderTheThresholdStillPasses(@TempDir Path dir) throws IOException {
        // The boundary is worth pinning: 1% is PROVISIONAL until M6.2 fixes
        // it from pilot variance, and it was chosen from measured evidence
        // (M0: 0 errors; the CometBFT G1 acceptance: <1%).
        runWithErrorRate(dir, "baseline", 0.009, null);
        assertEquals(State.PASS, stateOf(ValidityChecker.check(dir), "baseline_error_rate"));
    }

    /** Adds one field to a fixture manifest (F6). */
    private static void addField(Path dir, String key, String value) throws IOException {
        Path f = dir.resolve("manifest.json");
        Files.writeString(f, Files.readString(f)
                .replaceFirst("\n}\n$", ",\n  \"" + key + "\": " + value + "\n}\n"));
    }

    @Test
    void faultRunsAreJudgedOnThePreFaultWindowOnly(@TempDir Path dir) throws IOException {
        // F6 (R7): errors after the mark are data, never a failure criterion
        // (the paxi wedge, the double_kill liveness demo, N1). Errors BEFORE
        // the mark mean the run was not at steady state when the fault hit.
        Path clean = dir.resolve("clean");
        runWithErrorRate(clean, "leader_kill", 0.49, "3000");
        addField(clean, "pre_mark_non_committed_rate", "0.0");
        assertEquals(State.PASS, stateOf(ValidityChecker.check(clean), "baseline_error_rate"),
                "49 % errors, all after the mark, is the fault's own evidence");

        Path dirty = dir.resolve("dirty");
        runWithErrorRate(dirty, "leader_kill", 0.49, "3000");
        addField(dirty, "pre_mark_non_committed_rate", "0.02");
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dirty), "baseline_error_rate"));

        Path unmeasured = dir.resolve("unmeasured");
        runWithErrorRate(unmeasured, "leader_kill", 0.0, "3000");
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(unmeasured), "baseline_error_rate"),
                "no pre-fault fraction recorded: absent is not zero");
    }

    @Test
    void rateAdherenceUsesOnlyThePreFaultWindowOnFaultRuns(@TempDir Path dir) throws IOException {
        // F6 (R8): the rate before the kill at 12 s, 0 after it. The fault
        // run kept its rate until the mark: PASS. The same series on a
        // baseline is a client or system that stopped: FAIL.
        int[] series = constant(20, 100);
        java.util.Arrays.fill(series, 12, 20, 0);
        Path fault = dir.resolve("fault");
        Files.createDirectories(fault);
        Files.writeString(fault.resolve("manifest.json"), manifest(100, 2, 20, "leader_kill", "12000"));
        perSecond(fault, series, series);
        assertEquals(State.PASS, stateOf(ValidityChecker.check(fault), "rate_adherence"));

        Path base = dir.resolve("base");
        Files.createDirectories(base);
        Files.writeString(base.resolve("manifest.json"), manifest(100, 2, 20, "baseline", null));
        perSecond(base, series, series);
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(base), "rate_adherence"));

        // A fault run with no mark has no pre-fault window to judge.
        Path unmarked = dir.resolve("unmarked");
        Files.createDirectories(unmarked);
        Files.writeString(unmarked.resolve("manifest.json"), manifest(100, 2, 20, "leader_kill", null));
        perSecond(unmarked, series, series);
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(unmarked), "rate_adherence"));
    }

    // ---- D46: the schedule is judged by due second, not by completion second ----

    /** An E5 CometBFT run: 30 ops/s, warmup 60 s, kill marked at 120.169 s. */
    private static void cometKill(Path dir, int[] completed, int[] dueCommitted) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), manifest(30, 60, 240, "leader_kill", "120169"));
        perSecond(dir, completed, dueCommitted);
    }

    @Test
    void aBlockEdgeDoesNotFailAClientThatKeptItsSchedule(@TempDir Path dir) throws IOException {
        // tendermint-n4-lk-r25-b2-1 of 19 Dec 2026: 1766 of 1800 ops completed
        // in [60, 120) because a block landed just outside it. Every op due
        // there committed on schedule, so the client was not the limit.
        // One loss at each end of the window (the block before it took the ops).
        int[] completed = constant(240, 30);
        completed[59] = 45;
        completed[60] = 15;
        completed[119] = 11;
        cometKill(dir, completed, constant(240, 30));
        Report r = ValidityChecker.check(dir);
        assertEquals(State.PASS, stateOf(r, "rate_adherence"), detailOf(r, "rate_adherence"));
        assertTrue(detailOf(r, "rate_adherence").contains("98.1%"),
                "the completion rate is still reported: " + detailOf(r, "rate_adherence"));
    }

    @Test
    void aBlockEdgeDoesNotFailABaselineEither(@TempDir Path dir) throws IOException {
        int[] completed = constant(180, 100);
        completed[179] = 0;
        completed[178] = 20;   // 180 of 12 000 ops still in the next block: 98.5 %
        Files.writeString(dir.resolve("manifest.json"), manifest(100, 60, 180, "baseline", null));
        perSecond(dir, completed, constant(180, 100));
        Report r = ValidityChecker.check(dir);
        assertEquals(State.PASS, stateOf(r, "rate_adherence"), detailOf(r, "rate_adherence"));
    }

    @Test
    void aRunThatFallsBehindFailsEvenIfEveryOpCommitsInTime(@TempDir Path dir) throws IOException {
        // 97 of the 100 planned ops/s for 120 s: at the end the run is 3.6 s
        // behind. Every op still commits inside the 5 s bound, so the due
        // count alone reads 100 % for a rate that the run did not hold.
        int[] completed = constant(180, 97);
        java.util.Arrays.fill(completed, 0, 60, 100);
        Files.writeString(dir.resolve("manifest.json"), manifest(100, 60, 180, "baseline", null));
        perSecond(dir, completed, constant(180, 100));
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "rate_adherence"));
    }

    @Test
    void bothConditionsAllowExactlyOnePercent(@TempDir Path dir) throws IOException {
        // 12 000 planned ops in [60, 180): 120 may be missing, 121 may not.
        for (int missing : new int[]{120, 121}) {
            State want = missing == 120 ? State.PASS : State.FAIL;
            int[] lost = constant(180, 100);
            lost[100] = 0;
            lost[101] = 200 - missing;
            for (boolean byDue : new boolean[]{true, false}) {
                Path d = dir.resolve(missing + "-" + byDue);
                Files.createDirectories(d);
                Files.writeString(d.resolve("manifest.json"), manifest(100, 60, 180, "baseline", null));
                perSecond(d, byDue ? constant(180, 100) : lost, byDue ? lost : constant(180, 100));
                assertEquals(want, stateOf(ValidityChecker.check(d), "rate_adherence"),
                        missing + " missing, " + (byDue ? "by due second" : "in the backlog"));
            }
        }
    }

    /** The rate gate of a baseline at 100 ops/s, warmup 60 s, 180 s, with
     *  every op on schedule: only the backlog condition can fail it. */
    private static State backlogVerdict(Path dir, int[] completed) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), manifest(100, 60, 180, "baseline", null));
        perSecond(dir, completed, constant(180, 100));
        return stateOf(ValidityChecker.check(dir), "rate_adherence");
    }

    @Test
    void theBacklogIsReadJustAfterABlockAtBothEnds(@TempDir Path dir) throws IOException {
        // A block of 200 ops every 2 s. The backlog swings by 100 ops, which
        // is not growth; 150 ops that never commit are (limit 120).
        int[] blocks = new int[180];
        for (int t = 0; t < 180; t += 2) blocks[t] = 200;
        assertEquals(State.PASS, backlogVerdict(dir.resolve("blocks"), blocks));
        blocks[100] = 50;
        assertEquals(State.FAIL, backlogVerdict(dir.resolve("lost"), blocks));
    }

    @Test
    void theBacklogIsTheLowestOfTheLastTenSeconds(@TempDir Path dir) throws IOException {
        // 240 ops missing from second 170 on: second 170 itself, the first of
        // the last ten, still has a backlog of 100. One second earlier it has 200.
        int[] inside = constant(180, 100);
        inside[170] = 0;
        inside[171] = 0;
        inside[172] = 60;
        assertEquals(State.PASS, backlogVerdict(dir.resolve("inside"), inside));
        int[] before = constant(180, 100);
        before[169] = 0;
        before[170] = 0;
        before[171] = 60;
        assertEquals(State.FAIL, backlogVerdict(dir.resolve("before"), before));
    }

    @Test
    void aThroughputFileWithMissingSecondsFails(@TempDir Path dir) throws IOException {
        // The §4 meta-rule: 8 lost rows are not 8 quiet seconds.
        assertEquals(State.PASS, backlogVerdict(dir, constant(180, 100)));
        var rows = new java.util.ArrayList<>(Files.readAllLines(dir.resolve("throughput.csv")));
        rows.subList(100, 108).clear();
        Files.write(dir.resolve("throughput.csv"), rows);
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "rate_adherence"));
    }

    @Test
    void aKillThatReturnsLateDoesNotChargeItsOwnEffect(@TempDir Path dir) throws IOException {
        // tendermint-n4-lk-r25-b1-2-1 of 19 Dec 2026: kill planned at 120 s,
        // marked at 122.101 s. The window ends 5 s before the PLANNED kill,
        // which can never come after the real one.
        int[] completed = constant(240, 30);
        java.util.Arrays.fill(completed, 120, 240, 0);
        int[] due = constant(240, 30);
        java.util.Arrays.fill(due, 115, 240, 0);
        String m = manifest(30, 60, 240, "leader_kill", "122101");
        Files.writeString(dir.resolve("manifest.json"),
                m.replace("\"error_rate\"", "\"fault_at_secs\": 120,\n  \"error_rate\""));
        perSecond(dir, completed, due);
        Report r = ValidityChecker.check(dir);
        assertEquals(State.PASS, stateOf(r, "rate_adherence"), detailOf(r, "rate_adherence"));
    }

    @Test
    void theOpsInFlightAtTheKillAreNotChargedToTheClient(@TempDir Path dir) throws IOException {
        // An op due less than the 5 s bound before the mark can still be in
        // flight at the kill, so the fault may decide it. The judged window
        // ends at 120 - 5 = 115 s: 55 s x 30 = 1650 ops, limit 1633.5.
        int[] due = constant(240, 30);
        java.util.Arrays.fill(due, 115, 240, 0);
        cometKill(dir.resolve("atTheKill"), constant(240, 30), due);
        assertEquals(State.PASS, stateOf(ValidityChecker.check(dir.resolve("atTheKill")), "rate_adherence"));

        due[114] = 14;   // 16 missing: 1634, 99.03 %
        cometKill(dir.resolve("justInside"), constant(240, 30), due);
        assertEquals(State.PASS, stateOf(ValidityChecker.check(dir.resolve("justInside")), "rate_adherence"));

        due[114] = 13;   // 17 missing: 1633, 98.97 %
        cometKill(dir.resolve("justUnder"), constant(240, 30), due);
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir.resolve("justUnder")), "rate_adherence"));
    }

    @Test
    void aKillInsideTheBoundAfterTheWarmupLeavesNothingToJudge(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("manifest.json"), manifest(30, 60, 240, "leader_kill", "65900"));
        perSecond(dir, constant(240, 30), constant(240, 30));
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "rate_adherence"));
    }

    @Test
    void aBaselineCountsTheOpsItNeverSent(@TempDir Path dir) throws IOException {
        // A backlog at the end: the ops due in the last second never left.
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        perSecond(dir, constant(6, 100), new int[]{100, 100, 100, 100, 100, 90});
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "rate_adherence"));
    }

    @Test
    void aRunWithoutTheDueSecondCountFailsRatherThanPasses(@TempDir Path dir) throws IOException {
        // The §4 meta-rule: absent is not on schedule.
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        Files.writeString(dir.resolve("outcomes.csv"), "t_off,committed,rejected,indeterminate\n"
                + "2,100,0,0\n3,100,0,0\n4,100,0,0\n5,100,0,0\n");
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "rate_adherence"), "no column");
        Files.delete(dir.resolve("outcomes.csv"));
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "rate_adherence"), "no file");
    }

    @Test
    void aManifestWithNoErrorRateFieldFailsRatherThanPasses(@TempDir Path dir) throws IOException {
        // The §4 meta-rule applied to a manifest field: a v1 manifest that
        // never recorded error_rate must not be waved through as if it had
        // recorded zero. Absent is not zero — the same rule the writer
        // follows for the fault fields (F70).
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), "{\n"
                + "  \"system\": \"etcd\",\n  \"scenario\": \"baseline\",\n"
                + "  \"started_at\": \"2026-08-03T14:00:00Z\",\n  \"rate_ops_s\": 100,\n"
                + "  \"warmup_secs\": 2,\n  \"duration_secs\": 6\n}\n");
        StringBuilder tp = new StringBuilder();
        for (int t = 0; t < 6; t++) tp.append(t).append(",100\n");
        Files.writeString(dir.resolve("throughput.csv"), tp.toString());

        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "baseline_error_rate"),
                "a missing error_rate is an unmeasured error rate, not a zero one");
    }

    // ---- S2.1a/S2.2: the RULE ships with the verdict ----

    @Test
    void everyGateTheCheckerEmitsHasADeclaredRuleAndViceVersa(@TempDir Path dir)
            throws IOException {
        // The F40 drift class in a new costume: a rule with no gate is dead
        // text, and a gate with no rule writes a verdict nobody can audit.
        // Pinning both directions is what stops them separating.
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        var emitted = ValidityChecker.check(dir).gates().stream()
                .map(GateResult::gate).collect(java.util.stream.Collectors.toSet());
        assertEquals(emitted, ValidityChecker.GATE_SPECS.keySet(),
                "declared rules and emitted gates must be the same set");
        ValidityChecker.GATE_SPECS.forEach((gate, spec) -> {
            assertFalse(spec.reference().isBlank(), gate + " must cite its methodology §");
            assertFalse(spec.falsePositives().isBlank(),
                    gate + " must say what would make a FAIL a false positive");
        });
    }

    @Test
    void theVerdictCarriesTheThresholdThatJudgedIt(@TempDir Path dir) throws IOException {
        // M6.2 retunes every PROVISIONAL threshold from pilot variance, so
        // runs either side of that are judged by different numbers. Without
        // the value in the verdict, nobody can tell which judged this one.
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        ValidityChecker.check(dir);
        String v = Files.readString(dir.resolve("validity.json"));
        assertTrue(v.contains("\"threshold\": \"ops due in the window that committed within 5 s"
                + " of their planned send time / planned ops >= 0.99; growth of the backlog"
                + " over the window / planned ops <= 0.01\""), v);
        assertTrue(v.contains("\"reference\": \"§4.1 / D46\""), v);
    }

    @Test
    void onlyAFailCarriesItsFalsePositiveTriage(@TempDir Path dir) throws IOException {
        runWithErrorRate(dir, "baseline", 0.49, null);
        ValidityChecker.check(dir);
        String v = Files.readString(dir.resolve("validity.json"));
        assertTrue(v.contains("check_before_believing"),
                "a FAILed gate must say what to rule out first: " + v);
        // A PASS does not: attaching triage to every green gate would bury
        // the one line a reader has to act on.
        long occurrences = v.lines().filter(l -> l.contains("check_before_believing")).count();
        assertEquals(1, occurrences, v);
    }

    @Test
    void aQuoteInAGateDetailCannotBreakTheReportJson(@TempDir Path dir) throws IOException {
        // The report is assembled by hand like the manifest, so F21's class
        // applies: unescaped text emits broken JSON that every downstream
        // reader then fails on. gate 3's FAIL detail quotes the scenario.
        runWithErrorRate(dir, "leader_kill", 0.0, null);
        ValidityChecker.check(dir);
        String v = Files.readString(dir.resolve("validity.json"));
        new com.fasterxml.jackson.databind.ObjectMapper().readTree(v); // must parse
        assertTrue(v.contains("fault_ground_truth"), v);
    }

    // ---- M5.3/S3.3: window_headroom is an EVALUATED gate at last ----

    @Test
    void aPinnedInFlightWindowMeansTheCLIENTWasTheCeiling(@TempDir Path dir) throws IOException {
        // Little's Law: at full occupancy the reported number is
        // window/latency, which is a fact about the harness. This project met
        // that confusion twice (P2.2c, P2.3) and diagnosed it by hand both
        // times.
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), "{\n"
                + "  \"system\": \"etcd\",\n  \"scenario\": \"baseline\",\n"
                + "  \"started_at\": \"2026-08-03T14:00:00Z\",\n  \"rate_ops_s\": 100,\n"
                + "  \"warmup_secs\": 2,\n  \"duration_secs\": 6,\n  \"window\": 64,\n"
                + "  \"error_rate\": 0.0\n}\n");
        StringBuilder tp = new StringBuilder();
        for (int t = 0; t < 6; t++) tp.append(t).append(",100\n");
        Files.writeString(dir.resolve("throughput.csv"), tp.toString());
        metric(dir, "harness_inflight", samples("loadgen", 0, 20, 63));

        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "window_headroom"),
                "63 of 64 is 98% occupancy — window-bound, not system-bound");
    }

    @Test
    void aRunWithHeadroomPassesAndSaturationDoesNotApply(@TempDir Path dir) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), "{\n"
                + "  \"system\": \"etcd\",\n  \"scenario\": \"baseline\",\n"
                + "  \"started_at\": \"2026-08-03T14:00:00Z\",\n  \"rate_ops_s\": 100,\n"
                + "  \"warmup_secs\": 2,\n  \"duration_secs\": 6,\n  \"window\": 64,\n"
                + "  \"error_rate\": 0.0\n}\n");
        StringBuilder tp = new StringBuilder();
        for (int t = 0; t < 6; t++) tp.append(t).append(",100\n");
        Files.writeString(dir.resolve("throughput.csv"), tp.toString());
        metric(dir, "harness_inflight", samples("loadgen", 0, 8, 12));
        assertEquals(State.PASS, stateOf(ValidityChecker.check(dir), "window_headroom"));

        // Saturation PINS the window BY METHOD (Paxi's procedure) — gating it
        // there would fail every run that did what it was told. The gate does
        // not apply (NA, no grade cost), as rate_adherence there (decision 4).
        baseline(dir, 0, new int[]{500, 500, 500, 500, 500, 500});
        metric(dir, "harness_inflight", "1000,loadgen,64\n");
        assertEquals(State.NA, stateOf(ValidityChecker.check(dir), "window_headroom"));
    }

    @Test
    void aFaultRunsWindowIsJudgedBeforeTheKillOnly(@TempDir Path dir) throws IOException {
        // Coordinator decision 3 (F7): after the kill, hung ops pin the window
        // by design; that is the fault's effect, censored in failover_censored.
        // Headroom is judged on [warmup, mark): started 14:00:00, warmup 2 s,
        // kill at +3 s. 12/64 before the kill, 64/64 after it.
        long start = Instant.parse("2026-08-03T14:00:00Z").getEpochSecond();
        String inflight = (start + 1) + ",loadgen,64\n" + (start + 2) + ",loadgen,12\n"
                + (start + 4) + ",loadgen,64\n";
        Path fault = dir.resolve("fault");
        faultRun(fault, "etcd");
        Path f = fault.resolve("manifest.json");
        Files.writeString(f, Files.readString(f).replace("\"rate_ops_s\": 100,",
                "\"rate_ops_s\": 100,\n  \"window\": 64,"));
        metric(fault, "harness_inflight", inflight);
        assertEquals(State.PASS, stateOf(ValidityChecker.check(fault), "window_headroom"));

        // The same series on a baseline: pinned, FAIL.
        Path base = dir.resolve("base");
        Files.createDirectories(base);
        Files.writeString(base.resolve("manifest.json"), Files.readString(f)
                .replace("\"leader_kill\"", "\"baseline\"")
                .replace("\"fault_injected_at_ms\": 3000", "\"fault_injected_at_ms\": null"));
        Files.copy(fault.resolve("throughput.csv"), base.resolve("throughput.csv"));
        metric(base, "harness_inflight", inflight);
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(base), "window_headroom"));

        // A fault run with no sample before the kill has no evidence: FAIL.
        Path late = dir.resolve("late");
        faultRun(late, "etcd");
        Files.copy(f, late.resolve("manifest.json"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        metric(late, "harness_inflight", (start + 4) + ",loadgen,12\n");
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(late), "window_headroom"));
    }

    // ---- S3.4/P4.5: the docker-events audit closes two gates ----

    private static void events(Path dir, String lines) throws IOException {
        Path e = dir.resolve("events");
        Files.createDirectories(e);
        Files.writeString(e.resolve("10.0.0.11.txt"), lines);
    }

    @Test
    void aBaselineThatKilledAContainerBrokeStationarity(@TempDir Path dir) throws IOException {
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        events(dir, "1723600000 thesis-etcd1 die\n");
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "container_restarts"),
                "a baseline measured a cluster that changed under it");
    }

    @Test
    void aQuietBaselinePassesTheRestartGate(@TempDir Path dir) throws IOException {
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        events(dir, "1723600000 thesis-etcd1 health_status\n");
        assertEquals(State.PASS, stateOf(ValidityChecker.check(dir), "container_restarts"));
    }

    @Test
    void aFaultRunIsEXPECTEDToShowAKillAndFailsWhenItDoesNot(@TempDir Path dir)
            throws IOException {
        // The reason this gate could not simply count events: a fault run's
        // own kill is BY DESIGN, so counting would fail exactly the runs the
        // campaign exists to produce. Read against the scenario, the same
        // audit becomes evidence instead of an alarm.
        runWithErrorRate(dir, "leader_kill", 0.0, "3000");
        events(dir, "1723600000 thesis-etcd2 die\n");
        assertEquals(State.PASS, stateOf(ValidityChecker.check(dir), "container_restarts"));

        events(dir, "1723600000 thesis-etcd2 health_status\n");
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "container_restarts"),
                "no container died in a kill run — the fault did not land");
    }

    @Test
    void paxiAndHotstuffFinallyHaveAKillWitness(@TempDir Path dir) throws IOException {
        // F41 deferred this to P4.5. These two expose NO server metrics at
        // all, so the events audit is not a fallback for them — it is the
        // only possible ground truth, and for a kill it is a better one than
        // any gauge because it observes the process dying rather than
        // inferring it from a counter.
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), "{\n"
                + "  \"system\": \"paxos\",\n  \"scenario\": \"leader_kill\",\n"
                + "  \"started_at\": \"2026-08-03T14:00:00Z\",\n  \"rate_ops_s\": 100,\n"
                + "  \"warmup_secs\": 2,\n  \"duration_secs\": 6,\n  \"window\": 64,\n"
                + "  \"error_rate\": 0.0,\n  \"fault_injected_at_ms\": 3000\n}\n");
        StringBuilder tp = new StringBuilder();
        for (int t = 0; t < 6; t++) tp.append(t).append(",100\n");
        Files.writeString(dir.resolve("throughput.csv"), tp.toString());

        events(dir, "1723600000 thesis-paxi2 die\n");
        assertEquals(State.PASS, stateOf(ValidityChecker.check(dir), "fault_ground_truth"),
                "the audit IS paxi's ground truth — it has nothing else");

        events(dir, "1723600000 thesis-paxi2 health_status\n");
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "fault_ground_truth"),
                "nothing died, so the fault did not land where the run claims");
    }

    @Test
    void aFaultMarkInsideTheWarmupFailsConvergenceForThatReason(@TempDir Path dir)
            throws IOException {
        // Review B-S N3: with the mark at 1.5 s and the warmup 2 s, F-S7's
        // head [warmup, mark) is empty; the mean of nothing (0) used to FAIL
        // as "still ramping" — closed, but with the wrong reason.
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"),
                manifest(100, 2, 6, "leader_kill", "1500"));
        Files.writeString(dir.resolve("throughput.csv"),
                "0,100\n1,100\n2,0\n3,0\n4,100\n5,100\n");
        Report r = ValidityChecker.check(dir);
        assertEquals(State.FAIL, stateOf(r, "convergence"));
        String detail = r.gates().stream().filter(g -> g.gate().equals("convergence"))
                .findFirst().orElseThrow().detail();
        assertTrue(detail.contains("no pre-fault window"), detail);
    }

    // ---- review B-S M1: one noisy missing-validators sample is not a kill ----

    @Test
    void oneNoisyMissingValidatorSampleAfterTheMarkDoesNotCorroborate(@TempDir Path dir)
            throws IOException {
        // Shape of baseline tendermint-n4-r75-b1 (pass 3, NO fault): one node
        // read cmt_missing_vals = 1 at a single timestamp, 1 of 44 samples. A
        // dead validator signs no later block, so after a real kill the gauge
        // stays above zero on every survivor (run-s 29..59 in the lk run).
        faultRun(dir, "tendermint");
        long f = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        metric(dir, "cmt_rounds", (f - 5) + ",10.0.0.13,0\n" + (f + 5) + ",10.0.0.13,0\n"
                + (f + 10) + ",10.0.0.13,0\n" + (f + 15) + ",10.0.0.13,0\n");
        metric(dir, "cmt_missing_vals", (f - 5) + ",10.0.0.13,0\n" + (f + 5) + ",10.0.0.13,0\n"
                + (f + 10) + ",10.0.0.13,1\n" + (f + 15) + ",10.0.0.13,0\n"
                + (f + 20) + ",10.0.0.13,0\n");
        metric(dir, "node_up", f + ",10.0.0.13,1\n");
        Report r = ValidityChecker.check(dir);
        assertEquals(State.FAIL, stateOf(r, "fault_ground_truth"),
                "a single sample is noise that no-fault runs show, not a missing validator");
        assertTrue(r.gates().stream().anyMatch(g -> g.gate().equals("fault_ground_truth")
                        && g.detail().contains("cmt_missing_vals")),
                "N4: the reclassify text names both CometBFT witnesses");
    }

    @Test
    void missingValidatorsOnEveryNodeAtOneTimestampDoNotCorroborate(@TempDir Path dir)
            throws IOException {
        // Shape of baseline tendermint-n7-r100-b1 (pass 3, NO fault): four
        // nodes read 1 at ONE timestamp (17:09:11Z) and 0 on either side.
        faultRun(dir, "tendermint");
        long f = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        StringBuilder rows = new StringBuilder();
        for (String ip : new String[]{"10.0.0.11", "10.0.0.12", "10.0.0.13", "10.0.0.14"}) {
            for (int dt = 5; dt <= 25; dt += 5) {
                rows.append(f + dt).append(',').append(ip).append(dt == 15 ? ",1\n" : ",0\n");
            }
        }
        metric(dir, "cmt_missing_vals", rows.toString());
        metric(dir, "cmt_rounds", (f + 5) + ",10.0.0.11,0\n" + (f + 10) + ",10.0.0.11,0\n");
        metric(dir, "node_up", f + ",10.0.0.11,1\n");
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "fault_ground_truth"),
                "one noisy timestamp across nodes is still one sample per series");
    }

    @Test
    void missingValidatorsOnlyBeforeTheMarkDoNotCorroborate(@TempDir Path dir)
            throws IOException {
        faultRun(dir, "tendermint");
        long f = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        metric(dir, "cmt_missing_vals", (f - 15) + ",10.0.0.12,1\n" + (f - 10) + ",10.0.0.12,1\n"
                + (f - 5) + ",10.0.0.12,1\n" + (f + 5) + ",10.0.0.12,0\n"
                + (f + 10) + ",10.0.0.12,0\n" + (f + 15) + ",10.0.0.12,0\n");
        metric(dir, "cmt_rounds", (f + 5) + ",10.0.0.12,0\n");
        metric(dir, "node_up", f + ",10.0.0.12,1\n");
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "fault_ground_truth"),
                "a validator missing before the fault is not evidence of the fault");
    }

    // ---- F-S8 (PLAN 2.5): the witness must move AFTER the mark ----

    @Test
    void aCometBftRoundBeforeTheMarkDoesNotCorroborateTheKill(@TempDir Path dir)
            throws IOException {
        // Fake cloud 2026-12-17, pass 3: a host stall made one height need
        // round 1 at run-s 14; the kill came at 21.8 s and no later sample
        // left round 0. The +-60 s window covered the whole 40 s run, so a
        // movement 8 s BEFORE the fault "corroborated" it.
        faultRun(dir, "tendermint");
        long f = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        metric(dir, "cmt_rounds", (f - 8) + ",10.0.0.12,1\n" + (f - 3) + ",10.0.0.12,0\n"
                + (f + 2) + ",10.0.0.12,0\n" + (f + 7) + ",10.0.0.12,0\n");
        metric(dir, "cmt_missing_vals", (f - 8) + ",10.0.0.12,0\n"
                + (f + 2) + ",10.0.0.12,0\n" + (f + 7) + ",10.0.0.12,0\n");
        metric(dir, "node_up", f + ",10.0.0.12,1\n");
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "fault_ground_truth"),
                "a round that rose and fell before the fault is not evidence of the fault");
    }

    @Test
    void aLeaderChangeBeforeTheMarkDoesNotCorroborateTheKill(@TempDir Path dir)
            throws IOException {
        // A pre-fault election (2 -> 3 at f-15) and none after the kill: the
        // kill did not move the leader, whatever happened earlier in the run.
        faultRun(dir, "etcd");
        long f = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        metric(dir, "etcd_leader_chg", (f - 25) + ",10.0.0.11,2\n" + (f - 15) + ",10.0.0.11,3\n"
                + (f - 5) + ",10.0.0.11,3\n" + (f + 5) + ",10.0.0.11,3\n"
                + (f + 15) + ",10.0.0.11,3\n");
        metric(dir, "node_up", f + ",10.0.0.11,1\n");
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "fault_ground_truth"),
                "the counter stepped before the mark and never after it");
    }

    @Test
    void theSmokeEtcdKillCorroboratesOnTheSeriesThatMovedBeforeItsFirstPostMarkSample(
            @TempDir Path dir) throws IOException {
        // Review B-S (F-S8 advisory), from the pass-3 archive etcd-n3-lk-r50-b1:
        // mark at run-s 24.8; 10.0.0.13 reads 1 up to run-s 24.3 and 2 from
        // its FIRST post-mark sample (29.3); the killed 10.0.0.12 has no
        // sample after 24.3. 10.0.0.11, which moved one scrape later, is left
        // out: whether such a series exists depends on the scrape phase.
        // Written in the exporter's own four columns, offsets from the mark.
        faultRun(dir, "etcd");
        long f = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        StringBuilder rows = new StringBuilder("t_unix,t_iso,series,value\n");
        String s12 = "__name__=etcd_server_leader_changes_seen_total instance=10.0.0.12 job=etcd";
        String s13 = "__name__=etcd_server_leader_changes_seen_total instance=10.0.0.13 job=etcd";
        for (int dt : new int[]{-11, -6, -1}) {
            rows.append(f + dt).append(',').append(Instant.ofEpochSecond(f + dt)).append(',')
                .append(s12).append(",1\n");
        }
        for (int dt : new int[]{-11, -6, -1, 4, 9, 14, 19}) {
            rows.append(f + dt).append(',').append(Instant.ofEpochSecond(f + dt)).append(',')
                .append(s13).append(dt < 0 ? ",1\n" : ",2\n");
        }
        Files.createDirectories(dir.resolve("metrics"));
        Files.writeString(dir.resolve("metrics").resolve("etcd_leader_chg.csv"), rows.toString());
        assertEquals(State.PASS, stateOf(ValidityChecker.check(dir), "fault_ground_truth"),
                "1 before the mark, 2 from the first sample after it: the kill moved the leader");
    }

    @Test
    void aLeaderChangeFirstSeenAtTheFirstScrapeAfterTheMarkCorroborates(@TempDir Path dir)
            throws IOException {
        // The election ends ~1 s after the kill, so the first sample at or
        // after the mark may already carry the new value. The reference is
        // the series' last sample BEFORE the mark, not its first one inside
        // the window, else this real failover would read as "no movement".
        faultRun(dir, "etcd");
        long f = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();
        metric(dir, "etcd_leader_chg", (f - 5) + ",10.0.0.11,2\n" + (f + 3) + ",10.0.0.11,3\n"
                + (f + 8) + ",10.0.0.11,3\n");
        assertEquals(State.PASS, stateOf(ValidityChecker.check(dir), "fault_ground_truth"),
                "2 before the mark, 3 at the first scrape after it: the kill moved the leader");
    }

    // ---- CR-1: a witness is a CHANGE at the fault, not a state it was already in ----

    private static final long MARK = Instant.parse("2026-08-03T14:00:03Z").getEpochSecond();

    /** Metric rows for one node: one value every 5 s from {@code firstDt}
     *  seconds after the mark. */
    private static String samples(String node, int firstDt, int... values) {
        StringBuilder rows = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            rows.append(MARK + firstDt + 5L * i).append(',').append(node).append(',')
                    .append(values[i]).append('\n');
        }
        return rows.toString();
    }

    private static State groundTruth(Path dir) throws IOException {
        return stateOf(ValidityChecker.check(dir), "fault_ground_truth");
    }

    @Test
    void anExporterThatWasDownBeforeTheFaultDoesNotCorroborateIt(@TempDir Path dir)
            throws IOException {
        faultRun(dir, "etcd");
        metric(dir, "etcd_leader_chg", samples("10.0.0.11", -10, 2, 2, 2, 2));
        metric(dir, "node_up", samples("10.0.0.11", -10, 1, 1, 1, 1)
                + samples("10.0.0.17", -10, 0, 0, 0, 0));
        assertEquals(State.FAIL, groundTruth(dir),
                "node 7's exporter was down all along: nothing changed at the fault");
    }

    // ---- CR-27: node_up is no witness; the system's own series must be there ----

    @Test
    void aNodeThatGoesDownAtTheFaultIsNoWitness(@TempDir Path dir) throws IOException {
        // No scenario stops a VM, and in 6 of 243 real runs node_up read 0
        // for a few samples all the same: noise that corroborated any kill.
        String down = samples("10.0.0.11", -10, 1, 1, 0, 0, 0, 0);
        for (var flat : java.util.Map.of("etcd", List.of("etcd_leader_chg"),
                "kraft", List.of("kafka_urp"), "kafka_zk", List.of("kafka_urp"),
                "tendermint", List.of("cmt_rounds", "cmt_missing_vals")).entrySet()) {
            Path run = dir.resolve(flat.getKey());
            faultRun(run, flat.getKey());
            events(run, "");
            metric(run, "node_up", down);
            for (String series : flat.getValue()) {
                metric(run, series, samples("10.0.0.12", -10, 0, 0, 0, 0, 0, 0));
            }
            Report r = ValidityChecker.check(run);
            assertEquals(State.FAIL, stateOf(r, "fault_ground_truth"), flat.getKey());
            assertTrue(detailOf(r, "fault_ground_truth").contains("reclassify"), flat.getKey());
        }
    }

    @Test
    void aMissingWitnessSeriesIsABrokenRetrievalWhateverNodeUpShows(@TempDir Path dir)
            throws IOException {
        Path etcd = dir.resolve("etcd");
        faultRun(etcd, "etcd");
        metric(etcd, "node_up", samples("10.0.0.11", -10, 1, 1, 1, 1));
        assertBrokenRetrieval(etcd, "etcd_leader_chg");

        // CometBFT has two witnesses: a flat one does not speak for the other.
        Path comet = dir.resolve("tendermint");
        faultRun(comet, "tendermint");
        metric(comet, "node_up", samples("10.0.0.11", -10, 1, 1, 1, 1));
        metric(comet, "cmt_rounds", samples("10.0.0.12", -10, 0, 0, 0, 0));
        assertBrokenRetrieval(comet, "cmt_missing_vals");
        metric(comet, "cmt_rounds", samples("10.0.0.12", -10, 0, 0, 1, 0));
        assertEquals(State.PASS, groundTruth(comet), "one that moved is enough");
    }

    private static void assertBrokenRetrieval(Path dir, String series) throws IOException {
        Report r = ValidityChecker.check(dir);
        String detail = detailOf(r, "fault_ground_truth");
        assertEquals(State.FAIL, stateOf(r, "fault_ground_truth"), detail);
        assertTrue(detail.contains("broken retrieval") && detail.contains(series), detail);
    }

    @Test
    void partitionsUnderReplicatedBeforeTheKillAreNotItsEvidence(@TempDir Path dir)
            throws IOException {
        faultRun(dir, "kraft");
        metric(dir, "node_up", samples("10.0.0.11", -10, 1, 1, 1, 1));
        metric(dir, "kafka_urp", samples("10.0.0.11", -10, 4, 4, 4, 4));
        assertEquals(State.FAIL, groundTruth(dir), "4 before the kill and 4 after it");

        metric(dir, "kafka_urp", samples("10.0.0.11", -10, 4, 4, 9, 9));
        assertEquals(State.PASS, groundTruth(dir), "it rose at the kill");
    }

    @Test
    void aChainStuckInARoundBeforeTheKillIsNotItsEvidence(@TempDir Path dir) throws IOException {
        faultRun(dir, "tendermint");
        metric(dir, "node_up", samples("10.0.0.11", -10, 1, 1, 1, 1));
        metric(dir, "cmt_rounds", samples("10.0.0.12", -10, 1, 1, 1, 0));
        assertEquals(State.FAIL, groundTruth(dir));
    }

    @Test
    void aValidatorMissingSinceBeforeTheKillIsNotItsEvidence(@TempDir Path dir)
            throws IOException {
        faultRun(dir, "tendermint");
        metric(dir, "node_up", samples("10.0.0.11", -10, 1, 1, 1, 1));
        metric(dir, "cmt_rounds", samples("10.0.0.12", -10, 0, 0, 0, 0, 0, 0));
        metric(dir, "cmt_missing_vals", samples("10.0.0.12", -10, 1, 1, 1, 1, 1, 1));
        assertEquals(State.FAIL, groundTruth(dir));

        metric(dir, "cmt_missing_vals", samples("10.0.0.12", -10, 1, 1, 2, 2, 2, 2));
        assertEquals(State.PASS, groundTruth(dir), "a second validator went missing at the kill");
    }

    @Test
    void aSeriesWithNoSampleBeforeTheMarkMustChangeInsideTheWindow(@TempDir Path dir)
            throws IOException {
        // With nothing before the mark, the first sample after it is the
        // reference: a value that is there from the start shows no change.
        faultRun(dir, "tendermint");
        metric(dir, "node_up", samples("10.0.0.11", 1, 0, 0, 0, 0));
        metric(dir, "cmt_missing_vals", samples("10.0.0.12", 1, 1, 1, 1, 1));
        assertEquals(State.FAIL, groundTruth(dir));

        metric(dir, "cmt_missing_vals", samples("10.0.0.12", 1, 0, 1, 1, 1));
        assertEquals(State.PASS, groundTruth(dir));
    }

    // ---- CR-2: a kill run holds the harness's own kills and nothing else ----

    private static void assertRestarts(State expected, Path dir, String named) throws IOException {
        Report r = ValidityChecker.check(dir);
        String detail = detailOf(r, "container_restarts");
        assertEquals(expected, stateOf(r, "container_restarts"), detail);
        assertTrue(detail.contains(named), detail);
    }

    @Test
    void aLeaderKillWithASecondDeathFailsAndNamesIt(@TempDir Path dir) throws IOException {
        // What docker writes for `docker kill`: kill, then die (seen up to 3 s
        // later), one container. A crash writes die alone.
        String kill = "1797532088 thesis-etcd1 kill\n1797532088 thesis-etcd1 die\n";
        runWithErrorRate(dir, "leader_kill", 0.0, "3000");
        events(dir, "1797532068 thesis-etcd1 start\n" + kill);
        assertRestarts(State.PASS, dir, "thesis-etcd1");

        events(dir, kill + "1797532090 thesis-etcd2 oom\n1797532090 thesis-etcd2 die\n");
        assertRestarts(State.FAIL, dir, "thesis-etcd2 die");

        events(dir, kill + "1797532090 thesis-etcd2 oom\n");
        assertRestarts(State.FAIL, dir, "thesis-etcd2 oom");

        events(dir, kill + "1797532090 thesis-etcd1 restart\n");
        assertRestarts(State.FAIL, dir, "thesis-etcd1 restart");

        // A command inside a container is not a container event.
        events(dir, kill + "1797532090 thesis-etcd2 exec_start: sh -c echo die restart\n");
        assertRestarts(State.PASS, dir, "thesis-etcd1 die");
    }

    @Test
    void aDoubleKillNeedsTheDeathOfTwoContainers(@TempDir Path dir) throws IOException {
        String one = "1797532088 thesis-etcd1 kill\n1797532088 thesis-etcd1 die\n";
        String two = "1797532089 thesis-etcd2 kill\n1797532089 thesis-etcd2 die\n";
        runWithErrorRate(dir, "double_kill", 0.0, "3000");
        events(dir, one);
        assertRestarts(State.FAIL, dir, "thesis-etcd1 die");

        events(dir, one + "1797532095 thesis-etcd1 start\n1797532099 thesis-etcd1 die\n");
        assertRestarts(State.FAIL, dir, "1797532099 thesis-etcd1 die");

        events(dir, one + two + "1797532099 thesis-etcd3 die\n");
        assertRestarts(State.FAIL, dir, "thesis-etcd3 die");

        events(dir, one + two);
        assertRestarts(State.PASS, dir, "thesis-etcd2 die");
    }

    // ---- CR-3: a node the audit could not read is not a quiet node ----

    private static void clusterSize(Path dir, String field) throws IOException {
        Path f = dir.resolve("manifest.json");
        Files.writeString(f, Files.readString(f).replace("\"cluster_size\": 1,", field));
    }

    @Test
    void anAuditWithoutAFileForEveryNodeFails(@TempDir Path dir) throws IOException {
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        clusterSize(dir, "\"cluster_size\": 3,");
        Path e = Files.createDirectories(dir.resolve("events"));
        assertRestarts(State.FAIL, dir, "0 of 3");

        Files.writeString(e.resolve("10.0.0.11.txt"), "");
        Files.writeString(e.resolve("10.0.0.13.txt"), "");
        assertRestarts(State.FAIL, dir, "2 of 3");

        // An empty file is a node that was read and had no event.
        Files.writeString(e.resolve("10.0.0.12.txt"), "");
        assertRestarts(State.PASS, dir, "no container died");
    }

    @Test
    void aKillRunNeedsTheWholeAuditToo(@TempDir Path dir) throws IOException {
        // The node that is missing is where a second death would hide.
        runWithErrorRate(dir, "leader_kill", 0.0, "3000");
        clusterSize(dir, "\"cluster_size\": 3,");
        events(dir, "1797532088 thesis-etcd1 kill\n1797532088 thesis-etcd1 die\n");
        assertRestarts(State.FAIL, dir, "1 of 3");
    }

    @Test
    void anAuditWithoutAClusterSizeCannotBeCheckedAndFails(@TempDir Path dir)
            throws IOException {
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        clusterSize(dir, "");
        events(dir, "");
        assertRestarts(State.FAIL, dir, "cluster_size");
    }

    // ---- CR-8: the warmup is discarded, so it cannot pin the window either ----

    @Test
    void aBaselinesWindowIsJudgedFromTheWarmupsEnd(@TempDir Path dir) throws IOException {
        // Started 14:00:00 (MARK - 3 s), warmup 2 s, duration 6 s.
        baseline(dir, 100, new int[]{100, 100, 100, 100, 100, 100});
        addField(dir, "window", "64");
        metric(dir, "harness_inflight", samples("loadgen", -2, 64) + samples("loadgen", 0, 12));
        assertEquals(State.PASS, stateOf(ValidityChecker.check(dir), "window_headroom"),
                "pinned at 1 s, in the warmup, and at 12 of 64 afterwards");

        // A sample shows the last scrape, up to 5 s old: a stall in the last
        // seconds of the load is first visible after the load's end.
        metric(dir, "harness_inflight", samples("loadgen", 0, 12, 64));
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "window_headroom"),
                "pinned when the load ended");

        metric(dir, "harness_inflight", samples("loadgen", -2, 12));
        assertEquals(State.FAIL, stateOf(ValidityChecker.check(dir), "window_headroom"),
                "no sample after the warmup is no evidence");
    }

    // ---- CR-15: packet_loss, network_partition and slow_node kill no container ----

    private static final List<String> NO_KILL_FAULTS =
            List.of("packet_loss", "network_partition", "slow_node");

    private static void faultOf(Path dir, String system, String scenario) throws IOException {
        faultRun(dir, system);
        Path f = dir.resolve("manifest.json");
        Files.writeString(f, Files.readString(f).replace("\"leader_kill\"", "\"" + scenario + "\""));
    }

    @Test
    void aFaultThatKillsNothingPassesOnlyIfNothingDied(@TempDir Path dir) throws IOException {
        for (String scenario : NO_KILL_FAULTS) {
            Path run = dir.resolve(scenario);
            faultOf(run, "etcd", scenario);
            events(run, "1797532068 thesis-etcd1 start\n");
            assertRestarts(State.PASS, run, scenario);
            for (String action : List.of("die", "restart", "oom")) {
                events(run, "1797532088 thesis-etcd2 " + action + "\n");
                assertRestarts(State.FAIL, run, "thesis-etcd2 " + action);
            }
        }
        // A scenario the checker does not know has no count to hold it to.
        Path unknown = dir.resolve("unknown");
        faultOf(unknown, "etcd", "disk_full");
        events(unknown, "");
        assertRestarts(State.FAIL, unknown, "disk_full");
    }

    @Test
    void paxiHasNoWitnessForAFaultThatKillsNothing(@TempDir Path dir) throws IOException {
        // The events audit records containers. That none died neither shows
        // nor denies a netem, iptables or stress-ng fault.
        for (String system : List.of("paxos", "epaxos")) {
            for (String scenario : NO_KILL_FAULTS) {
                Path run = dir.resolve(system).resolve(scenario);
                faultOf(run, system, scenario);
                events(run, "");
                Report r = ValidityChecker.check(run);
                String detail = detailOf(r, "fault_ground_truth");
                assertEquals(State.SKIP, stateOf(r, "fault_ground_truth"), detail);
                assertTrue(detail.contains(scenario) && detail.contains("no evidence"), detail);

                // A crash is not evidence of it either.
                events(run, "1797532088 thesis-paxi2 die\n");
                assertEquals(State.SKIP, groundTruth(run), system + " " + scenario);
            }
        }
    }

    @Test
    void aSystemWithMetricsStillNeedsItsWitnessForEveryFault(@TempDir Path dir)
            throws IOException {
        for (String scenario : NO_KILL_FAULTS) {
            Path run = dir.resolve(scenario);
            faultOf(run, "etcd", scenario);
            events(run, "");
            metric(run, "etcd_leader_chg", samples("10.0.0.12", -10, 2, 2, 2, 2));
            assertEquals(State.FAIL, groundTruth(run), scenario);
            metric(run, "etcd_leader_chg", samples("10.0.0.12", -10, 2, 2, 3, 3));
            assertEquals(State.PASS, groundTruth(run), scenario);
        }
    }
}
