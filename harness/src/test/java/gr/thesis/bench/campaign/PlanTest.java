package gr.thesis.bench.campaign;

import gr.thesis.bench.core.Scenario;
import gr.thesis.bench.core.SystemUnderTest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 1.7: plan.tsv, as scripts/gen_plan.py writes it, read fail-closed into
 * the specs the runner executes.
 */
class PlanTest {

    static final String HEADER = "run_id\tseed\tblock\tposition\texp\tsystem\tsize\tscenario"
            + "\trate_pct\trate_ops_s\tconflict\tdurability\trouting\twindow\twarmup\tduration"
            + "\tfault_at\ttarget\n";
    /** Rows copied from a real gen_plan.py output (seed 42). */
    static final String ROWS = ""
            + "etcd-n3-r75-b1\t42\t1\t1\tE1\tetcd\t3\tbaseline\t75\t7500\t0.0\tfsync\tround_robin\t400\t60\t180\t-\t-\n"
            + "etcd-n3-lk-r50-b1-1\t42\t1\t2\tE5\tetcd\t3\tleader_kill\t50\t5000\t0.0\tfsync\tround_robin\t30000\t60\t240\t120\tleader\n"
            + "etcd-n3-r75-nofsync-b1\t42\t1\t3\tE2\tetcd\t3\tbaseline\t75\t7500\t0.0\tno-fsync\tround_robin\t400\t60\t180\t-\t-\n"
            + "paxos-n3-lk-r50-b2\t42\t2\t1\tE5\tpaxos\t3\tleader_kill\t50\t2000\t0.0\tin-memory\tsingle-entry\t12000\t60\t240\t120\t2\n";

    private static Path write(Path dir, String text) throws Exception {
        Path f = dir.resolve("plan.tsv");
        Files.writeString(f, text);
        return f;
    }

    private static RemoteRunner.Spec spec(Plan.Row row, Path out) {
        return row.toSpec(out, Path.of("deploy/inventory.env"), "root");
    }

    @Test
    void eachRowBecomesTheSpecItDescribes(@TempDir Path dir) throws Exception {
        List<Plan.Row> rows = Plan.parse(write(dir, HEADER + ROWS));
        assertEquals(4, rows.size());

        RemoteRunner.Spec base = spec(rows.get(0), dir);
        assertEquals(SystemUnderTest.ETCD, base.system());
        assertEquals(Scenario.BASELINE, base.scenario());
        assertEquals(7500, base.ratePerSec());
        assertEquals(400, base.window());
        assertEquals(180, base.durationSecs());
        assertEquals(60, base.warmupSecs());
        assertEquals(1024, base.valueSizeBytes());
        assertEquals("etcd-n3-r75-b1", base.runId());
        assertEquals(new Plan.Tag(42, 1, 1, 75, null), base.plan());

        RemoteRunner.Spec kill = spec(rows.get(1), dir);
        assertEquals(120, kill.faultAtSecs());
        assertNull(kill.plan().faultTargetIndex(), "leader = detected at injection time");

        RemoteRunner.Spec paxosKill = spec(rows.get(3), dir);
        assertEquals(1, paxosKill.plan().faultTargetIndex(), "node 2 is index 1");
        assertEquals(new RunOptions("in-memory", "single-entry"), paxosKill.options());
    }

