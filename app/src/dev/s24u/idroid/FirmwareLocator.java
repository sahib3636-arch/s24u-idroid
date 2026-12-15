// SPDX-License-Identifier: GPL-3.0-or-later

package dev.s24u.idroid;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Locates an existing firmware installation so this fork can reuse it
 * instead of downloading iOS again (~11 GB).
 *
 * Supports two firmware formats:
 * - iDroid native: directory with root/sbin/launchd
 * - Inferno (QEMU-based iOS 14): directory with entry.json under files/inferno/
 *
 * The original iDroid (package dev.idroid.panel) stores its firmware in
 * /data/data/dev.idroid.panel/files/. Android's app sandbox prevents another
 * app from reading that directory without root, so we try multiple strategies:
 *
 * 1. Our own getFilesDir() — if the user already copied/linked firmware here.
 * 2. External shared storage (/sdcard/Android/data/dev.idroid.panel/files/,
 *    /sdcard/idroid/, /sdcard/iDroid/, /storage/...).
 * 3. The original iDroid's data dir directly (works only if rooted or if the
 *    app is debuggable and run via adb run-as; silently skipped otherwise).
 * 4. A user-configured path stored in SharedPreferences.
 */
final class FirmwareLocator {
    private static final String TAG = "S24U-FirmwareLocator";
    private static final String PREF = "firmware_path";

    private FirmwareLocator() { }

    /** The original iDroid's package name and data directory. */
    static final String ORIGINAL_PKG = "dev.idroid.panel";
    static final String ORIGINAL_DATA_DIR = "/data/data/" + ORIGINAL_PKG + "/files";

    /** Marker file that indicates a firmware root is complete. */
    private static boolean isFirmwareRoot(File dir) {
        return new File(dir, "root/sbin/launchd").exists();
    }

    /** Whether a directory is an Inferno disk set (has entry.json). */
    private static boolean isInfernoSet(File dir) {
        return new File(dir, "entry.json").isFile() && new File(dir, "root").length() > 0;
    }

    /** All candidate directories to check, in priority order. */
    private static List<File> candidates(Context c) {
        List<File> list = new ArrayList<>();

        // 1. Our own files dir (in case firmware was copied here)
        list.add(c.getFilesDir());

        // 2. External storage paths where the user might have moved the firmware
        File ext = c.getExternalFilesDir(null);
        if (ext != null) {
            list.add(ext);
            // sibling: /sdcard/Android/data/dev.idroid.panel/files
            list.add(new File(ext.getParentFile(), ORIGINAL_PKG + "/files"));
        }
        // Common user-friendly paths on external storage
        list.add(new File("/sdcard/idroid"));
        list.add(new File("/sdcard/iDroid"));
        list.add(new File("/sdcard/Android/data/" + ORIGINAL_PKG + "/files"));
        list.add(new File("/storage/emulated/0/idroid"));
        list.add(new File("/storage/emulated/0/iDroid"));

        // 3. The original iDroid's data directory (works if rooted or debuggable)
        list.add(new File(ORIGINAL_DATA_DIR));

        // 4. User-configured path
        String configured = c.getSharedPreferences("panel", Context.MODE_PRIVATE)
                .getString(PREF, null);
        if (configured != null && !configured.isEmpty()) {
            list.add(new File(configured));
        }

        return list;
    }

    /**
     * Find the first existing firmware installation across all candidate paths.
     * Returns the directory containing root/sbin/launchd, or null if none found.
     */
    static File find(Context c) {
        for (File dir : candidates(c)) {
            if (isFirmwareRoot(dir)) {
                return dir;
            }
        }
        return null;
    }

    /**
     * Whether Inferno firmware has been imported (files/inferno/ contains entry.json).
     * Checks the app's own files dir first, then user-configured paths.
     */
    static boolean infernoFound(Context c) {
        // Check app's own inferno directory
        File infernoDir = new File(c.getFilesDir(), "inferno");
        File[] dirs = infernoDir.listFiles();
        if (dirs != null) {
            for (File d : dirs) {
                if (isInfernoSet(d)) return true;
            }
        }
        // Check user-configured path's inferno subdirectory
        String configured = getConfiguredPath(c);
        if (configured != null && !configured.isEmpty()) {
            File ci = new File(configured, "inferno");
            File[] cdirs = ci.listFiles();
            if (cdirs != null) {
                for (File d : cdirs) {
                    if (isInfernoSet(d)) return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns the firmware home directory: the found firmware directory if one
     * exists, otherwise the app's own files directory (for a fresh download).
     */
    static File resolve(Context c) {
        File found = find(c);
        return found != null ? found : c.getFilesDir();
    }

    /** Whether any existing firmware installation was found. */
    static boolean found(Context c) {
        return find(c) != null;
    }

    /** Set a user-configured firmware path. */
    static void setConfiguredPath(Context c, String path) {
        c.getSharedPreferences("panel", Context.MODE_PRIVATE)
                .edit().putString(PREF, path).apply();
    }

    /** Get the user-configured firmware path, or null. */
    static String getConfiguredPath(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE)
                .getString(PREF, null);
    }
}
