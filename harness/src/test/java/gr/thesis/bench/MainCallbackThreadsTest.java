package gr.thesis.bench;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.concurrent.ForkJoinPool;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The loadgen has 2 vCPUs (m8id.large, D54). There Java's common pool has
 * parallelism 1, and then java.net.http completes every sendAsync on a NEW
 * thread: about 0.1 ms and one thread per write for Paxos, EPaxos and
 * CometBFT, and none for etcd, whose client is gRPC. The rehearsals cannot
 * show it (8 CPUs), so a JVM that sees 2 CPUs runs here.
 */
class MainCallbackThreadsTest {

    /** Runs Main with a flag that it refuses, then says how large the pool is. */
    public static final class Probe {
        public static void main(String[] args) throws Exception {
            Runtime.getRuntime().addShutdownHook(new Thread(() ->
                    System.out.println("parallelism=" + ForkJoinPool.getCommonPoolParallelism())));
            Main.main(new String[] {"local-run", "--no-such-flag", "1"});
        }
    }

    @Test
    void callbacksShareAPoolOnATwoCpuLoadgen() throws Exception {
        assertTrue(poolOf(2).contains("parallelism=2"), "a thread per callback");
        assertTrue(poolOf(8).contains("parallelism=7"), "Java's own choice stays on larger machines");
    }

    private static String poolOf(int cpus) throws Exception {
        Process p = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:ActiveProcessorCount=" + cpus, "-cp", System.getProperty("java.class.path"),
                Probe.class.getName()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        p.waitFor();
        assertTrue(out.contains("parallelism="), out);
        return out;
    }
}
