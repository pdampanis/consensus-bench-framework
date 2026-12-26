package gr.thesis.bench.validity;

import com.fasterxml.jackson.core.io.JsonStringEncoder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ValidityChecker (M5.5) — the methodology §4 gates, evaluated per run into
 * {@code validity.json} beside the CSVs. A run is thesis data only if it is
 * VALID; the analysis (analyse.py) excludes the rest and lists why (the
 * no-silent-outlier-removal rule).
 *
 * Four gate states, kept distinct on purpose:
 *  - PASS / FAIL — the gate was EVALUATED against real inputs.
 *  - SKIP        — the gate applies, but its input FEATURE is not present
 *                  (e.g. no {@code metrics/} dir because PrometheusExporter
 *                  (M5.4) has not run). SKIP is loud (listed with a reason),
 *                  never a silent pass, and it costs the cell its grade A.
 *  - NA          — the gate does not apply to this run (gate 3 on a
 *                  baseline, durability as a label). Nothing was left
 *                  unevaluated, so it costs no grade (1.4, M8).
 *
 * The §4 META-RULE is honored precisely: if {@code metrics/} EXISTS (M5.4
 * ran) but a series a gate needs is empty/missing, that gate FAILS — an
 * empty series means a broken retrieval path, exactly when a gate must not
 * wave a run through. Only the whole-feature-absent case is SKIP.
 *
 * A run is {@code valid} iff NO evaluated gate FAILed. SKIP/NA do not fail
 * it, but a run with metric gates still SKIP is only "valid as far as
 * evaluated" — the report says so, and post-M5.4 campaign runs must have
 * those gates actually evaluated before their numbers enter a figure.
 *
 * The metric CSV contract this reads (defined here FIRST, the goldens-style
 * discipline; PrometheusExporter M5.4 must emit exactly it): one file per
 * query name at {@code metrics/<name>.csv}, header row, then data rows whose
 * FIRST column is {@code t_unix} and LAST column is {@code value}; an
 * {@code instance} column, if present, is currently IGNORED — the gates are
 * whole-cluster today; per-node checks would need it and do not exist. Extra
 * label columns between are ignored. This is the runbook §5 shape
 * ({@code t_unix,t_iso,labels…,value}) read tolerantly.
 *
 * Thresholds are PROVISIONAL until the M6.2 pilot pins them numerically
 * (methodology §4/§1); each is a named constant with that caveat.
 */
public final class ValidityChecker {

