package gr.thesis.bench.driver;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** The HTTP drivers' synchronous probe request; never used per operation. */
final class ConnectProbe {

    private ConnectProbe() {}

    /**
     * Sends {@code req} and ends within OP_BACKSTOP, body included: on JDK 21
     * HttpRequest.timeout() ends at the headers, so a node that stalls the
     * body would block send() forever (CR-13). The request is cancelled on
     * every early exit, or HttpClient.close() would wait for it.
     */
    static HttpResponse<Void> send(HttpClient client, HttpRequest req)
            throws IOException, InterruptedException {
        var reply = client.sendAsync(req, HttpResponse.BodyHandlers.discarding());
        try {
            return reply.get(ConsensusDriver.OP_BACKSTOP.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new HttpTimeoutException("no whole reply from " + req.uri() + " within "
                    + ConsensusDriver.OP_BACKSTOP);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
        } finally {
            reply.cancel(true); // no effect on a finished request
        }
    }
}
