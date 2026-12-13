package gr.thesis.bench.driver;

/**
 * How one scheduled write ended. Every scheduled op ends in exactly one class.
 *
 * <ul>
 *   <li>{@code COMMITTED}: the system's commit acknowledgement arrived.</li>
 *   <li>{@code REJECTED}: proven not committed (for example, the request was
 *       never sent, or the system refused it before ordering).</li>
 *   <li>{@code INDETERMINATE}: it may still commit (a timeout, a failure after
 *       the send). This is the fail-safe default.</li>
 *   <li>{@code UNSENT}: scheduled but never issued before the run ended.</li>
 * </ul>
 */
public enum WriteOutcome {
    COMMITTED, REJECTED, INDETERMINATE, UNSENT
}
