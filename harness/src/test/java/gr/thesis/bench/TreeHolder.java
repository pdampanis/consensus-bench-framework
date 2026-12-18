package gr.thesis.bench;

import java.nio.file.Path;

/** review B-R7 M2, for CampaignRunTest: a separate JVM that takes a results
 *  tree's lock as campaign-run does, says so, and holds it until killed. */
final class TreeHolder {
    public static void main(String[] args) throws Exception {
        Path out = Path.of(args[0]);
        var lock = Main.lockTree(out);
        System.out.println("holding " + out);
        System.out.flush();
        Thread.sleep(Long.MAX_VALUE);
        lock.close();
    }
}
