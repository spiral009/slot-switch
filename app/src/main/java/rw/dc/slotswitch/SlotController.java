/*
 * SPDX-License-Identifier: MIT
 * Part of Slot Switch — https://github.com/spiral009/slot-switch
 */
package rw.dc.slotswitch;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Drives Android A/B boot-slot selection from a running system, root only.
 *
 * <p><b>Why this exists.</b> The classic approach is to shell out to a
 * {@code bootctl} binary, which in turn loads the <i>HIDL</i>
 * {@code android.hardware.boot@1.0} module. Modern devices (Android 13+, e.g.
 * Snapdragon 8 Elite) ship only the <i>AIDL</i> HAL
 * {@code android.hardware.boot.IBootControl}, so the HIDL lookup fails with
 * "Error getting bootctrl v1.0 module" and the old apps break.</p>
 *
 * <p>This controller instead talks to whatever the device actually exposes:
 * it prefers the AIDL service via {@code service call}, and falls back to a
 * {@code bootctl} binary if one happens to be installed (older devices).
 * Either way it <b>verifies the switch stuck</b> by reading the active slot
 * back before reporting success.</p>
 */
final class SlotController {

    /** Fully-qualified AIDL service name registered with servicemanager. */
    static final String AIDL = "android.hardware.boot.IBootControl/default";

    // Verified AIDL IBootControl transaction codes. FIRST_CALL_TRANSACTION is 1
    // and codes follow the .aidl declaration order:
    //   1 getActiveBootSlot   2 getCurrentSlot      3 getNumberSlots
    //   4 getSnapshotMergeStatus                    5 getSuffix(int)
    //   6 isSlotBootable(int) 7 isSlotMarkedSuccessful(int)
    //   8 markBootSuccessful  9 setActiveBootSlot(int)  10 setSlotAsUnbootable(int)
    // Caveat that bites people: code 5 is getSuffix, NOT isSlotBootable.
    private static final int TX_GET_ACTIVE   = 1;
    private static final int TX_GET_CURRENT  = 2;
    private static final int TX_GET_NSLOTS   = 3;
    private static final int TX_IS_BOOTABLE  = 6;
    private static final int TX_IS_SUCCESS   = 7;
    private static final int TX_MARK_SUCCESS = 8;
    private static final int TX_SET_ACTIVE   = 9;

    enum Backend { AIDL, BOOTCTL, NONE }

    /** Immutable snapshot of slot state for the UI to render. */
    static final class Status {
        final Backend backend;
        final int numSlots;
        final int currentSlot;          // the slot we're running on right now
        final int activeSlot;           // the slot that will boot next
        final boolean[] bootable;       // indexed by slot
        final boolean[] successful;     // indexed by slot

        Status(Backend backend, int numSlots, int currentSlot, int activeSlot,
               boolean[] bootable, boolean[] successful) {
            this.backend = backend;
            this.numSlots = numSlots;
            this.currentSlot = currentSlot;
            this.activeSlot = activeSlot;
            this.bootable = bootable;
            this.successful = successful;
        }

        boolean valid() {
            return backend != Backend.NONE && numSlots >= 2
                    && currentSlot >= 0 && activeSlot >= 0;
        }
    }

    /** Thrown for any failure we want to surface to the user verbatim. */
    static final class SlotException extends Exception {
        SlotException(String message) { super(message); }
    }

    /** @return "_a", "_b", … for a slot index. */
    static String suffix(int slot) {
        return "_" + (char) ('a' + slot);
    }

    /** Human label, e.g. {@code "Slot A"}. */
    static String name(int slot) {
        return "Slot " + (char) ('A' + slot);
    }

    // ---- public API ---------------------------------------------------------

    /** Read full slot state, auto-detecting the backend. */
    static Status readStatus() throws Exception {
        Backend backend = detectBackend();
        if (backend == Backend.NONE) {
            return new Status(Backend.NONE, 0, -1, -1, new boolean[0], new boolean[0]);
        }
        int n = Math.max(2, getNumberSlots(backend));
        int cur = getCurrentSlot(backend);
        int act = getActiveSlot(backend);
        boolean[] bootable = new boolean[n];
        boolean[] success = new boolean[n];
        for (int i = 0; i < n; i++) {
            bootable[i] = isBootable(backend, i);
            success[i] = isSuccessful(backend, i);
        }
        return new Status(backend, n, cur, act, bootable, success);
    }

    /**
     * Set the slot that will boot next, then verify it took effect.
     *
     * @throws SlotException if the HAL rejects the call or the active slot
     *                       does not actually change.
     */
    static void setActiveSlot(Backend backend, int slot) throws Exception {
        if (backend == Backend.AIDL) {
            String out = sc(TX_SET_ACTIVE, slot);
            if (!Parcel.voidOk(out)) {
                throw new SlotException("setActiveBootSlot returned an exception from the HAL.");
            }
        } else if (backend == Backend.BOOTCTL) {
            RootShell.Result r = RootShell.run("bootctl set-active-boot-slot " + slot);
            if (!r.ok()) {
                throw new SlotException(
                        "bootctl set-active-boot-slot failed: " + firstLine(r.err + " " + r.out));
            }
        } else {
            throw new SlotException("No usable boot_control backend.");
        }

        if (getActiveSlot(backend) != slot) {
            throw new SlotException(
                    "The HAL accepted the call but the active slot did not change.");
        }
    }