    /** Block 1: two replicates each of the E4 Paxos and EPaxos c = 50 % cells,
     *  interleaved, beside an E1 and an E4 Paxos c = 0 cell of one rate;
     *  block 2: one more Paxos c = 50 % replicate. */
    static final String REPLICATES = ""
            + "paxos-n3-r75-c50-b1-1\t42\t1\t1\tE4\tpaxos\t3\tbaseline\t75\t2000\t0.5\tin-memory\tsingle-entry\t400\t60\t180\t-\t-\n"
            + "epaxos-n3-r56-c50-b1-1\t42\t1\t2\tE4\tepaxos\t3\tbaseline\t56.3\t2000\t0.5\tin-memory\tround_robin\t400\t60\t180\t-\t-\n"
            + "paxos-n3-r75-b1\t42\t1\t3\tE1\tpaxos\t3\tbaseline\t75\t2000\t0.0\tin-memory\tsingle-entry\t400\t60\t180\t-\t-\n"
            + "epaxos-n3-r56-c50-b1-2\t42\t1\t4\tE4\tepaxos\t3\tbaseline\t56.3\t2000\t0.5\tin-memory\tround_robin\t400\t60\t180\t-\t-\n"
            + "paxos-n3-r75-c50-b1-2\t42\t1\t5\tE4\tpaxos\t3\tbaseline\t75\t2000\t0.5\tin-memory\tsingle-entry\t400\t60\t180\t-\t-\n"
            + "paxos-n3-r75-b1-1\t42\t1\t6\tE4\tpaxos\t3\tbaseline\t75\t2000\t0.0\tin-memory\tsingle-entry\t400\t60\t180\t-\t-\n"
            + "paxos-n3-r75-c50-b2-1\t42\t2\t1\tE4\tpaxos\t3\tbaseline\t75\t2000\t0.5\tin-memory\tsingle-entry\t400\t60\t180\t-\t-\n";

    private static long keySeed(Plan.Row row) {
        return row.template().plan().keySeed();
    }

    @Test
    void replicatesOfOneCellInOneBlockGetDifferentKeysAndPairAcrossSystems(@TempDir Path dir)
            throws Exception {
        // Lane K: rep = earlier rows of the same block, system and cell (exp,
        // size, scenario, rate, conflict, durability, routing), in plan order.
        List<Plan.Row> rows = Plan.parse(write(dir, HEADER + REPLICATES));
        assertEquals(List.of(0, 0, 0, 1, 1, 0, 0),
                rows.stream().map(r -> r.template().plan().rep()).toList());
        for (Plan.Row r : rows) {
            Plan.Tag t = r.template().plan();
            assertEquals(gr.thesis.bench.core.WorkloadEngine.keySeedFor(42, t.block(), t.rep()),
                    keySeed(r), r.runId());
        }
        assertNotEquals(keySeed(rows.get(0)), keySeed(rows.get(4)), "two replicates differ");
        assertEquals(keySeed(rows.get(0)), keySeed(rows.get(1)), "Paxos rep 0 = EPaxos rep 0");
        assertEquals(keySeed(rows.get(4)), keySeed(rows.get(3)), "Paxos rep 1 = EPaxos rep 1");
        assertNotEquals(keySeed(rows.get(0)), keySeed(rows.get(6)), "another block, new keys");
        // E1 and E4 are two cells even at one rate (methodology §1).
        assertEquals(keySeed(rows.get(2)), keySeed(rows.get(5)), "E1 rep 0 and E4 rep 0");
    }

    @Test
    void aRowsKeySeedDoesNotDependOnItsSystemOrCell(@TempDir Path dir) throws Exception {
        // One run per cell per block (E1, E2, E5 of the real rows): every row
        // of the block has rep 0, so all of them share the block's keys.
        String plan = HEADER
                + "etcd-n3-r75-b1\t42\t1\t1\tE1\tetcd\t3\tbaseline\t75\t7500\t0.0\tfsync\tround_robin\t400\t60\t180\t-\t-\n"
                + "paxos-n3-r75-b1\t42\t1\t2\tE1\tpaxos\t3\tbaseline\t75\t7500\t0.0\tin-memory\tsingle-entry\t400\t60\t180\t-\t-\n"
                + "etcd-n3-r75-b2\t42\t2\t1\tE1\tetcd\t3\tbaseline\t75\t7500\t0.0\tfsync\tround_robin\t400\t60\t180\t-\t-\n";
        List<Plan.Row> rows = Plan.parse(write(dir, plan));
        long etcdB1 = keySeed(rows.get(0));
        assertEquals(gr.thesis.bench.core.WorkloadEngine.keySeedFor(42, 1, 0), etcdB1);
        assertEquals(etcdB1, keySeed(rows.get(1)), "another system, same keys");
        assertNotEquals(etcdB1, keySeed(rows.get(2)), "another block, new keys");
        List<Plan.Row> real = Plan.parse(write(dir, HEADER + ROWS));
        for (int i = 0; i < 3; i++) {
            assertEquals(etcdB1, keySeed(real.get(i)), real.get(i).runId());
        }
    }

