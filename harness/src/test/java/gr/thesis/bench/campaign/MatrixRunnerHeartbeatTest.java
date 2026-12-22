package gr.thesis.bench.campaign;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a plan's heartbeat.json tells scripts/campaign_watchdog.sh: it alerts
 * on abort_reason, and collects the last block once, when cells_done reaches
 * cells_total.
 */
class MatrixRunnerHeartbeatTest {

    private static String row(String runId, int block, int position) {
        return runId + "\t42\t" + block + "\t" + position + "\tE1\tetcd\t3\tbaseline\t75\t7500"
                + "\t0.0\tfsync\tround_robin\t400\t60\t180\t-\t-\n";
    }

    private static String step(long rate, int position) {
        return "etcd-n3-step-r" + rate + "\t0\t1\t" + position + "\tSTEP\tetcd\t3\tbaseline\t100\t"
                + rate + "\t0.0\tfsync\tround_robin\t" + rate * 6 + "\t2\t6\t-\t-\n";
    }

    private static List<Plan.Row> plan(Path dir, String... rows) throws Exception {
        return Plan.parse(Files.writeString(dir.resolve("plan.tsv"),
                PlanTest.HEADER + String.join("", rows)));
    }

    private static MatrixRunner.Summary runPlan(List<Plan.Row> rows, Path out,
                                                MatrixRunner.CellRunner runner) {
        return MatrixRunner.runPlan(rows, runner, false, out, Path.of("inv"), "root");
    }

    private static void writeManifest(RemoteRunner.Spec spec, String json) throws Exception {
        Path dir = spec.identity().dir(spec.out());
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), json);
    }

    private static void writeComplete(RemoteRunner.Spec spec) throws Exception {
        writeManifest(spec, "{\n  \"status\": \"complete\"\n}");
        Files.writeString(spec.identity().dir(spec.out()).resolve("validity.json"), "{}");
    }

    private static JsonNode heartbeat(Path out) throws Exception {
        return new ObjectMapper().readTree(out.resolve("heartbeat.json").toFile());
    }

    // ---- CR-22: every abort reaches the heartbeat ----

    @Test
    void anUnreadableJournalIsAnAbortInTheHeartbeat(@TempDir Path tmp) throws Exception {
        var rows = plan(tmp, row("a-b1", 1, 1), row("b-b1", 1, 2));
        Path out = tmp.resolve("out");
        runPlan(rows, out, MatrixRunnerHeartbeatTest::writeComplete);
        Files.write(out.resolve("journal.jsonl"), new byte[] {(byte) 0xC3});   // a cut character

        assertTrue(runPlan(rows, out, MatrixRunnerHeartbeatTest::writeComplete).aborted());

        JsonNode hb = heartbeat(out);
        assertTrue(hb.get("abort_reason").asText().contains("journal.jsonl"), hb.toString());
        assertEquals(0, hb.get("cells_done").asInt(), "this launch reached no row");
        assertEquals(2, hb.get("cells_total").asInt());
    }

    @Test
    void anUnreadableStepLadderIsAnAbortInTheHeartbeat(@TempDir Path tmp) throws Exception {
        var rows = plan(tmp, step(100, 1), step(200, 2), step(300, 3));
        Path out = tmp.resolve("out");
        // Steps 1 and 2 leave a manifest that is not JSON, so step 3's stop rule throws.
        assertTrue(runPlan(rows, out, spec -> writeManifest(spec, "{\"status\": ")).aborted());

        JsonNode hb = heartbeat(out);
        assertTrue(hb.get("abort_reason").asText().contains("step ladder state"), hb.toString());
        assertEquals(2, hb.get("cells_done").asInt(), "step 3 did not run");
    }

    // ---- CR-23: cells_done reaches cells_total only when nothing is left to run ----

    private static int done(Path out) throws Exception {
        return heartbeat(out).get("cells_done").asInt();
    }

    @Test
    void aRowWhoseRetryIsPendingIsNotDone(@TempDir Path tmp) throws Exception {
        var rows = plan(tmp, row("a-b1", 1, 1), row("b-b2", 2, 1), row("c-b2", 2, 2));
        Path out = tmp.resolve("out");
        List<String> seen = new ArrayList<>();   // run_id:cells_done as its attempt starts
        runPlan(rows, out, spec -> {
            seen.add(spec.runId() + ":" + (Files.exists(out.resolve("heartbeat.json")) ? done(out) : 0));
            if (seen.size() == 2) {
                throw new IllegalStateException("b fails once");
            }
            if (seen.size() != 3) {   // c leaves no manifest the first time
                writeComplete(spec);
            }
        });
        assertEquals(List.of("a-b1:0", "b-b2:1", "c-b2:1", "b-b2:1", "c-b2:2"), seen);
        assertEquals(3, done(out));
    }

    @Test
    void aRowWhoseRetryFailedTooIsDone(@TempDir Path tmp) throws Exception {
        var rows = plan(tmp, row("a-b1", 1, 1));
        Path out = tmp.resolve("out");
        runPlan(rows, out, spec -> { });   // two attempts, no manifest
        assertEquals(1, done(out), "its budget is spent: nothing is left to run");

        runPlan(rows, out, spec -> { throw new AssertionError("must not run"); });
        assertEquals(1, done(out), "a resume skips it");
    }

    @Test
    void aResumeCountsTheRetryOnlyAfterItRan(@TempDir Path tmp) throws Exception {
        var rows = plan(tmp, row("a-b1", 1, 1), row("b-b1", 1, 2));
        Path out = tmp.resolve("out");
        assertThrows(Error.class, () -> runPlan(rows, out, spec -> {
            if (spec.runId().equals("b-b1")) {
                throw new Error("loadgen JVM killed (simulated)");
            }
            writeComplete(spec);
        }));
        int[] before = {-1};
        runPlan(rows, out, spec -> {   // b-b1's second and last attempt
            before[0] = done(out);
        });
        assertEquals(1, before[0]);
        assertEquals(2, done(out));
    }

    @Test
    void aStepThatFailedIsDone(@TempDir Path tmp) throws Exception {
        var rows = plan(tmp, step(100, 1));
        Path out = tmp.resolve("out");
        runPlan(rows, out, spec -> { throw new IllegalStateException("the step threw"); });
        assertEquals(1, done(out), "a step is never retried");
    }

    @Test
    void anAbortLeavesThePendingRetriesOpen(@TempDir Path tmp) throws Exception {
        var rows = plan(tmp, row("a-b1", 1, 1), row("b-b1", 1, 2), row("c-b1", 1, 3));
        Path out = tmp.resolve("out");
        assertTrue(runPlan(rows, out, spec -> { throw new IllegalStateException("systemic"); })
                .aborted());
        assertEquals(0, done(out), "3 failures stop the plan: every row still has its retry");
    }

    @Test
    void aRowWhoseStartCannotBeJournaledIsNotDone(@TempDir Path tmp) throws Exception {
        var rows = plan(tmp, row("a-b1", 1, 1), row("b-b1", 1, 2));
        Path out = tmp.resolve("out");
        assertTrue(runPlan(rows, out, spec -> {
            writeComplete(spec);
            Files.delete(out.resolve("journal.jsonl"));
            Files.createDirectory(out.resolve("journal.jsonl"));   // no line can be written now
        }).aborted());
        assertEquals(1, done(out), "b-b1 was not attempted");
    }
}
