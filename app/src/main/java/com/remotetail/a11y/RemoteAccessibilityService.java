package com.remotetail.a11y;
public class RemoteAccessibilityService extends android.accessibilityservice.AccessibilityService {
    private static final String TAG = "RemoteTail";
    private static volatile RemoteAccessibilityService sInstance;
    public static RemoteAccessibilityService peek() { return sInstance; }
    public static boolean isReady() { return sInstance != null; }
    public static android.view.accessibility.AccessibilityNodeInfo safeRoot() { RemoteAccessibilityService s = sInstance; if (s == null) return null; try { return s.getRootInActiveWindow(); } catch (Throwable ignored) { return null; } }
    public int sdk() { return android.os.Build.VERSION.SDK_INT; }
    @Override protected void onServiceConnected() { super.onServiceConnected(); sInstance = this; android.util.Log.i(TAG, "remote accessibility service connected"); }
    @Override public boolean onUnbind(android.content.Intent intent) { sInstance = null; return super.onUnbind(intent); }
    @Override public void onDestroy() { if (sInstance == this) sInstance = null; super.onDestroy(); }
    @Override public void onInterrupt() { android.util.Log.i(TAG, "interrupt requested"); }
    @Override public void onAccessibilityEvent(android.view.accessibility.AccessibilityEvent event) { if (event == null) return; UiIdleTracker.markEvent(); try { event.recycle(); } catch (Throwable ignored) {} }
    public android.view.accessibility.AccessibilityNodeInfo activeRoot() { return getRootInActiveWindow(); }
}