    @Test
    void aRetryAndAResumeRunARowWithTheSameKeySeed(@TempDir Path dir) throws Exception {
        // A resume re-reads the plan, so the rep is computed again: the retry
        // must replay the row's own keys. (A block-end retry reuses its Spec.)
        // S-R1: at most 2 attempts per row, so the loadgen dies before the
        // block-end retry and the resume's attempt is the retry.
        Path planFile = write(dir, HEADER + REPLICATES);
        Path out = dir.resolve("results");
        String incomplete = "paxos-n3-r75-c50-b1-2";
        int[] kills = {1};
        var seen = new java.util.LinkedHashMap<String, List<Long>>();
        MatrixRunner.CellRunner runner = spec -> {
            seen.computeIfAbsent(spec.runId(), k -> new java.util.ArrayList<>())
                    .add(RemoteRunner.engineConfig(spec).keySeed());
            if (spec.runId().equals("paxos-n3-r75-b1-1") && kills[0]-- > 0) {
                throw new Error("loadgen JVM killed (simulated)");   // no outcome journaled
            }
            if (!spec.runId().equals(incomplete)) {
                Path run = spec.identity().dir(spec.out());
                Files.createDirectories(run);
                Files.writeString(run.resolve("manifest.json"), "{\n  \"status\": \"complete\"\n}");
                Files.writeString(run.resolve("validity.json"), "{}");
            }
        };
        assertThrows(Error.class, () -> MatrixRunner.runPlan(Plan.parse(planFile), runner, false,
                out, Path.of("inv"), "root"));
        MatrixRunner.runPlan(Plan.parse(planFile), runner, false, out, Path.of("inv"), "root");

        long expected = gr.thesis.bench.core.WorkloadEngine.keySeedFor(42, 1, 1);
        assertEquals(List.of(expected, expected), seen.get(incomplete),
                "attempt, then the resume's attempt (the retry): the same rep, and no third");
        assertEquals(1, seen.get("paxos-n3-r75-c50-b1-1").size(), "a complete row is not rerun");
    }

    @Test
    void anE4RowCarriesItsTrueRatePct(@TempDir Path dir) throws Exception {
        // E4: EPaxos runs at the shared 3000 ops/s, 56.3 % of its own r_max.
        String e4 = HEADER + "epaxos-n3-r56-b1-1\t42\t1\t1\tE4\tepaxos\t3\tbaseline\t56.3\t3000"
                + "\t0.0\tin-memory\tround_robin\t200\t60\t180\t-\t-\n";
        RemoteRunner.Spec spec = spec(Plan.parse(write(dir, e4)).get(0), dir);
        assertEquals(3000, spec.ratePerSec());
        assertEquals(56.3, spec.plan().ratePct());

        // Fail closed at load time, not at the manifest after the run.
        for (String bad : List.of("NaN", "0", "100.1")) {
            assertThrows(IllegalArgumentException.class,
                    () -> Plan.parse(write(dir, e4.replace("\t56.3\t", "\t" + bad + "\t"))), bad);
        }
        // A plan from before the rename names its absolute rate "rate": refused.
        var e = assertThrows(IllegalArgumentException.class,
                () -> Plan.parse(write(dir, e4.replace("\trate_ops_s\t", "\trate\t"))));
        assertTrue(e.getMessage().contains("rate_ops_s"), e.getMessage());
    }

    @Test
    void aVariantRowLandsInItsOwnDirectory(@TempDir Path dir) throws Exception {
        List<Plan.Row> rows = Plan.parse(write(dir, HEADER + ROWS));
        Path plain = spec(rows.get(0), dir).identity().dir(dir);
        Path nofsync = spec(rows.get(2), dir).identity().dir(dir);
        assertEquals(dir.resolve("etcd/baseline/size3/etcd-n3-r75-b1"), plain);
        assertEquals(dir.resolve("etcd/baseline/size3/no-fsync-round_robin/etcd-n3-r75-nofsync-b1"),
                nofsync);
    }

    @Test
    void aMissingColumnIsRefused(@TempDir Path dir) throws Exception {
        String noTarget = (HEADER + ROWS).lines()
                .map(l -> l.substring(0, l.lastIndexOf('\t')))
                .reduce("", (a, b) -> a + b + "\n");
        var e = assertThrows(IllegalArgumentException.class, () -> Plan.parse(write(dir, noTarget)));
        assertTrue(e.getMessage().contains("target"), e.getMessage());
    }

