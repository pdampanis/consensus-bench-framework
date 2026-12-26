package gr.thesis.bench.results;

import gr.thesis.bench.validity.ValidityChecker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M5.4 (S3.1) — the exporter that makes a run self-contained. Two layers,
 * deliberately: canned JSON pins the CSV CONTRACT (fast, deterministic), and
 * one real Prometheus proves the HTTP path actually works end to end.
 *
 * The second layer exists because this is the last piece the P3.4 canary
 * depends on, and the canary is the project's designated proof of the LIVE
 * scrape path — discovering there that the URL encoding or the JSON shape was
 * wrong would cost a whole provisioning cycle. F28 is the standing lesson:
 * a recorded/canned test can be green while the real thing is broken.
 */
class PrometheusExporterTest {

    /** The repo's real query set — parsing it here means a malformed edit to
     *  export_queries.txt breaks the BUILD rather than the campaign. */
    private static final Path QUERIES = Path.of("../observability/export_queries.txt");

    private static String matrixJson() {
        return """
                {"status":"success","data":{"resultType":"matrix","result":[
                  {"metric":{"instance":"10.0.0.11:9100","role":"consensus"},
                   "values":[[1723600000,"0.12"],[1723600005,"0.15"]]},
                  {"metric":{"instance":"10.0.0.12:9100","role":"consensus"},
                   "values":[[1723600000,"0.20"]]}
                ]}}""";
    }

    @Test
    void everyQueryInTheRepoFileParses() throws Exception {
        List<PrometheusExporter.Query> qs = PrometheusExporter.parseQueries(QUERIES);
        assertEquals(27, qs.size(),
                "the query set is pinned; if this changes, ValidityChecker's"
                        + " CONSULTED_METRICS contract test is the other half to check");
        // CometBFT's block interval is a histogram: its base name has no series,
        // so cmt_block_intvl exported nothing in every run (fake cloud 17 Dec).
        // The mean interval per node is rate(_sum) / rate(_count).
        assertTrue(qs.stream().anyMatch(q -> q.name().equals("cmt_block_intvl")
                        && q.promql().strip().equals(
                                "rate(cometbft_consensus_block_interval_seconds_sum[30s])"
                                + " / rate(cometbft_consensus_block_interval_seconds_count[30s])")),
                "cmt_block_intvl must read the histogram's _sum and _count");
        // etcd's leader flag per instance, so the analysis can name the leader
        // of a steady run (scraped by the etcd job on :2381).
        assertTrue(qs.stream().anyMatch(q -> q.name().equals("etcd_is_leader")
                        && q.promql().strip().equals("etcd_server_is_leader")),
                "etcd's per-instance leader flag must be exported");
        assertTrue(qs.stream().anyMatch(q -> q.name().equals("clock_offset")),
                "F40's addition must still be there");
        // F-S6 (PLAN 2.5): on an unsynchronised kernel node_timex_offset_seconds
        // reads 0, so gate 6 passes with no evidence. The sync flag is exported
        // now so every run carries it; the gate reads it after the canary.
        assertTrue(qs.stream().anyMatch(q -> q.name().equals("clock_sync")
                        && q.promql().strip().equals("node_timex_sync_status")),
                "F-S6: the kernel clock-sync flag must be exported with every run");
        // D55: chrony keeps the kernel offset at 0, so its own error estimate
        // is the evidence. Exported, not consulted: the gate changes at the canary.
        assertTrue(qs.stream().anyMatch(q -> q.name().equals("clock_est_error")
                        && q.promql().strip().equals("node_timex_estimated_error_seconds")),
                "D55: chrony's error estimate must be exported with every run");
        assertTrue(qs.stream().allMatch(q -> !q.promql().isBlank()));
    }

