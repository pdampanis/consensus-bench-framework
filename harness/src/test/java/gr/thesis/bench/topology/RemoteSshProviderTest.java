package gr.thesis.bench.topology;

import gr.thesis.bench.core.SystemUnderTest;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3.3b (M4.2, etcd first) — the golden-file dry run G2 requires: every
 * remote command the provider would run on billed VMs, compared verbatim
 * against a human-reviewable golden. No SSH, no Docker, no euro — the
 * RecordingSshExecutor IS the VM here, which is exactly the point (v6
 * shipped this layer unverified and it failed at first contact).
 */
class RemoteSshProviderTest {

    private static final List<String> IPS = List.of("10.0.0.11", "10.0.0.12", "10.0.0.13");
    private static final String HEALTHY = "{\"health\":\"true\",\"reason\":\"\"}";

    private static RecordingSshExecutor healthyRecorder() {
        var ssh = new RecordingSshExecutor();
        // One canned healthy answer serves every node (same command text).
        ssh.respondTo("curl -sf --max-time 2 http://127.0.0.1:2379/health",
                new SshExecutor.ExecResult(0, HEALTHY, ""));
        return ssh;
    }

    @Test
    void etcdSize3StartStopMatchesTheGoldenCommandSequence() throws Exception {
        var ssh = healthyRecorder();
        try (var provider = new RemoteSshProvider(ssh, IPS, Duration.ofSeconds(5))) {
            provider.start(SystemUnderTest.ETCD, 3);
            provider.stop();
        }

        Path golden = Path.of("src/test/resources/goldens/etcd-size3-start-stop.txt");
        List<String> expected = Files.readAllLines(golden).stream()
                .filter(l -> !l.startsWith("#") && !l.isBlank())
                .toList();
        assertEquals(expected, ssh.commands(),
                "the recorded remote sequence must match the reviewed golden verbatim");
    }

    @Test
    void etcdNoFsyncSize3StartStopMatchesItsGolden() throws Exception {
        var ssh = healthyRecorder();
        try (var provider = new RemoteSshProvider(ssh, IPS, Duration.ofSeconds(5))) {
            provider.start(SystemUnderTest.ETCD, 3, true);
            provider.stop();
        }
        Path golden = Path.of("src/test/resources/goldens/etcd-size3-nofsync-start-stop.txt");
        List<String> expected = Files.readAllLines(golden).stream()
                .filter(l -> !l.startsWith("#") && !l.isBlank())
                .toList();
        assertEquals(expected, ssh.commands(),
                "the recorded no-fsync sequence must match the reviewed golden verbatim");
    }

    @Test
    void noFsyncIsRefusedForEverySystemButEtcd() {
        // Never run a system's default under the no-fsync label (E2 is etcd only).
        var provider = new RemoteSshProvider(new RecordingSshExecutor(), IPS, Duration.ofSeconds(1));
        var e = assertThrows(UnsupportedOperationException.class,
                () -> provider.start(SystemUnderTest.PAXOS, 3, true));
        assertTrue(e.getMessage().contains("PAXOS"), e.getMessage());
    }

    @Test
    void handlesCarryRealPrivateIpsAndHostNetworkedEndpoints() throws Exception {
        var ssh = healthyRecorder();
        try (var provider = new RemoteSshProvider(ssh, IPS, Duration.ofSeconds(5))) {
            var nodes = provider.start(SystemUnderTest.ETCD, 3);

            // F20 RESOLVED here: privateIp is a routable address, never an
            // alias — the FaultInjector's netem/iptables act on it.
            assertEquals("10.0.0.12", nodes.get(1).privateIp());
            assertEquals("thesis-etcd2", nodes.get(1).containerName());
            assertEquals("10.0.0.12", nodes.get(1).host(), "SSH target = the private IP (loadgen-resident harness)");

            // Host networking: native ports on private IPs, nothing mapped.
            assertEquals(List.of(
                    "http://10.0.0.11:2379",
                    "http://10.0.0.12:2379",
                    "http://10.0.0.13:2379"),
                    provider.clientEndpoints());
        }
    }

    @Test
    void preCleanSweepsEveryProvisionedNodeForAnyThesisContainer() throws Exception {
        // F29: a size-1 cluster on 3 provisioned nodes must still pre-clean
        // ALL three — a D8 size-down run (7→5/3) leaves stale members on
        // nodes outside the new cluster, and a crashed earlier block may
        // have left a DIFFERENT system's containers behind. Per-name
        // removal of the new cluster's own containers covers neither.
        var ssh = healthyRecorder();
        try (var provider = new RemoteSshProvider(ssh, IPS, Duration.ofSeconds(5))) {
            provider.start(SystemUnderTest.ETCD, 1);
        }
        for (String ip : IPS) {
            assertTrue(ssh.commands().contains(
                    ip + ":22$ docker ps -aq --filter name=thesis- | xargs -r docker rm -f"),
                    "pre-clean must sweep thesis-* on " + ip);
        }
    }

