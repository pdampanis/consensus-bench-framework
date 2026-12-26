package gr.thesis.bench.driver;

import gr.thesis.bench.core.SystemUnderTest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicLong;

/**
 * PRODUCTION Paxos/EPaxos driver over the Paxi REST API (P2.4b). Pure JDK
 * (java.net.http). Two concrete fixes over the Python probe it replaces:
 *
 *  1. HttpClient POOLS persistent connections; urllib.request opened a
 *     new TCP connection per PUT, so every latency sample included a
 *     handshake and the client throttled the system under test.
 *  2. sendAsync gives a real in-flight window: the WorkloadEngine can
 *     keep e.g. 200 operations outstanding, so throughput measures the
 *     protocol, not the client's thread count.
 *
 * Facts verified against the pinned source (ailidani/paxi @ 6823d0b,
 * 2026-07-16 — the findings ledger (docs/archive/) F22/F24/F26):
 *  - The key is Atoi-parsed from the URL path (http.go), so it must be
 *    numeric-only; a 200 reply means the command was committed AND
 *    executed (reply-on-EXECUTE default — same semantics as etcd's
 *    committed-and-applied).
 *  - There is NO /state endpoint. The leader is identified from the
 *    {@code Ballot} response header every executed paxos command returns
 *    ("n.zone.node"; the ID part IS the leader — paxi's own client parses
 *    leadership exactly this way).
 *  - Endpoint strategy (F24): PAXOS pins every write to endpoint 0, one
 *    client entry; a non-leader entry forwards internally (documented
 *    hop). The list is node-ordered, so endpoint 0 is node 1, which in
 *    practice the provider's probe-write gate makes the leader — EXCEPT in a
 *    PAXOS leader_kill run: RemoteRunner.driverEndpoints rotates the list
 *    so endpoint 0 is node 2 (F9b). That entry survives the kill of
 *    node 1 and forwards to it, and the run records the F26 wedge.
 *    Leader detection does not depend on the order: the Ballot header
 *    names the node, and currentLeaderIndex() returns that NODE's index.
 *    EPAXOS round-robins all endpoints: leaderless, and single-endpoint
 *    traffic could never exercise it (the retired probe's exact mistake).
 */
public final class PaxiDriver implements ConsensusDriver {

    private static final Logger log = LoggerFactory.getLogger(PaxiDriver.class);

    /** Probe traffic (connect gate, leader detection) rides key 1 — a real
     *  workload key, but outside the measurement window; key 0 is the D7
     *  conflict key and stays exclusive to conflict traffic. */
    private static final int PROBE_KEY = 1;

    /** F9(b): paxi keys a forwarded request by Command.String(), which holds
     *  the client id and the command id. With no ids, two equal commands in
     *  flight share one entry: a reply reaches the wrong request and the
     *  other one hangs (P9). Header names from paxi http.go @ 6823d0b. */
    private static final String CLIENT_ID_HEADER = "Id";
    private static final String COMMAND_ID_HEADER = "Cid";
    private static final String CLIENT_ID = "bench";

    private final SystemUnderTest system;
    private final List<URI> endpoints;
    private final AtomicLong rr = new AtomicLong();
    private final AtomicLong commandId = new AtomicLong(); // seeded at connect()
    private final Ejections ejections;
    /**
     * Writes take turns over this many clients. The JDK client keeps every
     * connection that a stall opened, and it walks the list of all idle ones,
     * under one lock, for each request. After a stall that made the load
     * generator the limit (docs/PILOT_CHANGES.md, C2). With 16 clients each
     * list is 16 times shorter. The JDK's own limit is one setting for the
     * whole JVM, so it would change CometBFT's client too.
     */
    private static final int CLIENTS = 16;

    private final HttpClient[] clients = new HttpClient[CLIENTS];
    private final AtomicLong turn = new AtomicLong();
    private URI[][] putUris; // [endpoint][keyId], precomputed at connect()

