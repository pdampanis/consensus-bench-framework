package gr.thesis.bench.campaign;

import gr.thesis.bench.core.SystemUnderTest;

import java.util.List;

/**
 * How a run treats durability and client routing (E2, PLAN 1.7/1.8). Every
 * manifest records both. The defaults are each system's own; a non-default
 * pair is a VARIANT, which gets its own results directory
 * ({@code /<durability>-<routing>}) and its own run_id, so two variants of
 * one cell can never share a directory.
 *
 * <p>The runner passes this record down to the driver and the provider; the
 * values are a closed set because they go unescaped into the manifest JSON
 * and into a path segment. scripts/gen_plan.py holds the same defaults.
 */
public record RunOptions(String durability, String routing) {

    public static final List<String> DURABILITIES = List.of("fsync", "no-fsync", "in-memory");
    public static final List<String> ROUTINGS = List.of("round_robin", "leader", "single-entry");

    public RunOptions {
        if (!DURABILITIES.contains(durability)) {
            throw new IllegalArgumentException(
                    "durability must be one of " + DURABILITIES + ", got: " + durability);
        }
        if (!ROUTINGS.contains(routing)) {
            throw new IllegalArgumentException(
                    "routing must be one of " + ROUTINGS + ", got: " + routing);
        }
    }

    /**
     * Each system as the thesis runs it by default: etcd fsyncs its WAL and
     * jetcd round-robins the endpoints; Kafka relies on replication, not
     * fsync, and writes to the partition leader; CometBFT fsyncs its WAL and
     * the driver round-robins; Paxi keeps its log in memory, Paxos enters
     * through one node and EPaxos round-robins; HotStuff's client targets
     * node 0.
     */
    public static RunOptions defaultsFor(SystemUnderTest system) {
        return switch (system) {
            case ETCD -> new RunOptions("fsync", "round_robin");
            case KRAFT, KAFKA_ZK -> new RunOptions("no-fsync", "leader");
            case TENDERMINT -> new RunOptions("fsync", "round_robin");
            case PAXOS -> new RunOptions("in-memory", "single-entry");
            case EPAXOS -> new RunOptions("in-memory", "round_robin");
            case HOTSTUFF -> new RunOptions("no-fsync", "single-entry");
        };
    }

    /** The results-path segment, or null for the system's defaults, so the
     *  default tree keeps its layout. */
    public String variantSegment(SystemUnderTest system) {
        return equals(defaultsFor(system)) ? null : durability + "-" + routing;
    }
}
