package gr.thesis.bench.campaign;

import gr.thesis.bench.core.SystemUnderTest;
import gr.thesis.bench.topology.ClusterProvider.NodeHandle;
import gr.thesis.bench.topology.RemoteSshProvider;
import gr.thesis.bench.topology.SshjExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * G3 (PLAN 5.4): oracle-run. Starts the cluster with the campaign's own
 * provider (the same recipe as remote-run, pinned by the goldens), runs ONE
 * native benchmark command against it on the loadgen, and stops the cluster.
 * The command learns the cluster from its environment:
 * <ul>
 *   <li>{@code ENDPOINTS}: the provider's client endpoints, node order,
 *       comma-separated (for example {@code http://10.0.0.11:2379});</li>
 *   <li>{@code HOSTPORTS}: the same without the scheme (etcd's benchmark);</li>
 *   <li>{@code NODES}: the nodes' private IPs;</li>
 *   <li>{@code SSH_KEY}, {@code SSH_USER}: how the loadgen reaches them.</li>
 * </ul>
 * The command's output (stdout and stderr) goes to one file; a non-zero exit
 * or the timeout fails the run. The timeout bounds billed time: a hung tool
 * must not keep the cluster up.
 */
public final class OracleRunner {

    private static final Logger log = LoggerFactory.getLogger(OracleRunner.class);

    /** One oracle run. The systems are those the oracles image has a tool for
     *  (infra/oracles: etcd's benchmark, Paxi's client benchmark). */
    public record Spec(SystemUnderTest system, int clusterSize, Path inventoryFile,
                       String sshUser, String command, Path out, Duration timeout) {
        public Spec {
            if (!List.of(SystemUnderTest.ETCD, SystemUnderTest.PAXOS, SystemUnderTest.EPAXOS)
                    .contains(system)) {
                throw new IllegalArgumentException("oracle-run has no native tool for " + system
                        + " (the oracles image holds etcd's benchmark and Paxi's client only)");
            }
            if (clusterSize < 1) {
                throw new IllegalArgumentException("--size must be at least 1, got " + clusterSize);
            }
            if (command == null || command.isBlank()) {
                throw new IllegalArgumentException("--command is required");
            }
            if (timeout == null || timeout.isZero() || timeout.isNegative()) {
                throw new IllegalArgumentException("--timeout must be positive, got " + timeout);
            }
        }
    }

    private OracleRunner() { }

    public static void run(Spec spec) throws Exception {
        Inventory inv = Inventory.parse(spec.inventoryFile());
        log.info("oracle-run {} size={} on nodes {}: {}", spec.system(), spec.clusterSize(),
                inv.nodePrivateIps(), spec.command());
        try (SshjExecutor ssh = new SshjExecutor(spec.sshUser(), inv.sshKey());
             RemoteSshProvider provider =
                     new RemoteSshProvider(ssh, inv.nodePrivateIps(), RemoteRunner.HEALTH_DEADLINE)) {
            List<NodeHandle> nodes = provider.start(spec.system(), spec.clusterSize());
            Map<String, String> env =
                    environment(provider.clientEndpoints(), nodes, inv.sshKey(), spec.sshUser());
            int rc = runCommand(spec.command(), env, spec.out(), spec.timeout());
            if (rc != 0) {
                throw new IllegalStateException("the oracle command exited " + rc
                        + " (its output: " + spec.out() + ")");
            }
            log.info("oracle-run complete: output in {}", spec.out());
        }
    }

    /** What the command is told about the cluster (see the class comment). */
    static Map<String, String> environment(List<String> endpoints, List<NodeHandle> nodes,
                                           Path sshKey, String sshUser) {
        var env = new LinkedHashMap<String, String>();
        env.put("ENDPOINTS", String.join(",", endpoints));
        env.put("HOSTPORTS", endpoints.stream().map(e -> e.replaceFirst("^[a-z]+://", ""))
                .collect(Collectors.joining(",")));
        env.put("NODES", nodes.stream().map(NodeHandle::privateIp)
                .collect(Collectors.joining(",")));
        env.put("SSH_KEY", sshKey.toString());
        env.put("SSH_USER", sshUser);
        return env;
    }

    /** Runs {@code bash -c command} with {@code env} added, its stdout and
     *  stderr into {@code out}, in a process group of its own ({@code
     *  setsid}). @return its exit code
     *  @throws IllegalStateException when it outlives {@code timeout}: the
     *          whole group is killed first, a child that left the shell's
     *          tree included (review B-R8 M1). A container the command
     *          started is not in the group: its caller removes it (g3.sh). */
    static int runCommand(String command, Map<String, String> env, Path out, Duration timeout)
            throws IOException, InterruptedException {
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        var pb = new ProcessBuilder("setsid", "bash", "-c", command)
                .redirectErrorStream(true)
                .redirectOutput(out.toFile());
        pb.environment().putAll(env);
        Process p = pb.start();
        if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
            // setsid made the shell its group's leader (pgid = pid): one
            // signal reaches every member at once, with no snapshot to race.
            new ProcessBuilder("kill", "-KILL", "--", "-" + p.pid())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start().waitFor(10, TimeUnit.SECONDS);
            p.destroyForcibly();
            p.waitFor(10, TimeUnit.SECONDS);
            throw new IllegalStateException("the oracle command ran longer than " + timeout
                    + " and was killed (its output so far: " + out + ")");
        }
        return p.exitValue();
    }
}
