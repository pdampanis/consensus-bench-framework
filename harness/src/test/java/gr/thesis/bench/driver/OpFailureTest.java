package gr.thesis.bench.driver;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The shared contract between drivers (which classify a failed write) and the
 * engine (which counts it): a failure is REJECTED only when a driver says so
 * explicitly; anything else may still commit, so it is INDETERMINATE.
 */
class OpFailureTest {

    @Test
    void explicitClassificationIsKept() {
        IOException cause = new IOException("connection refused");
        OpFailure f = new OpFailure(WriteOutcome.REJECTED, cause);
        assertEquals(WriteOutcome.REJECTED, OpFailure.outcomeOf(f));
        assertSame(cause, f.getCause());
    }

    @Test
    void classificationSurvivesCompletionStageWrapping() {
        Throwable wrapped = new CompletionException(
                new OpFailure(WriteOutcome.REJECTED, new IOException("x")));
        assertEquals(WriteOutcome.REJECTED, OpFailure.outcomeOf(wrapped));
    }

    @Test
    void anUnclassifiedFailureIsIndeterminate() {
        assertEquals(WriteOutcome.INDETERMINATE, OpFailure.outcomeOf(new TimeoutException()));
        assertEquals(WriteOutcome.INDETERMINATE,
                OpFailure.outcomeOf(new CompletionException(new RuntimeException("boom"))));
    }

    @Test
    void aFailureCannotClaimCommittedOrUnsent() {
        assertThrows(IllegalArgumentException.class,
                () -> new OpFailure(WriteOutcome.COMMITTED, new IOException()));
        assertThrows(IllegalArgumentException.class,
                () -> new OpFailure(WriteOutcome.UNSENT, new IOException()));
    }
}
