// SPDX-License-Identifier: GPL-3.0-or-later

package dev.s24u.idroid;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

/** Keeps the Inferno emulator process alive in the background (foreground service + wake lock). */
public class InfernoService extends Service {
    static volatile Process proc;
    static volatile String status = "Stopped";
    static File logFile;
    private PowerManager.WakeLock wl;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        instance = this;
        String action = intent == null ? null : intent.getAction();
        if ("stop".equals(action)) {
            stopVm();
            stopSelf();
            return START_NOT_STICKY;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("inferno", "iOS Emulator",
            NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0,
            new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "inferno")
            .setContentTitle("iOS is running")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(open)
            .setOngoing(true)
            .build();
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        if (proc == null) {
            new Thread(this::launch, "inferno-launch").start();
        }
        return START_NOT_STICKY;
    }

    private void launch() {
        try {
            File vm = Inferno.find(this);
            if (vm == null) throw new Exception("No Inferno disk set imported");

            File qemuData = Inferno.ensureQemuData(this);
            String splashErr = Inferno.ensureSplash(this);
            if (splashErr != null) {
                log("Warning: " + splashErr);
            }

            String entryJson = new String(
                java.nio.file.Files.readAllBytes(vm.toPath().resolve("entry.json")),
                java.nio.charset.StandardCharsets.UTF_8);

            File engine = Inferno.engine(this);
            File mon = new File(getFilesDir(), "inferno.monitor.sock");
            if (mon.exists()) mon.delete();

            List<String> args = Inferno.command(
                engine.getAbsolutePath(),
                qemuData.getAbsolutePath(),
                vm, entryJson,
                4, 3, 512, false,
                mon.getAbsolutePath(),
                Inferno.engineTakesTicket(qemuData));

            logFile = new File(getFilesDir(), "inferno.log");
            ProcessBuilder pb = new ProcessBuilder(args)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile));
            pb.environment().put("LD_LIBRARY_PATH",
                getApplicationInfo().nativeLibraryDir);
            pb.environment().put("TMPDIR", getCacheDir().getAbsolutePath());
            pb.directory(vm);

            wl = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "inferno:vm");
            wl.acquire();

            log("$ " + String.join(" ", args));
            status = "Booting… (first boot takes a while; screen appears when iOS draws)";
            proc = pb.start();
            int rc = proc.waitFor();
            status = "Emulator exited (code " + rc + ") — see log";
        } catch (Exception e) {
            status = "Start failed: " + e.getMessage();
            log("Error: " + e.getMessage());
        } finally {
            proc = null;
            if (wl != null && wl.isHeld()) wl.release();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    static void stopVm() {
        Process p = proc;
        if (p != null) {
            p.destroy();
            status = "Stopping…";
        }
    }

    private static volatile InfernoService instance;

    static void log(String s) {
        try {
            File lf = logFile;
            if (lf == null) {
                InfernoService inst = instance;
                if (inst == null) return;
                lf = new File(inst.getFilesDir(), "inferno.log");
            }
            try (OutputStream os = new FileOutputStream(lf, true)) {
                os.write((s + "\n").getBytes());
            }
        } catch (Exception ignored) { }
    }

    @Override public void onDestroy() {
        stopVm();
        super.onDestroy();
    }
}