    @Test
    void wrongShapesAndOversizedClustersFailClosed() {
        // Every system is served now (P3.3d complete) — but only in its
        // thesis shape, and never beyond the provisioned node count.
        var provider = new RemoteSshProvider(new RecordingSshExecutor(), IPS, Duration.ofSeconds(5));
        assertThrows(UnsupportedOperationException.class,
                () -> provider.start(SystemUnderTest.HOTSTUFF, 3),
                "HOTSTUFF runs the D9 shape of 4 only");
        assertThrows(IllegalArgumentException.class,
                () -> provider.start(SystemUnderTest.ETCD, 4),
                "cannot start more members than provisioned nodes");
    }

    // ---- P3.3d: Paxi (Paxos/EPaxos) remote substrate ----

    private static RecordingSshExecutor paxiReadyRecorder() {
        var ssh = new RecordingSshExecutor();
        // The probe write commits (paxi returns 200; curl -sf exit 0).
        ssh.respondTo("curl -sf --max-time 2 -X PUT --data-binary probeval http://10.0.0.11:8080/1",
                new SshExecutor.ExecResult(0, "", ""));
        return ssh;
    }

    @Test
    void paxosSize3StartStopMatchesTheGoldenCommandSequence() throws Exception {
        var ssh = paxiReadyRecorder();
        try (var provider = new RemoteSshProvider(ssh, IPS, Duration.ofSeconds(5))) {
            provider.start(SystemUnderTest.PAXOS, 3);
            provider.stop();
        }
        Path golden = Path.of("src/test/resources/goldens/paxos-size3-start-stop.txt");
        List<String> expected = Files.readAllLines(golden).stream()
                .filter(l -> !l.startsWith("#") && !l.isBlank())
                .toList();
        assertEquals(expected, ssh.commands(),
                "the recorded paxi sequence must match the reviewed golden verbatim");
    }

    @Test
    void epaxosSwapsOnlyTheAlgorithmFlagAndKeepsClientEndpoints() throws Exception {
        var ssh = paxiReadyRecorder();
        try (var provider = new RemoteSshProvider(ssh, IPS, Duration.ofSeconds(5))) {
            provider.start(SystemUnderTest.EPAXOS, 3);
            // Only the -algorithm token differs from paxos (same binary, D4).
            assertTrue(ssh.commands().stream().anyMatch(c -> c.endsWith("-id 1.1 -algorithm epaxos")),
                    "EPAXOS must run the same binary with -algorithm epaxos");
            assertTrue(ssh.commands().stream().noneMatch(c -> c.contains("-algorithm paxos")),
                    "no paxos algorithm token in an epaxos cluster");
            assertEquals(List.of(
                    "http://10.0.0.11:8080", "http://10.0.0.12:8080", "http://10.0.0.13:8080"),
                    provider.clientEndpoints());
        }
    }

    @Test
    void paxiLeaderKillIsAPlainDockerKillWithNoRecovery_theF26Wedge() throws Exception {
        // F26 (locked): stock paxi has no failure detector, so leader_kill is
        // just SIGKILL of the leader container — no netem, no heal, no
        // re-election command. The wedge is emergent; the injector must not
        // pretend otherwise.
        var ssh = paxiReadyRecorder();
        try (var provider = new RemoteSshProvider(ssh, IPS, Duration.ofSeconds(5))) {
            var nodes = provider.start(SystemUnderTest.PAXOS, 3);
            var rec = new RecordingSshExecutor();
            var inj = new SshFaultInjector(rec, nodes, 270);
            inj.apply(gr.thesis.bench.core.Scenario.LEADER_KILL, nodes, 1, 0);
            inj.heal();
            assertEquals(List.of("10.0.0.12:22$ docker kill thesis-paxi2"), rec.commands(),
                    "paxi leader_kill = one docker kill, nothing to heal (the wedge)");
        }
    }

    // ---- P3.3d: KRaft remote substrate (wiring shape verified by
    //      KraftMultiBrokerFormationTest, 2026-07-17) ----

    private static final String KRAFT_QUORUM_CMD =
            "docker exec thesis-k1 /opt/kafka/bin/kafka-broker-api-versions.sh"
                    + " --bootstrap-server 10.0.0.11:9092";

