package gr.thesis.bench.campaign;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import gr.thesis.bench.core.Scenario;
import gr.thesis.bench.core.SystemUnderTest;
import gr.thesis.bench.validity.ValidityChecker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CR-16 — the validity gates on the run directory that
 * RemoteRunner.writeHotStuffResults really writes, not on an etcd-style
 * manifest with the system name changed.
 */
class HotStuffValidityTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static Path hotStuffRun(Path out) throws Exception {
        var spec = new RemoteRunner.Spec(SystemUnderTest.HOTSTUFF, Scenario.BASELINE, 4,
                350, 6, 2, 64, 1024, 0.0, 3, 0, 0, out, "r001",
                Path.of("deploy/inventory.env"), "root");
        RemoteRunner.writeHotStuffResults(spec, "SUMMARY", 0, Instant.EPOCH,
                Instant.EPOCH.plusSeconds(6), "compose");
        return spec.identity().dir(out);
    }

    @Test
    void aGoodHotStuffRunIsValidAndEveryGateItSkipsSaysWhy(@TempDir Path out) throws Exception {
        JsonNode v = JSON.readTree(hotStuffRun(out).resolve("validity.json").toFile());
        Map<String, String> states = new TreeMap<>();
        for (JsonNode g : v.path("gates")) {
            states.put(g.path("gate").asText(), g.path("state").asText());
            if (g.path("gate").asText().equals("baseline_error_rate")) {
                assertTrue(g.path("detail").asText().contains("summary.txt"), g.toString());
            }
        }
        assertEquals(new TreeMap<>(Map.ofEntries(
                Map.entry("rate_adherence", "SKIP"), Map.entry("baseline_error_rate", "SKIP"),
                Map.entry("window_headroom", "SKIP"), Map.entry("convergence", "SKIP"),
                Map.entry("loadgen_cpu", "SKIP"), Map.entry("loadgen_steal", "SKIP"),
                Map.entry("node_cpu_steal", "SKIP"), Map.entry("container_restarts", "SKIP"),
                Map.entry("clock_discipline", "SKIP"), Map.entry("fault_ground_truth", "NA"),
                Map.entry("event_log", "NA"), Map.entry("hw_fingerprint", "NA"),
                Map.entry("durability", "NA"))), states);
        assertTrue(v.path("valid").asBoolean(), v.toString());
    }

    @Test
    void aDriverSystemWithTheSameManifestStillFails(@TempDir Path out) throws Exception {
        Path dir = hotStuffRun(out);
        Path manifest = dir.resolve("manifest.json");
        Files.writeString(manifest, Files.readString(manifest)
                .replace("\"system\": \"hotstuff\"", "\"system\": \"etcd\""));
        assertTrue(ValidityChecker.check(dir).gates().stream()
                .anyMatch(g -> g.gate().equals("baseline_error_rate")
                        && g.state() == ValidityChecker.State.FAIL));
    }
}