    private static final Logger log = LoggerFactory.getLogger(ValidityChecker.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Gate 1: loadgen busy fraction must stay below this (the instrument is
     *  not the bottleneck). */
    static final double LOADGEN_CPU_MAX = 0.70;
    /** Gates 1 & 4: CPU steal must be ~0 on dedicated vCPU (D11 loadgen,
     *  consensus nodes). 1% is the stationarity ceiling (§4.4). */
    static final double STEAL_MAX = 0.01;
    /** Gate 1: ≥99% of a fixed-rate run's planned ops must commit on
     *  schedule (§4.1, D46). */
    static final double RATE_ADHERENCE_MIN = 0.99;
    /** Gate 1: an op is on schedule when it commits within the engine's per-op
     *  bound of its planned send time (D46). */
    static final int ON_SCHEDULE_SECS =
            (int) (gr.thesis.bench.core.WorkloadEngine.OP_BOUND_MILLIS / 1_000);
    /** Gate 1: the backlog may grow by this share of the planned ops (D46). */
    static final double BACKLOG_GROWTH_MAX = 0.01;
    /** Gate 1: the backlog at each end of the window is its lowest value in
     *  the last this many seconds, so it is read just after a block (D46). */
    static final int BACKLOG_TROUGH_SECS = 10;
    /** Gate 1d (F52/D15): a BASELINE run's whole-run failure fraction ceiling.
     *  PROVISIONAL until M6.2, and chosen from measured evidence rather than
     *  taste — M0 recorded 0 errors and the CometBFT G1 acceptance ran under
     *  1%. Fault scenarios are exempt BY DESIGN; see {@link
     *  #gateBaselineErrorRate}. */
    static final double BASELINE_ERROR_RATE_MAX = 0.01;
    /** Gate 1b (M5.3): a fixed-rate run's in-flight window must not sit
     *  pinned at its ceiling — above this occupancy the number reported is
     *  window/latency, not the system's rate. PROVISIONAL until M6.2. */
    static final double WINDOW_OCCUPANCY_MAX = 0.95;
    /** Gate 5: warmup-tail vs measurement-head throughput agreement
     *  (PROVISIONAL — M6.2 fixes it from pilot variance). */
    static final double CONVERGENCE_MAX_REL_DIFF = 0.20;
    /** Gate 6: chrony offset ceiling (§4.6). */
    static final double CLOCK_OFFSET_MAX_S = 0.005;
    /** Gate 3: the witness must move in [mark, mark + 60 s] (§4.3, F-S8). */
    static final long FAULT_WINDOW_MS = 60_000;
    /** Gate 3, CometBFT (review B-S M1): consecutive raised samples that make
     *  cmt_missing_vals a witness — 15 s at the 5 s step. The real kill on
     *  the fake cloud gave 7 or more; the noise in no-fault runs gave 1. */
    static final int MISSING_VALIDATOR_MIN_SAMPLES = 3;

    /** Every metrics/<name>.csv this checker reads. Pinned by test against
     *  export_queries.txt (the file M5.4 executes verbatim): a gate that
     *  consults a name no query produces would FAIL every run via the
     *  meta-rule with a FALSE "broken retrieval" diagnosis (F40). */
    static final List<String> CONSULTED_METRICS = List.of(
            "loadgen_cpu", "loadgen_cpu_steal", "node_cpu_steal", "clock_offset", "clock_sync", "clock_est_error",
            "etcd_leader_chg", "cmt_rounds", "cmt_missing_vals", "kafka_urp",
            "harness_inflight");

    /**
     * The RULE behind a gate, written into every {@code validity.json}
     * alongside the verdict (S2.1a/S2.2). Two things a bare PASS/FAIL cannot
     * tell a reader months later, with the cluster destroyed:
     *
     * <p><b>Which threshold judged this run.</b> M6.2's job is to fix every
     * PROVISIONAL threshold numerically from pilot variance, so runs from
     * before and after that retune are judged by different numbers. If the
     * verdict does not carry the value, no one can tell which.
     *
     * <p><b>What would make this verdict a FALSE POSITIVE.</b> That knowledge
     * exists in OBSERVABILITY_AND_EXPECTATIONS.md and was, until now,
     * unreachable from any verdict — so a red gate said "threshold exceeded"
     * and the reader had to remember where the catalogue lived. The
     * change-point-detection literature is blunt about this: a large share of
     * automatically detected regressions are not actionable, so an automated
     * verdict that ships without triage guidance trains its reader to ignore
     * it.
     *
     * @param threshold the value in force, or null where the gate is not
     *                  numeric
     * @param reference the methodology section that justifies it
     * @param falsePositives benign causes to rule out BEFORE believing a FAIL
     */
    public record GateSpec(String threshold, String reference, String falsePositives) { }

    /** Every gate's rule, in one reviewable place. Pinned by test against the
     *  gates the checker actually emits — a rule without a gate, or a gate
     *  without a rule, is the F40 drift class in a new costume. */
    static final java.util.Map<String, GateSpec> GATE_SPECS = java.util.Map.ofEntries(
            java.util.Map.entry("rate_adherence", new GateSpec(
                    "ops due in the window that committed within " + ON_SCHEDULE_SECS
                            + " s of their planned send time / planned ops >= "
                            + RATE_ADHERENCE_MIN + "; growth of the backlog over the window"
                            + " / planned ops <= " + BACKLOG_GROWTH_MAX, "§4.1 / D46",
                    "the SYSTEM failed or stalled on those ops (read baseline_error_rate and"
                            + " outcomes.csv first); a short warmup or a cold JVM depresses"
                            + " the early window")),
            java.util.Map.entry("baseline_error_rate", new GateSpec(
                    "non_committed_rate < " + BASELINE_ERROR_RATE_MAX + " (PROVISIONAL until"
                            + " M6.2); fault runs: pre_mark_non_committed_rate", "§4.1 / F52 / R7",
                    "errors concentrated at the very start are connect-time, not"
                            + " steady-state — check firstError in the run log")),
            java.util.Map.entry("window_headroom", new GateSpec(
                    "peak occupancy after the warmup (fault run: before the mark) < "
                            + WINDOW_OCCUPANCY_MAX + " of the window"
                            + " (PROVISIONAL until M6.2)", "§4.1 / M5.3",
                    "a window-bound run looks like a slow SYSTEM but is a client ceiling"
                            + " (Little's Law) — compare window/latency against achieved")),
            java.util.Map.entry("convergence", new GateSpec(
                    "|head-tail|/tail <= " + CONVERGENCE_MAX_REL_DIFF + " (PROVISIONAL until M6.2)",
                    "§4.5",
                    "a single stalled second in either window skews the comparison; look"
                            + " at throughput.csv before concluding the run never settled")),
            java.util.Map.entry("loadgen_cpu", new GateSpec(
                    "peak < " + LOADGEN_CPU_MAX, "§4.1 / D11",
                    "a co-tenant on the loadgen (a forgotten collector, an ssh session)"
                            + " raises this without the instrument being the bottleneck")),
            java.util.Map.entry("loadgen_steal", new GateSpec(
                    "peak steal < " + STEAL_MAX, "§4.1 / D11",
                    "steal on a DEDICATED vCPU means a platform problem, not a benchmark"
                            + " one — it is grounds to rerun, not to adjust the harness")),
            java.util.Map.entry("node_cpu_steal", new GateSpec(
                    "peak steal < " + STEAL_MAX, "§4.4",
                    "same as loadgen_steal: a hypervisor-side fact about the hour, so"
                            + " rerun before reading anything into the numbers")),
            java.util.Map.entry("container_restarts", new GateSpec(
                    "die/restart/oom events: baseline none; leader_kill one death and"
                            + " double_kill two, nothing else; other fault runs none;"
                            + " one events/ file per cluster node",
                    "§4.4 / P4.5",
                    "a fault scenario's OWN kill is an expected restart — the audit must"
                            + " be read against the run's scenario, never in isolation")),
            java.util.Map.entry("clock_discipline", new GateSpec(
                    "clock_sync = 1 in every sample; max |offset| and max estimated error < "
                            + CLOCK_OFFSET_MAX_S + " s", "§4.6 / D35",
                    "chrony steps hard after a VM resumes; a single spike at boot does"
                            + " not invalidate a window that is otherwise disciplined")),
            java.util.Map.entry("fault_ground_truth", new GateSpec(
                    "witness moves from its last sample before the mark, in [mark, mark + "
                            + (FAULT_WINDOW_MS / 1000) + " s]",
                    "§4.3 / F41",
                    "node_up is no witness: no scenario stops a VM, and it reads 0"
                            + " in runs without such a fault. An unmoved witness on paxi/hotstuff is the"
                            + " documented no-server-metrics limitation, not a targeting"
                            + " bug; on etcd/kafka/cometbft it IS a reclassify")),
            java.util.Map.entry("event_log", new GateSpec(
                    "fault run: events_dropped == 0, or a failover resolved before the"
                            + " buffer filled", "§4 / F70",
                    "a fault run at a high rate outgrows an undersized event buffer; check"
                            + " the buffer size against rate x duration before reading the"
                            + " cluster as never recovered")),
            java.util.Map.entry("hw_fingerprint", new GateSpec(
                    "every node's hw_fingerprint equals the apply-time record (node_facts.tsv)",
                    "PLAN 1.9 / B3.6",
                    "a reboot into a newer kernel changes the fingerprint with the same"
                            + " silicon: compare the kernel column of node_facts.tsv with the"
                            + " node's uname -r before calling it a host migration")),
            java.util.Map.entry("durability", new GateSpec(
                    "not judged per run: durability is a manifest label (1.8)", "§4.2 / P2.6",
                    "never FAILs: NA by design (P2.6 default), so a durability claim rests"
                            + " on the label, not on a probe")));

    public enum State { PASS, FAIL, SKIP, NA }

    public record GateResult(String gate, State state, String detail) {
        static GateResult pass(String g, String d) { return new GateResult(g, State.PASS, d); }
        static GateResult fail(String g, String d) { return new GateResult(g, State.FAIL, d); }
        static GateResult skip(String g, String d) { return new GateResult(g, State.SKIP, d); }
        static GateResult na(String g, String d) { return new GateResult(g, State.NA, d); }
    }

    public record Report(boolean valid, List<GateResult> gates) {
        long count(State s) { return gates.stream().filter(g -> g.state() == s).count(); }
    }

    private ValidityChecker() { }

    /** Evaluate a single run directory and WRITE its validity.json. */
    public static Report check(Path runDir) throws IOException {
        JsonNode manifest = JSON.readTree(Files.readString(runDir.resolve("manifest.json")));
        String system = manifest.path("system").asText("");
        boolean hasMetrics = Files.isDirectory(runDir.resolve("metrics"));
        List<GateResult> gates = new ArrayList<>();

        gates.add(gateRateAdherence(runDir, manifest, system));
        gates.add(gateBaselineErrorRate(manifest));
        // Gate 1's window-ceiling half needs the harness's OWN inflight
        // gauge (bench_inflight_current, M5.3) — metrics/ presence cannot
        // decide it, because an empty harness series before M5.3 exists
        // means "not exported yet", not "broken retrieval". Loud SKIP
        // until M5.3 lands; then this becomes an evaluated gate.
        gates.add(gateWindowHeadroom(runDir, manifest, hasMetrics));
        gates.add(gateConvergence(runDir, manifest, system));
        gates.add(gateLoadgenCpu(runDir, hasMetrics));
        gates.add(gateSteal("loadgen_steal", "loadgen_cpu_steal", runDir, hasMetrics));
        gates.add(gateSteal("node_cpu_steal", "node_cpu_steal", runDir, hasMetrics));
        // Gate 4's second half per methodology §4.4 — no collector yet.
        gates.add(gateContainerRestarts(runDir, manifest));
        gates.add(gateClock(runDir, hasMetrics));
        gates.add(gateFaultGroundTruth(runDir, manifest, system, hasMetrics));
        gates.add(gateEventLog(manifest));
        gates.add(gateHwFingerprint(manifest));   // gate 12 (PLAN 1.9)
        gates.add(GateResult.na("durability",
                "durability is a manifest label (1.8), not a per-run probe (P2.6 default)"));

        boolean valid = gates.stream().noneMatch(g -> g.state() == State.FAIL);
        Report report = new Report(valid, gates);
        writeReport(runDir, report);
        return report;
    }

    /** Walk a tree, check every run, return how many were valid. An
     *  uncheckable run (corrupt manifest, malformed CSV) is recorded as
     *  not-valid and the walk CONTINUES — one bad dir must never hide the
     *  verdicts of the runs after it (the analyse.py exclusion discipline). */
    public static int checkTree(Path root) throws IOException {
        int valid = 0, total = 0;
        try (var walk = Files.walk(root)) {
            for (Path m : (Iterable<Path>) walk.filter(p -> p.endsWith("manifest.json"))::iterator) {
                total++;
                try {
                    Report r = check(m.getParent());
                    if (r.valid()) valid++;
                    log.info("{}: {} ({} pass, {} fail, {} skip, {} n/a)", m.getParent(),
                            r.valid() ? "VALID" : "INVALID", r.count(State.PASS),
                            r.count(State.FAIL), r.count(State.SKIP), r.count(State.NA));
                } catch (Exception e) {
                    log.error("{}: UNCHECKABLE — {} (counted as not valid)", m.getParent(), e.toString());
                }
            }
        }
        log.info("{} of {} runs valid", valid, total);
        return valid;
    }

    // ---- gates evaluable from the harness's OWN output (work today) ----

    /** rate_adherence alone, for the pilot's step rule (StepLadder, CR-32):
     *  r_max must be a rate at which a campaign run passes this gate. */
    public static GateResult rateAdherence(Path runDir, JsonNode manifest) throws IOException {
        return gateRateAdherence(runDir, manifest, manifest.path("system").asText(""));
    }

    /** HotStuff's run dir carries summary.txt + raw logs, no per-second
     *  throughput.csv or latency.csv — its client SUMMARY is the metrics
     *  source (P2.5, methodology §2). The throughput-derived gates have no
     *  input BY DESIGN there, not by breakage: SKIP with the reason, while
     *  a MISSING throughput.csv for any driver system stays a FAIL (F42). */
    private static boolean hasNoThroughputSeries(String system) {
        return "hotstuff".equals(system);
    }

    /** Gate 1a (§4.1, D46): the run held its rate over the measurement window.
     *  Two conditions, 1% each, because CometBFT completes ops in blocks and
     *  a block just outside a 60 s window moves the plain completion count by
     *  a block (98.1% with every op on time):
     *  (1) ≥99% of the ops PLANNED in the window commit within
     *  {@link #ON_SCHEDULE_SECS} of their planned send time, counted by the
     *  second an op was due (outcomes.csv, due_committed). An op that failed,
     *  came later or was never sent counts against the run.
     *  (2) the backlog (ops due minus ops committed) grows by ≤1% of the
     *  planned ops. Without this, a run 3% too slow passes (1) for as long as
     *  it is less than 5 s behind. At each end it is the LOWEST backlog of
     *  the last {@link #BACKLOG_TROUGH_SECS}, so a block at the edge does not
     *  count and a real lag does.
     *  Saturation runs (rate 0) have no target → N/A. A fault run is judged
     *  before the fault only (R8): before the planned time, because the mark
     *  comes after the kill returns, and for (1) ON_SCHEDULE_SECS earlier,
     *  because an op due later can be in flight at the kill. The completion
     *  rate is reported beside them, never judged. */
    private static GateResult gateRateAdherence(Path dir, JsonNode m, String system) throws IOException {
        if (hasNoThroughputSeries(system)) {
            return GateResult.skip("rate_adherence",
                    "hotstuff has no throughput.csv — rate adherence is judged from its"
                            + " SUMMARY (input rate vs end-to-end TPS) at analysis time");
        }
        long target = m.path("rate_ops_s").asLong(0);
        if (target <= 0) {
            return GateResult.na("rate_adherence", "saturation run (no target rate) — N/A");
        }
        if (!m.path("duration_secs").canConvertToInt()) {
            return GateResult.fail("rate_adherence", "the manifest has no duration_secs");
        }
        int warmup = m.path("warmup_secs").asInt(0);
        int duration = m.path("duration_secs").asInt();
        boolean fault = !"baseline".equals(m.path("scenario").asText(""));
        if (fault) {
            JsonNode mark = m.get("fault_injected_at_ms");
            if (mark == null || !mark.isNumber()) {
                return GateResult.fail("rate_adherence",
                        "fault run without a mark — no pre-fault window to judge (R8)");
            }
            duration = (int) Math.min(duration, mark.asLong() / 1_000);
            duration = Math.min(duration, m.path("fault_at_secs").asInt(duration));
        }
        double[] window = throughputWindow(dir, warmup, duration);
        if (window.length == 0) {
            return GateResult.fail("rate_adherence", "throughput.csv has no measurement-window rows");
        }
        int end = fault ? duration - ON_SCHEDULE_SECS : duration;
        if (end <= warmup) {
            return GateResult.fail("rate_adherence", String.format(
                    "no second to judge: the warmup ends at %d s, and the ops due in the last"
                            + " %d s before the fault (%d s) may still be in flight at it",
                    warmup, ON_SCHEDULE_SECS, duration));
        }
        Long onSchedule = dueCommitted(dir, warmup, end);
        if (onSchedule == null) {
            return GateResult.fail("rate_adherence",
                    "outcomes.csv has no due_committed column — an uncounted op is not an op on"
                            + " schedule (§4 meta-rule)");
        }
        long planned = target * (end - warmup);
        double share = onSchedule / (double) planned;
        int first = Math.max(0, warmup - BACKLOG_TROUGH_SECS);
        double[] committed = throughputWindow(dir, first, duration);
        if (committed.length != duration - first) {
            return GateResult.fail("rate_adherence", String.format(
                    "throughput.csv has %d of the %d seconds [%d, %d) — a missing second is not"
                            + " a quiet one (§4 meta-rule)",
                    committed.length, duration - first, first, duration));
        }
        double growth = backlogGrowth(committed, target, warmup - first);
        double grown = growth / (target * (duration - warmup));
        String detail = String.format(java.util.Locale.ROOT,
                "%d of the %d ops due in [%d, %d) s (%.2f%%) committed within %d s of their"
                        + " planned send time; the backlog grew by %.0f ops in [%d, %d) s (%.2f%%"
                        + " of the planned ops); completed there: %.1f%% of target (%.1f/%d ops/s)",
                onSchedule, planned, warmup, end, share * 100, ON_SCHEDULE_SECS,
                growth, warmup, duration, grown * 100,
                mean(window) / target * 100, mean(window), target);
        return share >= RATE_ADHERENCE_MIN && grown <= BACKLOG_GROWTH_MAX
                ? GateResult.pass("rate_adherence", detail)
                : GateResult.fail("rate_adherence", "the run did not hold its rate: " + detail
                        + " — client-bound?");
    }

    /** Ops by which the backlog (due minus committed) grew over the window,
     *  which starts at index {@code from} of the per-second commits and runs to
     *  their end: the lowest backlog of its last BACKLOG_TROUGH_SECS minus the
     *  lowest of the seconds before it. */
    private static double backlogGrowth(double[] committed, long rate, int from) {
        double backlog = 0;
        double before = from == 0 ? 0 : Double.MAX_VALUE;
        double after = Double.MAX_VALUE;
        for (int t = 0; t < committed.length; t++) {
            backlog += rate - committed[t];
            if (t < from) before = Math.min(before, backlog);
            else if (t >= committed.length - BACKLOG_TROUGH_SECS) after = Math.min(after, backlog);
        }
        return after - before;
    }

    /** outcomes.csv's due_committed summed over due seconds [from, to); null
     *  without the file or the column (a run of an older harness). */
    private static Long dueCommitted(Path dir, int from, int to) throws IOException {
        Path f = dir.resolve("outcomes.csv");
        if (!Files.exists(f)) return null;
        List<String> lines = Files.readAllLines(f);
        List<String> head = lines.isEmpty() ? List.of() : List.of(lines.get(0).strip().split(","));
        int t = head.indexOf("t_off"), due = head.indexOf("due_committed");
        if (t < 0 || due < 0) return null;
        long sum = 0;
        for (String line : lines.subList(1, lines.size())) {
            if (line.isBlank()) continue;
            String[] c = line.strip().split(",");
            int sec = Integer.parseInt(c[t]);
            if (sec >= from && sec < to) sum += Long.parseLong(c[due]);
        }
        return sum;
    }

    /**
     * Gate 1b (§4.1, M5.3): the instrument must not be the ceiling. A run
     * whose in-flight window sits pinned reports {@code window/latency} by
     * Little's Law — a property of the CLIENT, not of consensus. This
     * project has met that confusion twice (P2.2c's Kafka parity, P2.3's
     * CometBFT floor), both diagnosed by hand afterwards. This automates it.
     *
     * <p>SATURATION runs SKIP, and not as a convenience: pinning the window
     * IS how saturation is found (Paxi's method — raise concurrency until
     * throughput plateaus), so gating it there would fail every run that did
     * exactly what it was asked to do.
     */
    private static GateResult gateWindowHeadroom(Path dir, JsonNode m, boolean hasMetrics)
            throws IOException {
        if (m.path("rate_ops_s").asLong(0) <= 0) {
            return GateResult.na("window_headroom",
                    "saturation run — a pinned window is the METHOD here, not a defect");
        }
        int window = m.path("window").asInt(0);
        if (window <= 0) {
            // Absent FEATURE, not broken retrieval: a v1 manifest predates
            // the field. SKIP is loud and does not make the run valid — the
            // report still reads "valid as far as evaluated" — whereas FAIL
            // would invalidate every historical run for lacking a field the
            // harness did not write yet.
            return GateResult.skip("window_headroom",
                    "manifest declares no in-flight window (pre-M5.3 format) —"
                            + " occupancy is uncomputable");
        }
        if (!hasMetrics) {
            return GateResult.skip("window_headroom", "no metrics/ dir (M5.4 not run)");
        }
        List<double[]> s = metricValues(dir, "harness_inflight");
        if (s.isEmpty()) {
            return GateResult.fail("window_headroom",
                    "metrics/ present but harness_inflight series empty — the harness's own"
                            + " :9400 endpoint was not scraped (§4 meta-rule)");
        }
        // CR-8: the warmup is discarded, so it is not judged. The end stays
        // open: a sample shows the last scrape, up to 5 s old, so a stall in
        // the last seconds of the load is first seen after it.
        boolean fault = !"baseline".equals(m.path("scenario").asText(""));
        double startSec;
        try {
            startSec = java.time.Instant.parse(m.path("started_at").asText())
                    .toEpochMilli() / 1000.0;
        } catch (Exception e) {
            return GateResult.fail("window_headroom",
                    "cannot align the warmup: unreadable started_at (" + e.getMessage() + ")");
        }
        double to = Double.MAX_VALUE;
        if (fault) {
            // Coordinator decision 3 (F7): after the kill, hung ops pin the
            // window by design (that is failover_censored); judge [warmup, mark).
            JsonNode mark = m.get("fault_injected_at_ms");
            if (mark == null || !mark.isNumber()) {
                return GateResult.fail("window_headroom",
                        "fault run without a mark — no pre-fault window to judge (R8)");
            }
            to = startSec + mark.asLong() / 1000.0;
        }
        double from = startSec + m.path("warmup_secs").asInt(0);
        double end = to;
        s = s.stream().filter(v -> v[0] >= from && v[0] < end).toList();
        if (s.isEmpty()) {
            return GateResult.fail("window_headroom", "no harness_inflight sample "
                    + (fault ? "in [warmup, mark)" : "after the warmup")
                    + " — nothing to judge the window by (§4 meta-rule)");
        }
        double peak = s.stream().mapToDouble(v -> v[1]).max().orElse(0);
        double occupancy = peak / window;
        return occupancy < WINDOW_OCCUPANCY_MAX
                ? GateResult.pass("window_headroom",
                        String.format("peak occupancy %.0f/%d (%.0f%%)", peak, window,
                                occupancy * 100))
                : GateResult.fail("window_headroom",
                        String.format("window pinned at %.0f/%d (%.0f%%) — this run reports"
                                        + " window/latency, i.e. the CLIENT's ceiling",
                                peak, window, occupancy * 100));
    }

    /**
     * Gate 1d (F52, R7): the non-committed fraction the writer's status
     * judges, gated with the same number. A baseline reads
     * {@code non_committed_rate} (measurement window, UNSENT included); a
     * fault run reads {@code pre_mark_non_committed_rate} ([warmup, mark)).
     * Failures after the mark are the fault's own evidence — the paxi wedge
     * (F26) and DOUBLE_KILL exist to produce them (ledger note N1) — so they
     * are never judged here.
     *
     * <p>A missing fraction FAILs rather than passes: an unmeasured fraction
     * is not a zero one. That is the §4 meta-rule applied to a manifest
     * field, and the same absent-is-not-zero discipline the writer follows
     * for the fault fields.
     */
    private static GateResult gateBaselineErrorRate(JsonNode m) {
        String scenario = m.path("scenario").asText("");
        if (!"baseline".equals(scenario)) {
            // R7 (F6): errors after the mark are the fault's evidence (D15/F52,
            // N1); errors before it mean no steady state when the fault hit.
            JsonNode pre = m.get("pre_mark_non_committed_rate");
            if (pre == null || !pre.isNumber()) {
                return GateResult.fail("baseline_error_rate",
                        "'" + scenario + "' run carries no numeric pre_mark_non_committed_rate"
                                + " — an unmeasured pre-fault fraction is not a zero one");
            }
            double rate = pre.asDouble();
            return rate < BASELINE_ERROR_RATE_MAX
                    ? GateResult.pass("baseline_error_rate", String.format(
                            "%.2f%% of ops before the fault did not commit (< %.0f%%)",
                            rate * 100, BASELINE_ERROR_RATE_MAX * 100))
                    : GateResult.fail("baseline_error_rate", String.format(
                            "%.2f%% of ops before the fault did not commit (>= %.0f%%) —"
                                    + " no steady state when the fault hit",
                            rate * 100, BASELINE_ERROR_RATE_MAX * 100));
        }
        // The fraction status judges (R7): measurement window, UNSENT included.
        JsonNode er = m.get("non_committed_rate");
        if (er == null && "hotstuff".equals(m.path("system").asText(""))) {
            return GateResult.skip("baseline_error_rate",
                    "hotstuff's upstream client counts no failed operation, so its manifest has"
                            + " no non_committed_rate — read summary.txt and logs/client.log");
        }
        if (er == null || er.isNull() || !er.isNumber()) {
            return GateResult.fail("baseline_error_rate",
                    "manifest carries no numeric non_committed_rate — an unmeasured fraction"
                            + " is not a zero one (§4 meta-rule)");
        }
        double rate = er.asDouble();
        return rate < BASELINE_ERROR_RATE_MAX
                ? GateResult.pass("baseline_error_rate",
                        String.format("%.2f%% of ops did not commit (< %.0f%%)",
                                rate * 100, BASELINE_ERROR_RATE_MAX * 100))
                : GateResult.fail("baseline_error_rate",
                        String.format("%.2f%% of ops did not commit on a BASELINE run (>= %.0f%%) —"
                                        + " this is not a steady-state measurement",
                                rate * 100, BASELINE_ERROR_RATE_MAX * 100));
    }

    /**
     * 1.4 (M5): the writer records {@code events_dropped} (F70) and no gate
     * read it. A fault run's failover number rests on its event log: drops
     * with no failover resolved cannot tell "never recovered" from "we lost
     * the record". Drops after a captured recovery leave the number real.
     * A missing count FAILs (absent is not zero); a baseline keeps no log.
     */
    private static GateResult gateEventLog(JsonNode m) {
        if ("baseline".equals(m.path("scenario").asText(""))) {
            return GateResult.na("event_log", "baseline run — no event log is kept");
        }
        JsonNode dropped = m.get("events_dropped");
        if (dropped == null || !dropped.isNumber()) {
            return GateResult.fail("event_log", "fault run carries no numeric events_dropped —"
                    + " an unmeasured drop count is not a zero one (§4 meta-rule)");
        }
        long n = dropped.asLong();
        if (n == 0) return GateResult.pass("event_log", "no event dropped");
        JsonNode failover = m.get("failover_ms");
        return failover != null && failover.isNumber()
                ? GateResult.pass("event_log", n + " event(s) dropped after the recovery was"
                        + " recorded — the failover number stands")
                : GateResult.fail("event_log", n + " event(s) dropped and no failover resolved —"
                        + " 'never recovered' and 'evidence lost' look the same (F70)");
    }

    /** Gate 5 (§4.5): warmup-tail vs measurement-head throughput must agree
     *  within the (provisional) threshold — a run still ramping when
     *  measurement began is not at steady state. */
    private static GateResult gateConvergence(Path dir, JsonNode m, String system) throws IOException {
        if (hasNoThroughputSeries(system)) {
            return GateResult.skip("convergence",
                    "hotstuff has no per-second series — the analyzer's warmup window"
                            + " (NEXT-4b) is the equivalent discard");
        }
        int warmup = m.path("warmup_secs").asInt(0);
        int duration = m.path("duration_secs").asInt(Integer.MAX_VALUE);
        if (warmup < 1) {
            return GateResult.skip("convergence", "no warmup window to converge against");
        }
        if (!"baseline".equals(m.path("scenario").asText(""))) {
            // F-S7 (PLAN 2.5): what a fault does to throughput is not a ramp;
            // judge [warmup, mark), as rate_adherence does.
            JsonNode mark = m.get("fault_injected_at_ms");
            if (mark == null || !mark.isNumber()) {
                return GateResult.fail("convergence",
                        "fault run without a mark — no pre-fault window to judge (R8)");
            }
            duration = (int) Math.min(duration, mark.asLong() / 1_000);
            if (duration <= warmup) {
                // Review B-S N3: the head holds whole seconds before the mark;
                // with none after the warmup there is nothing to compare.
                return GateResult.fail("convergence", String.format(
                        "fault mark at %.1f s leaves no whole second between the warmup's end"
                                + " (%d s) and the fault — no pre-fault window to judge",
                        mark.asLong() / 1000.0, warmup));
            }
        }
        // Last up-to-60 s of warmup vs first up-to-60 s of measurement.
        double tail = mean(throughputWindow(dir, Math.max(0, warmup - 60), warmup));
        double head = mean(throughputWindow(dir, warmup, Math.min(duration, warmup + 60)));
        if (tail <= 0) {
            return GateResult.fail("convergence",
                    "warmup-tail throughput is zero — the system had not started committing");
        }
        double rel = Math.abs(head - tail) / tail;
        return rel <= CONVERGENCE_MAX_REL_DIFF
                ? GateResult.pass("convergence",
                        String.format("tail %.1f vs head %.1f ops/s (%.1f%% diff)", tail, head, rel * 100))
                : GateResult.fail("convergence",
                        String.format("tail %.1f vs head %.1f ops/s (%.1f%% > %.0f%%) — still ramping",
                                tail, head, rel * 100, CONVERGENCE_MAX_REL_DIFF * 100));
    }

    /**
     * Gate 4b (§4.4, P4.5): no UNEXPECTED container restart during the run.
     * A restart means the run measured a different cluster than it believed
     * it was measuring — the stationarity assumption every comparison rests
     * on, silently broken.
     *
     * <p>"Unexpected" has to be read against the SCENARIO, which is why this
     * gate could not simply count events: a fault run's own `kill` produces a
     * die/stop event BY DESIGN, and counting it would fail exactly the runs
     * the campaign exists to produce. So a BASELINE tolerates no die/kill at
     * all, while a fault run tolerates them and instead uses their presence
     * as evidence — which is the same audit doing double duty as gate 3's
     * kill witness for the systems that have no server metrics (F41).
     * A kill run holds exactly its own kills (CR-2): one container dead for
     * leader_kill, two for double_kill. Anything more is a failure that the
     * experiment did not cause. The other faults (netem, iptables, stress-ng)
     * kill nothing, so there any death is one (CR-15).
     */
    private static GateResult gateContainerRestarts(Path dir, JsonNode m) throws IOException {
        Path events = dir.resolve("events");
        if (!Files.isDirectory(events)) {
            return GateResult.skip("container_restarts",
                    "no events/ dir — the docker-events audit did not run for this cell");
        }
        // CR-3: the collector writes one file per node it could read, empty
        // when nothing happened there.
        int nodes = m.path("cluster_size").asInt(0);
        long audited;
        try (var files = Files.list(events)) {
            audited = files.count();
        }
        if (nodes < 1 || audited < nodes) {
            return GateResult.fail("container_restarts", nodes < 1
                    ? "the manifest has no cluster_size, so the docker-events audit cannot be"
                            + " checked for missing nodes"
                    : "the docker-events audit has " + audited + " of " + nodes + " node files —"
                            + " a node that could not be read is not a quiet one (§4 meta-rule)");
        }
        List<String> disruptive = new ArrayList<>();
        List<String> dead = new ArrayList<>();
        try (var walk = Files.list(events)) {
            for (Path f : (Iterable<Path>) walk::iterator) {
                for (String line : Files.readAllLines(f)) {
                    // `die` covers both a kill and a crash; `restart` is
                    // docker's own restart-policy action. `stop` during
                    // teardown is expected and is outside the run window.
                    // A line is "<time> <container> <action>" (RemoteLogs).
                    String[] event = line.strip().split(" ", 3);
                    if (event.length < 3) continue;
                    if (List.of("die", "restart", "oom").contains(event[2])) {
                        disruptive.add(f.getFileName() + ": " + line.strip());
                    }
                    if (event[2].equals("die")) dead.add(event[1]);
                }
            }
        }
        String scenario = m.path("scenario").asText("");
        if ("baseline".equals(scenario)) {
            return disruptive.isEmpty()
                    ? GateResult.pass("container_restarts", "no container died during the run")
                    : GateResult.fail("container_restarts",
                            "a BASELINE run must disturb nothing, but "
                                    + disruptive.size() + " container event(s) say otherwise: "
                                    + disruptive.get(0));
        }
        int kills = switch (scenario) {
            case "leader_kill" -> 1;
            case "double_kill" -> 2;
            case "packet_loss", "network_partition", "slow_node" -> 0;   // CR-15
            default -> -1;
        };
        if (kills < 0) {
            return GateResult.fail("container_restarts",
                    "unknown scenario '" + scenario + "' — no count of deaths to hold it to");
        }
        if (kills == 0 && disruptive.isEmpty()) {
            return GateResult.pass("container_restarts",
                    "no container died during the run, as " + scenario + " expects");
        }
        if (disruptive.isEmpty()) {
            return GateResult.fail("container_restarts",
                    "a kill run with NO container event — the audit corroborates no"
                            + " kill, so what was measured may be an undisturbed cluster");
        }
        String found = String.join("; ", disruptive);
        if (disruptive.size() != kills || dead.stream().distinct().count() != kills) {
            return GateResult.fail("container_restarts",
                    scenario + " kills " + kills + " container(s) and nothing else may die, restart"
                            + " or run out of memory, but the audit shows: " + found);
        }
        return GateResult.pass("container_restarts",
                disruptive.size() + " container event(s), expected for this scenario: " + found);
    }

    /**
     * Gate 12 (PLAN 1.9): the run's nodes are the hardware that
     * scripts/node_facts.sh recorded at apply time. FAIL when a node's
     * fingerprint differs, was not read, or was not recorded, when the
     * record exists but cannot be read (on any environment), and when a
     * cloud run has no record (it cannot show its hardware). NA when no
     * record can exist (Compose) or the run has no fingerprints (HotStuff,
     * older manifests).
     */
    static GateResult gateHwFingerprint(JsonNode m) {
        final String g = "hw_fingerprint";
        if (m.path("hw_fingerprint_record_error").isTextual()) {
            return GateResult.fail(g, "the apply-time record cannot be read: "
                    + m.path("hw_fingerprint_record_error").asText());
        }
        JsonNode run = m.path("hw_fingerprint");
        JsonNode record = m.path("hw_fingerprint_record");
        if (!run.isObject()) {
            return GateResult.na(g, "the manifest has no hw_fingerprint");
        }
        if (!record.isObject()) {
            return List.of("aws", "hetzner").contains(m.path("environment").asText())
                    ? GateResult.fail(g, "no apply-time record: run scripts/node_facts.sh after"
                            + " the apply, before the first run")
                    : GateResult.na(g, "no apply-time record in environment "
                            + m.path("environment").asText("(none)"));
        }
        List<String> bad = new ArrayList<>();
        run.fieldNames().forEachRemaining(node -> {
            String now = run.path(node).asText(null);
            String then = record.path(node).asText(null);
            if (now == null || then == null || !now.equals(then)) {
                bad.add("node " + node + ": " + now + " (run) vs " + then + " (record)");
            }
        });
        return bad.isEmpty()
                ? GateResult.pass(g, run.size() + " node(s) match the apply-time record")
                : GateResult.fail(g, String.join("; ", bad));
    }

    // ---- gates that need metrics/ (SKIP until M5.4; FAIL on empty series) ----

    private static GateResult gateLoadgenCpu(Path dir, boolean hasMetrics) throws IOException {
        if (!hasMetrics) return GateResult.skip("loadgen_cpu", "no metrics/ dir (PrometheusExporter M5.4 not run)");
        List<double[]> s = metricValues(dir, "loadgen_cpu");
        if (s.isEmpty()) return GateResult.fail("loadgen_cpu",
                "metrics/ present but loadgen_cpu series empty — broken retrieval (§4 meta-rule)");
        double max = s.stream().mapToDouble(v -> v[1]).max().orElse(0);
        return max < LOADGEN_CPU_MAX
                ? GateResult.pass("loadgen_cpu", String.format("peak %.1f%% < %.0f%%", max * 100, LOADGEN_CPU_MAX * 100))
                : GateResult.fail("loadgen_cpu",
                        String.format("peak %.1f%% ≥ %.0f%% — the instrument was the bottleneck",
                                max * 100, LOADGEN_CPU_MAX * 100));
    }

    private static GateResult gateSteal(String gate, String metric, Path dir, boolean hasMetrics)
            throws IOException {
        if (!hasMetrics) return GateResult.skip(gate, "no metrics/ dir (M5.4 not run)");
        List<double[]> s = metricValues(dir, metric);
        if (s.isEmpty()) return GateResult.fail(gate,
                "metrics/ present but " + metric + " series empty — broken retrieval (§4 meta-rule)");
        double max = s.stream().mapToDouble(v -> v[1]).max().orElse(0);
        return max < STEAL_MAX
                ? GateResult.pass(gate, String.format("peak steal %.2f%% < %.0f%%", max * 100, STEAL_MAX * 100))
                : GateResult.fail(gate,
                        String.format("peak steal %.2f%% ≥ %.0f%% — CPU steal (dedicated vCPU violated)",
                                max * 100, STEAL_MAX * 100));
    }

    /** Gate 6 (§4.6, D35): chrony keeps the kernel's offset at 0, so the sync
     *  flag and chrony's own error estimate must also be there and be good. */
    private static GateResult gateClock(Path dir, boolean hasMetrics) throws IOException {
        String gate = "clock_discipline";
        if (!hasMetrics) return GateResult.skip(gate, "no metrics/ dir (M5.4 not run)");
        for (String name : List.of("clock_offset", "clock_sync", "clock_est_error")) {
            if (metricValues(dir, name).isEmpty()) return GateResult.fail(gate,
                    "metrics/ present but " + name + " series empty — broken retrieval (§4 meta-rule)");
        }
        long notSynced = metricValues(dir, "clock_sync").stream().filter(v -> v[1] != 1).count();
        if (notSynced > 0) return GateResult.fail(gate,
                notSynced + " clock_sync samples are not 1 — a kernel clock was not synchronised");
        double offset = maxAbs(dir, "clock_offset");
        double error = maxAbs(dir, "clock_est_error");
        String detail = String.format("max |offset| %.3f ms, max estimated error %.3f ms",
                offset * 1000, error * 1000);
        return Math.max(offset, error) < CLOCK_OFFSET_MAX_S
                ? GateResult.pass(gate, detail + ", both < 5 ms; every clock synchronised")
                : GateResult.fail(gate, detail + ", limit 5 ms — cross-node alignment suspect");
    }

    private static double maxAbs(Path dir, String metric) throws IOException {
        return metricValues(dir, metric).stream().mapToDouble(v -> Math.abs(v[1])).max().orElse(0);
    }

    /**
     * Gate 3 (§4.3): for a fault run, a corroborating series must move
     * in [mark, mark + 60 s]. Only AFTER the mark (F-S8, PLAN 2.5): with a
     * window of ±60 s a 40 s run is covered end to end, and on the fake
     * cloud a round that a host stall caused 8 s before the kill
     * "corroborated" it. The 5 ms clock gate bounds the skew between the
     * Prometheus timestamps and the loadgen's mark. The corroboration source is
     * PER-SYSTEM (F41) — the same window rule, different witness:
     *  - etcd: etcd_leader_chg counter increments (a real re-election);
     *  - tendermint: cmt_rounds rises (a height needed extra
     *    rounds — a healthy chain sits at round 0). A GAUGE (the current
     *    round, 1.1/M2): a recovered chain reads 0 -> 2 -> 0; OR
     *    cmt_missing_vals stays raised in one series for at least
     *    {@value #MISSING_VALIDATOR_MIN_SAMPLES} consecutive samples (a
     *    validator signed no commit). The second is needed (F-S5, PLAN 2.5):
     *    an extra round after a kill lasts less than one 5 s scrape, so no
     *    cmt_rounds sample saw one, while missing_validators stays 1 from
     *    the kill to the end. ONE sample is not enough (review B-S M1): two
     *    no-fault baselines showed single noisy samples of 1;
     *  - kraft/kafka_zk: kafka_urp rises (replication degraded —
     *    the broker-fault signature the F6 dashboards read);
     *  - paxos/epaxos/hotstuff: NO server-side metric exists (documented
     *    §2/§7 limitation; the preregistered F26 wedge changes no leader BY
     *    DESIGN) → honest SKIP naming the future source (docker-events,
     *    P4.5) — an evaluated FAIL would misdiagnose the instrumentation
     *    gap as a fault-targeting bug.
     * node_up (node_exporter liveness) is NOT a witness (CR-27): no scenario
     * stops a VM, a `docker kill` never silences the host's node_exporter,
     * and in 6 of 243 real runs it read 0 with every VM up.
     * Every witness is a CHANGE at the fault (CR-1, {@link #movesInWindow}):
     * partitions that were under-replicated before the fault say nothing
     * about it. A witness series that is missing FAILs as broken retrieval,
     * unless CometBFT's other one moved.
     * Baseline runs: N/A. A fault run with a present-but-unmoved witness is
     * the run analyse.py must reclassify, never average in.
     */
    private static GateResult gateFaultGroundTruth(Path dir, JsonNode m, String system,
                                                   boolean hasMetrics) throws IOException {
        JsonNode mark = m.get("fault_injected_at_ms");
        if (mark == null || mark.isNull()) {
            // F50: an absent mark means one of two OPPOSITE things, and only
            // the scenario tells them apart — a baseline run has nothing to
            // corroborate, while a FAULT run with no mark is one whose
            // injection never fired (it threw, or stalled past the runner's
            // join). Judging by the mark alone reported the second as
            // "baseline run — N/A" and waved it through as valid. Anything
            // not explicitly baseline fails closed here.
            String scenario = m.path("scenario").asText("");
            if ("baseline".equals(scenario)) {
                return GateResult.na("fault_ground_truth",
                        "baseline run (no fault injected) — N/A");
            }
            return GateResult.fail("fault_ground_truth",
                    "'" + scenario + "' run carries NO fault mark — the injection never fired"
                            + " (or stalled); the run is void as a fault cell, not a baseline");
        }
        String witness = switch (system) {
            case "etcd" -> "etcd_leader_chg";
            case "tendermint" -> "cmt_rounds";
            case "kraft", "kafka_zk" -> "kafka_urp";
            case "paxos", "epaxos", "hotstuff" -> null;
            default -> "";
        };
        if (witness == null) {
            // F41 said this had to wait for P4.5; P4.5 is here. paxi and
            // hotstuff expose no server metrics at all, so the events audit
            // is their ONLY possible witness — and for a kill it is a better
            // one than any gauge, because it observes the process dying
            // rather than inferring it.
            String scenario = m.path("scenario").asText("");
            if (List.of("packet_loss", "network_partition", "slow_node").contains(scenario)) {
                // CR-15: these kill nothing, so the audit cannot show them.
                return GateResult.skip("fault_ground_truth",
                        system + " exposes no server-side metrics, and the docker-events audit"
                                + " cannot show a " + scenario + " — the run holds no evidence"
                                + " that the fault was applied");
            }
            Path events = dir.resolve("events");
            if (!Files.isDirectory(events)) {
                return GateResult.skip("fault_ground_truth",
                        system + " exposes no server-side metrics, and no events/ audit was"
                                + " collected for this cell — nothing can corroborate the fault");
            }
            long died = 0;
            try (var walk = Files.list(events)) {
                for (Path f : (Iterable<Path>) walk::iterator) {
                    died += Files.readAllLines(f).stream()
                            .filter(l -> l.contains(" die") || l.contains(" kill")).count();
                }
            }
            return died > 0
                    ? GateResult.pass("fault_ground_truth",
                            "corroborated by the docker-events audit (" + died
                                    + " die/kill event(s)) — " + system + " has no server"
                                    + " metrics, so this IS its ground truth")
                    : GateResult.fail("fault_ground_truth",
                            system + "'s events audit shows no container dying — the fault"
                                    + " did not land where the run says it did");
        }
        if (witness.isEmpty()) {
            return GateResult.fail("fault_ground_truth",
                    "unknown system '" + system + "' — no corroboration source defined");
        }
        if (!hasMetrics) return GateResult.skip("fault_ground_truth", "no metrics/ dir (M5.4 not run)");
        // The mark is ms since RUN START; metric t_unix is epoch seconds
        // (runbook §5). Align them via the manifest's started_at.
        double faultEpochSec;
        try {
            faultEpochSec = java.time.Instant.parse(m.path("started_at").asText())
                    .plusMillis(mark.asLong()).toEpochMilli() / 1000.0;
        } catch (Exception e) {
            return GateResult.fail("fault_ground_truth",
                    "cannot align fault mark: unreadable started_at (" + e.getMessage() + ")");
        }
        if (movesInWindow(metricSamples(dir, witness), faultEpochSec, 1)) {
            return GateResult.pass("fault_ground_truth",
                    "corroborated (" + witness + " moved within 60 s after the mark)");
        }
        boolean comet = system.equals("tendermint");
        if (comet && movesInWindow(metricSamples(dir, "cmt_missing_vals"), faultEpochSec,
                MISSING_VALIDATOR_MIN_SAMPLES)) {
            return GateResult.pass("fault_ground_truth",
                    "corroborated (cmt_missing_vals moved within 60 s after the mark)");
        }
        // A series that is not there is the meta-rule's empty-series FAIL; if
        // it is there but unmoved, it's a real reclassify.
        for (String series : comet ? List.of(witness, "cmt_missing_vals") : List.of(witness)) {
            if (metricValues(dir, series).isEmpty()) {
                return GateResult.fail("fault_ground_truth", "metrics/ present but " + series
                        + " series empty — broken retrieval (§4 meta-rule)");
            }
        }
        String named = comet
                ? "cmt_rounds movement and no cmt_missing_vals rise for "
                        + MISSING_VALIDATOR_MIN_SAMPLES + " samples"
                : witness + " movement";
        return GateResult.fail("fault_ground_truth", "no " + named + " within 60 s after the mark — "
                + "reclassify (the fault may not have hit the leader)");
    }

    // ---- IO helpers ----

    /** throughput.csv rows with warmup ≤ t < end, as ops values. */
    private static double[] throughputWindow(Path dir, int fromSec, int toSec) throws IOException {
        Path f = dir.resolve("throughput.csv");
        if (!Files.exists(f)) return new double[0];
        List<Double> vals = new ArrayList<>();
        for (String line : Files.readAllLines(f)) {
            line = line.strip();
            if (line.isEmpty()) continue;
            int comma = line.indexOf(',');
            if (comma < 0) continue;
            int t = Integer.parseInt(line.substring(0, comma).strip());
            if (t >= fromSec && t < toSec) {
                vals.add(Double.parseDouble(line.substring(comma + 1).strip()));
            }
        }
        return vals.stream().mapToDouble(Double::doubleValue).toArray();
    }

    /** metrics/&lt;name&gt;.csv → list of (t_unix, value); [] if file absent/empty.
     *  Header located; value = last column, t_unix = first.
     *  Public so the PrometheusExporter's own test can assert that what the
     *  exporter WRITES is what this checker READS — pinning the two halves
     *  of that contract separately is exactly how they drift apart. */
    public static List<double[]> metricValues(Path dir, String name) throws IOException {
        Path f = dir.resolve("metrics").resolve(name + ".csv");
        if (!Files.exists(f)) return List.of();
        List<String> lines = Files.readAllLines(f);
        List<double[]> out = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) { // skip header
            String line = lines.get(i).strip();
            if (line.isEmpty()) continue;
            String[] cols = line.split(",");
            if (cols.length < 2) continue;
            try {
                double t = Double.parseDouble(cols[0].strip());
                double v = Double.parseDouble(cols[cols.length - 1].strip());
                out.add(new double[]{t, v});
            } catch (NumberFormatException ignore) {
                // a non-numeric row (stray label) is not a sample; skip it.
            }
        }
        return out;
    }

