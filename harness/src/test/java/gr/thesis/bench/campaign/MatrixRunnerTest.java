package gr.thesis.bench.campaign;

import gr.thesis.bench.core.Scenario;
import gr.thesis.bench.core.SystemUnderTest;
import gr.thesis.bench.results.CsvResultsWriter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M3.3-full: the campaign matrix executor, pinned BEFORE it ever loops a
 * billed cell. Generation counts, the M0-tree runId convention, seeded
 * reproducible shuffle, manifest-resume, and failure-continues — the
 * runner must never hide an invalid cell and never let one abort the
 * night's remaining cells.
 */
class MatrixRunnerTest {

    private static MatrixRunner.Block block(Path out, long seed, int reps) {
        return MatrixRunner.block(SystemUnderTest.ETCD, 3,
                List.of(Scenario.BASELINE, Scenario.LEADER_KILL),
                List.of(300L, 0L), List.of(0.0), reps, seed,
                out, Path.of("deploy/inventory.env"), "root");
    }

    @Test
    void generatesEveryCellWithTheM0RunIdConvention(@TempDir Path out) {
        List<RemoteRunner.Spec> specs = MatrixRunner.specs(block(out, 42, 2));
        // 2 scenarios x 2 rates x 1 conflict x 2 reps = 8 cells.
        assertEquals(8, specs.size());
        // Rate lives in the runId because it is NOT a path segment (the M0
        // evidence tree: .../size1/rate300/) — identity stays collision-free.
        Set<String> ids = specs.stream()
                .map(s -> s.scenario() + "/" + s.runId())
                .collect(Collectors.toSet());
        assertEquals(8, ids.size(), "every cell must land in its own directory");
        assertTrue(specs.stream().anyMatch(s -> s.runId().equals("rate300r02")));
        assertTrue(specs.stream().anyMatch(s -> s.runId().equals("satr01")));
        // Campaign defaults ride every spec (F21 valsize, runbook durations).
        assertTrue(specs.stream().allMatch(s ->
                s.valueSizeBytes() == 1024 && s.durationSecs() == 480
                        && s.warmupSecs() == 180 && s.faultAtSecs() == 240));
    }

    @Test
    void shuffleIsSeededAndReproducible(@TempDir Path out) {
        assertEquals(orderOf(out, 42), orderOf(out, 42),
                "same seed -> same order: the randomization itself is reproducible");
        assertNotEquals(orderOf(out, 42), orderOf(out, 43),
                "different seed -> different order (methodology §1 randomization)");
        // Scenarios are interleaved by the shuffle, not run in declaration
        // blocks — time-correlated drift must not favor one scenario.
        List<RemoteRunner.Spec> specs = MatrixRunner.specs(block(out, 42, 5));
        String first = specs.get(0).scenario().name();
        assertTrue(specs.stream().limit(10)
                        .anyMatch(s -> !s.scenario().name().equals(first)),
                "the first ten cells must not all be one scenario");
    }

    private static List<String> orderOf(Path out, long seed) {
        return MatrixRunner.specs(block(out, seed, 3)).stream()
                .map(s -> s.scenario() + "/" + s.runId()).toList();
    }

