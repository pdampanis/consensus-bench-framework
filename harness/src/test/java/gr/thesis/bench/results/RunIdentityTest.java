package gr.thesis.bench.results;

import gr.thesis.bench.core.Scenario;
import gr.thesis.bench.core.SystemUnderTest;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 1.7: plan run_ids carry their variant and block (etcd-n3-r75-nofsync-b3),
 * and two variants of one cell need two directories. The run_id is still a
 * path segment and an unescaped JSON value, so the check stays closed:
 * lowercase letters, digits and inner hyphens only.
 */
class RunIdentityTest {

    private static CsvResultsWriter.RunIdentity id(String runId) {
        return new CsvResultsWriter.RunIdentity(SystemUnderTest.ETCD, Scenario.BASELINE,
                3, 0.0, runId);
    }

    @Test
    void aPlanRunIdWithInnerHyphensIsAccepted() {
        assertEquals("etcd-n3-r75-nofsync-b3", id("etcd-n3-r75-nofsync-b3").runId());
        assertEquals("rate300r01", id("rate300r01").runId());
    }

    @Test
    void anythingElseIsRefused() {
        for (String bad : new String[]{"-b3", "b3-", "etcd--b3", "Etcd-b3", "etcd_b3",
                "etcd b3", "etcd\"b3", "etcd/b3", ""}) {
            assertThrows(IllegalArgumentException.class, () -> id(bad), bad);
        }
    }

    @Test
    void aVariantGetsItsOwnPathSegmentAndTheDefaultDoesNot() {
        Path root = Path.of("results");
        var plain = new CsvResultsWriter.RunIdentity(SystemUnderTest.ETCD, Scenario.BASELINE,
                3, 0.0, 0, "etcd-n3-r75-b1", null);
        var nofsync = new CsvResultsWriter.RunIdentity(SystemUnderTest.ETCD, Scenario.BASELINE,
                3, 0.0, 0, "etcd-n3-r75-nofsync-b1", "no-fsync-round_robin");

        assertEquals(Path.of("results/etcd/baseline/size3/etcd-n3-r75-b1"), plain.dir(root));
        assertEquals(Path.of("results/etcd/baseline/size3/no-fsync-round_robin/etcd-n3-r75-nofsync-b1"),
                nofsync.dir(root));
    }

    @Test
    void aVariantSegmentIsAClosedPathSegment() {
        for (String bad : new String[]{"", "../x", "No-fsync", "a/b", "fsync leader"}) {
            assertThrows(IllegalArgumentException.class, () -> new CsvResultsWriter.RunIdentity(
                    SystemUnderTest.ETCD, Scenario.BASELINE, 3, 0.0, 0, "r1", bad), bad);
        }
    }

    @Test
    void theConfigHashTellsVariantsApartAndTheDefaultKeepsItsHash() {
        // Q2: two variants of one cell are two experiments, so two hashes.
        var cfg = new gr.thesis.bench.core.WorkloadEngine.Config(180, 60, 7500, 400, 1024, 0.0);
        String image = "quay.io/coreos/etcd@sha256:x";
        java.util.function.Function<String, String> hash = variant -> CsvResultsWriter
                .configHash(new CsvResultsWriter.RunIdentity(SystemUnderTest.ETCD,
                        Scenario.BASELINE, 3, 0.0, 0, "r1", variant), cfg, image);

        assertEquals(3, java.util.stream.Stream.of(null, "no-fsync-round_robin", "fsync-leader")
                .map(hash).distinct().count());
        // The default run keeps the hash it had before variants existed:
        // sha256("ETCD|BASELINE|3|0.0|0|180|60|7500|400|1024|<image>")[:12].
        assertEquals("04c0c8452a91", hash.apply(null));
    }
}
