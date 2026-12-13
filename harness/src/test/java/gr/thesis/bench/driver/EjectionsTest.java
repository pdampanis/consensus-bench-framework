package gr.thesis.bench.driver;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** F8: an ejected endpoint is skipped, and tried again after its 1 s. */
class EjectionsTest {

    @Test
    void anEjectedEndpointIsSkippedThenTriedAgainAfterOneSecond() throws Exception {
        var ejections = new Ejections(2);
        AtomicInteger turn = new AtomicInteger();
        IntSupplier roundRobin = () -> turn.getAndIncrement() % 2;

        ejections.eject(1);
        assertEquals(0, ejections.pick(roundRobin), "turn 0 is endpoint 0");
        assertEquals(0, ejections.pick(roundRobin), "turn 1 (endpoint 1) is ejected: skipped to 0");

        Thread.sleep(1_100);
        assertEquals(1, ejections.pick(roundRobin), "after 1 s the next turn reaches endpoint 1 again");
    }
}
