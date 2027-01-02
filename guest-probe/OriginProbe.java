// SPDX-License-Identifier: GPL-3.0-only
import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;

/** Standalone guest DEX. Never included on the host app class path. */
public final class OriginProbe implements Runnable {
    private final String challenge;
    private String answer;

    private OriginProbe(String challenge) {
        this.challenge = challenge;
    }

    @Override public void run() {
        int check = Integer.rotateLeft(challenge.hashCode(), 7) ^ 0x13579bdf;
        answer = new StringBuilder(challenge).reverse().toString() + "-" + Integer.toHexString(check);
    }

    // Export only a status. Never print paths or addresses from the maps.
    private static String mapping() {
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/maps"))) {
            for (String line; (line = reader.readLine()) != null; ) {
                if (line.contains(" r-x") && line.endsWith("/apex/com.android.art/lib64/libart.so")) {
                    return "mapped";
                }
            }
            return "absent";
        } catch (IOException | SecurityException unavailable) {
            return "unreadable";
        }
    }

    public static void main(String[] args) throws InterruptedException {
        System.out.println("OD16_ENTER");
        System.out.flush();
        if (args.length != 1 || args[0].length() != 32) throw new IllegalArgumentException();
        OriginProbe job = new OriginProbe(args[0]);
        Thread worker = new Thread(job, "OriginProbe");
        worker.start();
        worker.join(5000);
        if (worker.isAlive() || job.answer == null) throw new IllegalStateException();
        System.out.println("OD16_OK " + job.answer + " " + System.getProperty("java.vm.name")
                + " " + System.getProperty("os.arch") + " " + mapping());
        System.out.flush();
    }
}
