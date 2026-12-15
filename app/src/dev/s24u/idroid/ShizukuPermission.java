// SPDX-License-Identifier: GPL-3.0-or-later

package dev.s24u.idroid;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;

import rikka.shizuku.Shizuku;

/**
 * Manages Shizuku permission state for this app.
 * Shizuku requires the user to grant permission once per app through a
 * dialog (similar to runtime permissions). This class tracks that state
 * and triggers the request flow.
 */
final class ShizukuPermission {
    private ShizukuPermission() { }

    private static final String PREF = "shizuku_perm";
    private static final String KEY = "granted";

    /** Whether Shizuku permission has been granted to this app. */
    static boolean isGranted(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY, false);
    }

    /**
     * Request Shizuku permission. The callback is called with true if granted,
     * false otherwise. Must be called from an Activity context.
     */
    static void request(Activity activity, Runnable onGranted) {
        Shizuku.requestPermission(new Shizuku.OnRequestPermissionResultListener() {
            @Override
            public void onRequestPermissionResult(int requestCode, boolean granted) {
                if (granted) {
                    activity.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                            .edit().putBoolean(KEY, true).apply();
                    onGranted.run();
                }
            }
        });
    }
}