    public PaxiDriver(SystemUnderTest system, List<String> baseUrls) {
        if (system != SystemUnderTest.PAXOS && system != SystemUnderTest.EPAXOS)
            throw new IllegalArgumentException("PaxiDriver serves PAXOS/EPAXOS only");
        if (baseUrls.isEmpty()) throw new IllegalArgumentException("no endpoints");
        this.system = system;
        this.endpoints = baseUrls.stream().map(URI::create).toList();
        this.ejections = new Ejections(endpoints.size());
    }

    /** Paxi's native encoding of a workload keyId: an INTEGER in the URL
     *  path — paxi Atoi-parses it (http.go, source-verified F22). */
    static String keyPath(int keyId) {
        return "/" + keyId;
    }

    /**
     * F24 write-path strategy, pinned by test: PAXOS = one client entry
     * (endpoint 0, forwarding internal); EPAXOS = round-robin (leaderless).
     */
    static int endpointIndexFor(SystemUnderTest system, long seq, int endpointCount) {
        return system == SystemUnderTest.EPAXOS ? (int) (seq % endpointCount) : 0;
    }

    /**
     * Maps a paxi {@code Ballot} header ("n.zone.node") to the leader's
     * node index. Single-zone clusters only ("1.<node>", node 1-based →
     * index 0-based); anything else — malformed, zone != 1, node < 1 — is
     * a topology surprise and fails LOUD: acting on a misparsed leader
     * would kill the wrong node (the v6 bug class, same rule as
     * KafkaDriver's unmappable-leader throw).
     */
    static int leaderNodeIndexFromBallot(String ballot) {
        String[] parts = ballot == null ? new String[0] : ballot.split("\\.");
        try {
            if (parts.length != 3) throw new NumberFormatException("expected n.zone.node");
            Integer.parseInt(parts[0]); // ballot counter — must be numeric
            int zone = Integer.parseInt(parts[1]);
            int node = Integer.parseInt(parts[2]);
            if (zone != 1 || node < 1) {
                throw new IllegalStateException(
                        "ballot " + ballot + " is not from a single-zone cluster (zone "
                                + zone + ", node " + node + ") — refusing to map a leader");
            }
            return node - 1;
        } catch (NumberFormatException e) {
            throw new IllegalStateException("unparseable paxi ballot header: <" + ballot + ">", e);
        }
    }

    @Override public SystemUnderTest system() { return system; }

    @Override public void connect() throws Exception {
        log.debug("phase: connect — pooled HttpClient for {}", endpoints);
        // Precompute every (endpoint, keyId) URI: no parsing per op.
        putUris = new URI[endpoints.size()][KEY_SPACE];
        for (int e = 0; e < endpoints.size(); e++)
            for (int k = 0; k < KEY_SPACE; k++)
                putUris[e][k] = endpoints.get(e).resolve(keyPath(k));
        commandId.set(System.nanoTime()); // command ids unique across runs on one cluster
        for (int i = 0; i < CLIENTS; i++) {
            clients[i] = HttpClient.newBuilder()
                    .connectTimeout(OP_BACKSTOP)
                    .version(HttpClient.Version.HTTP_1_1)
                    .build();
        }
        // Fail closed HERE, not at the first measured op. The probe opens
        // one connection of the first client; every other one opens on its
        // first write, inside the warmup, so before any measured sample.
        HttpResponse<Void> probe = probePut(0);
        if (probe.statusCode() != 200) {
            throw new IllegalStateException(
                    "paxi connect probe returned HTTP " + probe.statusCode()
                            + " from " + endpoints.get(0));
        }
    }

    @Override public CompletionStage<Void> write(int keyId, byte[] value) {
        // F8: skip an endpoint for 1 s after it refused a connection. Only
        // EPAXOS has a choice; PAXOS keeps its one entry.
        int e = ejections.pick(() -> endpointIndexFor(system, rr.getAndIncrement(), endpoints.size()));
        HttpClient client = clients[(int) (turn.getAndIncrement() % CLIENTS)];
        return client.sendAsync(put(e, keyId, value), HttpResponse.BodyHandlers.ofString())
                .handle((resp, err) -> {
                    if (err != null) {
                        if (Failures.neverSent(err)) ejections.eject(e);
                        throw classify(err);
                    }
                    if (resp.statusCode() != 200) throw classify(resp.statusCode(), resp.body());
                    return null;
                });
    }

