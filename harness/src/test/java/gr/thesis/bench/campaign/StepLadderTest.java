package gr.thesis.bench.campaign;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D22's step rule in the runner. The cases are SHARED with
 * scripts/step_test.py (its selftest reads the same directory), so the
 * runner that stops a ladder and the script that builds rates.json judge a
 * step by one rule.
 */
class StepLadderTest {

    static final Path CASES = Path.of("src/test/resources/step-qualification");

    @Test
    void everySharedCaseGetsItsExpectedVerdict() throws Exception {
        List<String> lines = Files.readAllLines(CASES.resolve("cases.tsv"));
        assertTrue(lines.size() > 10, "the shared cases are there: " + lines.size());
        List<String> wrong = new ArrayList<>();
        for (String line : lines.subList(1, lines.size())) {
            String[] f = line.split("\t");
            List<String> got = StepLadder.notQualifying(CASES.resolve(f[0]));
            // f[3]: what the reason says, so a case cannot fail for another one
            if (got.isEmpty() != f[1].equals("yes")
                    || f[1].equals("no") && !String.join(", ", got).contains(f[3])) {
                wrong.add(f[0] + ": expected " + f[1] + " (" + f[2] + "; " + f[3] + "), got " + got);
            }
        }
        assertEquals(List.of(), wrong);
    }

    @Test
    void aStepWithoutAManifestDoesNotQualify(@TempDir Path dir) throws Exception {
        assertEquals(List.of("no manifest"), StepLadder.notQualifying(dir));
    }

    @Test
    void aCorruptStepFileIsAnIOExceptionThatNamesTheFile(@TempDir Path dir) throws Exception {
        // review L5: the runner aborts on an IOException with its message; a
        // RuntimeException would end the run with a stack trace instead, and
        // a message without the file sends the operator searching.
        Path m = dir.resolve("manifest.json");
        Files.writeString(m, "{\"status\": \"compl");
        IOException e = assertThrows(IOException.class, () -> StepLadder.notQualifying(dir));
        assertTrue(e.getMessage().contains(m.toString()), e.getMessage());

        Files.copy(CASES.resolve("clean/manifest.json"), m, StandardCopyOption.REPLACE_EXISTING);
        for (String file : List.of("throughput.csv", "outcomes.csv")) {
            Files.copy(CASES.resolve("error-in-window/" + file), dir.resolve(file),
                    StandardCopyOption.REPLACE_EXISTING);
        }
        for (String file : List.of("throughput.csv", "outcomes.csv")) {
            Path f = dir.resolve(file);
            byte[] good = Files.readAllBytes(f);
            Files.writeString(f, "3,x\nbroken\n", StandardOpenOption.APPEND);
            e = assertThrows(IOException.class, () -> StepLadder.notQualifying(dir), file);
            assertTrue(e.getMessage().contains(f.toString()), e.getMessage());
            Files.write(f, good);
        }
        // CR-32: a due count that is no number, or a line cut before it.
        Path f = dir.resolve("outcomes.csv");
        for (String line : List.of("3,1000,0,0,x\n", "3,1000,0,0\n")) {
            Files.writeString(f, "t_off,committed,rejected,indeterminate,due_committed\n" + line);
            e = assertThrows(IOException.class, () -> StepLadder.notQualifying(dir), line);
            assertTrue(e.getMessage().contains(f.toString()), e.getMessage());
        }
    }

    @Test
    void aTreeWithoutDueCommittedStopsItsLadderAndSaysWhy(@TempDir Path out) throws Exception {
        // CR-32: steps of a harness before D46 are data that cannot be judged.
        // A resume neither crashes nor counts them as qualifying.
        List<Plan.Row> rows = plan(out, step("etcd", 100, 1, 1), step("etcd", 200, 1, 2),
                step("etcd", 300, 1, 3));
        runPlan(rows.subList(0, 2), out, spec -> {
            finish(spec, true);
            Files.writeString(spec.identity().dir(out).resolve("outcomes.csv"),
                    "t_off,committed,rejected,indeterminate\n");
        });
        List<String> executed = new ArrayList<>();
        runPlan(rows, out, failingAt(Set.of(), executed));
        assertEquals(List.of(), executed);
        assertTrue(Files.readString(out.resolve("skipped.tsv"))
                .contains("outcomes.csv has no due_committed column"));
    }

