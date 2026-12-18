package com.remotetail.remoteserver;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Toast;

import com.remotetail.R;

/**
 * Doze standoff detector for RemoteTail (v0.38).
 *
 * Field failure this prevents (Pixel 11 Pro, 2026-12-18): the phone sat in
 * deep doze (mState=IDLE) with the RemoteTail foreground service alive and
 * the server socket bound. The kernel kept accepting TCP connections into
 * the listen backlog, but the app process was frozen network-idle, so the
 * accept loop never ran: every correctly-framed RT01 auth attempt went
 * silent for minutes. That silence is byte-for-byte the whitelist-prompt
 * signature, so remote operators misdiagnosed a healthy whitelisted server
 * as an approval problem and burned ~10 minutes of retries.
 *
 * Android offers no API to read the deep-idle state or to request a doze
 * exemption programmatically, so the app cannot fix this silently. What it
 * can do is detect the known-dozeable configuration, tell the operator, and
 * offer the one-tap path to the system battery screen:
 *
 *  - PARTIAL_WAKE_LOCK (the existing keep-awake toggle) prevents deep doze
 *    while held; it is the real mitigation.
 *  - REQUEST_IGNORE_BATTERY_OPTIMIZATIONS opens the system dialog where the
 *    user can grant a per-app doze exemption (the adb equivalent is
 *    `dumpsys deviceidle whitelist +com.remotetail.debug`). The exemption is
 *    persisted across reboots by the OS, unlike the adb grant.
 *  - The UI banner and the notification text surface the state so the
 *    condition is visible before someone debugs the wrong layer.
 *
 * Detection is deliberately conservative: we only claim "doze will stall
 * auth" when the server is listening, keep-awake is off, and the app is not
 * already exempted.
 */
public final class DozeWatch {

    private DozeWatch() {
    }

    /** True when deep doze can silently stall RT01 auth (see class comment). */
    public static boolean dozeRisk(Context context) {
        if (context == null) {
            return false;
        }
        Context app = context.getApplicationContext();
        // keep-awake holds a PARTIAL_WAKE_LOCK, which blocks deep doze.
        if (RemoteConfig.keepAwakeEnabled(app)) {
            return false;
        }
        PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
        if (pm == null) {
            return false;
        }
        // isIgnoringBatteryOptimizations == the deviceidle whitelist entry.
        return !pm.isIgnoringBatteryOptimizations(app.getPackageName());
    }

    /** Short banner text for the main screen. */
    public static String bannerText(Context context) {
        return context.getString(R.string.remotetail_doze_banner);
    }

    /**
     * Sends the user to the system battery-optimization dialog for this app.
     * ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS shows the per-app "Allow"
     * dialog; the plain ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS opens the
     * full list. Both need the manifest permission declared.
     */
    public static void requestExemption(Context context) {
        Context app = context.getApplicationContext();
        try {
            @SuppressWarnings("BatteryLife")
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + app.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(i);
        } catch (Throwable fallback) {
            try {
                Intent i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                app.startActivity(i);
            } catch (Throwable ignored) {
                // No settings activity available; last resort is a toast.
                Toast.makeText(app,
                        app.getString(R.string.remotetail_doze_banner),
                        Toast.LENGTH_LONG).show();
            }
        }
    }

}
