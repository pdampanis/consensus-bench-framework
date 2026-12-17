package gr.thesis.bench.campaign;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
            boolean qualifies = StepLadder.notQualifying(CASES.resolve(f[0])).isEmpty();
            if (qualifies != f[1].equals("yes")) {
                wrong.add(f[0] + ": expected " + f[1] + " (" + f[2] + "), got "
                        + StepLadder.notQualifying(CASES.resolve(f[0])));
            }
        }
        assertEquals(List.of(), wrong);
    }

    @Test
    void aStepWithoutAManifestDoesNotQualify(@TempDir Path dir) throws Exception {
        assertEquals(List.of("no manifest"), StepLadder.notQualifying(dir));
    }
}
