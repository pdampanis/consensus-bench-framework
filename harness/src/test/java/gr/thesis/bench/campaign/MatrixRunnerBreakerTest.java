package gr.thesis.bench.campaign;

import gr.thesis.bench.core.Scenario;
import gr.thesis.bench.core.SystemUnderTest;
import gr.thesis.bench.results.CsvResultsWriter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * N-7: the block's failure ceiling. A systemic fault (a broken SSH key, a
 * full disk, a missing image) fails EVERY cell, and without a ceiling the
 * block keeps cycling clusters all night, billing and producing nothing.
 * The block stops after 3 consecutive failures, or when more than 25 % of
 * at least 8 attempted cells failed; heartbeat.json is written after every
 * cell, and the process exits with code 2.
 */
class MatrixRunnerBreakerTest {

    /** One scenario, one rate: the block has exactly {@code reps} cells. */
    private static MatrixRunner.Block block(Path out, int reps) {
        return MatrixRunner.block(SystemUnderTest.ETCD, 3, List.of(Scenario.BASELINE),
                List.of(300L), List.of(0.0), reps, 42, out, Path.of("inv"), "root");
    }

    /** Fails on the listed attempt numbers (1-based; resume-skipped cells
     *  are not attempts and do not advance the count). */
    private static MatrixRunner.CellRunner failingOn(Set<Integer> attempts) {
        int[] n = {0};
        return spec -> {
            n[0]++;
            if (attempts.contains(n[0])) {
                throw new IllegalStateException("simulated failure at attempt " + n[0]);
            }
        };
    }

    private static JsonNode heartbeat(Path out) throws Exception {
        return new ObjectMapper().readTree(out.resolve("heartbeat.json").toFile());
    }

    @Test
    void theTwoCeilingsAtTheirBoundaries() {
        assertNull(MatrixRunner.breakerReason(2, 2, 2), "2 in a row is not yet systemic");
        assertNotNull(MatrixRunner.breakerReason(3, 3, 3));
        assertNull(MatrixRunner.breakerReason(0, 3, 7), "below 8 attempts the ratio does not apply");
        assertNull(MatrixRunner.breakerReason(0, 2, 8), "2 of 8 is exactly 25 %, not more");
        assertNotNull(MatrixRunner.breakerReason(0, 3, 8));
        assertNull(MatrixRunner.breakerReason(0, 5, 20));
        assertNotNull(MatrixRunner.breakerReason(0, 6, 20));
    }

    @Test
    void threeConsecutiveFailuresStopTheBlockWithExitCodeTwo(@TempDir Path out) throws Exception {
        MatrixRunner.Summary s = MatrixRunner.run(block(out, 8), spec -> {
            throw new IllegalStateException("ssh: \"auth\" failed");
        }, false);

        assertTrue(s.aborted());
        assertEquals(3, s.failed(), "the 4th cell must not be attempted");
        assertEquals(0, s.ran());
        assertEquals(2, s.exitCode());
        // The journal and the cell grades survive the abort: grade what exists.
        assertEquals(3, Files.readAllLines(out.resolve("journal.jsonl")).size());
        assertTrue(Files.exists(out.resolve("etcd/grades.csv")));

        JsonNode hb = heartbeat(out);
        assertEquals(3, hb.get("consecutive_failures").asInt());
        assertTrue(hb.get("abort_reason").asText().contains("3 consecutive"), hb.toString());
        assertTrue(hb.get("last_error").asText().contains("\"auth\""), hb.toString());
    }

    @Test
    void twoInARowDoNotStopTheBlockAndASuccessResetsTheStreak(@TempDir Path out)
            throws Exception {
        // F F P F F P: 4 of 6 failed, but never 3 in a row, and 6 attempts
        // are too few for the ratio ceiling.
        MatrixRunner.Summary s = MatrixRunner.run(block(out, 6),
                failingOn(Set.of(1, 2, 4, 5)), false);

        assertFalse(s.aborted());
        assertEquals(4, s.failed());
        assertEquals(2, s.ran());
        assertEquals(0, s.exitCode());
    }

