package com.remotetail.remoteserver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Shell-only start hook for the remote server.
 *
 * The service runs from adb/shell (via am broadcast), which the agent uses as
 * the USB-debugging fallback when the TCP socket is unreachable: adb is always
 * present on a USB-debugging-enabled device, but the tailnet path is not.
 * exported=false means only the shell (uid 2000) can send this action, so no
 * other app can rescue the service without the user's knowledge.
 */
public class EnableServiceReceiver extends BroadcastReceiver {
    public static final String ACTION_ENABLE = "com.remotetail.ENABLE_SERVICE";
    public static final String ACTION_DISABLE = "com.remotetail.DISABLE_SERVICE";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        if (ACTION_ENABLE.equals(action)) {
            RemoteEventLog.post("adb: enable service");
            RemoteServerService.start(context.getApplicationContext());
        } else if (ACTION_DISABLE.equals(action)) {
            RemoteEventLog.post("adb: disable service");
            RemoteServerService.stop(context.getApplicationContext());
        }
    }
}
