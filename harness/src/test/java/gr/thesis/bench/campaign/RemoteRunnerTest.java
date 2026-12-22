package gr.thesis.bench.campaign;

import gr.thesis.bench.core.Scenario;
import gr.thesis.bench.core.SystemUnderTest;
import gr.thesis.bench.driver.ConsensusDriver;
import gr.thesis.bench.driver.EtcdDriver;
import gr.thesis.bench.driver.KafkaDriver;
import gr.thesis.bench.driver.PaxiDriver;
import gr.thesis.bench.topology.LocalDockerProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The session-mode wiring that MUST be pinned before a billed VM sees it:
 * fault targeting (F13/F19 — the detected leader, never a guess; replica 0
 * only where no stable leader exists BY DESIGN), the per-system driver
 * dispatch, the upstream-client invocation string, and the Spec's
 * fail-closed validation. The full orchestration path is exercised live at
 * the P3.4 canary — these tests pin every decision it will make.
 */
class RemoteRunnerTest {

    /** Driver stub reporting a chosen leader — campaign tests must not
     *  depend on topology-test internals. */
    private static ConsensusDriver leaderReporting(Optional<Integer> leader) {
        return new ConsensusDriver() {
            @Override public SystemUnderTest system() { return SystemUnderTest.ETCD; }
            @Override public void connect() { }
            @Override public CompletionStage<Void> write(int keyId, byte[] value) {
                throw new UnsupportedOperationException("not driven in this test");
            }
            @Override public Optional<Integer> currentLeaderIndex() { return leader; }
            @Override public void close() { }
        };
    }

    @Test
    void leaderSensitiveFaultsTargetTheDetectedLeader() throws Exception {
        assertEquals(2, RemoteRunner.faultTargetIndex(
                SystemUnderTest.ETCD, leaderReporting(Optional.of(2))));
    }

    @Test
    void noDetectedLeaderRefusesToGuess() {
        var e = assertThrows(IllegalStateException.class,
                () -> RemoteRunner.faultTargetIndex(
                        SystemUnderTest.KRAFT, leaderReporting(Optional.empty())));
        assertTrue(e.getMessage().contains("KRAFT"), e.getMessage());
    }

    @Test
    void leaderlessAndRotatingSystemsUseDocumentedReplicaZero() throws Exception {
        // EPaxos is leaderless BY DESIGN; CometBFT's proposer rotates every
        // height. Replica 0 is equivalent by symmetry — a DOCUMENTED
        // deterministic choice, so no driver is even consulted (null).
        assertEquals(0, RemoteRunner.faultTargetIndex(SystemUnderTest.EPAXOS, null));
        assertEquals(0, RemoteRunner.faultTargetIndex(SystemUnderTest.TENDERMINT, null));
    }

    @Test
    void driverDispatchMatchesSystem() {
        assertInstanceOf(EtcdDriver.class,
                RemoteRunner.driverFor(SystemUnderTest.ETCD, List.of("http://10.0.0.11:2379"),
                        RunOptions.defaultsFor(SystemUnderTest.ETCD).routing()));
        assertInstanceOf(KafkaDriver.class,
                RemoteRunner.driverFor(SystemUnderTest.KRAFT, List.of("10.0.0.11:9092"),
                        RunOptions.defaultsFor(SystemUnderTest.KRAFT).routing()));
        assertInstanceOf(KafkaDriver.class,
                RemoteRunner.driverFor(SystemUnderTest.KAFKA_ZK, List.of("10.0.0.11:9092"),
                        RunOptions.defaultsFor(SystemUnderTest.KAFKA_ZK).routing()));
        assertInstanceOf(PaxiDriver.class,
                RemoteRunner.driverFor(SystemUnderTest.EPAXOS, List.of("http://10.0.0.11:8080"),
                        RunOptions.defaultsFor(SystemUnderTest.EPAXOS).routing()));
        assertThrows(IllegalArgumentException.class,
                () -> RemoteRunner.driverFor(SystemUnderTest.HOTSTUFF, List.of("10.0.0.11:26001"),
                        RunOptions.defaultsFor(SystemUnderTest.HOTSTUFF).routing()),
                "HOTSTUFF has no ConsensusDriver — its own client is the boundary");
    }

    @Test
    void hotstuffClientCommandIsTheProbedCliContract() {
        // Probed 2026-07-17: client <target> --timeout --size --rate
        // --nodes <all>; the client blocks until every --nodes address
        // accepts connections (the cluster-up gate). --network host: the
        // loadgen talks straight onto the private net.
        List<String> eps = List.of("10.0.0.11:26001", "10.0.0.12:26001",
                "10.0.0.13:26001", "10.0.0.14:26001");
        assertEquals("docker run -d --name thesis-hs-client --network host "
                        + LocalDockerProvider.HOTSTUFF_IMAGE
                        + " client 10.0.0.11:26001 --timeout 5000 --size 1024 --rate 350"
                        + " --nodes 10.0.0.11:26001 10.0.0.12:26001 10.0.0.13:26001 10.0.0.14:26001",
                RemoteRunner.clientRunCommand(eps, 350, 1024));
    }

    @Test
    void imageMapCoversEverySystem() {
        for (SystemUnderTest s : SystemUnderTest.values()) {
            assertTrue(RemoteRunner.imageFor(s) != null && !RemoteRunner.imageFor(s).isBlank(),
                    "manifest image pin missing for " + s);
        }
        assertEquals(LocalDockerProvider.HOTSTUFF_IMAGE,
                RemoteRunner.imageFor(SystemUnderTest.HOTSTUFF));
    }

    @Test
    void faultTimeOutsideTheRunFailsClosedAtConstruction() {
        assertThrows(IllegalArgumentException.class, () -> new RemoteRunner.Spec(
                SystemUnderTest.ETCD, Scenario.LEADER_KILL, 3, 300, 480, 180, 200, 1024,
                0.0, 480 /* == duration: fault could never land */, 0, 0,
                Path.of("results"), "r001", Path.of("deploy/inventory.env"), "root"));
    }

    @Test
    void aWindowBelowOneIsRefusedAtConstructionAndSoByThePlansDryRun(@TempDir Path dir)
            throws Exception {
        // CR-14: a window of 0 is a semaphore with no permits. The cluster
        // starts, the first op waits for ever, and the bill runs.
        for (int window : new int[]{0, -1}) {
            var e = assertThrows(IllegalArgumentException.class, () -> new RemoteRunner.Spec(
                    SystemUnderTest.ETCD, Scenario.BASELINE, 3, 100, 6, 2, window, 1024, 0.0,
                    3, 0, 0, Path.of("r"), "r1", Path.of("i"), "root"));
            assertTrue(e.getMessage().contains("window"), e.getMessage());
        }
        Path plan = dir.resolve("plan.tsv");
        java.nio.file.Files.writeString(plan, PlanTest.HEADER + "a-b1\t42\t1\t1\tE1\tetcd\t3"
                + "\tbaseline\t75\t7500\t0.0\tfsync\tround_robin\t0\t60\t180\t-\t-\n");
        var e = assertThrows(IllegalArgumentException.class, () -> Plan.parse(plan));
        assertTrue(e.getMessage().contains("window") && e.getMessage().contains("line 2"),
                e.getMessage());
    }

    @Test
    void engineStartWaitIsBoundedSoAFailedConnectCannotSpinForever() {
        // F50c: the fault thread waits for the engine to start the EventLog
        // (F47's alignment fix). If engine.run() dies inside driver.connect(),
        // start() never comes and the ORIGINAL unbounded loop spun for the
        // life of the campaign JVM — one leaked daemon thread per failed
        // fault cell, plus a fixed 30 s join timeout each time. The bound is
        // a leak-stopper, not a timing gate, so it fails LOUD rather than
        // returning as if the engine had started.
        var neverStarted = new gr.thesis.bench.core.EventLog(8);
        long t0 = System.nanoTime();
        var e = assertThrows(IllegalStateException.class,
                () -> RemoteRunner.awaitEngineStart(neverStarted, java.time.Duration.ofMillis(300)));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        assertTrue(e.getMessage().contains("event log"), e.getMessage());
        assertTrue(elapsedMs < 5_000, "must give up at its bound, waited " + elapsedMs + " ms");
    }

    @Test
    void engineStartWaitReturnsOnceTheLogIsStarted() throws Exception {
        var started = new gr.thesis.bench.core.EventLog(8);
        started.start(System.nanoTime());
        RemoteRunner.awaitEngineStart(started, java.time.Duration.ofSeconds(5)); // must not throw
    }

    @Test
    void baselineSpecIgnoresTheFaultTimeItNeverUses() {
        // F48: a short BASELINE run was rejected because the DEFAULTED
        // fault-at (warmup+60) landed outside it — but no fault thread ever
        // starts on BASELINE, so the check validated an input the run never
        // reads. The validation now applies to fault scenarios only.
        var spec = new RemoteRunner.Spec(SystemUnderTest.ETCD, Scenario.BASELINE, 3, 300,
                200, 180, 200, 1024, 0.0, 240 /* > duration, unused */, 0, 0,
                Path.of("results"), "r001", Path.of("deploy/inventory.env"), "root");
        assertEquals(Scenario.BASELINE, spec.scenario());
    }