    @Test
    void aDuplicateRunIdIsRefused(@TempDir Path dir) throws Exception {
        String dup = HEADER + ROWS + ROWS.lines().findFirst().orElseThrow()
                .replace("\t1\t1\t", "\t2\t2\t") + "\n";
        var e = assertThrows(IllegalArgumentException.class, () -> Plan.parse(write(dir, dup)));
        assertTrue(e.getMessage().contains("etcd-n3-r75-b1"), e.getMessage());
    }

    @Test
    void rowsOutOfBlockAndPositionOrderAreRefused(@TempDir Path dir) throws Exception {
        List<String> lines = ROWS.lines().toList();
        String swapped = HEADER + lines.get(1) + "\n" + lines.get(0) + "\n";
        assertThrows(IllegalArgumentException.class, () -> Plan.parse(write(dir, swapped)));
    }

    @Test
    void aLeaderPinnedClientWithAKillIsRefused(@TempDir Path dir) throws Exception {
        // One endpoint: killing it fails every write. E2 pins on baseline only.
        String pinnedKill = HEADER + ROWS.lines().toList().get(1)
                .replace("\tfsync\tround_robin\t", "\tfsync\tleader\t") + "\n";
        var e = assertThrows(IllegalArgumentException.class,
                () -> Plan.parse(write(dir, pinnedKill)));
        assertTrue(e.getMessage().contains("leader-pinned"), e.getMessage());
    }

    @Test
    void aTargetMustFitTheScenarioAndTheCluster(@TempDir Path dir) throws Exception {
        String baselineWithTarget = HEADER + ROWS.lines().findFirst().orElseThrow()
                .replaceFirst("\t-\t-$", "\t-\t2") + "\n";
        assertThrows(IllegalArgumentException.class,
                () -> Plan.parse(write(dir, baselineWithTarget)));
        String outside = HEADER + ROWS.lines().toList().get(3).replaceFirst("\t2$", "\t4") + "\n";
        assertThrows(IllegalArgumentException.class, () -> Plan.parse(write(dir, outside)));
    }

    private static String step(String system, int size, long rate, int block, int position) {
        return system + "-n" + size + "-step-r" + rate + "\t0\t" + block + "\t" + position
                + "\tSTEP\t" + system + "\t" + size + "\tbaseline\t100\t" + rate
                + "\t0.0\tfsync\tround_robin\t" + rate * 6 + "\t60\t180\t-\t-\n";
    }

    @Test
    void aStepLadderMustRiseInPlanOrder(@TempDir Path dir) throws Exception {
        // review-B-P L6: the runner's early stop reads a ladder (system, size)
        // in plan order as rising rates; a plan that breaks that is refused.
        String rising = HEADER + step("etcd", 3, 1000, 1, 1) + step("etcd", 5, 500, 1, 2)
                + step("etcd", 3, 1250, 1, 3) + step("etcd", 5, 625, 1, 4);
        assertEquals(4, Plan.parse(write(dir, rising)).size(), "interleaved ladders, each rising");
        String falling = HEADER + step("etcd", 3, 1250, 1, 1) + step("etcd", 3, 1000, 1, 2);
        var e = assertThrows(IllegalArgumentException.class, () -> Plan.parse(write(dir, falling)));
        assertTrue(e.getMessage().contains("etcd-n3-step-r1000")
                && e.getMessage().contains("does not rise"), e.getMessage());
        String repeated = HEADER + step("etcd", 3, 1000, 1, 1)
                + step("etcd", 3, 1000, 1, 2).replace("step-r1000", "step-r1000x");
        e = assertThrows(IllegalArgumentException.class, () -> Plan.parse(write(dir, repeated)));
        assertTrue(e.getMessage().contains("does not rise"), e.getMessage());
    }

    // ---- CR-21: a row that can never give a valid run is refused at load time ----

