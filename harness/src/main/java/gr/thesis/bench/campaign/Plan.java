package gr.thesis.bench.campaign;

import gr.thesis.bench.core.Scenario;
import gr.thesis.bench.core.SystemUnderTest;
import gr.thesis.bench.core.WorkloadEngine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * plan.tsv, as scripts/gen_plan.py writes it (PLAN 1.7): one row per run,
 * in execution order, read FAIL-CLOSED. Every row is turned into its Spec at
 * load time, so a bad row stops the plan before the first billed run, not
 * in the middle of the night.
 */
public final class Plan {

    /** The plan's columns; extra columns are allowed, missing ones are not. */
    static final List<String> COLUMNS = List.of("run_id", "seed", "block", "position", "exp",
            "system", "size", "scenario", "rate_pct", "rate_ops_s", "conflict", "durability",
            "routing", "window", "warmup", "duration", "fault_at", "target");

    /** Every campaign run uses the cross-system value size (F21). */
    static final int VALUE_SIZE_BYTES = 1024;

    /**
     * What a plan row adds to a run: written into its manifest and journal.
     *
     * @param ratePct the row's rate as a percentage of the system's OWN
     *        r_max (E4's shared rate gives the larger-r_max system a value
     *        below the matrix's 75, e.g. 56.3); the absolute rate is the
     *        Spec's ratePerSec, column rate_ops_s
     * @param faultTargetIndex the node a leader_kill row kills (0-based), or
     *        null when the row says "leader" (the leader detected at
     *        injection time, F13/F19) or the row has no fault
     * @param rep the row's replicate index in its block: how many earlier
     *        rows of the same block have the same system and cell (exp, size,
     *        scenario, rate_ops_s, conflict, durability, routing), counted
     *        in plan order when the plan is read, so it needs no column and a
     *        resume, which re-reads the plan, gets the same rep. It is not the
     *        run_id's trailing number (gen_plan's index before its shuffle).
     */
    public record Tag(long seed, int block, int position, double ratePct, Integer faultTargetIndex,
                      int rep) {
        /** A tag with rep 0. */
        public Tag(long seed, int block, int position, double ratePct, Integer faultTargetIndex) {
            this(seed, block, position, ratePct, faultTargetIndex, 0);
        }

        /** The seed of the row's key sequence: from the plan's seed, the
         *  block and the rep only, never the system or the cell. So the k-th
         *  replicate of a cell and the k-th replicate of another system's
         *  matching cell in a block issue the same keys, op for op, and two
         *  replicates of one cell (another rep or block) do not. */
        public long keySeed() {
            return gr.thesis.bench.core.WorkloadEngine.keySeedFor(seed, block, rep);
        }
    }

    public record Row(String runId, String exp, RemoteRunner.Spec template) {
        /** The row's Spec, writing under {@code out}. */
        public RemoteRunner.Spec toSpec(Path out, Path inventory, String sshUser) {
            RemoteRunner.Spec t = template;
            return new RemoteRunner.Spec(t.system(), t.scenario(), t.clusterSize(),
                    t.ratePerSec(), t.durationSecs(), t.warmupSecs(), t.window(),
                    t.valueSizeBytes(), t.conflictRatio(), t.faultAtSecs(),
                    t.packetLossPercent(), t.leaderlessTargetIndex(), out, t.runId(),
                    inventory, sshUser, t.options(), t.plan());
        }

        public int block() {
            return template.plan().block();
        }
    }

    private Plan() { }

