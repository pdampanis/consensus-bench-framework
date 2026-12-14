package gr.thesis.bench.campaign;

import gr.thesis.bench.topology.ClusterProvider.NodeHandle;
import gr.thesis.bench.topology.SshExecutor;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Hardware provenance (PLAN 1.9, branch B3.6). scripts/node_facts.sh
 * fingerprints every node once per apply and writes node_facts.tsv beside
 * the inventory; every run fingerprints its nodes again, the same way, and
 * puts both into its manifest, so validity gate 12 can tell whether the run
 * ran on the recorded hardware.
 *
 * <p>hw_fingerprint = the first 12 hex characters of
 * sha256("&lt;server type&gt;|&lt;cpu model&gt;|&lt;vcpus&gt;|&lt;ram MiB&gt;|&lt;kernel&gt;").
 * The server type cannot be read from inside a VM: node_facts.sh takes it
 * as declared at apply time, and a run uses the record's value ("unknown"
 * when there is no record).
 */
final class HwFingerprint {

    private static final Logger log = LoggerFactory.getLogger(HwFingerprint.class);

    /** Prints "cpu model|vcpus|ram MiB|kernel" on the node. The same text is
     *  FACTS_CMD in scripts/node_facts.sh; HwFingerprintTest pins the two. */
    static final String FACTS_COMMAND = "echo \"$(grep -m1 \"^model name\" /proc/cpuinfo"
            + " | cut -d: -f2- | sed \"s/^ *//\")|$(nproc)|$(($(grep -m1 \"^MemTotal:\""
            + " /proc/meminfo | tr -s \" \" | cut -d \" \" -f2) / 1024))|$(uname -r)\"";

    /** The apply-time record's name, beside the inventory. */
    static final String RECORD_FILE = "node_facts.tsv";

    private static final String FACTS_SHAPE = "[^|]*\\|[0-9]+\\|[0-9]+\\|[^|]+";

    private HwFingerprint() { }

    static String of(String serverType, String facts) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256")
                    .digest((serverType + "|" + facts).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every JVM has SHA-256", e);
        }
    }

    private record Recorded(String serverType, String fingerprint) { }

    /** node number -> its apply-time row; null when the file does not exist.
     *  A broken file throws, with a message that names the problem. */
    private static Map<Integer, Recorded> readRecord(Path tsv) throws IOException {
        if (!Files.exists(tsv)) {
            return null;
        }
        List<String> lines = Files.readAllLines(tsv);
        List<String> header = lines.isEmpty() ? List.of() : Arrays.asList(lines.get(0).split("\t"));
        int node = header.indexOf("node");
        int type = header.indexOf("server_type");
        int fp = header.indexOf("hw_fingerprint");
        if (node < 0 || type < 0 || fp < 0) {
            throw new IllegalArgumentException("needs the columns node, server_type and"
                    + " hw_fingerprint; got " + header);
        }
        Map<Integer, Recorded> rows = new HashMap<>();
        for (String line : lines.subList(1, lines.size())) {
            if (line.isBlank()) continue;
            String[] f = line.split("\t", -1);
            if (f.length < header.size()) {
                throw new IllegalArgumentException("row '" + line + "' has " + f.length
                        + " fields, the header " + header.size());
            }
            if (!f[fp].matches("[0-9a-f]{12}")) {   // it goes into the manifest unescaped
                throw new IllegalArgumentException("node " + f[node]
                        + " has no 12-hex hw_fingerprint: " + f[fp]);
            }
            rows.put(Integer.parseInt(f[node]), new Recorded(f[type], f[fp]));
        }
        return rows;
    }

    /**
     * The manifest's {@code hw_fingerprint} (measured now) and
     * {@code hw_fingerprint_record} (the apply-time record, or null when
     * there is none), as JSON objects keyed by node number. A node that
     * cannot be read, or is not in the record, is null: unknown, never a
     * guess. Gate 12 judges the pair. A record that cannot be read never
     * throws (the run's numbers are already on disk, Q5): the record is
     * null and {@code hw_fingerprint_record_error} names the problem, which
     * gate 12 FAILs.
     */
    static Map<String, String> manifestFields(SshExecutor ssh, List<NodeHandle> nodes,
                                              Path recordFile) throws IOException {
        Map<Integer, Recorded> record = null;
        String error = null;
        try {
            record = readRecord(recordFile);
        } catch (IOException | IllegalArgumentException e) {
            error = recordFile + ": " + e.getMessage();
            log.warn("apply-time record unreadable, gate 12 will FAIL: {}", error);
        }
        Map<String, String> measured = new LinkedHashMap<>();
        Map<String, String> recorded = new LinkedHashMap<>();
        for (NodeHandle n : nodes) {
            int number = n.index() + 1;
            Recorded r = record == null ? null : record.get(number);
            String type = r == null ? "unknown" : r.serverType();
            measured.put(String.valueOf(number), quoted(measure(ssh, n, type)));
            recorded.put(String.valueOf(number), quoted(r == null ? null : r.fingerprint()));
        }
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("hw_fingerprint", object(measured));
        fields.put("hw_fingerprint_record", record == null ? "null" : object(recorded));
        if (error != null) {
            fields.put("hw_fingerprint_record_error", new ObjectMapper().writeValueAsString(error));
        }
        return fields;
    }

    private static String measure(SshExecutor ssh, NodeHandle n, String type) {
        try {
            SshExecutor.ExecResult r = ssh.exec(n.host(), 22, FACTS_COMMAND);
            String facts = r.stdout().strip();
            if (r.exitCode() == 0 && facts.matches(FACTS_SHAPE)) {
                return of(type, facts);
            }
            log.warn("node {} ({}): no hardware facts (exit {}, '{}')", n.index() + 1, n.host(),
                    r.exitCode(), facts);
        } catch (Exception e) {
            log.warn("node {} ({}): no hardware facts: {}", n.index() + 1, n.host(), e.toString());
        }
        return null;
    }

    private static String quoted(String hex) {
        return hex == null ? "null" : "\"" + hex + "\"";
    }

    private static String object(Map<String, String> m) {
        StringBuilder sb = new StringBuilder("{");
        m.forEach((k, v) -> sb.append(sb.length() > 1 ? ", " : "")
                .append('"').append(k).append("\": ").append(v));
        return sb.append('}').toString();
    }
}
