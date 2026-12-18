package gr.thesis.bench.campaign;

import gr.thesis.bench.topology.SshExecutor;

import java.util.Base64;

/**
 * Bounded remote-log retrieval (the P4.5 streaming path, done simply).
 * SshjExecutor reads command output only AFTER join, which assumes it fits
 * sshj's ~2 MB channel window — true for orchestration commands, FALSE for
 * a full `node -vv` benchmark log (whose HEAD carries the config lines the
 * analyzer fails closed without, so tail-truncation is not an option).
 *
 * Mechanics: snapshot the log to a remote file, then read it in 1 MiB
 * chunks via `dd | base64 -w0` (base64 inflates 4/3 → ~1.37 MB per command,
 * safely inside the window and the 30 s bound). Every step is an exact
 * command, so the sequence is golden-recordable like everything else.
 */
public final class RemoteLogs {

    private static final int SSH_PORT = 22;
    private static final long CHUNK = 1024 * 1024;

    private RemoteLogs() { }

    /** Full `docker logs` of a container (both streams), any size. The
     *  snapshot lands in /tmp (F49): /root assumed a root SSH user, and
     *  --ssh-user is an operator input — /tmp is writable for any of them. */
    public static String dockerLogs(SshExecutor ssh, String host, String container)
            throws Exception {
        String remote = "/tmp/thesis-log-" + container;
        ssh.execOrThrow(host, SSH_PORT, "docker logs " + container + " > " + remote + " 2>&1");
        try {
            return readRemoteFile(ssh, host, remote);
        } finally {
            ssh.execOrThrow(host, SSH_PORT, "rm -f " + remote);
        }
    }

    /**
     * The forensic copy of a container's full log, gzip'd on the node (F-S3,
     * PLAN 2.5). After a Paxos leader kill the survivors log one EOF line
     * in a loop (323 MB in ~100 s on the fake cloud): {@code docker logs}
     * of that size outlasts the 30 s command bound, and the plain text
     * would cost hundreds of MB per run in the archive. So the dump runs
     * detached ({@code setsid}, every stream redirected, else the SSH
     * channel waits for it), writes docker's exit code (or "gzip-failed")
     * when gzip is done, and is polled for up to {@code deadline}; the job
     * stops itself 5 s before that. Gzip'd, smoke pass 3: 302 MB -> 19 MB.
     */
    public static byte[] dockerLogsGzip(SshExecutor ssh, String host, String container,
                                        java.time.Duration deadline) throws Exception {
        String gz = "/tmp/thesis-log-" + container + ".gz";
        String rc = gz + ".rc";
        // Review B-S L1/L2: the rc file holds docker's status, or
        // "gzip-failed" when the pipeline (gzip) failed, so a short .gz is
        // never read as a log; `timeout` ends the job 5 s before the
        // harness stops polling (rc 124), so no job outlives its caller.
        long jobSecs = Math.max(1, deadline.toSeconds() - 5);
        ssh.execOrThrow(host, SSH_PORT, "rm -f " + gz + " " + rc + " " + rc + ".tmp; setsid sh -c"
                + " '{ timeout " + jobSecs + " docker logs " + container + " 2>&1; echo $? > "
                + rc + ".tmp; } | gzip -1 > " + gz + " || echo gzip-failed > " + rc + ".tmp; mv "
                + rc + ".tmp " + rc + "' < /dev/null > /dev/null 2>&1 &");
        long end = System.nanoTime() + deadline.toNanos();
        try {
            String code;
            while ((code = ssh.execOrThrow(host, SSH_PORT, "cat " + rc + " 2>/dev/null || true")
                    .strip()).isEmpty()) {
                if (System.nanoTime() >= end) {
                    throw new IllegalStateException("docker logs of " + container + " on " + host
                            + " did not finish within " + deadline);
                }
                Thread.sleep(1_000);
            }
            if (!code.equals("0")) {
                throw new IllegalStateException("docker logs " + container + " on " + host
                        + " exited " + code);
            }
            return readRemoteBytes(ssh, host, gz);
        } finally {
            ssh.execOrThrow(host, SSH_PORT, "rm -f " + gz + " " + rc);
        }
    }

    /**
     * P4.5's other half: the {@code docker events} audit for one run window.
     * Two gates depend on it and neither could evaluate without it —
     * {@code container_restarts} (§4.4 stationarity: an unexpected restart
     * means the run measured a different cluster than it thought) and gate 3
     * for paxi/hotstuff, which expose NO server metrics at all, so a kill has
     * no other witness (F41).
     *
     * <p>Bounded by {@code --until}, never streamed: `docker events` follows
     * forever by default, which against a 30 s SSH command bound is a hang
     * rather than a collection. Both bounds are explicit so the audit covers
     * exactly the measured window and terminates on its own.
     */
    public static String dockerEvents(SshExecutor ssh, String host,
                                      java.time.Instant from, java.time.Instant to)
            throws Exception {
        String cmd = "docker events --since " + from.getEpochSecond()
                + " --until " + to.getEpochSecond()
                + " --filter type=container"
                + " --format '{{.Time}} {{.Actor.Attributes.name}} {{.Action}}'";
        return ssh.execOrThrow(host, SSH_PORT, cmd);
    }

    /** Chunked read of an arbitrary remote file — bounded per command.
     *  Chunks are accumulated as BYTES and decoded once at the end: a
     *  chunk boundary may split a multi-byte character, so per-chunk
     *  string decoding would corrupt exactly at the seams. */
    public static String readRemoteFile(SshExecutor ssh, String host, String path)
            throws Exception {
        return new String(readRemoteBytes(ssh, host, path), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static byte[] readRemoteBytes(SshExecutor ssh, String host, String path)
            throws Exception {
        long size = Long.parseLong(
                ssh.execOrThrow(host, SSH_PORT, "stat -c %s " + path).strip());
        var buf = new java.io.ByteArrayOutputStream((int) Math.min(size, Integer.MAX_VALUE));
        for (long block = 0; block * CHUNK < size; block++) {
            String b64 = ssh.execOrThrow(host, SSH_PORT,
                    "dd if=" + path + " bs=1048576 skip=" + block + " count=1 status=none"
                            + " | base64 -w0").strip();
            buf.writeBytes(Base64.getDecoder().decode(b64));
        }
        if (buf.size() != size) {
            throw new IllegalStateException("remote file " + path + " on " + host
                    + " transferred " + buf.size() + " of " + size + " bytes — truncated");
        }
        return buf.toByteArray();
    }
}