    /**
     * Did one series move after the fault: {@code minSamples} consecutive
     * samples in [mark, mark + 60 s] above its reference? A series moves
     * WITHIN itself or not at all (M1). The
     * exporter writes series-major rows — every sample of node1, then every
     * sample of node2 — so comparing the first row to the last row compares
     * node1's earliest value to node3's latest. That is the exporter's
     * ordering, not the cluster's behaviour, and it is wrong in both
     * directions: it reads an increment where no node moved (different
     * resting values), and misses one where a node moved but another rests
     * higher and happens to be written first.
     * The reference is the series' last sample BEFORE the mark (F-S8): an
     * election ends ~1 s after the kill, so the first sample after the mark
     * may already carry the new value. With no sample before the mark, the
     * first one inside the window is the reference, so a value that is
     * already there when the series starts is not a move.
     */
    private static boolean movesInWindow(List<Sample> samples, double faultEpochSec,
                                         int minSamples) {
        Map<String, List<Sample>> bySeries = new LinkedHashMap<>();
        for (Sample s : samples) {
            bySeries.computeIfAbsent(s.series(), k -> new ArrayList<>()).add(s);
        }
        for (List<Sample> series : bySeries.values()) {
            series.sort(java.util.Comparator.comparingDouble(Sample::t));
            Double reference = null;
            int run = 0;
            for (Sample s : series) {
                if (s.t() < faultEpochSec) {
                    reference = s.value();
                } else if (inWindow(s.t(), faultEpochSec)) {
                    if (reference == null) reference = s.value();
                    run = s.value() > reference ? run + 1 : 0;
                    if (run >= minSamples) return true;
                }
            }
        }
        return false;
    }

