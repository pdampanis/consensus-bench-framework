package gr.thesis.bench;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** campaign-run's CLI wiring, without Docker or SSH. */
class CampaignRunTest {

    private static final String INVENTORY = """
            CONSENSUS_NODE_COUNT=1
            PRIVATE_NODE1=10.0.0.11
            PRIVATE_LOADGEN=10.0.0.20
            SSH_KEY=/tmp/k
            ENVIRONMENT=hetzner
            """;

    private static int campaignRun(String... args) throws Exception {
        return Main.campaignRun(Main.parse(args));
    }

    @Test
    void aDryRunRefusesAnInventoryWithoutEnvironment(@TempDir Path dir) throws Exception {
        // The dry run is the operator's preflight: a stale inventory must
        // fail it, not the first billed cell.
        Path inv = dir.resolve("inventory.env");
        Files.writeString(inv, INVENTORY.replace("ENVIRONMENT=hetzner\n", ""));
        var e = assertThrows(IllegalArgumentException.class, () -> campaignRun(
                "--system", "etcd", "--rates", "300", "--reps", "1", "--dry-run",
                "--inventory", inv.toString(), "--out", dir.resolve("out").toString()));
        assertTrue(e.getMessage().contains("ENVIRONMENT"), e.getMessage());
    }

    @Test
    void aSystemicFaultMakesCampaignRunReturnTwo(@TempDir Path dir) throws Exception {
        // A mis-rendered inventory (1 node for a size-3 block) fails every
        // cell at once in the provider, before any SSH: the breaker trips
        // after 3 and the process exit code is 2.
        Path inv = dir.resolve("inventory.env");
        Files.writeString(inv, INVENTORY);
        int code = campaignRun("--system", "etcd", "--size", "3", "--rates", "300",
                "--reps", "4", "--inventory", inv.toString(),
                "--out", dir.resolve("out").toString());
        assertEquals(2, code);
        assertTrue(Files.readString(dir.resolve("out/heartbeat.json"))
                .contains("consecutive cells failed"));
    }

    // ---- 1.7: campaign-run --plan ----

    private static final String PLAN = "run_id\tseed\tblock\tposition\texp\tsystem\tsize"
            + "\tscenario\trate_pct\trate_ops_s\tconflict\tdurability\trouting\twindow\twarmup"
            + "\tduration\tfault_at\ttarget\n"
            + "etcd-n1-r75-b1\t42\t1\t1\tE1\tetcd\t1\tbaseline\t75\t7500\t0.0\tfsync"
            + "\tround_robin\t400\t60\t180\t-\t-\n";

    @Test
    void aPlanDryRunReadsThePlanAndRunsNothing(@TempDir Path dir) throws Exception {
        Path inv = dir.resolve("inventory.env");
        Files.writeString(inv, INVENTORY);
        Path plan = dir.resolve("plan.tsv");
        Files.writeString(plan, PLAN);
        assertEquals(0, campaignRun("--plan", plan.toString(), "--dry-run",
                "--inventory", inv.toString(), "--out", dir.resolve("out").toString()));
        assertTrue(Files.notExists(dir.resolve("out/journal.jsonl")));

        Files.writeString(plan, PLAN.replace("\t-\t-\n", "\t-\t2\n"));   // a bad row
        assertThrows(IllegalArgumentException.class, () -> campaignRun("--plan",
                plan.toString(), "--dry-run", "--inventory", inv.toString()));
    }

    @Test
    void aPlanDryRunRefusesAVariantTheHarnessCannotRun(@TempDir Path dir) throws Exception {
        // review-B2 S2: the preflight must not pass a row that every real
        // attempt would refuse (and retry at the end of its block).
        Path inv = dir.resolve("inventory.env");
        Files.writeString(inv, INVENTORY);
        Path plan = dir.resolve("plan.tsv");
        Files.writeString(plan, PLAN.replace("\tetcd\t1\tbaseline\t75\t7500\t0.0\tfsync\tround_robin",
                "\tpaxos\t1\tbaseline\t75\t7500\t0.0\tin-memory\tleader"));
        var e = assertThrows(IllegalArgumentException.class, () -> campaignRun("--plan",
                plan.toString(), "--dry-run", "--inventory", inv.toString(),
                "--out", dir.resolve("out").toString()));
        assertTrue(e.getMessage().contains("not implemented"), e.getMessage());
    }

