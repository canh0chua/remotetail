package com.remotetail.remoteserver;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Process-wide, in-memory event feed for the dashboard.
 *
 * The server and the service post everything a monitor would want to see:
 * connections, auth outcomes, commands received, command results, push
 * storage, start/stop/refusal decisions. The UI reads a snapshot on attach
 * and then receives each new line through a Listener, so it shows history
 * immediately and stays live afterwards.
 *
 * Post from any thread; listeners are always notified on the main thread.
 * The ring buffer caps memory: a runaway client cannot grow this forever.
 */
public final class RemoteEventLog {

    /** Receives each new line. Called on the main thread. */
    public interface Listener {
        void onRemoteEvent(String line);
    }

    private static final int MAX_EVENTS = 500;
    private static final Object LOCK = new Object();
    private static final ArrayList<String> EVENTS = new ArrayList<>();
    private static final ArrayList<Listener> LISTENERS = new ArrayList<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final SimpleDateFormat TS =
            new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US);

    private RemoteEventLog() {
    }

    /** Appends one timestamped event and notifies listeners on the main thread. */
    public static void post(final String message) {
        if (message == null) {
            return;
        }
        Log.i("RemoteTail", message);
        final String line = TS.format(new Date()) + "  " + message;
        final List<Listener> copy;
        synchronized (LOCK) {
            EVENTS.add(line);
            if (EVENTS.size() > MAX_EVENTS) {
                EVENTS.remove(0);
            }
            copy = new ArrayList<>(LISTENERS);
        }
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                for (Listener l : copy) {
                    l.onRemoteEvent(line);
                }
            }
        });
    }

    /** Copy of the current buffer, oldest first. */
    public static List<String> snapshot() {
        synchronized (LOCK) {
            return new ArrayList<>(EVENTS);
        }
    }

    public static void addListener(Listener l) {
        if (l == null) {
            return;
        }
        synchronized (LOCK) {
            if (!LISTENERS.contains(l)) {
                LISTENERS.add(l);
            }
        }
    }

    public static void removeListener(Listener l) {
        synchronized (LOCK) {
            LISTENERS.remove(l);
        }
    }

    /** Drops all buffered events (the log panel's Clear button). */
    public static void clear() {
        synchronized (LOCK) {
            EVENTS.clear();
        }
    }
}
