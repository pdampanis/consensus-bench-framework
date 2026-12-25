package gr.thesis.bench.campaign;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Typed view of {@code deploy/inventory.env} — the file Terraform GENERATES
 * on every apply (main.tf local_file.inventory), which is why it cannot
 * drift from reality (the structural fix for v6's fatal C1). The campaign
 * layer reads ONLY this file for topology; nothing is ever hardcoded or
 * guessed.
 *
 * Fail-closed: a key the runner needs but the file lacks throws naming the
 * key AND the file — a silently defaulted IP would point the harness (and
 * the fault injector) at the wrong machine.
 */
/**
 * @param obsPrivateIp the observability VM, OPTIONAL by design: Terraform
 *        always emits PRIVATE_OBS for a full phase, but the P3.4 canary runs
 *        two VMs and has no obs stack. Absent simply means no metrics/ dir,
 *        which the ValidityChecker already reports as a loud SKIP ("M5.4 not
 *        run") rather than a pass — so a metrics-less run degrades honestly
 *        instead of failing on infrastructure it was never given.
 * @param environment where the cluster runs, copied into every manifest:
 *        {@code aws} (infra/aws/main.tf writes it; the only thesis data,
 *        D54), {@code hetzner} (infra/main.tf) or {@code compose} (the local
 *        fake cloud). REQUIRED: a default would let a rehearsal pass as data.
 *        Closed to these values because it goes unescaped into the hand-built
 *        manifest JSON.
 */
public record Inventory(List<String> nodePrivateIps, String loadgenPrivateIp,
                        java.util.Optional<String> obsPrivateIp, Path sshKey,
                        String environment) {

    public Inventory {
        if (!List.of("aws", "hetzner", "compose").contains(environment)) {
            throw new IllegalArgumentException(
                    "inventory ENVIRONMENT must be aws, hetzner or compose, got: " + environment);
        }
    }

    public static Inventory parse(Path file) throws IOException {
        Map<String, String> kv = new HashMap<>();
        for (String line : Files.readAllLines(file)) {
            String l = line.strip();
            if (l.isEmpty() || l.startsWith("#")) continue;
            int eq = l.indexOf('=');
            if (eq > 0) kv.put(l.substring(0, eq), l.substring(eq + 1));
        }
        int count = Integer.parseInt(require(kv, "CONSENSUS_NODE_COUNT", file));
        List<String> ips = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            ips.add(require(kv, "PRIVATE_NODE" + i, file));
        }
        String key = require(kv, "SSH_KEY", file);
        if (key.startsWith("~/")) {
            key = System.getProperty("user.home") + key.substring(1);
        }
        String obs = kv.get("PRIVATE_OBS");
        return new Inventory(List.copyOf(ips), require(kv, "PRIVATE_LOADGEN", file),
                java.util.Optional.ofNullable(obs).filter(v -> !v.isBlank()), Path.of(key),
                require(kv, "ENVIRONMENT", file));
    }

    private static String require(Map<String, String> kv, String key, Path file) {
        String v = kv.get(key);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException(
                    "inventory " + file + " is missing " + key + " — regenerate it:"
                            + " `terraform apply` writes the cloud one,"
                            + " infra/fakecloud/gen-inventory.sh the compose one");
        }
        return v;
    }
}
