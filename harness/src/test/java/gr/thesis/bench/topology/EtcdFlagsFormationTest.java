package gr.thesis.bench.topology;

import gr.thesis.bench.driver.EtcdDriver;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The flags the etcd goldens add, verified on the pinned digest BEFORE they
 * reach a VM (the formation-test pattern): a 3-member cluster started with
 * exactly RemoteSshProvider's flag text forms, commits writes through
 * EtcdDriver, and each member's own /metrics shows that the flag took
 * effect. A mistyped flag or value would stop etcd at start on a billed box.
 */
class EtcdFlagsFormationTest {

    private static final int N = 3;
    private static final int WRITES = 20;

    @Test
    void n20QuotaAndCompactionFlagsFormACommittingClusterWithThe8GiBQuota() throws Exception {
        List<String> metrics = formCommitAndScrape(RemoteSshProvider.ETCD_N20_FLAGS);
        for (String m : metrics) {
            assertEquals(8_589_934_592d, value(m, "etcd_server_quota_backend_bytes"),
                    "N-20: every member must run with the 8 GiB backend quota");
        }
    }

    /** Starts N members with the given extra flags, writes WRITES values
     *  through EtcdDriver (each must commit), then returns every member's
     *  /metrics text. */
    private static List<String> formCommitAndScrape(String extraFlags) throws Exception {
        String suffix = Integer.toHexString(ThreadLocalRandom.current().nextInt(0x10000));
        String initialCluster = String.join(",",
                List.of("etcd1=http://etcd1:2380", "etcd2=http://etcd2:2380", "etcd3=http://etcd3:2380"));
        List<String> extra = Arrays.stream(extraFlags.split(" ")).filter(f -> !f.isEmpty()).toList();
        try (Network net = Network.newNetwork()) {
            List<GenericContainer<?>> members = new ArrayList<>(N);
            for (int i = 1; i <= N; i++) {
                String alias = "etcd" + i;
                List<String> cmd = new ArrayList<>(List.of("etcd",
                        "--name", alias,
                        "--listen-client-urls", "http://0.0.0.0:2379",
                        "--advertise-client-urls", "http://" + alias + ":2379",
                        "--listen-peer-urls", "http://0.0.0.0:2380",
                        "--initial-advertise-peer-urls", "http://" + alias + ":2380",
                        "--initial-cluster", initialCluster,
                        "--initial-cluster-state", "new",
                        "--initial-cluster-token", "thesis-" + suffix));
                cmd.addAll(extra);
                members.add(new GenericContainer<>(DockerImageName.parse(LocalDockerProvider.ETCD_IMAGE))
                        .withNetwork(net)
                        .withNetworkAliases(alias)
                        .withExposedPorts(2379)
                        .withCreateContainerCmdModifier(c -> c.withName("thesis-" + alias + "-" + suffix))
                        .withCommand(cmd.toArray(String[]::new))
                        .waitingFor(Wait.forHttp("/health").forPort(2379).forStatusCode(200)
                                .withStartupTimeout(Duration.ofSeconds(60))));
            }
            try {
                Startables.deepStart(members).join();
                List<String> endpoints = members.stream()
                        .map(c -> "http://" + c.getHost() + ":" + c.getMappedPort(2379)).toList();
                try (var driver = new EtcdDriver(endpoints)) {
                    driver.connect();
                    for (int k = 0; k < WRITES; k++) {
                        driver.write(k, new byte[1024]).toCompletableFuture().get(10, TimeUnit.SECONDS);
                    }
                }
                HttpClient http = HttpClient.newHttpClient();
                List<String> metrics = new ArrayList<>(N);
                for (String ep : endpoints) {
                    HttpResponse<String> r = http.send(
                            HttpRequest.newBuilder(URI.create(ep + "/metrics")).GET().build(),
                            HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, r.statusCode(), ep + "/metrics");
                    metrics.add(r.body());
                }
                return metrics;
            } finally {
                members.forEach(GenericContainer::stop);
            }
        }
    }

    /** The value of an unlabelled sample in Prometheus text format. */
    private static double value(String metrics, String name) {
        return metrics.lines()
                .filter(l -> l.startsWith(name + " "))
                .map(l -> Double.parseDouble(l.substring(name.length() + 1).trim()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no sample " + name + " in /metrics"));
    }
}
