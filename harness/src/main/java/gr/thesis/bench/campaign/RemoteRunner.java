package gr.thesis.bench.campaign;

import gr.thesis.bench.core.EventLog;
import gr.thesis.bench.core.HarnessMetrics;
import gr.thesis.bench.core.LatencyRecorder;
import gr.thesis.bench.core.Scenario;
import gr.thesis.bench.core.SystemUnderTest;
import gr.thesis.bench.core.WorkloadEngine;
import gr.thesis.bench.driver.CometBftDriver;
import gr.thesis.bench.driver.ConsensusDriver;
import gr.thesis.bench.driver.EtcdDriver;
import gr.thesis.bench.driver.HotStuffLogAnalyzer;
import gr.thesis.bench.driver.KafkaDriver;
import gr.thesis.bench.driver.PaxiDriver;
import gr.thesis.bench.results.CsvResultsWriter;
import gr.thesis.bench.results.PrometheusExporter;
import gr.thesis.bench.topology.ClusterProvider.NodeHandle;
import gr.thesis.bench.topology.LocalDockerProvider;
import gr.thesis.bench.topology.RemoteSshProvider;
import gr.thesis.bench.topology.SshExecutor;
import gr.thesis.bench.topology.SshFaultInjector;
import gr.thesis.bench.topology.SshjExecutor;
import gr.thesis.bench.validity.ValidityChecker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The campaign session mode (M3.3 core): ONE (system, scenario, size, load)
 * cell against the real VMs, driven end-to-end from the loadgen —
 * inventory-typed topology, golden-tested provider + injector, per-system
 * production driver, fault mark + failover events, results labelled with
 * the inventory's ENVIRONMENT. The full-matrix runner (randomized order, n=5, resume) loops
 * THIS; it is deliberately a thin future layer, because everything with
 * failure modes lives behind tests here.
 *
 * Fault flow (scenario != BASELINE): a companion thread sleeps until
 * {@code faultAtSecs} into the run, resolves the target (a plan row's
 * named node: Paxos node 1, CometBFT rotating over nodes 1-4; otherwise
 * the DETECTED leader at injection time — F13/F19 — or, for the two
 * systems with no stable leader BY DESIGN, EPaxos and CometBFT, the
 * spec's leaderless index), see {@link #faultTarget},
 * applies through {@link SshFaultInjector}, and stamps the {@link EventLog}
 * mark. heal() runs in finally, always. An injection failure is rethrown
 * after the run — a "fault run" whose fault never fired must fail loudly,
 * never masquerade as data (the v6 reclassification lesson).
 *
 * HOTSTUFF is the documented exception: no ConsensusDriver — the upstream
 * client (the SUT's own load generator) runs on the LOADGEN VM, its logs
 * plus the four node logs are collected whole (RemoteLogs), and the
 * logs.py-port analyzer produces the canonical SUMMARY. BASELINE only for
 * now; hotstuff fault scenarios are preregistered in the findings ledger (docs/archive/).
 */
public final class RemoteRunner {

    private static final Logger log = LoggerFactory.getLogger(RemoteRunner.class);
    private static final int SSH_PORT = 22;
    /** Cluster formation on real VMs: image runs + quorum gates across a
     *  real network — generous, and every gate inside fails closed sooner
     *  with a named node. */
    static final Duration HEALTH_DEADLINE = Duration.ofMinutes(3);
    /** How long the fault thread waits for the engine to start the event log
     *  (F47's alignment). A LEAK-STOPPER, not a timing gate: connect() is
     *  seconds on a formed cluster, so this can only expire when
     *  {@code engine.run()} died inside connect() and start() will never
     *  come — deliberately generous so it can never cut a slow-but-healthy
     *  connect short. */
    private static final Duration ENGINE_START_WAIT = Duration.ofMinutes(2);
    /** How long the runner waits for the fault thread after the load ends. */
    private static final long FAULT_JOIN_MILLIS = 30_000;

    /** Everything one cell needs. Constructed by Main from CLI args. */
    /**
     * @param leaderlessTargetIndex which replica a leader-sensitive fault
     *        hits on the systems that HAVE no leader to detect (EPaxos is
     *        leaderless by design; CometBFT's proposer rotates every height).
     *        D15.5: 0 for the n=5 fault cells so each cell is reproducible
     *        from its config_hash, and rotated across replicas for the >=30
     *        failover trials so the distribution TESTS the symmetry
     *        assumption rather than asserting it. Ignored for every system
     *        that reports a real leader — those always target the DETECTED
     *        one (F13/F19).
     */
    public record Spec(SystemUnderTest system, Scenario scenario, int clusterSize,
                       long ratePerSec, int durationSecs, int warmupSecs, int window,
                       int valueSizeBytes, double conflictRatio, int faultAtSecs,
                       int packetLossPercent, int leaderlessTargetIndex, Path out, String runId,
                       Path inventoryFile, String sshUser, RunOptions options, Plan.Tag plan) {
        /** A run outside a plan, with the system's default options. */
        public Spec(SystemUnderTest system, Scenario scenario, int clusterSize,
                    long ratePerSec, int durationSecs, int warmupSecs, int window,
                    int valueSizeBytes, double conflictRatio, int faultAtSecs,
                    int packetLossPercent, int leaderlessTargetIndex, Path out, String runId,
                    Path inventoryFile, String sshUser) {
            this(system, scenario, clusterSize, ratePerSec, durationSecs, warmupSecs, window,
                    valueSizeBytes, conflictRatio, faultAtSecs, packetLossPercent,
                    leaderlessTargetIndex, out, runId, inventoryFile, sshUser,
                    RunOptions.defaultsFor(system), null);
        }

        /** Where the run's results live: its cell, plus the variant segment
         *  when its options are not the system's defaults. */
        public CsvResultsWriter.RunIdentity identity() {
            return new CsvResultsWriter.RunIdentity(system, scenario, clusterSize, conflictRatio,
                    packetLossPercent, runId, options.variantSegment(system));
        }

        public Spec {
            java.util.Objects.requireNonNull(options, "options");
            // CR-14: no permit in flight, so the first op would wait for ever
            // on a billed cluster. Here, so the plan's dry run refuses it.
            if (window < 1) {
                throw new IllegalArgumentException("window must be at least 1, got " + window);
            }
            // Fault scenarios only (F48): BASELINE never starts a fault
            // thread, and Main DEFAULTS fault-at to warmup+60 — rejecting a
            // short baseline over an input it never reads is fail-closed on
            // the wrong thing.
            if (scenario != Scenario.BASELINE && faultAtSecs >= durationSecs) {
                throw new IllegalArgumentException("faultAt (" + faultAtSecs
                        + "s) must fall inside the run (duration " + durationSecs + "s)");
            }
            // D14/F53: severity is required exactly where it means something.
            // Before this, `--loss` defaulted to 30 for EVERY scenario, so a
            // leader_kill spec silently carried a packet-loss percentage it
            // never used — harmless until severity became part of cell
            // identity, at which point it would have put a `loss30` segment
            // on runs that never lost a packet.
            if (scenario == Scenario.PACKET_LOSS) {
                if (packetLossPercent < 1 || packetLossPercent > 100) {
                    throw new IllegalArgumentException(
                            "PACKET_LOSS needs --loss in [1,100], got " + packetLossPercent
                                    + " (D14 sweeps 5 and 30; there is no safe default)");
                }
            } else if (packetLossPercent != 0) {
                throw new IllegalArgumentException(
                        scenario + " takes no --loss, got " + packetLossPercent);
            }
            // A leader-pinned client has ONE endpoint: a fault that kills
            // or cuts it fails every write. E2 pins on baseline cells only.
            // Here, so plan.tsv (Plan) and remote-run (Main) both refuse it.
            if (options.routing().equals("leader") && scenario != Scenario.BASELINE) {
                throw new IllegalArgumentException("a leader-pinned client (routing leader)"
                        + " runs baseline only, got " + scenario
                        + ": its one endpoint is what the fault hits");
            }
            if (leaderlessTargetIndex < 0 || leaderlessTargetIndex >= clusterSize) {
                throw new IllegalArgumentException("leaderlessTargetIndex "
                        + leaderlessTargetIndex + " is outside the cluster (size "
                        + clusterSize + ")");
            }
        }
    }

    private RemoteRunner() { }

    public static void run(Spec spec) throws Exception {
        requireImplemented(spec);
        Inventory inv = Inventory.parse(spec.inventoryFile());
        requireExportQueries(inv, EXPORT_QUERIES);
        log.info("remote-run {} {} size={} on nodes {} (loadgen {})", spec.system(),
                spec.scenario(), spec.clusterSize(), inv.nodePrivateIps(), inv.loadgenPrivateIp());
        try (SshjExecutor ssh = new SshjExecutor(spec.sshUser(), inv.sshKey());
             RemoteSshProvider provider =
                     new RemoteSshProvider(ssh, inv.nodePrivateIps(), HEALTH_DEADLINE)) {
            if (spec.system() == SystemUnderTest.HOTSTUFF) {
                runHotStuff(spec, inv, ssh, provider);
            } else {
                runDriverSystem(spec, inv, ssh, provider);
            }
        }
    }

    // ---------------------------------------------------------------
    // The six driver-based systems: engine-measured, CSV-contracted.
    // ---------------------------------------------------------------

    static void runDriverSystem(Spec spec, Inventory inv, SshExecutor ssh,
                                RemoteSshProvider provider) throws Exception {
        List<NodeHandle> nodes = startCluster(provider, spec);
        var cfg = engineConfig(spec);
        var id = spec.identity();
        boolean faultRun = spec.scenario() != Scenario.BASELINE;
        EventLog events = faultRun ? new EventLog(eventCapacity(spec)) : null;

        try (ConsensusDriver driver = driverFor(spec.system(),
                driverEndpoints(spec.system(), spec.scenario(), provider.clientEndpoints()),
                spec.options().routing())) {
            var recorder = new LatencyRecorder();
            var engine = events == null
                    ? new WorkloadEngine(driver, cfg, recorder)
                    : new WorkloadEngine(driver, cfg, recorder, events);
            var injector = new SshFaultInjector(ssh, nodes, slowNodeSeconds(spec));
            AtomicReference<Exception> injectionFailure = new AtomicReference<>();
            Thread faultThread = faultRun
                    ? faultThread(spec, driver, injector, nodes, events, injectionFailure)
                    : null;

            Instant started = Instant.now();
            WorkloadEngine.Result result;
            try {
                // M5.3: the harness's own :9400 endpoint, live for exactly the
                // measured window. Opened per cell and closed with it, so the
                // next cell's registry cannot collide on the port.
                try (var selfMetrics = HarnessMetrics.start(engine, spec.window())) {
                    if (faultThread != null) faultThread.start();
                    result = engine.run();
                } finally {
                    if (faultThread != null) {
                        faultThread.join(FAULT_JOIN_MILLIS);
                        if (faultThread.isAlive()) {
                            // F50c: the join's own timeout used to be DISCARDED, so
                            // a stalled injector produced a silent, unflagged
                            // "fault run" — the same void cell as a thrown
                            // injection, minus the exception that would have named
                            // it. compareAndSet so a real cause already recorded by
                            // the thread always wins over this generic one.
                            injectionFailure.compareAndSet(null, new IllegalStateException(
                                    "fault thread still running " + FAULT_JOIN_MILLIS
                                            + " ms after the load ended — the injection did not"
                                            + " complete inside the measured run"));
                        }
                    }
                    injector.heal(); // always — a surviving netem/iptables rule poisons the next run
                }
            } catch (Exception e) {
                // CR-17: provider.close() removes the containers next, and
                // their logs say why the load failed. heal() has run.
                log.error("the run failed; collecting its logs and docker events: {}",
                        e.toString());
                try {
                    collectEvidence(ssh, nodes, provider.auxContainerHandles(),
                            id.dir(spec.out()), started, Instant.now());
                } catch (Exception collection) {
                    e.addSuppressed(collection);
                }
                throw e;
            }
            Instant ended = Instant.now();

            finishRun(ssh, nodes, provider.auxContainerHandles(), spec, inv, id,
                    result, cfg, started, ended);
            if (injectionFailure.get() != null) {
                // The run completed and its CSVs exist for forensics, but a
                // fault run whose fault never fired is NOT a fault result.
                throw new IllegalStateException(
                        "fault injection FAILED — this run is not a valid " + spec.scenario()
                                + " cell; see the cause", injectionFailure.get());
            }
            log.info("remote-run complete: {} committed after warmup, {} errors -> {}",
                    result.latencies().countAfterWarmup(), result.errors(), id.dir(spec.out()));
        }
    }

    /**
     * Everything after the load stops, in the one order that works: gather
     * every artifact a gate reads, and only THEN judge (M3).
     *
     * <p>Judging first — which is what this code did inline — makes gate 4
     * ({@code container_restarts}) SKIP on every cell for want of the
     * {@code events/} audit that the very next statement writes. That gate
     * is the audit saying a kill actually happened, and for the systems
     * with no server-side metrics it doubles as gate 3's kill witness
     * (F41), so the loss is not cosmetic: the "9 of 11 gates" figure is not
     * what a {@code remote-run} produces.
     *
     * <p>Order, and each step earns its place: the metrics export comes
     * first and waits ~20 s for the window's last scrape (F-S1), with the
     * measurement held in memory meanwhile (nothing interrupts this thread
     * there); then the CSVs and manifest, so the collectors' "the
     * measurement is already on disk" licence is true when they run; the
     * collectors follow; the verdict is last, when every artifact a gate
     * reads exists.
     */
    static void finishRun(SshExecutor ssh, List<NodeHandle> nodes, List<String[]> aux,
                          Spec spec, Inventory inv, CsvResultsWriter.RunIdentity id,
                          WorkloadEngine.Result result, WorkloadEngine.Config cfg,
                          Instant started, Instant ended) throws Exception {
        Path runDir = id.dir(spec.out());
        exportMetrics(inv, runDir, started, ended);
        // CR-4: validity.json marks a run whose evidence is whole, so an
        // earlier attempt's must not sit beside this run's manifest.
        Files.deleteIfExists(runDir.resolve("validity.json"));
        // The measurement first: every collector below is best-effort
        // BECAUSE the numbers are already safe, and that licence has to be
        // true when they run, not merely intended.
        new CsvResultsWriter().write(spec.out(), id, result, cfg, inv.environment(),
                imageFor(spec.system()), started, ended);
        ManifestFields.add(runDir.resolve("manifest.json"), campaignFields(spec));
        // 1.9: the run's hardware beside the apply-time record, for gate 12.
        ManifestFields.add(runDir.resolve("manifest.json"), HwFingerprint.manifestFields(ssh,
                nodes, spec.inventoryFile().resolveSibling(HwFingerprint.RECORD_FILE)));
        collectEvidence(ssh, nodes, aux, runDir, started, ended);
        checkAndLog(runDir);
    }

    /** What the cluster knows about a run, saved before the provider removes
     *  its containers: after the measurement, or after a load that threw. */
    private static void collectEvidence(SshExecutor ssh, List<NodeHandle> nodes,
                                        List<String[]> aux, Path runDir,
                                        Instant started, Instant ended) throws Exception {
        // Forensics (P4.5) for EVERY run, baseline included (1.6): the
        // provider removes the containers afterwards, so logs not taken now
        // are gone, and a baseline is where an unexpected error would hide.
        // SUT nodes AND any auxiliary containers: KAFKA_ZK colocates a
        // ZooKeeper ensemble beside each broker (D10), and omitting it left
        // a ZAB run's evidence missing precisely the coordination half the
        // F6 comparison is about (F58).
        collectSutLogs(ssh, nodes, runDir);
        collectAuxLogs(ssh, aux, runDir);
        // The events audit is collected for EVERY run, not just fault
        // runs: gate 4 asks whether an UNEXPECTED restart happened, and a
        // baseline is exactly where an unexpected one would hide.
        collectDockerEvents(ssh, nodes, runDir, started, ended);
    }

    /**
     * Mark semantics (F47, documented deliberately): the fault delay counts
     * from MEASUREMENT start (the thread waits for the engine to start the
     * event log — connect() time no longer shifts the fault into the run),
     * and the mark is stamped AFTER apply() returns, i.e. when the
     * injection COMPLETED. For single-command faults (kill) that is ~an SSH
     * round-trip after the fault bit; for multi-command faults (partition:
     * four iptables rules) the fault may start biting mid-apply, so the
     * reported failover_ms is a LOWER bound on fault-effect→recovery —
     * stated in methodology §4.3 rather than "fixed" with a fabricated
     * earlier mark, which would let a pre-fault commit fake a ~0 failover.
     */
    private static Thread faultThread(Spec spec, ConsensusDriver driver,
                                      SshFaultInjector injector, List<NodeHandle> nodes,
                                      EventLog events, AtomicReference<Exception> failure) {
        Thread t = new Thread(() -> {
            try {
                awaitEngineStart(events, ENGINE_START_WAIT);
                Thread.sleep(spec.faultAtSecs() * 1000L);
                int target = faultTarget(spec, driver);
                log.info("phase: fault inject — {} on node index {} ({})",
                        spec.scenario(), target, nodes.get(target).containerName());
                injector.apply(spec.scenario(), nodes, target, spec.packetLossPercent());
                long mark = events.faultInjectedNow();
                log.info("phase: fault marked at t={} ms", mark);
            } catch (Exception e) {
                failure.set(e);
                log.error("fault injection failed: {}", e.toString());
            }
        }, "bench-fault-injector");
        t.setDaemon(true);
        return t;
    }

    /**
     * Wait until the engine has started the event log, bounded (F50c). The
     * fault delay must count from MEASUREMENT start, not thread start (F47),
     * which means waiting — but the wait was UNBOUNDED: when {@code
     * engine.run()} fails inside {@code driver.connect()}, {@code start()}
     * never comes, so the loop spun for the life of the campaign JVM, leaking
     * one daemon thread per failed fault cell and costing a 30 s join timeout
     * each time. Expiring throws rather than returning, because returning
     * would let the thread inject against a run that is not measuring.
     *
     * <p>Package-private so the bound itself is testable without a 2-minute
     * test; production always passes {@link #ENGINE_START_WAIT}.
     */
    static void awaitEngineStart(EventLog events, Duration bound) throws InterruptedException {
        long deadline = System.nanoTime() + bound.toNanos();
        while (!events.isStarted()) {
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException(
                        "engine never started the event log within " + bound
                                + " — connect() almost certainly failed; refusing to spin");
            }
            Thread.sleep(50);
        }
    }

    /**
     * F13/F19 targeting: leader-sensitive faults hit the leader DETECTED at
     * injection time. EPaxos (leaderless by design) and CometBFT (proposer
     * rotates every height) have no stable leader to detect — there the
     * caller's leaderless index is the DOCUMENTED deterministic choice
     * (replica 0 in this overload; a block rotates it, D15.5; a plan row
     * names its node instead, see {@link #faultTarget}), equivalent by
     * symmetry, never a guess. Every other system must name its leader or the
     * injection fails loudly (an election in progress is not a license to
     * kill an arbitrary node — the v6 class).
     */
    static int faultTargetIndex(SystemUnderTest system, ConsensusDriver driver) throws Exception {
        return faultTargetIndex(system, driver, 0);
    }

    /** @param leaderlessTargetIndex used ONLY where no leader exists to detect
     *  (D15.5); every other system must still name its DETECTED leader. */
    static int faultTargetIndex(SystemUnderTest system, ConsensusDriver driver,
                                int leaderlessTargetIndex) throws Exception {
        if (system == SystemUnderTest.EPAXOS || system == SystemUnderTest.TENDERMINT) {
            return leaderlessTargetIndex;
        }
        return driver.currentLeaderIndex().orElseThrow(() -> new IllegalStateException(
                system + " reports no leader at injection time (election in progress?)"
                        + " — refusing to target a guess"));
    }

    /** A plan row that names its target node is obeyed (Paxos rows pin
     *  node 1, CometBFT rows rotate); otherwise F13/F19 targeting. */
    static int faultTarget(Spec spec, ConsensusDriver driver) throws Exception {
        if (spec.plan() != null && spec.plan().faultTargetIndex() != null) {
            return spec.plan().faultTargetIndex();
        }
        return faultTargetIndex(spec.system(), driver, spec.leaderlessTargetIndex());
    }

    /**
     * Fail closed on a variant the harness cannot start: running the
     * default under a variant's name would put default numbers in the
     * variant's cell. E2's variants are etcd's: durability fsync or
     * no-fsync, routing round_robin or leader. Every other system runs its
     * defaults only. Checked before any SSH, so it costs nothing.
     */
    static void requireImplemented(Spec spec) {
        RunOptions o = spec.options();
        boolean etcdVariant = spec.system() == SystemUnderTest.ETCD
                && List.of("fsync", "no-fsync").contains(o.durability())
                && List.of("round_robin", "leader").contains(o.routing());
        if (!etcdVariant && !o.equals(RunOptions.defaultsFor(spec.system()))) {
            throw new UnsupportedOperationException(spec.system() + " with durability "
                    + o.durability() + " and routing " + o.routing() + " is not implemented"
                    + " (E2 has etcd no-fsync and leader routing only);"
                    + " refusing to run the default under its name");
        }
    }

    /** Starts the cluster with the spec's durability. no-fsync is an etcd
     *  start option (E2); KRaft and HotStuff default to no-fsync as well,
     *  and the provider refuses the flag for them, hence the ETCD guard. */
    static List<NodeHandle> startCluster(RemoteSshProvider provider, Spec spec) throws Exception {
        return provider.start(spec.system(), spec.clusterSize(),
                spec.system() == SystemUnderTest.ETCD
                        && spec.options().durability().equals("no-fsync"));
    }

    /** The engine's Config for a spec. A plan row's key seed comes from its
     *  (seed, block, rep), {@link Plan.Tag#keySeed}; a run outside a plan has
     *  the default seed. */
    static WorkloadEngine.Config engineConfig(Spec spec) {
        return new WorkloadEngine.Config(spec.durationSecs(), spec.warmupSecs(),
                spec.ratePerSec(), spec.window(), spec.valueSizeBytes(), spec.conflictRatio(),
                spec.plan() == null ? WorkloadEngine.DEFAULT_KEY_SEED : spec.plan().keySeed());
    }

    /** The campaign's fields in every manifest: durability and client
     *  routing (1.8.6; closed vocabularies, so quoting is enough), and the
     *  plan tags (null outside a plan, never a made-up 0). */
    static java.util.Map<String, String> campaignFields(Spec spec) {
        Plan.Tag t = spec.plan();
        var f = new java.util.LinkedHashMap<String, String>();
        f.put("durability", "\"" + spec.options().durability() + "\"");
        f.put("client_routing", "\"" + spec.options().routing() + "\"");
        f.put("seed", t == null ? "null" : String.valueOf(t.seed()));
        f.put("block", t == null ? "null" : String.valueOf(t.block()));
        f.put("position", t == null ? "null" : String.valueOf(t.position()));
        // key_seed = WorkloadEngine.keySeedFor(seed, block, rep)
        f.put("rep", t == null ? "null" : String.valueOf(t.rep()));
        f.put("rate_pct", t == null ? "null"
                : java.math.BigDecimal.valueOf(t.ratePct()).stripTrailingZeros().toPlainString());
        // D46: the planned fault time. The mark comes after the injection
        // returns, so the rate_adherence window ends by this one.
        f.put("fault_at_secs", spec.scenario() == Scenario.BASELINE ? "null"
                : String.valueOf(spec.faultAtSecs()));
        return f;
    }

    /**
     * The endpoints the driver gets, node-ordered except in one case. F9(b):
     * a Paxos leader_kill kills node 1, the leader that the provider's probe
     * write elects, and PaxiDriver sends every PAXOS write to endpoint 0. So
     * the list starts at node 2: the entry survives the kill and forwards to
     * the dead leader, and the run records the F26 wedge (no commit after
     * the kill), not the loss of the only entry. Fault targeting is
     * unaffected: Paxi's leader comes from the Ballot header, by node.
     */
    static List<String> driverEndpoints(SystemUnderTest system, Scenario scenario,
                                        List<String> byNode) {
        if (system != SystemUnderTest.PAXOS || scenario != Scenario.LEADER_KILL) {
            return byNode;
        }
        var rotated = new java.util.ArrayList<>(byNode);
        java.util.Collections.rotate(rotated, -1);
        return List.copyOf(rotated);
    }

    /** @param routing the spec's client routing; "leader" pins etcd's
     *         client to the leader found at connect (E2). Other systems
     *         run their default routing (requireImplemented). */
    static ConsensusDriver driverFor(SystemUnderTest system, List<String> endpoints,
                                     String routing) {
        return switch (system) {
            case ETCD -> new EtcdDriver(endpoints, "leader".equals(routing));
            case KRAFT, KAFKA_ZK -> new KafkaDriver(system, endpoints);
            case TENDERMINT -> new CometBftDriver(endpoints);
            case PAXOS, EPAXOS -> new PaxiDriver(system, endpoints);
            case HOTSTUFF -> throw new IllegalArgumentException(
                    "HOTSTUFF has no ConsensusDriver — its own client is the load generator");
        };
    }

    static String imageFor(SystemUnderTest system) {
        return switch (system) {
            case ETCD -> LocalDockerProvider.ETCD_IMAGE;
            case KRAFT, KAFKA_ZK -> LocalDockerProvider.KAFKA_IMAGE;
            case TENDERMINT -> LocalDockerProvider.COMETBFT_IMAGE;
            case PAXOS, EPAXOS -> LocalDockerProvider.PAXI_IMAGE;
            case HOTSTUFF -> LocalDockerProvider.HOTSTUFF_IMAGE;
        };
    }

    /**
     * Event capacity: every completion is one long. Rate-bound runs size from
     * the schedule (2x slack for retries/drain); saturation runs have no rate
     * to derive from and take the fixed roof.
     *
     * <p>That roof is load-bearing, so it is pinned by test rather than left
     * as a bare constant (F70): at the campaign shape the derived size hits
     * 4,000,000 at ~4,167 ops/s, and a run sustaining more than
     * {@code 4,000,000 / faultAtSecs} commits fills the buffer BEFORE the
     * fault mark — after which {@link EventLog#failoverMillis()} finds no
     * qualifying commit and the run reads as "the fault fired and nothing
     * ever recovered", which is also what a genuine wedge looks like.
     * Overflow is counted, never silent (EventLog contract), and
     * {@link gr.thesis.bench.results.CsvResultsWriter} refuses to call such a
     * run complete. Package-private so the sizing contract is testable.
     */
    static int eventCapacity(Spec spec) {
        long expected = spec.ratePerSec() > 0
                ? spec.ratePerSec() * spec.durationSecs() * 2 + spec.window()
                : 4_000_000;
        return (int) Math.min(4_000_000, Math.max(100_000, expected));
    }

    /**
     * M5.4 — archive this run's Prometheus window into {@code metrics/}
     * BEFORE the validity check, because the metric gates read exactly those
     * files; exporting afterwards would leave every one of them SKIPping on
     * the run that just produced the data.
     *
     * <p>No obs VM (the canary shape) means no export, and therefore no
     * {@code metrics/} dir — which the checker reports as a loud SKIP rather
     * than a pass. That is the honest degradation: the gates say they could
     * not run, instead of a run failing over infrastructure it never had.
     */
    private static void exportMetrics(Inventory inv, Path runDir, Instant started, Instant ended) {
        if (inv.obsPrivateIp().isEmpty()) {
            log.info("no PRIVATE_OBS in the inventory — skipping the metrics export;"
                    + " the metric validity gates will SKIP, not pass");
            return;
        }
        String base = "http://" + inv.obsPrivateIp().get() + ":9090";
        try {
            var queries = PrometheusExporter.parseQueries(EXPORT_QUERIES);
            PrometheusExporter.export(runDir, queries, started, ended,
                    PrometheusExporter.http(base));
        } catch (Exception e) {
            // The measurement is already made; losing its explanation layer
            // must not lose the run. The gates will fail closed on the empty
            // or missing series, which is the correct outcome.
            log.error("metrics export from {} failed — the run's own numbers are safe, its"
                    + " Prometheus window is not: {}", base, e.toString());
        }
    }

    /** Read from the working directory on the loadgen, where
     *  scripts/bootstrap_loadgen.sh stages it beside the jar
     *  (/root/observability/); scripts/collect.sh later collects the
     *  results. The runbook §5 set the exporter executes verbatim. */
    static final Path EXPORT_QUERIES = Path.of("observability/export_queries.txt");

    /** review-B2 nit: the query set is a relative path, so a jar started
     *  from the wrong directory would only fail the export AFTER the
     *  measurement (a logged error, every run). Fail before the run
     *  instead. Without an obs VM there is no export and no need. */
    static void requireExportQueries(Inventory inv, Path queries) {
        if (inv.obsPrivateIp().isPresent() && !Files.isRegularFile(queries)) {
            throw new IllegalStateException("the metrics export query set " + queries
                    + " is missing; it is read relative to the working directory ("
                    + Path.of("").toAbsolutePath() + "): start the harness where"
                    + " observability/export_queries.txt exists (on the loadgen: /root)");
        }
    }

    /**
     * Write the run's numbers, then JUDGE them (S3.2). Until this existed,
     * {@link ValidityChecker} was a library that nothing called — neither
     * this runner nor {@link MatrixRunner} invoked {@code check()}, so no
     * campaign run had ever produced a {@code validity.json}. Ten gates that
     * never run are not gates, and methodology §4's "a run is valid only
     * if…" was unenforced for the entire campaign path.
     *
     * <p>The verdict is a judgement OF the measurement, never part of it, so
     * a checker failure must not cost the run: the CSVs and manifest are
     * already on disk when the check runs, and a thrown check is logged and
     * swallowed. Losing a measured cell because we could not grade it would
     * be the worst available trade — this is {@code checkTree}'s
     * record-and-continue rule applied one level down. A run that could not
     * be judged gets a validity.json that says so ({@link #checkAndLog}).
     */
    static void writeResultsAndCheck(Path out, CsvResultsWriter.RunIdentity id,
                                     WorkloadEngine.Result result, WorkloadEngine.Config cfg,
                                     String environment, String imageRef,
                                     Instant started, Instant ended) throws java.io.IOException {
        new CsvResultsWriter().write(out, id, result, cfg, environment, imageRef,
                started, ended);
        checkAndLog(id.dir(out));
    }

    /**
     * The verdict, separated from the write so the caller can put the
     * collectors between them (M3): the measurement lands first — which is
     * what the forensics collectors' "already on disk" licence depends on —
     * and the judgement lands last, when every artifact a gate reads exists.
     *
     * <p>CR-4: a resume reads a run without validity.json as cut and runs it
     * again. So a checker that throws leaves one too, with valid false and
     * the cause: the run is kept, never repeated for the checker's fault, and
     * analyse.py excludes it. The plan's grading judges it once more.
     */
    static void checkAndLog(Path dir) {
        try {
            ValidityChecker.Report report = ValidityChecker.check(dir);
            log.info("validity {}: {} ({} pass, {} fail, {} skip)", dir,
                    report.valid() ? "VALID" : "INVALID",
                    report.gates().stream().filter(g -> g.state() == ValidityChecker.State.PASS).count(),
                    report.gates().stream().filter(g -> g.state() == ValidityChecker.State.FAIL).count(),
                    report.gates().stream().filter(g -> g.state() == ValidityChecker.State.SKIP).count());
            report.gates().stream()
                    .filter(g -> g.state() == ValidityChecker.State.FAIL)
                    .forEach(g -> log.warn("validity FAIL {} — {}", g.gate(), g.detail()));
        } catch (Exception e) {
            log.error("could not evaluate validity for {} — the MEASUREMENT is safe on disk,"
                    + " the verdict is not: {}", dir, e.toString());
            var verdict = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
                    .put("valid", false).put("error", "not judged: " + e);
            verdict.putArray("gates");
            try {
                Files.writeString(dir.resolve("validity.json"), verdict.toPrettyString() + "\n");
            } catch (java.io.IOException io) {
                log.error("could not write validity.json in {}: {}", dir, io.toString());
            }
        }
    }

    /**
     * How long slow_node's CPU load runs (D15.3): the rest of the measured
     * run after the fault, plus slack for the drain. This makes slow_node's
     * fault duration match every other scenario's — the others persist until
     * heal(), which the runner calls once the load has ended — so the F5
     * recovery figure compares scenarios that were faulted for the same
     * share of their window. Package-private: pinned by test.
     */
    static int slowNodeSeconds(Spec spec) {
        return Math.max(1, spec.durationSecs() - spec.faultAtSecs()) + SLOW_NODE_SLACK_SECS;
    }

    /** Covers the engine's drain (bounded by the 5 s per-op contract) plus
     *  teardown, so the load does not lift while the last ops are landing. */
    static final int SLOW_NODE_SLACK_SECS = 30;

    /** How long one container's forensic log dump may take on its node.
     *  Smoke pass 3 (fake cloud): the two Paxos survivors' dumps, about
     *  600 MB of plain log, took about 109 s together. */
    static final java.time.Duration LOG_DUMP_DEADLINE = java.time.Duration.ofMinutes(5);

    /** Forensics (P4.5): full SUT logs beside the CSVs, gzip'd on the node
     *  and collected via the chunked path, so size can never truncate them
     *  nor outlast the SSH command bound (F-S3). */
    private static void collectSutLogs(SshExecutor ssh, List<NodeHandle> nodes, Path runDir)
            throws Exception {
        Path logs = runDir.resolve("logs");
        try {
            Files.createDirectories(logs);
        } catch (Exception e) {
            log.warn("could not create the logs dir for {} — the measurement is"
                    + " already on disk, its forensics are not: {}", runDir, e.toString());
            return;
        }
        for (NodeHandle n : nodes) {
            try {
                Files.write(logs.resolve(n.containerName() + ".log.gz"), RemoteLogs.dockerLogsGzip(
                        ssh, n.host(), n.containerName(), LOG_DUMP_DEADLINE));
            } catch (Exception e) {
                // A killed container still has logs; a REMOVED one does not.
                // Say so and keep collecting the rest — forensics is
                // best-effort, the measurement is already on disk.
                log.warn("could not collect logs of {} on {}: {}",
                        n.containerName(), n.host(), e.toString());
            }
        }
    }

    /** CR-3: how often one node's docker events are read before its audit is
     *  given up, and the pause between two reads. A command that hangs ends
     *  at the SSH command timeout (30 s, SshjExecutor): 3 x 30 s + 2 x 2 s =
     *  94 s for such a node. On an open but dead connection sshj also waits
     *  up to 30 s each to open the channel and to send the command: 274 s. */
    private static final int EVENTS_ATTEMPTS = 3;
    private static final long EVENTS_RETRY_MILLIS = 2_000;

    /**
     * P4.5's other half — the docker-events audit per node, into
     * {@code events/<container-host>.txt}. Best-effort like the logs: the
     * measurement is already on disk, and an unreachable node costs the
     * audit, never the run. But gate 4 fails a run whose audit lacks a node
     * (CR-3), so one lost SSH read is tried again over the same window. A
     * node that never answers leaves no file: an empty one would say that
     * nothing died.
     */
    private static void collectDockerEvents(SshExecutor ssh, List<NodeHandle> nodes, Path runDir,
                                            Instant started, Instant ended)
            throws InterruptedException {
        try {
            Path events = runDir.resolve("events");
            Files.createDirectories(events);
            for (NodeHandle n : nodes) {
                Path file = events.resolve(n.host() + ".txt");
                for (int attempt = 1; attempt <= EVENTS_ATTEMPTS; attempt++) {
                    try {
                        Files.writeString(file,
                                RemoteLogs.dockerEvents(ssh, n.host(), started, ended));
                        break;
                    } catch (Exception e) {
                        Files.deleteIfExists(file);   // a cut write
                        log.warn("could not collect docker events from {} (attempt {} of {}): {}",
                                n.host(), attempt, EVENTS_ATTEMPTS, e.toString());
                    }
                    if (attempt < EVENTS_ATTEMPTS) {
                        Thread.sleep(EVENTS_RETRY_MILLIS);
                    }
                }
            }
        } catch (InterruptedException e) {
            throw e;   // the process is being stopped: no more waiting
        } catch (Exception e) {
            log.warn("could not collect the events audit for {}: {}", runDir, e.toString());
        }
    }

    /** Auxiliary containers (KAFKA_ZK's colocated ZK ensemble) alongside the
     *  SUT logs — same best-effort rule: a missing log is reported and the
     *  rest still collected, because the measurement is already on disk. */
    private static void collectAuxLogs(SshExecutor ssh, List<String[]> aux, Path runDir)
            throws Exception {
        if (aux.isEmpty()) {
            return;
        }
        Path logs = runDir.resolve("logs");
        try {
            Files.createDirectories(logs);
        } catch (Exception e) {
            log.warn("could not create the logs dir for {}: {}", runDir, e.toString());
            return;
        }
        for (String[] a : aux) {
            try {
                Files.write(logs.resolve(a[1] + ".log.gz"),
                        RemoteLogs.dockerLogsGzip(ssh, a[0], a[1], LOG_DUMP_DEADLINE));
            } catch (Exception e) {
                log.warn("could not collect logs of aux container {} on {}: {}",
                        a[1], a[0], e.toString());
            }
        }
    }

    // ---------------------------------------------------------------
    // HotStuff: the upstream client IS the load generator (boundary).
    // ---------------------------------------------------------------

    static final String HS_CLIENT_CONTAINER = "thesis-hs-client";

    /** The exact upstream-client invocation (CLI contract probed 2026-07-17):
     *  target = node0's transactions address; --nodes = every address, so
     *  the client blocks until the whole committee accepts connections (the
     *  cluster-up gate); --timeout in ms. Package-private: pinned by test. */
    static String clientRunCommand(List<String> endpoints, long rate, int valSize) {
        return "docker run -d --name " + HS_CLIENT_CONTAINER + " --network host "
                + LocalDockerProvider.HOTSTUFF_IMAGE
                + " client " + endpoints.get(0)
                + " --timeout 5000 --size " + valSize + " --rate " + rate
                + " --nodes " + String.join(" ", endpoints);
    }

    static void runHotStuff(Spec spec, Inventory inv, SshExecutor ssh,   // package-private: tested
                            RemoteSshProvider provider) throws Exception {
        if (spec.scenario() != Scenario.BASELINE) {
            throw new UnsupportedOperationException(
                    "HOTSTUFF remote-run serves BASELINE only for now — fault scenarios are"
                            + " preregistered in the findings ledger (docs/archive/) (target semantics + faults count"
                            + " in the SUMMARY need a decision, not a default)");
        }
        if (spec.ratePerSec() <= 0) {
            throw new IllegalArgumentException(
                    "HOTSTUFF needs an explicit --rate: its client is fixed-rate"
                            + " (no saturation mode) — sweep rates per the runbook");
        }
        String loadgen = inv.loadgenPrivateIp();
        List<NodeHandle> nodes = provider.start(spec.system(), spec.clusterSize());
        List<String> endpoints = provider.clientEndpoints();

        // Pre-clean OUR container on the loadgen (the provider sweeps only
        // consensus nodes); only "No such container" is a benign failure.
        SshExecutor.ExecResult rm = ssh.exec(loadgen, SSH_PORT,
                "docker rm -f " + HS_CLIENT_CONTAINER);
        if (rm.exitCode() != 0 && !rm.stderr().contains("No such container")) {
            throw new IllegalStateException("could not pre-clean " + HS_CLIENT_CONTAINER
                    + " on " + loadgen + ": " + rm.stderr());
        }

        Instant started = Instant.now();
        log.info("phase: hotstuff client start — {} tx/s for {}s", spec.ratePerSec(),
                spec.durationSecs());
        ssh.execOrThrow(loadgen, SSH_PORT,
                clientRunCommand(endpoints, spec.ratePerSec(), spec.valueSizeBytes()));
        try {
            Thread.sleep(spec.durationSecs() * 1000L);
        } finally {
            // Stop load BEFORE reading logs: a log snapshot taken mid-load
            // would undercount exactly the last batches.
            ssh.exec(loadgen, SSH_PORT, "docker stop " + HS_CLIENT_CONTAINER);
        }
        // CR-17: each log goes to disk as soon as it is read. summarize() refuses
        // a panicked or silent cluster, and provider.close() then removes the
        // containers: these files are the only record of why.
        Path logs = Files.createDirectories(spec.identity().dir(spec.out()).resolve("logs"));
        String clientLog = RemoteLogs.dockerLogs(ssh, loadgen, HS_CLIENT_CONTAINER);
        Files.writeString(logs.resolve("client.log"), clientLog);
        ssh.execOrThrow(loadgen, SSH_PORT, "docker rm -f " + HS_CLIENT_CONTAINER);
        // Node logs ordered node0-first: node0 is the client's target, the
        // only node that assembles its sample batches (the analyzer's zip
        // pairing contract).
        List<String> nodeLogs = new java.util.ArrayList<>(nodes.size());
        for (NodeHandle n : nodes) {
            String nodeLog = RemoteLogs.dockerLogs(ssh, n.host(), n.containerName());
            Files.writeString(logs.resolve(n.containerName() + ".log"), nodeLog);
            nodeLogs.add(nodeLog);
        }
        Instant ended = Instant.now();

        // Discard warmup like every other system (NEXT-4b): the analyzer
        // applies logs.py's formulas to the post-warmup window. The raw logs
        // are saved above, so the full-run number stays recomputable.
        String summary = HotStuffLogAnalyzer.summarize(
                List.of(clientLog), nodeLogs, 0, spec.warmupSecs());
        writeHotStuffResults(spec, summary, HotStuffLogAnalyzer.rateMisses(clientLog),
                started, ended, inv.environment());
    }

    /**
     * HotStuff's honest output contract: the SUMMARY + the raw logs that
     * produced it, which runHotStuff has already written (its logs ARE its metrics — no per-second series, no
     * histogram; every figure that uses these numbers carries that caveat,
     * methodology §2). The manifest mirrors CsvResultsWriter's fields where
     * they exist and stays silent where HotStuff cannot honestly fill them.
     * Package-private: the environment label is pinned by test.
     */
    static void writeHotStuffResults(Spec spec, String summary, long rateMisses, Instant started,
                                     Instant ended, String environment) throws Exception {
        if (rateMisses > 0) {   // CR-20: on the record, not a gate
            log.warn("the hotstuff client needed more than 50 ms for {} of its 50 ms bursts:"
                    + " {} tx/s may be too high for it", rateMisses, spec.ratePerSec());
        }
        var id = spec.identity();
        Path dir = id.dir(spec.out());
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("summary.txt"), summary);
        String manifest = """
                {
                  "system": "hotstuff",
                  "scenario": "%s",
                  "cluster_size": %d,
                  "run_id": "%s",
                  "environment": "%s",
                  "image": "%s",
                  "started_at": "%s",
                  "ended_at": "%s",
                  "duration_secs": %d,
                  "warmup_secs": %d,
                  "rate_ops_s": %d,
                  "value_size_bytes": %d,
                  "client_rate_misses": %d,
                  "metrics_source": "summary.txt (logs.py-port over the post-warmup window, NEXT-4b; logs/ are the raw evidence — recompute full-run from them if needed)",
                  "harness_version": "%s",
                  "config_hash": "%s",
                  "status": "complete",
                  "harness": "consensus-bench-java"
                }
                """.formatted(spec.scenario().name().toLowerCase(), spec.clusterSize(),
                spec.runId(), environment, LocalDockerProvider.HOTSTUFF_IMAGE, started, ended,
                spec.durationSecs(), spec.warmupSecs(), spec.ratePerSec(), spec.valueSizeBytes(),
                rateMisses,
                // F58: HotStuff cells were the ONLY ones with no version and no
                // config_hash, so they alone could not be shown individually
                // reproducible (methodology 1). status stays "complete", which is
                // safe TODAY only because runHotStuff refuses every non-BASELINE
                // scenario above -- it becomes load-bearing at NEXT-4 and must be
                // revisited there rather than inherited.
                CsvResultsWriter.harnessVersion(),
                CsvResultsWriter.configHash(id, new WorkloadEngine.Config(
                        spec.durationSecs(), spec.warmupSecs(), spec.ratePerSec(),
                        spec.window(), spec.valueSizeBytes(), spec.conflictRatio()),
                        LocalDockerProvider.HOTSTUFF_IMAGE));
        Files.deleteIfExists(dir.resolve("validity.json"));   // CR-4, as in finishRun
        Files.writeString(dir.resolve("manifest.json"), manifest);
        ManifestFields.add(dir.resolve("manifest.json"), campaignFields(spec));
        // S3.2 applies here too: HotStuff's gates are mostly honest SKIPs
        // (no throughput.csv BY DESIGN — F42), but "mostly SKIP" is a
        // verdict the run should carry rather than one a reader has to
        // reconstruct.
        checkAndLog(dir);
        log.info("hotstuff results -> {}", dir);
    }
}