    @Test
    void aPlanIsCopiedIntoItsResultsTreeAndAnotherPlanThereIsRefused(@TempDir Path dir)
            throws Exception {
        // analyse.py and collect.sh find plan.tsv beside the results tree.
        // One tree holds one plan: a resume with a changed plan would mix
        // two designs in one archive. (Size 3 on a 1-node inventory fails
        // each attempt in the provider, before any SSH.)
        Path inv = dir.resolve("inventory.env");
        Files.writeString(inv, INVENTORY);
        Path plan = dir.resolve("plan.tsv");
        Files.writeString(plan, PLAN.replace("\tetcd\t1\t", "\tetcd\t3\t"));
        Path out = dir.resolve("out");
        campaignRun("--plan", plan.toString(), "--inventory", inv.toString(),
                "--out", out.toString());
        assertEquals(Files.readString(plan), Files.readString(out.resolve("plan.tsv")));

        campaignRun("--plan", plan.toString(), "--inventory", inv.toString(),
                "--out", out.toString());   // the same plan resumes

        Files.writeString(plan, Files.readString(plan).replace("\t42\t", "\t43\t"));
        var e = assertThrows(IllegalArgumentException.class, () -> campaignRun("--plan",
                plan.toString(), "--inventory", inv.toString(), "--out", out.toString()));
        assertTrue(e.getMessage().contains("plan.tsv"), e.getMessage());
    }

    // ---- review B-R7 M2: one campaign-run per results tree ----

