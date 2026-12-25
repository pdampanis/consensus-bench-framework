package gr.thesis.bench;

import gr.thesis.bench.core.LatencyRecorder;
import gr.thesis.bench.core.Scenario;
import gr.thesis.bench.core.SystemUnderTest;
import gr.thesis.bench.core.WorkloadEngine;
import gr.thesis.bench.driver.ConsensusDriver;
import gr.thesis.bench.driver.EtcdDriver;
import gr.thesis.bench.driver.EtcdHttpDriver;
import gr.thesis.bench.results.CsvResultsWriter;
import gr.thesis.bench.topology.LocalDockerProvider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Minimal CLI for smoke runs. M1.3 replaces this with picocli.
 *
 * Three commands:
 *   (default)   run against an ALREADY-RUNNING etcd endpoint (M0 behavior)
 *   local-run   clean -> deploy fresh Dockerized etcd -> run -> teardown,
 *               one command, teardown guaranteed (P0.3)
 *   remote-run  ONE campaign cell against the real VMs (M3.3 session mode):
 *               inventory-typed topology, golden-tested provider/injector,
 *               per-system driver, results labelled with the inventory's
 *               ENVIRONMENT (aws|hetzner|compose). Runs ON the
 *               loadgen VM. See docs/PER_ALGORITHM_TEST_GUIDE.md.
 *   campaign-run  ONE SYSTEM BLOCK (M3.3-full): every cell of
 *               scenarios x rates x conflicts x reps, seeded shuffle,
 *               manifest-resume, failure-continues. --dry-run previews the
 *               ordered cell list — the operator's preflight.
 *               With --plan plan.tsv (scripts/gen_plan.py) it runs the
 *               interleaved campaign instead, row by row (PLAN 1.7).
 *   oracle-run  G3 (PLAN 5.4): start the cluster as remote-run does, run one
 *               native benchmark command against it on the loadgen
 *               (--command, scripts/g3.sh), stop the cluster.
 */
public final class Main {

    // Deliberately NO static Logger here: slf4j-simple freezes its
    // configuration on the first LoggerFactory call, and the -v decision
    // must be made before that happens (see main()).

    public static void main(String[] args) throws Exception {
        // With 2 CPUs (the loadgen) Java's common pool has parallelism 1, and
        // java.net.http then completes every request on a NEW thread: extra
        // latency for Paxos, EPaxos and CometBFT that etcd's gRPC client does
        // not have. Two pool threads end that. Set before anything uses the pool.
        String pool = "java.util.concurrent.ForkJoinPool.common.parallelism";
        if (Runtime.getRuntime().availableProcessors() <= 2 && System.getProperty(pool) == null) {
            System.setProperty(pool, "2");
        }
        boolean local = args.length > 0 && "local-run".equals(args[0]);
        boolean remote = args.length > 0 && "remote-run".equals(args[0]);
        boolean campaign = args.length > 0 && "campaign-run".equals(args[0]);
        boolean oracle = args.length > 0 && "oracle-run".equals(args[0]);
        Map<String, String> a = parse(local || remote || campaign || oracle
                ? Arrays.copyOfRange(args, 1, args.length) : args);

        // -v/--verbose raises the level to DEBUG: every phase boundary and
        // the per-second reporter become visible. Default INFO stays quiet —
        // including the container libraries, whose INFO chatter would drown
        // the four summary lines.
        if (a.containsKey("verbose")) {
            System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "debug");
            System.setProperty("org.slf4j.simpleLogger.log.org.testcontainers", "info");
            System.setProperty("org.slf4j.simpleLogger.log.tc", "info");
            System.setProperty("org.slf4j.simpleLogger.log.com.github.dockerjava", "info");
        } else {
            System.setProperty("org.slf4j.simpleLogger.log.org.testcontainers", "warn");
            System.setProperty("org.slf4j.simpleLogger.log.tc", "warn");
            System.setProperty("org.slf4j.simpleLogger.log.com.github.dockerjava", "warn");
        }
        System.setProperty("org.slf4j.simpleLogger.showDateTime", "true");
        System.setProperty("org.slf4j.simpleLogger.dateTimeFormat", "HH:mm:ss.SSS");
        Logger log = LoggerFactory.getLogger(Main.class);

