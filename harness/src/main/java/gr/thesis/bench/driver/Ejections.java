package gr.thesis.bench.driver;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.IntSupplier;

/**
 * F8: an endpoint that refused a connection is skipped for 1 s, as gRPC
 * round_robin already does for etcd. Without it, an HTTP driver keeps
 * sending its share of the writes to a dead node for the rest of the run
 * (T9, Q2). When the second is over, the next write to it tries again.
 */
final class Ejections {

    static final long EJECT_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final AtomicLongArray ejectedUntil; // System.nanoTime() per endpoint

    Ejections(int endpointCount) {
        ejectedUntil = new AtomicLongArray(endpointCount);
        long now = System.nanoTime();
        for (int i = 0; i < endpointCount; i++) ejectedUntil.set(i, now);
    }

    void eject(int endpoint) {
        ejectedUntil.set(endpoint, System.nanoTime() + EJECT_NANOS);
    }

    /** The first endpoint from the next turns that is not ejected. After one
     *  try per endpoint it takes the last turn anyway (that write fails fast). */
    int pick(IntSupplier nextTurn) {
        int e = nextTurn.getAsInt();
        for (int tries = 1; tries < ejectedUntil.length() && ejected(e); tries++) {
            e = nextTurn.getAsInt();
        }
        return e;
    }

    private boolean ejected(int endpoint) {
        return System.nanoTime() - ejectedUntil.get(endpoint) < 0;
    }
}
