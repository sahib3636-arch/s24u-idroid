// SPDX-License-Identifier: GPL-3.0-or-later

package dev.s24u.idroid;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;

/**
 * Copies the iOS firmware from the original iDroid's data directory to this
 * app's data directory, so the fork can boot iOS without re-downloading ~11 GB.
 *
 * The original iDroid (dev.idroid.panel) stores firmware at
 * /data/data/dev.idroid.panel/files/. Android's app sandbox prevents this
 * fork from reading that directory, so we need elevated access.
 *
 * Two automatic strategies:
 *
 * 1. Root — if su is available, run:
 *      su -c "cp -a /data/data/dev.idroid.panel/files/. /data/data/dev.s24u.idroid/files/"
 *
 * 2. adb run-as — if adb is connected and the original iDroid is debuggable,
 *    run via: adb shell run-as dev.idroid.panel ... (but this requires shell
 *    access, which isn't available from the app itself without root).
 *
 * If neither is available, the user can manually copy the firmware directory
 * to /sdcard/idroid/ using a file manager with root access. FirmwareLocator
 * already checks that path and will find it automatically.
 */
final class FirmwareCopy {
    private FirmwareCopy() { }

    static final String SOURCE_DIR = "/data/data/dev.idroid.panel/files";

    /** Whether the device has root (su is present and works). */
    static boolean hasRoot() {
        try {
            Process p = new ProcessBuilder("su", "-c", "id -u").redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String out = r.readLine();
            int code = p.waitFor();
            return code == 0 && "0".equals(out == null ? null : out.trim());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Copy firmware from the original iDroid using root.
     * Copies the entire contents of SOURCE_DIR into this app's files dir.
     * Returns true on success.
     */
    static boolean copyWithRoot(Context c) {
        File src = new File(SOURCE_DIR);
        File dst = c.getFilesDir();
        if (!src.exists() || !new File(src, "root/sbin/launchd").exists()) return false;

        try {
            // Copy everything from source to destination, preserving attributes
            Process p = new ProcessBuilder("su", "-c",
                    "cp -a '" + SOURCE_DIR + "/.' '" + dst.getAbsolutePath() + "/'")
                    .redirectErrorStream(true).start();
            int code = p.waitFor();
            return code == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Check if the firmware source exists and is ready to copy.
     */
    static boolean sourceExists() {
        File src = new File(SOURCE_DIR);
        return src.exists() && new File(src, "root/sbin/launchd").exists();
    }
}
