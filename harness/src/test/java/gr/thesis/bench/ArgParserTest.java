package gr.thesis.bench;

import gr.thesis.bench.campaign.RunOptions;
import gr.thesis.bench.core.SystemUnderTest;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the CLI argument contract (P0.1, written red-first):
 *  - "--key value" pairs, as before;
 *  - a bare -v / --verbose boolean flag, anywhere in the line, that must
 *    NOT consume the following token as its value;
 *  - fail closed on a trailing key with no value (the old parser silently
 *    dropped it — the v6 disease in miniature).
 */
class ArgParserTest {

    @Test
    void pairsAreParsed() {
        Map<String, String> m = Main.parse(new String[]{"--rate", "300", "--duration", "20"});
        assertEquals("300", m.get("rate"));
        assertEquals("20", m.get("duration"));
        assertFalse(m.containsKey("verbose"), "no flag given -> verbose absent");
    }

    @Test
    void bareShortVerboseFlag() {
        assertEquals("true", Main.parse(new String[]{"-v"}).get("verbose"));
    }

    @Test
    void bareLongVerboseFlag() {
        assertEquals("true", Main.parse(new String[]{"--verbose"}).get("verbose"));
    }

    @Test
    void verboseBetweenPairsDoesNotEatTheNextKey() {
        Map<String, String> m = Main.parse(new String[]{"--rate", "300", "-v", "--duration", "20"});
        assertEquals("true", m.get("verbose"));
        assertEquals("300", m.get("rate"));
        assertEquals("20", m.get("duration"), "-v must not consume --duration as its value");
    }

    @Test
    void trailingKeyWithoutValueFailsClosed() {
        assertThrows(IllegalArgumentException.class,
                () -> Main.parse(new String[]{"--rate"}));
    }

    @Test
    void aKeyDoesNotTakeTheNextFlagAsItsValue() {
        // CR-9: `--out --dry-run` parsed to out=--dry-run, so the preflight
        // started the billed plan.
        for (String flag : List.of("--dry-run", "--verbose", "-v")) {
            var e = assertThrows(IllegalArgumentException.class, () -> Main.parse(
                    new String[]{"--plan", "p.tsv", "--out", flag}), flag);
            assertTrue(e.getMessage().contains("missing value for argument: --out"),
                    e.getMessage());
        }
    }

    @Test
    void aNegativeNumberAndACommandWithFlagsAreStillValues() {
        assertEquals("-5", Main.parse(new String[]{"--rate", "-5"}).get("rate"),
                "a negative number reaches its own validation");
        assertEquals("bash /root/g3/native.sh --x", Main.parse(new String[]{"--command",
                "bash /root/g3/native.sh --x"}).get("command"));
    }

    @Test
    void bareDryRunFlagDoesNotEatTheNextKey() {
        Map<String, String> m = Main.parse(new String[]{"--dry-run", "--rates", "300"});
        assertEquals("true", m.get("dry-run"));
        assertEquals("300", m.get("rates"), "--dry-run must not consume --rates as its value");
    }

    @Test
    void unknownArgumentKeyFailsClosed() {
        // F32: a typo'd key (--ratee) must throw, not silently run at the
        // default — the same fail-closed rule the value-less key already has.
        var known = java.util.Set.of("rate", "duration");
        var e = assertThrows(IllegalArgumentException.class,
                () -> Main.requireKnownKeys(Map.of("ratee", "300"), known));
        assertEquals(true, e.getMessage().contains("--ratee"),
                "the unknown key must be NAMED: " + e.getMessage());
        Main.requireKnownKeys(Map.of("rate", "300"), known); // valid: must not throw
    }

    @Test
    void durationMustExceedWarmup() {
        // duration == warmup would make the measurement window empty and the
        // throughput division by (duration - warmup) blow up (review F17).
        assertThrows(IllegalArgumentException.class,
                () -> Main.requireDurationExceedsWarmup(5, 5));
        assertThrows(IllegalArgumentException.class,
                () -> Main.requireDurationExceedsWarmup(4, 5));
        Main.requireDurationExceedsWarmup(6, 5); // valid: must not throw
    }

    @Test
    void campaignRunAcceptsSimulationAndRejectsAnUnknownOne() {
        // The flag exists (F32's requireKnownKeys would reject it otherwise)…
        Main.requireKnownKeys(Main.parse(new String[]{"--simulation", "standard"}),
                java.util.Set.of("simulation"));
        // …and an unknown NAME must fail closed against the real set, the
        // same rule F32 applied to unknown KEYS: silently running the default
        // simulation would produce a whole block of the wrong experiment.
        assertTrue(gr.thesis.bench.campaign.Simulations.byName().containsKey("standard"));
        assertFalse(gr.thesis.bench.campaign.Simulations.byName().containsKey("stanadrd"));
    }

    // ---- Lane K: --key-seed for local-run and endpoint-run ----

