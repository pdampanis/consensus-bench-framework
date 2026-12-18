package gr.thesis.bench;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    @Test
    void aSecondCampaignRunOnOneTreeIsRefusedUntilTheFirstProcessIsGone(@TempDir Path dir)
            throws Exception {
        Path inv = dir.resolve("inventory.env");
        Files.writeString(inv, INVENTORY);
        Path plan = dir.resolve("plan.tsv");
        Files.writeString(plan, PLAN.replace("\tetcd\t1\t", "\tetcd\t3\t"));   // fails fast, no SSH
        Path out = dir.resolve("out");
        // Runner 1: another JVM that holds the tree as a live campaign-run does.
        Process first = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), TreeHolder.class.getName(),
                out.toString()).redirectErrorStream(true).start();
        try {
            var stdout = new java.io.BufferedReader(
                    new java.io.InputStreamReader(first.getInputStream()));
            assertEquals("holding " + out, stdout.readLine());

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
}
