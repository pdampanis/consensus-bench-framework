package gr.thesis.bench.campaign;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import gr.thesis.bench.validity.ValidityChecker;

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
 * plan's rows of one (system, size) in plan order, rates rising.
 *
 * <p>A step runs once: a step that fails above saturation is data, not an
 * accident, so it is never retried, and a resume never reruns a step that
 * finished (its manifest exists, or the journal shows its attempt threw).
 * A ladder stops after {@value #STOP_AFTER} CONSECUTIVE finished steps that
 * do not qualify (two, not one: one transient stall must not end a ladder);
 * its remaining steps are skipped by design and listed in
 * {@code <out>/}{@value #LEDGER} with the two steps that stopped it, which
 * verify.sh and step_test.py read. The state is rebuilt from disk, so a
 * resume after a loadgen kill decides exactly as the first pass did.
 */
final class StepLadder {

    static final String EXP = "STEP";
    /** D22: achieved >= 95 % of offered. */
    static final double QUALIFY_SHARE = 0.95;
    static final int STOP_AFTER = 2;
    static final String LEDGER = "skipped.tsv";
    static final String LEDGER_HEADER = "run_id\tstopped_after\treason";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path out;
    /** run_id of every step skipped by design: the ledger as read and written. */
    private final java.util.Set<String> skipped = new java.util.HashSet<>();
    /** run_id of every step whose attempt finished, per the journal. */
    private final java.util.Set<String> attempted = new java.util.HashSet<>();
    /** Per ladder (system|size), its steps so far that were not skipped. */
    private final Map<String, List<RemoteRunner.Spec>> ladders = new HashMap<>();

    private StepLadder(Path out) {
        this.out = out;
    }

    static boolean isStep(Plan.Row row) {
        return EXP.equals(row.exp());
    }

    /** The state a (resumed) plan run starts from: the ledger and the journal in out. */
    static StepLadder resume(Path out) throws IOException {
        StepLadder s = new StepLadder(out);
        Path ledger = out.resolve(LEDGER);
        if (Files.exists(ledger)) {
            for (String line : Files.readAllLines(ledger)) {   // N1: the header only if it is there
                if (!line.isBlank() && !line.equals(LEDGER_HEADER)) s.skipped.add(line.split("\t", 2)[0]);
            }
        }
        Path journal = out.resolve("journal.jsonl");
        if (Files.exists(journal)) {
            for (String line : Files.readAllLines(journal)) {
                try {
                    JsonNode j = JSON.readTree(line);
                    String outcome = j.path("outcome").asText("");
                    if (j.hasNonNull("run_id") && !outcome.equals("skipped")) {
                        s.attempted.add(j.get("run_id").asText());
                    }
                } catch (IOException truncated) {
                    // the last line of a killed run: that attempt did not finish
                }
            }
        }
        return s;
    }

    /**
     * What to do with this step, in plan order.
     * @return null to run it; else why it is skipped (the journal detail)
     */
    String skipReason(RemoteRunner.Spec step) throws IOException {
        if (skipped.contains(step.runId())) {
            return "skipped by design: listed in " + LEDGER + " (resume)";
        }
        List<RemoteRunner.Spec> before = ladders.computeIfAbsent(
                step.system().name().toLowerCase() + "|" + step.clusterSize(), k -> new ArrayList<>());
        List<String> own = verdict(step);
        if (own != null) {
            before.add(step);
            return own.isEmpty() ? "already complete (resume)"
                    : "already ran, does not qualify (resume): a step is never rerun";
        }
        if (before.size() >= STOP_AFTER) {
            List<RemoteRunner.Spec> last = before.subList(before.size() - STOP_AFTER, before.size());
            List<String> why = new ArrayList<>();
            for (RemoteRunner.Spec s : last) {
                List<String> v = verdict(s);
                if (v == null || v.isEmpty()) {
                    why = null;
                    break;
                }
                why.add(s.runId() + ": " + String.join(", ", v));
            }
            if (why != null) {
                String reason = "ladder stopped: " + STOP_AFTER
                        + " consecutive steps do not qualify under D22 (" + String.join("; ", why) + ")";
                record(step, last.stream().map(RemoteRunner.Spec::runId).toList(), reason);
                return reason;
            }
        }
        before.add(step);
        return null;
    }

    /** After the step's attempt returned or threw: it ran, whatever it left. */
    void attempted(RemoteRunner.Spec step) {
        attempted.add(step.runId());
    }

    /** null while the step has not run; else why it does not qualify (empty: it does). */
    private List<String> verdict(RemoteRunner.Spec step) throws IOException {
        Path dir = step.identity().dir(step.out());
        if (Files.exists(dir.resolve("manifest.json"))) {
            return notQualifying(dir);
        }
        return attempted.contains(step.runId()) ? List.of("no manifest after its attempt (it threw or wrote none)") : null;
    }

    private void record(RemoteRunner.Spec step, List<String> stoppedAfter, String reason)
            throws IOException {
        Files.createDirectories(out);
        Path ledger = out.resolve(LEDGER);
        String head = Files.exists(ledger) && Files.size(ledger) > 0 ? "" : LEDGER_HEADER + "\n";
        Files.writeString(ledger, head + step.runId() + "\t" + String.join(",", stoppedAfter)
                        + "\t" + reason.replace('\t', ' ') + "\n",
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        skipped.add(step.runId());
    }

    /**
     * D22 for one step's run directory: status complete, 0 errors in the
     * status window [warmup, end) (the manifest's errors less those that
     * completed in a warmup second per outcomes.csv; without outcomes.csv
     * the whole-run count, which is stricter), omitted_by_schedule 0, and
     * the mean committed ops/s over [warmup, duration) >= 95 % of
     * rate_ops_s, a missing second counting as 0 ops (analyse.py's
     * read_throughput), and a PASS of the campaign's rate_adherence gate
     * (D46, CR-32), so r_max is a rate that passes it; a gate that could not
     * judge the step is not a PASS. scripts/step_test.py judge() is the same
     * rule; both are tested on the shared cases in
     * src/test/resources/step-qualification.
     *
     * @return why the step does not qualify; empty when it qualifies
     */
    static List<String> notQualifying(Path runDir) throws IOException {
        Path manifest = runDir.resolve("manifest.json");
        if (!Files.exists(manifest)) {
            return List.of("no manifest");
        }
        JsonNode m;
        try {
            m = JSON.readTree(Files.readString(manifest));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw malformed(manifest, e);
        }
        List<String> why = new ArrayList<>();
        String status = m.path("status").asText("");
        if (!"complete".equals(status)) {
            why.add("status " + status);
        }
        JsonNode errors = m.get("errors"), unsent = m.get("omitted_by_schedule");
        if (errors == null || !errors.isNumber() || unsent == null || !unsent.isNumber()) {
            why.add("the manifest has no errors or omitted_by_schedule count");
        } else {
            long inWindow = errors.asLong() - warmupErrors(runDir, m.path("warmup_secs").asInt(0));
            if (inWindow < 0) why.add("outcomes.csv counts more warmup errors than the manifest has");
            if (inWindow > 0) why.add(inWindow + " errors");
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
        if (rate > 0) {
            ValidityChecker.GateResult held;
            try {
                held = ValidityChecker.rateAdherence(runDir, m);
            } catch (RuntimeException e) {   // throughput.csv parsed above: only outcomes.csv is left
                throw malformed(runDir.resolve("outcomes.csv"), e);
            }
            if (held.state() != ValidityChecker.State.PASS) {
                why.add("rate_adherence " + held.state() + ": " + held.detail());
            }
        }
        return why;
    }

    /** outcomes.csv's rejected + indeterminate that completed in a second
     *  t < warmup; 0 without the file. */
    private static long warmupErrors(Path runDir, int warmup) throws IOException {
        Path f = runDir.resolve("outcomes.csv");
        if (!Files.exists(f)) {
            return 0;
        }
        List<String> lines = Files.readAllLines(f);
        try {
            List<String> head = List.of(lines.get(0).strip().split(","));
            int t = head.indexOf("t_off"), rej = head.indexOf("rejected"), ind = head.indexOf("indeterminate");
            long sum = 0;
            for (String line : lines.subList(1, lines.size())) {
                if (line.isBlank()) continue;
                String[] c = line.strip().split(",");
                if (Integer.parseInt(c[t]) < warmup) {
                    sum += Long.parseLong(c[rej]) + Long.parseLong(c[ind]);
                }
            }
            return sum;
        } catch (RuntimeException e) {
            throw malformed(f, e);
        }
    }

    /** throughput.csv's mean over every second t in [from, to), a missing
     *  second counting as 0; null without the file or the seconds. */
    private static Double meanOpsPerSecond(Path runDir, int from, int to) throws IOException {
        Path f = runDir.resolve("throughput.csv");
        if (!Files.exists(f) || to <= from) {
            return null;
        }
        Map<Integer, Double> perSecond = new HashMap<>();
        try {
            for (String line : Files.readAllLines(f)) {
                line = line.strip();
                if (line.isEmpty()) continue;
                int comma = line.indexOf(',');
                perSecond.put(Integer.parseInt(line.substring(0, comma).strip()),
                        Double.parseDouble(line.substring(comma + 1).strip()));
            }
        } catch (RuntimeException e) {
            throw malformed(f, e);
        }
        double sum = 0;
        for (int t = from; t < to; t++) {
            sum += perSecond.getOrDefault(t, 0.0);
        }
        return sum / (to - from);
    }

    /** review L5: a corrupt step file stops the plan (the runner aborts on an
     *  IOException) with a message that names the file. */
    private static IOException malformed(Path f, Exception e) {
        return new IOException(f + ": malformed (" + e.getClass().getSimpleName() + ": "
                + e.getMessage() + ")", e);
    }
}