    // ---- F70: how the event buffer is sized, and where it stops scaling ----

    // ---- D15.3: slow_node's load lasts as long as the other faults ----

    @Test
    void slowNodeDurationIsDerivedFromTheRunShapeNotFixed() {
        // Standard block: 480 - 240 + 30 = 270. Failover block: 360 - 240
        // + 30 = 150. A FIXED 120 s left slow_node faulted for a shorter
        // slice of the measurement window than kill/partition/packet_loss,
        // which persist until heal() — and F5 compares those side by side.
        var std = new RemoteRunner.Spec(SystemUnderTest.ETCD, Scenario.SLOW_NODE, 3, 300,
                480, 180, 200, 1024, 0.0, 240, 0, 0, Path.of("results"), "r001",
                Path.of("inv"), "root");
        assertEquals(270, RemoteRunner.slowNodeSeconds(std));

        var failover = new RemoteRunner.Spec(SystemUnderTest.ETCD, Scenario.SLOW_NODE, 3, 300,
                360, 180, 200, 1024, 0.0, 240, 0, 0, Path.of("results"), "r001",
                Path.of("inv"), "root");
        assertEquals(150, RemoteRunner.slowNodeSeconds(failover));
    }

    // ---- D14/F53: --loss belongs to PACKET_LOSS and nowhere else ----

    @Test
    void severityIsRequiredForPacketLossAndRefusedElsewhere() {
        // Before D14 `--loss` defaulted to 30 for EVERY scenario, so a
        // leader_kill spec silently carried a severity it never used. Once
        // severity became part of cell identity that would have written a
        // `loss30` path segment onto runs that never lost a packet.
        assertThrows(IllegalArgumentException.class, () -> new RemoteRunner.Spec(
                SystemUnderTest.ETCD, Scenario.LEADER_KILL, 3, 300, 480, 180, 200, 1024,
                0.0, 240, 30, 0, Path.of("results"), "r001",
                Path.of("deploy/inventory.env"), "root"));
        assertThrows(IllegalArgumentException.class, () -> new RemoteRunner.Spec(
                SystemUnderTest.ETCD, Scenario.PACKET_LOSS, 3, 300, 480, 180, 200, 1024,
                0.0, 240, 0, 0, Path.of("results"), "r001",
                Path.of("deploy/inventory.env"), "root"));
        // …and the valid shape constructs.
        var ok = new RemoteRunner.Spec(SystemUnderTest.ETCD, Scenario.PACKET_LOSS, 3, 300,
                480, 180, 200, 1024, 0.0, 240, 5, 0, Path.of("results"), "r001",
                Path.of("deploy/inventory.env"), "root");
        assertEquals(5, ok.packetLossPercent());
    }

    /** faultAt is derived so the Spec's own F48 guard is always satisfied —
     *  these tests are about buffer sizing, not about fault timing. */
    private static RemoteRunner.Spec faultSpec(long rate, int duration) {
        return new RemoteRunner.Spec(SystemUnderTest.ETCD, Scenario.LEADER_KILL, 3, rate,
                duration, 180, 200, 1024, 0.0, Math.max(1, duration / 2), 0, 0,
                Path.of("results"), "r001", Path.of("deploy/inventory.env"), "root");
    }

    @Test
    void eventCapacityScalesWithTheRunShapeForRateBoundRuns() {
        // The buffer is derived, not fixed: rate x duration with 2x slack for
        // retries and the drain tail, plus the in-flight window.
        assertEquals(1_000 * 300 * 2 + 200, RemoteRunner.eventCapacity(faultSpec(1_000, 300)));
        // …and it is floored, so a tiny smoke run still records its events.
        assertEquals(100_000, RemoteRunner.eventCapacity(faultSpec(10, 10)));
    }

    @Test
    void eventCapacityStopsScalingAtTheRoofAndSaturationRunsGetOnlyTheRoof() {
        // F70's mechanism, pinned so the roof is visible in the suite rather
        // than buried in a constant. At the campaign shape (duration 480) the
        // derived size reaches the 4,000,000 roof at ~4,167 ops/s, so every
        // faster run is capped — and a SATURATION run (rate <= 0) has no rate
        // to derive from and takes the roof unconditionally.
        assertEquals(4_000_000, RemoteRunner.eventCapacity(faultSpec(50_000, 480)));
        assertEquals(4_000_000, RemoteRunner.eventCapacity(faultSpec(0, 480)));

        // Why that matters, stated as arithmetic rather than prose: the
        // campaign injects at warmup+60 = 240 s, so a run sustaining more
        // than 4,000,000 / 240 s commits fills the buffer BEFORE the fault
        // mark. Past that point failoverMillis() can find no qualifying
        // commit and the manifest would read "fault fired, never recovered".
        // CsvResultsWriter now refuses to call such a run complete (F70);
        // sizing the buffer from a measured saturation input is the follow-on.
        assertTrue(4_000_000 / 240 < 20_000,
                "a >20k ops/s fault run overflows before the mark — the honest-status"
                        + " rule in CsvResultsWriter is what stands between that and the"
                        + " F4 failover ECDF");
    }

    // ---- S3.2: every run must be validity-checked, or the gates are decor ----

    @Test
    void writingAResultAlsoWritesItsValidityVerdict(@org.junit.jupiter.api.io.TempDir
                                                    Path out) throws Exception {
        // ValidityChecker has been a LIBRARY THAT NOTHING CALLS: neither
        // RemoteRunner nor MatrixRunner invoked check(), so no campaign run
        // has ever produced a validity.json. Ten gates that never run are
        // not gates.
        var id = new gr.thesis.bench.results.CsvResultsWriter.RunIdentity(
                SystemUnderTest.ETCD, Scenario.BASELINE, 3, 0.0, "r001");
        var cfg = new gr.thesis.bench.core.WorkloadEngine.Config(6, 2, 100, 64, 1024, 0.0);
        var rec = new gr.thesis.bench.core.LatencyRecorder();
        for (int i = 0; i < 400; i++) rec.record(1_000, true);
        long[] perSec = {100, 100, 100, 100, 100, 100};
        var result = new gr.thesis.bench.core.WorkloadEngine.Result(perSec, rec, 0);

        RemoteRunner.writeResultsAndCheck(out, id, result, cfg, "hetzner", "img@sha256:x",
                java.time.Instant.EPOCH, java.time.Instant.EPOCH.plusSeconds(6));

        Path dir = id.dir(out);
        assertTrue(java.nio.file.Files.exists(dir.resolve("manifest.json")), "manifest");
        assertTrue(java.nio.file.Files.exists(dir.resolve("validity.json")),
                "the run must carry its own verdict beside its numbers");
        String v = java.nio.file.Files.readString(dir.resolve("validity.json"));
        assertTrue(v.contains("\"gate\": \"baseline_error_rate\""), v);
    }

    @Test
    void anUncheckableRunStillKeepsItsMeasurement(@org.junit.jupiter.api.io.TempDir
                                                  Path out) throws Exception {
        // The verdict is a JUDGEMENT of the measurement, not part of it. If
        // checking blows up, the CSVs and manifest must still be on disk —
        // losing a measured run because we could not grade it would be the
        // worst possible trade. checkTree()'s record-and-continue rule,
        // applied one level down.
        var id = new gr.thesis.bench.results.CsvResultsWriter.RunIdentity(
                SystemUnderTest.ETCD, Scenario.BASELINE, 3, 0.0, "r002");
        var cfg = new gr.thesis.bench.core.WorkloadEngine.Config(6, 2, 100, 64, 1024, 0.0);
        var rec = new gr.thesis.bench.core.LatencyRecorder();
        for (int i = 0; i < 400; i++) rec.record(1_000, true);
        var result = new gr.thesis.bench.core.WorkloadEngine.Result(
                new long[]{100, 100, 100, 100, 100, 100}, rec, 0);
        RemoteRunner.writeResultsAndCheck(out, id, result, cfg, "hetzner", null,
                java.time.Instant.EPOCH, java.time.Instant.EPOCH.plusSeconds(6));
        // Make the dir unreadable for a re-check and prove the measurement survives.
        java.nio.file.Files.delete(id.dir(out).resolve("throughput.csv"));
        RemoteRunner.writeResultsAndCheck(out, id, result, cfg, "hetzner", null,
                java.time.Instant.EPOCH, java.time.Instant.EPOCH.plusSeconds(6));
        assertTrue(java.nio.file.Files.exists(id.dir(out).resolve("manifest.json")));
    }