    /** One row with the system's default variant; fault_at "-" for a baseline. */
    private static String row(SystemUnderTest system, int size, String scenario, int warmup,
                              String faultAt) {
        RunOptions o = RunOptions.defaultsFor(system);
        String name = system.name().toLowerCase();
        return name.replace("_", "") + "-n" + size + "-b1\t42\t1\t1\tE1\t" + name + "\t" + size
                + "\t" + scenario + "\t75\t300\t0.0\t" + o.durability() + "\t" + o.routing()
                + "\t400\t" + warmup + "\t240\t" + faultAt
                + (faultAt.equals("-") ? "\t-\n" : "\tleader\n");
    }

    private static boolean providerStarts(SystemUnderTest system, int size) throws Exception {
        var ssh = new gr.thesis.bench.topology.SshExecutor() {
            @Override public ExecResult exec(String host, int port, String command) {
                throw new IllegalStateException("the first SSH command: the size was accepted");
            }
            @Override public void close() { }
        };
        List<String> ips = java.util.stream.IntStream.rangeClosed(1, 9)
                .mapToObj(i -> "10.0.0." + i).toList();
        var provider = new gr.thesis.bench.topology.RemoteSshProvider(ssh, ips,
                java.time.Duration.ofSeconds(1));
        try {
            provider.start(system, size);
        } catch (UnsupportedOperationException refused) {
            return false;
        } catch (IllegalStateException accepted) {
            return true;
        }
        throw new AssertionError("no SSH command was sent");
    }

    @Test
    void aClusterSizeIsAcceptedExactlyWhenTheProviderStartsIt(@TempDir Path dir) throws Exception {
        List<String> wrong = new java.util.ArrayList<>();
        for (SystemUnderTest system : SystemUnderTest.values()) {
            for (int size = 1; size <= 9; size++) {
                Path f = write(dir, HEADER + row(system, size, "baseline", 60, "-"));
                boolean parsed;
                try {
                    Plan.parse(f);
                    parsed = true;
                } catch (IllegalArgumentException e) {
                    parsed = false;
                }
                if (parsed != providerStarts(system, size)) {
                    wrong.add(system + " n=" + size + (parsed ? " accepted" : " refused"));
                }
            }
        }
        assertEquals(List.of(), wrong);
    }

    @Test
    void hotStuffRunsBaselineOnly(@TempDir Path dir) throws Exception {
        assertEquals(1, Plan.parse(write(dir,
                HEADER + row(SystemUnderTest.HOTSTUFF, 4, "baseline", 60, "-"))).size());
        var e = assertThrows(IllegalArgumentException.class, () -> Plan.parse(write(dir,
                HEADER + row(SystemUnderTest.HOTSTUFF, 4, "leader_kill", 60, "120"))));
        assertTrue(e.getMessage().contains("baseline only"), e.getMessage());
    }

    @Test
    void aFaultNeedsAJudgedSecondAfterTheWarmup(@TempDir Path dir) throws Exception {
        // rate_adherence judges [warmup, fault_at - 5 s): with no second there
        // the run always FAILs, whatever the system did.
        for (String tooEarly : List.of("30", "60", "65")) {
            var e = assertThrows(IllegalArgumentException.class, () -> Plan.parse(write(dir,
                    HEADER + row(SystemUnderTest.ETCD, 3, "leader_kill", 60, tooEarly))), tooEarly);
            assertTrue(e.getMessage().contains("warmup"), e.getMessage());
        }
        for (String ok : List.of("66", "120")) {
            assertEquals(1, Plan.parse(write(dir,
                    HEADER + row(SystemUnderTest.ETCD, 3, "leader_kill", 60, ok))).size(), ok);
        }
    }

    @Test
    void aRowNeedsAPositiveRate(@TempDir Path dir) throws Exception {
        // CR-31: the engine reads a rate of 0 or less as a saturation run, and
        // HotStuff throws on it at every attempt. A plan row has a fixed rate.
        for (String bad : List.of("0", "-300")) {
            var e = assertThrows(IllegalArgumentException.class, () -> Plan.parse(write(dir,
                    HEADER + ROWS.replaceFirst("\t2000\t", "\t" + bad + "\t"))), bad);
            assertTrue(e.getMessage().contains("line 5")
                    && e.getMessage().contains("rate_ops_s"), e.getMessage());
        }
    }
}
