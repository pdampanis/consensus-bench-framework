package gr.thesis.bench.driver;

import gr.thesis.bench.core.SystemUnderTest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicLong;

/**
 * CometBFT/Tendermint driver (P2.3) — async `broadcast_tx_commit` over the
 * RPC HTTP API against the kvstore ABCI app. THE FLAW-A FIX: the retired
 * probe's 6 blocking threads capped measurable throughput at ~6 tx/s
 * (clients ÷ ~1 s block interval); this driver keeps a deep in-flight
 * window outstanding, so throughput measures the protocol.
 *
 * Every non-obvious rule below was PROBED against cometbft v0.38.17
 * (2026-07-15), not assumed:
 *  - A completed stage means the tx is in a COMMITTED block (>2/3
 *    precommits) and both codes are zero. HTTP 200 alone means nothing:
 *    a failed CheckTx returns 200 with result.check_tx.code != 0, and
 *    v0.38 names the DeliverTx result "tx_result". Every RPC error (a
 *    duplicate tx, a full mempool, the subscription limit, cometbft's own
 *    10 s commit timeout) returns HTTP 500 with a JSON-RPC "error" object:
 *    the URI handler maps every error to 500 (http_uri_handler.go).
 *  - tx bytes must be UNIQUE (mempool cache rejects duplicates), so every
 *    tx carries a nonce seeded from nanoTime at connect() — unique within
 *    and ACROSS runs on the same chain. kvstore's CheckTx splits the tx on
 *    '=' and requires EXACTLY two parts (code 2 otherwise — measured), so
 *    the nonce rides as ASCII hex characters and the value bytes must not
 *    contain 0x3d (the engine's zeroed payload never does).
 *  - broadcast_tx_commit goes as a POST with the tx in the query: a GET
 *    may be re-sent by the JDK client (see write()).
 *  - The OP_BACKSTOP request timeout implements the F18 bounded-completion
 *    contract behind the engine's bound; block-inclusion latency (~1 s
 *    cadence) sits well inside it.
 *
 * Latency semantics (methodology): CometBFT latency STRUCTURALLY includes
 * the wait for block inclusion — stated wherever its numbers appear.
 */
public final class CometBftDriver implements ConsensusDriver {

