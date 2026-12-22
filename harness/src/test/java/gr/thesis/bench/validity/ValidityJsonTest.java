package gr.thesis.bench.validity;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CR-25: validity.json is valid JSON whatever text a gate quotes. A row of
 * node_facts.tsv carries its tabs into the hw_fingerprint detail; a raw tab
 * made the file unreadable and hid why the run was rejected.
 */
class ValidityJsonTest {

    @Test
    void aGateDetailSurvivesTheRoundTripThroughARealParser(@TempDir Path dir) throws Exception {
        var text = new StringBuilder("node_facts.tsv: \"1\tcpx32\" C:\\x ≥ ");
        for (char c = 0; c < 0x20; c++) text.append(c);
        var json = new ObjectMapper();
        var manifest = json.createObjectNode().put("system", "etcd")
                .put("hw_fingerprint_record_error", text.toString());
        Files.writeString(dir.resolve("manifest.json"), json.writeValueAsString(manifest));

        ValidityChecker.check(dir);

        var report = json.readTree(Files.readString(dir.resolve("validity.json")));
        for (var gate : report.path("gates")) {
            if (gate.path("gate").asText().equals("hw_fingerprint")) {
                assertEquals("the apply-time record cannot be read: " + text,
                        gate.path("detail").asText());
                return;
            }
        }
        throw new AssertionError("no hw_fingerprint gate in " + report);
    }
}