    /** Best-effort: mark the current slot successful (tidies the retry counter). */
    static void markCurrentSuccessful(Backend backend) {
        try {
            if (backend == Backend.AIDL) {
                sc(TX_MARK_SUCCESS, NO_ARG);
            } else if (backend == Backend.BOOTCTL) {
                RootShell.run("bootctl mark-boot-successful");
            }
        } catch (Exception ignored) {
            // Purely cosmetic; the framework re-marks on a good boot anyway.
        }
    }

    /** Reboot now. Tries the graceful path, falls back to a hard reboot. */
    static void reboot() throws Exception {
        RootShell.run("svc power reboot || reboot");
    }

    // ---- backend detection & typed calls ------------------------------------

    private static Backend detectBackend() {
        try {
            // AIDL: a successful getCurrentSlot returns a small non-negative int.
            int cur = Parcel.intValue(sc(TX_GET_CURRENT, NO_ARG));
            if (cur >= 0) return Backend.AIDL;
        } catch (Exception ignored) { }
        try {
            RootShell.Result r = RootShell.run("bootctl get-current-slot");
            if (r.ok() && r.out.trim().matches("\\d+")) return Backend.BOOTCTL;
        } catch (Exception ignored) { }
        return Backend.NONE;
    }

    private static int getNumberSlots(Backend b) throws Exception {
        return (b == Backend.AIDL)
                ? Parcel.intValue(sc(TX_GET_NSLOTS, NO_ARG))
                : bootctlInt("get-number-slots");
    }

    private static int getCurrentSlot(Backend b) throws Exception {
        return (b == Backend.AIDL)
                ? Parcel.intValue(sc(TX_GET_CURRENT, NO_ARG))
                : bootctlInt("get-current-slot");
    }

    private static int getActiveSlot(Backend b) throws Exception {
        if (b == Backend.AIDL) return Parcel.intValue(sc(TX_GET_ACTIVE, NO_ARG));
        // Legacy bootctl has no "get-active"; the current slot is the best proxy
        // a running system can offer, and after a set+reboot they converge.
        return bootctlInt("get-current-slot");
    }

    private static boolean isBootable(Backend b, int slot) throws Exception {
        return (b == Backend.AIDL)
                ? Parcel.intValue(sc(TX_IS_BOOTABLE, slot)) == 1
                : bootctlBool("is-slot-bootable " + slot);
    }

    private static boolean isSuccessful(Backend b, int slot) throws Exception {
        return (b == Backend.AIDL)
                ? Parcel.intValue(sc(TX_IS_SUCCESS, slot)) == 1
                : bootctlBool("is-slot-marked-successful " + slot);
    }

    // ---- low-level helpers --------------------------------------------------

    private static final int NO_ARG = Integer.MIN_VALUE;

    /** Issue one AIDL transaction via {@code service call} and return raw output. */
    private static String sc(int code, int intArg) throws Exception {
        String cmd = "service call " + AIDL + " " + code
                + (intArg == NO_ARG ? "" : " i32 " + intArg);
        return RootShell.run(cmd).out;
    }

    private static int bootctlInt(String sub) throws Exception {
        RootShell.Result r = RootShell.run("bootctl " + sub);
        String s = r.out.trim();
        return s.matches("\\d+") ? Integer.parseInt(s) : -1;
    }

    /** bootctl predicates exit 0 for true, non-zero for false. */
    private static boolean bootctlBool(String sub) throws Exception {
        return RootShell.run("bootctl " + sub).ok();
    }

    private static String firstLine(String s) {
        String t = s == null ? "" : s.trim();
        int nl = t.indexOf('\n');
        return (nl < 0 ? t : t.substring(0, nl)).trim();
    }

    /**
     * Parses {@code service call} Parcel dumps.
     *
     * <p>A returning method replies as {@code [int32 exceptionCode][int32 value]};
     * a void method replies with the exception code only. {@code service call}
     * prints each 32-bit word as 8 hex digits inside {@code Parcel( … )}.</p>
     */
    private static final class Parcel {
        private static final Pattern WORD = Pattern.compile("[0-9a-fA-F]{8}");

        static int[] words(String parcelDump) {
            if (parcelDump == null) return new int[0];
            int start = parcelDump.indexOf("Parcel(");
            String region = start >= 0 ? parcelDump.substring(start) : parcelDump;
            Matcher m = WORD.matcher(region);
            // At most a handful of words for these calls.
            int[] buf = new int[16];
            int n = 0;
            while (m.find() && n < buf.length) {
                buf[n++] = (int) Long.parseLong(m.group(), 16);
            }
            int[] out = new int[n];
            System.arraycopy(buf, 0, out, 0, n);
            return out;
        }

        /** Value of an int/bool-returning call, or -1 if it carried an exception. */
        static int intValue(String parcelDump) {
            int[] w = words(parcelDump);
            if (w.length >= 2 && w[0] == 0) return w[1];
            return -1;
        }

        /** True if a void call completed with no binder exception. */
        static boolean voidOk(String parcelDump) {
            int[] w = words(parcelDump);
            return w.length >= 1 && w[0] == 0;
        }
    }

    private SlotController() {}
}