    @Test
    void moreThanAQuarterOfEightAttemptsStopsTheBlockWithoutAStreak(@TempDir Path out)
            throws Exception {
        // Failures at attempts 1, 4 and 7 of 12: at attempt 8, 3 of 8 = 37.5 %.
        MatrixRunner.Summary s = MatrixRunner.run(block(out, 12),
                failingOn(Set.of(1, 4, 7)), false);

        assertTrue(s.aborted());
        assertEquals(8, s.ran() + s.failed(), "the block stops at the 8th attempt");
        assertEquals(3, s.failed());
        assertEquals(2, s.exitCode());
        assertTrue(heartbeat(out).get("abort_reason").asText().contains("3 of 8"),
                heartbeat(out).toString());
    }

    @Test
    void resumeSkippedCellsAreNotAttempts(@TempDir Path out) throws Exception {
        MatrixRunner.Block b = block(out, 12);
        for (RemoteRunner.Spec done : MatrixRunner.specs(b).subList(0, 4)) {
            Path dir = new CsvResultsWriter.RunIdentity(done.system(), done.scenario(),
                    done.clusterSize(), done.conflictRatio(), done.runId()).dir(out);
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("manifest.json"), "{\n  \"status\": \"complete\"\n}");
            Files.writeString(dir.resolve("validity.json"), "{}");
        }

        // 3 of the 8 ATTEMPTED cells fail: 37.5 %. Counting the 4 skipped
        // cells as attempts would make it 3 of 12 = 25 % and hide the trip.
        MatrixRunner.Summary s = MatrixRunner.run(b, failingOn(Set.of(1, 5, 8)), false);

        assertEquals(4, s.skipped());
        assertEquals(3, s.failed());
        assertTrue(s.aborted());
        assertEquals(4, heartbeat(out).get("skipped").asInt());
    }

    @Test
    void aHeartbeatIsWrittenAfterEveryRun(@TempDir Path out) throws Exception {
        List<String> seenBeforeEachCell = new ArrayList<>();
        MatrixRunner.run(block(out, 4), spec -> seenBeforeEachCell.add(
                Files.exists(out.resolve("heartbeat.json"))
                        ? heartbeat(out).get("cells_done").asText() : "none"), false);

        assertEquals(List.of("none", "1", "2", "3"), seenBeforeEachCell);
        JsonNode last = heartbeat(out);
        assertEquals(4, last.get("cells_done").asInt());
        assertEquals(4, last.get("cells_total").asInt());
        assertEquals("etcd", last.get("system").asText());
        assertEquals(3, last.get("cluster_size").asInt());
        assertTrue(last.get("abort_reason").isNull(), last.toString());
    }

    @Test
    void controlCharactersInACauseKeepEveryLogLineValidJson(@TempDir Path out) throws Exception {
        // JSON forbids raw characters below U+0020 inside a string; a tab or
        // a NUL in an exception message must not make a line unreadable.
        MatrixRunner.run(block(out, 1), spec -> {
            throw new IllegalStateException("tab\there, nul\u0000, bell\u0007, newline\nend");
        }, false);

        ObjectMapper mapper = new ObjectMapper();
        for (String file : List.of("journal.jsonl", "campaign-log.jsonl")) {
            for (String line : Files.readAllLines(out.resolve(file))) {
                mapper.readTree(line);
            }
        }
        assertTrue(heartbeat(out).get("last_error").asText().contains("tab\there"));
    }

    @Test
    void aGradingFailureAfterAnAbortKeepsExitCodeTwo(@TempDir Path out) throws Exception {
        // Grading is a judgement, not data: if grades.csv cannot be written
        // (a directory sits where the file goes), the abort and its exit
        // code must survive.
        Files.createDirectories(out.resolve("etcd/grades.csv"));
        MatrixRunner.Summary s = MatrixRunner.run(block(out, 8), spec -> {
            throw new IllegalStateException("systemic");
        }, false);

        assertTrue(s.aborted());
        assertEquals(2, s.exitCode());
    }
}
