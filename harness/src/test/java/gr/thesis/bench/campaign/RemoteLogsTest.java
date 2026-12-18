package gr.thesis.bench.campaign;

import gr.thesis.bench.topology.SshExecutor;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The chunked log path (P4.5 streaming, done simply): full logs of any
 * size must arrive intact through 1 MiB `dd | base64` reads — sshj's
 * output-after-join pattern caps a single command's output at the ~2 MB
 * channel window, and a truncated -vv log loses exactly the head lines
 * the HotStuff analyzer fails closed without.
 */
class RemoteLogsTest {

    /** Minimal canned executor (RecordingSshExecutor is topology-package
     *  private on purpose — the golden substrate stays where goldens live). */
    private static final class Canned implements SshExecutor {
        final List<String> commands = new ArrayList<>();
        final Map<String, ExecResult> responses = new HashMap<>();

        @Override public ExecResult exec(String host, int port, String command) {
            commands.add(host + ":" + port + "$ " + command);
            return responses.getOrDefault(command, new ExecResult(0, "", ""));
        }
        @Override public void close() { }
    }

    private static String b64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    @Test
    void dockerLogsSnapshotsChunksAndCleansUp() throws Exception {
        var ssh = new Canned();
        String content = "line one\nline two\n";
        ssh.responses.put("stat -c %s /tmp/thesis-log-thesis-hs1",
                new SshExecutor.ExecResult(0, content.length() + "\n", ""));
        ssh.responses.put("dd if=/tmp/thesis-log-thesis-hs1 bs=1048576 skip=0 count=1 status=none"
                        + " | base64 -w0",
                new SshExecutor.ExecResult(0, b64(content.getBytes()), ""));

        String got = RemoteLogs.dockerLogs(ssh, "10.0.0.11", "thesis-hs1");

        assertEquals(content, got);
        assertEquals(List.of(
                "10.0.0.11:22$ docker logs thesis-hs1 > /tmp/thesis-log-thesis-hs1 2>&1",
                "10.0.0.11:22$ stat -c %s /tmp/thesis-log-thesis-hs1",
                "10.0.0.11:22$ dd if=/tmp/thesis-log-thesis-hs1 bs=1048576 skip=0 count=1"
                        + " status=none | base64 -w0",
                "10.0.0.11:22$ rm -f /tmp/thesis-log-thesis-hs1"),
                ssh.commands, "snapshot -> size -> chunk(s) -> cleanup, exactly");
    }

    @Test
    void theForensicCopyIsDumpedDetachedGzippedThenReadAndCleanedUp() throws Exception {
        // F-S3 (PLAN 2.5): after a Paxos leader kill the survivors log one
        // EOF line in a loop, 323 MB in ~100 s on the fake cloud. A
        // `docker logs > file` that large outlasts the 30 s command bound,
        // so the dump runs detached and gzip'd (302 MB -> 19 MB, pass 3);
        // the harness polls for its exit code, then reads the .gz.
        var ssh = new Canned();
        byte[] gz = {31, -117, 8, 0, 1, 2, 3};
        String f = "/tmp/thesis-log-thesis-paxi2.gz";
        ssh.responses.put("cat " + f + ".rc 2>/dev/null || true",
                new SshExecutor.ExecResult(0, "0\n", ""));
        ssh.responses.put("stat -c %s " + f, new SshExecutor.ExecResult(0, "7\n", ""));
        ssh.responses.put("dd if=" + f + " bs=1048576 skip=0 count=1 status=none | base64 -w0",
                new SshExecutor.ExecResult(0, b64(gz), ""));

        byte[] got = RemoteLogs.dockerLogsGzip(ssh, "10.0.0.12", "thesis-paxi2",
                java.time.Duration.ofSeconds(5));

        assertTrue(java.util.Arrays.equals(gz, got), "the .gz bytes, unchanged");
        assertEquals(List.of(
                "10.0.0.12:22$ rm -f " + f + " " + f + ".rc " + f + ".rc.tmp; setsid sh -c"
                        + " '{ timeout 1 docker logs thesis-paxi2 2>&1; echo $? > " + f + ".rc.tmp; }"
                        + " | gzip -1 > " + f + " || echo gzip-failed > " + f + ".rc.tmp; mv "
                        + f + ".rc.tmp " + f + ".rc' < /dev/null > /dev/null 2>&1 &",
                "10.0.0.12:22$ cat " + f + ".rc 2>/dev/null || true",
                "10.0.0.12:22$ stat -c %s " + f,
                "10.0.0.12:22$ dd if=" + f + " bs=1048576 skip=0 count=1 status=none | base64 -w0",
                "10.0.0.12:22$ rm -f " + f + " " + f + ".rc"),
                ssh.commands, "detached dump -> poll -> size -> chunk(s) -> cleanup, exactly");
    }

    @Test
    void aFailedDumpIsReportedNotReadAsALog() {
        // A removed container: `docker logs` exits 1 and the .gz holds only
        // its error message. The caller must see a failure, as before.
        var ssh = new Canned();
        ssh.responses.put("cat /tmp/thesis-log-thesis-x.gz.rc 2>/dev/null || true",
                new SshExecutor.ExecResult(0, "1\n", ""));
        var e = assertThrows(IllegalStateException.class, () -> RemoteLogs.dockerLogsGzip(
                ssh, "10.0.0.11", "thesis-x", java.time.Duration.ofSeconds(5)));
        assertTrue(e.getMessage().contains("exited 1"), e.getMessage());
        assertEquals("10.0.0.11:22$ rm -f /tmp/thesis-log-thesis-x.gz /tmp/thesis-log-thesis-x.gz.rc",
                ssh.commands.get(ssh.commands.size() - 1), "the remote files are removed");
    }

