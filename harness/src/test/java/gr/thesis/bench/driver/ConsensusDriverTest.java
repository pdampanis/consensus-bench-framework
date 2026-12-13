package gr.thesis.bench.driver;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertTrue;

class ConsensusDriverTest {

    @Test
    void opBackstopIsAboveTheEngineBound() {
        // R3: the engine applies one 5 s bound to every op, and that bound
        // must be the one that fires. A driver's own per-op timeout is only a
        // safety net, so it must be longer than the bound.
        assertTrue(ConsensusDriver.OP_BACKSTOP.compareTo(Duration.ofSeconds(5)) > 0,
                "driver backstop " + ConsensusDriver.OP_BACKSTOP + " must exceed the engine's 5 s bound");
    }
}