    /** A JVM of its own that tries for the OS lock on {@code file}. */
    private static Process lockHolder(Path file) throws Exception {
        var pb = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), LockHolder.class.getName(),
                file.toString()).redirectErrorStream(true);
        pb.environment().remove("JAVA_TOOL_OPTIONS");   // the JVM would print a line about it
        return pb.start();
    }

    private static String firstLine(Process p) throws Exception {
        return new java.io.BufferedReader(
                new java.io.InputStreamReader(p.getInputStream())).readLine();
    }

    @Test
    void aSecondCampaignRunOnOneTreeIsRefusedUntilTheFirstProcessIsGone(@TempDir Path dir)
            throws Exception {
        Path inv = dir.resolve("inventory.env");
        Files.writeString(inv, INVENTORY);
        Path plan = dir.resolve("plan.tsv");
        Files.writeString(plan, PLAN.replace("\tetcd\t1\t", "\tetcd\t3\t"));   // fails fast, no SSH
        Path out = dir.resolve("out");
        // Runner 1: another JVM that holds the tree as a live campaign-run does.
        Process first = lockHolder(out.resolve(".lock"));
        try {
            assertEquals("holding", firstLine(first));

            var e = assertThrows(IllegalStateException.class, () -> campaignRun("--plan",
                    plan.toString(), "--inventory", inv.toString(), "--out", out.toString()));
            assertTrue(e.getMessage().contains("another campaign-run")
                    && e.getMessage().contains(out.resolve(".lock").toString()), e.getMessage());
            assertTrue(Files.notExists(out.resolve("plan.tsv")), "refused before it wrote");
            assertTrue(Files.notExists(out.resolve("journal.jsonl")), "refused before it wrote");
            assertThrows(IllegalStateException.class, () -> campaignRun("--system", "etcd",
                    "--size", "3", "--rates", "300", "--reps", "1",
                    "--inventory", inv.toString(), "--out", out.toString()));   // block mode too
        } finally {
            first.destroyForcibly().waitFor();   // kill -9: no clean-up runs
        }
        // Runner 2 after runner 1 died: the lock went with its process.
        campaignRun("--plan", plan.toString(), "--inventory", inv.toString(),
                "--out", out.toString());
        assertEquals(Files.readString(plan), Files.readString(out.resolve("plan.tsv")));
        assertTrue(Files.readString(out.resolve("journal.jsonl")).contains("\"started\""));
    }

    // ---- CR-10: one harness process per cluster, whatever its --out ----

    @Test
    void noSecondHarnessProcessStartsOnABusyCluster(@TempDir Path dir) throws Exception {
        // The provider's pre-clean removes every thesis-* container of the
        // nodes: a second process would delete the live run's cluster.
        Path inv = dir.resolve("inventory.env");
        Files.writeString(inv, INVENTORY);
        Path plan = dir.resolve("plan.tsv");
        Files.writeString(plan, PLAN.replace("\tetcd\t1\t", "\tetcd\t3\t"));   // fails fast, no SSH
        Path lock = dir.resolve("inventory.env.lock");
        String i = inv.toString(), out = dir.resolve("other-out").toString();
        String[] planArgs = {"--plan", plan.toString(), "--inventory", i, "--out", out};
        String[] remoteArgs = {"--system", "etcd", "--size", "3", "--inventory", i, "--out", out};
        String[] oracleArgs = {"--system", "etcd", "--size", "3", "--inventory", i,
                "--command", "true", "--out", dir.resolve("oracle.txt").toString()};
        Process first = lockHolder(lock);
        try {
            assertEquals("holding", firstLine(first));
            var calls = new java.util.LinkedHashMap<String, org.junit.jupiter.api.function.Executable>();
            calls.put("remote-run", () -> Main.remoteRun(Main.parse(remoteArgs)));
            calls.put("oracle-run", () -> Main.oracleRun(Main.parse(oracleArgs)));
            calls.put("campaign-run --plan", () -> campaignRun(planArgs));
            calls.put("campaign-run --system", () -> campaignRun("--system", "etcd", "--size", "3",
                    "--rates", "300", "--reps", "1", "--inventory", i, "--out", out));
            for (var call : calls.entrySet()) {
                var e = assertThrows(IllegalStateException.class, call.getValue(), call.getKey());
                assertTrue(e.getMessage().contains(lock.toString())
                                && e.getMessage().contains("(campaign|remote|oracle)-run"),
                        call.getKey() + ": " + e.getMessage());
            }
            assertTrue(Files.notExists(Path.of(out)), "refused before it wrote");
            assertEquals(0, campaignRun("--plan", plan.toString(), "--inventory", i,
                    "--out", out, "--dry-run"), "a dry run touches no cluster and takes no lock");
        } finally {
            first.destroyForcibly().waitFor();   // kill -9
        }
        // The lock went with its process. Each command releases it when it
        // ends, by an exception too, so the next one (g3.sh) can start.
        for (int k = 0; k < 2; k++) {
            var e = assertThrows(Exception.class, () -> Main.remoteRun(Main.parse(remoteArgs)));
            assertFalse(e.getMessage().contains(".lock"), e.getMessage());
            e = assertThrows(Exception.class, () -> Main.oracleRun(Main.parse(oracleArgs)));
            assertFalse(e.getMessage().contains(".lock"), e.getMessage());
        }
    }

    @Test
    void theClusterStaysLockedForTheWholeRunAndIsFreeAfterIt(@TempDir Path dir) throws Exception {
        Path inv = dir.resolve("inventory.env");
        Files.writeString(inv, INVENTORY);
        Path lock = dir.resolve("inventory.env.lock");
        Path out = dir.resolve("out");
        assertEquals(7, Main.underLocks(inv, out, false, () -> {
            for (Path held : java.util.List.of(out.resolve(".lock"), lock)) {
                Process other = lockHolder(held);
                try {
                    assertEquals("refused", firstLine(other), held.toString());
                } finally {
                    other.destroyForcibly().waitFor();
                }
            }
            return 7;
        }));

        // A busy tree refuses the run after it took the cluster: the cluster
        // must be free again.
        Process treeHolder = lockHolder(out.resolve(".lock"));
        try {
            assertEquals("holding", firstLine(treeHolder));
            assertThrows(IllegalStateException.class,
                    () -> Main.underLocks(inv, out, false, () -> 0));
            Process next = lockHolder(lock);
            try {
                assertEquals("holding", firstLine(next));
            } finally {
                next.destroyForcibly().waitFor();
            }
        } finally {
            treeHolder.destroyForcibly().waitFor();
        }
    }

    @Test
    void twoPathsToOneInventoryAreOneCluster(@TempDir Path dir) throws Exception {
        Path inv = Files.createDirectories(dir.resolve("deploy")).resolve("inventory.env");
        Files.writeString(inv, INVENTORY);
        Path link = Files.createSymbolicLink(dir.resolve("current.env"), inv);
        Process first = lockHolder(dir.resolve("deploy/inventory.env.lock"));
        try {
            assertEquals("holding", firstLine(first));
            assertThrows(IllegalStateException.class,
                    () -> Main.underLocks(link, dir.resolve("out"), false, () -> 0));
        } finally {
            first.destroyForcibly().waitFor();
        }
    }

    // ---- CR-11: remote-run never overwrites a finished run ----

    @Test
    void remoteRunRefusesARunDirectoryThatHoldsACompleteRun(@TempDir Path dir) throws Exception {
        // The run id defaults to r001 and the rate is not in the path: a
        // second remote-run at another rate replaced the first one's files.
        Path inv = dir.resolve("inventory.env");
        Files.writeString(inv, INVENTORY);
        Path run = Files.createDirectories(dir.resolve("out/etcd/baseline/size3/r001"));
        Files.writeString(run.resolve("manifest.json"), "{\n  \"status\": \"complete\"\n}");
        String[] args = {"--system", "etcd", "--size", "3", "--rate", "600",
                "--inventory", inv.toString(), "--out", dir.resolve("out").toString()};
        var e = assertThrows(IllegalStateException.class, () -> Main.remoteRun(Main.parse(args)));
        assertTrue(e.getMessage().contains(run.toString()) && e.getMessage().contains("--run"),
                e.getMessage());

        assertFalse(Files.exists(dir.resolve("failed-attempts")), "a complete run stays");

        // A failed run may be repeated: this one gets past the check, to the
        // provider (1 node in the inventory, size 3). CR-28: the failed run's
        // files are not left beside the new ones.
        Files.writeString(run.resolve("manifest.json"), "{\n  \"status\": \"failed\"\n}");
        Files.createDirectories(run.resolve("metrics"));
        Files.writeString(run.resolve("metrics/up.csv"), "attempt 1");
        var past = assertThrows(IllegalArgumentException.class,
                () -> Main.remoteRun(Main.parse(args)));
        assertFalse(past.getMessage().contains("--run"), past.getMessage());
        assertFalse(Files.exists(run), "the repeat starts from nothing");
        assertEquals("attempt 1", Files.readString(dir.resolve(
                "failed-attempts/out/etcd-baseline-size3-r001-1/metrics/up.csv")));
    }

    // ---- CR-12: --simulation runs what was typed or nothing ----

    @Test
    void aSimulationRefusesTheFlagsItWouldDrop(@TempDir Path dir) throws Exception {
        Path inv = dir.resolve("inventory.env");
        Files.writeString(inv, INVENTORY);
        String[][] dropped = {   // flag, value, simulation
                {"--scenarios", "slow_node", "standard"},
                {"--conflicts", "0.5", "conflict-sweep"},
                {"--reps", "5", "failover"},
                {"--rates", "1000,2000", "failover"},   // it runs one rate
                {"--size", "5", "conflict-sweep"},      // it runs n = 3
        };
        for (String[] d : dropped) {
            var e = assertThrows(IllegalArgumentException.class, () -> campaignRun(
                    "--system", "epaxos", "--simulation", d[2], d[0], d[1], "--dry-run",
                    "--inventory", inv.toString()), String.join(" ", d));
            assertTrue(e.getMessage().contains(d[0]) && e.getMessage().contains(d[2]),
                    e.getMessage());
        }
        String[][] kept = {
                {"--rates", "1000,2000", "standard"}, {"--size", "5", "standard"},
                {"--rates", "1000", "failover"}, {"--size", "5", "failover"},
                {"--rates", "1000,2000", "conflict-sweep"}, {"--size", "3", "conflict-sweep"},
        };
        for (String[] k : kept) {
            assertEquals(0, campaignRun("--system", "epaxos", "--simulation", k[2], k[0], k[1],
                    "--dry-run", "--inventory", inv.toString()), String.join(" ", k));
        }
    }

    @Test
    void aPlanRefusesTheBlockFlags(@TempDir Path dir) throws Exception {
        Path inv = dir.resolve("inventory.env");
        Files.writeString(inv, INVENTORY);
        Path plan = dir.resolve("plan.tsv");
        Files.writeString(plan, PLAN);
        var e = assertThrows(IllegalArgumentException.class, () -> campaignRun("--plan",
                plan.toString(), "--system", "etcd", "--inventory", inv.toString()));
        assertTrue(e.getMessage().contains("--system") && e.getMessage().contains("--plan"),
                e.getMessage());
    }

    /** remote-run etcd n=3 baseline --run {@code run} into {@code out}; it must be refused. */
    private static String refusedRemoteRun(Path dir, Path out, String run) throws Exception {
        Path inv = dir.resolve("inventory.env");
        Files.writeString(inv, INVENTORY);
        String[] args = {"--system", "etcd", "--size", "3", "--inventory", inv.toString(),
                "--out", out.toString(), "--run", run};
        return String.valueOf(assertThrows(Exception.class,
                () -> Main.remoteRun(Main.parse(args))).getMessage());
    }

    @Test
    void aRemoteRunNamedLikeACellNeverMovesTheRunsInsideIt(@TempDir Path dir) throws Exception {
        // review CR-D S1: a conflict cell's runs lie in size3/c10/<run>. A
        // remote-run --run c10 has that folder as its own run directory.
        Path out = dir.resolve("results");
        Path run = Files.createDirectories(out.resolve("etcd/baseline/size3/c10/r001"));
        Files.writeString(run.resolve("manifest.json"), "{\"status\": \"complete\"}");
        String refusal = refusedRemoteRun(dir, out, "c10");
        assertTrue(Files.exists(run.resolve("manifest.json")), "the cell's run was moved");
        assertTrue(refusal.contains("other runs"), refusal);
    }

    @Test
    void aRemoteRunNeverWritesIntoAPlansTree(@TempDir Path dir) throws Exception {
        // review CR-D S2: its run could stand in for a row whose two attempts
        // are spent (D41), at another rate than the plan's.
        Path out = Files.createDirectories(dir.resolve("results"));
        Files.writeString(out.resolve("plan.tsv"), PLAN);
        Path failed = Files.createDirectories(out.resolve("etcd/baseline/size3/a-b1"));
        String refusal = refusedRemoteRun(dir, out, "a-b1");
        assertTrue(Files.exists(failed), "the row's failed attempt was moved");
        assertTrue(refusal.contains("plan.tsv"), refusal);
    }
}
