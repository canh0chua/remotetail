package com.remotetail.remoteserver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Brings the server back after a reboot, but only if the user left it on.
 *
 * Autostart follows the service rather than a separate switch: a user who
 * turned the server off and then rebooted gets it off again, which is what
 * "off" means. Booleans multiplied together in the UI would be the same thing
 * and harder to keep consistent.
 *
 * MY_PACKAGE_REPLACED matters because an update kills the running service, and
 * without it an upgrade silently disables remote control until the user notices
 * and restarts the app.
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "RemoteTail";
    private static final String STATE_SERVICE = "service";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (action == null) {
            return;
        }
        boolean want = RemoteConfig.autostart(context) || RemoteConfig.wasRunning(context);

        switch (action) {
            case Intent.ACTION_BOOT_COMPLETED:
                if (!want) {
                    return;
                }
                if (!RemoteConfig.hasToken(context)) {
                    // Refuse to start without a token, exactly as the service
                    // does: never bring up an unauthenticated socket silently.
                    return;
                }
                Log.i(TAG, "autostart after boot");
                RemoteServerService.start(context);
                break;

            case Intent.ACTION_MY_PACKAGE_REPLACED:
                if (!want) {
                    return;
                }
                if (!RemoteConfig.hasToken(context)) {
                    return;
                }
                Log.i(TAG, "autostart after update");
                RemoteServerService.start(context);
                break;

            default:
                break;
        }
    }
}