    @Test
    void localAndEndpointRunTakeAKeySeedWithADocumentedDefault() {
        Map<String, String> a = Main.parse(new String[]{"--key-seed", "7"});
        Main.requireKnownKeys(a, Main.LOCAL_RUN_KEYS);
        Main.requireKnownKeys(a, Main.ENDPOINT_RUN_KEYS);
        assertEquals(7, Main.keySeed(a));
        assertEquals(gr.thesis.bench.core.WorkloadEngine.DEFAULT_KEY_SEED, Main.keySeed(Map.of()),
                "without the flag: the default seed, so two plain local runs issue the same keys");
    }

    @Test
    void aBadKeySeedFailsClosed() {
        // Not a number: refused by the parse. Outside [0, 2^53 - 1]: refused
        // by the engine's Config, before the run (see WorkloadEngineTest).
        assertThrows(IllegalArgumentException.class,
                () -> Main.keySeed(Main.parse(new String[]{"--key-seed", "seven"})));
        assertThrows(IllegalArgumentException.class,
                () -> Main.keySeed(Main.parse(new String[]{"--key-seed", "1.5"})));
    }

    // ---- G3 (PLAN 5.4): oracle-run ----

    @Test
    void oracleRunTakesSystemSizeCommandAndATimeoutAndRefusesTheRest() {
        var spec = Main.oracleSpec(Main.parse(new String[]{"--system", "paxos", "--size", "3",
                "--command", "bash /root/g3/native-paxos.sh", "--out", "g3/native-paxos.txt",
                "--timeout", "600"}));
        assertEquals(SystemUnderTest.PAXOS, spec.system());
        assertEquals(3, spec.clusterSize());
        assertEquals("bash /root/g3/native-paxos.sh", spec.command());
        assertEquals(java.nio.file.Path.of("g3/native-paxos.txt"), spec.out());
        assertEquals(java.time.Duration.ofSeconds(600), spec.timeout());
        assertEquals(java.nio.file.Path.of("deploy/inventory.env"), spec.inventoryFile());
        assertThrows(IllegalArgumentException.class, () -> Main.oracleSpec(Main.parse(
                new String[]{"--system", "etcd"})), "--command is required");
        assertThrows(IllegalArgumentException.class, () -> Main.oracleSpec(Main.parse(
                new String[]{"--command", "true"})), "--system is required");
        assertThrows(IllegalArgumentException.class, () -> Main.oracleSpec(Main.parse(
                new String[]{"--system", "etcd", "--command", "true", "--rate", "225"})),
                "the rate belongs to the command, not to oracle-run");
    }

    // ---- 1.8.7: the E2 variant flags of remote-run ----

    @Test
    void bareEtcdNoFsyncFlagDoesNotEatTheNextKey() {
        Map<String, String> m = Main.parse(new String[]{"--etcd-no-fsync", "--routing", "leader"});
        assertEquals("true", m.get("etcd-no-fsync"));
        assertEquals("leader", m.get("routing"));
    }

    @Test
    void remoteRunTurnsTheVariantFlagsIntoRunOptions() {
        var variant = Main.remoteSpec(Main.parse(new String[]{"--system", "etcd",
                "--etcd-no-fsync", "--routing", "leader", "--run", "etcd-nofsync-leader"}));
        assertEquals(new RunOptions("no-fsync", "leader"), variant.options());
        var plain = Main.remoteSpec(Main.parse(new String[]{"--system", "etcd"}));
        assertEquals(RunOptions.defaultsFor(SystemUnderTest.ETCD), plain.options());
        var paxos = Main.remoteSpec(Main.parse(new String[]{"--system", "paxos"}));
        assertEquals(RunOptions.defaultsFor(SystemUnderTest.PAXOS), paxos.options());
    }

    @Test
    void theVariantFlagsFailClosed() {
        // --etcd-no-fsync is etcd's flag only; silently running another
        // system with fsync under a no-fsync name would be the F32 disease.
        var e = assertThrows(IllegalArgumentException.class, () -> Main.remoteSpec(
                Main.parse(new String[]{"--system", "paxos", "--etcd-no-fsync"})));
        assertTrue(e.getMessage().contains("--etcd-no-fsync"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> Main.remoteSpec(
                Main.parse(new String[]{"--system", "etcd", "--routing", "nearest"})));
    }

    @Test
    void aLeaderPinnedClientIsRefusedWithAFault() {
        // One endpoint: a kill fails every write. E2 pins on baseline only.
        for (String scenario : List.of("leader_kill", "double_kill")) {
            var e = assertThrows(IllegalArgumentException.class, () -> Main.remoteSpec(
                    Main.parse(new String[]{"--system", "etcd", "--scenario", scenario,
                            "--routing", "leader"})), scenario);
            assertTrue(e.getMessage().contains("leader-pinned"), e.getMessage());
        }
        Main.remoteSpec(Main.parse(new String[]{"--system", "etcd", "--routing", "leader"}));
    }
}
