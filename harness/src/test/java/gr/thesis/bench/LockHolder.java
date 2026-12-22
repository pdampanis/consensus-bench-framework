package gr.thesis.bench;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** For CampaignRunTest: a separate JVM that tries for the OS lock on a file,
 *  as another harness process does. It says "holding" and keeps the lock
 *  until killed, or it says "refused" and ends. */
final class LockHolder {
    public static void main(String[] args) throws Exception {
        Path file = Path.of(args[0]);
        Files.createDirectories(file.getParent());
        var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        if (ch.tryLock() == null) {
            System.out.println("refused");
            return;
        }
        System.out.println("holding");
        System.out.flush();
        Thread.sleep(Long.MAX_VALUE);
        ch.close();
    }
}
