package com.remotetail.a11y;

/**
 * Tracks when the accessibility service last saw an event so callers can
 * wait for the UI to settle before acting on a fresh tree snapshot.
 *
 * WHY 120ms: the accessibility XML notificationTimeout is 50ms so
 * content-change spam is bounded; 120ms quiet is the empirical settle window.
 */
public final class UiIdleTracker {
    private static volatile long sLastEventAt = android.os.SystemClock.elapsedRealtime();
    private static final long QUIET_MS = 120L;

    private UiIdleTracker() {
    }

    public static void markEvent() {
        sLastEventAt = android.os.SystemClock.elapsedRealtime();
    }

    public static long awaitIdle(long timeoutMs) {
        long start = android.os.SystemClock.elapsedRealtime();
        long deadline = start + Math.max(0, timeoutMs);
        while (true) {
            long now = android.os.SystemClock.elapsedRealtime();
            long since = now - sLastEventAt;
            if (since >= QUIET_MS) return Math.min(now - start, Math.max(0, timeoutMs));
            if (now >= deadline) return now - start;
            try { Thread.sleep(Math.min(25L, Math.max(1L, deadline - now))); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return now - start; }
        }
    }
}