    public static List<Row> parse(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file);
        if (lines.isEmpty()) {
            throw new IllegalArgumentException(file + " is empty");
        }
        String[] header = lines.get(0).split("\t", -1);
        Map<String, Integer> col = new HashMap<>();
        for (int i = 0; i < header.length; i++) {
            col.put(header[i], i);
        }
        List<String> missing = COLUMNS.stream().filter(c -> !col.containsKey(c)).toList();
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException(file + " lacks the columns " + missing);
        }

        List<Row> rows = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        Map<String, Integer> reps = new HashMap<>();   // block|system|cell -> rows so far
        Long seed = null;
        int lastBlock = 0, lastPosition = 0;
        Map<String, Long> ladderTop = new HashMap<>();   // STEP rows: (system, size) -> last rate
        for (int n = 1; n < lines.size(); n++) {
            if (lines.get(n).isBlank()) continue;
            String[] f = lines.get(n).split("\t", -1);
            String where = file.getFileName() + " line " + (n + 1);
            if (f.length != header.length) {
                throw new IllegalArgumentException(where + ": " + f.length + " fields, the header has "
                        + header.length);
            }
            try {
                Row row = row(f, col, reps);
                Tag tag = row.template().plan();
                if (!ids.add(row.runId())) {
                    throw new IllegalArgumentException("duplicate run_id " + row.runId());
                }
                if (seed != null && seed != tag.seed()) {
                    throw new IllegalArgumentException("seed " + tag.seed()
                            + " differs from the plan's seed " + seed);
                }
                seed = tag.seed();
                if (tag.block() < lastBlock
                        || (tag.block() == lastBlock && tag.position() <= lastPosition)) {
                    throw new IllegalArgumentException("block " + tag.block() + " position "
                            + tag.position() + " comes after block " + lastBlock + " position "
                            + lastPosition + " — rows must be in execution order");
                }
                lastBlock = tag.block();
                lastPosition = tag.position();
                if (StepLadder.isStep(row)) {   // review-B-P L6: the early stop reads rising rates
                    RemoteRunner.Spec s = row.template();
                    Long below = ladderTop.put(s.system() + "|" + s.clusterSize(), s.ratePerSec());
                    if (below != null && s.ratePerSec() <= below) {
                        throw new IllegalArgumentException("step " + s.ratePerSec()
                                + " ops/s does not rise above the ladder's previous step " + below
                                + " ops/s (" + s.system() + " n=" + s.clusterSize()
                                + "): a step ladder runs in rising rate order");
                    }
                }
                rows.add(row);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException(where + " (" + f[col.get("run_id")] + "): "
                        + e.getMessage(), e);
            }
        }
        if (rows.isEmpty()) {
            throw new IllegalArgumentException(file + " has no rows");
        }
        return List.copyOf(rows);
    }

    private static Row row(String[] f, Map<String, Integer> col, Map<String, Integer> reps) {
        java.util.function.Function<String, String> v = name -> f[col.get(name)].strip();
        String runId = v.apply("run_id");
        var system = SystemUnderTest.valueOf(v.apply("system").toUpperCase(Locale.ROOT));
        var scenario = Scenario.valueOf(v.apply("scenario").toUpperCase(Locale.ROOT));
        int size = Integer.parseInt(v.apply("size"));
        int block = Integer.parseInt(v.apply("block"));
        int position = Integer.parseInt(v.apply("position"));
        if (block < 1 || position < 1) {
            throw new IllegalArgumentException("block and position start at 1");
        }
        String faultAt = v.apply("fault_at");
        String target = v.apply("target");
        Integer targetIndex = null;
        if (scenario == Scenario.BASELINE) {
            if (!faultAt.equals("-") || !target.equals("-")) {
                throw new IllegalArgumentException("a baseline row has no fault: fault_at and"
                        + " target must be '-', got " + faultAt + " and " + target);
            }
        } else if (faultAt.equals("-")) {
            throw new IllegalArgumentException(scenario + " needs a fault_at, got '-'");
        } else if (!target.equals("leader")) {
            int node = Integer.parseInt(target);
            if (node < 1 || node > size) {
                throw new IllegalArgumentException("target node " + node
                        + " is outside the cluster (size " + size + ")");
            }
            targetIndex = node - 1;
        }
        double ratePct = Double.parseDouble(v.apply("rate_pct"));
        if (!(ratePct > 0 && ratePct <= 100)) {   // NaN too
            throw new IllegalArgumentException("rate_pct must be in (0, 100], got " + ratePct);
        }
        long rate = Long.parseLong(v.apply("rate_ops_s"));
        if (rate <= 0) {   // the engine would run it as saturation (CR-31)
            throw new IllegalArgumentException("rate_ops_s must be above 0, got " + rate);
        }
        double conflict = Double.parseDouble(v.apply("conflict"));
        // The rep's cell. Its fields are a subset of analyse.py's CELL_KEY,
        // so two replicates of one analysis cell are always in one cell here
        // and never share a key seed; a coarser cell can cost cross-system
        // pairing, never replicate independence.
        String cell = String.join("|", String.valueOf(block), system.name(), v.apply("exp"),
                String.valueOf(size), scenario.name(), String.valueOf(rate),
                String.valueOf(conflict), v.apply("durability"), v.apply("routing"));
        int rep = reps.merge(cell, 1, Integer::sum) - 1;
        var tag = new Tag(Long.parseLong(v.apply("seed")), block, position, ratePct,
                targetIndex, rep);
        // The Spec validates the rest (fault inside the run, ...) — now, at
        // load time, against a placeholder output path.
        var spec = new RemoteRunner.Spec(system, scenario, size, rate,
                Integer.parseInt(v.apply("duration")), Integer.parseInt(v.apply("warmup")),
                Integer.parseInt(v.apply("window")), VALUE_SIZE_BYTES, conflict,
                faultAt.equals("-") ? 0 : Integer.parseInt(faultAt), 0,
                targetIndex == null ? 0 : targetIndex, Path.of("."), runId, Path.of("."), "root",
                new RunOptions(v.apply("durability"), v.apply("routing")), tag);
        spec.identity();   // the run_id and variant checks, at load time
        // review-B2 S2: a variant the harness cannot run is refused here, so
        // the dry run (preflight) refuses it too, not only every attempt.
        RemoteRunner.requireImplemented(spec);
        requireCanBeValid(spec);
        return new Row(runId, v.apply("exp"), spec);
    }

    /**
     * CR-21: refuse a row that can never give a valid run. The first two are
     * refused on every attempt by RemoteSshProvider.start (PlanTest checks
     * that the sizes agree) and RemoteRunner.runHotStuff. The third runs, and
     * then always FAILs ValidityChecker's rate_adherence, which judges
     * [warmup, fault_at - OP_BOUND) and needs a second there.
     */
    private static void requireCanBeValid(RemoteRunner.Spec s) {
        List<Integer> sizes = switch (s.system()) {
            case HOTSTUFF -> List.of(4);
            case TENDERMINT -> List.of(4, 7);
            case KAFKA_ZK -> List.of(3);
            default -> List.of();   // any size the inventory has nodes for
        };
        if (!sizes.isEmpty() && !sizes.contains(s.clusterSize())) {
            throw new IllegalArgumentException(s.system() + " runs at size " + sizes
                    + " only, got " + s.clusterSize());
        }
        if (s.scenario() == Scenario.BASELINE) {
            return;
        }
        if (s.system() == SystemUnderTest.HOTSTUFF) {
            throw new IllegalArgumentException("HOTSTUFF runs baseline only, got " + s.scenario());
        }
        long bound = WorkloadEngine.OP_BOUND_MILLIS / 1_000;
        if (s.faultAtSecs() <= s.warmupSecs() + bound) {
            throw new IllegalArgumentException("fault_at " + s.faultAtSecs() + " must be more than "
                    + bound + " s after the warmup ends (" + s.warmupSecs()
                    + " s): no earlier fault leaves a second for the validity gates to judge");
        }
    }
}
