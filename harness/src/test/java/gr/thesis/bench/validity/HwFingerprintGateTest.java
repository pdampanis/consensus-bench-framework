package gr.thesis.bench.validity;

import com.fasterxml.jackson.databind.ObjectMapper;
import gr.thesis.bench.validity.ValidityChecker.GateResult;
import gr.thesis.bench.validity.ValidityChecker.State;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate 12 (PLAN 1.9): a run's nodes must be the hardware that the apply-time
 * record (scripts/node_facts.sh) describes. FAIL on any difference; NA where
 * no record can exist (Compose). Until State.NA exists (1.4), NA is a SKIP
 * whose detail starts with "NA:".
 */
class HwFingerprintGateTest {

    private static GateResult gate(String environment, String run, String record)
            throws Exception {
        return ValidityChecker.gateHwFingerprint(new ObjectMapper().readTree(
                "{\"environment\": \"" + environment + "\", \"hw_fingerprint\": " + run
                        + ", \"hw_fingerprint_record\": " + record + "}"));
    }

    @Test
    void matchingNodesPass() throws Exception {
        var g = gate("hetzner", "{\"1\": \"fd11a3b150df\", \"2\": \"fd11a3b150df\"}",
                "{\"1\": \"fd11a3b150df\", \"2\": \"fd11a3b150df\"}");
        assertEquals("hw_fingerprint", g.gate());
        assertEquals(State.PASS, g.state(), g.detail());
    }

    @Test
    void aMismatchedNodeFailsAndIsNamed() throws Exception {
        var g = gate("hetzner", "{\"1\": \"fd11a3b150df\", \"2\": \"0123456789ab\"}",
                "{\"1\": \"fd11a3b150df\", \"2\": \"fd11a3b150df\"}");
        assertEquals(State.FAIL, g.state());
        assertTrue(g.detail().contains("node 2"), g.detail());
    }

    @Test
    void aNodeThatWasNotReadOrNotRecordedFails() throws Exception {
        assertEquals(State.FAIL, gate("hetzner", "{\"1\": null}",
                "{\"1\": \"fd11a3b150df\"}").state());
        assertEquals(State.FAIL, gate("hetzner", "{\"1\": \"fd11a3b150df\"}",
                "{\"1\": null}").state());
    }

    @Test
    void noRecordOnComposeIsNa() throws Exception {
        var g = gate("compose", "{\"1\": \"fd11a3b150df\"}", "null");
        assertEquals(State.SKIP, g.state());
        assertTrue(g.detail().startsWith("NA:"), g.detail());
    }

    @Test
    void noRecordOnHetznerFails() throws Exception {
        // node_facts.sh runs once per apply; a Hetzner run without its record
        // cannot show which hardware it ran on.
        assertEquals(State.FAIL, gate("hetzner", "{\"1\": \"fd11a3b150df\"}", "null").state());
    }

    @Test
    void aManifestWithoutFingerprintsIsNa() throws Exception {
        // Older runs and HotStuff (not measured, D19) carry no fingerprint.
        var g = ValidityChecker.gateHwFingerprint(new ObjectMapper().readTree(
                "{\"environment\": \"hetzner\"}"));
        assertEquals(State.SKIP, g.state());
        assertTrue(g.detail().startsWith("NA:"), g.detail());
    }

    @Test
    void anUnreadableRecordFailsAndSaysWhyOnAnyEnvironment() throws Exception {
        // Q5: a record exists but cannot be read; NA would hide it.
        for (String env : java.util.List.of("hetzner", "compose")) {
            var g = ValidityChecker.gateHwFingerprint(new ObjectMapper().readTree(
                    "{\"environment\": \"" + env + "\", \"hw_fingerprint\": {\"1\":"
                            + " \"fd11a3b150df\"}, \"hw_fingerprint_record\": null,"
                            + " \"hw_fingerprint_record_error\": \"x/node_facts.tsv: needs"
                            + " the columns node, server_type and hw_fingerprint\"}"));
            assertEquals(State.FAIL, g.state(), env);
            assertTrue(g.detail().contains("x/node_facts.tsv: needs the columns"), g.detail());
        }
    }
}