    private static final Logger log = LoggerFactory.getLogger(CometBftDriver.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HexFormat HEX = HexFormat.of();

    /** RPC errors that refuse the tx before the mempool (table 2.4). */
    private static final List<String> REJECTED_ERRORS = List.of(
            "mempool is full",               // T4
            "mempool is still rechecking",   // T4
            "max_subscription_clients",      // T5
            "max_subscriptions_per_client"); // T5

    private final List<String> endpoints; // RPC base URLs, node order
    private final AtomicLong seq = new AtomicLong();
    private final AtomicLong rr = new AtomicLong(); // txs accepted by any node
    private final Ejections ejections;
    private long nonceBase;
    private HttpClient client;
    private String[] txPrefixHex; // hex("k<id>=") per keyId

    public CometBftDriver(List<String> rpcBaseUrls) {
        if (rpcBaseUrls.isEmpty()) throw new IllegalArgumentException("no endpoints");
        this.endpoints = List.copyOf(rpcBaseUrls);
        this.ejections = new Ejections(endpoints.size());
    }

    /** kvstore's native key part: the tx is "k<id>=<value>". CheckTx splits
     *  on '=' and demands exactly two parts, so this is the ONLY '=' the tx
     *  may contain — keyId stays the contention key. */
    static byte[] txPrefix(int keyId) {
        return ("k" + keyId + "=").getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    @Override public SystemUnderTest system() { return SystemUnderTest.TENDERMINT; }

    @Override public void connect() throws Exception {
        log.debug("phase: connect — CometBFT RPC for {}", endpoints);
        txPrefixHex = new String[KEY_SPACE];
        for (int i = 0; i < KEY_SPACE; i++) txPrefixHex[i] = HEX.formatHex(txPrefix(i));
        nonceBase = System.nanoTime(); // tx uniqueness across runs on one chain
        client = HttpClient.newBuilder()
                .connectTimeout(OP_BACKSTOP)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        // Fail closed before any latency sample: /health answers 200 only
        // from a live RPC server. connectTimeout covers only the TCP connect,
        // so the probe has its own bound (CR-13).
        HttpResponse<Void> health = ConnectProbe.send(client,
                HttpRequest.newBuilder(URI.create(endpoints.get(0) + "/health")).GET().build());
        if (health.statusCode() != 200) {
            throw new IllegalStateException("cometbft /health returned " + health.statusCode());
        }
    }

    @Override public CompletionStage<Void> write(int keyId, byte[] value) {
        // tx = "k<id>=" + nonce-as-16-ASCII-HEX-CHARS + payload, all hex-
        // encoded for the URL. The nonce MUST ride as ascii hex characters,
        // not raw long bytes: kvstore's CheckTx splits the tx on '=' and
        // requires EXACTLY two parts, and a raw 8-byte nonce contains 0x3d
        // ('=') often enough to fail ~12% of txs with check_tx.code=2
        // (measured red). Hex chars never include '='; the engine's zeroed
        // payload cannot either. Any node accepts txs (gossip to the
        // proposer is the protocol's job) — round-robin, skipping a node
        // for 1 s after it refused a connection (F8).
        String nonceAscii = HexFormat.of().toHexDigits(nonceBase + seq.getAndIncrement());
        String tx = txPrefixHex[keyId]
                + HEX.formatHex(nonceAscii.getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                + HEX.formatHex(value);
        int e = ejections.pick(() -> (int) (rr.getAndIncrement() % endpoints.size()));
        String base = endpoints.get(e);
        HttpRequest req = HttpRequest.newBuilder(
                        URI.create(base + "/broadcast_tx_commit?tx=0x" + tx))
                .timeout(OP_BACKSTOP) // F18 bounded completion
                // POST, never GET (M1, review-B1): the JDK client re-sends an
                // idempotent GET once when a pooled connection closes before
                // the reply, so a write a dead node had received failed with
                // ConnectException and read REJECTED. cometbft reads `tx` from
                // the query for any method (verified on v0.38.17).
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        return client.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .handle((resp, err) -> {
                    if (err != null) {
                        if (Failures.neverSent(err)) ejections.eject(e);
                        throw classify(err);
                    }
                    requireCommitted(resp.statusCode(), resp.body());
                    return null;
                });
    }

    /** Probed contract: success = 200 AND no JSON-RPC error AND
     *  check_tx.code == 0 AND tx_result.code == 0. Anything else throws a
     *  classified OpFailure (R2) — an accepted-but-uncommitted tx must
     *  never count as a commit. */
    static void requireCommitted(int status, String body) {
        if (status != 200) throw classify(status, body);
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (java.io.IOException e) {
            throw failure(WriteOutcome.INDETERMINATE, status, body);
        }
        if (root.get("error") != null) throw classify(status, body);
        JsonNode result = root.path("result");
        long checkCode = result.path("check_tx").path("code").asLong(-1);
        long txCode = result.path("tx_result").path("code").asLong(-1);
        // T2: refused by CheckTx, so never in the mempool.
        if (checkCode > 0) throw failure(WriteOutcome.REJECTED, status, body);
        // T3 (in a block, but the app failed) is committed, so never
        // REJECTED; it stays a failure until an app_rejected count exists.
        if (checkCode != 0 || txCode != 0) throw failure(WriteOutcome.INDETERMINATE, status, body);
    }

    /** R2 for an RPC error: REJECTED only for a refusal before the mempool;
     *  the rest (cometbft's own timeout, a duplicate tx) may still commit. */
    static OpFailure classify(int status, String body) {
        boolean refused = REJECTED_ERRORS.stream().anyMatch(body::contains);
        return failure(refused ? WriteOutcome.REJECTED : WriteOutcome.INDETERMINATE, status, body);
    }

    /** R2 for a transport failure: REJECTED only if the request was never
     *  sent; a timeout or a broken connection may still commit. */
    static OpFailure classify(Throwable failure) {
        Throwable cause = Failures.unwrap(failure);
        return new OpFailure(Failures.neverSent(cause) ? WriteOutcome.REJECTED : WriteOutcome.INDETERMINATE, cause);
    }

    private static OpFailure failure(WriteOutcome outcome, int status, String body) {
        return new OpFailure(outcome,
                new IllegalStateException("cometbft HTTP " + status + ": " + Failures.head(reason(body))));
    }

    /** cometbft's reason, the JSON-RPC error.data; else the raw body. */
    private static String reason(String body) {
        try {
            JsonNode data = JSON.readTree(body).path("error").path("data");
            return data.isTextual() ? data.asText() : body;
        } catch (java.io.IOException e) {
            return body;
        }
    }

    @Override public Optional<Integer> currentLeaderIndex() {
        // Tendermint's proposer ROTATES deterministically every height —
        // there is no stable leader to return. The proposer-kill fault
        // (which proposer, detected how) is preregistered at P3.3 with the
        // golden tests; claiming an index here would be the v6 bug.
        return Optional.empty();
    }

    @Override public void close() {
        log.debug("phase: driver close");
        // close() alone would wait for a request whose reply body stalls: it
        // has no bound. The run is over, so what is left is dropped (CR-13).
        if (client != null) {
            client.shutdownNow();
            client.close();
        }
    }
}
