// SPDX-License-Identifier: GPL-3.0-or-later

package dev.s24u.idroid;

import android.content.Context;
import android.os.Build;

import com.github.luben.zstd.ZstdInputStream;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Port of iVM's Inferno engine wrapper to Java.
 *
 * The Inferno engine (libinferno.so) is a QEMU-based iOS 14 emulator that boots
 * from a disk set: a folder containing entry.json, kernelcache, devicetree.im4p,
 * trustcache, root, and NVMe namespace files.
 *
 * The disk set is distributed as .tar.zst (sparse tar compressed with zstd).
 * This class handles importing, locating, and building the launch command.
 */
final class Inferno {
    private Inferno() { }

    static final String ENGINE = "libinferno.so";
    static final String ZSTD_LIB = "libzstd.so";

    /** Namespaces: name, nsid, nstype, device type. */
    static final class Ns {
        final String name; final int nsid; final int nstype; final String dev;
        Ns(String name, int nsid, int nstype, String dev) {
            this.name = name; this.nsid = nsid; this.nstype = nstype; this.dev = dev;
        }
    }

    static final List<Ns> NAMESPACES = java.util.Arrays.asList(
        new Ns("root", 1, 1, "nvme-ns"),
        new Ns("firmware", 2, 2, "nvme-ns"),
        new Ns("syscfg", 3, 3, "nvme-ns"),
        new Ns("ctrl_bits", 4, 4, "nvme-ns"),
        new Ns("nvram", 5, 5, "apple-nvram"),
        new Ns("effaceable", 6, 6, "nvme-ns"),
        new Ns("panic_log", 7, 8, "nvme-ns")
    );

    /** Required files in a disk set. */
    static final String[] REQUIRED = {"kernelcache", "devicetree.im4p", "trustcache", "root", "nvram"};

    /** Path compiled into libinferno.so for the boot splash. */
    static final String SPLASH_PATH = "/data/user/0/dev.s24u.idroid/files/engine-share/boot-splash.png";

    static File root(Context c) {
        return new File(c.getFilesDir(), "inferno");
    }

    private static File staging(Context c) {
        return new File(c.getFilesDir(), "inferno.import");
    }

    static boolean supported() {
        return Build.VERSION.SDK_INT >= 34;
    }

    static File engine(Context c) {
        return new File(c.getApplicationInfo().nativeLibraryDir, ENGINE);
    }

    /** The imported VM folder, or null. */
    static File find(Context c) {
        File rootDir = root(c);
        File[] dirs = rootDir.listFiles();
        if (dirs == null) return null;
        java.util.Arrays.sort(dirs);
        for (File d : dirs) {
            if (new File(d, "entry.json").isFile() && new File(d, "root").length() > 0) {
                return d;
            }
        }
        return null;
    }

    static boolean ready(Context c) {
        return find(c) != null;
    }

    static String describe(File vm) {
        try {
            JSONObject e = new JSONObject(new String(
                java.nio.file.Files.readAllBytes(vm.toPath().resolve("entry.json")),
                java.nio.charset.StandardCharsets.UTF_8));
            return e.optString("deviceName", "iPhone") + " · iOS " + e.optString("ios", "?");
        } catch (Exception ex) {
            return "iPhone";
        }
    }

    /** Decode a .tar.zst / .tar.gz / .tar stream. */
    static InputStream decoder(String kind, InputStream raw) throws java.io.IOException {
        BufferedInputStream b = new BufferedInputStream(raw, 1 << 20);
        switch (kind) {
            case "zst": return new ZstdInputStream(b);
            case "gz":  return new java.util.zip.GZIPInputStream(b, 1 << 18);
            default:    return b;
        }
    }

