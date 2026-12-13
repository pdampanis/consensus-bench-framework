package gr.thesis.bench.driver;

import gr.thesis.bench.core.SystemUnderTest;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.ClientBuilder;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.common.exception.ErrorCode;
import io.etcd.jetcd.common.exception.EtcdException;
import io.etcd.jetcd.maintenance.StatusResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/**
 * PRODUCTION etcd driver (M2.1): jetcd's native async gRPC path — no
 * JSON-gateway translation hop inside the latency samples (EtcdHttpDriver
 * remains as the dependency-free fallback and as G3's independent
 * cross-check on the same cluster; both write the SAME keys).
 *
 * A completed put() future means the entry passed the full Raft commit
 * path (leader replication to majority + WAL fsync + apply) — identical
 * commit semantics to the HTTP driver's 200.
 *
 * Leader detection: every endpoint is asked for its maintenance status;
 * the endpoint whose OWN member id equals the leader id it reports is the
 * leader, and its position in the endpoints list is the node index (the
 * list comes from ClusterProvider.clientEndpoints() in node order). This
 * is first-class because v6 regressed to "kill node1 and hope" — half of
 * those leader_kill cells would have measured follower loss.
 *
 * Client routing: by default jetcd round-robins every endpoint. E2's
 * leader-pinned variant (client_routing = leader) finds the leader at
 * connect() and sends every put to it alone. The pin is chosen once: if
 * leadership moves during the run, the puts keep going to that node, which
 * forwards them to the new leader; if that node dies, every put fails (E2
 * runs this variant on baseline cells only). Leader detection still asks
 * every endpoint (statusMember opens its own channel to the target).
 */
public final class EtcdDriver implements ConsensusDriver {

    private static final Logger log = LoggerFactory.getLogger(EtcdDriver.class);

    /** etcd errors that prove the put never reached any log (table 2.1). */
    private static final List<String> REJECTED_MESSAGES = List.of(
            "raft proposal dropped",    // E2: candidate, leaderless follower, leader transfer
            "too many requests",        // E3: apply lags commit by > 5000 entries
            "database space exceeded"); // E4: NOSPACE alarm

    private final List<String> endpoints; // node order — index IS the node index
    private final boolean leaderPinned;
    private Client client;
    private KV kv;
    private ByteSequence[] keys;          // per-keyId encodings, built at connect()

    public EtcdDriver(List<String> endpoints) {
        this(endpoints, false);
    }

    /** {@code leaderPinned}: every put goes to the leader found at connect()
     *  (E2, client_routing = leader); false = round-robin, the default. */
    public EtcdDriver(List<String> endpoints, boolean leaderPinned) {
        if (endpoints.isEmpty()) throw new IllegalArgumentException("no endpoints");
        this.endpoints = List.copyOf(endpoints);
        this.leaderPinned = leaderPinned;
    }

    /** SAME key contract as EtcdHttpDriver — G3 cross-validates the two
     *  drivers on one cluster, so they must address one keyspace. */
    static byte[] encodeKey(int keyId) {
        return EtcdHttpDriver.encodeKey(keyId);
    }

    @Override public SystemUnderTest system() { return SystemUnderTest.ETCD; }

    @Override public void connect() throws Exception {
        log.debug("phase: connect — jetcd client for {}", endpoints);
        // Precompute every key encoding: zero string/byte building per op.
        keys = new ByteSequence[KEY_SPACE];
        for (int i = 0; i < KEY_SPACE; i++) keys[i] = ByteSequence.from(encodeKey(i));
        client = builder(endpoints).build();
        if (leaderPinned) {
            int leader = currentLeaderIndex().orElseThrow(() -> new IllegalStateException(
                    "leader-pinned routing: no etcd member claims leadership among " + endpoints));
            client.close();
            client = builder(List.of(endpoints.get(leader))).build();
            log.info("leader-pinned routing: every put goes to node {} ({})",
                    leader, endpoints.get(leader));
        }
        kv = client.getKVClient();
        // Fail closed HERE, not at the first measured op: a status probe
        // proves the cluster answers before any latency sample is taken.
        client.getMaintenanceClient()
                .statusMember(endpoints.get(0))
                .get(10, TimeUnit.SECONDS);
    }

    /** F10: round_robin is set explicitly (it was only jetcd's implicit
     *  default), and waitForReady is off: jetcd defaults it to true, which
     *  queues a put while no member is READY until our time bound, and the
     *  queued put can still be sent and commit later (E9). Off, the put
     *  fails fast with a connect error. */
    static ClientBuilder builder(List<String> targets) {
        return Client.builder()
                .endpoints(targets.toArray(String[]::new))
                .loadBalancerPolicy("round_robin")
                .waitForReady(false);
    }

    @Override public CompletionStage<Void> write(int keyId, byte[] value) {
        // OP_BACKSTOP deadline, as in the HTTP drivers: jetcd sets no per-op
        // deadline of its own, so without this the bound is whatever a
        // reachable member grants (measured: etcd holds a quorum-less
        // proposal ~7 s server-side; an unreachable endpoint grants nothing)
        // — and the engine's drain barrier waits on EVERY completion.
        // Every failure, the timeout included, leaves as a classified OpFailure.
        return kv.put(keys[keyId], ByteSequence.from(value))
                .thenApply(r -> (Void) null)
                .orTimeout(OP_BACKSTOP.toMillis(), TimeUnit.MILLISECONDS)
                .exceptionally(e -> { throw classify(e); });
    }

    /**
     * R2 for etcd v3.4.30: REJECTED only when the put provably never
     * reached a log; anything else may still commit and is INDETERMINATE
     * (our timeout, UNAVAILABLE during the call, etcd's own "request timed
     * out"). The original failure, with etcd's message, is the cause.
     */
    static OpFailure classify(Throwable failure) {
        Throwable cause = Failures.unwrap(failure);
        String message = String.valueOf(cause.getMessage());
        boolean rejected = Failures.neverSent(cause)
                // jetcd 0.8.5 delivers every failure as an EtcdException that
                // keeps only the gRPC code (S2, review-B1).
                || (cause instanceof EtcdException ee && ee.getErrorCode() == ErrorCode.INVALID_ARGUMENT)
                || REJECTED_MESSAGES.stream().anyMatch(message::contains);
        return new OpFailure(rejected ? WriteOutcome.REJECTED : WriteOutcome.INDETERMINATE, cause);
    }

    @Override public Optional<Integer> currentLeaderIndex() throws Exception {
        for (int i = 0; i < endpoints.size(); i++) {
            try {
                StatusResponse s = client.getMaintenanceClient()
                        .statusMember(endpoints.get(i))
                        .get(5, TimeUnit.SECONDS);
                if (s.getHeader().getMemberId() == s.getLeader()) {
                    return Optional.of(i);
                }
            } catch (Exception e) {
                // A dead/partitioned member cannot be the leader; keep
                // scanning the rest — but say so, silence hides faults.
                log.debug("statusMember({}) failed: {}", endpoints.get(i), e.toString());
            }
        }
        return Optional.empty(); // no member claims leadership (election in progress)
    }

    @Override public void close() {
        log.debug("phase: driver close");
        if (client != null) client.close();
    }
}
