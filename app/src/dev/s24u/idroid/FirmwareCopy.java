// SPDX-License-Identifier: GPL-3.0-or-later

package dev.s24u.idroid;

import android.content.Context;
import android.os.ParcelFileDescriptor;

import rikka.shizuku.Shizuku;

import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuService;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;

/**
 * Copies the iOS firmware from the original iDroid's data directory to this
 * app's data directory, so the fork can boot iOS without re-downloading ~11 GB.
 *
 * The original iDroid (dev.idroid.panel) stores firmware at
 * /data/data/dev.idroid.panel/files/. Android's app sandbox prevents this
 * fork from reading that directory directly.
 *
 * No-root strategies, tried in order:
 *
 * 1. Root (su) — direct copy with shell privileges.
 * 2. Shizuku + run-as — iDroid is a debuggable app (built with --debug-mode),
 *    so the shell user (uid 2000, via Shizuku) can use `run-as dev.idroid.panel`
 *    to access its /data/data/ directory. We export the firmware as a tar to
 *    /sdcard/, then extract it into our app's data directory.
 *
 * Shizuku must be installed and running (via wireless debugging pairing on
 * Android 11+). The user grants our app permission through Shizuku's dialog.
 */
final class FirmwareCopy {
    private FirmwareCopy() { }

    static final String SOURCE_DIR = "/data/data/dev.idroid.panel/files";
    static final String ORIGINAL_PKG = "dev.idroid.panel";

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

    /** Whether Shizuku is installed and its binder is alive. */
    static boolean hasShizuku() {
        return Shizuku.pingBinder();
    }

    /** Whether Shizuku is running as root (uid 0) rather than ADB shell (uid 2000). */
    static boolean shizukuIsRoot() {
        try {
            return Shizuku.getUid() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Check if the firmware source exists and is ready to copy.
     * Tries root first, then Shizuku + run-as.
     */
    static boolean sourceExists() {
        if (hasRoot()) {
            File src = new File(SOURCE_DIR);
            return src.exists() && new File(src, "root/sbin/launchd").exists();
        }
        if (hasShizuku()) {
            // Use run-as to check if the original iDroid's firmware exists
            try {
                IRemoteProcess p = shizukuProcess("run-as", ORIGINAL_PKG, "sh", "-c",
                        "ls -la root/sbin/launchd 2>/dev/null");
                return p != null && p.waitFor() == 0;
            } catch (Exception e) {
                return false;
            }
        }
        return false;
    }

    /**
     * Run a process via Shizuku with the given command.
     * Uses IShizukuService.newProcess (AIDL) since Shizuku.newProcess is private.
     */
    private static IRemoteProcess shizukuProcess(String... cmd) throws Exception {
        IShizukuService service = IShizukuService.Stub.asInterface(Shizuku.getBinder());
        return service.newProcess(cmd, null, "/");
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
     * Copy firmware using Shizuku + run-as (no root required).
     *
     * Two-step process:
     * 1. Export: run-as dev.idroid.panel tar cf /sdcard/s24u-fw.tar -C /data/data/dev.idroid.panel/files .
     * 2. Extract: our app reads /sdcard/s24u-fw.tar and extracts to getFilesDir()
     *
     * Returns true on success.
     */
    static boolean copyWithShizuku(Context c, ProgressListener listener) {
        File dst = c.getFilesDir();
        String tarPath = "/sdcard/s24u-idroid-firmware.tar";

        try {
            // Step 1: Export firmware from iDroid's data dir to /sdcard/ via run-as
            listener.onProgress(1, "Exporting firmware from iDroid...");

            // Remove old tar if it exists
            IRemoteProcess rm = shizukuProcess("run-as", ORIGINAL_PKG, "sh", "-c",
                    "rm -f " + tarPath);
            if (rm != null) rm.waitFor();

            // Create the tar as the iDroid app user (can access its own /data/data)
            // and write to /sdcard/ (world-writable)
            IRemoteProcess export = shizukuProcess("run-as", ORIGINAL_PKG, "sh", "-c",
                    "tar cf " + tarPath + " -C " + SOURCE_DIR + " .");
            int exportCode = (export != null) ? export.waitFor() : -1;

            if (exportCode != 0) {
                return false;
            }

            // Verify the tar exists and is non-empty
            File tarFile = new File(tarPath);
            if (!tarFile.exists() || tarFile.length() == 0) {
                return false;
            }

            listener.onProgress(50, "Extracting firmware...");

            // Step 2: Extract the tar into our app's data directory
            // Our app can read /sdcard/ and write to its own getFilesDir()
            Process extract = new ProcessBuilder("tar", "xf", tarPath, "-C", dst.getAbsolutePath())
                    .redirectErrorStream(true).start();
            int extractCode = extract.waitFor();
            if (extractCode != 0) {
                return false;
            }

            // Clean up the tar
            new File(tarPath).delete();

            // Verify the firmware was extracted
            if (!new File(dst, "root/sbin/launchd").exists()) {
                return false;
            }

            listener.onProgress(100, "done");
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Copy firmware using whatever method is available:
     * root first, then Shizuku.
     */
    static boolean copy(Context c, ProgressListener listener) {
        if (hasRoot()) {
            listener.onProgress(50, "Copying with root...");
            return copyWithRoot(c);
        }
        if (hasShizuku()) {
            return copyWithShizuku(c, listener);
        }
        return false;
    }

    /** Progress callback for firmware copy operations. */
    interface ProgressListener {
        void onProgress(int percent, String message);
    }
}