    /** Started-gates (docker logs grep) succeed by default (canned exit 0);
     *  the quorum oracle answers with one "(id: N)" header per broker —
     *  the exact output shape the local formation test counted. */
    private static RecordingSshExecutor kraftReadyRecorder() {
        var ssh = new RecordingSshExecutor();
        ssh.respondTo(KRAFT_QUORUM_CMD, new SshExecutor.ExecResult(0,
                "10.0.0.11:9092 (id: 1 rack: null) -> (\n"
                        + "10.0.0.12:9092 (id: 2 rack: null) -> (\n"
                        + "10.0.0.13:9092 (id: 3 rack: null) -> (\n", ""));
        return ssh;
    }

    @Test
    void kraftSize3StartStopMatchesTheGoldenCommandSequence() throws Exception {
        var ssh = kraftReadyRecorder();
        try (var provider = new RemoteSshProvider(ssh, IPS, Duration.ofSeconds(5))) {
            provider.start(SystemUnderTest.KRAFT, 3);
            provider.stop();
        }
        Path golden = Path.of("src/test/resources/goldens/kraft-size3-start-stop.txt");
        List<String> expected = Files.readAllLines(golden).stream()
                .filter(l -> !l.startsWith("#") && !l.isBlank())
                .toList();
        assertEquals(expected, ssh.commands(),
                "the recorded KRaft sequence must match the reviewed golden verbatim");
    }

    @Test
    void kraftEndpointsAreBareHostPortAndHandlesCarryRealIps() throws Exception {
        var ssh = kraftReadyRecorder();
        try (var provider = new RemoteSshProvider(ssh, IPS, Duration.ofSeconds(5))) {
            var nodes = provider.start(SystemUnderTest.KRAFT, 3);
            // The Kafka bootstrap contract is BARE host:port — KafkaDriver
            // takes no scheme (the local provider strips PLAINTEXT:// for
            // the same reason).
            assertEquals(List.of("10.0.0.11:9092", "10.0.0.12:9092", "10.0.0.13:9092"),
                    provider.clientEndpoints());
            assertEquals("10.0.0.12", nodes.get(1).privateIp());
            assertEquals("thesis-k2", nodes.get(1).containerName());
        }
    }

    @Test
    void kraftQuorumGateFailsClosedNamingTheNodeAndTheObservedCount() {
        // Two brokers joined, one missing: acks=all would still work under
        // min-ISR 2, silently degraded — the gate must refuse the cluster.
        var ssh = new RecordingSshExecutor();
        ssh.respondTo(KRAFT_QUORUM_CMD, new SshExecutor.ExecResult(0,
                "10.0.0.11:9092 (id: 1 rack: null) -> (\n"
                        + "10.0.0.12:9092 (id: 2 rack: null) -> (\n", ""));
        var provider = new RemoteSshProvider(ssh, IPS, Duration.ofSeconds(1));
        var e = assertThrows(IllegalStateException.class,
                () -> provider.start(SystemUnderTest.KRAFT, 3));
        assertTrue(e.getMessage().contains("10.0.0.11"),
                "the gate node must be NAMED: " + e.getMessage());
        assertTrue(e.getMessage().contains("2") && e.getMessage().contains("3"),
                "the observed vs required broker count must be in the message: " + e.getMessage());
    }

    // ---- P3.3d: Kafka+ZK (D10 colocated) remote substrate (shape
    //      verified by KafkaZkColocatedFormationTest, 2026-07-17) ----

    @Test
    void kafkaZkSize3StartStopMatchesTheGoldenCommandSequence() throws Exception {
        // The api-versions quorum oracle command is IDENTICAL to KRaft's
        // (same broker container name, same bootstrap) — one recorder
        // serves both; ZK-up curls and broker log-greps succeed by default.
        var ssh = kraftReadyRecorder();
        try (var provider = new RemoteSshProvider(ssh, IPS, Duration.ofSeconds(5))) {
            provider.start(SystemUnderTest.KAFKA_ZK, 3);
            provider.stop();
        }
        Path golden = Path.of("src/test/resources/goldens/kafka_zk-size3-start-stop.txt");
        List<String> expected = Files.readAllLines(golden).stream()
                .filter(l -> !l.startsWith("#") && !l.isBlank())
                .toList();
        assertEquals(expected, ssh.commands(),
                "the recorded Kafka+ZK sequence must match the reviewed golden verbatim");
    }

