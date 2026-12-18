package gr.thesis.bench.campaign;

import gr.thesis.bench.core.SystemUnderTest;
import gr.thesis.bench.topology.ClusterProvider.NodeHandle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * G3 (PLAN 5.4): oracle-run starts the cluster with the campaign's own
 * provider, runs one native benchmark command against it on the loadgen,
 * and stops the cluster. The SSH half is the provider's (golden-tested);
 * these tests pin the rest: what the command is told about the cluster, how
 * its output and exit code come back, and what is refused before anything
 * starts.
 */
class OracleRunnerTest {

    @Test
    void theCommandIsToldTheClusterAsTheProviderStartedIt() {
        var nodes = List.of(new NodeHandle(0, "thesis-etcd-1", "10.0.0.11", "10.0.0.11"),
                new NodeHandle(1, "thesis-etcd-2", "10.0.0.12", "10.0.0.12"),
                new NodeHandle(2, "thesis-etcd-3", "10.0.0.13", "10.0.0.13"));
        Map<String, String> env = OracleRunner.environment(
                List.of("http://10.0.0.11:2379", "http://10.0.0.12:2379", "http://10.0.0.13:2379"),
                nodes, Path.of("/root/.ssh/hetzner_thesis"), "root");
        assertEquals("http://10.0.0.11:2379,http://10.0.0.12:2379,http://10.0.0.13:2379",
                env.get("ENDPOINTS"));
        assertEquals("10.0.0.11:2379,10.0.0.12:2379,10.0.0.13:2379", env.get("HOSTPORTS"),
                "etcd's benchmark takes host:port, without the scheme");
        assertEquals("10.0.0.11,10.0.0.12,10.0.0.13", env.get("NODES"));
        assertEquals("/root/.ssh/hetzner_thesis", env.get("SSH_KEY"));
        assertEquals("root", env.get("SSH_USER"));
    }

    @Test
    void theCommandsOutputGoesToTheFileAndItsExitCodeComesBack(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("g3/native-etcd.txt");
        int rc = OracleRunner.runCommand("echo \"e=$ENDPOINTS\"; echo to-stderr >&2; exit 3",
                Map.of("ENDPOINTS", "x"), out, Duration.ofSeconds(30));
        assertEquals(3, rc);
        String text = Files.readString(out);
        assertTrue(text.contains("e=x"), text);
        assertTrue(text.contains("to-stderr"), "stderr is kept too: " + text);
    }

    @Test
    void aCommandThatOutlivesItsTimeoutIsKilledAndFails(@TempDir Path dir) {
        long t0 = System.nanoTime();
        assertThrows(IllegalStateException.class, () -> OracleRunner.runCommand("sleep 30",
                Map.of(), dir.resolve("out.txt"), Duration.ofSeconds(1)));
        assertTrue(System.nanoTime() - t0 < 15_000_000_000L,
                "the timeout bounds billed time: the command must not run to its end");
    }

    @Test
    void aTimeoutAlsoKillsAChildThatLeftTheShellsTree(@TempDir Path dir) throws Exception {
        // Review B-R8 M1: `(sleep 30 &)` double-forks, so the sleep is no longer
        // a descendant of the shell (as a daemonized child is not). It stays in
        // the shell's process group: the timeout must kill the whole group.
        Path pidFile = dir.resolve("orphan.pid");
        assertThrows(IllegalStateException.class, () -> OracleRunner.runCommand(
                "(sleep 30 & echo $! > " + pidFile + "); sleep 60",
                Map.of(), dir.resolve("out.txt"), Duration.ofSeconds(1)));
        long pid = Long.parseLong(Files.readString(pidFile).trim());
        var orphan = ProcessHandle.of(pid);
        try {
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (orphan.map(ProcessHandle::isAlive).orElse(false) && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertTrue(orphan.map(h -> !h.isAlive()).orElse(true),
                    "the escaped child " + pid + " outlived the timeout");
        } finally {
            orphan.ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    @Test
    void refusesWhatTheOraclesImageCannotMeasureBeforeAnythingStarts() {
        Path inv = Path.of("deploy/inventory.env");
        Path out = Path.of("g3/out.txt");
        Duration t = Duration.ofMinutes(10);
        // The oracles image holds etcd's benchmark and Paxi's client only.
        assertThrows(IllegalArgumentException.class, () -> new OracleRunner.Spec(
                SystemUnderTest.TENDERMINT, 4, inv, "root", "true", out, t));
        assertThrows(IllegalArgumentException.class, () -> new OracleRunner.Spec(
                SystemUnderTest.ETCD, 3, inv, "root", "  ", out, t), "a blank command");
        assertThrows(IllegalArgumentException.class, () -> new OracleRunner.Spec(
                SystemUnderTest.ETCD, 0, inv, "root", "true", out, t), "no nodes");
        assertThrows(IllegalArgumentException.class, () -> new OracleRunner.Spec(
                SystemUnderTest.ETCD, 3, inv, "root", "true", out, Duration.ZERO), "no timeout");
        new OracleRunner.Spec(SystemUnderTest.PAXOS, 3, inv, "root", "true", out, t);
    }
}