    // ---- the step test in campaign-run --plan: no retry, early stop, ledger ----

    /** A step-test row as scripts/step_test.py writes it (2 s warmup, 6 s run). */
    private static String step(String system, long rate, int block, int position) {
        String options = system.equals("paxos") ? "in-memory\tsingle-entry" : "fsync\tround_robin";
        return system + "-n3-step-r" + rate + "\t0\t" + block + "\t" + position + "\tSTEP\t"
                + system + "\t3\tbaseline\t100\t" + rate + "\t0.0\t" + options + "\t"
                + rate * 6 + "\t2\t6\t-\t-\n";
    }

    private static List<Plan.Row> plan(Path dir, String... rows) throws Exception {
        Path f = dir.resolve("step-plan.tsv");
        Files.writeString(f, PlanTest.HEADER + String.join("", rows));
        return Plan.parse(f);
    }

    /** What a finished step leaves: a manifest and throughput.csv that
     *  qualify (100 %, clean) or do not (80 %, 40 errors, status failed). */
    private static void finish(RemoteRunner.Spec spec, boolean qualifies) throws Exception {
        Path dir = spec.identity().dir(spec.out());
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), "{\n  \"run_id\": \"" + spec.runId()
                + "\",\n  \"system\": \"" + spec.system().name().toLowerCase()
                + "\",\n  \"scenario\": \"baseline\",\n  \"rate_ops_s\": " + spec.ratePerSec()
                + ",\n  \"warmup_secs\": 2,\n  \"duration_secs\": 6,\n  \"errors\": "
                + (qualifies ? 0 : 40) + ",\n  \"omitted_by_schedule\": 0,\n  \"status\": \""
                + (qualifies ? "complete" : "failed") + "\"\n}\n");
        StringBuilder tp = new StringBuilder();
        StringBuilder oc = new StringBuilder("t_off,committed,rejected,indeterminate,due_committed\n");
        for (int t = 0; t < 6; t++) {
            long ops = qualifies ? spec.ratePerSec() : spec.ratePerSec() * 8 / 10;
            tp.append(t).append(',').append(ops).append('\n');
            oc.append(t + "," + ops + ",0,0," + ops + "\n");
        }
        Files.writeString(dir.resolve("outcomes.csv"), oc.toString());
        Files.writeString(dir.resolve("throughput.csv"), tp.toString());
    }

    /** A cell runner whose steps qualify except at the given rates. */
    private static MatrixRunner.CellRunner failingAt(Set<Long> rates, List<String> executed) {
        return spec -> {
            executed.add(spec.runId());
            finish(spec, !rates.contains(spec.ratePerSec()));
        };
    }

    private static MatrixRunner.Summary runPlan(List<Plan.Row> rows, Path out,
                                                MatrixRunner.CellRunner runner) {
        return MatrixRunner.runPlan(rows, runner, false, out, Path.of("inv"), "root");
    }

    private static final String[] ETCD_7 = {step("etcd", 100, 1, 1), step("etcd", 200, 1, 2),
            step("etcd", 300, 1, 3), step("etcd", 400, 1, 4), step("etcd", 500, 1, 5),
            step("etcd", 600, 1, 6), step("etcd", 700, 1, 7)};

    @Test
    void aLadderStopsAfterTwoConsecutiveStepsThatDoNotQualify(@TempDir Path out) throws Exception {
        List<String> rows = new ArrayList<>(List.of(ETCD_7));
        rows.addAll(List.of(step("paxos", 100, 2, 1), step("paxos", 200, 2, 2),
                step("paxos", 300, 2, 3)));
        List<String> executed = new ArrayList<>();
        // etcd: 200 fails, 300 qualifies (not consecutive), 400 and 500 fail.
        MatrixRunner.Summary s = runPlan(plan(out, rows.toArray(String[]::new)), out,
                failingAt(Set.of(200L, 400L, 500L), executed));

        assertEquals(List.of("etcd-n3-step-r100", "etcd-n3-step-r200", "etcd-n3-step-r300",
                "etcd-n3-step-r400", "etcd-n3-step-r500", "paxos-n3-step-r100",
                "paxos-n3-step-r200", "paxos-n3-step-r300"), executed,
                "the etcd ladder stops; the paxos ladder is another ladder and runs on");
        assertEquals(8, s.ran());
        assertEquals(2, s.skipped());
        assertEquals(0, s.failed());
        // The ledger: skipped by design, with the two steps that stopped it.
        List<String> ledger = Files.readAllLines(out.resolve("skipped.tsv"));
        assertEquals("run_id\tstopped_after\treason", ledger.get(0));
        assertEquals(3, ledger.size(), ledger.toString());
        for (int k = 1; k <= 2; k++) {
            String[] f = ledger.get(k).split("\t");
            assertEquals("etcd-n3-step-r" + (500 + 100 * k), f[0]);
            assertEquals("etcd-n3-step-r400,etcd-n3-step-r500", f[1]);
            assertTrue(f[2].contains("2 consecutive steps") && f[2].contains("D22"), f[2]);
        }
        String journal = Files.readString(out.resolve("journal.jsonl"));
        assertTrue(journal.contains("\"run_id\":\"etcd-n3-step-r700\"")
                && journal.contains("\"outcome\":\"skipped\""), journal);
    }

    @Test
    void aStepIsNeverRetriedAndAThrownStepDoesNotQualify(@TempDir Path out) throws Exception {
        List<String> executed = new ArrayList<>();
        MatrixRunner.Summary s = runPlan(plan(out, step("etcd", 100, 1, 1), step("etcd", 200, 1, 2),
                step("etcd", 300, 1, 3)), out, spec -> {
                    executed.add(spec.runId());
                    if (spec.ratePerSec() == 100) {
                        throw new IllegalStateException("cluster never formed (simulated)");
                    }
                    finish(spec, false);
                });

        // 100 threw (no data), 200 failed: two in a row stop the ladder.
        // Neither is retried: a failed step above saturation is data.
        assertEquals(List.of("etcd-n3-step-r100", "etcd-n3-step-r200"), executed);
        assertEquals(1, s.failed());
        assertEquals(1, s.skipped());
        assertFalse(Files.readString(out.resolve("journal.jsonl")).contains("\"retry\":true"));
        assertTrue(Files.readString(out.resolve("skipped.tsv"))
                .contains("etcd-n3-step-r300\tetcd-n3-step-r100,etcd-n3-step-r200\t"));

        // A resume does not rerun the step that threw: the journal holds its attempt.
        executed.clear();
        runPlan(plan(out, step("etcd", 100, 1, 1), step("etcd", 200, 1, 2),
                step("etcd", 300, 1, 3)), out, failingAt(Set.of(), executed));
        assertEquals(List.of(), executed);
    }

    @Test
    void aResumeNeitherRerunsAStepNorUnskipsOne(@TempDir Path out) throws Exception {
        List<Plan.Row> rows = plan(out, ETCD_7);
        runPlan(rows, out, failingAt(Set.of(400L, 500L), new ArrayList<>()));
        String ledger = Files.readString(out.resolve("skipped.tsv"));

        // Rerun the same command: every step qualifies now, so a runner that
        // re-judged or reran anything would show it.
        List<String> executed = new ArrayList<>();
        MatrixRunner.Summary s = runPlan(rows, out, failingAt(Set.of(), executed));
        assertEquals(List.of(), executed, "failed steps are data, skipped ones stay skipped");
        assertEquals(7, s.skipped());
        assertEquals(ledger, Files.readString(out.resolve("skipped.tsv")), "no line twice");
    }

    /** A loadgen kill: the JVM dies inside a step, nothing is caught. */
    private static final class Killed extends Error { }

    @Test
    void afterALoadgenKillOnlyTheUnfinishedStepRunsAgain(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("out");
        List<Plan.Row> rows = plan(dir, step("etcd", 100, 1, 1), step("etcd", 200, 1, 2),
                step("etcd", 300, 1, 3), step("etcd", 400, 1, 4), step("etcd", 500, 1, 5));
        assertThrows(Killed.class, () -> runPlan(rows, out, spec -> {
            if (spec.ratePerSec() == 300) {
                Files.createDirectories(spec.identity().dir(spec.out()));   // half a run
                throw new Killed();
            }
            finish(spec, spec.ratePerSec() == 100);
        }));

        List<String> executed = new ArrayList<>();
        runPlan(rows, out, failingAt(Set.of(300L), executed));
        // 100 qualified, 200 failed (data, not rerun); 300 never finished, so
        // it runs, fails, and with 200 stops the ladder: 400 and 500 skipped.
        assertEquals(List.of("etcd-n3-step-r300"), executed);
        assertTrue(Files.isDirectory(dir.resolve("failed-attempts/out/etcd-n3-step-r300-1")),
                "the half run is set aside, as for any attempt");
        List<String> ledger = Files.readAllLines(out.resolve("skipped.tsv"));
        assertEquals(List.of("etcd-n3-step-r400", "etcd-n3-step-r500"),
                ledger.subList(1, ledger.size()).stream().map(l -> l.split("\t")[0]).toList());
        assertTrue(ledger.get(1).contains("\tetcd-n3-step-r200,etcd-n3-step-r300\t"), ledger.get(1));
    }

    @Test
    void campaignRowsKeepTheirRetry(@TempDir Path out) throws Exception {
        // Only STEP rows lose the retry: an E1 row that failed is retried once.
        String e1 = "etcd-n3-r75-b1\t42\t1\t1\tE1\tetcd\t3\tbaseline\t75\t7500\t0.0\tfsync"
                + "\tround_robin\t400\t60\t180\t-\t-\n";
        List<String> executed = new ArrayList<>();
        runPlan(plan(out, e1), out, spec -> {
            executed.add(spec.runId());
            finish(spec, false);
        });
        assertEquals(List.of("etcd-n3-r75-b1", "etcd-n3-r75-b1"), executed);
        assertFalse(Files.exists(out.resolve("skipped.tsv")));
    }

    @Test
    void aLedgerWithoutItsHeaderLosesNoLine(@TempDir Path out) throws Exception {
        // review N1: a kill between creating skipped.tsv and its first write
        // leaves it empty. The next stop must still write the header, and a
        // resume must not take a data line for the header.
        Files.createDirectories(out);
        Files.writeString(out.resolve("skipped.tsv"), "");
        List<Plan.Row> rows = plan(out, ETCD_7);
        runPlan(rows, out, failingAt(Set.of(400L, 500L), new ArrayList<>()));
        List<String> ledger = Files.readAllLines(out.resolve("skipped.tsv"));
        assertEquals("run_id\tstopped_after\treason", ledger.get(0));
        assertEquals(3, ledger.size(), ledger.toString());

        Files.write(out.resolve("skipped.tsv"), ledger.subList(1, 3));   // a headerless ledger
        runPlan(rows, out, failingAt(Set.of(), new ArrayList<>()));
        assertEquals(ledger.subList(1, 3), Files.readAllLines(out.resolve("skipped.tsv")),
                "no line read as the header, none written twice");
    }
}