    @Test
    void kafkaZkBrokerHandlesBareEndpointsAndEnsembleTeardown() throws Exception {
        var ssh = kraftReadyRecorder();
        try (var provider = new RemoteSshProvider(ssh, IPS, Duration.ofSeconds(5))) {
            var nodes = provider.start(SystemUnderTest.KAFKA_ZK, 3);
            assertEquals(List.of("10.0.0.11:9092", "10.0.0.12:9092", "10.0.0.13:9092"),
                    provider.clientEndpoints(), "bare host:port — the Kafka bootstrap contract");
            // The handle IS the broker: faults kill the broker while the
            // colocated ZK survives — the D10 comparison's semantic.
            assertEquals("thesis-k2", nodes.get(1).containerName());
            assertEquals("10.0.0.12", nodes.get(1).privateIp());
            provider.stop();
        }
        // stop() must remove the ensemble too, brokers FIRST (reverse
        // dependency order) — a surviving thesis-zk* would leak into the
        // next block on the same VMs.
        List<String> cmds = ssh.commands();
        for (int i = 1; i <= 3; i++) {
            String zkRm = "docker rm -f thesis-zk" + i;
            assertTrue(cmds.stream().anyMatch(c -> c.endsWith(zkRm)),
                    "teardown must remove thesis-zk" + i);
        }
        assertTrue(cmds.indexOf("10.0.0.11:22$ docker rm -f thesis-k1")
                        < cmds.indexOf("10.0.0.11:22$ docker rm -f thesis-zk1"),
                "brokers must be removed before the ensemble they depend on");
        assertThrows(UnsupportedOperationException.class,
                () -> new RemoteSshProvider(new RecordingSshExecutor(), IPS,
                        Duration.ofSeconds(1)).start(SystemUnderTest.KAFKA_ZK, 2),
                "the D10 thesis shape is 3 colocated pairs — any other size is refused");
    }

    // ---- P3.3d: CometBFT remote substrate (shape verified by
    //      CometBftMultiValidatorFormationTest, 2026-07-17) ----

