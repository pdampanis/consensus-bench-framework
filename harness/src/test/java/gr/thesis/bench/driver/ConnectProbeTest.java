package gr.thesis.bench.driver;

import gr.thesis.bench.core.EventLog;
import gr.thesis.bench.core.LatencyRecorder;
import gr.thesis.bench.core.SystemUnderTest;
import gr.thesis.bench.core.WorkloadEngine;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CR-13: the connect probe of the HTTP drivers is bounded as a whole. On JDK
 * 21 a request timeout ends at the response headers, so a node that sends them
 * and then stalls the body blocked connect() forever. Every wait here has a
 * bound of its own, and closing the node ends whatever is still blocked.
 */
class ConnectProbeTest {

    private static final long BOUND_SECS = ConsensusDriver.OP_BACKSTOP.toSeconds() + 4;

    /** Answers every request with 200 and the headers, then 2 of 10 body
     *  bytes. {@code firstReplyWhole}: the first request (the connect probe)
     *  gets a whole reply, so only the writes stall. */
    private static final class StalledBodyNode implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        private final Queue<Socket> held = new ConcurrentLinkedQueue<>();
        private final CountDownLatch answered = new CountDownLatch(1);
        private final AtomicBoolean wholeReply;

        StalledBodyNode(boolean firstReplyWhole) throws IOException {
            wholeReply = new AtomicBoolean(firstReplyWhole);
            start(() -> {
                while (true) {
                    Socket s = server.accept();
                    held.add(s);
                    start(() -> serve(s));
                }
            });
        }

        private void serve(Socket s) throws IOException {
            byte[] b = new byte[8192];
            for (int n; (n = s.getInputStream().read(b)) > 0; ) {
                // A PUT body can arrive on its own: it is not a request.
                if (!new String(b, 0, n, StandardCharsets.ISO_8859_1).matches("(?s)(GET|POST|PUT) .*")) continue;
                s.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Length: "
                        + (wholeReply.getAndSet(false) ? "0\r\n\r\n" : "10\r\n\r\nab"))
                        .getBytes(StandardCharsets.US_ASCII));
                answered.countDown();
            }
        }

        String url() {
            return "http://127.0.0.1:" + server.getLocalPort();
        }

        @Override public void close() throws IOException {
            server.close();
            for (Socket s : held) s.close();
        }
    }

    private interface Action {
        void run() throws Exception;
    }

    private record Started(Thread thread, FutureTask<Void> result) {}

    private static Started start(Action a) {
        var task = new FutureTask<Void>(() -> {
            a.run();
            return null;
        });
        var t = new Thread(task);
        t.setDaemon(true);
        t.start();
        return new Started(t, task);
    }

    private static void connectAndCloseEndOnAStalledBody(ConsensusDriver driver, StalledBodyNode node)
            throws Exception {
        try (node) {
            var connect = start(driver::connect);
            var e = assertThrows(ExecutionException.class,
                    () -> connect.result().get(BOUND_SECS, TimeUnit.SECONDS));
            assertInstanceOf(HttpTimeoutException.class, e.getCause());
            // The abandoned request must not hold close() back.
            start(driver::close).result().get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void cometBftConnectAndCloseEndWhenTheBodyStalls() throws Exception {
        var node = new StalledBodyNode(false);
        connectAndCloseEndOnAStalledBody(new CometBftDriver(List.of(node.url())), node);
    }

    @Test
    void paxiConnectAndCloseEndWhenTheBodyStalls() throws Exception {
        var node = new StalledBodyNode(false);
        connectAndCloseEndOnAStalledBody(new PaxiDriver(SystemUnderTest.PAXOS, List.of(node.url())), node);
    }

    @Test
    void anInterruptEndsTheProbe() throws Exception {
        try (var node = new StalledBodyNode(false)) {
            var driver = new PaxiDriver(SystemUnderTest.PAXOS, List.of(node.url()));
            var connect = start(driver::connect);
            assertTrue(node.answered.await(5, TimeUnit.SECONDS), "the probe must reach the node");
            connect.thread().interrupt();
            var e = assertThrows(ExecutionException.class,
                    () -> connect.result().get(3, TimeUnit.SECONDS));
            assertInstanceOf(InterruptedException.class, e.getCause());
            start(driver::close).result().get(3, TimeUnit.SECONDS);
        }
    }

    /** The writes got headers but no body; the engine's bound ended every op.
     *  close() must not wait for those requests, and failing them so late must
     *  not change a count of the run that is already over. */
    private static void closeEndsAfterStalledWrites(ConsensusDriver driver, StalledBodyNode node)
            throws Exception {
        try (node) {
            var rec = new LatencyRecorder();
            var events = new EventLog(100);
            var engine = new WorkloadEngine(driver,
                    new WorkloadEngine.Config(1, 0, 10, 64, 8, 0.0), rec, events);
            assertEquals(10, engine.run().errors(), "every write stalled");

            start(driver::close).result().get(3, TimeUnit.SECONDS);

            Thread.sleep(500); // time for a late completion to do harm
            assertEquals(10, engine.errorCount());
            assertEquals(10, rec.timedOutCountAfterWarmup());
            assertEquals(0, rec.countAfterWarmup());
            assertEquals(10, events.errorCount());
        }
    }

    @Test
    void cometBftCloseEndsAfterARunWithStalledWrites() throws Exception {
        var node = new StalledBodyNode(true);
        closeEndsAfterStalledWrites(new CometBftDriver(List.of(node.url())), node);
    }

    @Test
    void paxiCloseEndsAfterARunWithStalledWrites() throws Exception {
        var node = new StalledBodyNode(true);
        closeEndsAfterStalledWrites(new PaxiDriver(SystemUnderTest.PAXOS, List.of(node.url())), node);
    }
}
