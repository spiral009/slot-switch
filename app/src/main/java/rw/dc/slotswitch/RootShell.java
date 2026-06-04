/*
 * SPDX-License-Identifier: MIT
 * Part of Slot Switch — https://github.com/spiral009/slot-switch
 */
package rw.dc.slotswitch;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Tiny, dependency-free root shell. Every command is handed to {@code su -c}.
 *
 * <p>Deliberately avoids libsu and friends: this app issues only a handful of
 * short, synchronous {@code service call} commands, so a long-lived shell would
 * be overkill. Keeping it dependency-free also means the project builds against
 * nothing but the platform SDK.</p>
 */
final class RootShell {

    private RootShell() {}

    /** Outcome of a single root command. */
    static final class Result {
        final int code;
        final String out;
        final String err;

        Result(int code, String out, String err) {
            this.code = code;
            this.out = out;
            this.err = err;
        }

        boolean ok() {
            return code == 0;
        }
    }

    /** True iff a {@code su} binary exists and actually grants uid 0. */
    static boolean isRootAvailable() {
        try {
            Result r = run("id -u");
            return r.ok() && "0".equals(r.out.trim());
        } catch (Exception e) {
            return false;
        }
    }

    /** Run one command as root, capturing stdout and stderr separately. */
    static Result run(String command) throws Exception {
        Process p = new ProcessBuilder("su", "-c", command).start();
        // Drain stderr on a side thread so a chatty su prompt can't deadlock us.
        final StringBuilder errBuf = new StringBuilder();
        Thread errPump = new Thread(() -> drainInto(p.getErrorStream(), errBuf));
        errPump.start();

        StringBuilder outBuf = new StringBuilder();
        drainInto(p.getInputStream(), outBuf);

        int code = p.waitFor();
        errPump.join();
        return new Result(code, outBuf.toString(), errBuf.toString());
    }

    private static void drainInto(InputStream is, StringBuilder sink) {
        try (BufferedReader br =
                     new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            boolean first = true;
            while ((line = br.readLine()) != null) {
                if (!first) sink.append('\n');
                sink.append(line);
                first = false;
            }
        } catch (Exception ignored) {
            // A closed stream just means "no more output".
        }
    }
}
