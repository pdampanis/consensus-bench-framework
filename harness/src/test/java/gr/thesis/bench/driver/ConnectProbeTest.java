package gr.thesis.bench.driver;

import gr.thesis.bench.core.SystemUnderTest;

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

    /** Answers every request with 200 and the headers, then 2 of 10 body bytes. */
    private static final class StalledBodyNode implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        private final Queue<Socket> held = new ConcurrentLinkedQueue<>();
        private final CountDownLatch answered = new CountDownLatch(1);

        StalledBodyNode() throws IOException {
            start(() -> {
                while (true) {
                    Socket s = server.accept();
                    held.add(s);
                    s.getInputStream().read(new byte[8192]);
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nab"
                            .getBytes(StandardCharsets.US_ASCII));
                    answered.countDown();
                }
            });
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
        var node = new StalledBodyNode();
        connectAndCloseEndOnAStalledBody(new CometBftDriver(List.of(node.url())), node);
    }

    @Test
    void paxiConnectAndCloseEndWhenTheBodyStalls() throws Exception {
        var node = new StalledBodyNode();
        connectAndCloseEndOnAStalledBody(new PaxiDriver(SystemUnderTest.PAXOS, List.of(node.url())), node);
    }

    @Test
    void anInterruptEndsTheProbe() throws Exception {
        try (var node = new StalledBodyNode()) {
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
}
