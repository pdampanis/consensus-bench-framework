package gr.thesis.bench.driver;

import java.net.ConnectException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** Shared parts of the drivers' failure classifiers (R2). */
final class Failures {

    /** Characters of an error body kept in the failure. */
    static final int BODY_CHARS = 200;

    private Failures() {}

    /** The real failure, looking through completion wrappers. */
    static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while ((cur instanceof CompletionException || cur instanceof ExecutionException)
                && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    /** A ConnectException anywhere in the chain: no connection was made, so
     *  the request was never sent. gRPC nests it under UNAVAILABLE; the JDK
     *  HttpClient also reports a connect timeout this way. */
    static boolean neverSent(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof ConnectException) return true;
        }
        return false;
    }

    /** The first {@link #BODY_CHARS} characters of an error body. */
    static String head(String body) {
        return body.length() <= BODY_CHARS ? body : body.substring(0, BODY_CHARS);
    }
}