    /** R2 for a transport failure: REJECTED only if the request was never
     *  sent (P2, Q2). After the send, paxi may still commit it (P3-P5). */
    static OpFailure classify(Throwable failure) {
        Throwable cause = Failures.unwrap(failure);
        return new OpFailure(Failures.neverSent(cause) ? WriteOutcome.REJECTED : WriteOutcome.INDETERMINATE, cause);
    }

    /** R2 for a reply other than 200: a 400 is refused before ordering (P6);
     *  any other status, 500 included, may still commit. */
    static OpFailure classify(int status, String body) {
        return new OpFailure(status == 400 ? WriteOutcome.REJECTED : WriteOutcome.INDETERMINATE,
                new IllegalStateException("paxi HTTP " + status + ": " + Failures.head(body)));
    }

    /**
     * PAXOS: one bounded probe write to endpoint 0 and the Ballot header of
     * the reply — the reply is built by the LEADER regardless of entry (a
     * non-leader forwards and relays the leader's reply), so the header is
     * authoritative from any healthy entry. A failed probe (non-200, IO,
     * timeout) yields empty — no committed write, no leader claim (an
     * election or a dead cluster; honest absence, like EtcdDriver). A
     * committed reply WITHOUT a parseable single-zone ballot fails loud.
     * EPAXOS: leaderless by design — always empty.
     */
    @Override public Optional<Integer> currentLeaderIndex() {
        if (system == SystemUnderTest.EPAXOS) return Optional.empty();
        HttpResponse<Void> resp;
        try {
            resp = probePut(0);
        } catch (Exception e) {
            log.debug("leader probe on {} failed: {}", endpoints.get(0), e.toString());
            return Optional.empty();
        }
        if (resp.statusCode() != 200) {
            log.debug("leader probe returned HTTP {} — no leader claim", resp.statusCode());
            return Optional.empty();
        }
        String ballot = resp.headers().firstValue("Ballot").orElseThrow(() ->
                new IllegalStateException("committed paxi reply carried no Ballot header — "
                        + "leader detection contract broken (paxi version drift?)"));
        return Optional.of(leaderNodeIndexFromBallot(ballot));
    }

    /** Synchronous bounded PUT of the probe key — shared by the connect
     *  gate and leader detection. Never called on the per-op measured path;
     *  honesty note: leader detection IS called once mid-run by the fault
     *  thread (injection time), so one probe write lands inside the
     *  measurement window — a single unrecorded op, stated not hidden. */
    private HttpResponse<Void> probePut(int endpointIdx) throws Exception {
        return ConnectProbe.send(clients[0], put(endpointIdx, PROBE_KEY, new byte[8]));
    }

    /** Every PUT, measured or probe, carries its own command id (F9). */
    private HttpRequest put(int endpointIdx, int keyId, byte[] value) {
        return HttpRequest.newBuilder(putUris[endpointIdx][keyId])
                .timeout(OP_BACKSTOP)
                .header(CLIENT_ID_HEADER, CLIENT_ID)
                .header(COMMAND_ID_HEADER, Long.toString(commandId.getAndIncrement()))
                .PUT(HttpRequest.BodyPublishers.ofByteArray(value))
                .build();
    }

    @Override public void close() {
        log.debug("phase: driver close");
        // HttpClient.close() waits for every request, and a request whose
        // reply body stalls has no bound (JDK 21: OP_BACKSTOP ends at the
        // headers). The run is over, so what is left is dropped (CR-13).
        for (int i = 0; i < CLIENTS; i++) {
            if (clients[i] != null) {
                clients[i].shutdownNow();
                clients[i].close();
            }
            clients[i] = null;
        }
    }
}