    private static final List<String> IPS4 =
            List.of("10.0.0.11", "10.0.0.12", "10.0.0.13", "10.0.0.14");
    private static final List<String> IPS7 = List.of("10.0.0.11", "10.0.0.12", "10.0.0.13",
            "10.0.0.14", "10.0.0.15", "10.0.0.16", "10.0.0.17");
    private static final String TM_KEYGEN = "/root/thesis-tm-testnet";
    private static final String TM_STATUS_CMD =
            "curl -sf --max-time 2 http://127.0.0.1:26657/status";
    /** The fixture material the canned keygen "generated" — the golden's
     *  printf payloads are exactly these, compacted (they already are). */
    private static String tmGenesis(int n) {
        StringBuilder validators = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) validators.append(',');
            validators.append("{\"address\":\"ADDR").append(i + 1)
                    .append("\",\"pub_key\":{\"type\":\"tendermint/PubKeyEd25519\",\"value\":\"PUB")
                    .append(i + 1).append("\"},\"power\":\"1\",\"name\":\"node").append(i).append("\"}");
        }
        return "{\"genesis_time\":\"2026-07-17T00:00:00Z\",\"chain_id\":\"chain-thesis\","
                + "\"initial_height\":\"0\",\"validators\":[" + validators + "],\"app_hash\":\"\"}";
    }

    private static RecordingSshExecutor tmReadyRecorder() {
        return tmReadyRecorder(4);
    }

    private static RecordingSshExecutor tmReadyRecorder(int size) {
        var ssh = new RecordingSshExecutor();
        ssh.respondTo("cat " + TM_KEYGEN + "/node0/config/genesis.json",
                new SshExecutor.ExecResult(0, tmGenesis(size), ""));
        for (int i = 0; i < size; i++) {
            int n = i + 1;
            ssh.respondTo("cat " + TM_KEYGEN + "/node" + i + "/config/priv_validator_key.json",
                    new SshExecutor.ExecResult(0,
                            "{\"address\":\"ADDR" + n + "\",\"pub_key\":{\"type\":\"tendermint/PubKeyEd25519\","
                            + "\"value\":\"PUB" + n + "\"},\"priv_key\":{\"type\":\"tendermint/PrivKeyEd25519\","
                            + "\"value\":\"PRIV" + n + "\"}}", ""));
            ssh.respondTo("cat " + TM_KEYGEN + "/node" + i + "/config/node_key.json",
                    new SshExecutor.ExecResult(0,
                            "{\"priv_key\":{\"type\":\"tendermint/PrivKeyEd25519\",\"value\":\"NKEY" + n + "\"}}", ""));
            ssh.respondTo("cat " + TM_KEYGEN + "/node" + i + "/data/priv_validator_state.json",
                    new SshExecutor.ExecResult(0, "{\"height\":\"0\",\"round\":0,\"step\":0}", ""));
            ssh.respondTo("docker run --rm --user root -v " + TM_KEYGEN + ":/testnet -e CMTHOME=/testnet/node" + i
                            + " " + LocalDockerProvider.COMETBFT_IMAGE + " show-node-id",
                    new SshExecutor.ExecResult(0, String.valueOf((char) ('1' + i)).repeat(40) + "\n", ""));
        }
        // Height "1": a height only >2/3 of the validators can produce.
        ssh.respondTo(TM_STATUS_CMD, new SshExecutor.ExecResult(0,
                "{\"jsonrpc\":\"2.0\",\"id\":-1,\"result\":{\"sync_info\":"
                        + "{\"latest_block_height\":\"1\",\"catching_up\":false}}}", ""));
        return ssh;
    }

    @Test
    void tendermintSize4StartStopMatchesTheGoldenCommandSequence() throws Exception {
        var ssh = tmReadyRecorder();
        try (var provider = new RemoteSshProvider(ssh, IPS4, Duration.ofSeconds(5))) {
            provider.start(SystemUnderTest.TENDERMINT, 4);
            provider.stop();
        }
        Path golden = Path.of("src/test/resources/goldens/tendermint-size4-start-stop.txt");
        List<String> expected = Files.readAllLines(golden).stream()
                .filter(l -> !l.startsWith("#") && !l.isBlank())
                .toList();
        assertEquals(expected, ssh.commands(),
                "the recorded CometBFT sequence must match the reviewed golden verbatim");
    }

    @Test
    void tendermintSize7StartStopMatchesTheGoldenCommandSequence() throws Exception {
        var ssh = tmReadyRecorder(7);
        try (var provider = new RemoteSshProvider(ssh, IPS7, Duration.ofSeconds(5))) {
            provider.start(SystemUnderTest.TENDERMINT, 7);
            provider.stop();
        }
        Path golden = Path.of("src/test/resources/goldens/tendermint-size7-start-stop.txt");
        List<String> expected = Files.readAllLines(golden).stream()
                .filter(l -> !l.startsWith("#") && !l.isBlank())
                .toList();
        assertEquals(expected, ssh.commands(),
                "the recorded CometBFT n=7 sequence must match the reviewed golden verbatim");
    }

    @Test
    void tendermintEndpointsAndHandlesAndThesisShapeOnly() throws Exception {
        var ssh = tmReadyRecorder();
        try (var provider = new RemoteSshProvider(ssh, IPS4, Duration.ofSeconds(5))) {
            var nodes = provider.start(SystemUnderTest.TENDERMINT, 4);
            assertEquals(List.of(
                    "http://10.0.0.11:26657", "http://10.0.0.12:26657",
                    "http://10.0.0.13:26657", "http://10.0.0.14:26657"),
                    provider.clientEndpoints(), "CometBftDriver takes RPC base URLs");
            assertEquals("10.0.0.12", nodes.get(1).privateIp());
            assertEquals("thesis-tm2", nodes.get(1).containerName());
        }
        assertThrows(UnsupportedOperationException.class,
                () -> new RemoteSshProvider(new RecordingSshExecutor(), IPS4,
                        Duration.ofSeconds(1)).start(SystemUnderTest.TENDERMINT, 3),
                "BFT n=3f+1: 4 (f=1) or 7 (f=2) — any other size is not a thesis shape");
        assertThrows(UnsupportedOperationException.class,
                () -> new RemoteSshProvider(new RecordingSshExecutor(), IPS7,
                        Duration.ofSeconds(1)).start(SystemUnderTest.TENDERMINT, 5),
                "n=5 is no 3f+1 shape: refused even with 7 nodes provisioned");
    }

    @Test
    void tendermintHeightGateFailsClosedWhenNoQuorumCommits() {
        // RPC up (health passes by default) but height stuck at 0 — fewer
        // than 3 of 4 validators signing. The gate must refuse the cluster.
        var ssh = tmReadyRecorder();
        ssh.respondTo(TM_STATUS_CMD, new SshExecutor.ExecResult(0,
                "{\"jsonrpc\":\"2.0\",\"id\":-1,\"result\":{\"sync_info\":"
                        + "{\"latest_block_height\":\"0\",\"catching_up\":false}}}", ""));
        var provider = new RemoteSshProvider(ssh, IPS4, Duration.ofSeconds(1));
        var e = assertThrows(IllegalStateException.class,
                () -> provider.start(SystemUnderTest.TENDERMINT, 4));
        assertTrue(e.getMessage().contains("10.0.0.11"),
                "the gate node must be NAMED: " + e.getMessage());
    }

    // ---- P3.3d: HotStuff remote substrate (shape verified by
    //      HotStuffMultiNodeFormationTest, 2026-07-18) ----

    private static RecordingSshExecutor hsReadyRecorder() {
        var ssh = new RecordingSshExecutor();
        for (int i = 1; i <= 4; i++) {
            // Keygen artifacts as `node keys` writes them: {"name": pubkey,
            // "secret": ...} — fixture placeholders for per-run randomness.
            ssh.respondTo("cat " + RemoteSshProvider.HS_KEYGEN_DIR + "/node" + i + ".json",
                    new SshExecutor.ExecResult(0,
                            "{\"name\":\"PUB" + i + "\",\"secret\":\"SEC" + i + "\"}", ""));
        }
        // Boot gates (docker logs grep) succeed by default (canned exit 0).
        return ssh;
    }

    @Test
    void hotstuffSize4StartStopMatchesTheGoldenCommandSequence() throws Exception {
        var ssh = hsReadyRecorder();
        try (var provider = new RemoteSshProvider(ssh, IPS4, Duration.ofSeconds(5))) {
            provider.start(SystemUnderTest.HOTSTUFF, 4);
            provider.stop();
        }
        Path golden = Path.of("src/test/resources/goldens/hotstuff-size4-start-stop.txt");
        List<String> expected = Files.readAllLines(golden).stream()
                .filter(l -> !l.startsWith("#") && !l.isBlank())
                .toList();
        assertEquals(expected, ssh.commands(),
                "the recorded HotStuff sequence must match the reviewed golden verbatim");
    }

    @Test
    void hotstuffEndpointsAreBareTransactionAddressesAndThesisShapeOnly() throws Exception {
        var ssh = hsReadyRecorder();
        try (var provider = new RemoteSshProvider(ssh, IPS4, Duration.ofSeconds(5))) {
            var nodes = provider.start(SystemUnderTest.HOTSTUFF, 4);
            // BARE ip:26001 — the upstream client's --nodes/target contract;
            // no ConsensusDriver ever consumes these (the documented
            // measurement boundary for this system).
            assertEquals(List.of(
                    "10.0.0.11:26001", "10.0.0.12:26001",
                    "10.0.0.13:26001", "10.0.0.14:26001"),
                    provider.clientEndpoints());
            assertEquals("10.0.0.12", nodes.get(1).privateIp());
            assertEquals("thesis-hs2", nodes.get(1).containerName());
        }
        assertThrows(UnsupportedOperationException.class,
                () -> new RemoteSshProvider(new RecordingSshExecutor(), IPS4,
                        Duration.ofSeconds(1)).start(SystemUnderTest.HOTSTUFF, 3),
                "BFT n=3f+1 with f=1 is 4 — any other size is not the thesis shape");
    }

    @Test
    void localBuiltImageAbsentOnANodeFailsClosedWithTheShippingCommand() {
        // F33: paxi/hotstuff exist in no registry; a bare docker run on a
        // fresh VM would fail at first contact. The gate names the node AND
        // the fix.
        var ssh = hsReadyRecorder();
        ssh.respondTo("docker image inspect -f {{.Id}} " + LocalDockerProvider.HOTSTUFF_IMAGE,
                new SshExecutor.ExecResult(1, "", "Error: No such image: hotstuff:dc01ac8"));
        var provider = new RemoteSshProvider(ssh, IPS4, Duration.ofSeconds(1));
        var e = assertThrows(IllegalStateException.class,
                () -> provider.start(SystemUnderTest.HOTSTUFF, 4));
        assertTrue(e.getMessage().contains("10.0.0.11"),
                "the image-less node must be NAMED: " + e.getMessage());
        assertTrue(e.getMessage().contains("docker save"),
                "the shipping command must be IN the message: " + e.getMessage());
    }

    @Test
    void healthGateFailsClosedNamingTheUnhealthyNode() {
        var ssh = new RecordingSshExecutor();
        ssh.respondTo("curl -sf --max-time 2 http://127.0.0.1:2379/health",
                new SshExecutor.ExecResult(7, "", "connection refused"));

        var provider = new RemoteSshProvider(ssh, IPS, Duration.ofSeconds(1));
        var e = assertThrows(IllegalStateException.class,
                () -> provider.start(SystemUnderTest.ETCD, 3));
        assertTrue(e.getMessage().contains("10.0.0.11"),
                "the unhealthy node must be NAMED: " + e.getMessage());
    }

    // ---- F69: the sweep is silent on a clean box and LOUD on a dirty one ----
    // Goldens pin the command TEXT; they structurally cannot pin what the
    // provider DOES with the exit code, which is the whole point of the
    // measured asymmetry (infra/probes/host-fault-tools-probe.sh).

    /** Wraps the golden recorder, answering every SWEEP command with a
     *  chosen exit code (RecordingSshExecutor is final, so: composition). */
    private static SshExecutor sweepAnswering(int sweepExit) {
        var inner = healthyRecorder();
        return new SshExecutor() {
            @Override public ExecResult exec(String host, int port, String command)
                    throws Exception {
                ExecResult base = inner.exec(host, port, command);
                boolean isSweep = command.startsWith("sudo tc qdisc del")
                        || command.startsWith("sudo iptables -D")
                        || command.startsWith("pkill -f");
                return isSweep ? new ExecResult(sweepExit, "", "") : base;
            }
            @Override public void close() { }
        };
    }

    private static String captureStderrOfStart(SshExecutor ssh) throws Exception {
        PrintStream realErr = System.err;
        var captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured));
        try (var p = new RemoteSshProvider(ssh, IPS, Duration.ofSeconds(5))) {
            p.start(SystemUnderTest.ETCD, 3);
        } catch (Exception ignored) {
            // health gating is not what this test is about
        } finally {
            System.setErr(realErr);
        }
        return captured.toString();
    }

    @Test
    void aCleanNodeSweepsSilently() throws Exception {
        // MEASURED: with nothing to undo, tc exits 2 and iptables/pkill exit
        // 1. That is the NORMAL case, so warning on it would make the channel
        // pure noise — the F31 lesson, where a heal WARN fired every run.
        assertFalse(captureStderrOfStart(sweepAnswering(1)).contains("LEAKED FAULT STATE"),
                "a healthy node must not produce a leak warning");
    }

    @Test
    void aSucceedingUndoMeansStateLeakedAndIsShoutedAbout() throws Exception {
        // Exit 0 from an undo at PRE-CLEAN time proves the state was really
        // there — i.e. a previous run died between inject and heal. It is
        // cleaned either way, but it must be visible, because that run's
        // data is suspect too.
        String err = captureStderrOfStart(sweepAnswering(0));
        assertTrue(err.contains("LEAKED FAULT STATE"), err);
        assertTrue(err.contains("validity.json"),
                "the warning must point at what to go and check: " + err);
    }

    // ---- CR-24: one failed removal must not leave the other containers up ----

    /** Kafka+ZK (brokers and auxiliary containers) whose removals can fail:
     *  {@code failures} maps a container name to what its removal throws. */
    private static final class RemovalSsh implements SshExecutor {
        final RecordingSshExecutor inner = kraftReadyRecorder();
        final java.util.Map<String, Exception> failures = new java.util.HashMap<>();
        final List<String> removals = new java.util.ArrayList<>();

        @Override public ExecResult exec(String host, int port, String command)
                throws Exception {
            if (command.startsWith("docker rm -f ")) {
                String name = command.substring("docker rm -f ".length());
                // Every sshj wait throws at once when the flag is already set.
                if (Thread.interrupted()) throw new InterruptedException("before " + name);
                removals.add(name);
                if (failures.containsKey(name)) throw failures.get(name);
            }
            return inner.exec(host, port, command);
        }
        @Override public void close() { }
    }

    private static RemoteSshProvider startedKafkaZk(SshExecutor ssh) throws Exception {
        var provider = new RemoteSshProvider(ssh, IPS, Duration.ofSeconds(5));
        provider.start(SystemUnderTest.KAFKA_ZK, 3);
        return provider;
    }

    @Test
    void stopTriesEveryRemovalAndASecondStopRetriesOnlyWhatIsLeft() throws Exception {
        var ssh = new RemovalSsh();
        var provider = startedKafkaZk(ssh);
        ssh.failures.put("thesis-k1", new IllegalStateException("k1 timed out"));
        ssh.failures.put("thesis-zk2", new IllegalStateException("zk2 timed out"));

        var e = assertThrows(IllegalStateException.class, provider::stop);
        assertEquals(List.of("thesis-k1", "thesis-k2", "thesis-k3",
                "thesis-zk1", "thesis-zk2", "thesis-zk3"), ssh.removals,
                "a failed removal must not stop the ones after it");
        assertEquals("k1 timed out", e.getMessage());
        assertEquals(List.of("zk2 timed out"), java.util.Arrays.stream(e.getSuppressed())
                .map(Throwable::getMessage).toList(), "the later failure rides along");

        ssh.failures.clear();
        ssh.removals.clear();
        provider.stop();
        assertEquals(List.of("thesis-k1", "thesis-zk2"), ssh.removals,
                "a second stop() retries only the containers that are left");
        ssh.removals.clear();
        provider.stop();
        assertEquals(List.of(), ssh.removals, "nothing is left to remove");
    }

    @Test
    void anInterruptedRemovalStillTriesTheRestAndKeepsTheInterrupt() throws Exception {
        // sshj clears the flag and wraps the interrupt in its own IOException.
        var ssh = new RemovalSsh();
        var provider = startedKafkaZk(ssh);
        ssh.failures.put("thesis-k2",
                new java.io.IOException("wrapped", new InterruptedException()));
        assertThrows(java.io.IOException.class, provider::stop);
        assertTrue(Thread.interrupted(), "the caller must still see the interrupt");
        assertEquals(6, ssh.removals.size(), "tried: " + ssh.removals);
    }

    @Test
    void aStopOnAnInterruptedThreadStillRemovesEveryContainer() throws Exception {
        var ssh = new RemovalSsh();
        var provider = startedKafkaZk(ssh);
        Thread.currentThread().interrupt();
        try {
            provider.stop();
        } finally {
            assertTrue(Thread.interrupted(), "the caller must still see the interrupt");
        }
        assertEquals(6, ssh.removals.size(), "tried: " + ssh.removals);
    }

    @Test
    void closeNamesEveryContainerItCouldNotRemove() throws Exception {
        var ssh = new RemovalSsh();
        var provider = startedKafkaZk(ssh);
        // One dead transport can hand out the same exception object twice.
        var dead = new java.io.IOException("transport is dead");
        ssh.failures.put("thesis-k1", dead);
        ssh.failures.put("thesis-zk1", dead);
        PrintStream realErr = System.err;
        var captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured));
        try {
            provider.close();
        } finally {
            System.setErr(realErr);
        }
        String err = captured.toString();
        assertTrue(err.contains("thesis-k1") && err.contains("thesis-zk1"), err);
        assertTrue(err.contains("stop() failed during close(): java.io.IOException"), err);
    }

    // ---- CR-29: a node that cannot be pre-cleaned must not shield the others ----

    /** An etcd start whose pre-clean throws {@code failures.get(host)}. */
    private static SshExecutor precleanFailing(RecordingSshExecutor inner,
                                               java.util.Map<String, Exception> failures) {
        return new SshExecutor() {
            @Override public ExecResult exec(String host, int port, String command)
                    throws Exception {
                ExecResult r = inner.exec(host, port, command);
                if (command.equals(RemoteSshProvider.PRECLEAN_CMD) && failures.containsKey(host)) {
                    throw failures.get(host);
                }
                return r;
            }
            @Override public void close() { }
        };
    }

    private static List<String> precleansOn(String... hosts) {
        return java.util.Arrays.stream(hosts)
                .map(h -> h + ":22$ " + RemoteSshProvider.PRECLEAN_CMD).toList();
    }

    @Test
    void aFailedPrecleanStillCleansTheOtherNodesAndThenFailsTheStart() {
        var recorder = healthyRecorder();
        var provider = new RemoteSshProvider(precleanFailing(recorder, java.util.Map.of(
                "10.0.0.11", new IllegalStateException("node 1 timed out"),
                "10.0.0.13", new IllegalStateException("node 3 timed out"))),
                IPS, Duration.ofSeconds(5));

        var e = assertThrows(IllegalStateException.class,
                () -> provider.start(SystemUnderTest.ETCD, 3));
        assertEquals(precleansOn("10.0.0.11", "10.0.0.12", "10.0.0.13"), recorder.commands(),
                "every node is tried, and nothing runs after a failed pre-clean");
        assertEquals("node 1 timed out", e.getMessage());
        assertEquals(List.of("node 3 timed out"), java.util.Arrays.stream(e.getSuppressed())
                .map(Throwable::getMessage).toList(), "the later failure rides along");
    }

    @Test
    void anInterruptEndsThePrecleanAtOnce() {
        for (Exception interrupt : List.of(new InterruptedException(),
                new java.io.IOException("sshj wraps it", new InterruptedException()))) {
            var recorder = healthyRecorder();
            var provider = new RemoteSshProvider(precleanFailing(recorder, java.util.Map.of(
                    "10.0.0.11", new IllegalStateException("node 1 timed out"),
                    "10.0.0.12", interrupt)), IPS, Duration.ofSeconds(5));

            var e = assertThrows(Exception.class, () -> provider.start(SystemUnderTest.ETCD, 3));
            assertEquals(precleansOn("10.0.0.11", "10.0.0.12"), recorder.commands(),
                    "no node is tried after the interrupt");
            assertEquals(interrupt, e, "the caller sees the interrupt, not node 1's failure");
        }
    }
}
