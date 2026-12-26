package gr.thesis.bench.driver;

import gr.thesis.bench.core.SystemUnderTest;
import gr.thesis.bench.topology.ClusterProvider;
import gr.thesis.bench.topology.LocalDockerProvider;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static gr.thesis.bench.driver.WriteOutcome.INDETERMINATE;
import static gr.thesis.bench.driver.WriteOutcome.REJECTED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2.4b acceptance (integration — Docker, source-pinned paxi:6823d0b):
 * the production Paxos driver on a real 3-node cluster.
 *
 *  1. A completed write() means the command was committed AND executed by
 *     the majority-quorum path (reply-on-EXECUTE default — in-memory
 *     store, D6 documented).
 *  2. Leader detection via the Ballot response header (F22 — /state does
 *     not exist), CORROBORATED through an independent path: a raw JDK
 *     HTTP client writing to a DIFFERENT (non-leader) entry must see the
 *     same leader's ballot, because a forwarding entry relays the
 *     leader's reply. Two entries agreeing through two client stacks is
 *     real corroboration (the EtcdDriverTest pattern).
 *  3. Kill a FOLLOWER → writes keep committing on the 2/3 majority.
 *     (Leader-kill is NOT tested here: stock paxi has no failure detector
 *     — F26 — and the paxi leader_kill design is preregistered at P3.3.)
 */
class PaxiDriverTest {