    /** Runs each command in a real local {@code sh}, with stub binaries first
     *  on PATH: the detached dump script itself is exercised, not its text. */
    private static final class LocalShell implements SshExecutor {
        final java.nio.file.Path bin;
        LocalShell(java.nio.file.Path bin) { this.bin = bin; }
        @Override public ExecResult exec(String host, int port, String command) throws Exception {
            var pb = new ProcessBuilder("sh", "-c", command);
            pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes());
            String err = new String(p.getErrorStream().readAllBytes());
            return new ExecResult(p.waitFor(), out, err);
        }
        @Override public void close() { }
    }

    private static void stub(java.nio.file.Path bin, String name, String body) throws Exception {
        java.nio.file.Path f = bin.resolve(name);
        java.nio.file.Files.writeString(f, "#!/bin/sh\n" + body + "\n");
        assertTrue(f.toFile().setExecutable(true));
    }

    private static String uniqueContainer() {
        return "thesis-test-" + ProcessHandle.current().pid() + "-" + System.nanoTime();
    }

    @Test
    void aGzipFailureIsReportedNotReadAsALog(@org.junit.jupiter.api.io.TempDir java.nio.file.Path bin)
            throws Exception {
        // Review B-S L1: the exit-code file held only docker's status, so a
        // gzip that failed (a full /tmp) left a short .gz behind an rc of 0,
        // and the archive got a corrupt log with no warning.
        stub(bin, "docker", "echo some log line");
        stub(bin, "gzip", "cat > /dev/null; exit 1");
        var e = assertThrows(IllegalStateException.class, () -> RemoteLogs.dockerLogsGzip(
                new LocalShell(bin), "10.0.0.11", uniqueContainer(), java.time.Duration.ofSeconds(10)));
        assertTrue(e.getMessage().contains("gzip-failed"), e.getMessage());
    }

    @Test
    void aHungDockerLogsIsStoppedAndReportedWithItsOwnExitCode(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path bin) throws Exception {
        // Review B-S L2: past the deadline the harness gave up, but the
        // detached job ran on (and could later mv a stale rc into place).
        // `timeout` inside the job ends it first, with an honest 124.
        stub(bin, "docker", "exec sleep 30");
        long t0 = System.nanoTime();
        var e = assertThrows(IllegalStateException.class, () -> RemoteLogs.dockerLogsGzip(
                new LocalShell(bin), "10.0.0.11", uniqueContainer(), java.time.Duration.ofSeconds(6)));
        assertTrue(e.getMessage().contains("exited 124"), e.getMessage());
        assertTrue(System.nanoTime() - t0 < 5_000_000_000L,
                "the job ends at deadline - 5 s (1 s here), not at the harness deadline");
    }

    @Test
    void aDumpPastItsDeadlineFailsInsteadOfWaitingForever() {
        var ssh = new Canned();   // the exit-code file never appears
        var e = assertThrows(IllegalStateException.class, () -> RemoteLogs.dockerLogsGzip(
                ssh, "10.0.0.11", "thesis-x", java.time.Duration.ZERO));
        assertTrue(e.getMessage().contains("did not finish"), e.getMessage());
    }

    @Test
    void filesLargerThanOneChunkArriveIntact() throws Exception {
        // 1 MiB + a tail: two dd reads, byte-accumulated, decoded once (a
        // chunk boundary may split a multi-byte char — pinned by the µ).
        byte[] first = new byte[1024 * 1024];
        java.util.Arrays.fill(first, (byte) 'a');
        first[first.length - 1] = (byte) 0xC2; // first byte of µ, split at the seam
        byte[] second = {(byte) 0xB5, 't', 'a', 'i', 'l'};
        var ssh = new Canned();
        ssh.responses.put("stat -c %s /f",
                new SshExecutor.ExecResult(0, String.valueOf(first.length + second.length), ""));
        ssh.responses.put("dd if=/f bs=1048576 skip=0 count=1 status=none | base64 -w0",
                new SshExecutor.ExecResult(0, b64(first), ""));
        ssh.responses.put("dd if=/f bs=1048576 skip=1 count=1 status=none | base64 -w0",
                new SshExecutor.ExecResult(0, b64(second), ""));

        String got = RemoteLogs.readRemoteFile(ssh, "10.0.0.11", "/f");
        assertTrue(got.endsWith("µtail"), "the split multi-byte char must survive the seam");
        assertEquals(1024 * 1024 - 1 + 1 + 4, got.length());
    }

    @Test
    void shortTransferFailsLoudNotSilent() {
        var ssh = new Canned();
        ssh.responses.put("stat -c %s /f", new SshExecutor.ExecResult(0, "10", ""));
        ssh.responses.put("dd if=/f bs=1048576 skip=0 count=1 status=none | base64 -w0",
                new SshExecutor.ExecResult(0, b64("four".getBytes()), ""));
        var e = assertThrows(IllegalStateException.class,
                () -> RemoteLogs.readRemoteFile(ssh, "10.0.0.11", "/f"));
        assertTrue(e.getMessage().contains("truncated"), e.getMessage());
    }
}