    @Test
    void aRunTheCheckerCannotJudgeSaysSoInItsVerdict(@TempDir Path dir) throws Exception {
        // CR-4: without validity.json a run reads as cut, and a resume runs
        // it again. A checker that threw is not a cut run: its evidence is
        // whole. The verdict file says why there is no verdict, never valid.
        java.nio.file.Files.writeString(dir.resolve("manifest.json"), "{ cut");
        RemoteRunner.checkAndLog(dir);
        var v = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                dir.resolve("validity.json").toFile());
        assertFalse(v.get("valid").asBoolean(true), v.toString());
        assertTrue(v.get("gates").isEmpty(), v.toString());
        assertFalse(v.get("error").asText().isBlank(), v.toString());
    }

    @Test
    void anEarlierVerdictIsGoneBeforeTheNewManifestIsWritten(@TempDir Path out) throws Exception {
        // CR-4: block mode and remote-run write a rerun into the failed run's
        // directory. Its old validity.json beside the new manifest would make
        // a run cut during the log dump look finished.
        var nodes = java.util.List.of(new gr.thesis.bench.topology.ClusterProvider.NodeHandle(
                0, "thesis-etcd1", "10.0.0.11", "10.0.0.11"));
        var spec = new RemoteRunner.Spec(SystemUnderTest.ETCD, Scenario.BASELINE, 1,
                100, 6, 2, 64, 1024, 0.0, 3, 0, 0, out, "r006",
                Path.of("deploy/inventory.env"), "root");
        var inv = new Inventory(java.util.List.of("10.0.0.11"), "10.0.0.20",
                Optional.empty(), Path.of("key"), "hetzner");
        Path dir = spec.identity().dir(out);
        java.nio.file.Files.createDirectories(dir);
        java.nio.file.Files.writeString(dir.resolve("validity.json"), "{\"valid\": false}");

        var staleWhileCollecting = new java.util.concurrent.atomic.AtomicBoolean();
        var logs = cannedLogs();
        var ssh = new gr.thesis.bench.topology.SshExecutor() {
            @Override public ExecResult exec(String host, int port, String command)
                    throws Exception {
                if (java.nio.file.Files.exists(dir.resolve("manifest.json"))
                        && java.nio.file.Files.exists(dir.resolve("validity.json"))) {
                    staleWhileCollecting.set(true);
                }
                return logs.exec(host, port, command);
            }
            @Override public void close() { }
        };
        RemoteRunner.finishRun(ssh, nodes, java.util.List.<String[]>of(), spec, inv,
                spec.identity(), steadyResult(), RemoteRunner.engineConfig(spec),
                java.time.Instant.EPOCH, java.time.Instant.EPOCH.plusSeconds(6));

        assertFalse(staleWhileCollecting.get(), "a kill here would leave a finished-looking run");
        assertTrue(java.nio.file.Files.readString(dir.resolve("validity.json"))
                .contains("container_restarts"), "the run's own verdict comes last");
    }

    /** Canned executor: the docker-events audit answers with a real event
     *  line, everything else with a benign empty success. */
    private static gr.thesis.bench.topology.SshExecutor cannedEvents(String events) {
        var logs = cannedLogs();   // the log dump polls for an exit code: answer it
        return new gr.thesis.bench.topology.SshExecutor() {
            @Override public ExecResult exec(String host, int port, String command)
                    throws Exception {
                return command.contains("docker events")
                        ? new ExecResult(0, events, "")
                        : logs.exec(host, port, command);
            }
            @Override public void close() { }
        };
    }

    @Test
    void forensicsThatBlowsUpMustNotCostTheMeasurement(@TempDir Path out) throws Exception {
        // M3 moved the verdict after the collectors, which is right — but it
        // also moved the WRITE after them, and three javadocs still promise
        // "the measurement is already on disk" as the reason forensics may
        // fail freely. It no longer was. Force the collector to throw where
        // it does not catch (logs/ pre-existing as a FILE, so
        // createDirectories fails) and require the CSVs and manifest anyway:
        // losing a measured cell because we could not photograph it is the
        // worst available trade.
        var nodes = java.util.List.of(new gr.thesis.bench.topology.ClusterProvider.NodeHandle(
                0, "thesis-etcd1", "10.0.0.11", "10.0.0.11"));
        var spec = new RemoteRunner.Spec(SystemUnderTest.ETCD, Scenario.LEADER_KILL, 1,
                100, 6, 2, 64, 1024, 0.0, 3, 0, 0, out, "r004",
                Path.of("deploy/inventory.env"), "root");
        var inv = new Inventory(java.util.List.of("10.0.0.11"), "10.0.0.20",
                Optional.empty(), Path.of("key"), "hetzner");
        var id = new gr.thesis.bench.results.CsvResultsWriter.RunIdentity(
                SystemUnderTest.ETCD, Scenario.LEADER_KILL, 1, 0.0, "r004");
        var cfg = new gr.thesis.bench.core.WorkloadEngine.Config(6, 2, 100, 64, 1024, 0.0);
        var rec = new gr.thesis.bench.core.LatencyRecorder();
        for (int i = 0; i < 400; i++) rec.record(1_000, true);
        var result = new gr.thesis.bench.core.WorkloadEngine.Result(
                new long[]{100, 100, 100, 0, 90, 100}, rec, 0);

        java.nio.file.Path dir = id.dir(out);
        java.nio.file.Files.createDirectories(dir);
        java.nio.file.Files.writeString(dir.resolve("logs"), "not a directory");

        RemoteRunner.finishRun(cannedEvents("1754229600 thesis-etcd1 die\n"),
                nodes, java.util.List.<String[]>of(), spec, inv, id, result, cfg,
                java.time.Instant.EPOCH, java.time.Instant.EPOCH.plusSeconds(6));

        assertTrue(java.nio.file.Files.exists(dir.resolve("manifest.json")),
                "a forensics failure must never cost the measurement");
        assertTrue(java.nio.file.Files.exists(dir.resolve("throughput.csv")));
    }

    @Test
    void faultRunIsJudgedAgainstTheEventsAuditItJustCollected(@TempDir Path out) throws Exception {
        // M3. The docker-events audit is gate 4's only input, and gate 4 is
        // the audit that says a kill actually happened. Judging the run
        // BEFORE collecting it makes the gate SKIP on every single cell —
        // "9 of 11 gates" is then not what a remote-run produces. This pins
        // the ORDER: everything a gate reads exists before the verdict.
        var nodes = java.util.List.of(new gr.thesis.bench.topology.ClusterProvider.NodeHandle(
                0, "thesis-etcd1", "10.0.0.11", "10.0.0.11"));
        var spec = new RemoteRunner.Spec(SystemUnderTest.ETCD, Scenario.LEADER_KILL, 1,
                100, 6, 2, 64, 1024, 0.0, 3, 0, 0, out, "r003",
                Path.of("deploy/inventory.env"), "root");
        var inv = new Inventory(java.util.List.of("10.0.0.11"), "10.0.0.20",
                Optional.empty(), Path.of("key"), "hetzner");   // no obs -> metrics export is a no-op
        var id = new gr.thesis.bench.results.CsvResultsWriter.RunIdentity(
                SystemUnderTest.ETCD, Scenario.LEADER_KILL, 1, 0.0, "r003");
        var cfg = new gr.thesis.bench.core.WorkloadEngine.Config(6, 2, 100, 64, 1024, 0.0);
        var rec = new gr.thesis.bench.core.LatencyRecorder();
        for (int i = 0; i < 400; i++) rec.record(1_000, true);
        var result = new gr.thesis.bench.core.WorkloadEngine.Result(
                new long[]{100, 100, 100, 0, 90, 100}, rec, 0);

        RemoteRunner.finishRun(cannedEvents("1754229600 thesis-etcd1 die\n"),
                nodes, java.util.List.<String[]>of(), spec, inv, id, result, cfg,
                java.time.Instant.EPOCH, java.time.Instant.EPOCH.plusSeconds(6));

        String verdict = java.nio.file.Files.readString(id.dir(out).resolve("validity.json"));
        assertFalse(verdict.contains("no events/ dir"),
                "the audit was collected before the verdict, so gate 4 must not SKIP for"
                        + " want of it:\n" + verdict);
        assertTrue(verdict.contains("container event(s), expected for this scenario"),
                "and it must READ the die event the audit recorded:\n" + verdict);
    }

    // ---- 1.6: the environment label comes from the inventory, and every run keeps its logs ----

    /** The log every container serves through {@link #cannedLogs()}. */
    private static final String NODE_LOG = "node started\n";

    /** Canned executor that also serves `docker logs`, read back through
     *  RemoteLogs' chunked path (stat, then one dd|base64 chunk): the
     *  forensic copy gzip'd on the node (F-S3), whose dump reports exit 0. */
    private static gr.thesis.bench.topology.SshExecutor cannedLogs() {
        return cannedLogs(NODE_LOG);
    }

    private static gr.thesis.bench.topology.SshExecutor cannedLogs(String log) {
        byte[] plain = log.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] gz = gzip(plain);
        return new gr.thesis.bench.topology.SshExecutor() {
            @Override public ExecResult exec(String host, int port, String command) {
                byte[] file = command.contains(".gz") ? gz : plain;
                if (command.startsWith("cat /tmp/thesis-log-") && command.contains(".rc")) {
                    return new ExecResult(0, "0\n", "");
                }
                if (command.startsWith("stat -c %s ")) {
                    return new ExecResult(0, String.valueOf(file.length), "");
                }
                if (command.startsWith("dd if=")) {
                    return new ExecResult(0,
                            java.util.Base64.getEncoder().encodeToString(file), "");
                }
                return new ExecResult(0, "", "");
            }
            @Override public void close() { }
        };
    }

    private static byte[] gzip(byte[] plain) {
        var buf = new java.io.ByteArrayOutputStream();
        try (var out = new java.util.zip.GZIPOutputStream(buf)) {
            out.write(plain);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return buf.toByteArray();
    }

    private static String gunzip(Path file) throws java.io.IOException {
        try (var in = new java.util.zip.GZIPInputStream(java.nio.file.Files.newInputStream(file))) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static gr.thesis.bench.core.WorkloadEngine.Result steadyResult() {
        var rec = new gr.thesis.bench.core.LatencyRecorder();
        for (int i = 0; i < 400; i++) rec.record(1_000, true);
        return new gr.thesis.bench.core.WorkloadEngine.Result(
                new long[]{100, 100, 100, 100, 100, 100}, rec, 0);
    }

    @Test
    void aBaselineRunKeepsItsSutAndAuxLogs(@TempDir Path out) throws Exception {
        // The provider removes the containers after the run, so logs not
        // collected here are gone. Baseline runs used to skip collection,
        // and a baseline is where an unexpected restart or error would hide.
        var nodes = java.util.List.of(new gr.thesis.bench.topology.ClusterProvider.NodeHandle(
                0, "thesis-kafka1", "10.0.0.11", "10.0.0.11"));
        var aux = java.util.List.<String[]>of(new String[]{"10.0.0.11", "thesis-zk1"});
        var spec = new RemoteRunner.Spec(SystemUnderTest.KAFKA_ZK, Scenario.BASELINE, 1,
                100, 6, 2, 64, 1024, 0.0, 3, 0, 0, out, "r005",
                Path.of("deploy/inventory.env"), "root");
        var inv = new Inventory(java.util.List.of("10.0.0.11"), "10.0.0.20",
                Optional.empty(), Path.of("key"), "hetzner");
        var id = new gr.thesis.bench.results.CsvResultsWriter.RunIdentity(
                SystemUnderTest.KAFKA_ZK, Scenario.BASELINE, 1, 0.0, "r005");
        var cfg = new gr.thesis.bench.core.WorkloadEngine.Config(6, 2, 100, 64, 1024, 0.0);

        RemoteRunner.finishRun(cannedLogs(), nodes, aux, spec, inv, id, steadyResult(), cfg,
                java.time.Instant.EPOCH, java.time.Instant.EPOCH.plusSeconds(6));

        // F-S3: kept gzip'd, so a 300 MB log of one repeated line (paxi's
        // EOF loop after a kill) costs about 19 MB and the dump is not bound
        // by the 30 s SSH command limit.
        Path logs = id.dir(out).resolve("logs");
        assertEquals(NODE_LOG, gunzip(logs.resolve("thesis-kafka1.log.gz")));
        assertEquals(NODE_LOG, gunzip(logs.resolve("thesis-zk1.log.gz")));
    }

    @Test
    void aComposeInventoryLabelsTheManifestCompose(@TempDir Path out) throws Exception {
        // A Compose rehearsal labelled "hetzner" would pass as thesis data.
        Path invFile = out.resolve("inventory.compose.env");
        java.nio.file.Files.writeString(invFile, """
                CONSENSUS_NODE_COUNT=1
                PRIVATE_NODE1=10.0.0.11
                PRIVATE_LOADGEN=10.0.0.20
                SSH_KEY=/tmp/k
                ENVIRONMENT=compose
                """);
        var nodes = java.util.List.of(new gr.thesis.bench.topology.ClusterProvider.NodeHandle(
                0, "thesis-etcd1", "10.0.0.11", "10.0.0.11"));
        var spec = new RemoteRunner.Spec(SystemUnderTest.ETCD, Scenario.BASELINE, 1,
                100, 6, 2, 64, 1024, 0.0, 3, 0, 0, out, "r006", invFile, "root");
        var id = new gr.thesis.bench.results.CsvResultsWriter.RunIdentity(
                SystemUnderTest.ETCD, Scenario.BASELINE, 1, 0.0, "r006");
        var cfg = new gr.thesis.bench.core.WorkloadEngine.Config(6, 2, 100, 64, 1024, 0.0);

        RemoteRunner.finishRun(cannedLogs(), nodes, java.util.List.<String[]>of(), spec,
                Inventory.parse(invFile), id, steadyResult(), cfg,
                java.time.Instant.EPOCH, java.time.Instant.EPOCH.plusSeconds(6));

        String manifest = java.nio.file.Files.readString(id.dir(out).resolve("manifest.json"));
        assertTrue(manifest.contains("\"environment\": \"compose\""), manifest);
    }

    @Test
    void theHotStuffManifestCarriesTheInventoryEnvironment(@TempDir Path out) throws Exception {
        var spec = new RemoteRunner.Spec(SystemUnderTest.HOTSTUFF, Scenario.BASELINE, 4,
                350, 6, 2, 64, 1024, 0.0, 3, 0, 0, out, "r007",
                Path.of("deploy/inventory.env"), "root");

        RemoteRunner.writeHotStuffResults(spec, "SUMMARY", 0, java.time.Instant.EPOCH,
                java.time.Instant.EPOCH.plusSeconds(6), "compose");

        var id = new gr.thesis.bench.results.CsvResultsWriter.RunIdentity(
                SystemUnderTest.HOTSTUFF, Scenario.BASELINE, 4, 0.0, "r007");
        String manifest = java.nio.file.Files.readString(id.dir(out).resolve("manifest.json"));
        assertTrue(manifest.contains("\"environment\": \"compose\""), manifest);
    }

    // ---- CR-17: a run whose load failed keeps its evidence ----

    /** A formed etcd n=1 whose engine throws before it connects (a schedule
     *  that overflows): what every failure inside engine.run() looks like to
     *  the runner. Returns every SSH command, teardown included. */
    private static List<String> runWithAFailingEngine(Path out, boolean sshDiesAfterStart)
            throws Exception {
        var commands = new java.util.ArrayList<String>();
        var logs = cannedEvents("1754229600 thesis-etcd1 oom\n");
        var health = new Recorder();
        var formed = new java.util.concurrent.atomic.AtomicBoolean();
        var ssh = new gr.thesis.bench.topology.SshExecutor() {
            @Override public ExecResult exec(String host, int port, String command)
                    throws Exception {
                commands.add(command);
                if (command.contains(":2379/health")) {
                    formed.set(true);
                    return health.exec(host, port, command);
                }
                if (formed.get() && sshDiesAfterStart && !command.startsWith("docker rm")) {
                    throw new java.io.IOException("ssh transport lost");
                }
                return logs.exec(host, port, command);
            }
            @Override public void close() { }
        };
        var spec = new RemoteRunner.Spec(SystemUnderTest.ETCD, Scenario.BASELINE, 1,
                Long.MAX_VALUE / 2, 6, 2, 64, 1024, 0.0, 3, 0, 0, out, "r017",
                Path.of("deploy/inventory.env"), "root");
        var inv = new Inventory(List.of("10.0.0.11"), "10.0.0.20",
                Optional.empty(), Path.of("key"), "hetzner");
        try (var provider = new gr.thesis.bench.topology.RemoteSshProvider(ssh,
                List.of("10.0.0.11"), java.time.Duration.ofSeconds(5))) {
            var e = assertThrows(IllegalArgumentException.class,
                    () -> RemoteRunner.runDriverSystem(spec, inv, ssh, provider));
            assertTrue(e.getMessage().contains("the schedule does not fit"),
                    "the original cause, never the collection's: " + e.getMessage());
        }
        return commands;
    }

    @Test
    void aFailedLoadStillLeavesItsLogsAndDockerEvents(@TempDir Path out) throws Exception {
        List<String> commands = runWithAFailingEngine(out, false);

        Path run = out.resolve("etcd/baseline/size1/r017");
        assertTrue(java.nio.file.Files.exists(run.resolve("logs/thesis-etcd1.log.gz")),
                "the containers go with the provider: a log not taken now is gone");
        assertEquals(NODE_LOG, gunzip(run.resolve("logs/thesis-etcd1.log.gz")));
        assertTrue(java.nio.file.Files.readString(run.resolve("events/10.0.0.11.txt"))
                .contains("thesis-etcd1 oom"));
        assertFalse(java.nio.file.Files.exists(run.resolve("manifest.json")),
                "evidence of a failure, never a run");
        int dump = -1, removed = -1;
        for (int i = 0; i < commands.size(); i++) {
            if (commands.get(i).contains("docker logs thesis-etcd1")) dump = i;
            if (commands.get(i).equals("docker rm -f thesis-etcd1")) removed = i;
        }
        assertTrue(dump >= 0 && dump < removed, commands.toString());
    }

    @Test
    void aFailedCollectionNeverHidesTheLoadsOwnFailure(@TempDir Path out) throws Exception {
        List<String> commands = runWithAFailingEngine(out, true);
        assertTrue(commands.stream().anyMatch(c -> c.contains("docker logs thesis-etcd1")),
                "the collection was tried: " + commands);
    }

    @Test
    void aFailedFaultRunIsHealedBeforeItsEvidenceIsCollected(@TempDir Path out) throws Exception {
        // review CR-B N1: the collection can take minutes and can itself fail,
        // and a netem rule left on a node shapes every later run there.
        var commands = java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        var logs = cannedLogs();
        Thread runner = Thread.currentThread();
        var ssh = new gr.thesis.bench.topology.SshExecutor() {
            @Override public ExecResult exec(String host, int port, String command)
                    throws Exception {
                commands.add(command);
                if (command.startsWith("ip -o route get")) {
                    return new ExecResult(0, "127.77.0.12 dev enp7s0 src 127.77.0.11", "");
                }
                if (command.contains("tc qdisc add")) {
                    runner.interrupt();   // the load fails with the fault in place
                }
                return logs.exec(host, port, command);
            }
            @Override public void close() { }
        };
        var ips = List.of("127.77.0.11", "127.77.0.12", "127.77.0.13");
        var spec = new RemoteRunner.Spec(SystemUnderTest.EPAXOS, Scenario.PACKET_LOSS, 3,
                50, 3, 0, 64, 1024, 0.0, 1, 5, 0, out, "r018",
                Path.of("deploy/inventory.env"), "root");
        var inv = new Inventory(ips, "10.0.0.20", Optional.empty(), Path.of("key"), "hetzner");
        // Node 1 answers paxi's PUT; the other two refuse the connection.
        var paxi = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.77.0.11", 8080), 0);
        paxi.createContext("/", x -> {
            x.sendResponseHeaders(200, -1);
            x.close();
        });
        paxi.start();
        try (var provider = new gr.thesis.bench.topology.RemoteSshProvider(ssh, ips,
                java.time.Duration.ofSeconds(5))) {
            assertThrows(InterruptedException.class,
                    () -> RemoteRunner.runDriverSystem(spec, inv, ssh, provider));
        } finally {
            Thread.interrupted();   // never leak the flag into the next test
            paxi.stop(0);
        }

        List<String> afterFault = commands.subList(
                commands.indexOf("sudo tc qdisc add dev enp7s0 root netem loss 5%"),
                commands.size());
        int healed = afterFault.indexOf("sudo tc qdisc del dev enp7s0 root");
        int collected = -1;
        for (int i = afterFault.size() - 1; i >= 0; i--) {
            if (afterFault.get(i).contains("docker logs ")) collected = i;
        }
        assertTrue(collected > 0, "the evidence is collected: " + afterFault);
        assertTrue(healed > 0 && healed < collected, "healed before that: " + afterFault);
    }

    /** One HotStuff n=4 run of 1 s whose client and nodes serve these logs.
     *  {@code deadNode}'s log cannot be read (null: every node answers). */
    private static void runHotStuff(Path out, String clientLog, String nodeLog, String deadNode)
            throws Exception {
        var client = cannedLogs(clientLog);
        var node = cannedLogs(nodeLog);
        var ssh = new gr.thesis.bench.topology.SshExecutor() {
            @Override public ExecResult exec(String host, int port, String command)
                    throws Exception {
                if (command.startsWith("cat ") && command.endsWith(".json")) {
                    return new ExecResult(0, "{\"name\":\"PUB\",\"secret\":\"SEC\"}", "");
                }
                if (host.equals(deadNode) && command.contains("/tmp/thesis-log-")) {
                    throw new java.io.IOException("ssh transport lost");
                }
                return (host.equals("10.0.0.20") ? client : node).exec(host, port, command);
            }
            @Override public void close() { }
        };
        var ips = List.of("10.0.0.11", "10.0.0.12", "10.0.0.13", "10.0.0.14");
        var spec = new RemoteRunner.Spec(SystemUnderTest.HOTSTUFF, Scenario.BASELINE, 4,
                350, 1, 0, 64, 1024, 0.0, 3, 0, 0, out, "r017",
                Path.of("deploy/inventory.env"), "root");
        var inv = new Inventory(ips, "10.0.0.20", Optional.empty(), Path.of("key"), "hetzner");
        try (var provider = new gr.thesis.bench.topology.RemoteSshProvider(ssh, ips,
                java.time.Duration.ofSeconds(5))) {
            RemoteRunner.runHotStuff(spec, inv, ssh, provider);
        }
    }

    @Test
    void aHotStuffRunThatCannotBeSummarizedStillLeavesItsLogs(@TempDir Path out)
            throws Exception {
        // NODE_LOG has no benchmark line, so the analyzer refuses it.
        var e = assertThrows(IllegalStateException.class,
                () -> runHotStuff(out, NODE_LOG, NODE_LOG, null));

        assertTrue(e.getMessage().contains("not found in client log 0"),
                "the analyzer's own refusal: " + e);
        Path run = out.resolve("hotstuff/baseline/size4/r017");
        for (String log : List.of("client", "thesis-hs1", "thesis-hs2", "thesis-hs3",
                "thesis-hs4")) {
            Path file = run.resolve("logs/" + log + ".log");
            assertTrue(java.nio.file.Files.exists(file), "only the logs say why: " + file);
            assertEquals(NODE_LOG, java.nio.file.Files.readString(file));
        }
        assertFalse(java.nio.file.Files.exists(run.resolve("manifest.json")),
                "evidence of a failure, never a run");
    }

    @Test
    void aFailedHotStuffLogReadKeepsTheLogsReadBeforeIt(@TempDir Path out) {
        var e = assertThrows(java.io.IOException.class,
                () -> runHotStuff(out, NODE_LOG, NODE_LOG, "10.0.0.12"));

        assertEquals("ssh transport lost", e.getMessage());
        Path logs = out.resolve("hotstuff/baseline/size4/r017/logs");
        assertTrue(java.nio.file.Files.exists(logs.resolve("client.log")), "read before it");
        assertTrue(java.nio.file.Files.exists(logs.resolve("thesis-hs1.log")), "read before it");
    }

    // ---- CR-20: the bursts the HotStuff client sent late are on the record ----

    private static final String HS_CLIENT_LOG = """
            [2026-07-18T10:00:00.000Z INFO client] Transactions size: 1024 B
            [2026-07-18T10:00:00.000Z INFO client] Transactions rate: 350 tx/s
            [2026-07-18T10:00:01.000Z INFO client] Start sending transactions
            [2026-07-18T10:00:02.000Z INFO client] Sending sample transaction 0
            """;

    private static final String HS_NODE_LOG = """
            [2026-07-18T10:00:00.500Z INFO consensus::config] Timeout delay set to 5000 ms
            [2026-07-18T10:00:00.500Z INFO consensus::config] Sync retry delay set to 10000 ms
            [2026-07-18T10:00:00.500Z INFO mempool::config] Garbage collection depth set to 50 rounds
            [2026-07-18T10:00:00.500Z INFO mempool::config] Sync retry delay set to 5000 ms
            [2026-07-18T10:00:00.500Z INFO mempool::config] Sync retry nodes set to 3 nodes
            [2026-07-18T10:00:00.500Z INFO mempool::config] Batch size set to 500000 B
            [2026-07-18T10:00:00.500Z INFO mempool::config] Max batch delay set to 100 ms
            [2026-07-18T10:00:02.500Z INFO mempool::core] Batch abc= contains sample tx 0
            [2026-07-18T10:00:02.500Z INFO mempool::core] Batch abc= contains 51200 B
            [2026-07-18T10:00:03.000Z INFO consensus::core] Created B1 -> abc=
            [2026-07-18T10:00:04.000Z INFO consensus::core] Committed B1 -> abc=
            """;

    @Test
    void theHotStuffManifestCountsTheBurstsItsClientSentLate(@TempDir Path out) throws Exception {
        String miss = "[2026-07-18T10:00:03.000Z WARN client] Transaction rate too high for this"
                + " client\n";
        runHotStuff(out.resolve("late"), HS_CLIENT_LOG + miss + miss, HS_NODE_LOG, null);
        runHotStuff(out.resolve("clean"), HS_CLIENT_LOG, HS_NODE_LOG, null);

        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var late = json.readTree(
                out.resolve("late/hotstuff/baseline/size4/r017/manifest.json").toFile());
        assertEquals("2", late.path("client_rate_misses").toString(), late.toString());
        assertEquals("complete", late.path("status").asText(), "a record, not a gate");
        var clean = json.readTree(
                out.resolve("clean/hotstuff/baseline/size4/r017/manifest.json").toFile());
        assertEquals("0", clean.path("client_rate_misses").toString(), clean.toString());
    }

    // ---- CR-3: one lost SSH read must not cost a run its docker-events audit ----

    /** Finishes a two-node baseline whose node 1 fails its first
     *  {@code failures} docker-events reads. Returns the reads, in order. */
    private static List<String> finishWithFailingEventReads(Path out, int failures,
                                                            boolean interrupted) throws Exception {
        var reads = new java.util.ArrayList<String>();
        var logs = cannedLogs();
        var ssh = new gr.thesis.bench.topology.SshExecutor() {
            @Override public ExecResult exec(String host, int port, String command)
                    throws Exception {
                if (!command.startsWith("docker events")) {
                    return logs.exec(host, port, command);
                }
                reads.add(host + " " + command);
                if (host.equals("10.0.0.11") && reads.size() <= failures) {
                    if (interrupted) Thread.currentThread().interrupt();
                    throw new java.io.IOException("ssh transport lost");
                }
                return new ExecResult(0, "1754229600 thesis-etcd1 oom\n", "");
            }
            @Override public void close() { }
        };
        var nodes = List.of(
                new gr.thesis.bench.topology.ClusterProvider.NodeHandle(
                        0, "thesis-etcd1", "10.0.0.11", "10.0.0.11"),
                new gr.thesis.bench.topology.ClusterProvider.NodeHandle(
                        1, "thesis-etcd2", "10.0.0.12", "10.0.0.12"));
        var spec = new RemoteRunner.Spec(SystemUnderTest.ETCD, Scenario.BASELINE, 2,
                100, 6, 2, 64, 1024, 0.0, 3, 0, 0, out, "r003",
                Path.of("deploy/inventory.env"), "root");
        var inv = new Inventory(List.of("10.0.0.11", "10.0.0.12"), "10.0.0.20",
                Optional.empty(), Path.of("key"), "hetzner");
        try {
            RemoteRunner.finishRun(ssh, nodes, List.<String[]>of(), spec, inv, spec.identity(),
                    steadyResult(), RemoteRunner.engineConfig(spec),
                    java.time.Instant.EPOCH, java.time.Instant.EPOCH.plusSeconds(6));
            assertFalse(interrupted, "an interrupt ends the run's collection");
        } catch (InterruptedException e) {
            assertTrue(interrupted, "nobody interrupted this one");
        } finally {
            Thread.interrupted();   // never leak the flag into the next test
        }
        return reads;
    }

    private static Path eventsOf(Path out, String host) {
        return out.resolve("etcd/baseline/size2/r003/events/" + host + ".txt");
    }

    @Test
    void aFailedDockerEventsReadIsTriedAgainOverTheSameWindow(@TempDir Path out) throws Exception {
        List<String> reads = finishWithFailingEventReads(out, 2, false);
        assertEquals(4, reads.size(), "node 1 three times, node 2 once: " + reads);
        assertEquals(1, reads.subList(0, 3).stream().distinct().count(),
                "the same window, so a late read returns the same events: " + reads);
        assertTrue(java.nio.file.Files.readString(eventsOf(out, "10.0.0.11")).contains("oom"));
        assertTrue(java.nio.file.Files.exists(eventsOf(out, "10.0.0.12")));
    }

    @Test
    void aNodeThatNeverAnswersLeavesNoEventsFileAndTheOthersAreRead(@TempDir Path out)
            throws Exception {
        List<String> reads = finishWithFailingEventReads(out, 3, false);
        assertEquals(4, reads.size(), "at most 3 attempts on node 1: " + reads);
        assertFalse(java.nio.file.Files.exists(eventsOf(out, "10.0.0.11")),
                "an empty file would say that nothing died");
        assertTrue(java.nio.file.Files.exists(eventsOf(out, "10.0.0.12")));
    }

    @Test
    void anInterruptEndsTheWaitForTheNextRead(@TempDir Path out) throws Exception {
        List<String> reads = finishWithFailingEventReads(out, 3, true);
        assertEquals(1, reads.size(), "no further attempt, no further node: " + reads);
        assertFalse(java.nio.file.Files.exists(
                out.resolve("etcd/baseline/size2/r003/validity.json")),
                "a cut collection leaves no verdict, so a resume runs it again (CR-4)");
    }

    // ---- 1.7: plan rows carry their tags into the manifest, and their target ----

    private static RemoteRunner.Spec planSpec(SystemUnderTest system, Scenario scenario,
                                              Path out, String runId, RunOptions options,
                                              Plan.Tag tag) {
        return new RemoteRunner.Spec(system, scenario, 3, 100, 6, 2, 64, 1024, 0.0, 3, 0, 0,
                out, runId, Path.of("deploy/inventory.env"), "root", options, tag);
    }

    @Test
    void aPlanRunWritesItsSeedBlockPositionAndRatePctIntoTheManifest(@TempDir Path out)
            throws Exception {
        var nodes = java.util.List.of(new gr.thesis.bench.topology.ClusterProvider.NodeHandle(
                0, "thesis-etcd1", "10.0.0.11", "10.0.0.11"));
        var spec = planSpec(SystemUnderTest.ETCD, Scenario.BASELINE, out, "etcd-n3-r75-b3",
                RunOptions.defaultsFor(SystemUnderTest.ETCD), new Plan.Tag(42, 3, 7, 75, null, 2));
        var inv = new Inventory(java.util.List.of("10.0.0.11"), "10.0.0.20",
                Optional.empty(), Path.of("key"), "hetzner");
        var cfg = RemoteRunner.engineConfig(spec);

        RemoteRunner.finishRun(cannedLogs(), nodes, java.util.List.<String[]>of(), spec, inv,
                spec.identity(), steadyResult(), cfg,
                java.time.Instant.EPOCH, java.time.Instant.EPOCH.plusSeconds(6));

        String text = java.nio.file.Files.readString(spec.identity().dir(out).resolve("manifest.json"));
        var m = new com.fasterxml.jackson.databind.ObjectMapper().readTree(text);
        assertEquals("etcd-n3-r75-b3", m.get("run_id").asText());
        assertEquals(42, m.get("seed").asLong());
        assertEquals(3, m.get("block").asInt());
        assertEquals(7, m.get("position").asInt());
        assertEquals(2, m.get("rep").asInt(), "the key seed's inputs: seed, block, rep");
        assertEquals(gr.thesis.bench.core.WorkloadEngine.keySeedFor(42, 3, 2),
                m.get("key_seed").asLong(), text);
        assertEquals(75, m.get("rate_pct").asInt());
        assertTrue(m.get("rate_pct").isIntegralNumber(), "75, not 75.0: " + text);
        assertTrue(text.contains("\"status\": \"complete\""), "resume still reads it: " + text);
    }

    @Test
    void anE4ManifestCarriesTheTrueRatePct(@TempDir Path out) throws Exception {
        // E4 runs EPaxos at the shared rate, 56.3 % of its own r_max: the
        // manifest says 56.3, beside the absolute rate_ops_s.
        var nodes = java.util.List.of(new gr.thesis.bench.topology.ClusterProvider.NodeHandle(
                0, "thesis-epaxos1", "10.0.0.11", "10.0.0.11"));
        var spec = planSpec(SystemUnderTest.EPAXOS, Scenario.BASELINE, out, "epaxos-n3-r56-b1-1",
                RunOptions.defaultsFor(SystemUnderTest.EPAXOS), new Plan.Tag(42, 1, 1, 56.3, null));
        var inv = new Inventory(java.util.List.of("10.0.0.11"), "10.0.0.20",
                Optional.empty(), Path.of("key"), "hetzner");
        var cfg = new gr.thesis.bench.core.WorkloadEngine.Config(6, 2, 100, 64, 1024, 0.0);

        RemoteRunner.finishRun(cannedLogs(), nodes, java.util.List.<String[]>of(), spec, inv,
                spec.identity(), steadyResult(), cfg,
                java.time.Instant.EPOCH, java.time.Instant.EPOCH.plusSeconds(6));

        String text = java.nio.file.Files.readString(spec.identity().dir(out).resolve("manifest.json"));
        assertTrue(text.contains("\"rate_pct\": 56.3\n") || text.contains("\"rate_pct\": 56.3,"),
                text);
        var m = new com.fasterxml.jackson.databind.ObjectMapper().readTree(text);
        assertEquals(100, m.get("rate_ops_s").asLong(), "the absolute rate, every run: " + text);
    }

    @Test
    void theEngineRunsWithThePlanRowsKeySeed(@TempDir Path out) {
        // Lane K: a plan row's keys come from its (seed, block); a run
        // outside a plan uses the default seed. The rest is the spec's.
        var spec = planSpec(SystemUnderTest.ETCD, Scenario.BASELINE, out, "etcd-n3-r75-b3",
                RunOptions.defaultsFor(SystemUnderTest.ETCD), new Plan.Tag(42, 3, 7, 75, null, 2));
        assertEquals(new gr.thesis.bench.core.WorkloadEngine.Config(6, 2, 100, 64, 1024, 0.0,
                        gr.thesis.bench.core.WorkloadEngine.keySeedFor(42, 3, 2)),
                RemoteRunner.engineConfig(spec));
        var plain = planSpec(SystemUnderTest.ETCD, Scenario.BASELINE, out, "r001",
                RunOptions.defaultsFor(SystemUnderTest.ETCD), null);
        assertEquals(gr.thesis.bench.core.WorkloadEngine.DEFAULT_KEY_SEED,
                RemoteRunner.engineConfig(plain).keySeed());
    }

    @Test
    void aRunOutsideAPlanSaysSoWithNullsNotZeros(@TempDir Path out) throws Exception {
        var nodes = java.util.List.of(new gr.thesis.bench.topology.ClusterProvider.NodeHandle(
                0, "thesis-etcd1", "10.0.0.11", "10.0.0.11"));
        var spec = new RemoteRunner.Spec(SystemUnderTest.ETCD, Scenario.BASELINE, 1,
                100, 6, 2, 64, 1024, 0.0, 3, 0, 0, out, "r008",
                Path.of("deploy/inventory.env"), "root");
        var inv = new Inventory(java.util.List.of("10.0.0.11"), "10.0.0.20",
                Optional.empty(), Path.of("key"), "hetzner");
        var cfg = new gr.thesis.bench.core.WorkloadEngine.Config(6, 2, 100, 64, 1024, 0.0);

        RemoteRunner.finishRun(cannedLogs(), nodes, java.util.List.<String[]>of(), spec, inv,
                spec.identity(), steadyResult(), cfg,
                java.time.Instant.EPOCH, java.time.Instant.EPOCH.plusSeconds(6));

        var m = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                spec.identity().dir(out).resolve("manifest.json").toFile());
        for (String k : List.of("seed", "block", "position", "rep", "rate_pct")) {
            assertTrue(m.has(k) && m.get(k).isNull(), k + " in " + m);
        }
    }

    @Test
    void aPlanTargetIsTheKillTargetAndLeaderMeansDetected() throws Exception {
        // A row that names a node is obeyed; no driver is consulted.
        var pinned = planSpec(SystemUnderTest.PAXOS, Scenario.LEADER_KILL, Path.of("r"),
                "paxos-n3-lk-r50-b1", RunOptions.defaultsFor(SystemUnderTest.PAXOS),
                new Plan.Tag(42, 1, 1, 50, 1));
        assertEquals(1, RemoteRunner.faultTarget(pinned, null));
        // "leader" (null) keeps F13/F19: the detected leader.
        var detected = planSpec(SystemUnderTest.ETCD, Scenario.LEADER_KILL, Path.of("r"),
                "etcd-n3-lk-r50-b1", RunOptions.defaultsFor(SystemUnderTest.ETCD),
                new Plan.Tag(42, 1, 1, 50, null));
        assertEquals(0, RemoteRunner.faultTarget(detected, leaderReporting(Optional.of(0))));
    }

    @Test
    void paxosLeaderKillRunsEnterViaNode2() {
        // F9(b): PaxiDriver sends every PAXOS write to endpoint 0. A leader
        // kill hits node 1 (the leader the provider's probe write elects), so
        // node 2 is the entry and the F26 wedge is what the run records.
        List<String> byNode = List.of("http://n1:1080", "http://n2:1080", "http://n3:1080");
        assertEquals(List.of("http://n2:1080", "http://n3:1080", "http://n1:1080"),
                RemoteRunner.driverEndpoints(SystemUnderTest.PAXOS, Scenario.LEADER_KILL, byNode));
        assertEquals(byNode,
                RemoteRunner.driverEndpoints(SystemUnderTest.PAXOS, Scenario.BASELINE, byNode));
        assertEquals(byNode,
                RemoteRunner.driverEndpoints(SystemUnderTest.EPAXOS, Scenario.LEADER_KILL, byNode));
        assertEquals(byNode,
                RemoteRunner.driverEndpoints(SystemUnderTest.ETCD, Scenario.LEADER_KILL, byNode));
    }

    @Test
    void aVariantTheHarnessCannotRunYetIsRefusedNotRunAsTheDefault() {
        // E2's variants exist for etcd only: no-fsync and leader routing.
        var paxosLeader = planSpec(SystemUnderTest.PAXOS, Scenario.BASELINE, Path.of("r"),
                "paxos-n3-r75-leader-b1", new RunOptions("in-memory", "leader"),
                new Plan.Tag(42, 1, 1, 75, null));
        var e = assertThrows(UnsupportedOperationException.class,
                () -> RemoteRunner.requireImplemented(paxosLeader));
        assertTrue(e.getMessage().contains("leader"), e.getMessage());
        assertThrows(UnsupportedOperationException.class, () -> RemoteRunner.requireImplemented(
                etcdSpec(new RunOptions("in-memory", "round_robin"))));
        for (String durability : List.of("fsync", "no-fsync")) {
            for (String routing : List.of("round_robin", "leader")) {
                RemoteRunner.requireImplemented(etcdSpec(new RunOptions(durability, routing)));
            }
        }
    }

    @Test
    void runRefusesAnUnsupportedVariantBeforeItReadsTheInventory() {
        // review-B2 S2: the refusal is pinned on run() itself, not only on
        // requireImplemented: the inventory path does not exist, so any
        // other first step would throw something else.
        var spec = new RemoteRunner.Spec(SystemUnderTest.PAXOS, Scenario.BASELINE, 3, 100, 6, 2,
                64, 1024, 0.0, 3, 0, 0, Path.of("r"), "paxos-n3-r75-leader-b1",
                Path.of("no/such/inventory.env"), "root", new RunOptions("in-memory", "leader"),
                null);
        assertThrows(UnsupportedOperationException.class, () -> RemoteRunner.run(spec));
    }

    // ---- review-B2 nit: the export query set is checked before the run ----

    private static final String OBS_INVENTORY = """
            CONSENSUS_NODE_COUNT=3
            PRIVATE_NODE1=10.0.0.11
            PRIVATE_NODE2=10.0.0.12
            PRIVATE_NODE3=10.0.0.13
            PRIVATE_LOADGEN=10.0.0.20
            PRIVATE_OBS=10.0.0.30
            SSH_KEY=/no/such/key
            ENVIRONMENT=hetzner
            """;

    @Test
    void aMissingExportQuerySetFailsBeforeTheRunNotAfterIt(@TempDir Path dir) throws Exception {
        // EXPORT_QUERIES is relative to the working directory. Missing, the
        // export used to fail after the measurement, as a logged error.
        Path inv = dir.resolve("inventory.env");
        java.nio.file.Files.writeString(inv, OBS_INVENTORY);
        Path missing = dir.resolve("observability/export_queries.txt");
        var e = assertThrows(IllegalStateException.class, () -> RemoteRunner.requireExportQueries(
                Inventory.parse(inv), missing));
        assertTrue(e.getMessage().contains(missing.toString())
                && e.getMessage().contains("working directory"), e.getMessage());

        java.nio.file.Files.createDirectories(missing.getParent());
        java.nio.file.Files.writeString(missing, "up\tup\n");
        RemoteRunner.requireExportQueries(Inventory.parse(inv), missing);   // present: fine
        java.nio.file.Files.writeString(inv, OBS_INVENTORY.replace("PRIVATE_OBS=10.0.0.30\n", ""));
        RemoteRunner.requireExportQueries(Inventory.parse(inv), dir.resolve("none.txt"));
        // no obs VM: no export, so no query set needed (the canary shape)
    }

    @Test
    void runChecksTheExportQuerySetBeforeAnySsh(@TempDir Path dir) throws Exception {
        // Maven runs the tests in harness/, where the relative path does not
        // resolve (the set lives in ../observability). The key does not
        // exist either, so without the check run() fails in SSH instead.
        org.junit.jupiter.api.Assumptions.assumeTrue(
                java.nio.file.Files.notExists(RemoteRunner.EXPORT_QUERIES));
        Path inv = dir.resolve("inventory.env");
        java.nio.file.Files.writeString(inv, OBS_INVENTORY);
        var spec = new RemoteRunner.Spec(SystemUnderTest.ETCD, Scenario.BASELINE, 3, 100, 6, 2,
                64, 1024, 0.0, 3, 0, 0, dir.resolve("r"), "r1", inv, "root");
        var e = assertThrows(IllegalStateException.class, () -> RemoteRunner.run(spec));
        assertTrue(e.getMessage().contains("export_queries.txt"), e.getMessage());
    }

    private static RemoteRunner.Spec etcdSpec(RunOptions options) {
        return planSpec(SystemUnderTest.ETCD, Scenario.BASELINE, Path.of("r"), "etcd-n3-r75-b1",
                options, new Plan.Tag(42, 1, 1, 75, null));
    }

    // ---- E2 wiring: the variant reaches the provider and the driver ----

    /** Records every command; answers etcd's health probe as healthy. */
    private static final class Recorder implements gr.thesis.bench.topology.SshExecutor {
        final List<String> commands = new java.util.ArrayList<>();
        @Override public ExecResult exec(String host, int port, String command) {
            commands.add(command);
            return new ExecResult(0, command.contains(":2379/health")
                    ? "{\"health\":\"true\",\"reason\":\"\"}" : "", "");
        }
        @Override public void close() { }
    }

    private static List<String> startCommands(RemoteRunner.Spec spec) throws Exception {
        var ssh = new Recorder();
        try (var provider = new gr.thesis.bench.topology.RemoteSshProvider(ssh,
                List.of("10.0.0.11", "10.0.0.12", "10.0.0.13"), java.time.Duration.ofSeconds(5))) {
            RemoteRunner.startCluster(provider, spec);
        }
        return ssh.commands;
    }

    @Test
    void aNoFsyncEtcdSpecStartsEtcdWithoutFsync() throws Exception {
        assertTrue(startCommands(etcdSpec(new RunOptions("no-fsync", "round_robin"))).stream()
                .anyMatch(c -> c.contains("--unsafe-no-fsync")));
        assertTrue(startCommands(etcdSpec(RunOptions.defaultsFor(SystemUnderTest.ETCD))).stream()
                .noneMatch(c -> c.contains("--unsafe-no-fsync")));
    }

    @Test
    void noFsyncAsAKraftDefaultIsNotEtcdsStartOption() {
        // KRaft's default durability is no-fsync too; the provider refuses
        // the flag for any system but etcd, so the runner must not pass it.
        var kraft = new RemoteRunner.Spec(SystemUnderTest.KRAFT, Scenario.BASELINE, 3, 100, 6, 2,
                64, 1024, 0.0, 3, 0, 0, Path.of("r"), "r1", Path.of("deploy/inventory.env"),
                "root");
        var stop = new gr.thesis.bench.topology.SshExecutor() {
            @Override public ExecResult exec(String host, int port, String command) {
                throw new IllegalStateException("past the start option");
            }
            @Override public void close() { }
        };
        var provider = new gr.thesis.bench.topology.RemoteSshProvider(stop,
                List.of("10.0.0.11", "10.0.0.12", "10.0.0.13"), java.time.Duration.ofSeconds(1));
        var e = assertThrows(IllegalStateException.class,
                () -> RemoteRunner.startCluster(provider, kraft));
        assertEquals("past the start option", e.getMessage());
    }

    @Test
    void aLeaderRoutingSpecBuildsALeaderPinnedEtcdDriver() throws Exception {
        // EtcdDriver (lane D) has no accessor for the flag: read the field.
        var pinned = java.util.Objects.requireNonNull(EtcdDriver.class.getDeclaredField("leaderPinned"));
        pinned.setAccessible(true);
        List<String> endpoints = List.of("http://10.0.0.11:2379");
        assertEquals(true, pinned.get(RemoteRunner.driverFor(SystemUnderTest.ETCD, endpoints,
                "leader")));
        assertEquals(false, pinned.get(RemoteRunner.driverFor(SystemUnderTest.ETCD, endpoints,
                "round_robin")));
    }

    // ---- 1.8.6: every manifest names its durability and client routing ----

    private static com.fasterxml.jackson.databind.JsonNode finishedManifest(
            RemoteRunner.Spec spec) throws Exception {
        var nodes = java.util.List.of(new gr.thesis.bench.topology.ClusterProvider.NodeHandle(
                0, "thesis-n1", "10.0.0.11", "10.0.0.11"));
        var inv = new Inventory(java.util.List.of("10.0.0.11"), "10.0.0.20",
                Optional.empty(), Path.of("key"), "hetzner");
        var cfg = new gr.thesis.bench.core.WorkloadEngine.Config(6, 2, 100, 64, 1024, 0.0);
        RemoteRunner.finishRun(cannedLogs(), nodes, java.util.List.<String[]>of(), spec, inv,
                spec.identity(), steadyResult(), cfg,
                java.time.Instant.EPOCH, java.time.Instant.EPOCH.plusSeconds(6));
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                spec.identity().dir(spec.out()).resolve("manifest.json").toFile());
    }

    @Test
    void everyManifestRecordsDurabilityAndClientRouting(@TempDir Path out) throws Exception {
        for (SystemUnderTest system : List.of(SystemUnderTest.ETCD, SystemUnderTest.PAXOS,
                SystemUnderTest.EPAXOS, SystemUnderTest.TENDERMINT)) {
            var spec = new RemoteRunner.Spec(system, Scenario.BASELINE, 1, 100, 6, 2, 64, 1024,
                    0.0, 3, 0, 0, out, "r010", Path.of("deploy/inventory.env"), "root");
            var m = finishedManifest(spec);
            RunOptions d = RunOptions.defaultsFor(system);
            assertEquals(d.durability(), m.path("durability").asText(), system + ": " + m);
            assertEquals(d.routing(), m.path("client_routing").asText(), system + ": " + m);
        }
        // A variant records itself, never its system's default.
        var m = finishedManifest(planSpec(SystemUnderTest.ETCD, Scenario.BASELINE, out,
                "etcd-n3-r75-nofsync-b1", new RunOptions("no-fsync", "round_robin"),
                new Plan.Tag(42, 1, 1, 75, null)));
        assertEquals("no-fsync", m.path("durability").asText(), m.toString());
        assertEquals("round_robin", m.path("client_routing").asText(), m.toString());
    }

    @Test
    void theManifestRecordsWhenTheFaultWasPlanned(@TempDir Path out) {
        // D46: the mark is taken after the kill returns, up to 2 s late; the
        // rate_adherence window must end before the planned kill.
        var kill = new RemoteRunner.Spec(SystemUnderTest.ETCD, Scenario.LEADER_KILL, 3, 100, 240,
                60, 64, 1024, 0.0, 120, 0, 0, out, "r012", Path.of("deploy/inventory.env"), "root");
        assertEquals("120", RemoteRunner.campaignFields(kill).get("fault_at_secs"));
        var base = new RemoteRunner.Spec(SystemUnderTest.ETCD, Scenario.BASELINE, 3, 100, 6, 2,
                64, 1024, 0.0, 3, 0, 0, out, "r013", Path.of("deploy/inventory.env"), "root");
        assertEquals("null", RemoteRunner.campaignFields(base).get("fault_at_secs"));
    }

    @Test
    void theHotStuffManifestRecordsDurabilityAndClientRoutingToo(@TempDir Path out)
            throws Exception {
        var spec = new RemoteRunner.Spec(SystemUnderTest.HOTSTUFF, Scenario.BASELINE, 4,
                350, 6, 2, 64, 1024, 0.0, 3, 0, 0, out, "r011",
                Path.of("deploy/inventory.env"), "root");
        RemoteRunner.writeHotStuffResults(spec, "SUMMARY", 0, java.time.Instant.EPOCH,
                java.time.Instant.EPOCH.plusSeconds(6), "compose");
        var m = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                spec.identity().dir(out).resolve("manifest.json").toFile());
        assertEquals("no-fsync", m.path("durability").asText(), m.toString());
        assertEquals("single-entry", m.path("client_routing").asText(), m.toString());
    }

    // ---- 1.9: every run fingerprints its nodes, and gate 12 judges them ----

    /** Finishes one etcd run whose inventory has {@code record} beside it as
     *  node_facts.tsv; returns the run directory. */
    private static Path finishRunWithRecord(Path out, String record) throws Exception {
        Path invFile = out.resolve("inventory.env");
        java.nio.file.Files.writeString(invFile, """
                CONSENSUS_NODE_COUNT=1
                PRIVATE_NODE1=10.0.0.11
                PRIVATE_LOADGEN=10.0.0.20
                SSH_KEY=/tmp/k
                ENVIRONMENT=hetzner
                """);
        java.nio.file.Files.writeString(out.resolve("node_facts.tsv"), record);
        var logs = cannedLogs();
        var ssh = new gr.thesis.bench.topology.SshExecutor() {
            @Override public ExecResult exec(String host, int port, String command)
                    throws Exception {
                return command.equals(HwFingerprint.FACTS_COMMAND)
                        ? new ExecResult(0, HwFingerprintTest.FACTS + "\n", "")
                        : logs.exec(host, port, command);
            }
            @Override public void close() { }
        };
        var nodes = java.util.List.of(new gr.thesis.bench.topology.ClusterProvider.NodeHandle(
                0, "thesis-etcd1", "10.0.0.11", "10.0.0.11"));
        var spec = new RemoteRunner.Spec(SystemUnderTest.ETCD, Scenario.BASELINE, 1,
                100, 6, 2, 64, 1024, 0.0, 3, 0, 0, out.resolve("results"), "r012", invFile,
                "root");
        var cfg = new gr.thesis.bench.core.WorkloadEngine.Config(6, 2, 100, 64, 1024, 0.0);

        RemoteRunner.finishRun(ssh, nodes, java.util.List.<String[]>of(), spec,
                Inventory.parse(invFile), spec.identity(), steadyResult(), cfg,
                java.time.Instant.EPOCH, java.time.Instant.EPOCH.plusSeconds(6));
        return spec.identity().dir(spec.out());
    }

    private static com.fasterxml.jackson.databind.JsonNode gate12(Path dir) throws Exception {
        return java.util.stream.StreamSupport.stream(new com.fasterxml.jackson.databind
                        .ObjectMapper().readTree(dir.resolve("validity.json").toFile())
                        .path("gates").spliterator(), false)
                .filter(g -> g.path("gate").asText().equals("hw_fingerprint"))
                .findFirst().orElseThrow();
    }

    @Test
    void aRunRecordsItsNodesFingerprintsAndGate12JudgesThem(@TempDir Path out)
            throws Exception {
        // node_facts.sh wrote its record beside the inventory at apply time.
        Path dir = finishRunWithRecord(out, HwFingerprintTest.HEADER
                + "1\t10.0.0.11\tccx13\tAMD EPYC Processor\t2\t7937\t6.8.0-51-generic"
                + "\tfd11a3b150df\t812\t2034\t1=-\n");

        var m = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                dir.resolve("manifest.json").toFile());
        assertEquals("fd11a3b150df", m.path("hw_fingerprint").path("1").asText(), m.toString());
        assertEquals("fd11a3b150df", m.path("hw_fingerprint_record").path("1").asText());
        assertEquals("PASS", gate12(dir).path("state").asText(), gate12(dir).toString());
    }

    @Test
    void aBrokenRecordIsGate12sFailAndTheRunKeepsItsLogsAndVerdict(@TempDir Path out)
            throws Exception {
        // Q5: the measurement is on disk when the record is read, so a
        // broken node_facts.tsv must not throw: the logs and the verdict
        // still follow, and gate 12 names the problem.
        Path dir = finishRunWithRecord(out, "node\tip\n1\t10.0.0.11\n");

        assertEquals(NODE_LOG, gunzip(dir.resolve("logs").resolve("thesis-etcd1.log.gz")));
        var g = gate12(dir);
        assertEquals("FAIL", g.path("state").asText(), g.toString());
        assertTrue(g.path("detail").asText().contains("node_facts.tsv"), g.toString());
    }
}
