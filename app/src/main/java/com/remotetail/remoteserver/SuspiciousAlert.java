package com.remotetail.remoteserver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import com.remotetail.R;
import com.remotetail.activities.MainActivity;

/**
 * One-shot alerts for suspicious remote activity.
 *
 * Reuses the remotetail_server channel: this is a failure of the same
 * server, not a new surface. The alert is a high-priority notification with
 * a deep link back to the dashboard where the user can see the offending
 * peer and the log line. It is posted on the main thread from wherever the
 * trigger happened (a client thread), and re-posted each time the threshold
 * is crossed, so the user sees a fresh alert and not a stale one.
 */
public final class SuspiciousAlert {

    private static final String TAG = "RemoteTail";
    private static final String CHANNEL_ID = "remotetail_server";
    private static final String ALERT_CHANNEL_ID = "remotetail_alerts";
    private static final int NOTIFICATION_ID = 0x5261; // RASLi

    private static long sLastPostAt = 0L;
    private static final long MIN_GAP_MS = 1500L;

    private SuspiciousAlert() {
    }

    public static void post(Context context, String reason, String peer) {
        if (context == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - sLastPostAt < MIN_GAP_MS) {
            return;
        }
        sLastPostAt = now;
        try {
            Context appContext = context.getApplicationContext();
            NotificationManager manager = (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel channel = new NotificationChannel(
                        ALERT_CHANNEL_ID,
                        appContext.getString(R.string.remotetail_channel_name),
                        NotificationManager.IMPORTANCE_HIGH);
                channel.setDescription(appContext.getString(R.string.remotetail_channel_desc));
                channel.setShowBadge(false);
                channel.enableVibration(true);
                manager.createNotificationChannel(channel);
            }
            PendingIntent content = PendingIntent.getActivity(
                    appContext, 0,
                    new Intent(appContext, MainActivity.class),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            String title = appContext.getString(R.string.remotetail_suspicious_title);
            String body = reason
                    + (peer == null || peer.isEmpty() ? "" : " \u00b7 " + peer);
            Notification notification = new NotificationCompat.Builder(appContext, ALERT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_remotetail)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .setContentIntent(content)
                    .build();
            manager.notify(NOTIFICATION_ID, notification);
            Log.w(TAG, "suspicious alert posted: " + reason + " peer=" + peer);
        } catch (Exception e) {
            Log.w(TAG, "suspicious alert post failed: " + e.getMessage());
        }
    }
}