    @Test
    void everyRateWindowHoldsAtLeastFourScrapes() throws Exception {
        // rate() needs two samples. A window as long as the scrape interval
        // holds one: harness_rate and harness_errors ([5s] over a 5 s scrape)
        // were empty in all 11 AWS runs of 26 Dec 2026.
        var scrape = java.util.regex.Pattern.compile("(?m)^\\s*scrape_interval:\\s*(\\d+)s")
                .matcher(Files.readString(Path.of("../observability/prometheus.yml")));
        assertTrue(scrape.find(), "prometheus.yml states the scrape interval in seconds");
        final int scrapeSecs = Integer.parseInt(scrape.group(1));
        var window = java.util.regex.Pattern.compile("\\[(\\d+)s]");
        int windows = 0;
        for (var q : PrometheusExporter.parseQueries(QUERIES)) {
            var w = window.matcher(q.promql());
            while (w.find()) {
                windows++;
                assertTrue(Integer.parseInt(w.group(1)) >= 4 * scrapeSecs,
                        q.name() + ": " + w.group() + " is shorter than four scrapes of "
                                + scrapeSecs + " s");
            }
        }
        assertTrue(windows > 0, "the query set has rate windows to judge");
    }

    @Test
    void aMalformedQueryLineFailsClosedRatherThanBeingSkipped(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("q.txt");
        Files.writeString(f, "# fine\ngood | up\nthis line has no bar\n");
        var e = assertThrows(IllegalArgumentException.class,
                () -> PrometheusExporter.parseQueries(f));
        // A silently dropped query is a metric that never appears, and the
        // gate needing it then fails with a misleading "broken retrieval"
        // diagnosis — the F40 class.
        assertTrue(e.getMessage().contains("q.txt:3"), e.getMessage());
    }

    @Test
    void csvCarriesTheContractValidityCheckerReads() throws Exception {
        String csv = PrometheusExporter.toCsv(matrixJson());
        List<String> lines = csv.lines().toList();
        assertEquals("t_unix,t_iso,series,value", lines.get(0));
        assertEquals(4, lines.size(), csv);          // header + 3 samples
        // First column t_unix, LAST column value — the reader's rule.
        assertTrue(lines.get(1).startsWith("1723600000,"));
        assertTrue(lines.get(1).endsWith(",0.12"));
    }

    @Test
    void aPrometheusErrorIsNotSilentlyAnEmptySeries() {
        assertThrows(java.io.IOException.class, () -> PrometheusExporter.toCsv(
                "{\"status\":\"error\",\"error\":\"bad query\"}"));
    }

    @Test
    void anEmptyResultStillWritesItsFileSoTheGateFailsClosed(@TempDir Path run) throws Exception {
        var qs = List.of(new PrometheusExporter.Query("loadgen_cpu", "up"));
        int empty = PrometheusExporter.export(run, qs, Instant.EPOCH, Instant.EPOCH.plusSeconds(10),
                (q, s, e) -> "{\"status\":\"success\",\"data\":{\"resultType\":\"matrix\",\"result\":[]}}");

        assertEquals(1, empty);
        Path csv = run.resolve("metrics/loadgen_cpu.csv");
        assertTrue(Files.exists(csv),
                "an empty series must still produce a file: metrics/ present + series empty"
                        + " is the §4 meta-rule FAIL, while a MISSING file reads as"
                        + " 'the exporter never ran' and would SKIP instead");
        assertEquals("t_unix,t_iso,series,value\n", Files.readString(csv));
    }

    @Test
    void aFailingQueryDoesNotCostTheOthers(@TempDir Path run) throws Exception {
        var qs = List.of(new PrometheusExporter.Query("a", "up"),
                new PrometheusExporter.Query("b", "up"));
        PrometheusExporter.export(run, qs, Instant.EPOCH, Instant.EPOCH.plusSeconds(10),
                (q, s, e) -> {
                    if (q.equals("up")) {
                        throw new IllegalStateException("boom");
                    }
                    return matrixJson();
                });
        assertTrue(Files.exists(run.resolve("metrics/a.csv")));
        assertTrue(Files.exists(run.resolve("metrics/b.csv")));
    }

