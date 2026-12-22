package gr.thesis.bench.campaign;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
    }
}