    /** Sniff the container type from the file name. */
    static String sniffKind(String name) {
        String lower = name.toLowerCase();
        if (lower.endsWith(".tar.zst")) return "zst";
        if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) return "gz";
        if (lower.endsWith(".tar")) return "tar";
        return "tar";
    }

    /** Whether the archive looks like an Inferno disk set (first entry is a dir with '/'). */
    static boolean isInfernoArchive(Context c, InputStream decoded) {
        try {
            String first = SparseTar.firstName(decoded);
            if (first == null) return false;
            String n = first.replaceFirst("^\\./", "");
            int slash = n.indexOf('/');
            return slash > 0 && !n.startsWith("./");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Import a .tar.zst / .tar.gz / .tar archive into files/inferno.
     * Returns true on success.
     */
    static boolean importArchive(Context c, InputStream raw, String kind,
                                 java.util.function.Consumer<String> log) {
        File st = staging(c);
        try {
            deleteRecursively(st);
            st.mkdirs();
            log.accept("[Inferno] Importing disk set (" + kind + ")");

            InputStream decoded = decoder(kind, raw);
            SparseTar.Result res = SparseTar.extract(decoded, st,
                new SparseTar.Listener() {
                    @Override
                    public void member(String name, long realSize) {
                        if (realSize > (64L << 20)) {
                            log.accept("[Inferno] … " + name.substring(name.lastIndexOf('/') + 1)
                                + " (" + (realSize >> 20) + " MB, sparse)");
                        }
                    }
                    @Override
                    public void progress(long bytes) { }
                });

            File[] kids = st.listFiles();
            File vm = null;
            if (kids != null) {
                for (File k : kids) {
                    if (new File(k, "entry.json").isFile()) { vm = k; break; }
                }
            }
            if (vm == null) {
                deleteRecursively(st);
                log.accept("[Inferno] No entry.json found — not an Inferno disk set");
                return false;
            }

            for (String req : REQUIRED) {
                if (!new File(vm, req).exists()) {
                    deleteRecursively(st);
                    log.accept("[Inferno] Incomplete disk set (missing: " + req + ")");
                    return false;
                }
            }
            if (new File(vm, "root").length() < (1L << 30)) {
                deleteRecursively(st);
                log.accept("[Inferno] Disk too small — download incomplete");
                return false;
            }

            // Swap in
            File old = new File(c.getFilesDir(), "inferno.old");
            deleteRecursively(old);
            File cur = root(c);
            if (cur.exists() && !cur.renameTo(old)) deleteRecursively(cur);
            if (!st.renameTo(cur)) {
                deleteRecursively(st);
                log.accept("[Inferno] Could not move disk set into place");
                return false;
            }
            deleteRecursively(old);
            log.accept("[Inferno] Disk set imported: " + res.files + " files, "
                + (res.stored >> 20) + " MB");
            return true;
        } catch (Exception e) {
            deleteRecursively(st);
            log.accept("[Inferno] Import failed: " + e.getMessage());
            return false;
        }
    }

    /** Build the engine launch command. */
    static List<String> command(String enginePath, String qemuData, File vm, String entryJson,
                                int cpus, int ramGb, int tbMb, boolean smallPanel,
                                String monSock, boolean ticketProp) throws Exception {
        JSONObject e = new JSONObject(entryJson);
        String v = vm.getAbsolutePath() + "/";
        boolean sepsim = e.optBoolean("usesSEPSim", false);

        String machine = e.getString("machine") + ",trustcache=" + v + "trustcache,kaslr-off=true";
        if (smallPanel) machine += ",disp-width=640,disp-height=1136";
        if (ticketProp && (!sepsim || new File(vm, "root_ticket.der").isFile())) {
            machine += ",ticket=" + v + "root_ticket.der";
        }
        if (!sepsim) {
            machine += ",sep-fw=" + v + "sep-firmware.img4,sep-rom=" + v + e.getString("sepROM");
        }

        List<String> a = new ArrayList<>();
        a.add(enginePath);
        a.add("-L"); a.add(qemuData);
        a.add("-M"); a.add(machine);
        a.add("-kernel"); a.add(v + "kernelcache");
        a.add("-dtb"); a.add(v + "devicetree.im4p");
        a.add("-append"); a.add(e.getString("bootArgs"));
        a.add("-smp"); a.add(String.valueOf(cpus + (sepsim ? 0 : 1)));
        a.add("-m"); a.add(Math.max(2, Math.min(4, ramGb)) + "G");
        a.add("-accel"); a.add("tcg,thread=multi,tb-size=" + tbMb);
        a.add("-serial"); a.add("stdio");
        a.add("-monitor"); a.add("unix:" + monSock + ",server=on,wait=off");
        a.add("-vnc"); a.add("127.0.0.1:0");

        if (!sepsim) {
            a.add("-drive"); a.add("file=" + v + "sep_nvram,if=pflash,format=raw");
            a.add("-drive"); a.add("file=" + v + "sep_ssc,if=pflash,format=raw");
        }

        for (Ns ns : NAMESPACES) {
            a.add("-drive"); a.add("file=" + v + ns.name + ",format=raw,if=none,id=" + ns.name);
            a.add("-device"); a.add(ns.dev + ",drive=" + ns.name + ",bus=nvme-bus.0,nsid=" + ns.nsid
                + ",nstype=" + ns.nstype
                + (ns.name.equals("nvram") || ns.name.equals("firmware") ? ",id=" + ns.name : "")
                + ",logical_block_size=4096,physical_block_size=4096");
        }
        return a;
    }

    /** Copy bundled QEMU data (keymaps) out of assets once per app version. */
    static File ensureQemuData(Context c) throws java.io.IOException {
        File dst = new File(c.getFilesDir(), "inferno-qemu-data");
        File stamp = new File(dst, ".v1");
        if (stamp.exists()) return dst;
        deleteRecursively(dst);
        copyAssets(c, "qemu-data", dst);
        stamp.getParentFile().mkdirs();
        java.io.PrintWriter pw = new java.io.PrintWriter(stamp);
        pw.print("ok");
        pw.close();
        return dst;
    }

    /** Write the boot splash where the engine expects it. */
    static String ensureSplash(Context c) {
        File dst = new File(c.getFilesDir(), "engine-share/boot-splash.png");
        try {
        dst.getParentFile().mkdirs();
        try (InputStream in = c.getAssets().open("engine/boot-splash.png");
             OutputStream out = new java.io.FileOutputStream(dst)) {
            copy(in, out);
        }
        } catch (Exception e) {
            return "could not write boot splash: " + e.getMessage();
        }
        File want = new File(SPLASH_PATH);
        if (want.canRead() && want.length() == dst.length()) return null;
        return "engine expects boot splash at " + SPLASH_PATH + " but app files are at "
             + c.getFilesDir().getPath();
    }

    /** Pre-flight: exec the engine with --version to verify it links. */
    static String preflight(File engine, String libDir, String tmp) {
        try {
            ProcessBuilder pb = new ProcessBuilder(engine.getPath(), "--version");
            pb.redirectErrorStream(true);
            pb.environment().put("LD_LIBRARY_PATH", libDir);
            pb.environment().put("TMPDIR", tmp);
            Process p = pb.start();

            StringBuilder out = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null && out.length() < 4000) {
                        out.append(line).append('\n');
                    }
                } catch (Exception ignored) { }
            });
            reader.start();
            boolean done = p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
            if (!done) p.destroyForcibly();
            reader.join(1000);
            int rc = done ? p.exitValue() : -1;
            if (done && rc == 0 && out.toString().contains("QEMU emulator version")) return null;
            return "engine self-test failed rc=" + rc;
        } catch (Exception e) {
            return "engine self-test could not start: " + e.getMessage();
        }
    }

    /** Whether the engine takes the AP ticket as a file property. */
    static boolean engineTakesTicket(File qemuData) {
        try {
            JSONObject e = new JSONObject(new String(
                java.nio.file.Files.readAllBytes(new File(qemuData, "engine.json").toPath()),
                java.nio.charset.StandardCharsets.UTF_8));
            return e.optBoolean("ticket", true);
        } catch (Exception ex) {
            return true;
        }
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursively(k);
        }
        f.delete();
    }

    private static void copy(InputStream in, OutputStream out) throws java.io.IOException {
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
    }

    private static void copyAssets(Context c, String path, File dst) throws java.io.IOException {
        String[] kids = c.getAssets().list(path);
        if (kids == null || kids.length == 0) {
            dst.getParentFile().mkdirs();
            try (InputStream in = c.getAssets().open(path);
                 OutputStream out = new java.io.FileOutputStream(dst)) {
                copy(in, out);
            }
            return;
        }
        dst.mkdirs();
        for (String k : kids) {
            copyAssets(c, path + "/" + k, new File(dst, k));
        }
    }
}