    @Test
    void commitsWritesDetectsLeaderViaBallotAndSurvivesFollowerKill() throws Exception {
        try (var provider = new LocalDockerProvider()) {
            List<ClusterProvider.NodeHandle> nodes = provider.start(SystemUnderTest.PAXOS, 3);
            List<String> eps = provider.clientEndpoints();

            try (var driver = new PaxiDriver(SystemUnderTest.PAXOS, eps)) {
                driver.connect();

                // 1. Committed write through the production path.
                driver.write(7, new byte[64]).toCompletableFuture().get(10, TimeUnit.SECONDS);

                // 2. Ballot-header leader detection...
                int leader = driver.currentLeaderIndex().orElseThrow();
                assertTrue(leader >= 0 && leader < 3, "leader index in range, got " + leader);

                // ...corroborated via an independent stack AND entry: raw
                // JDK HTTP PUT to a non-leader endpoint; the forwarded
                // reply must carry the SAME leader's ballot ID ("1.<node>").
                int followerEntry = (leader + 1) % 3;
                HttpResponse<Void> resp = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create(eps.get(followerEntry) + "/2"))
                                .timeout(Duration.ofSeconds(5))
                                .PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[8]))
                                .build(),
                        HttpResponse.BodyHandlers.discarding());
                assertEquals(200, resp.statusCode(), "write via the follower entry must commit");
                String ballot = resp.headers().firstValue("Ballot").orElseThrow();
                String[] parts = ballot.split("\\.");
                assertEquals(3, parts.length, "ballot format n.zone.node, got " + ballot);
                assertEquals(1, Integer.parseInt(parts[1]), "single-zone cluster");
                assertEquals(leader + 1, Integer.parseInt(parts[2]),
                        "the follower entry's forwarded reply must name the SAME leader "
                                + "(driver said node " + (leader + 1) + ", ballot " + ballot + ")");

                // 3. Kill a follower ((leader+1)%3 is never the leader):
                //    majority (leader + one follower) keeps committing.
                DockerClientFactory.instance().client()
                        .killContainerCmd(nodes.get(followerEntry).containerName()).exec();
                driver.write(8, new byte[64]).toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    /** A local stand-in for a paxi node: answers every request 200 and
     *  closes the connection, so nothing stays pooled. */
    private static HttpServer stubNode() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().add("Connection", "close");
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        s.start();
        return s;
    }

    @Test
    void connectRefusedIsRejectedTimeoutIsIndeterminate() throws Exception {
        // F5 (R2, tables 2.2/2.3). A refused connection is never sent (P2, Q2):
        // REJECTED. Checked through write() on a real refused connection.
        HttpServer node = stubNode();
        try (var driver = new PaxiDriver(SystemUnderTest.PAXOS,
                List.of("http://127.0.0.1:" + node.getAddress().getPort()))) {
            driver.connect();
            node.stop(0);
            var f = driver.write(7, new byte[8]).toCompletableFuture();
            ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
            assertEquals(REJECTED, OpFailure.outcomeOf(e), "refused connection: " + e.getCause());
        }

        // Anything after the send may still commit: INDETERMINATE (P3, P4, P5).
        assertEquals(INDETERMINATE,
                PaxiDriver.classify(new HttpTimeoutException("request timed out")).outcome());
        assertEquals(INDETERMINATE,
                PaxiDriver.classify(new IOException("Connection reset by peer")).outcome());
        // HTTP replies: 400 is refused before ordering (P6); a 500 may commit.
        assertEquals(REJECTED, PaxiDriver.classify(400, "invalid path").outcome());
        OpFailure f500 = PaxiDriver.classify(500, "x".repeat(5_000));
        assertEquals(INDETERMINATE, f500.outcome());
        assertTrue(f500.getCause().getMessage().length() < 300, "body is cut to 200 chars");
    }

    @Test
    void everyPutCarriesAUniqueCommandId() throws Exception {
        // F9(b) (P9): paxi keys a forwarded request by Command.String(),
        // which holds the Id and Cid headers (http.go @ 6823d0b). With no
        // ids, two equal commands in flight share one entry: a reply reaches
        // the wrong request and the other one hangs. Same key, same value:
        // only the ids can tell these 1000 PUTs apart.
        Queue<String> ids = new ConcurrentLinkedQueue<>();
        Queue<String> cids = new ConcurrentLinkedQueue<>();
        HttpServer node = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        node.createContext("/", ex -> {
            if ("PUT".equals(ex.getRequestMethod())) {
                ids.add(String.valueOf(ex.getRequestHeaders().getFirst("Id")));
                cids.add(String.valueOf(ex.getRequestHeaders().getFirst("Cid")));
            }
            ex.getRequestBody().readAllBytes();
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        node.start();
        try (var driver = new PaxiDriver(SystemUnderTest.PAXOS,
                List.of("http://127.0.0.1:" + node.getAddress().getPort()))) {
            driver.connect(); // its probe PUT must carry ids too
            for (int i = 0; i < 1000; i++) {
                driver.write(7, new byte[8]).toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
        } finally {
            node.stop(0);
        }
        assertEquals(1001, cids.size(), "1 probe + 1000 writes");
        assertEquals(1001, new HashSet<>(cids).size(), "every PUT has its own Cid: " + cids.peek());
        cids.forEach(Long::parseLong); // paxi Atoi-parses Cid; a bad one is logged and left 0
        assertTrue(ids.stream().noneMatch(id -> id.equals("null") || id.isEmpty()),
                "every PUT carries a client Id");
    }

    @Test
    void writesTakeTurnsOverSeveralHttpClients() throws Exception {
        // The JDK client keeps every connection that a stall opened, and it
        // walks the list of all idle ones for each request. One list made the
        // load generator the limit (docs/PILOT_CHANGES.md, C2). Writes one
        // after the other reuse one connection per client, so the stub sees
        // as many client ports as there are clients.
        Queue<Integer> ports = new ConcurrentLinkedQueue<>();
        HttpServer node = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        node.createContext("/", ex -> {
            ports.add(ex.getRemoteAddress().getPort());
            ex.getRequestBody().readAllBytes();
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        node.start();
        try (var driver = new PaxiDriver(SystemUnderTest.PAXOS,
                List.of("http://127.0.0.1:" + node.getAddress().getPort()))) {
            driver.connect();
            for (int i = 0; i < 160; i++) {
                driver.write(7, new byte[8]).toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
        } finally {
            node.stop(0);
        }
        assertEquals(16, new HashSet<>(ports).size(), "one reused connection per client");
    }

    @Test
    void epaxosEjectsADeadEndpointAfterConnectFailure() throws Exception {
        // F8 (Q2): EPaxos round-robin must not keep 1/n of the writes on a
        // dead node; a connect failure takes it out for 1 s.
        HttpServer live = stubNode();
        HttpServer dead = stubNode();
        String deadUrl = "http://127.0.0.1:" + dead.getAddress().getPort();
        dead.stop(0);
        try (var driver = new PaxiDriver(SystemUnderTest.EPAXOS,
                List.of("http://127.0.0.1:" + live.getAddress().getPort(), deadUrl))) {
            driver.connect();
            int failed = 0;
            for (int i = 0; i < 100; i++) {
                try {
                    driver.write(7, new byte[8]).toCompletableFuture().get(5, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    assertEquals(REJECTED, OpFailure.outcomeOf(e), "the dead port refuses: " + e.getCause());
                    failed++;
                }
            }
            assertTrue(failed <= 2, "at most 2 of 100 writes may hit the dead port, got " + failed);
        } finally {
            live.stop(0);
        }
    }
}
