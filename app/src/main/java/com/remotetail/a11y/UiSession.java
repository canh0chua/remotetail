package com.remotetail.a11y;
import android.view.accessibility.AccessibilityNodeInfo;
public final class UiSession {
    public long generation;
    public final android.util.SparseArray<java.lang.ref.WeakReference<android.view.accessibility.AccessibilityNodeInfo>> refs = new android.util.SparseArray<>();
    public UiSession() { this.generation = 0L; }
    public synchronized void resetRefs() { generation++; for (int i = refs.size() - 1; i >= 0; i--) { try { AccessibilityNodeInfo n = refs.valueAt(i).get(); if (n != null) n.recycle(); } catch (Throwable ignored) {} } refs.clear(); }
    public synchronized AccessibilityNodeInfo get(int ref) { if (ref < 0 || refs.indexOfKey(ref) < 0) return null; java.lang.ref.WeakReference<AccessibilityNodeInfo> w = refs.get(ref); return w == null ? null : w.get(); }
    public synchronized void put(int ref, AccessibilityNodeInfo node) { refs.put(ref, new java.lang.ref.WeakReference<>(node)); }
    public synchronized int size() { return refs.size(); }
}
