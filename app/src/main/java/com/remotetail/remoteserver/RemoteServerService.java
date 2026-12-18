package com.remotetail.remoteserver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.IBinder;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import com.remotetail.R;
import com.remotetail.activities.MainActivity;

/**
 * Foreground service that owns the control socket.
 *
 * The server cannot live in an Activity: the screen turns off, the app gets
 * backgrounded, and the socket dies exactly when it is needed. A foreground
 * service keeps it alive as long as the user wants it running, and its
 * notification is the visible, cancellable signal that a privileged shell is
 * currently listening.
 *
 * It is not a "start and forget" service either: start/stop are driven by the
 * UI and by the boot receiver when autostart is enabled.
 */
public class RemoteServerService extends Service implements RemoteServer.Listener {

    private static final String TAG = "RemoteTail";
    private static final String CHANNEL_ID = "remotetail_server";
    private static final int NOTIFICATION_ID = 0x5241;
    public static final String ACTION_CYCLE_SCOPE = "com.remotetail.CYCLE_SCOPE";
    public static final String ACTION_STOP = "com.remotetail.STOP_SERVER";
    /** Cycle tailscale -> lan -> all -> tailscale, persist, restart if running. */
    public static int cycleScope(Context context) {
        int cur = RemoteConfig.scope(context); int next;
        if (cur == NetworkInterceptor.SCOPE_TAILSCALE) next = NetworkInterceptor.SCOPE_LAN;
        else if (cur == NetworkInterceptor.SCOPE_LAN) next = NetworkInterceptor.SCOPE_ALL;
        else next = NetworkInterceptor.SCOPE_TAILSCALE;
        RemoteConfig.setScope(context, next);
        RemoteEventLog.post("scope cycled to " + RemoteServer.scopeName(next));
        return next;
    }
    public static void restart(Context context) {
        stop(context);
        try { Thread.sleep(350); } catch (InterruptedException ignored) {}
        start(context);
    }

    private static volatile boolean sRunning;
    private static volatile long sStartTimestamp = 0L;
    private static volatile int sClientCount = 0;

    public static long startTimeSeconds() {
        return sStartTimestamp;
    }

    public static int clientCount() {
        return sClientCount;
    }

    /**
     * The live socket owner.
     *
     * Static because a stopped service keeps no instance: isListening() and
     * tokenSummary() are called from the UI before anyone knows whether a
     * service object exists at all. Volatile because one thread reads it while
     * another replaces it during a start/stop cycle.
     */
    private static volatile RemoteServer sServer;

    /**
     * Why the last start attempt failed, or null when it did not.
     *
     * Separate from sRunning/sServer because a failed start leaves both
     * false/null: without this slot there is no way for the UI to tell
     * "never started" from "started and was rejected", or to say why.
     */
    private static volatile String sLastError;

    /**
     * Holds the PARTIAL_WAKE_LOCK item for the keep-awake toggle. Held only
     * while the service is running and the toggle is on: screen-on is the
     * wrong thing to keep, the device is already foreground; this just keeps
     * the CPU/network path alive so the socket and a11y service stay up.
     */
    private static volatile PowerManager.WakeLock sWakeLock;
    private ConnectivityManager.NetworkCallback mTailscaleCallback;
    private final Handler mMain = new Handler(Looper.getMainLooper());

    private RemoteServer mServer;

    public static boolean isRunning() {
        return sRunning;
    }

    /** The specific reason the last start failed, or null if it did not. */
    public static String lastError() {
        return sLastError;
    }

    public static void clearError() {
        sLastError = null;
    }

    /**
     * Acquires or releases the PARTIAL_WAKE_LOCK item to match the current
     * keep-awake preference. Called when the toggle flips, when the service
     * starts, and from the settings dialog. Idempotent and cheap.
     */
    public static void applyKeepAwake(Context context) {
        if (context == null) {
            return;
        }
        if (RemoteConfig.keepAwakeEnabled(context) && isListening()) {
            acquireWakeLock(context);
        } else {
            releaseWakeLock();
        }
    }

    /** Test-only: returns true when a wake lock is currently held. */
    public static boolean isKeepAwakeHeld() {
        PowerManager.WakeLock lock = sWakeLock;
        return lock != null && lock.isHeld();
    }