        if (campaign) {
            int code = campaignRun(a);
            if (code != 0) {
                System.exit(code);   // 2 = the N-7 breaker stopped the block
            }
        } else if (remote) {
            remoteRun(a);
        } else if (oracle) {
            oracleRun(a);
        } else if (local) {
            localRun(a, log);
        } else {
            endpointRun(a, log);
        }
    }

    /** M3.3-full: one SYSTEM BLOCK — the campaign's execution unit. Sweep
     *  rates are operator inputs (25/50/75% of the measured saturation from
     *  a prior sat block — the runbook's procedure); failover distributions
     *  are their own block (--scenarios leader_kill --reps 30).
     *  @return the process exit code (2 when the N-7 breaker tripped) */
    static int campaignRun(Map<String, String> a) throws Exception {   // package-private: tested
        if (a.containsKey("plan")) {
            return planRun(a);
        }
        requireKnownKeys(a, java.util.Set.of("inventory", "system", "size", "scenarios",
                "rates", "conflicts", "reps", "seed", "out", "ssh-user", "dry-run", "verbose",
                "simulation"));
        String systemArg = a.get("system");
        if (systemArg == null) {
            throw new IllegalArgumentException("--system is required (one block per system)");
        }
        var system = SystemUnderTest.valueOf(systemArg.toUpperCase(java.util.Locale.ROOT));
        var scenarios = Arrays.stream(a.getOrDefault("scenarios", "baseline").split(","))
                .map(s -> Scenario.valueOf(s.strip().toUpperCase(java.util.Locale.ROOT)))
                .toList();
        var rates = Arrays.stream(a.getOrDefault("rates", "0").split(","))
                .map(String::strip).map(Long::parseLong).toList();
        var conflicts = Arrays.stream(a.getOrDefault("conflicts", "0").split(","))
                .map(String::strip).map(Double::parseDouble).toList();
        long seed = Long.parseLong(a.getOrDefault("seed", "20260718"));
        int size = Integer.parseInt(a.getOrDefault("size",
                String.valueOf(system.defaultClusterSize())));
        Path out = Path.of(a.getOrDefault("out", "results"));
        Path inventory = Path.of(a.getOrDefault("inventory", "deploy/inventory.env"));
        String sshUser = a.getOrDefault("ssh-user", "root");
        // Fail closed once, before any cell, dry run included: a stale or
        // incomplete inventory must fail the preflight, not the first cell.
        gr.thesis.bench.campaign.Inventory.parse(inventory);

        // D12: a NAMED simulation is the campaign's unit of intent. Rates stay
        // an operator input even here, because the runbook's 25/50/75% points
        // come from a PRIOR block's measured saturation — a constant cannot
        // know them. An unknown name fails closed against the real set rather
        // than silently running the default (F32's rule, applied to a value).
        String simName = a.get("simulation");
        if (simName != null) {
            var builders = gr.thesis.bench.campaign.Simulations.byName();
            var builder = builders.get(simName);
            if (builder == null) {
                throw new IllegalArgumentException("unknown --simulation " + simName
                        + " (valid: " + builders.keySet() + ")");
            }
            // CR-12: a flag the simulation drops is refused, as planRun does:
            // else another experiment runs than the one typed.
            for (String k : java.util.List.of("scenarios", "conflicts", "reps")) {
                if (a.containsKey(k)) {
                    throw new IllegalArgumentException("--" + k + " is not allowed with"
                            + " --simulation " + simName + ": the simulation fixes it");
                }
            }
            var named = builder.build(system, size, rates, seed, out, inventory, sshUser);
            if (!named.rates().equals(rates)) {
                throw new IllegalArgumentException("--simulation " + simName + " runs --rates "
                        + named.rates() + " only, got " + rates + ": one block per rate");
            }
            if (a.containsKey("size") && named.clusterSize() != size) {
                throw new IllegalArgumentException("--simulation " + simName + " runs --size "
                        + named.clusterSize() + " only, got " + size);
            }
            return underLocks(inventory, named.out(), a.containsKey("dry-run"), () ->
                    gr.thesis.bench.campaign.MatrixRunner.run(named,
                            gr.thesis.bench.campaign.RemoteRunner::run, a.containsKey("dry-run"))
                            .exitCode());
        }

        var block = gr.thesis.bench.campaign.MatrixRunner.block(
                system, size, scenarios, rates, conflicts,
                Integer.parseInt(a.getOrDefault("reps", "5")),
                seed, out, inventory, sshUser);
        return underLocks(inventory, block.out(), a.containsKey("dry-run"), () ->
                gr.thesis.bench.campaign.MatrixRunner.run(block,
                        gr.thesis.bench.campaign.RemoteRunner::run, a.containsKey("dry-run"))
                        .exitCode());
    }

    /** 1.7: campaign-run --plan plan.tsv — the interleaved campaign (D20),
     *  row by row. The plan fixes every factor of every run, so a block flag
     *  beside it is refused, never silently ignored. */
    private static int planRun(Map<String, String> a) throws Exception {
        var allowed = java.util.Set.of("plan", "inventory", "out", "ssh-user", "dry-run",
                "verbose");
        for (String k : a.keySet()) {
            if (!allowed.contains(k)) {
                throw new IllegalArgumentException("--" + k + " is not allowed with --plan:"
                        + " the plan fixes every run (allowed: --inventory, --out, --ssh-user,"
                        + " --dry-run, --verbose)");
            }
        }
        Path planFile = Path.of(a.get("plan"));
        Path out = Path.of(a.getOrDefault("out", "results"));
        Path inventory = Path.of(a.getOrDefault("inventory", "deploy/inventory.env"));
        gr.thesis.bench.campaign.Inventory.parse(inventory);   // preflight, as in block mode
        var rows = gr.thesis.bench.campaign.Plan.parse(planFile);
        boolean dryRun = a.containsKey("dry-run");
        return underLocks(inventory, out, dryRun, () -> {
            if (!dryRun) {
                // The archive carries its plan (analyse.py and collect.sh look
                // beside the results tree), and one tree holds one plan.
                Path copy = out.resolve("plan.tsv");
                String text = Files.readString(planFile);
                if (Files.exists(copy) && !Files.readString(copy).equals(text)) {
                    throw new IllegalArgumentException(copy + " holds another plan: resume with"
                            + " that plan, or use another --out");
                }
                Files.createDirectories(out);
                Files.writeString(copy, text);
            }
            return gr.thesis.bench.campaign.MatrixRunner.runPlan(rows,
                    gr.thesis.bench.campaign.RemoteRunner::run, dryRun, out, inventory,
                    a.getOrDefault("ssh-user", "root")).exitCode();
        });
    }

    /**
     * review B-R7 M2: one campaign-run per results tree. A second JVM on the
     * same tree would double the load on one cluster, collide teardowns and
     * append to one journal. The lock is an OS lock on {@code <out>/.lock},
     * held by the returned channel for the run's lifetime; the OS drops it
     * when the process ends, kill -9 included, so a stale file never blocks
     * a resume. A dry run writes nothing and takes no lock.
     * @throws IllegalStateException when another process holds the tree
     */
    static java.nio.channels.FileChannel lockTree(Path out) throws java.io.IOException {
        Files.createDirectories(out);
        return lock(out.resolve(".lock"), out + " is in use: another campaign-run");
    }

    /**
     * CR-10: one harness process per cluster. Every start removes all
     * thesis-* containers of the nodes first, so a second campaign-run,
     * remote-run or oracle-run, whatever its --out, would delete the live
     * run's cluster. The lock is an OS lock, as in {@link #lockTree}, on
     * {@code <inventory>.lock} beside the real inventory file (symlinks
     * resolved). Two copies of one inventory are two locks.
     * @throws IllegalStateException when another process holds the cluster
     */
    static java.nio.channels.FileChannel lockCluster(Path inventory) throws java.io.IOException {
        Path real = inventory.toRealPath();
        return lock(real.resolveSibling(real.getFileName() + ".lock"),
                "the cluster of " + inventory + " is in use: another harness process");
    }

    private static java.nio.channels.FileChannel lock(Path file, String busy)
            throws java.io.IOException {
        var ch = java.nio.channels.FileChannel.open(file,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
        java.nio.channels.FileLock lock;
        try {
            lock = ch.tryLock();
        } catch (java.nio.channels.OverlappingFileLockException inThisJvm) {
            lock = null;
        } catch (java.io.IOException | RuntimeException e) {
            ch.close();
            throw e;
        }
        if (lock == null) {
            ch.close();
            throw new IllegalStateException(busy + " holds " + file
                    + ". Nothing started. Wait for it to end, or find it on this machine"
                    + " (pgrep -af 'java .*(campaign|remote|oracle)-run')");
        }
        return ch;
    }

    /** Runs a campaign-run's body under the cluster's lock, then its tree's:
     *  always in this order. A dry run touches neither and takes no lock. */
    static int underLocks(Path inventory, Path out, boolean dryRun,
                          java.util.concurrent.Callable<Integer> body) throws Exception {
        if (dryRun) {
            return body.call();
        }
        try (var cluster = lockCluster(inventory); var tree = lockTree(out)) {
            return body.call();
        }
    }

    /** M3.3 session mode: one campaign cell on the real VMs. Everything
     *  here is arg plumbing — the orchestration (and its tests) live in
     *  campaign.RemoteRunner. Campaign defaults: valsize 1024 (the
     *  cross-system contract, F21), duration 480 = 180 warmup + 300
     *  measurement (runbook §3), fault at warmup+60. */
    static void remoteRun(Map<String, String> a) throws Exception {   // package-private: tested
        var spec = remoteSpec(a);
        try (var cluster = lockCluster(spec.inventoryFile())) {
            // review CR-D S2: in a plan's tree this run could stand in for a
            // row whose attempts are spent (D41).
            if (Files.exists(spec.out().resolve("plan.tsv"))) {
                throw new IllegalStateException(spec.out() + " is a plan's tree (it holds a"
                        + " plan.tsv). Nothing started. Give this run another --out");
            }
            // CR-11: the rate is not in the path and --run has a default, so
            // two different runs can name one directory.
            if (gr.thesis.bench.campaign.MatrixRunner.manifestComplete(spec)) {
                throw new IllegalStateException(spec.identity().dir(spec.out())
                        + " already holds a complete run. Nothing started. Give this run"
                        + " another --run or --out");
            }
            gr.thesis.bench.campaign.MatrixRunner.setAsideEarlierAttempt(spec, spec.out());
            gr.thesis.bench.campaign.RemoteRunner.run(spec);
        }
    }

    static void oracleRun(Map<String, String> a) throws Exception {   // package-private: tested
        var spec = oracleSpec(a);
        try (var cluster = lockCluster(spec.inventoryFile())) {
            gr.thesis.bench.campaign.OracleRunner.run(spec);
        }
    }

    /** oracle-run's arguments (G3, PLAN 5.4): the cluster to start and the
     *  native command to run against it. The rate, duration and tool flags
     *  belong to the command (scripts/g3.sh writes it). */
    static gr.thesis.bench.campaign.OracleRunner.Spec oracleSpec(Map<String, String> a) {
        requireKnownKeys(a, java.util.Set.of("inventory", "system", "size", "command", "out",
                "timeout", "ssh-user", "verbose"));
        String systemArg = a.get("system");
        if (systemArg == null) {
            throw new IllegalArgumentException("--system is required (etcd, paxos or epaxos)");
        }
        var system = SystemUnderTest.valueOf(systemArg.toUpperCase(java.util.Locale.ROOT));
        return new gr.thesis.bench.campaign.OracleRunner.Spec(system,
                Integer.parseInt(a.getOrDefault("size",
                        String.valueOf(system.defaultClusterSize()))),
                Path.of(a.getOrDefault("inventory", "deploy/inventory.env")),
                a.getOrDefault("ssh-user", "root"),
                a.get("command"),
                Path.of(a.getOrDefault("out", "oracle-output.txt")),
                java.time.Duration.ofSeconds(Long.parseLong(a.getOrDefault("timeout", "900"))));
    }

    /** remote-run's arguments as the Spec it runs. E2's variants (1.8.7):
     *  {@code --etcd-no-fsync} and {@code --routing}; without them the run
     *  has its system's default durability and routing. */
    static gr.thesis.bench.campaign.RemoteRunner.Spec remoteSpec(Map<String, String> a) {
        requireKnownKeys(a, java.util.Set.of("inventory", "system", "scenario", "size",
                "rate", "duration", "warmup", "window", "valsize", "out", "run",
                "conflict", "fault-at", "loss", "ssh-user", "verbose", "etcd-no-fsync",
                "routing"));
        String systemArg = a.get("system");
        if (systemArg == null) {
            throw new IllegalArgumentException("--system is required (one of: "
                    + Arrays.toString(gr.thesis.bench.core.SystemUnderTest.values()) + ")");
        }
        var system = SystemUnderTest.valueOf(systemArg.toUpperCase(java.util.Locale.ROOT));
        var scenario = Scenario.valueOf(
                a.getOrDefault("scenario", "baseline").toUpperCase(java.util.Locale.ROOT));
        int duration = Integer.parseInt(a.getOrDefault("duration", "480"));
        int warmup   = Integer.parseInt(a.getOrDefault("warmup", "180"));
        String runId = a.getOrDefault("run", "r001");
        if (!runId.matches("[a-z0-9]+(-[a-z0-9]+)*")) {
            // F21: the manifest JSON does not escape runId — constrain it
            // here rather than emit broken JSON (the same rule as RunIdentity).
            throw new IllegalArgumentException(
                    "--run must be [a-z0-9]+(-[a-z0-9]+)*, got: " + runId);
        }
        requireDurationExceedsWarmup(duration, warmup);
        var defaults = gr.thesis.bench.campaign.RunOptions.defaultsFor(system);
        if (a.containsKey("etcd-no-fsync") && system != SystemUnderTest.ETCD) {
            throw new IllegalArgumentException("--etcd-no-fsync is for --system etcd only, got "
                    + systemArg);
        }
        var options = new gr.thesis.bench.campaign.RunOptions(
                a.containsKey("etcd-no-fsync") ? "no-fsync" : defaults.durability(),
                a.getOrDefault("routing", defaults.routing()));
        return new gr.thesis.bench.campaign.RemoteRunner.Spec(
                system, scenario,
                Integer.parseInt(a.getOrDefault("size",
                        String.valueOf(system.defaultClusterSize()))),
                Long.parseLong(a.getOrDefault("rate", "0")),
                duration, warmup,
                Integer.parseInt(a.getOrDefault("window", "200")),
                Integer.parseInt(a.getOrDefault("valsize", "1024")),
                Double.parseDouble(a.getOrDefault("conflict", "0")),
                Integer.parseInt(a.getOrDefault("fault-at", String.valueOf(warmup + 60))),
                // D14/F53: no default severity. It is required for
                // PACKET_LOSS (the value IS part of cell identity) and
                // refused elsewhere; the Spec re-checks both.
                scenario == Scenario.PACKET_LOSS
                        ? Integer.parseInt(requireArg(a, "loss", scenario)) : 0,
                // A single remote-run cell always uses the DOCUMENTED
                // replica 0 for leaderless systems; rotation belongs to the
                // >=30-trial failover block (D15.5), which campaign-run owns.
                0,
                Path.of(a.getOrDefault("out", "results")),
                runId,
                Path.of(a.getOrDefault("inventory", "deploy/inventory.env")),
                a.getOrDefault("ssh-user", "root"), options, null);
    }

    static final java.util.Set<String> ENDPOINT_RUN_KEYS = java.util.Set.of("endpoint",
            "duration", "warmup", "rate", "window", "valsize", "out", "run", "conflict",
            "key-seed", "verbose");
    static final java.util.Set<String> LOCAL_RUN_KEYS = java.util.Set.of("size", "duration",
            "warmup", "rate", "window", "valsize", "out", "run", "conflict", "key-seed",
            "verbose");

    /** --key-seed: the seed of the run's key sequence (op i's key is a pure
     *  function of it, WorkloadEngine.keyFor). Default
     *  {@link WorkloadEngine#DEFAULT_KEY_SEED} (0), so two runs without the
     *  flag issue the same keys. The engine's Config refuses a seed outside
     *  [0, 2^53 - 1]. */
    static long keySeed(Map<String, String> a) {
        return Long.parseLong(a.getOrDefault("key-seed",
                String.valueOf(WorkloadEngine.DEFAULT_KEY_SEED)));
    }

    /** M0 behavior: measure an etcd that someone else already runs. */
    private static void endpointRun(Map<String, String> a, Logger log) throws Exception {
        requireKnownKeys(a, ENDPOINT_RUN_KEYS);
        String endpoint = a.getOrDefault("endpoint", "http://127.0.0.1:2379");
        int duration    = Integer.parseInt(a.getOrDefault("duration", "20"));
        int warmup      = Integer.parseInt(a.getOrDefault("warmup", "5"));
        long rate       = Long.parseLong(a.getOrDefault("rate", "0")); // 0 = saturation
        int window      = Integer.parseInt(a.getOrDefault("window", "64"));
        int valSize     = Integer.parseInt(a.getOrDefault("valsize", "256"));
        Path out        = Path.of(a.getOrDefault("out", "results"));
        String runId    = a.getOrDefault("run", "run001");
        double conflict = Double.parseDouble(a.getOrDefault("conflict", "0"));
        long keySeed    = keySeed(a);
        requireDurationExceedsWarmup(duration, warmup);

        log.info("run={} system=etcd mode={} duration={}s warmup={}s window={} valsize={} conflict={}",
                runId, rate > 0 ? rate + " ops/s open-loop" : "saturation",
                duration, warmup, window, valSize, conflict);
        var cfg = new WorkloadEngine.Config(duration, warmup, rate, window, valSize, conflict,
                keySeed);
        var id = new CsvResultsWriter.RunIdentity(SystemUnderTest.ETCD, Scenario.BASELINE, 1, conflict, runId);
        try (ConsensusDriver driver = new EtcdHttpDriver(endpoint)) {
            // image=null: we did not start this cluster, so we do not claim
            // to know what it runs (honest unknown, not a guess).
            runAndReport(driver, cfg, out, id, null, log);
        }
    }

    /** P0.3: clean -> deploy fresh Dockerized etcd -> run -> teardown. */
    private static void localRun(Map<String, String> a, Logger log) throws Exception {
        requireKnownKeys(a, LOCAL_RUN_KEYS);
        int size     = Integer.parseInt(a.getOrDefault("size", "1"));
        int duration = Integer.parseInt(a.getOrDefault("duration", "10"));
        int warmup   = Integer.parseInt(a.getOrDefault("warmup", "2"));
        long rate    = Long.parseLong(a.getOrDefault("rate", "200"));
        int window   = Integer.parseInt(a.getOrDefault("window", "64"));
        int valSize  = Integer.parseInt(a.getOrDefault("valsize", "256"));
        Path out     = Path.of(a.getOrDefault("out", "results-local"));
        String runId = a.getOrDefault("run", "local001");
        double conflict = Double.parseDouble(a.getOrDefault("conflict", "0"));
        long keySeed = keySeed(a);
        if (size != 1 && size != 3) {
            throw new IllegalArgumentException("--size must be 1 or 3 (etcd quorum shapes), got " + size);
        }
        requireDurationExceedsWarmup(duration, warmup);

        // Idempotent pre-clean: a crashed earlier run must not block this one.
        int removed = LocalDockerProvider.removeLeftovers();
        if (removed > 0) {
            log.info("pre-clean: removed {} leftover thesis-* container(s)", removed);
        }

        log.info("local-run run={} system=etcd size={} mode={} duration={}s warmup={}s window={} valsize={} conflict={}",
                runId, size, rate > 0 ? rate + " ops/s open-loop" : "saturation",
                duration, warmup, window, valSize, conflict);
        var cfg = new WorkloadEngine.Config(duration, warmup, rate, window, valSize, conflict,
                keySeed);
        var id = new CsvResultsWriter.RunIdentity(SystemUnderTest.ETCD, Scenario.BASELINE, size, conflict, runId);
        // try-with-resources IS the guaranteed teardown: provider.close() ->
        // stop() runs on success, failure, or engine exception alike.
        try (LocalDockerProvider provider = new LocalDockerProvider()) {
            provider.start(SystemUnderTest.ETCD, size);
            // Production driver (jetcd/gRPC, P2.1). EtcdHttpDriver remains
            // the endpoint-run fallback and G3's independent cross-check.
            try (ConsensusDriver driver = new EtcdDriver(provider.clientEndpoints())) {
                runAndReport(driver, cfg, out, id, LocalDockerProvider.ETCD_IMAGE, log);
            }
        }
        log.info("teardown complete — zero thesis-* containers remain");
    }

    /** Shared measure-then-persist path for both commands. Everything Main
     *  runs is environment=local — a cloud tag ("aws") belongs exclusively to
     *  the campaign runner on the loadgen VM (M3.3/M6). */
    private static void runAndReport(ConsensusDriver driver, WorkloadEngine.Config cfg,
                                     Path out, CsvResultsWriter.RunIdentity id,
                                     String imageRef, Logger log) throws Exception {
        var recorder = new LatencyRecorder();
        var engine = new WorkloadEngine(driver, cfg, recorder);

        Instant started = Instant.now();
        WorkloadEngine.Result r = engine.run();
        Instant ended = Instant.now();

        new CsvResultsWriter().write(out, id, r, cfg, "local", imageRef, started, ended);

        long ops = r.latencies().countAfterWarmup();
        log.info("committed(after warmup)={} errors={} throughput={} ops/s",
                ops, r.errors(),
                String.format("%.1f", ops / (double) (cfg.durationSecs() - cfg.warmupSecs())));
        log.info("latency us: p50={} p95={} p99={} p99.9={} max={}",
                r.latencies().percentileMicros(50), r.latencies().percentileMicros(95),
                r.latencies().percentileMicros(99), r.latencies().percentileMicros(99.9),
                r.latencies().percentileMicros(100));
        log.info("results -> {}", id.dir(out));
    }

    /** A required argument, named in the failure so the operator knows what
     *  to pass and why it is not defaulted (D14: a hidden severity is the
     *  F53 bug). */
    static String requireArg(Map<String, String> args, String key, Object because) {
        String v = args.get(key);
        if (v == null) {
            throw new IllegalArgumentException(
                    "--" + key + " is required for " + because + " and has no default");
        }
        return v;
    }

    /** Fail closed on a typo'd argument name (F32): `--ratee 300` parsing
     *  fine and the run proceeding at the DEFAULT rate is a fail-open in an
     *  otherwise fail-closed CLI — the manifest would record the truth, but
     *  only after a wasted (or worse, trusted) run. */
    static void requireKnownKeys(Map<String, String> args, java.util.Set<String> known) {
        for (String k : args.keySet()) {
            if (!known.contains(k)) {
                throw new IllegalArgumentException(
                        "unknown argument --" + k + " (valid: " + new java.util.TreeSet<>(known) + ")");
            }
        }
    }

    /** Fail closed before any work: an empty measurement window would make
     *  every derived number (throughput = ops/(duration-warmup)) meaningless. */
    static void requireDurationExceedsWarmup(int duration, int warmup) {
        if (duration <= warmup) {
            throw new IllegalArgumentException(
                    "duration (" + duration + "s) must exceed warmup (" + warmup + "s)");
        }
    }

    static Map<String, String> parse(String[] args) { // package-private for the unit test
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("-v") || args[i].equals("--verbose")) {
                m.put("verbose", "true");           // boolean flag: consumes no value
            } else if (args[i].equals("--dry-run")) {
                m.put("dry-run", "true");           // boolean flag (campaign-run preflight)
            } else if (args[i].equals("--etcd-no-fsync")) {
                m.put("etcd-no-fsync", "true");     // boolean flag (remote-run, E2)
            } else if (i + 1 < args.length && !args[i + 1].startsWith("--")
                    && !args[i + 1].equals("-v")) {   // CR-9: a flag is not a value
                m.put(args[i].replaceFirst("^--", ""), args[++i]);
            } else {
                // Fail closed: a key with no value would silently vanish otherwise.
                throw new IllegalArgumentException("missing value for argument: " + args[i]);
            }
        }
        return m;
    }
}
