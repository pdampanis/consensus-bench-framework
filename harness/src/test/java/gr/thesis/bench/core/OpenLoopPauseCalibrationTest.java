package gr.thesis.bench.core;

import gr.thesis.bench.driver.EtcdDriver;
import gr.thesis.bench.topology.ClusterProvider;
import gr.thesis.bench.topology.LocalDockerProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.testcontainers.DockerClientFactory;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 1.11, the "Ctrl-Z" check: instrument evidence for the methodology chapter
 * (laptop numbers are functional evidence only, never thesis data).
 *
 * A local 3-node etcd under 200 ops/s for 20 s, with the campaign's window
 * (200); every node is paused with {@code docker pause} for 2 s at t = 10 s.
 * The ops scheduled in the first 0.4 s of the pause wait >= 1.6 s: about
 * 2 % of the post-warmup ops, so p99 >= 1600 ms, while p50 stays a
 * healthy-cluster number and no op reaches the 5 s bound.
 *
 * This is the live end-to-end check. It does not by itself pin the
 * coordinated-omission correction (at window 200 the in-flight ops alone
 * carry p99); {@code WorkloadEngineTest.stallLatencyIsChargedAgainstIntendedTime}
 * does. A window under ~36 would pin it here too, but on a laptop etcd it
 * also turns ordinary latency spikes into a backlog (p50 350-470 ms seen).
 *
 * Opt-in ({@code -Dcalibration=true}), outside the full gate: p50 < 100 ms
 * needs a quiet machine, and a loaded laptop etcd stalls by itself (a 3 s
 * stall before the pause was seen). Run it on a quiet machine or a VM.
 */
@EnabledIfSystemProperty(named = "calibration", matches = "true")
class OpenLoopPauseCalibrationTest {

    @Test
    @Timeout(180)
    void aTwoSecondPauseOfTheWholeClusterIsInTheTailNotInTheErrors() throws Exception {
        try (var provider = new LocalDockerProvider()) {
            List<ClusterProvider.NodeHandle> nodes = provider.start(SystemUnderTest.ETCD, 3);
            var docker = DockerClientFactory.instance().client();
            var cfg = new WorkloadEngine.Config(20, 2, 200, 200, 64, 0.0);
            var rec = new LatencyRecorder();
            var events = new EventLog(10_000); // only for its start signal
            var exec = Executors.newSingleThreadExecutor();
            try (var driver = new EtcdDriver(provider.clientEndpoints())) {
                var engine = new WorkloadEngine(driver, cfg, rec, events);
                var running = exec.submit(engine::run);
                while (!events.isStarted()) Thread.sleep(1);
                Thread.sleep(10_000);
                try {
                    for (var n : nodes) docker.pauseContainerCmd(n.containerName()).exec();
                    Thread.sleep(2_000);
                } finally {
                    for (var n : nodes) docker.unpauseContainerCmd(n.containerName()).exec();
                }
                var r = running.get(60, TimeUnit.SECONDS);

                long p50 = rec.percentileMicros(50.0) / 1_000;
                long p99 = rec.percentileMicros(99.0) / 1_000;
                String seen = "p50 " + p50 + " ms, p99 " + p99 + " ms, errors " + r.errors()
                        + ", unsent " + r.outcomes().unsent() + ", n " + rec.countAfterWarmup();
                System.out.println("1.11 Ctrl-Z check: " + seen + ", commits/s "
                        + java.util.Arrays.toString(r.committedPerSecond()));
                assertEquals(0, r.errors(), "a 2 s pause is inside the 5 s bound: " + seen);
                assertTrue(p99 >= 1_600, "the pause must show in the tail: " + seen);
                assertTrue(p50 < 100, "the median stays a healthy-cluster number: " + seen);
            } finally {
                exec.shutdownNow();
            }
        }
    }
}
