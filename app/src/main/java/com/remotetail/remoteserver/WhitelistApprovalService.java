package com.remotetail.remoteserver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import com.remotetail.R;
import com.remotetail.activities.MainActivity;

/**
 * Bridges the notification approval flow to the remote server.
 *
 * When a new client connects and whitelist mode is on, the server posts a
 * notification with Approve/Deny actions. Tapping Approve grants the peer;
 * Deny refuses it. The actual state change is an in-memory handoff plus the
 * persisted whitelist; the server thread polls on the in-memory channel until
 * the user decides or the 30 s socket timeout drops the connection.
 */
public class WhitelistApprovalService extends Service {

    private static final String TAG = "RemoteTail";
    private static final String CHANNEL_ID = "remotetail_server";
    private static final String ALERT_CHANNEL_ID = "remotetail_alerts";
    private static final int NOTIFICATION_ID = 0x5262;

    public static final String ACTION_APPROVE = "com.remotetail.WHITELIST_APPROVE";
    public static final String ACTION_DENY = "com.remotetail.WHITELIST_DENY";

    // Per-peer approval channel, written by the notification action.
    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> PENDING =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> POSTED_AT =
            new java.util.concurrent.ConcurrentHashMap<>();

    public static void requestApproval(Context context, String host, String peer) {
        boolean notified = postNotification(context, host, peer);
        PENDING.put(host, Boolean.FALSE); // FALSE = decision pending (Android ConcurrentHashMap allows nulls, but keep it explicit)
        RemoteEventLog.post("[PENDING] approval requested for " + peer
                + " — tap Allow/Deny on the main screen or in the notification");
        try {
            NotificationManager manager =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null && !manager.areNotificationsEnabled()) {
                RemoteEventLog.post("[PENDING-WARN] notifications are blocked for this app; approval must be given on the main screen");
            }
        } catch (Exception ignored) {
        }
        if (!notified) {
            Log.w(TAG, "notification channel unavailable, peer " + host
                    + " will time out after 30s");
        }
    }

    /** Peers awaiting a decision (PENDING entry still holding the pending sentinel), sorted. */
    public static java.util.List<String> pendingPeers() {
        java.util.List<String> peers = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, Boolean> entry : PENDING.entrySet()) {
            if (entry.getValue() != null && !entry.getValue()) {
                peers.add(entry.getKey());
            }
        }
        java.util.Collections.sort(peers);
        return peers;
    }

    /**
     * Record an Allow/Deny decision from the UI (Allow/Deny buttons).
     * Returns false if the peer is not pending; otherwise records the
     * decision, posts the event line, cancels the notification, returns true.
     */
    public static boolean decide(Context context, String peer, boolean approve) {
        Boolean current = PENDING.get(peer);
        if (peer == null || current == null || current) {
            return false;
        }
        if (approve) {
            RemoteConfig.addToWhitelist(context, peer);
        }
        PENDING.put(peer, approve);
        RemoteEventLog.post(approve
                ? "[APPROVED] " + peer + " (allow button)"
                : "[REJECTED] " + peer + " (deny button)");
        try {
            Context appContext = context.getApplicationContext();
            NotificationManager manager =
                    (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.cancel(NOTIFICATION_ID);
            }
        } catch (Exception ignored) {
        }
        return true;
    }

    /** Clear any stale prompt for the given host (called when the user denies). */
    public static void clearPending(String host) {
        PENDING.remove(host);
        POSTED_AT.remove(host);
    }

    private static boolean postNotification(Context context, String host, String peer) {
        try {
            Context appContext = context.getApplicationContext();
            NotificationManager manager = (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) {
                return false;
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
            PendingIntent approve = PendingIntent.getService(
                    appContext, 0,
                    new Intent(appContext, WhitelistApprovalService.class).setAction(ACTION_APPROVE)
                            .putExtra("host", host).putExtra("peer", peer),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            PendingIntent deny = PendingIntent.getService(
                    appContext, 1,
                    new Intent(appContext, WhitelistApprovalService.class).setAction(ACTION_DENY)
                            .putExtra("host", host).putExtra("peer", peer),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            String title = appContext.getString(R.string.remotetail_approval_title);
            String body = appContext.getString(R.string.remotetail_approval_body, peer);
            Notification notification = new NotificationCompat.Builder(appContext, ALERT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_remotetail)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .setOngoing(true)
                    .setAutoCancel(false)
                    .addAction(R.drawable.ic_send,
                            appContext.getString(R.string.remotetail_approval_deny), deny)
                    .addAction(R.drawable.ic_send,
                            appContext.getString(R.string.remotetail_approval_approve), approve)
                    .setContentIntent(PendingIntent.getActivity(appContext, 2,
                            new Intent(appContext, MainActivity.class),
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
                    .build();
            manager.notify(NOTIFICATION_ID, notification);
            POSTED_AT.put(host, System.currentTimeMillis());
            return true;
        } catch (Exception e) {
            Log.w(TAG, "approval notification failed: " + e.getMessage());
            return false;
        }
    }

    /** Resolve the pending approval for a host. Returns true=approved, null=pending or none. */
    public static Boolean resolvePending(String host) {
        Boolean v = PENDING.get(host);
        return (v != null && v) ? Boolean.TRUE : null;
    }

    /** Wait for a decision, with the given timeout. Returns true=approved, false=denied, null=timeout. */
    public static Boolean waitForDecision(String host, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Boolean result = PENDING.get(host);
            if (result != null && result) {
                PENDING.remove(host);
                POSTED_AT.remove(host);
                return Boolean.TRUE;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        PENDING.remove(host);
        POSTED_AT.remove(host);
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        String host = intent.getStringExtra("host");
        String peer = intent.getStringExtra("peer");
        if (host == null || peer == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        Context appContext = getApplicationContext();
        if (ACTION_APPROVE.equals(action)) {
            RemoteConfig.addToWhitelist(appContext, host);
            PENDING.put(host, true);
            RemoteEventLog.post("whitelisted peer " + host + " (user approved)");
        } else if (ACTION_DENY.equals(action)) {
            PENDING.put(host, false);
            RemoteEventLog.post("denied peer " + host + " (user declined)");
        }
        // Cancel the notification so the user sees the decision was recorded.
        NotificationManager manager = (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.cancel(NOTIFICATION_ID);
        }
        stopSelf();
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
