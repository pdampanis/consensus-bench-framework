package gr.thesis.bench;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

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
}