    @Test
    void theWindowIsPaddedByThreeScrapeIntervals(@TempDir Path run) throws Exception {
        var seen = new Instant[2];
        PrometheusExporter.export(run, List.of(new PrometheusExporter.Query("x", "up")),
                Instant.ofEpochSecond(1000), Instant.ofEpochSecond(2000),
                (q, s, e) -> { seen[0] = s; seen[1] = e; return matrixJson(); });
        // Runbook §5.2: ±15 s so boundary samples are not lost to scrape
        // phase alignment.
        assertEquals(Instant.ofEpochSecond(985), seen[0]);
        assertEquals(Instant.ofEpochSecond(2015), seen[1]);
    }

    @Test
    void theWindowIsReadOnlyAfterItsLastScrape(@TempDir Path run) throws Exception {
        // PLAN 2.5 on the fake cloud: the runner exports the moment the load
        // stops, so the last 15 s of the padded window lie in the future.
        // Prometheus evaluates rate() there over a partly scraped range and
        // extrapolates: loadgen_cpu was exported as 0.75 at ended + 15 s and
        // read 0.36 when the same range was queried again later, and the
        // loadgen_cpu gate FAILed on the 0.75. The window's last sample must
        // be scraped (one 5 s interval after its end) before it is read.
        Instant ended = Instant.now().minusSeconds(18);
        var askedAt = new Instant[1];
        PrometheusExporter.export(run, List.of(new PrometheusExporter.Query("x", "up")),
                ended.minusSeconds(30), ended,
                (q, s, e) -> { askedAt[0] = Instant.now(); return matrixJson(); });
        Instant scraped = ended.plusSeconds(15 + 5);
        assertFalse(askedAt[0].isBefore(scraped), "queried at " + askedAt[0]
                + ", before the padded window's last scrape at " + scraped);
    }

    // ---- the layer canned JSON cannot give us: a REAL Prometheus ----

    @Test
    void exportsAgainstARealPrometheusAndTheCheckerCanReadIt(@TempDir Path run) throws Exception {
        // Same pinned version observability/docker-compose.yml deploys, so
        // this proves the API shape of the Prometheus the campaign will
        // actually query. The default config scrapes Prometheus itself, so
        // `up` has real samples with no extra wiring.
        try (var prom = new GenericContainer<>("prom/prometheus:v2.53.0")
                .withExposedPorts(9090)
                .waitingFor(Wait.forHttp("/-/ready").forPort(9090))) {
            prom.start();
            String base = "http://" + prom.getHost() + ":" + prom.getMappedPort(9090);

            // DEADLINE-POLLED, not a fixed sleep (F45's rule, learned again
            // here): the first version slept 12 s, passed in isolation and
            // failed inside the full suite, because how fast a container
            // scrapes is a function of the machine's spare capacity — the
            // F27/F68 class of gate that reds on unrelated load. Polling
            // asserts the CONDITION and lets a slow machine take longer,
            // while a Prometheus that never scrapes still fails.
            var qs = List.of(new PrometheusExporter.Query("node_up", "up"));
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(90).toNanos();
            int empty = 1;
            while (System.nanoTime() < deadline) {
                Instant end = Instant.now();
                empty = PrometheusExporter.export(run, qs, end.minusSeconds(120), end,
                        PrometheusExporter.http(base));
                if (empty == 0) {
                    break;
                }
                Thread.sleep(2_000);
            }

            assertEquals(0, empty,
                    "a self-scraping Prometheus must yield `up` samples within 90 s");
            String csv = Files.readString(run.resolve("metrics/node_up.csv"));
            assertTrue(csv.lines().count() > 1, csv);

            // The point of the whole increment: the ValidityChecker must be
            // able to READ what the exporter WROTE. Pinning the two halves
            // separately would let them drift; this asserts the seam.
            var samples = ValidityChecker.metricValues(run, "node_up");
            assertFalse(samples.isEmpty(), "checker must parse the exporter's own output");
            assertEquals(1.0, samples.get(0)[1], 1e-9, "`up` is 1 for a live target");
        }
    }
}
