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
 * manifest already says {@code "status": "complete"} and that have their
 * verdict ({@link #alreadyComplete}; resume = rerun the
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

    /**
     * campaign-run --plan (1.7): the rows of plan.tsv, in their order. A row
     * whose manifest is complete and that has its verdict is skipped (resume). A row that is
     * not complete after its attempt (it threw, or its manifest is not
     * complete) is tried once more at the end of its block: a transient
     * fault does not leave a hole in the design, and the retry stays in the
     * block it belongs to. The breaker counts every attempt, retries
     * included; as in block mode, only a thrown exception is a failure.
     * Every attempt starts from an empty run directory: an earlier
     * attempt's directory is moved out of the tree first (see
     * {@link #setAsideEarlierAttempt}). Step-test rows (exp STEP) are the
     * exception: never retried, never rerun, and a ladder stops early; see
     * {@link StepLadder}.
     *
     * <p>S-R1: a row gets at most {@link #MAX_ATTEMPTS_PER_ROW} attempts in
     * all, across every resume, so repeated loadgen kills cannot retry a row
     * until it passes. Each attempt journals a "started" line first; the
     * earlier attempts are counted from journal.jsonl ({@link
     * #earlierAttempts}), and a started attempt with no outcome (the loadgen
     * died) counts. With 1 earlier attempt the resume's attempt is the retry
     * and gets no other; with 2 the row is skipped ("retry budget spent") and
     * stays non-complete: missing data, never data. The budget is plan mode's
     * only: block mode ({@link #run(Block, CellRunner, boolean)}) has none, and
     * a resume there runs every non-complete cell again. The runbook launches
     * plans only (--plan).
     */
    public static Summary runPlan(List<Plan.Row> rows, CellRunner cellRunner, boolean dryRun,
                                  Path out, Path inventory, String sshUser) {
        log.info("plan: {} runs{}", rows.size(), dryRun ? " — DRY RUN, executing nothing" : "");
        CellRunner runner = afterSettingAside(cellRunner, out);
        Tally t = new Tally();
        List<RemoteRunner.Spec> retries = new ArrayList<>();
        StepLadder steps = null;
        int stopped = 0;
        java.util.Map<String, Integer> earlier = java.util.Map.of();
        try {
            earlier = dryRun ? earlier : earlierAttempts(out);
        } catch (IOException e) {   // the journal is the budget's record: no guessing past it
            t.abortReason = "journal.jsonl in " + out + " is unreadable: " + e;
            log.error("ABORTED: {}", t.abortReason);
            RemoteRunner.Spec first = rows.get(0).toSpec(out, inventory, sshUser);
            writeHeartbeat(out, first, first.plan().block(), rows.size(), t, cellName(first), null);
        }
        for (int i = 0; i < rows.size() && t.abortReason == null; i++) {
            RemoteRunner.Spec spec = rows.get(i).toSpec(out, inventory, sshUser);
            int block = spec.plan().block();
            if (dryRun) {
                log.info("dry-run: block {} position {}: {}", block, spec.plan().position(),
                        cellName(spec));
                continue;
            }
            if (StepLadder.isStep(rows.get(i))) {   // the pilot's step test: see StepLadder
                String skip;
                try {
                    steps = steps != null ? steps : StepLadder.resume(out);
                    skip = steps.skipReason(spec);
                } catch (IOException e) {   // the ledger is the record: no guessing past it
                    t.abortReason = "the step ladder state in " + out + " is unreadable: " + e;
                    log.error("ABORTED: {}", t.abortReason);
                    writeHeartbeat(out, spec, block, rows.size(), t, cellName(spec), null);
                    break;
                }
                t.done++;
                if (skip == null) {
                    try {
                        attempt(spec, runner, t, out, planTags(spec, false), block, rows.size(), false);
                    } finally {
                        steps.attempted(spec);
                    }
                } else {
                    t.skipped++;
                    stopped += skip.startsWith("ladder stopped") || skip.startsWith("skipped by design") ? 1 : 0;
                    journal(out, cellName(spec), planTags(spec, false), "skipped", Instant.now(), skip);
                    writeHeartbeat(out, spec, block, rows.size(), t, cellName(spec), null);
                }
            } else if (alreadyComplete(spec)) {
                t.done++;
                t.skipped++;
                journal(out, cellName(spec), planTags(spec, false), "skipped", Instant.now(),
                        "already complete (resume)");
                writeHeartbeat(out, spec, block, rows.size(), t, cellName(spec), null);
            } else if (earlier.getOrDefault(spec.runId(), 0) >= MAX_ATTEMPTS_PER_ROW) {
                t.done++;
                t.skipped++;
                journal(out, cellName(spec), planTags(spec, false), "skipped", Instant.now(),
                        "retry budget spent (resume): " + earlier.get(spec.runId()) + " attempts");
                writeHeartbeat(out, spec, block, rows.size(), t, cellName(spec), null);
            } else if (earlier.getOrDefault(spec.runId(), 0) == 1) {   // this attempt is the retry
                log.info("retry (resume, 1 earlier attempt): {}", cellName(spec));
                if (!journalStarted(out, spec, true, block, rows.size(), t)) {
                    break;
                }
                t.done++;
                t.retries++;
                attempt(spec, runner, t, out, planTags(spec, true), block, rows.size(), false);
            } else {
                if (!journalStarted(out, spec, false, block, rows.size(), t)) {
                    break;
                }
                t.done++;
                if (!attempt(spec, runner, t, out, planTags(spec, false), block, rows.size(), true)) {
                    retries.add(spec);
                }
            }
            boolean blockEnds = i + 1 == rows.size() || rows.get(i + 1).block() != block;
            if (blockEnds) {
                for (RemoteRunner.Spec r : retries) {
                    if (t.abortReason != null) {
                        break;
                    }
                    log.info("retry at the end of block {}: {}", block, cellName(r));
                    if (!journalStarted(out, r, true, block, rows.size(), t)) {
                        break;
                    }
                    t.retries++;
                    t.retriesPending--;   // this attempt is the row's last
                    attempt(r, runner, t, out, planTags(r, true), block, rows.size(), false);
                }
                retries.clear();
            }
        }
        if (!dryRun) {
            try {   // a judgement, not data: see run()
                writeGrades(planCells(rows, out, inventory, sshUser), out.resolve("grades.csv"));
            } catch (Exception e) {
                log.error("could not grade the plan's cells — the runs are on disk, the grades"
                        + " are not: {}", e.toString());
            }
        }
        log.info("plan done: {} ran, {} skipped{}, {} failed, {} retries{}",
                t.ran, t.skipped, stopped == 0 ? " (resume)" : " (" + stopped
                        + " by design: a step ladder stopped, see " + StepLadder.LEDGER + ")",
                t.failed, t.retries,
                t.abortReason != null ? " — ABORTED: " + t.abortReason : "");
        return new Summary(t.ran, t.skipped, t.failed, t.abortReason != null);
    }

    /**
     * review B-R7 M1: an attempt's "started" line is written before the
     * attempt or the attempt does not run. An attempt the journal cannot
     * record would escape the retry budget, so a failed write stops the plan
     * here, with the row not attempted.
     * @return false when the plan must stop (t.abortReason is set)
     */
    private static boolean journalStarted(Path out, RemoteRunner.Spec spec, boolean retry,
                                          Integer block, int total, Tally t) {
        try {
            appendJournal(out, cellName(spec), planTags(spec, retry), "started", Instant.now(), "");
            return true;
        } catch (IOException e) {
            t.abortReason = "could not journal the start of " + spec.runId()
                    + " (not attempted): " + e;
            log.error("ABORTED: {}", t.abortReason);
            writeHeartbeat(out, spec, block, total, t, cellName(spec), null);
            return false;
        }
    }

    /** S-R1: a plan row's attempts in all, the first and one retry. */
    static final int MAX_ATTEMPTS_PER_ROW = 2;

    /**
     * S-R1: the attempts each plan row has already had, from journal.jsonl in
     * out, by run_id. A "started" line is one attempt, and the outcome line
     * that ends it (ran, incomplete, failed) adds none. An outcome line with
     * no open start is one attempt too: a journal written before the start
     * lines existed. A started attempt with no outcome (the loadgen died
     * mid-run) counts. A skipped line is no attempt, and a truncated last line
     * (a killed write) is ignored.
     */
    static java.util.Map<String, Integer> earlierAttempts(Path out) throws IOException {
        var attempts = new java.util.HashMap<String, Integer>();
        var open = new java.util.HashSet<String>();
        Path journal = out.resolve("journal.jsonl");
        if (!Files.exists(journal)) {
            return attempts;
        }
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        for (String line : Files.readAllLines(journal)) {
            com.fasterxml.jackson.databind.JsonNode j;
            try {
                j = json.readTree(line);
            } catch (IOException truncated) {
                continue;
            }
            if (j == null || !j.hasNonNull("run_id")) {
                continue;
            }
            String id = j.get("run_id").asText();
            switch (j.path("outcome").asText("")) {
                case "started" -> {
                    attempts.merge(id, 1, Integer::sum);
                    open.add(id);
                }
                case "ran", "incomplete", "failed" -> {
                    if (!open.remove(id)) {
                        attempts.merge(id, 1, Integer::sum);
                    }
                }
                default -> { }
            }
        }
        return attempts;
    }

    /**
     * review-B2 S1: a retry (or a resume) never writes into an earlier
     * attempt's run directory, so that attempt's best-effort files
     * (metrics/, validity.json) cannot sit beside the new manifest. The old
     * directory moves to {@code <out>/../failed-attempts/<out name>/<run_id>-<n>}
     * (the first free n): outside the tree analyse.py reads, kept as
     * evidence. A complete run is never here: it is skipped before.
     * review B-R7 L6: one folder per tree, so collect.sh archives only the
     * collected tree's attempts and each attempt traces to its tree.
     * CR-28: block mode and a repeated remote-run do the same. Their run ids
     * repeat across cells (rate300r01), so outside a plan the name is the
     * run's whole path, joined by dashes: etcd-baseline-size3-rate300r01-<n>.
     */
    public static void setAsideEarlierAttempt(RemoteRunner.Spec spec, Path out) throws IOException {
        Path dir = spec.identity().dir(spec.out());
        if (!Files.exists(dir)) {
            return;
        }
        // review CR-D S1: --run c10 names the folder of a conflict cell's runs.
        try (var files = Files.walk(dir)) {
            if (files.anyMatch(f -> f.endsWith("manifest.json") && !f.getParent().equals(dir))) {
                throw new IllegalStateException(dir + " holds other runs, not an earlier attempt of "
                        + spec.runId() + ". Nothing moved. Give this run another run id");
            }
        }
        Path tree = out.toAbsolutePath().normalize();
        Path aside = tree.resolveSibling("failed-attempts").resolve(tree.getFileName());
        Files.createDirectories(aside);
        String name = spec.plan() != null ? spec.runId()
                : spec.out().relativize(dir).toString().replace('/', '-');
        int n = 1;
        while (Files.exists(aside.resolve(name + "-" + n))) {
            n++;
        }
        Path target = aside.resolve(name + "-" + n);
        Files.move(dir, target);
        log.info("earlier attempt of {} moved out of the results tree to {}", spec.runId(), target);
    }

    /** Inside the attempt, so that a failed move is a failed attempt. */
    private static CellRunner afterSettingAside(CellRunner runner, Path out) {
        return spec -> {
            setAsideEarlierAttempt(spec, out);
            runner.run(spec);
        };
    }

    /** The counters the breaker and the heartbeat read, in either mode. */
    private static final class Tally {
        int done, ran, skipped, failed, consecutiveFailures, retries, retriesPending;
        String abortReason;
    }

    /**
     * Run one cell and record it: journal, failure log, breaker, heartbeat.
     * @param retryIfIncomplete the caller tries the cell again later if this
     *        attempt does not complete it, so the heartbeat must not count it
     *        as done yet (CR-23)
     * @return whether the cell's manifest is complete afterwards
     */
    private static boolean attempt(RemoteRunner.Spec spec, CellRunner runner, Tally t, Path out,
                                   String tags, Integer block, int total,
                                   boolean retryIfIncomplete) {
        String cell = cellName(spec);
        Instant start = Instant.now();
        String error = null;
        boolean complete = false;
        try {
            runner.run(spec);
            t.ran++;
            t.consecutiveFailures = 0;
            complete = manifestComplete(spec);   // it returned: nothing was cut (CR-4)
            journal(out, cell, tags, complete || block == null ? "ran" : "incomplete", start,
                    complete || block == null ? "" : "the manifest is not complete");
        } catch (Exception e) {
            t.failed++;
            t.consecutiveFailures++;
            error = e.toString();
            log.error("cell {} FAILED ({} in a row) — recorded: {}",
                    cell, t.consecutiveFailures, error);
            appendFailure(out, cell, e);
            journal(out, cell, tags, "failed", start, error);
        }
        if (retryIfIncomplete && !complete) {
            t.retriesPending++;
        }
        t.abortReason = breakerReason(t.consecutiveFailures, t.failed, t.ran + t.failed);
        writeHeartbeat(out, spec, block, total, t, cell, error);
        if (t.abortReason != null) {
            log.error("ABORTED: {}. {} cells were not attempted. Every completed cell is on"
                    + " disk: fix the cause and rerun the same command to resume.",
                    t.abortReason, total - t.done);
        }
        return complete;
    }

    /** The cell's results path below the output root: RunIdentity.dir()'s
     *  segments, severity and variant included, so two cells never log
     *  under one name. */
    private static String cellName(RemoteRunner.Spec spec) {
        return spec.identity().dir(Path.of("")).toString();
    }

    /** A plan row's journal fields, placed right after "cell". */
    private static String planTags(RemoteRunner.Spec spec, boolean retry) {
        Plan.Tag p = spec.plan();
        return ",\"run_id\":\"" + spec.runId() + "\",\"seed\":" + p.seed()
                + ",\"block\":" + p.block() + ",\"position\":" + p.position()
                + ",\"retry\":" + retry;
    }

    /** The plan's cells: every factor but the repetition, the variant, the
     *  run length, rate_pct and the experiment included, as analyse.py's
     *  CELL_KEY has them (CR-7). */
    private static java.util.Map<String, List<RemoteRunner.Spec>> planCells(
            List<Plan.Row> rows, Path out, Path inventory, String sshUser) {
        var cells = new java.util.LinkedHashMap<String, List<RemoteRunner.Spec>>();
        for (Plan.Row row : rows) {
            RemoteRunner.Spec s = row.toSpec(out, inventory, sshUser);
            String key = s.system().name().toLowerCase() + "|" + s.scenario().name().toLowerCase()
                    + "|" + s.clusterSize() + "|" + s.conflictRatio() + "|" + s.ratePerSec()
                    + "|" + s.plan().ratePct() + "|" + s.options().durability() + "|" + s.options().routing()
                    + "|" + s.warmupSecs() + "|" + s.durationSecs()
                    + "|" + row.exp();
            cells.computeIfAbsent(key, k -> new ArrayList<>()).add(s);
        }
        return cells;
    }

    /**
     * The resume check: the manifest says complete AND validity.json exists.
     * CR-4: RemoteRunner writes the manifest before it collects the logs and
     * the docker events, and the verdict last, so a run without a verdict was
     * cut while it collected its evidence (the loadgen died). It is run again.
     */
    static boolean alreadyComplete(RemoteRunner.Spec spec) {
        return manifestComplete(spec)
                && Files.exists(spec.identity().dir(spec.out()).resolve("validity.json"));
    }

    /** Whether the run's directory holds a manifest that says complete. */
    public static boolean manifestComplete(RemoteRunner.Spec spec) {
        Path manifest = spec.identity().dir(spec.out()).resolve("manifest.json");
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
     * <p>One line per cell outcome, appended as the cell finishes, and in
     * plan mode one "started" line before each attempt (S-R1), so a block
     * killed halfway still leaves an accurate record of what it did. JSONL
     * rather than one JSON document for the same reason: an interrupted
     * write costs the last line, not the file. An outcome line is best
     * effort; a started line is not (see {@link #journalStarted}).
     */
    private static void journal(Path out, String cell, String tags, String outcome,
                                Instant started, String detail) {
        try {
            appendJournal(out, cell, tags, outcome, started, detail);
        } catch (Exception io) {
            log.error("could not append to journal.jsonl: {}", io.toString());
        }
    }

    /** One journal line. review B-R7 M1: a last line that lost its newline
     *  (a crash or a full disk during an append) gets one first, so the new
     *  line is never glued to it and lost with it. */
    private static void appendJournal(Path out, String cell, String tags, String outcome,
                                      Instant started, String detail) throws IOException {
        Files.createDirectories(out);
        Path file = out.resolve("journal.jsonl");
        boolean cut = false;
        if (Files.exists(file) && Files.size(file) > 0) {
            try (var ch = java.nio.channels.FileChannel.open(file, StandardOpenOption.READ)) {
                var last = java.nio.ByteBuffer.allocate(1);
                ch.read(last, ch.size() - 1);
                cut = last.get(0) != '\n';
            }
        }
        Files.writeString(file,
                (cut ? "\n" : "") + "{\"t\":\"" + Instant.now() + "\",\"cell\":\"" + cell + "\"" + tags
                        + ",\"outcome\":\"" + outcome
                        + "\",\"duration_s\":"
                        + java.time.Duration.between(started, Instant.now()).toSeconds()
                        + ",\"detail\":\"" + escape(detail) + "\"}\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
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
        Tally t = new Tally();
        for (RemoteRunner.Spec spec : specs) {
            String cell = cellName(spec);
            if (dryRun) {
                log.info("dry-run: {}", cell);
                continue;
            }
            t.done++;
            Instant cellStart = Instant.now();
            if (alreadyComplete(spec)) {
                log.info("resume: {} already complete — skipping", cell);
                t.skipped++;
                journal(b.out(), cell, "", "skipped", cellStart, "already complete (resume)");
                // A resume that skips every cell must still leave a heartbeat:
                // a watchdog cannot tell "finished at once" from "never started".
                writeHeartbeat(b.out(), spec, null, specs.size(), t, cell, null);
                continue;
            }
            attempt(spec, afterSettingAside(runner, b.out()), t, b.out(), "", null, specs.size(),
                    false);
            if (t.abortReason != null) {
                break;
            }
        }
        int ran = t.ran, skipped = t.skipped, failed = t.failed;
        String abortReason = t.abortReason;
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
     * the breaker tripped. cells_done leaves out a row whose retry is still
     * pending (CR-23): the watchdog collects the last block, once, when it
     * reaches cells_total. Written to a temp file and moved into place, so
     * a reader never sees half a file. Best-effort like the journal: a
     * heartbeat that cannot be written must not stop a block that is fine.
     */
    private static void writeHeartbeat(Path out, RemoteRunner.Spec spec, Integer block,
                                       int total, Tally t, String cell, String error) {
        try {
            Files.createDirectories(out);
            String json = "{\n"
                    + "  \"t\": \"" + Instant.now() + "\",\n"
                    + "  \"system\": \"" + spec.system().name().toLowerCase() + "\",\n"
                    + "  \"cluster_size\": " + spec.clusterSize() + ",\n"
                    + "  \"block\": " + block + ",\n"
                    + "  \"cells_total\": " + total + ",\n"
                    + "  \"cells_done\": " + (t.done - t.retriesPending) + ",\n"
                    + "  \"ran\": " + t.ran + ",\n"
                    + "  \"skipped\": " + t.skipped + ",\n"
                    + "  \"failed\": " + t.failed + ",\n"
                    + "  \"retries\": " + t.retries + ",\n"
                    + "  \"consecutive_failures\": " + t.consecutiveFailures + ",\n"
                    + "  \"last_cell\": \"" + escape(cell) + "\",\n"
                    + "  \"last_error\": " + jsonOrNull(error) + ",\n"
                    + "  \"abort_reason\": " + jsonOrNull(t.abortReason) + "\n"
                    + "}\n";
            Path tmp = out.resolve("heartbeat.json.tmp");
            Files.writeString(tmp, json);
            Files.move(tmp, out.resolve("heartbeat.json"),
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
        writeGrades(cells, b.out().resolve(b.system().name().toLowerCase()).resolve("grades.csv"));
    }

    /** One GRADE line per cell, from the runs that exist on disk. */
    private static void writeGrades(java.util.Map<String, List<RemoteRunner.Spec>> cells,
                                    Path file) throws IOException {
        StringBuilder csv = new StringBuilder("cell,grade,n_valid,n_void,reasons\n");
        for (var e : cells.entrySet()) {
            List<gr.thesis.bench.validity.ValidityChecker.Report> reports = new ArrayList<>();
            int voidRuns = 0;
            for (RemoteRunner.Spec spec : e.getValue()) {
                Path dir = spec.identity().dir(spec.out());
                if (!Files.exists(dir.resolve("manifest.json"))) {
                    continue; // never ran; imprecision, counted by absence
                }
                // A run that could not evidence its own claim is not a
                // failing measurement, it is an ABSENT one (F50/F70). Nor is
                // a cut run judged here (CR-4): check() writes validity.json,
                // and with one the run would count as done and as data.
                if (!alreadyComplete(spec)) {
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
            var grade = gr.thesis.bench.validity.ConfidenceGrade.of(reports, voidRuns,
                    e.getValue().size());
            csv.append(e.getKey()).append(',').append(grade.level()).append(',')
               .append(reports.size()).append(',').append(voidRuns).append(",\"")
               .append(String.join("; ", grade.reasons()).replace('"', '\'')).append("\"\n");
        }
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
