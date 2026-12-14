package gr.thesis.bench.campaign;

import com.fasterxml.jackson.databind.ObjectMapper;
import gr.thesis.bench.topology.ClusterProvider.NodeHandle;
import gr.thesis.bench.topology.SshExecutor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 1.9: every run fingerprints its nodes, the same way scripts/node_facts.sh
 * did at apply time, so gate 12 can compare the two.
 */
class HwFingerprintTest {

    static final String FACTS = "AMD EPYC Processor|2|7937|6.8.0-51-generic";
    static final String HEADER = "node\tip\tserver_type\tcpu_model\tvcpus\tram_mib\tkernel"
            + "\thw_fingerprint\tfsync_p50_us\tfsync_p99_us\trtt_avg_ms\n";

    /** Answers the facts command per host; anything else is a test error. */
    static SshExecutor facts(Map<String, String> byHost) {
        return new SshExecutor() {
            @Override public ExecResult exec(String host, int port, String command) {
                assertEquals(HwFingerprint.FACTS_COMMAND, command);
                String out = byHost.get(host);
                return out == null ? new ExecResult(255, "", "unreachable")
                        : new ExecResult(0, out + "\n", "");
            }
            @Override public void close() { }
        };
    }

    private static List<NodeHandle> nodes(int n) {
        return java.util.stream.IntStream.range(0, n)
                .mapToObj(i -> new NodeHandle(i, "thesis-etcd" + (i + 1), "10.0.0.1" + (i + 1),
                        "10.0.0.1" + (i + 1)))
                .toList();
    }

    @Test
    void theFingerprintIsTheOneTheShellScriptComputes() {
        // node_facts.sh --selftest pins the same value for the same input.
        assertEquals("fd11a3b150df", HwFingerprint.of("ccx13", FACTS));
    }

    @Test
    void theFactsCommandIsTheShellScriptsVerbatim() throws Exception {
        String script = Files.readString(Path.of("..", "scripts", "node_facts.sh"));
        assertTrue(script.contains("\nFACTS_CMD='" + HwFingerprint.FACTS_COMMAND + "'\n"),
                "scripts/node_facts.sh FACTS_CMD and HwFingerprint.FACTS_COMMAND differ");
    }

    @Test
    void eachRunNodeIsFingerprintedAgainstItsApplyTimeRecord(@TempDir Path dir)
            throws Exception {
        Path record = dir.resolve("node_facts.tsv");
        Files.writeString(record, HEADER
                + "1\t10.0.0.11\tccx13\tAMD EPYC Processor\t2\t7937\t6.8.0-51-generic"
                + "\tfd11a3b150df\t812\t2034\t1=-,2=0.4\n"
                + "2\t10.0.0.12\tccx13\tAMD EPYC Processor\t2\t7937\t6.8.0-51-generic"
                + "\tfd11a3b150df\t812\t2034\t1=0.4,2=-\n");
        // Node 2 now reports another CPU: its fingerprint must differ.
        var ssh = facts(Map.of("10.0.0.11", FACTS,
                "10.0.0.12", FACTS.replace("AMD EPYC Processor", "AMD EPYC-Milan Processor")));

        Map<String, String> f = HwFingerprint.manifestFields(ssh, nodes(2), record);

        assertEquals("{\"1\": \"fd11a3b150df\", \"2\": \""
                + HwFingerprint.of("ccx13", FACTS.replace("EPYC", "EPYC-Milan")) + "\"}",
                f.get("hw_fingerprint"));
        assertEquals("{\"1\": \"fd11a3b150df\", \"2\": \"fd11a3b150df\"}",
                f.get("hw_fingerprint_record"));
    }

    @Test
    void withoutARecordTheTypeIsUnknownAndTheRecordIsNull(@TempDir Path dir) throws Exception {
        Map<String, String> f = HwFingerprint.manifestFields(
                facts(Map.of("10.0.0.11", FACTS)), nodes(1), dir.resolve("node_facts.tsv"));
        assertEquals("{\"1\": \"" + HwFingerprint.of("unknown", FACTS) + "\"}",
                f.get("hw_fingerprint"));
        assertEquals("null", f.get("hw_fingerprint_record"));
    }

    @Test
    void aNodeThatCannotBeReadIsNullNotAGuess(@TempDir Path dir) throws Exception {
        Path record = dir.resolve("node_facts.tsv");
        Files.writeString(record, HEADER
                + "1\t10.0.0.11\tccx13\tAMD EPYC Processor\t2\t7937\t6.8.0-51-generic"
                + "\tfd11a3b150df\t812\t2034\t1=-\n");
        Map<String, String> f = HwFingerprint.manifestFields(facts(Map.of()), nodes(2), record);
        // Node 1 is unreachable; node 2 was never recorded.
        assertEquals("{\"1\": null, \"2\": null}", f.get("hw_fingerprint"));
        assertEquals("{\"1\": \"fd11a3b150df\", \"2\": null}", f.get("hw_fingerprint_record"));
    }

    @Test
    void aBrokenRecordIsNamedInTheManifestNotThrown(@TempDir Path dir) throws Exception {
        // Q5: the run's numbers are on disk when the record is read, so a
        // broken record becomes gate 12's FAIL, never an exception.
        Path record = dir.resolve("node_facts.tsv");
        var ssh = facts(Map.of("10.0.0.11", FACTS));
        String[][] broken = {
                {"node\tip\n1\t10.0.0.11\n", "hw_fingerprint"},              // columns missing
                {HEADER + "1\t10.0.0.11\tccx13\tcpu\t2\t7937\tk\tfd11\"}\t1\t2\t-\n",
                        "fd11\"}"},                                           // not 12 hex
                {HEADER + "1\t10.0.0.11\tccx13\n", "3 fields"},               // short row
                {HEADER + "one\t10.0.0.11\tccx13\tcpu\t2\t7937\tk\tfd11a3b150df\t1\t2\t-\n",
                        "\"one\""}};                                          // node not a number
        for (String[] b : broken) {
            Files.writeString(record, b[0]);
            Map<String, String> f = HwFingerprint.manifestFields(ssh, nodes(1), record);
            assertEquals("null", f.get("hw_fingerprint_record"), b[1]);
            // A JSON string: the recorded text may hold quotes.
            String error = new ObjectMapper().readTree(f.get("hw_fingerprint_record_error"))
                    .asText();
            assertTrue(error.contains("node_facts.tsv") && error.contains(b[1]), error);
            // The run's own hardware is still measured, under type "unknown".
            assertEquals("{\"1\": \"" + HwFingerprint.of("unknown", FACTS) + "\"}",
                    f.get("hw_fingerprint"));
        }
    }
}