    /** One CSV row with its series identity kept. {@link #metricValues}
     *  drops it, which is safe for the any-sample checks and fatal for
     *  the per-series check above. */
    private record Sample(double t, String series, double value) { }

    /** As {@link #metricValues}, but keeping the label column the exporter
     *  writes immediately before {@code value} (header
     *  {@code t_unix,t_iso,series,value}). A row too short to carry one
     *  belongs to a single unnamed series. */
    private static List<Sample> metricSamples(Path dir, String name) throws IOException {
        Path f = dir.resolve("metrics").resolve(name + ".csv");
        if (!Files.exists(f)) return List.of();
        List<String> lines = Files.readAllLines(f);
        List<Sample> out = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) { // skip header
            String line = lines.get(i).strip();
            if (line.isEmpty()) continue;
            String[] cols = line.split(",");
            if (cols.length < 2) continue;
            try {
                double t = Double.parseDouble(cols[0].strip());
                double v = Double.parseDouble(cols[cols.length - 1].strip());
                String series = cols.length >= 3 ? cols[cols.length - 2].strip() : "";
                out.add(new Sample(t, series, v));
            } catch (NumberFormatException ignore) {
                // a non-numeric row (stray label) is not a sample; skip it.
            }
        }
        return out;
    }

    private static boolean inWindow(double tEpochSec, double faultEpochSec) {
        return tEpochSec >= faultEpochSec && tEpochSec <= faultEpochSec + FAULT_WINDOW_MS / 1000.0;
    }

    private static double mean(double[] xs) {
        if (xs.length == 0) return 0;
        double s = 0;
        for (double x : xs) s += x;
        return s / xs.length;
    }

    /** JSON string escaping by Jackson: the report is assembled by hand like
     *  the manifest, and a quote or a tab in a gate detail would otherwise emit
     *  broken JSON that every downstream reader then fails on (F21's class, CR-25). */
    private static String json(String s) {
        return new String(JsonStringEncoder.getInstance().quoteAsString(s));
    }

    private static void writeReport(Path dir, Report r) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"valid\": ").append(r.valid()).append(",\n");
        sb.append("  \"passed\": ").append(r.count(State.PASS)).append(",\n");
        sb.append("  \"failed\": ").append(r.count(State.FAIL)).append(",\n");
        sb.append("  \"skipped\": ").append(r.count(State.SKIP)).append(",\n");
        sb.append("  \"not_applicable\": ").append(r.count(State.NA)).append(",\n");
        sb.append("  \"gates\": [\n");
        for (int i = 0; i < r.gates().size(); i++) {
            GateResult g = r.gates().get(i);
            GateSpec spec = GATE_SPECS.get(g.gate());
            sb.append("    {\"gate\": \"").append(g.gate())
              .append("\", \"state\": \"").append(g.state())
              .append("\", \"detail\": \"").append(json(g.detail()))
              .append("\", \"threshold\": ")
              .append(spec == null || spec.threshold() == null
                      ? "null" : "\"" + json(spec.threshold()) + "\"")
              .append(", \"reference\": ")
              .append(spec == null ? "null" : "\"" + json(spec.reference()) + "\"")
              // Only a FAIL needs triage guidance; attaching it to every PASS
              // would bury the one case a reader must act on.
              .append(g.state() == State.FAIL && spec != null
                      ? ", \"check_before_believing\": \"" + json(spec.falsePositives()) + "\""
                      : "")
              .append("}").append(i < r.gates().size() - 1 ? "," : "").append("\n");
        }
        sb.append("  ]\n}\n");
        Files.writeString(dir.resolve("validity.json"), sb.toString());
    }
}