    private static void acquireWakeLock(Context context) {
        PowerManager.WakeLock existing = sWakeLock;
        if (existing != null && existing.isHeld()) {
            return;
        }
        PowerManager powerManager =
                (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (powerManager == null) {
            return;
        }
        if (existing == null) {
            existing = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "com.remotetail:keep-awake");
            existing.setReferenceCounted(false);
            sWakeLock = existing;
        }
        if (!existing.isHeld()) {
            try {
                existing.acquire();
            } catch (Throwable ignored) {
                // Wake lock failures must never fail a server start; the
                // server is still listening, the toggle is just a nicety.
            }
        }
    }

    private static void releaseWakeLock() {
        PowerManager.WakeLock lock = sWakeLock;
        if (lock == null) {
            return;
        }
        try {
            if (lock.isHeld()) {
                lock.release();
            }
        } catch (Throwable ignored) {
        }
        sWakeLock = null;
    }

    static Intent intent(Context context) {
        return new Intent(context, RemoteServerService.class);
    }

    public static void start(Context context) {
        Log.i(TAG, "starting server service");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent(context));
        } else {
            context.startService(intent(context));
        }
    }

    public static void stop(Context context) {
        context.stopService(intent(context));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        AppContextHolder.init(this);
        createChannel();
    }

    /**
     * Reports whether the server is currently reachable.
     *
     * Separated from isRunning() because "the service is up" and "a client can
     * connect right now" are different questions: the process runs after a
     * socket failure, with nothing listening. Reporting the socket state
     * instead of the process state keeps the UI honest.
     */
    public static boolean isListening() {
        return sRunning && sServer != null && sServer.isRunning();
    }

    /** Exposed for the UI: a human-readable token, not always the token. */
    public static String tokenSummary(Context context) {
        if (!RemoteConfig.hasToken(context)) {
            return context.getString(R.string.remotetail_no_token_warning);
        }
        String token = RemoteConfig.token(context);
        if (token.length() <= 8) {
            return token;
        }
        return token.substring(0, 4) + "..." + token.substring(token.length() - 4);
    }

    /**
     * Starts the server, or reports exactly why it did not.
     *
     * The failure path returns instead of throwing because a thrown exception
     * here would crash the service without telling the user anything. The
     * notification and a log line are the delivery mechanism.
     */
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            RemoteEventLog.post("notification: stop server");
            stopSelf(); return START_NOT_STICKY;
        }
        if (intent != null && ACTION_CYCLE_SCOPE.equals(intent.getAction())) {
            int next = cycleScope(this);
            RemoteEventLog.post("notification: cycle scope -> " + RemoteServer.scopeName(next));
            if (mServer != null) { try { mServer.stop(); } catch (Exception ignored) {} }
            sRunning = false; sServer = null; mServer = null;
            // fall through to (re)start with new scope read below
        }
        // Refuse to listen when commands cannot run: a socket that accepts
        // and then hangs/-1s on every command is worse than no socket, and
        // bindUserService without Shizuku never calls back at all.
        String shizukuReason = ShizukuRunner.unavailableReason(this);
        if (shizukuReason != null) {
            Log.w(TAG, "refusing to start: " + shizukuReason);
            RemoteEventLog.post("refusing to start: " + shizukuReason);
            sLastError = shizukuReason;
            startForegroundCompat(buildNotification(
                    getString(R.string.remotetail_start_refused_shizuku_details, shizukuReason),
                    true));
            stopSelf();
            return START_NOT_STICKY;
        }

        // In whitelist mode, the whitelist is the auth boundary, so a missing
        // token is not a refusal. In token mode, no token means no start.
        if (!RemoteConfig.whitelistMode(this) && !RemoteConfig.hasToken(this)) {
            Log.w(TAG, "refusing to start: no access token configured");
            RemoteEventLog.post("refusing to start: no access token configured");
            sLastError = getString(R.string.remotetail_no_token_warning);
            Notification notification = buildNotification(
                    getString(R.string.remotetail_start_refused_no_token), true);
            startForegroundCompat(notification);
            stopSelf();
            return START_NOT_STICKY;
        }

        int port = RemoteConfig.port(this);
        int scope = RemoteConfig.scope(this);
        Log.i(TAG, "onStartCommand port=" + port + " scope="
                + RemoteServer.scopeName(scope));

        RemoteServer server = new RemoteServer(port, scope, this);
        mServer = server;
        sServer = server;
        try {
            server.start();
            sRunning = true;
            sLastError = null;
            sStartTimestamp = System.currentTimeMillis() / 1000L;
            sClientCount = 0;
            RemoteConfig.setWasRunning(this, true);
            applyKeepAwake(this);
            registerTailscaleWatch();
            startForegroundCompat(buildNotification(
                    "Listening on " + bindLabel(scope) + " :" + port
                            + (DozeWatch.dozeRisk(this) ? " [doze: auth may stall]" : "")));
        } catch (Exception e) {
            Log.e(TAG, "server failed to start", e);
            sLastError                = "Could not bind: " + e.getMessage();
            RemoteEventLog.post("server failed to start: Could not bind: " + e.getMessage());
            sRunning = false;
            sServer = null;
            mServer = null;
            Notification notification = buildNotification(
                    getString(R.string.remotetail_start_failed_bind,
                            e.getMessage() == null ? "" : e.getMessage()), true);
            startForegroundCompat(notification);
            stopSelf();
        }
        return START_STICKY;
    }

    /**
     * The one line the user should be able to act on: which network, which port.
     *
     * Kept as a computed string rather than stored because the scope can change
     * while the service runs, and a stale label would tell the user the socket
     * is reachable where it no longer is.
     */
    private static String bindLabel(int scope) {
        return NetworkInterceptor.describe(scope);
    }

    private void registerTailscaleWatch() {
        unregisterTailscaleWatch();
        // Only meaningful for tailscale-only mode: if the tailnet interface disappears
        // (user turned Tailscale off), tear the server down instead of leaving it
        // unreachable. LAN/ALL scopes don't depend on the tailnet.
        if (RemoteConfig.scope(this) != NetworkInterceptor.SCOPE_TAILSCALE) {
            return;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return;
            }
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onLost(Network network) {
                    checkTailscaleStillPresent("network lost");
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        checkTailscaleStillPresent("vpn capabilities changed");
                    }
                }
            };
            mTailscaleCallback = cb;
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .build();
            cm.registerNetworkCallback(req, cb);
        } catch (Throwable ignored) {
            // Best effort: if registration fails we just don't auto-stop.
        }
    }

    private void checkTailscaleStillPresent(String why) {
        // Give the VPN interface a moment to actually disappear before checking.
        mMain.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (RemoteConfig.scope(RemoteServerService.this) != NetworkInterceptor.SCOPE_TAILSCALE) {
                    return; // scope changed; watchdog no longer applies
                }
                if (!isRunning()) {
                    return;
                }
                if (NetworkInterceptor.bindAddress(NetworkInterceptor.SCOPE_TAILSCALE, null) == null) {
                    RemoteEventLog.post("tailscale lost (" + why + "); stopping server");
                    stop(RemoteServerService.this);
                }
            }
        }, 1500L);
    }

    private void unregisterTailscaleWatch() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        ConnectivityManager.NetworkCallback cb = mTailscaleCallback;
        if (cm != null && cb != null) {
            try {
                cm.unregisterNetworkCallback(cb);
            } catch (Throwable ignored) {
            }
        }
        mTailscaleCallback = null;
    }

    @Override
    public void onDestroy() {
        unregisterTailscaleWatch();
        mMain.removeCallbacksAndMessages(null);
        RemoteServer server = mServer;
        if (server != null) {
            server.stop();
        }
        mServer = null;
        sServer = null;
        sRunning = false;
        sStartTimestamp = 0L;
        sClientCount = 0;
        // Persisted as state, not a preference: the boot receiver reads this to
        // restore the same state after a reboot or an app update. Written on
        // every transition so a stale "on" cannot resurrect the socket later.
        releaseWakeLock();
        RemoteConfig.setWasRunning(this, false);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onStarted(String bindDescription) {
        Log.i(TAG, "server started: " + bindDescription);
        RemoteEventLog.post("server started: " + bindDescription);
    }

    @Override
    public void onStopped() {
        Log.i(TAG, "server stopped");
        RemoteEventLog.post("server stopped");
        sRunning = false;
        sServer = null;
        mServer = null;
        sStartTimestamp = 0L;
        sClientCount = 0;
        // Persisted as state, not a preference: the boot receiver reads this to
        // restore the same state after a reboot or an app update. Written on
        // every transition so a stale "on" cannot resurrect the socket later.
        releaseWakeLock();
        RemoteConfig.setWasRunning(this, false);
    }

    @Override
    public void onClientConnected(String peer) {
        Log.i(TAG, "client connected from " + peer);
        RemoteEventLog.post("client connected from " + peer);
        sClientCount++;
    }

    @Override
    public void onClientDisconnected(String peer) {
        Log.i(TAG, "client disconnected: " + peer);
        RemoteEventLog.post("client disconnected: " + peer);
        sClientCount--;
        if (sClientCount < 0) sClientCount = 0;
    }

    @Override
    public void onError(String message) {
        Log.w(TAG, "server error: " + message);
        RemoteEventLog.post("server error: " + message);
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.remotetail_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.remotetail_channel_desc));
        channel.setShowBadge(false);
        channel.enableVibration(false);
        manager.createNotificationChannel(channel);
    }

    /**
     * Builds the "listening" notification.
     *
     * The text lists what is on: UI control (remote screen/input access) and
     * keep-awake (wake lock held) so the shade shows the live security and
     * battery-relevant state without opening the app.
     */
    private Notification buildNotification(String text) {
        Context appContext = getApplicationContext();
        if (appContext != null) {
            StringBuilder extras = new StringBuilder();
            if (RemoteConfig.uiControlEnabled(appContext)) {
                extras.append(" \u00b7 ").append(appContext.getString(R.string.remotetail_notification_ui_on));
            }
            if (RemoteConfig.keepAwakeEnabled(appContext)) {
                extras.append(" \u00b7 ").append(appContext.getString(R.string.remotetail_notification_keep_awake));
            }
            text = text + extras;
        }
        return buildNotification(this, text, false);
    }

    private Notification buildNotification(String text, boolean failed) {
        return buildNotification(this, text, failed);
    }

    private static Notification buildNotification(Context context, String text, boolean failed) {
        PendingIntent content = PendingIntent.getActivity(
                context, 0,
                new Intent(context, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle(context.getString(failed
                        ? R.string.remotetail_notification_failed_title
                        : R.string.remotetail_notification_title))
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_remotetail)
                .setOngoing(true)
                .setContentIntent(content)
                .setPriority(NotificationCompat.PRIORITY_LOW);
        if (!failed) {
            Intent cycleIntent = new Intent(context, RemoteServerService.class).setAction(ACTION_CYCLE_SCOPE);
            PendingIntent cyclePi = PendingIntent.getService(context, 1, cycleIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Intent stopIntent = new Intent(context, RemoteServerService.class).setAction(ACTION_STOP);
            PendingIntent stopPi = PendingIntent.getService(context, 2, stopIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(R.drawable.ic_remotetail, "Cycle scope", cyclePi);
            builder.addAction(R.drawable.ic_stop, "Stop server", stopPi);
        }
        return builder.build();
    }

    /**
     * Reposts the running-service notification after the user grants the
     * POST_NOTIFICATIONS permission. The notification is rebuilt from the live
     * service state, so a scope change is reflected immediately.
     */
    public static void refreshNotification(Context context) {
        if (!isListening()) {
            return;
        }
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        Context appContext = context.getApplicationContext();
        int scope = RemoteConfig.scope(appContext);
        int port = RemoteConfig.port(appContext);
        Notification notification = buildNotification(appContext,
                "Listening on " + bindLabel(scope) + " :" + port, false);
        manager.notify(NOTIFICATION_ID, notification);
    }

    /**
     * Foreground promotion differs across API levels, and getting it wrong
     * crashes the service on Android 10+ with a MissingForegroundServiceType
     * exception. connectedDevice is the closest existing type to "network
     * service", and specialUse is the only option below 34.
     */
    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }
}