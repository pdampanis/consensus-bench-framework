package gr.thesis.bench.campaign;

import gr.thesis.bench.core.Scenario;
import gr.thesis.bench.core.SystemUnderTest;
import gr.thesis.bench.results.CsvResultsWriter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * M3.3-full: the matrix executor for ONE system block — the campaign's
 * execution unit (EXECUTION_AND_COST_MODEL: one system under test at a
 * time, serial blocks on shared per-phase infra; a "phase" is just the
 * operator running these blocks in sequence). Generates every cell spec
 * (scenarios x rates x conflicts x n repetitions), shuffles WITHIN the
 * block with a SEEDED Random (methodology §1 randomization — the seed is
 * logged so the order itself is reproducible), skips cells whose
 * manifest already says {@code "status": "complete"} (resume = rerun the
 * same command; path identity IS run identity), and on a cell failure
 * records it to {@code campaign-log.jsonl} and CONTINUES — an invalid
 * cell is rerun by hand, never silently hidden and never allowed to
 * abort the night's remaining cells. Only a systemic fault stops the
 * block: the N-7 breaker ({@link #breakerReason}), exit code 2.
 *
 * Run-id convention (from the M0 evidence tree, where rate lives in the
 * runId because it is NOT a path segment): {@code rate<R>r<NN>} for
 * fixed-rate cells, {@code satr<NN>} for saturation cells — [a-z0-9]+
 * as the open F21 requires.
 *
 * Sweep rates are INPUTS here, not derived: the runbook's 25/50/75%
 * points come from the measured saturation of a prior sat block — the
 * operator (or a later wrapper) feeds them in. Failover distributions:
 * pass scenarios=[LEADER_KILL] reps>=30 as its own block (runbook §3).
 */
public final class MatrixRunner {

    private static final Logger log = LoggerFactory.getLogger(MatrixRunner.class);

    /**
     * One system block. Durations default to the campaign shape
     * (180 s warmup + 300 s measurement) via {@link #block}.
     *
     * @param lossPercents packet-loss severities to sweep (D14: 5% and 30%).
     *        Applied ONLY to PACKET_LOSS cells — expanding every scenario
     *        over a factor it does not have would silently duplicate the
     *        entire block.
     */
    public record Block(SystemUnderTest system, int clusterSize, List<Scenario> scenarios,
                        List<Long> rates, List<Double> conflicts, List<Integer> lossPercents,
                        int repetitions, long seed,
                        int durationSecs, int warmupSecs, int faultAtSecs, int window,
                        int valueSizeBytes, boolean rotateLeaderlessTarget,
                        Path out, Path inventoryFile, String sshUser) {
        public Block {
            if (scenarios.isEmpty() || rates.isEmpty() || conflicts.isEmpty()
                    || repetitions < 1) {
                throw new IllegalArgumentException(
                        "a block needs >=1 scenario, rate, conflict and repetition");
            }
            if (scenarios.contains(Scenario.PACKET_LOSS) && lossPercents.isEmpty()) {
                throw new IllegalArgumentException(
                        "a PACKET_LOSS block needs at least one severity (D14 sweeps 5 and 30)");
            }
        }
    }

    /** D14's preregistered severity sweep: 5% tests the "modest degradation,
     *  continued availability" prediction; 30% probes where degradation turns
     *  qualitative. Both directions are preregistered in
     *  METRICS_AND_SOURCES before any run — changing them after seeing data
     *  would void the preregistration. */
    public static final List<Integer> DEFAULT_LOSS_PERCENTS = List.of(5, 30);

    /** Campaign-default block: 180 s warmup + 300 s measurement, fault 60 s
     *  into the measurement window (runbook §3, F21 valsize 1024). */
    public static Block block(SystemUnderTest system, int clusterSize,
                              List<Scenario> scenarios, List<Long> rates,
                              List<Double> conflicts, int repetitions, long seed,
                              Path out, Path inventoryFile, String sshUser) {
        return new Block(system, clusterSize, scenarios, rates, conflicts,
                DEFAULT_LOSS_PERCENTS, repetitions,
                seed, 480, 180, 240, 200, 1024, false, out, inventoryFile, sshUser);
    }

    /**
     * The failover-distribution block (D15.4, runbook §3): 180 s warmup +
     * 180 s measurement with the fault 60 s in, repeated >=30 times, because
     * a DISTRIBUTION rather than a mean is the object of interest for F4.
     *
     * <p>Both shapes inject at the same absolute instant (t = 240 s);
     * {@code faultAtSecs} counts from RUN start, warmup included. What
     * differs is post-fault observation — 120 s here against the standard
     * block's 240 s — and 120 s is twice the ±60 s recovery window
     * methodology §4.3 asks for, ample for sub-second Raft re-election and
     * equally conclusive for the preregistered paxi wedge. At ~2 min saved
     * per trial that is ~7 h of cluster time across the campaign.
     *
     * <p>Leaderless targeting ROTATES here and only here (D15.5): the n=5
     * fault cells keep replica 0 so each cell is reproducible from its
     * config_hash, while these trials sweep every replica so the
     * distribution TESTS the leaderless-symmetry assumption instead of
     * asserting it.
     */
    public static Block failoverBlock(SystemUnderTest system, int clusterSize, long rate,
                                      int repetitions, long seed,
                                      Path out, Path inventoryFile, String sshUser) {
        return new Block(system, clusterSize, List.of(Scenario.LEADER_KILL),
                List.of(rate), List.of(0.0), DEFAULT_LOSS_PERCENTS, repetitions,
                seed, 360, 180, 240, 200, 1024, true, out, inventoryFile, sshUser);
    }

    /** The seam the tests drive; production passes RemoteRunner::run. */
    @FunctionalInterface
    public interface CellRunner {
        void run(RemoteRunner.Spec spec) throws Exception;
    }

    /** @param aborted the breaker tripped. Usually that leaves cells not
     *  attempted, but it is also true when it trips on the block's last
     *  cell: the ceiling was crossed either way, and the exit code says so. */
    public record Summary(int ran, int skipped, int failed, boolean aborted) {
        /** The process exit code: 2 when the breaker stopped the block, so a
         *  wrapper or a watchdog learns it from {@code $?} alone. */
        public int exitCode() {
            return aborted ? 2 : 0;
        }
    }

    /** N-7's ceilings: 3 failures back to back mean the fault is systemic,
     *  not the cell; above 25 % of at least 8 ATTEMPTED cells (resume skips
     *  are not attempts), the block is not worth finishing. */
    static final int MAX_CONSECUTIVE_FAILURES = 3;
    static final int RATIO_MIN_ATTEMPTS = 8;
    static final double MAX_FAILURE_RATIO = 0.25;

    /**
     * The money guard (N-7). A failed cell is recorded and the block goes
     * on, which is right for one bad cell and wrong for a systemic fault (a
     * broken SSH key, a full disk, a missing image): that fails EVERY cell,
     * and the block would cycle clusters for hours, billing and producing
     * nothing. Stopping loses no data: every completed cell is on disk, and
     * rerunning the same command resumes past it.
     *
     * <p>Only a thrown exception is a failure here. A run whose manifest
     * says {@code "status": "failed"} (for example the Paxi wedge) returned
     * normally, so it counts as "ran": its data is honest, only its verdict
     * is negative.
     *
     * @return the reason the block must stop, or null when it may go on
     */
    static String breakerReason(int consecutiveFailures, int failed, int attempted) {
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            return consecutiveFailures + " consecutive cells failed (limit "
                    + MAX_CONSECUTIVE_FAILURES + "): a systemic fault, not a bad cell";
        }
        if (attempted >= RATIO_MIN_ATTEMPTS && failed > attempted * MAX_FAILURE_RATIO) {
            return failed + " of " + attempted + " attempted cells failed (more than "
                    + Math.round(MAX_FAILURE_RATIO * 100) + " %)";
        }
        return null;
    }

    /** Every cell of the block, in seeded-shuffled execution order. */
    public static List<RemoteRunner.Spec> specs(Block b) {
        List<RemoteRunner.Spec> out = new ArrayList<>();
        for (Scenario scenario : b.scenarios()) {
            for (long rate : b.rates()) {
                for (double conflict : b.conflicts()) {
                    // Severity is a factor of PACKET_LOSS alone (D14). Every
                    // other scenario expands over the singleton 0, so the
                    // block size is unchanged for them.
                    List<Integer> losses = scenario == Scenario.PACKET_LOSS
                            ? b.lossPercents() : List.of(0);
                    for (int loss : losses) {
                        for (int rep = 1; rep <= b.repetitions(); rep++) {
                            String runId = (rate > 0 ? "rate" + rate : "sat")
                                    + String.format("r%02d", rep);
                            // D15.5: plain modulo rotation, not a seeded
                            // random draw. Both are reproducible, but at 30
                            // trials over 3 replicas this gives EXACTLY 10
                            // each while a random draw gives something like
                            // 15/8/7 — and the whole point of rotating is to
                            // test the symmetry assumption, which an
                            // unbalanced sample tests worse.
                            int leaderless = b.rotateLeaderlessTarget()
                                    ? (rep - 1) % b.clusterSize() : 0;
                            out.add(new RemoteRunner.Spec(b.system(), scenario, b.clusterSize(),
                                    rate, b.durationSecs(), b.warmupSecs(), b.window(),
                                    b.valueSizeBytes(), conflict, b.faultAtSecs(), loss,
                                    leaderless, b.out(), runId, b.inventoryFile(), b.sshUser()));
                        }
                    }
                }
            }
        }
        Collections.shuffle(out, new Random(b.seed()));
        return out;
    }

    /**
     * Serialize the resolved simulation to {@code <out>/<system>/simulation.json}
     * (D12's publishable half). Local paths, the inventory file and the SSH
     * user are deliberately EXCLUDED: a simulation is the EXPERIMENT, not the
     * machine that ran it, and a spec carrying someone's home directory is
     * neither citable nor comparable across reruns.
     *
     * <p>Fails CLOSED when a DIFFERENT spec already sits there. That is what
     * links a cell to its spec without threading a hash through every
     * manifest: the link is structural (cells live under the spec's
     * directory), and it is only trustworthy if the file cannot be quietly
     * replaced beneath results it does not describe. Re-running the SAME
     * block writes identical bytes, so resume is unaffected — which is the
     * behaviour to preserve, because resume is a rerun of the same command.
     */
    public static void writeSimulationSpec(Block b) throws IOException {
        Path dir = b.out().resolve(b.system().name().toLowerCase());
        Files.createDirectories(dir);
        Path file = dir.resolve("simulation.json");
        String json = simulationJson(b);
        if (Files.exists(file)) {
            String existing = Files.readString(file);
            if (!existing.equals(json)) {
                throw new IllegalStateException(file + " already describes a DIFFERENT"
                        + " simulation. The cells under it were produced by that one, so"
                        + " overwriting it would leave them describing an experiment that"
                        + " never ran. Use a fresh --out, or delete the tree deliberately."
                        + "\n--- on disk ---\n" + existing + "\n--- would write ---\n" + json);
            }
            return;
        }
        Files.writeString(file, json);
        log.info("simulation spec -> {}", file);
    }

    /** Insertion-ordered by hand rather than reflected, so the published
     *  artifact's field order is a decision and not a refactor away from
     *  changing. */
    static String simulationJson(Block b) {
        return """
                {
                  "system": "%s",
                  "cluster_size": %d,
                  "scenarios": [%s],
                  "rates_ops_s": [%s],
                  "conflict_ratios": [%s],
                  "loss_percents": [%s],
                  "repetitions": %d,
                  "seed": %d,
                  "duration_secs": %d,
                  "warmup_secs": %d,
                  "fault_at_secs": %d,
                  "window": %d,
                  "value_size_bytes": %d,
                  "rotate_leaderless_target": %b,
                  "harness_version": "%s"
                }
                """.formatted(
                b.system().name().toLowerCase(), b.clusterSize(),
                b.scenarios().stream().map(x -> "\"" + x.name().toLowerCase() + "\"")
                        .collect(java.util.stream.Collectors.joining(", ")),
                b.rates().stream().map(String::valueOf)
                        .collect(java.util.stream.Collectors.joining(", ")),
                b.conflicts().stream().map(String::valueOf)
                        .collect(java.util.stream.Collectors.joining(", ")),
                b.lossPercents().stream().map(String::valueOf)
                        .collect(java.util.stream.Collectors.joining(", ")),
                b.repetitions(), b.seed(), b.durationSecs(), b.warmupSecs(),
                b.faultAtSecs(), b.window(), b.valueSizeBytes(),
                b.rotateLeaderlessTarget(), CsvResultsWriter.harnessVersion());
    }

    /** A cell is complete when its manifest says so — the resume check. */
    static boolean alreadyComplete(RemoteRunner.Spec spec) {
        Path manifest = new CsvResultsWriter.RunIdentity(spec.system(), spec.scenario(),
                spec.clusterSize(), spec.conflictRatio(), spec.packetLossPercent(),
                spec.runId())
                .dir(spec.out()).resolve("manifest.json");
        try {
            return Files.exists(manifest)
                    && Files.readString(manifest).contains("\"status\": \"complete\"");
        } catch (Exception e) {
            // An unreadable manifest is not evidence of completion.
            log.warn("could not read {} — treating the cell as NOT complete: {}",
                    manifest, e.toString());
            return false;
        }
    }

    /**
     * S4.1 — the per-simulation JOURNAL, shaped after Chaos Toolkit's run
     * journal (status, start/end/duration, per-activity results, rollbacks,
     * and a `deviated` flag). Until now the block recorded ONLY failures, in
     * campaign-log.jsonl, which meant a reader could not tell "skipped on
     * resume" from "never attempted" — and after an 11-hour block that is
     * exactly the question they have.
     *
     * <p>One line per cell, appended as it finishes, so a block killed
     * halfway still leaves an accurate record of what it did. JSONL rather
     * than one JSON document for the same reason: an interrupted write costs
     * the last line, not the file.
     */
    private static void journal(Path out, String cell, String outcome, Instant started,
                                String detail) {
        try {
            Files.createDirectories(out);
            Files.writeString(out.resolve("journal.jsonl"),
                    "{\"t\":\"" + Instant.now() + "\",\"cell\":\"" + cell
                            + "\",\"outcome\":\"" + outcome
                            + "\",\"duration_s\":"
                            + java.time.Duration.between(started, Instant.now()).toSeconds()
                            + ",\"detail\":\"" + escape(detail) + "\"}\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception io) {
            log.error("could not append to journal.jsonl: {}", io.toString());
        }
    }

    /** A JSON string body: backslash and quote escaped, CR/LF flattened to
     *  a space (one record per line), and every other character below
     *  U+0020 written as a backslash-u escape, which JSON requires. */
    private static String escape(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n', '\r' -> out.append(' ');
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    public static Summary run(Block b, CellRunner runner, boolean dryRun) throws Exception {
        List<RemoteRunner.Spec> specs = specs(b);
        if (!dryRun) {
            // Before any cell runs: the spec that produced them, on disk.
            writeSimulationSpec(b);
        }
        log.info("block {} size={}: {} cells, seed={} (order is reproducible){}",
                b.system(), b.clusterSize(), specs.size(), b.seed(),
                dryRun ? " — DRY RUN, executing nothing" : "");
        int ran = 0, skipped = 0, failed = 0, consecutiveFailures = 0;
        String abortReason = null;
        for (RemoteRunner.Spec spec : specs) {
            // Mirrors RunIdentity.dir()'s segments, severity included (D14) —
            // otherwise two severities log and fail under the same cell name.
            String cell = spec.system() + "/" + spec.scenario() + "/size" + spec.clusterSize()
                    + (spec.conflictRatio() > 0 ? "/c" + Math.round(spec.conflictRatio() * 100) : "")
                    + (spec.packetLossPercent() > 0 ? "/loss" + spec.packetLossPercent() : "")
                    + "/" + spec.runId();
            if (dryRun) {
                log.info("dry-run: {}", cell);
                continue;
            }
            Instant cellStart = Instant.now();
            if (alreadyComplete(spec)) {
                log.info("resume: {} already complete — skipping", cell);
                skipped++;
                journal(b.out(), cell, "skipped", cellStart, "already complete (resume)");
                // A resume that skips every cell must still leave a heartbeat:
                // a watchdog cannot tell "finished at once" from "never started".
                writeHeartbeat(b, specs.size(), ran, skipped, failed, consecutiveFailures,
                        cell, null, null);
                continue;
            }
            String error = null;
            try {
                runner.run(spec);
                ran++;
                consecutiveFailures = 0;
                journal(b.out(), cell, "ran", cellStart, "");
            } catch (Exception e) {
                failed++;
                consecutiveFailures++;
                error = e.toString();
                log.error("cell {} FAILED ({} in a row) — recorded: {}",
                        cell, consecutiveFailures, error);
                appendFailure(b.out(), cell, e);
                journal(b.out(), cell, "failed", cellStart, error);
            }
            abortReason = breakerReason(consecutiveFailures, failed, ran + failed);
            writeHeartbeat(b, specs.size(), ran, skipped, failed, consecutiveFailures,
                    cell, error, abortReason);
            if (abortReason != null) {
                log.error("BLOCK ABORTED: {}. {} cells were not attempted. Every completed"
                        + " cell is on disk: fix the cause and rerun the same command to"
                        + " resume.", abortReason, specs.size() - (ran + skipped + failed));
                break;
            }
        }
        if (!dryRun) {
            // Also after an abort: grade what exists. Grading is a judgement
            // of the data, not data (RemoteRunner.checkAndLog's rule): a
            // grading failure is logged and must not cost the Summary, or
            // the abort's exit code 2 would become a stack trace and exit 1.
            try {
                gradeCells(b);
            } catch (Exception e) {
                log.error("could not grade the cells of block {} — the runs are on disk,"
                        + " the grades are not: {}", b.system(), e.toString());
            }
        }
        log.info("block {} done: {} ran, {} skipped (resume), {} failed{}{}",
                b.system(), ran, skipped, failed,
                failed > 0 ? " — see campaign-log.jsonl, rerun those cells" : "",
                abortReason != null ? " — ABORTED: " + abortReason : "");
        return new Summary(ran, skipped, failed, abortReason != null);
    }

    /**
     * {@code <out>/heartbeat.json}, overwritten after every cell: the
     * campaign's pulse, which the watchdog reads to tell "still working"
     * from "wedged" (a stale heartbeat is itself the alert) and to see that
     * the breaker tripped. Written to a temp file and moved into place, so
     * a reader never sees half a file. Best-effort like the journal: a
     * heartbeat that cannot be written must not stop a block that is fine.
     */
    private static void writeHeartbeat(Block b, int total, int ran, int skipped, int failed,
                                       int consecutiveFailures, String cell, String error,
                                       String abortReason) {
        try {
            Files.createDirectories(b.out());
            String json = "{\n"
                    + "  \"t\": \"" + Instant.now() + "\",\n"
                    + "  \"system\": \"" + b.system().name().toLowerCase() + "\",\n"
                    + "  \"cluster_size\": " + b.clusterSize() + ",\n"
                    + "  \"cells_total\": " + total + ",\n"
                    + "  \"cells_done\": " + (ran + skipped + failed) + ",\n"
                    + "  \"ran\": " + ran + ",\n"
                    + "  \"skipped\": " + skipped + ",\n"
                    + "  \"failed\": " + failed + ",\n"
                    + "  \"consecutive_failures\": " + consecutiveFailures + ",\n"
                    + "  \"last_cell\": \"" + escape(cell) + "\",\n"
                    + "  \"last_error\": " + jsonOrNull(error) + ",\n"
                    + "  \"abort_reason\": " + jsonOrNull(abortReason) + "\n"
                    + "}\n";
            Path tmp = b.out().resolve("heartbeat.json.tmp");
            Files.writeString(tmp, json);
            Files.move(tmp, b.out().resolve("heartbeat.json"),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception io) {
            log.error("could not write heartbeat.json: {}", io.toString());
        }
    }

    private static String jsonOrNull(String s) {
        return s == null ? "null" : "\"" + escape(s) + "\"";
    }

    /**
     * Grade every CELL of the block once its runs are done (D13/S4.3), into
     * {@code <out>/<system>/grades.csv}.
     *
     * <p>This lives here because a CELL is the unit GRADE rates (a body of
     * evidence, n=5) and this is the only place that knows the block's cell
     * structure — a run does not know its siblings. Doing it here also keeps
     * ONE implementation of the rules: the alternative was to re-derive them
     * in analyse.py, which is two languages drifting apart on the definition
     * of how far a number can be trusted.
     */
    static void gradeCells(Block b) throws IOException {
        // Group by everything except the repetition: that IS the cell.
        var cells = new java.util.LinkedHashMap<String, List<RemoteRunner.Spec>>();
        for (RemoteRunner.Spec spec : specs(b)) {
            String key = spec.scenario().name().toLowerCase()
                    + "|size" + spec.clusterSize()
                    + "|c" + spec.conflictRatio()
                    + "|loss" + spec.packetLossPercent()
                    + "|rate" + spec.ratePerSec();
            cells.computeIfAbsent(key, k -> new ArrayList<>()).add(spec);
        }

        StringBuilder csv = new StringBuilder("cell,grade,n_valid,n_void,reasons\n");
        for (var e : cells.entrySet()) {
            List<gr.thesis.bench.validity.ValidityChecker.Report> reports = new ArrayList<>();
            int voidRuns = 0;
            for (RemoteRunner.Spec spec : e.getValue()) {
                Path dir = new CsvResultsWriter.RunIdentity(spec.system(), spec.scenario(),
                        spec.clusterSize(), spec.conflictRatio(), spec.packetLossPercent(),
                        spec.runId()).dir(spec.out());
                if (!Files.exists(dir.resolve("manifest.json"))) {
                    continue; // never ran; imprecision, counted by absence
                }
                // A run that could not evidence its own claim is not a
                // failing measurement, it is an ABSENT one (F50/F70).
                if (!Files.readString(dir.resolve("manifest.json"))
                        .contains("\"status\": \"complete\"")) {
                    voidRuns++;
                    continue;
                }
                try {
                    reports.add(gr.thesis.bench.validity.ValidityChecker.check(dir));
                } catch (Exception ex) {
                    log.warn("cell {} — run {} is ungradeable: {}", e.getKey(), dir, ex.toString());
                    voidRuns++;
                }
            }
            var grade = gr.thesis.bench.validity.ConfidenceGrade.of(reports, voidRuns);
            csv.append(e.getKey()).append(',').append(grade.level()).append(',')
               .append(reports.size()).append(',').append(voidRuns).append(",\"")
               .append(String.join("; ", grade.reasons()).replace('"', '\'')).append("\"\n");
        }
        Path file = b.out().resolve(b.system().name().toLowerCase()).resolve("grades.csv");
        Files.createDirectories(file.getParent());
        Files.writeString(file, csv.toString());
        log.info("cell grades -> {}", file);
    }

    /** One JSON line per failed cell — greppable, appendable, never lost. */
    private static void appendFailure(Path out, String cell, Exception e) {
        try {
            Files.createDirectories(out);
            Files.writeString(out.resolve("campaign-log.jsonl"),
                    "{\"t\":\"" + Instant.now() + "\",\"cell\":\"" + cell
                            + "\",\"error\":\"" + escape(e.toString()) + "\"}\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception io) {
            log.error("could not append to campaign-log.jsonl: {}", io.toString());
        }
    }
}
