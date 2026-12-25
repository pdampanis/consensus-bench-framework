package gr.thesis.bench.topology;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3.3a (M4.1) acceptance (integration — Docker): the REAL sshj executor
 * against a real sshd, key-authenticated, exactly like loadgen → node on
 * the campaign's private network. Execute, don't assert: stdout, stderr,
 * exit codes and the fail-closed throw are all observed against a live
 * server, not mocked.
 */
class SshjExecutorTest {

    /** Test-only sshd (linuxserver/openssh-server), digest-pinned (D2). */
    private static final String SSHD_IMAGE =
            "linuxserver/openssh-server@sha256:204b64775f7dfb17761ed0644df348ba3cd811628334cc723aa69d61f4db893d";

    @Test
    void execsCommandsOverRealSshWithKeyAuth(@org.junit.jupiter.api.io.TempDir Path tmp)
            throws Exception {
        // Fresh throwaway keypair — the same shape the campaign uses
        // (cluster keypair generated at setup, distributed to nodes).
        Path key = tmp.resolve("test_ed25519");
        Process keygen = new ProcessBuilder(
                "ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", key.toString())
                .redirectErrorStream(true).start();
        assertEquals(0, keygen.waitFor(), "ssh-keygen must succeed");
        String pubKey = Files.readString(tmp.resolve("test_ed25519.pub")).trim();

        try (GenericContainer<?> sshd = new GenericContainer<>(DockerImageName.parse(SSHD_IMAGE))
                .withEnv("USER_NAME", "bench")
                .withEnv("PUBLIC_KEY", pubKey)
                .withExposedPorts(2222)
                .waitingFor(Wait.forLogMessage(".*\\[ls\\.io-init\\] done.*", 1)
                        .withStartupTimeout(Duration.ofSeconds(60)))) {
            sshd.start();

            try (var ssh = new SshjExecutor("bench", key)) {
                String host = sshd.getHost();
                int port = sshd.getMappedPort(2222);

                // 1. stdout comes back verbatim; exit 0.
                var hello = ssh.exec(host, port, "echo hello-from-remote");
                assertEquals(0, hello.exitCode());
                assertEquals("hello-from-remote", hello.stdout().trim());

                // 2. Non-zero exit and stderr are surfaced, not swallowed.
                var failing = ssh.exec(host, port, "echo boom >&2; exit 7");
                assertEquals(7, failing.exitCode());
                assertTrue(failing.stderr().contains("boom"), failing.stderr());

                // 3. execOrThrow fails closed with command + stderr.
                var e = assertThrows(IllegalStateException.class,
                        () -> ssh.execOrThrow(host, port, "echo nope >&2; false"));
                assertTrue(e.getMessage().contains("nope"), e.getMessage());

                // 4. The per-host connection is REUSED (pooled client): a
                //    second command must not renegotiate — observable as
                //    plain success here, pinned as no-reconnect by the
                //    executor's cache (one client per host:port).
                assertEquals("second", ssh.exec(host, port, "echo second").stdout().trim());

                // 5. F28 — slowNode's backgrounding SHAPE must return
                //    immediately even though the process keeps running.
                //    A backgrounded remote process that inherits the exec
                //    channel's stdout/stderr keeps the channel open until
                //    IT exits (sshd waits for EOF on the pipes), so the
                //    30 s command bound trips exactly at fault-injection
                //    time — measured red against this real sshd. `sleep`
                //    stands in for stress-ng (not in the sshd image); the
                //    shape under test is the injector's own.
                long t0 = System.nanoTime();
                var bg = ssh.exec(host, port, SshFaultInjector.backgrounded("sleep 120"));
                long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
                assertEquals(0, bg.exitCode());
                assertEquals("started", bg.stdout().trim());
                assertTrue(elapsedMs < 5_000,
                        "backgrounding must not hold the exec channel open (took "
                                + elapsedMs + " ms)");
            }
        }
    }

    /**
     * AWS drops a TCP connection that is silent for 350 s on Nitro v6 servers
     * (m8id, D54), without a word to either end. The harness keeps one
     * connection per node, silent for a whole run, and asks for the evidence
     * (docker events, hardware facts) at the end. A proxy that swallows
     * everything after 2 silent seconds stands in for AWS here.
     */
    @Test
    void anIdleConnectionSurvivesASilentDrop(@org.junit.jupiter.api.io.TempDir Path tmp)
            throws Exception {
        Path key = tmp.resolve("test_ed25519");
        assertEquals(0, new ProcessBuilder(
                "ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", key.toString())
                .redirectErrorStream(true).start().waitFor(), "ssh-keygen must succeed");
        try (GenericContainer<?> sshd = new GenericContainer<>(DockerImageName.parse(SSHD_IMAGE))
                .withEnv("USER_NAME", "bench")
                .withEnv("PUBLIC_KEY", Files.readString(tmp.resolve("test_ed25519.pub")).trim())
                .withExposedPorts(2222)
                .waitingFor(Wait.forLogMessage(".*\\[ls\\.io-init\\] done.*", 1)
                        .withStartupTimeout(Duration.ofSeconds(60)))) {
            sshd.start();
            try (ServerSocket proxy = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
                 var ssh = new SshjExecutor("bench", key, 1)) {
                AtomicInteger connections = new AtomicInteger();
                Thread.ofVirtual().start(() -> {
                    while (true) {
                        try {
                            Socket in = proxy.accept();
                            connections.incrementAndGet();
                            Socket out = new Socket(sshd.getHost(), sshd.getMappedPort(2222));
                            AtomicLong last = new AtomicLong(System.nanoTime());
                            Thread.ofVirtual().start(() -> forward(in, out, last));
                            Thread.ofVirtual().start(() -> forward(out, in, last));
                        } catch (IOException closed) {
                            return;
                        }
                    }
                });
                String host = proxy.getInetAddress().getHostAddress();
                assertEquals("one", ssh.exec(host, proxy.getLocalPort(), "echo one").stdout().trim());
                Thread.sleep(4_000);
                assertEquals("two", ssh.exec(host, proxy.getLocalPort(), "echo two").stdout().trim());
                assertEquals(1, connections.get(), "the same connection, never dropped");
            }
        }
        assertTrue(SshjExecutor.KEEP_ALIVE_SECS < 350 / 2, "two keep-alives fit before AWS drops");
    }

    /** Copy bytes until the connection was silent for 2 s; then swallow them. */
    private static void forward(Socket from, Socket to, AtomicLong last) {
        byte[] buf = new byte[8192];
        try {
            for (int n; (n = from.getInputStream().read(buf)) > 0; ) {
                if (System.nanoTime() - last.get() > 2_000_000_000L) continue;
                last.set(System.nanoTime());
                to.getOutputStream().write(buf, 0, n);
            }
        } catch (IOException closed) {
            // the test is over
        }
    }
}
