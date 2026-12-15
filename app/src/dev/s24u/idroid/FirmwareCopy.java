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
 * fork from reading that directory without root.
 *
 * Only the root-based copy is implemented here. If the device has root (su
 * is present and works), the firmware is copied directly. Otherwise the user
 * can use the "Import from storage" option in the setup screen to point at
 * a firmware directory they have already placed in shared storage.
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
     * Check if the firmware source exists and is ready to copy.
     */
    static boolean sourceExists() {
        if (hasRoot()) {
            File src = new File(SOURCE_DIR);
            return src.exists() && new File(src, "root/sbin/launchd").exists();
        }
        return false;
    }

    /**
     * Copy firmware using root: direct cp from source to our files dir.
     */
    static boolean copyWithRoot(Context c) {
        File src = new File(SOURCE_DIR);
        File dst = c.getFilesDir();
        if (!src.exists() || !new File(src, "root/sbin/launchd").exists()) return false;

        try {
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
     * Copy firmware using whatever method is available:
     * root only.
     */
    static boolean copy(Context c) {
        if (hasRoot()) {
            return copyWithRoot(c);
        }
        return false;
    }
}
