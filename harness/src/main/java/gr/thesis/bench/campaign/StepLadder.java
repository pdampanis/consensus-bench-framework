package gr.thesis.bench.campaign;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The pilot's step test (PLAN 5.5, D22) in the plan runner. A row whose
 * exp is {@value #EXP} (scripts/step_test.py) is one step of a ladder, the
 * plan's rows of one (system, size) in plan order.
 */
final class StepLadder {

    static final String EXP = "STEP";
    /** D22: achieved >= 95 % of offered. */
    static final double QUALIFY_SHARE = 0.95;

    private static final ObjectMapper JSON = new ObjectMapper();

    private StepLadder() { }

    /**
     * D22 for one step's run directory: status complete, errors 0,
     * omitted_by_schedule 0, and the mean committed ops/s over [warmup,
     * duration) >= 95 % of rate_ops_s, a missing second counting as 0 ops
     * (analyse.py's read_throughput). scripts/step_test.py judge() is the
     * same rule; both are tested on the shared cases in
     * src/test/resources/step-qualification.
     *
     * @return why the step does not qualify; empty when it qualifies
     */
    static List<String> notQualifying(Path runDir) throws IOException {
        Path manifest = runDir.resolve("manifest.json");
        if (!Files.exists(manifest)) {
            return List.of("no manifest");
        }
        JsonNode m = JSON.readTree(Files.readString(manifest));
        List<String> why = new ArrayList<>();
        String status = m.path("status").asText("");
        if (!"complete".equals(status)) {
            why.add("status " + status);
        }
        JsonNode errors = m.get("errors"), unsent = m.get("omitted_by_schedule");
        if (errors == null || !errors.isNumber() || unsent == null || !unsent.isNumber()) {
            why.add("the manifest has no errors or omitted_by_schedule count");
        } else {
            if (errors.asLong() > 0) why.add(errors.asLong() + " errors");
            if (unsent.asLong() > 0) why.add(unsent.asLong() + " unsent");
        }
        long rate = m.path("rate_ops_s").asLong(0);
        JsonNode duration = m.get("duration_secs");
        Double achieved = duration == null || !duration.isNumber() ? null
                : meanOpsPerSecond(runDir, m.path("warmup_secs").asInt(0), duration.asInt());
        if (rate <= 0) {
            why.add("the manifest has no rate_ops_s");
        } else if (achieved == null) {
            why.add("no throughput in [warmup, duration)");
        } else if (achieved < QUALIFY_SHARE * rate) {
            why.add(String.format(java.util.Locale.ROOT, "achieved %.1f %% < %.0f %%",
                    100 * achieved / rate, 100 * QUALIFY_SHARE));
        }
        return why;
    }

    /** throughput.csv's mean over every second t in [from, to), a missing
     *  second counting as 0; null without the file or the seconds. */
    private static Double meanOpsPerSecond(Path runDir, int from, int to) throws IOException {
        Path f = runDir.resolve("throughput.csv");
        if (!Files.exists(f) || to <= from) {
            return null;
        }
        Map<Integer, Double> perSecond = new HashMap<>();
        for (String line : Files.readAllLines(f)) {
            line = line.strip();
            if (line.isEmpty()) continue;
            int comma = line.indexOf(',');
            perSecond.put(Integer.parseInt(line.substring(0, comma).strip()),
                    Double.parseDouble(line.substring(comma + 1).strip()));
        }
        double sum = 0;
        for (int t = from; t < to; t++) {
            sum += perSecond.getOrDefault(t, 0.0);
        }
        return sum / (to - from);
    }
}