    @Test
    void resumeSkipsCellsWhoseManifestSaysComplete(@TempDir Path out) throws Exception {
        MatrixRunner.Block b = block(out, 42, 2);
        RemoteRunner.Spec done = MatrixRunner.specs(b).get(0);
        Path dir = new CsvResultsWriter.RunIdentity(done.system(), done.scenario(),
                done.clusterSize(), done.conflictRatio(), done.runId()).dir(out);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), "{\n  \"status\": \"complete\"\n}");
        Files.writeString(dir.resolve("validity.json"), "{}");

        List<String> executed = new ArrayList<>();
        MatrixRunner.Summary s = MatrixRunner.run(b,
                spec -> executed.add(spec.scenario() + "/" + spec.runId()), false);

        assertEquals(1, s.skipped(), "the complete cell is skipped — rerun = resume");
        assertEquals(7, s.ran());
        assertTrue(!executed.contains(done.scenario() + "/" + done.runId()),
                "the completed cell must not run again");
    }

    @Test
    void aFailedCellIsRecordedAndTheBlockContinues(@TempDir Path out) throws Exception {
        MatrixRunner.Block b = block(out, 42, 1); // 4 cells
        String failing = MatrixRunner.specs(b).get(1).runId();
        String failingScenario = MatrixRunner.specs(b).get(1).scenario().name();

        MatrixRunner.Summary s = MatrixRunner.run(b, spec -> {
            if (spec.runId().equals(failing)
                    && spec.scenario().name().equals(failingScenario)) {
                throw new IllegalStateException("cluster never formed (simulated)");
            }
        }, false);

        assertEquals(1, s.failed());
        assertEquals(3, s.ran(), "one failure must not abort the remaining cells");
        String jsonl = Files.readString(out.resolve("campaign-log.jsonl"));
        assertTrue(jsonl.contains(failing) && jsonl.contains("cluster never formed"),
                "the failed cell and its cause must be greppable: " + jsonl);
    }

    @Test
    void dryRunExecutesNothing(@TempDir Path out) throws Exception {
        MatrixRunner.Summary s = MatrixRunner.run(block(out, 42, 2),
                spec -> { throw new AssertionError("dry-run must never execute a cell"); },
                true);
        assertEquals(0, s.ran() + s.skipped() + s.failed());
    }

    // ---- D15.4: failover trials get the runbook's shape, not the default ----

    @Test
    void failoverBlockUsesTheRunbookShapeAndTheStandardBlockDoesNot(@TempDir Path out) {
        var std = MatrixRunner.block(SystemUnderTest.ETCD, 3, List.of(Scenario.LEADER_KILL),
                List.of(300L), List.of(0.0), 1, 42, out, Path.of("inv"), "root");
        var fail = MatrixRunner.failoverBlock(SystemUnderTest.ETCD, 3, 300L, 30, 42,
                out, Path.of("inv"), "root");

        // Both inject at the SAME absolute instant — 60 s into measurement.
        // The difference is how long we watch afterwards, and the runbook's
        // 120 s is twice the ±60 s recovery window §4.3 asks for.
        assertEquals(240, std.faultAtSecs());
        assertEquals(240, fail.faultAtSecs());
        assertEquals(480, std.durationSecs());
        assertEquals(360, fail.durationSecs(), "runbook §3: 180 warmup + 180 measurement");
        assertEquals(30, fail.repetitions());
    }

    @Test
    void everySpecCarriesTheBlocksFaultTime(@TempDir Path out) {
        var fail = MatrixRunner.failoverBlock(SystemUnderTest.ETCD, 3, 300L, 3, 42,
                out, Path.of("inv"), "root");
        // The fault time used to be recomputed as warmup+60 inside specs(),
        // so a block could not express any other shape (F71).
        assertTrue(MatrixRunner.specs(fail).stream().allMatch(s -> s.faultAtSecs() == 240));
    }

    // ---- D15.5: leaderless targeting — fixed for cells, rotated for trials ----

    @Test
    void failoverTrialsRotateTheLeaderlessTargetAndCellsDoNot(@TempDir Path out) {
        var cells = MatrixRunner.block(SystemUnderTest.EPAXOS, 3, List.of(Scenario.LEADER_KILL),
                List.of(300L), List.of(0.0), 5, 42, out, Path.of("inv"), "root");
        assertTrue(MatrixRunner.specs(cells).stream()
                        .allMatch(s -> s.leaderlessTargetIndex() == 0),
                "n=5 cells stay on replica 0 so each cell is reproducible from its hash");

        var trials = MatrixRunner.failoverBlock(SystemUnderTest.EPAXOS, 3, 300L, 30, 42,
                out, Path.of("inv"), "root");
        var counts = new java.util.TreeMap<Integer, Integer>();
        for (var s : MatrixRunner.specs(trials)) {
            counts.merge(s.leaderlessTargetIndex(), 1, Integer::sum);
        }
        // 30 trials over 3 replicas: EXACTLY 10 each. A seeded random draw
        // would also be reproducible but unbalanced (e.g. 15/8/7), and the
        // point of rotating is to test the symmetry assumption — an
        // unbalanced sample tests it worse.
        assertEquals(java.util.Map.of(0, 10, 1, 10, 2, 10), counts, counts.toString());
    }

    // ---- D14/F53: severity is a swept factor, and only for packet_loss ----

    @Test
    void packetLossExpandsOverSeveritiesAndOtherScenariosDoNot(@TempDir Path out) {
        var b = MatrixRunner.block(SystemUnderTest.ETCD, 3,
                List.of(Scenario.BASELINE, Scenario.PACKET_LOSS),
                List.of(300L), List.of(0.0), 1, 42,
                out, Path.of("deploy/inventory.env"), "root");
        List<RemoteRunner.Spec> specs = MatrixRunner.specs(b);

        // baseline x1 + packet_loss x2 severities = 3, not 4: sweeping a
        // severity a scenario does not have would duplicate every cell.
        assertEquals(3, specs.size(), specs.toString());
        var losses = specs.stream()
                .filter(s -> s.scenario() == Scenario.PACKET_LOSS)
                .map(RemoteRunner.Spec::packetLossPercent).sorted().toList();
        assertEquals(List.of(5, 30), losses, "D14 sweeps 5% and 30%");
        assertEquals(0, specs.stream().filter(s -> s.scenario() == Scenario.BASELINE)
                .findFirst().orElseThrow().packetLossPercent(),
                "a baseline cell has no severity to carry");
    }

    @Test
    void thePacketLossSeveritiesLandInDifferentDirectories(@TempDir Path out) {
        var b = MatrixRunner.block(SystemUnderTest.ETCD, 3,
                List.of(Scenario.PACKET_LOSS), List.of(300L), List.of(0.0), 1, 42,
                out, Path.of("deploy/inventory.env"), "root");
        var dirs = MatrixRunner.specs(b).stream()
                .map(s -> new gr.thesis.bench.results.CsvResultsWriter.RunIdentity(
                        s.system(), s.scenario(), s.clusterSize(), s.conflictRatio(),
                        s.packetLossPercent(), s.runId()).dir(out))
                .distinct().toList();
        assertEquals(2, dirs.size(),
                "the two severities must not share a directory — that is the D14"
                        + " overwrite this increment exists to prevent: " + dirs);
    }

    // ---- D12: the simulation is a typed constant, PUBLISHED as JSON ----

    @Test
    void theResolvedSimulationIsWrittenAndIsStableAcrossReruns(@TempDir Path out)
            throws Exception {
        var b = Simulations.standard(SystemUnderTest.ETCD, 3, List.of(300L, 600L), 42,
                out, Path.of("deploy/inventory.env"), "root");
        MatrixRunner.writeSimulationSpec(b);
        Path spec = out.resolve("etcd/simulation.json");
        assertTrue(Files.exists(spec));
        String first = Files.readString(spec);

        // Rerunning the same block must be a no-op, because resume IS a
        // rerun of the same command.
        MatrixRunner.writeSimulationSpec(b);
        assertEquals(first, Files.readString(spec));

        assertTrue(first.contains("\"system\": \"etcd\""), first);
        assertTrue(first.contains("\"loss_percents\": [5, 30]"), first);
        assertTrue(first.contains("\"seed\": 42"), first);
    }

    @Test
    void theSpecCarriesNoLocalPathsBecauseItIsTheEXPERIMENTNotTheMachine(@TempDir Path out)
            throws Exception {
        var b = Simulations.standard(SystemUnderTest.ETCD, 3, List.of(300L), 42,
                out, Path.of("/home/somebody/deploy/inventory.env"), "someuser");
        String json = MatrixRunner.simulationJson(b);
        assertFalse(json.contains("/home/somebody"), json);
        assertFalse(json.contains("someuser"), json);
        assertFalse(json.contains(out.toString()), "the output directory is not part of"
                + " the experiment either: " + json);
    }

    @Test
    void aDifferentSimulationMayNotOverwriteOneThatAlreadyDescribesResults(@TempDir Path out)
            throws Exception {
        var a = Simulations.standard(SystemUnderTest.ETCD, 3, List.of(300L), 42,
                out, Path.of("inv"), "root");
        MatrixRunner.writeSimulationSpec(a);
        var different = Simulations.standard(SystemUnderTest.ETCD, 3, List.of(900L), 42,
                out, Path.of("inv"), "root");

        // The cell->spec link is STRUCTURAL (cells live under the spec's
        // directory), which is only trustworthy if the spec cannot be
        // silently replaced beneath results it does not describe.
        var e = assertThrows(IllegalStateException.class,
                () -> MatrixRunner.writeSimulationSpec(different));
        assertTrue(e.getMessage().contains("DIFFERENT"), e.getMessage());
    }

    @Test
    void namedSimulationsAreSelectableAndAConflictSweepRefusesNonPaxiSystems(@TempDir Path out) {
        assertEquals(List.of("standard", "failover", "conflict-sweep"),
                List.copyOf(Simulations.byName().keySet()));
        assertThrows(IllegalArgumentException.class,
                () -> Simulations.conflictSweep(SystemUnderTest.ETCD, List.of(300L), 42,
                        out, Path.of("inv"), "root"),
                "the conflict ratio is a D7 Paxi-pair factor; sweeping it elsewhere would"
                        + " silently trigger the c-path segment on a system that ignores it");
        var cs = Simulations.conflictSweep(SystemUnderTest.EPAXOS, List.of(300L), 42,
                out, Path.of("inv"), "root");
        assertEquals(List.of(0.0, 0.02, 0.10), cs.conflicts());
    }

    // ---- S4.1: the journal records EVERY cell, not only the failures ----

    @Test
    void theJournalDistinguishesRanFromSkippedFromFailed(@TempDir Path out) throws Exception {
        MatrixRunner.Block b = block(out, 42, 1);   // 4 cells
        // Pre-complete one so it resumes-skips…
        RemoteRunner.Spec done = MatrixRunner.specs(b).get(0);
        Path dir = new CsvResultsWriter.RunIdentity(done.system(), done.scenario(),
                done.clusterSize(), done.conflictRatio(), done.runId()).dir(out);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), "{\n  \"status\": \"complete\"\n}");
        Files.writeString(dir.resolve("validity.json"), "{}");
        // …and fail another.
        String failing = MatrixRunner.specs(b).get(1).runId();
        String failingScenario = MatrixRunner.specs(b).get(1).scenario().name();

        MatrixRunner.run(b, spec -> {
            if (spec.runId().equals(failing)
                    && spec.scenario().name().equals(failingScenario)) {
                throw new IllegalStateException("cluster never formed (simulated)");
            }
        }, false);

        List<String> lines = Files.readAllLines(out.resolve("journal.jsonl"));
        // Every cell, not just the failures: after an 11-hour block the
        // question a reader has is "what happened to cell X", and
        // campaign-log.jsonl could only ever answer it for failures.
        assertEquals(4, lines.size(), String.join("\n", lines));
        assertEquals(1, lines.stream().filter(l -> l.contains("\"outcome\":\"skipped\"")).count());
        assertEquals(1, lines.stream().filter(l -> l.contains("\"outcome\":\"failed\"")).count());
        assertEquals(2, lines.stream().filter(l -> l.contains("\"outcome\":\"ran\"")).count());
        assertTrue(lines.stream().anyMatch(l -> l.contains("duration_s")), lines.toString());
    }

    @Test
    void aFailureCauseWithQuotesCannotBreakTheJournal(@TempDir Path out) throws Exception {
        // JSONL assembled by hand, same class as F21 and the validity report:
        // an unescaped quote emits a line no reader can parse.
        MatrixRunner.run(block(out, 42, 1), spec -> {
            throw new IllegalStateException("he said \"boom\" and it \\ broke");
        }, false);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        for (String line : Files.readAllLines(out.resolve("journal.jsonl"))) {
            mapper.readTree(line);   // must parse, every line
        }
    }

    @Test
    void everyCellOfTheBlockIsGradedOnceItsRunsAreDone(@TempDir Path out) throws Exception {
        // The grade rates a CELL (a body of evidence, n=5), and this is the
        // only place that knows the block's cell structure — a run does not
        // know its siblings. Keeping it here also keeps ONE implementation of
        // the rules; deriving them again in analyse.py would be two languages
        // drifting on the definition of how far a number can be trusted.
        MatrixRunner.Block b = MatrixRunner.block(SystemUnderTest.ETCD, 3,
                List.of(Scenario.BASELINE), List.of(300L), List.of(0.0), 2, 42,
                out, Path.of("inv"), "root");
        MatrixRunner.run(b, spec -> { }, false);   // cells "run" but write nothing

        String grades = Files.readString(out.resolve("etcd/grades.csv"));
        assertTrue(grades.startsWith("cell,grade,n_valid,n_void,reasons"), grades);
        // Nothing was written, so nothing can be graded above VOID — the
        // F50/F70 principle at cell scope.
        assertTrue(grades.contains("VOID"), grades);
    }

    // ---- 1.7: campaign-run --plan ----

    private static String planRow(String runId, int block, int position, String durability) {
        return runId + "\t42\t" + block + "\t" + position + "\tE1\tetcd\t3\tbaseline\t75\t7500"
                + "\t0.0\t" + durability + "\tround_robin\t400\t60\t180\t-\t-\n";
    }

    private static List<Plan.Row> plan(Path dir, String... rows) throws Exception {
        Path f = dir.resolve("plan.tsv");
        Files.writeString(f, PlanTest.HEADER + String.join("", rows));
        return Plan.parse(f);
    }

    /** A cell that "succeeds" the way production does: a complete manifest,
     *  then its verdict (CR-4). */
    private static void writeComplete(RemoteRunner.Spec spec) throws Exception {
        Path dir = spec.identity().dir(spec.out());
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), "{\n  \"status\": \"complete\"\n}");
        Files.writeString(dir.resolve("validity.json"), "{}");
    }

    private static MatrixRunner.Summary runPlan(List<Plan.Row> rows, Path out,
                                                MatrixRunner.CellRunner runner) throws Exception {
        return MatrixRunner.runPlan(rows, runner, false, out, Path.of("inv"), "root");
    }

    @Test
    void aPlanRunsItsRowsInOrderAndSkipsTheCompleteOnes(@TempDir Path out) throws Exception {
        var rows = plan(out, planRow("a-b1", 1, 1, "fsync"), planRow("b-b1", 1, 2, "fsync"),
                planRow("c-b1", 1, 3, "fsync"));
        writeComplete(rows.get(1).toSpec(out, Path.of("inv"), "root"));

        List<String> executed = new ArrayList<>();
        MatrixRunner.Summary s = runPlan(rows, out, spec -> {
            executed.add(spec.runId());
            writeComplete(spec);
        });

        assertEquals(List.of("a-b1", "c-b1"), executed);
        assertEquals(1, s.skipped());
        assertEquals(2, s.ran());
    }

    @Test
    void aFailedRowIsRetriedOnceAtTheEndOfItsBlock(@TempDir Path out) throws Exception {
        var rows = plan(out, planRow("a-b1", 1, 1, "fsync"), planRow("b-b1", 1, 2, "fsync"),
                planRow("c-b1", 1, 3, "fsync"), planRow("d-b2", 2, 1, "fsync"));
        List<String> executed = new ArrayList<>();
        List<String> seeds = new ArrayList<>();
        MatrixRunner.Summary s = runPlan(rows, out, spec -> {
            executed.add(spec.runId());
            seeds.add(spec.runId() + " key_seed=" + spec.plan().keySeed());
            boolean firstTryOfA = spec.runId().equals("a-b1") && executed.indexOf("a-b1")
                    == executed.size() - 1;
            if (firstTryOfA || spec.runId().equals("b-b1")) {
                throw new IllegalStateException("simulated failure of " + spec.runId());
            }
            writeComplete(spec);
        });

        // a fails once and passes on retry; b fails twice and is not tried a third time.
        assertEquals(List.of("a-b1", "b-b1", "c-b1", "a-b1", "b-b1", "d-b2"), executed);
        // B-R7 N3: a block-end retry runs its row's key sequence again, op for op.
        assertEquals(seeds.subList(0, 2), seeds.subList(3, 5));
        assertEquals(3, s.ran());
        assertEquals(3, s.failed());
        assertFalse(s.aborted());
        List<String> journal = Files.readAllLines(out.resolve("journal.jsonl"));
        // S-R1: every attempt journals a "started" line, then its outcome.
        assertEquals(executed.size(), journal.stream()
                .filter(l -> l.contains("\"outcome\":\"started\"")).count(), String.join("\n", journal));
        assertEquals(2, journal.stream().filter(l -> l.contains("\"retry\":true"))
                .filter(l -> !l.contains("\"outcome\":\"started\"")).count(),
                String.join("\n", journal));
    }

    @Test
    void aRowWhoseManifestSaysFailedIsRetriedButIsNoBreakerFailure(@TempDir Path tmp)
            throws Exception {
        Path out = tmp.resolve("out");   // the retry sets attempt 1 aside in out/..
        var rows = plan(tmp, planRow("a-b1", 1, 1, "fsync"));
        List<String> executed = new ArrayList<>();
        MatrixRunner.Summary s = runPlan(rows, out, spec -> {
            executed.add(spec.runId());
            Path dir = spec.identity().dir(spec.out());
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("manifest.json"), "{\n  \"status\": \"failed\"\n}");
        });

        // A `failed` row is retried once at the end of its block; it returned
        // normally, so for the breaker it "ran" (only thrown runs count).
        assertEquals(List.of("a-b1", "a-b1"), executed);
        assertEquals(0, s.failed());
        assertEquals(2, s.ran());
        assertTrue(Files.readString(out.resolve("journal.jsonl")).contains("\"outcome\":\"incomplete\""));
    }

    @Test
    void aRetryNeverWritesIntoTheFailedAttemptsDirectory(@TempDir Path dir) throws Exception {
        // review-B2 S1: attempt 1's best-effort files (metrics/, validity.json)
        // must never sit beside the retry's manifest. Before any attempt, an
        // earlier attempt's directory moves OUTSIDE <out> (analyse.py reads
        // only <out>), to <out>/../failed-attempts/<out name>/<run_id>-<n>, as
        // evidence (review B-R7 L6: one folder per tree).
        Path out = dir.resolve("out");
        var rows = plan(dir, planRow("a-b1", 1, 1, "fsync"));
        List<Boolean> foundOldFiles = new ArrayList<>();
        MatrixRunner.CellRunner failedThenComplete = spec -> {
            Path run = spec.identity().dir(spec.out());
            foundOldFiles.add(Files.exists(run));
            Files.createDirectories(run);
            boolean first = foundOldFiles.size() == 1;
            Files.writeString(run.resolve("manifest.json"),
                    "{\n  \"status\": \"" + (first ? "failed" : "complete") + "\"\n}");
            if (first) {
                Files.createDirectories(run.resolve("metrics"));
                Files.writeString(run.resolve("metrics/up.csv"), "attempt 1");
            }
        };
        runPlan(rows, out, failedThenComplete);

        assertEquals(List.of(false, false), foundOldFiles, "the retry starts from nothing");
        Path run = rows.get(0).toSpec(out, Path.of("inv"), "root").identity().dir(out);
        assertTrue(Files.readString(run.resolve("manifest.json")).contains("complete"));
        assertFalse(Files.exists(run.resolve("metrics")), "attempt 1's metrics stay out");
        Path aside = dir.resolve("failed-attempts/out/a-b1-1");
        assertTrue(Files.readString(aside.resolve("manifest.json")).contains("failed"));
        assertTrue(Files.exists(aside.resolve("metrics/up.csv")));

        // S-R1: a resume does not attempt a row that spent its 2 attempts, so
        // nothing is set aside again and the row stays non-complete.
        Files.writeString(run.resolve("manifest.json"), "{\n  \"status\": \"failed\"\n}");
        runPlan(rows, out, spec -> writeComplete(spec));
        assertFalse(Files.exists(dir.resolve("failed-attempts/out/a-b1-2")));
        assertTrue(Files.readString(run.resolve("manifest.json")).contains("failed"));

        // L6: another tree beside it (same parent, same run_id) sets its
        // failed attempt aside in its own folder, so an archive holds only
        // its own tree's attempts.
        List<String> calls = new ArrayList<>();
        MatrixRunner.CellRunner failedThenComplete2 = spec -> {
            calls.add(spec.runId());
            if (calls.size() % 2 == 1) failedManifest(spec);
            else writeComplete(spec);
        };
        runPlan(rows, dir.resolve("out2"), failedThenComplete2);
        assertTrue(Files.isDirectory(dir.resolve("failed-attempts/out2/a-b1-1")));
        assertFalse(Files.exists(dir.resolve("failed-attempts/out/a-b1-2")));
        assertTrue(Files.exists(aside.resolve("metrics/up.csv")), "out's a-b1-1 is kept");

        // A name already taken in the tree's folder is never overwritten:
        // the first free n.
        Files.createDirectories(dir.resolve("failed-attempts/out3/a-b1-1/logs"));
        runPlan(rows, dir.resolve("out3"), failedThenComplete2);
        assertTrue(Files.isDirectory(dir.resolve("failed-attempts/out3/a-b1-1/logs")));
        assertTrue(Files.isDirectory(dir.resolve("failed-attempts/out3/a-b1-2")));
    }

    @Test
    void aBlockResumeNeverWritesIntoAFailedAttemptsDirectory(@TempDir Path dir) throws Exception {
        // CR-28: plan mode's rule holds for block mode too. Here a run id
        // repeats in every scenario and conflict cell (rate300r01), so the
        // name aside carries the whole cell.
        Path out = dir.resolve("out");
        MatrixRunner.Block b = MatrixRunner.block(SystemUnderTest.EPAXOS, 3,
                List.of(Scenario.BASELINE), List.of(300L), List.of(0.0, 0.1), 1, 42,
                out, Path.of("inv"), "root");
        MatrixRunner.run(b, spec -> {
            failedManifest(spec);
            Path run = spec.identity().dir(out);
            Files.createDirectories(run.resolve("metrics"));
            Files.writeString(run.resolve("metrics/up.csv"), "attempt 1");
        }, false);

        MatrixRunner.Summary resumed = MatrixRunner.run(b, MatrixRunnerTest::writeComplete, false);
        assertEquals(2, resumed.ran(), "block mode has no attempt budget");
        for (String cell : List.of("size3", "size3/c10")) {
            Path run = out.resolve("epaxos/baseline/" + cell + "/rate300r01");
            assertTrue(Files.exists(run.resolve("validity.json")), run.toString());
            assertFalse(Files.exists(run.resolve("metrics")), "attempt 1's metrics stay out");
            Path aside = dir.resolve("failed-attempts/out/epaxos-baseline-"
                    + cell.replace('/', '-') + "-rate300r01-1");
            assertEquals("attempt 1", Files.readString(aside.resolve("metrics/up.csv")));
            assertTrue(Files.readString(aside.resolve("manifest.json")).contains("failed"));
        }

        // A resume skips the complete cells and moves nothing.
        assertEquals(2, MatrixRunner.run(b, MatrixRunnerTest::writeComplete, false).skipped());
        try (var kept = Files.list(dir.resolve("failed-attempts/out"))) {
            assertEquals(2, kept.count());
        }
    }

    @Test
    void aFailedRetryCountsForTheBreaker(@TempDir Path out) throws Exception {
        var rows = plan(out, planRow("a-b1", 1, 1, "fsync"), planRow("b-b1", 1, 2, "fsync"),
                planRow("c-b2", 2, 1, "fsync"));
        List<String> executed = new ArrayList<>();
        MatrixRunner.Summary s = runPlan(rows, out, spec -> {
            executed.add(spec.runId());
            throw new IllegalStateException("systemic");
        });

        // a, b, then a's retry: 3 consecutive failures stop the plan there.
        assertEquals(List.of("a-b1", "b-b1", "a-b1"), executed);
        assertTrue(s.aborted());
        assertEquals(2, s.exitCode());
    }

    // ---- S-R1: at most 2 attempts per row (first + one retry), across resumes ----

    /** The loadgen JVM dies mid-run: no outcome is written. attempt() catches
     *  Exception only, so an Error leaves the journal as a real kill does. */
    private static final class Killed extends Error {
        Killed() {
            super("loadgen JVM killed (simulated)");
        }
    }

    private static void failedManifest(RemoteRunner.Spec spec) throws Exception {
        Path dir = spec.identity().dir(spec.out());
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), "{\n  \"status\": \"failed\"\n}");
    }

    private static List<String> endLines(Path out, String runId) throws Exception {
        return Files.readAllLines(out.resolve("journal.jsonl")).stream()
                .filter(l -> l.contains("\"run_id\":\"" + runId + "\""))
                .filter(l -> !l.contains("\"outcome\":\"started\""))
                .toList();
    }

    @Test
    void aResumeGivesARowWithOneEarlierAttemptOnlyItsRetry(@TempDir Path tmp) throws Exception {
        Path out = tmp.resolve("out");
        var rows = plan(tmp, planRow("a-b1", 1, 1, "fsync"), planRow("b-b1", 1, 2, "fsync"));
        // Run 1: a's first attempt ends incomplete, then the loadgen dies in b's
        // first attempt, before a's end-of-block retry.
        assertThrows(Killed.class, () -> runPlan(rows, out, spec -> {
            if (spec.runId().equals("a-b1")) failedManifest(spec);
            else throw new Killed();
        }));

        // Run 2 (resume): a and b each have 1 earlier attempt, so this one is
        // their retry; a fails again and gets no third attempt at block end.
        List<String> executed = new ArrayList<>();
        MatrixRunner.Summary s = runPlan(rows, out, spec -> {
            executed.add(spec.runId());
            if (spec.runId().equals("a-b1")) failedManifest(spec);
            else writeComplete(spec);
        });

        assertEquals(List.of("a-b1", "b-b1"), executed);
        List<String> a = endLines(out, "a-b1");
        assertEquals(2, a.size(), String.join("\n", a));
        assertTrue(a.get(1).contains("\"retry\":true"), a.get(1));
        assertTrue(endLines(out, "b-b1").get(0).contains("\"retry\":true"));
        assertEquals(2, s.ran());
    }

    @Test
    void aRowWithTwoEarlierAttemptsIsNotAttemptedAgainAndStaysMissing(@TempDir Path tmp)
            throws Exception {
        Path out = tmp.resolve("out");
        var rows = plan(tmp, planRow("a-b1", 1, 1, "fsync"), planRow("c-b1", 1, 2, "fsync"));
        // Run 1: a fails, c passes, a's retry fails: a has spent its 2 attempts.
        runPlan(rows, out, spec -> {
            if (spec.runId().equals("a-b1")) failedManifest(spec);
            else writeComplete(spec);
        });

        List<String> executed = new ArrayList<>();
        MatrixRunner.Summary s = runPlan(rows, out, spec -> {
            executed.add(spec.runId());
            writeComplete(spec);
        });

        assertEquals(List.of(), executed, "no third attempt: repeated kills must not retry a"
                + " row until it passes");
        assertEquals(2, s.skipped(), "a (budget spent) and c (complete) are skipped");
        String last = endLines(out, "a-b1").get(endLines(out, "a-b1").size() - 1);
        assertTrue(last.contains("\"outcome\":\"skipped\"")
                && last.contains("retry budget spent (resume): 2 attempts"), last);
        Path a = rows.get(0).toSpec(out, Path.of("inv"), "root").identity().dir(out);
        assertTrue(Files.readString(a.resolve("manifest.json")).contains("\"failed\""),
                "the row stays non-complete: missing data, never data");
    }

    @Test
    void anAttemptWithNoOutcomeCountsAsAnAttempt(@TempDir Path tmp) throws Exception {
        Path out = tmp.resolve("out");
        var rows = plan(tmp, planRow("a-b1", 1, 1, "fsync"));
        List<String> executed = new ArrayList<>();
        MatrixRunner.CellRunner killed = spec -> {
            executed.add(spec.runId());
            throw new Killed();
        };
        assertThrows(Killed.class, () -> runPlan(rows, out, killed));   // attempt 1, no outcome
        assertThrows(Killed.class, () -> runPlan(rows, out, killed));   // attempt 2 = the retry

        MatrixRunner.Summary s = runPlan(rows, out, spec -> {
            executed.add(spec.runId());
            writeComplete(spec);
        });

        assertEquals(List.of("a-b1", "a-b1"), executed, "2 started attempts spend the budget");
        assertEquals(1, s.skipped());
        assertEquals(0, s.ran());
        assertTrue(Files.readString(out.resolve("journal.jsonl"))
                .contains("retry budget spent (resume): 2 attempts"));
    }

    // ---- CR-4: a run whose evidence collection was cut is not done ----

    /** RemoteRunner writes the manifest before it collects the logs and the
     *  docker events; validity.json comes last. A kill in between leaves this. */
    private static void cutAfterItsManifest(RemoteRunner.Spec spec) throws Exception {
        Path dir = spec.identity().dir(spec.out());
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), "{\n  \"status\": \"complete\"\n}");
        throw new Killed();
    }

    @Test
    void aResumeRunsARowAgainWhoseEvidenceWasCut(@TempDir Path tmp) throws Exception {
        Path out = tmp.resolve("out");
        var rows = plan(tmp, planRow("a-b1", 1, 1, "fsync"), planRow("b-b1", 1, 2, "fsync"));
        assertThrows(Killed.class, () -> runPlan(rows, out, spec -> {
            if (spec.runId().equals("a-b1")) writeComplete(spec);
            else cutAfterItsManifest(spec);
        }));

        List<String> executed = new ArrayList<>();
        MatrixRunner.CellRunner good = spec -> {
            executed.add(spec.runId());
            writeComplete(spec);
        };
        runPlan(rows, out, good);
        assertEquals(List.of("b-b1"), executed, "b has no proof of its run; a is kept");
        assertTrue(Files.exists(tmp.resolve("failed-attempts/out/b-b1-1/manifest.json")));

        runPlan(rows, out, good);
        assertEquals(List.of("b-b1"), executed, "both are done now: no loop");
    }

    @Test
    void aRowCutTwiceSpendsItsBudgetAndIsNeverGradedAsData(@TempDir Path tmp) throws Exception {
        Path out = tmp.resolve("out");
        var rows = plan(tmp, planRow("a-b1", 1, 1, "fsync"));
        assertThrows(Killed.class, () -> runPlan(rows, out, MatrixRunnerTest::cutAfterItsManifest));
        assertThrows(Killed.class, () -> runPlan(rows, out, MatrixRunnerTest::cutAfterItsManifest));

        MatrixRunner.Summary s = runPlan(rows, out, spec -> {
            throw new AssertionError("a third attempt");
        });
        assertEquals(1, s.skipped());
        Path run = rows.get(0).toSpec(out, Path.of("inv"), "root").identity().dir(out);
        assertFalse(Files.exists(run.resolve("validity.json")),
                "the grading must not give a cut run a verdict: analyse.py would admit it");
        String grade = Files.readAllLines(out.resolve("grades.csv")).get(1);
        assertTrue(grade.contains(",VOID,0,1,"), grade);
    }

    @Test
    void aBlockResumeRunsACellAgainWhoseEvidenceWasCut(@TempDir Path out) throws Exception {
        MatrixRunner.Block b = MatrixRunner.block(SystemUnderTest.ETCD, 3,
                List.of(Scenario.BASELINE), List.of(300L), List.of(0.0), 2, 42,
                out, Path.of("inv"), "root");
        String first = MatrixRunner.specs(b).get(0).runId();
        assertThrows(Killed.class, () -> MatrixRunner.run(b,
                MatrixRunnerTest::cutAfterItsManifest, false));

        List<String> executed = new ArrayList<>();
        MatrixRunner.CellRunner good = spec -> {
            executed.add(spec.runId());
            writeComplete(spec);
        };
        MatrixRunner.run(b, good, false);
        assertEquals(2, executed.size(), executed.toString());
        assertEquals(first, executed.get(0));
        assertEquals(2, MatrixRunner.run(b, good, false).skipped());
    }

    // ---- review B-R7 M1: the journal is the budget's record, so it fails closed ----

    private static final String STARTED_A = "{\"t\":\"2026-12-18T10:31:52Z\",\"cell\":\"x\","
            + "\"run_id\":\"a-b1\",\"seed\":42,\"block\":1,\"position\":1,\"retry\":false,"
            + "\"outcome\":\"started\",\"duration_s\":0,\"detail\":\"\"}";

    @Test
    void aJournalLineWithoutItsNewlineIsNotGluedToTheNextAppend(@TempDir Path tmp) throws Exception {
        var rows = plan(tmp, planRow("a-b1", 1, 1, "fsync"));
        // A crash or a full disk during an append: the started line lost its "\n".
        Path out = tmp.resolve("out");
        Files.createDirectories(out);
        Files.writeString(out.resolve("journal.jsonl"), STARTED_A);
        assertThrows(Killed.class, () -> runPlan(rows, out, spec -> { throw new Killed(); }));
        assertEquals(java.util.Map.of("a-b1", 2), MatrixRunner.earlierAttempts(out),
                "the resume's started line must start on its own line: both attempts count");

        // A record cut in the middle is lost; the next one must not be lost with it.
        Path cut = tmp.resolve("cut");
        Files.createDirectories(cut);
        Files.writeString(cut.resolve("journal.jsonl"), STARTED_A.substring(0, 40));
        assertThrows(Killed.class, () -> runPlan(rows, cut, spec -> { throw new Killed(); }));
        assertEquals(java.util.Map.of("a-b1", 1), MatrixRunner.earlierAttempts(cut));
    }

    @Test
    void aStartedLineThatCannotBeWrittenStopsThePlanBeforeTheAttempt(@TempDir Path tmp)
            throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse("root".equals(System.getProperty("user.name")),
                "root ignores the read-only bit");
        var rows = plan(tmp, planRow("a-b1", 1, 1, "fsync"), planRow("b-b1", 1, 2, "fsync"));
        Path out = tmp.resolve("out");
        Files.createDirectories(out);
        Path journal = Files.writeString(out.resolve("journal.jsonl"), "");
        assertTrue(journal.toFile().setWritable(false));   // readable, not writable

        List<String> executed = new ArrayList<>();
        MatrixRunner.Summary s = runPlan(rows, out, spec -> {
            executed.add(spec.runId());
            writeComplete(spec);
        });

        assertEquals(List.of(), executed, "an attempt the budget cannot see must not run");
        assertTrue(s.aborted());
        assertEquals(2, s.exitCode());
        String reason = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(out.resolve("heartbeat.json").toFile()).path("abort_reason").asText();
        assertTrue(reason.contains("could not journal the start of") && reason.contains("a-b1"),
                reason);
    }

    @Test
    void aJournalFromAnOlderJarWithoutStartLinesStillCounts(@TempDir Path tmp) throws Exception {
        Path out = tmp.resolve("out");
        var rows = plan(tmp, planRow("a-b1", 1, 1, "fsync"));
        // The 17 Dec fake-cloud trees: one line per attempt, written at its end.
        Files.createDirectories(out);
        Files.writeString(out.resolve("journal.jsonl"),
                "{\"t\":\"2026-12-17T19:47:18Z\",\"cell\":\"x\",\"run_id\":\"a-b1\",\"seed\":42,"
                        + "\"block\":1,\"position\":1,\"retry\":false,\"outcome\":\"incomplete\","
                        + "\"duration_s\":76,\"detail\":\"the manifest is not complete\"}\n");

        List<String> executed = new ArrayList<>();
        runPlan(rows, out, spec -> {
            executed.add(spec.runId());
            failedManifest(spec);
        });

        assertEquals(List.of("a-b1"), executed, "the resume attempt is the retry, and the last");
    }

    @Test
    void twoVariantsOfOneCellGetTwoDirectoriesAndTheJournalCarriesThePlanTags(@TempDir Path out)
            throws Exception {
        var rows = plan(out, planRow("etcd-n3-r75-b1", 1, 1, "fsync"),
                planRow("etcd-n3-r75-nofsync-b1", 1, 2, "no-fsync"));
        List<Path> dirs = new ArrayList<>();
        runPlan(rows, out, spec -> {
            dirs.add(spec.identity().dir(spec.out()));
            writeComplete(spec);
        });

        assertEquals(2, dirs.stream().distinct().count(), dirs.toString());
        String journal = Files.readString(out.resolve("journal.jsonl"));
        assertTrue(journal.contains("\"run_id\":\"etcd-n3-r75-nofsync-b1\",\"seed\":42,"
                + "\"block\":1,\"position\":2"), journal);
    }

    @Test
    void thePlanIsGradedByCellVariantIncluded(@TempDir Path out) throws Exception {
        var rows = plan(out, planRow("etcd-n3-r75-b1", 1, 1, "fsync"),
                planRow("etcd-n3-r75-nofsync-b1", 1, 2, "no-fsync"),
                planRow("etcd-n3-r75-b2", 2, 1, "fsync"));
        runPlan(rows, out, spec -> { });

        List<String> grades = Files.readAllLines(out.resolve("grades.csv"));
        assertEquals("cell,grade,n_valid,n_void,reasons", grades.get(0));
        assertEquals(3, grades.size(), "two cells: fsync (2 runs) and no-fsync (1 run)");
        assertTrue(grades.stream().anyMatch(l -> l.contains("no-fsync|round_robin")),
                grades.toString());
    }

    /** The grade lines of a plan of which only {@code ran} left a run. */
    private static List<String> gradesOf(Path out, List<Plan.Row> rows, Set<String> ran)
            throws Exception {
        runPlan(rows, out, spec -> {
            if (ran.contains(spec.runId())) {
                writeComplete(spec);
            }
        });
        List<String> lines = Files.readAllLines(out.resolve("grades.csv"));
        return lines.subList(1, lines.size());
    }

    @Test
    void aCellThatLostPlannedRunsIsImprecise(@TempDir Path out) throws Exception {
        // CR-6: 30 trials planned, 6 on disk. Compared with the fixed 6 the
        // cell had no reason against an A, and the 24 lost runs showed nowhere.
        String[] rows = new String[30];
        Set<String> ran = new java.util.HashSet<>();
        for (int i = 0; i < 30; i++) {
            rows[i] = planRow("etcd-t" + (i + 1), 1, i + 1, "fsync");
            if (i < 6) ran.add("etcd-t" + (i + 1));
        }
        List<String> grades = gradesOf(out, plan(out, rows), ran);
        assertEquals(1, grades.size(), grades.toString());
        assertTrue(grades.get(0).contains("imprecision: 6 of 30 repetitions available"),
                grades.get(0));
    }

    @Test
    void aCellPlannedWithOneRunStillNeedsSix(@TempDir Path out) throws Exception {
        List<String> grades = gradesOf(out, plan(out, planRow("a-b1", 1, 1, "fsync")),
                Set.of("a-b1"));
        assertTrue(grades.get(0).contains("imprecision: 1 of 6 repetitions available"),
                grades.get(0));
    }

    @Test
    void twoExperimentsAtOneAbsoluteRateAreTwoCells(@TempDir Path out) throws Exception {
        // CR-7: gen_plan can give E1 and E4 the same rate_ops_s. In one line,
        // E4's runs hid E1's lost ones and E4's failures downgraded E1.
        String e1 = planRow("a-b1", 1, 1, "fsync");
        String e4 = planRow("b-b1", 1, 2, "fsync").replace("\tE1\t", "\tE4\t");
        String otherPct = planRow("c-b1", 1, 3, "fsync").replace("\t75\t", "\t56.3\t");
        List<String> grades = gradesOf(out, plan(out, e1, e4, otherPct), Set.of());
        assertEquals(3, grades.size(), grades.toString());
        assertTrue(grades.stream().anyMatch(l -> l.contains("|7500|56.3|")), grades.toString());
        assertTrue(grades.stream().anyMatch(l -> l.contains("|E4,")), grades.toString());
    }
}
