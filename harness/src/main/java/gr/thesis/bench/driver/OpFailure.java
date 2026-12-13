package gr.thesis.bench.driver;

import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * A driver fails a write's stage with this exception to say what the failure
 * means for the commit. Only an explicit {@code REJECTED} counts as "proven not
 * committed"; any other failure may still commit and counts as
 * {@code INDETERMINATE}.
 */
public final class OpFailure extends RuntimeException {

    private final WriteOutcome outcome;

    public OpFailure(WriteOutcome outcome, Throwable cause) {
        super(outcome + ": " + (cause == null ? "no cause" : cause), cause);
        if (outcome != WriteOutcome.REJECTED && outcome != WriteOutcome.INDETERMINATE) {
            throw new IllegalArgumentException("a failure is REJECTED or INDETERMINATE, not " + outcome);
        }
        this.outcome = outcome;
    }

    public WriteOutcome outcome() {
        return outcome;
    }

    /** The outcome of a failed stage, looking through completion wrappers. */
    public static WriteOutcome outcomeOf(Throwable t) {
        Throwable cur = t;
        while ((cur instanceof CompletionException || cur instanceof ExecutionException)
                && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur instanceof OpFailure f ? f.outcome : WriteOutcome.INDETERMINATE;
    }
}
