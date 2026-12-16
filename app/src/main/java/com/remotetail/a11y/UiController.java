package com.remotetail.a11y;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.accessibilityservice.GestureDescription.StrokeDescription;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import com.remotetail.remoteserver.RemoteConfig;
import com.remotetail.remoteserver.RemoteEventLog;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class UiController {

    private static final int HARD_MAX_NODES = 1500;
    private static final long MAX_BYTES = 256L * 1024L;

    private UiController() {
    }

    public static String handle(String type, String json, UiSession session) {
        try {
            return handleInner(type, json, session);
        } catch (Throwable t) {
            try { RemoteEventLog.post("ui " + type + " exception"); } catch (Throwable ignored) {}
            return error(t.getMessage() != null ? t.getMessage() : "internal error");
        }
    }

    private static String handleInner(String type, String json, UiSession session) {
        if (type == null) {
            return error("unknown ui command: null");
        }
        if (session == null) {
            session = new UiSession();
        }

        if ("ui_capabilities".equals(type)) {
            audit(type, "capabilities");
            return capabilities();
        }

        // ui_control_enabled check at START of every ui_* handler except capabilities
        if (!uiEnabled()) {
            audit(type, "disabled");
            return error("ui control disabled");
        }

        if ("ui_tree".equals(type)) {
            audit(type, "tree");
            return tree(json, session);
        }
        if ("ui_click".equals(type)) {
            audit(type, "click ref=" + UiJson.intField(json, "ref", -1));
            return click(json, session);
        }
        if ("ui_action".equals(type)) {
            String a = UiJson.field(json, "action");
            String txt = UiJson.field(json, "text");
            audit(type, "action=" + a + " len=" + (txt == null ? 0 : txt.length()));
            return action(json, session);
        }
        if ("ui_set_text".equals(type)) {
            String txt = UiJson.field(json, "text");
            audit(type, "set_text len=" + (txt == null ? 0 : txt.length()));
            return setText(json, session);
        }
        if ("ui_tap".equals(type)) {
            int x = UiJson.intField(json, "x", 0);
            int y = UiJson.intField(json, "y", 0);
            audit(type, "tap x=" + x + " y=" + y);
            return tap(json);
        }
        if ("ui_swipe".equals(type)) {
            int x1 = UiJson.intField(json, "x1", 0);
            int y1 = UiJson.intField(json, "y1", 0);
            int x2 = UiJson.intField(json, "x2", 0);
            int y2 = UiJson.intField(json, "y2", 0);
            audit(type, "swipe " + x1 + "," + y1 + "->" + x2 + "," + y2);
            return swipe(json);
        }
        if ("ui_global".equals(type)) {
            String a = UiJson.field(json, "action");
            audit(type, "global=" + a);
            return global(json);
        }
        if ("ui_wait_idle".equals(type)) {
            audit(type, "wait_idle");
            long timeout = UiJson.longField(json, "timeout_ms", 1500L);
            long settled = UiIdleTracker.awaitIdle(timeout);
            return "{\"status\":\"ok\",\"settled_ms\":" + settled + "}";
        }
        if ("ui_launch".equals(type)) {
            String pkg = UiJson.field(json, "package");
            audit(type, "launch " + pkg);
            return launch(json);
        }
        audit(type, "unknown");
        return error("unknown ui command: " + type);
    }

    private static android.content.Context appContext() {
        try {
            Class<?> c = Class.forName("com.remotetail.remoteserver.AppContextHolder");
            java.lang.reflect.Method m = c.getDeclaredMethod("get");
            m.setAccessible(true);
            Object v = m.invoke(null);
            return v instanceof android.content.Context ? (android.content.Context) v : null;
        } catch (Throwable ignored) { return null; }
    }
    private static boolean uiControlEnabledReflect(android.content.Context ctx) {
        if (ctx == null) return false;
        try {
            java.lang.reflect.Method m = RemoteConfig.class.getMethod("uiControlEnabled", android.content.Context.class);
            Object v = m.invoke(null, ctx);
            return v instanceof Boolean && ((Boolean) v).booleanValue();
        } catch (Throwable ignored) { return false; }
    }

    private static boolean uiEnabled() {
        try {
            Context ctx = null;
            try { ctx = appContext(); } catch (Throwable ignored) {}
            if (ctx == null) return false;
            try {
                return uiControlEnabledReflect(ctx);
            } catch (Throwable ignored) {
                return false;
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String capabilities() {
        RemoteAccessibilityService svc = null;
        try { svc = RemoteAccessibilityService.peek(); } catch (Throwable ignored) {}
        boolean uiEnabled = false;
        try {
            Context ctx = null;
            try { ctx = appContext(); } catch (Throwable ignored) {}
            if (ctx != null) {
                try { uiEnabled = uiControlEnabledReflect(ctx); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        boolean a11yEnabled = svc != null;
        int sdk = Build.VERSION.SDK_INT;
        String pkg = null;
        if (svc != null) {
            AccessibilityNodeInfo root = null;
            try { root = svc.getRootInActiveWindow(); } catch (Throwable ignored) {}
            if (root != null) {
                try {
                    CharSequence p = root.getPackageName();
                    pkg = p == null ? null : p.toString();
                } catch (Throwable ignored) {}
                try { root.recycle(); } catch (Throwable ignored) {}
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("{\"status\":\"ok\",\"ui_enabled\":").append(uiEnabled);
        sb.append(",\"accessibility_enabled\":").append(a11yEnabled);
        sb.append(",\"android_sdk\":").append(sdk);
        sb.append(",\"package\":");
        appendNullableString(sb, pkg);
        sb.append("}");
        return sb.toString();
    }

    private static String tree(String json, UiSession session) {
        RemoteAccessibilityService svc = RemoteAccessibilityService.peek();
        if (svc == null) return error("accessibility service not enabled");
        int maxDepth = UiJson.intField(json, "max_depth", 150);
        int maxNodes = UiJson.intField(json, "max_nodes", 500);
        if (maxNodes <= 0) maxNodes = 500;
        if (maxNodes > HARD_MAX_NODES) maxNodes = HARD_MAX_NODES;
        boolean interactiveOnly = UiJson.boolField(json, "interactive_only", false);
        String pkgFilter = UiJson.field(json, "package");
        boolean allWindows = UiJson.boolField(json, "all_windows", false);

        session.resetRefs();

        List<AccessibilityNodeInfo> roots = new ArrayList<AccessibilityNodeInfo>();
        String rootPkg = null;
        try {
            if (allWindows) {
                List<AccessibilityWindowInfo> wins = null;
                try { wins = svc.getWindows(); } catch (Throwable ignored) {}
                if (wins != null) {
                    for (int wi = 0; wi < wins.size(); wi++) {
                        AccessibilityWindowInfo w = wins.get(wi);
                        if (w == null) continue;
                        AccessibilityNodeInfo r = null;
                        try { r = w.getRoot(); } catch (Throwable ignored) {}
                        if (r != null) {
                            if (rootPkg == null) {
                                try { CharSequence p = r.getPackageName(); rootPkg = p == null ? null : p.toString(); } catch (Throwable ignored) {}
                            }
                            roots.add(r);
                        }
                    }
                }
            }
            if (roots.isEmpty()) {
                AccessibilityNodeInfo r = null;
                try { r = svc.getRootInActiveWindow(); } catch (Throwable ignored) {}
                if (r != null) {
                    try { CharSequence p = r.getPackageName(); rootPkg = p == null ? null : p.toString(); } catch (Throwable ignored) {}
                    roots.add(r);
                }
            }
        } catch (Throwable ignored) {}

        StringBuilder nodesSb = new StringBuilder();
        nodesSb.append("[");
        int[] emitted = new int[]{0};
        int[] nextId = new int[]{1};
        boolean[] truncated = new boolean[]{false};
        boolean[] first = new boolean[]{true};

        for (int ri = 0; ri < roots.size(); ri++) {
            AccessibilityNodeInfo root = roots.get(ri);
            if (root == null) continue;
            try {
                walk(root, 0, maxDepth, maxNodes, interactiveOnly, pkgFilter, session, nodesSb, emitted, nextId, truncated, first);
            } catch (Throwable ignored) {}
            if (truncated[0]) break;
        }

        for (int ri = 0; ri < roots.size(); ri++) {
            AccessibilityNodeInfo root = roots.get(ri);
            try { if (root != null) root.recycle(); } catch (Throwable ignored) {}
        }

        nodesSb.append("]");

        StringBuilder sb = new StringBuilder();
        sb.append("{\"status\":\"ok\",\"generation\":").append(session.generation);
        sb.append(",\"package\":");
        appendNullableString(sb, rootPkg);
        sb.append(",\"truncated\":").append(truncated[0]);
        sb.append(",\"count\":").append(emitted[0]);
        sb.append(",\"nodes\":").append(nodesSb.toString());
        sb.append("}");
        return sb.toString();
    }

    private static void walk(AccessibilityNodeInfo node, int depth, int maxDepth, int maxNodes,
                             boolean interactiveOnly, String pkgFilter, UiSession session,
                             StringBuilder nodesSb, int[] emitted, int[] nextId,
                             boolean[] truncated, boolean[] first) {
        if (node == null || truncated[0]) return;
        if (depth > maxDepth) { truncated[0] = true; return; }
        if (emitted[0] >= maxNodes) { truncated[0] = true; return; }

        // Package filter: if set, skip nodes whose package doesn't match? Spec: package optional filter.
        // Apply at node level: if pkgFilter != null and node package !=null and not equals, still need to walk children? Safer: filter emission but continue walking.
        boolean pkgMatches = true;
        if (pkgFilter != null) {
            String np = null;
            try { CharSequence p = node.getPackageName(); np = p == null ? null : p.toString(); } catch (Throwable ignored) {}
            pkgMatches = pkgFilter.equals(np);
        }

        boolean clickable = false, longClickable = false, editable = false, scrollable = false, focusable = false;
        boolean password = false;
        try { clickable = node.isClickable(); } catch (Throwable ignored) {}
        try { longClickable = node.isLongClickable(); } catch (Throwable ignored) {}
        try { editable = node.isEditable(); } catch (Throwable ignored) {}
        try { scrollable = node.isScrollable(); } catch (Throwable ignored) {}
        try { focusable = node.isFocusable(); } catch (Throwable ignored) {}
        try { password = node.isPassword(); } catch (Throwable ignored) {}

        boolean passes = pkgMatches;
        if (interactiveOnly) {
            passes = passes && (clickable || longClickable || scrollable || editable || focusable);
        }

        if (passes) {
            int id = nextId[0]++;
            // Build node JSON; check byte size before emitting? Spec: stop when serialized bytes >256k
            String nodeJson = nodeJson(node, id, depth);
            // Approximate bytes length
            if (nodesSb.length() + nodeJson.length() > MAX_BYTES) {
                truncated[0] = true;
                session.put(id, node);
                return;
            }
            if (!first[0]) nodesSb.append(",");
            first[0] = false;
            nodesSb.append(nodeJson);
            emitted[0]++;
            session.put(id, node);
            if (emitted[0] >= maxNodes) {
                truncated[0] = true;
                // still need to not walk further? walk will check truncated
            }
            if (nodesSb.length() > MAX_BYTES) {
                truncated[0] = true;
            }
        }

        if (truncated[0] && emitted[0] >= maxNodes) {
            // don't walk more if truncated due to cap; but if truncated due to depth? depth sets truncated at entry for that branch only.
            // To keep simple: if emitted cap reached, stop entirely.
            return;
        }
        // If truncated due to byte cap, stop
        if (truncated[0]) {
            // Check if it's byte/maxNodes truncation with emitted reached; otherwise depth truncation shouldn't stop whole walk.
            // Our depth truncation sets truncated but we want to continue siblings. So handle: only stop if emitted>=maxNodes or bytes exceeded.
            if (emitted[0] >= maxNodes || nodesSb.length() > MAX_BYTES) return;
            // depth truncation for this branch, but siblings at shallower depth should continue: reset flag? Spec says stop when emitted==maxNodes or bytes>... truncated=true.
            // Depth exceed is not specified as truncated trigger explicitly, but treat as truncated flag while continuing other branches.
            // Keep flag true but continue walking siblings; we need to allow walk to proceed.
            // We set a local: don't return.
            // However children loop below will be called; deeper nodes will re-set. That's fine.
            // But to avoid early exit above on next call, the entry check `if truncated return` is too strong.
            // workaround: temporarily clear here if not hard cap.
            boolean hard = emitted[0] >= maxNodes || nodesSb.length() > MAX_BYTES;
            if (!hard) {
                // allow continuation; clear flag temporarily, will be re-set when depth exceeds again
                // But final response needs truncated=true if any depth exceeded. Keep a separate sticky? We have only one flag.
                // Simplest: keep truncated true and allow children walk manually below without entry guard.
                // Children calls will hit guard. So clear before recursing and re-set after if depth exceeded? Complex.
                // Approach: proceed to recurse using direct loop below, bypass guard by clearing flag before each child and restoring.
            }
        }

        int childCount = 0;
        try { childCount = node.getChildCount(); } catch (Throwable ignored) { childCount = 0; }
        for (int i = 0; i < childCount; i++) {
            AccessibilityNodeInfo child = null;
            try { child = node.getChild(i); } catch (Throwable ignored) {}
            if (child == null) continue;
            // Temporarily clear truncated if it's only depth-related to allow sibling traversal
            boolean savedTrunc = truncated[0];
            if (savedTrunc && emitted[0] < maxNodes && nodesSb.length() <= MAX_BYTES) {
                truncated[0] = false;
            }
            try {
                walk(child, depth + 1, maxDepth, maxNodes, interactiveOnly, pkgFilter, session, nodesSb, emitted, nextId, truncated, first);
            } catch (Throwable ignored) {}
            // Restore sticky truncated if child set it or was set before
            if (truncated[0] || savedTrunc) {
                truncated[0] = true;
                if (emitted[0] >= maxNodes || nodesSb.length() > MAX_BYTES) {
                    break;
                }
            }
            // Do NOT recycle child: if child was emitted, session.put() holds same instance via WeakReference; recycling here would invalidate stored ref. Session resetRefs()/next tree recycles them. Non-emitted children leak until GC / framework recycle; acceptable tradeoff to keep refs valid.
        }
    }

    private static String nodeJson(AccessibilityNodeInfo node, int id, int depth) {
        String cls = null;
        try { CharSequence c = node.getClassName(); cls = c == null ? null : c.toString(); } catch (Throwable ignored) {}
        String res = null;
        try { res = node.getViewIdResourceName(); } catch (Throwable ignored) {}
        boolean password = false;
        try { password = node.isPassword(); } catch (Throwable ignored) {}
        String text = null;
        if (!password) {
            try { CharSequence t = node.getText(); text = t == null ? null : truncate(t.toString(), 200); } catch (Throwable ignored) {}
        }
        String desc = null;
        if (!password) {
            try { CharSequence d = node.getContentDescription(); desc = d == null ? null : truncate(d.toString(), 200); } catch (Throwable ignored) {}
        }
        Rect r = new Rect();
        try { node.getBoundsInScreen(r); } catch (Throwable ignored) {}
        boolean clickable = false, longClickable = false, editable = false, scrollable = false, checkable = false, checked = false, enabled = false, focusable = false, focused = false;
        try { clickable = node.isClickable(); } catch (Throwable ignored) {}
        try { longClickable = node.isLongClickable(); } catch (Throwable ignored) {}
        try { editable = node.isEditable(); } catch (Throwable ignored) {}
        try { scrollable = node.isScrollable(); } catch (Throwable ignored) {}
        try { checkable = node.isCheckable(); } catch (Throwable ignored) {}
        try { checked = node.isChecked(); } catch (Throwable ignored) {}
        try { enabled = node.isEnabled(); } catch (Throwable ignored) {}
        try { focusable = node.isFocusable(); } catch (Throwable ignored) {}
        try { focused = node.isFocused(); } catch (Throwable ignored) {}
        int childCount = 0;
        try { childCount = node.getChildCount(); } catch (Throwable ignored) {}

        StringBuilder sb = new StringBuilder();
        sb.append("{");
        sb.append("\"id\":").append(id);
        sb.append(",\"cls\":"); appendNullableString(sb, cls);
        sb.append(",\"res\":"); appendNullableString(sb, res);
        sb.append(",\"text\":"); appendNullableString(sb, text);
        sb.append(",\"desc\":"); appendNullableString(sb, desc);
        sb.append(",\"bounds\":[").append(r.left).append(",").append(r.top).append(",").append(r.right).append(",").append(r.bottom).append("]");
        sb.append(",\"clickable\":").append(clickable);
        sb.append(",\"longClickable\":").append(longClickable);
        sb.append(",\"editable\":").append(editable);
        sb.append(",\"scrollable\":").append(scrollable);
        sb.append(",\"checkable\":").append(checkable);
        sb.append(",\"checked\":").append(checked);
        sb.append(",\"enabled\":").append(enabled);
        sb.append(",\"focusable\":").append(focusable);
        sb.append(",\"focused\":").append(focused);
        sb.append(",\"password\":").append(password);
        sb.append(",\"depth\":").append(depth);
        sb.append(",\"childCount\":").append(childCount);
        sb.append("}");
        return sb.toString();
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        if (s.length() <= max) return s;
        return s.substring(0, max);
    }

    // resolveNode with flag whether caller should recycle
    private static class Resolved {
        AccessibilityNodeInfo node;
        boolean recycle;
        Resolved(AccessibilityNodeInfo n, boolean r) { node = n; recycle = r; }
    }

    private static Resolved resolveNode(UiSession session, int ref) {
        if (session == null) return new Resolved(null, false);
        AccessibilityNodeInfo n = null;
        try { n = session.get(ref); } catch (Throwable ignored) {}
        if (n != null) return new Resolved(n, false);
        // Rebuild index
        RemoteAccessibilityService svc = RemoteAccessibilityService.peek();
        if (svc == null) return new Resolved(null, false);
        AccessibilityNodeInfo root = null;
        try { root = svc.getRootInActiveWindow(); } catch (Throwable ignored) {}
        if (root == null) return new Resolved(null, false);
        // Build new map in session.refs up to 1500 cap, walk order ids starting 1
        // We need to collect nodes in walk order (all nodes, same as ui_tree default emit order)
        // Note: ui_tree with filters would differ, but spec says rebuild using same walk-order id as tree walk (non-interactive default).
        // Store into session.refs, but preserve nodes created: they will be recycled by resetRefs later, except resolved one if from rebuilt path caller recycles?
        // Spec: "recycle only nodes your own walk created (mark with boolean)" and "each produced node must be recycled after action completes - so recycle nodes they resolve ONLY when node did not come from session (i.e. rebuilt-index path)"
        // In rebuilt path, nodes ARE stored in session, so they came from session after rebuild. Simplest correct: rebuild, retrieve, mark recycle=true and caller recycles that one, but session WeakRef will dangle (get returns recycled node). To avoid double, after recycle remove? We'll mark recycle=true and caller recycles; session still holds weak ref to recycled node but get will return it (recycled). Acceptable per spec's simplest approach note.
        // Instead, collect list and put into session, then get.
        try {
            List<AccessibilityNodeInfo> all = new ArrayList<AccessibilityNodeInfo>();
            collect(root, all, HARD_MAX_NODES);
            synchronized (session) {
                // clear existing refs manually without recycling? resetRefs increments generation; spec says store into session.refs (not reset). 
                // Clear old entries: recycle old weak refs
                try {
                    for (int i = session.refs.size() - 1; i >= 0; i--) {
                        try { AccessibilityNodeInfo old = session.refs.valueAt(i).get(); if (old != null && old != root) { /* don't recycle root's collected? collected are children copies */ } } catch (Throwable ignored) {}
                    }
                } catch (Throwable ignored) {}
                session.refs.clear();
                for (int i = 0; i < all.size(); i++) {
                    int id = i + 1;
                    session.put(id, all.get(i));
                }
            }
            AccessibilityNodeInfo found = null;
            try { found = session.get(ref); } catch (Throwable ignored) {}
            // Recycle all collected except found (caller will recycle found if recycle=true)
            // But if we recycle others, session weak refs dangle for them. That's intentional cleanup for rebuilt nodes not needed.
            // However spec says rebuild store into session.refs - if we recycle others immediately, they become invalid.
            // Alternative: don't recycle others; let resetRefs on next ui_tree recycle them. And caller recycles only resolved.
            // That leaves others live in session.
            // So do NOT recycle others here.
            if (found != null) {
                // mark recycle=true per spec (rebuilt path)
                return new Resolved(found, true);
            }
            // Not found: recycle all collected to avoid leak, and clear session?
            for (int i = 0; i < all.size(); i++) {
                try { all.get(i).recycle(); } catch (Throwable ignored) {}
            }
            try { synchronized (session) { session.refs.clear(); } } catch (Throwable ignored) {}
            return new Resolved(null, false);
        } catch (Throwable ignored) {
            try { if (root != null) root.recycle(); } catch (Throwable ignored2) {}
            return new Resolved(null, false);
        }
        // Note root recycling: collected nodes are separate AccessibilityNodeInfo instances from getChild; root itself is first in all if collect includes it.
        // If found, caller recycles found; root instance in all[0] is same as root? collect adds root itself (same object) - if found is root and caller recycles, fine. If found is not root, root remains in session weak ref but also referenced by all list; not recycled here to avoid recycling found's parent etc. Leaked until next resetRefs recycles via weak refs (all nodes in session). Good.
    }

    private static void collect(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out, int cap) {
        if (node == null || out.size() >= cap) return;
        out.add(node);
        int cc = 0;
        try { cc = node.getChildCount(); } catch (Throwable ignored) {}
        for (int i = 0; i < cc; i++) {
            AccessibilityNodeInfo child = null;
            try { child = node.getChild(i); } catch (Throwable ignored) {}
            if (child == null) continue;
            collect(child, out, cap);
            if (out.size() >= cap) {
                // child already added in collect; don't recycle
                break;
            }
        }
    }

    private static void maybeRecycle(Resolved r) {
        if (r != null && r.recycle && r.node != null) {
            try { r.node.recycle(); } catch (Throwable ignored) {}
        }
    }

    private static void settle(String json) {
        try {
            if (!UiJson.boolField(json, "settle", true)) return;
        } catch (Throwable ignored) {}
        try { UiIdleTracker.awaitIdle(1500L); } catch (Throwable ignored) {}
    }

    private static String click(String json, UiSession session) {
        RemoteAccessibilityService svc = RemoteAccessibilityService.peek();
        if (svc == null) return error("accessibility service not enabled");
        int ref = UiJson.intField(json, "ref", -1);
        Resolved r = resolveNode(session, ref);
        if (r == null || r.node == null) return error("stale ref; re-fetch ui_tree");
        AccessibilityNodeInfo node = r.node;
        boolean ok = false;
        try {
            boolean enabled = false;
            try { enabled = node.isEnabled(); } catch (Throwable ignored) {}
            if (enabled) {
                try { ok = node.performAction(AccessibilityNodeInfo.ACTION_CLICK); } catch (Throwable ignored) { ok = false; }
            }
        } catch (Throwable ignored) {}
        maybeRecycle(r);
        if (!ok) return error("click failed");
        settle(json);
        return "{\"status\":\"ok\",\"executed\":\"node\"}";
    }

    private static String action(String json, UiSession session) {
        RemoteAccessibilityService svc = RemoteAccessibilityService.peek();
        if (svc == null) return error("accessibility service not enabled");
        int ref = UiJson.intField(json, "ref", -1);
        String action = UiJson.field(json, "action");
        if (action == null) action = "";
        // set_text / clear_text handled via doSetText
        if ("set_text".equals(action) || "clear_text".equals(action)) {
            String txt = "clear_text".equals(action) ? "" : UiJson.field(json, "text");
            // delegate to same code path as ui_set_text, but need action name preserved in ok response per spec: {"status":"ok","action":<action>}
            // setTextInternal returns ok or error string; we need to adapt: if ok, return action response
            String res = doSetText(json, session, txt, action);
            return res;
        }
        Resolved r = resolveNode(session, ref);
        if (r == null || r.node == null) return error("stale ref; re-fetch ui_tree");
        AccessibilityNodeInfo node = r.node;
        int act = -1;
        if ("click".equals(action)) act = AccessibilityNodeInfo.ACTION_CLICK;
        else if ("long_click".equals(action)) act = AccessibilityNodeInfo.ACTION_LONG_CLICK;
        else if ("focus".equals(action)) act = AccessibilityNodeInfo.ACTION_FOCUS;
        else if ("scroll_forward".equals(action)) act = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
        else if ("scroll_backward".equals(action)) act = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
        else if ("select".equals(action)) act = AccessibilityNodeInfo.ACTION_SELECT;
        else if ("expand".equals(action)) act = AccessibilityNodeInfo.ACTION_EXPAND;
        else if ("collapse".equals(action)) act = AccessibilityNodeInfo.ACTION_COLLAPSE;
        else {
            maybeRecycle(r);
            return error("action failed: " + action);
        }
        boolean ok = false;
        try { ok = node.performAction(act); } catch (Throwable ignored) { ok = false; }
        maybeRecycle(r);
        if (!ok) return error("action failed: " + action);
        settle(json);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"status\":\"ok\",\"action\":");
        appendNullableString(sb, action);
        sb.append("}");
        return sb.toString();
    }

    private static String setText(String json, UiSession session) {
        String txt = UiJson.field(json, "text");
        // For ui_set_text, ok response spec ambiguous; delegate with action="set_text" but caller expects ok.
        // Spec: delegate to same code path as ui_action set_text. ui_action ok is {"status":"ok","action":...}
        // For ui_set_text, return same shape for consistency, or {"status":"ok"}? Use action shape.
        return doSetText(json, session, txt, "set_text");
    }

    private static String doSetText(String json, UiSession session, String txt, String actionName) {
        RemoteAccessibilityService svc = RemoteAccessibilityService.peek();
        if (svc == null) return error("accessibility service not enabled");
        int ref = UiJson.intField(json, "ref", -1);
        if (txt == null && !"clear_text".equals(actionName)) {
            // requires non-null text for set_text
            // Spec doesn't give explicit message; use action failed
            return error("action failed: set_text");
        }
        if (txt == null) txt = "";
        Resolved r = resolveNode(session, ref);
        if (r == null || r.node == null) return error("stale ref; re-fetch ui_tree");
        AccessibilityNodeInfo node = r.node;
        boolean password = false;
        try { password = node.isPassword(); } catch (Throwable ignored) {}
        if (password && !UiJson.boolField(json, "allow_secure", false)) {
            maybeRecycle(r);
            return error("set_text on password field requires allow_secure");
        }
        try {
            Object editableText = null;
            try { java.lang.reflect.Method m = node.getClass().getMethod("getEditableText"); editableText = m.invoke(node); } catch (Throwable ignored) {}
            if (editableText != null) {
                boolean isEditable = false;
                try { isEditable = node.isEditable(); } catch (Throwable ignored) {}
                if (!isEditable) {
                    maybeRecycle(r);
                    return error("node is not editable");
                }
            }
        } catch (Throwable ignored) {}
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, txt);
        boolean ok = false;
        try { ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args); } catch (Throwable ignored) { ok = false; }
        maybeRecycle(r);
        if (!ok) return error("action failed: " + actionName);
        settle(json);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"status\":\"ok\",\"action\":");
        appendNullableString(sb, actionName);
        sb.append("}");
        return sb.toString();
    }

    private static DisplayMetrics displayMetrics(RemoteAccessibilityService svc) {
        try {
            if (svc != null) {
                DisplayMetrics dm = svc.getResources().getDisplayMetrics();
                if (dm != null) return dm;
            }
        } catch (Throwable ignored) {}
        DisplayMetrics dm = new DisplayMetrics();
        try { dm.widthPixels = 1080; dm.heightPixels = 1920; } catch (Throwable ignored) {}
        return dm;
    }

    private static int clampX(int x, DisplayMetrics dm) {
        if (dm == null || dm.widthPixels <= 0) return Math.max(0, x);
        if (x < 0) return 0;
        if (x >= dm.widthPixels) return dm.widthPixels - 1;
        return x;
    }
    private static int clampY(int y, DisplayMetrics dm) {
        if (dm == null || dm.heightPixels <= 0) return Math.max(0, y);
        if (y < 0) return 0;
        if (y >= dm.heightPixels) return dm.heightPixels - 1;
        return y;
    }

    private static boolean dispatchGesture(RemoteAccessibilityService svc, GestureDescription desc) {
        if (svc == null || desc == null) return false;
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] result = new boolean[]{false};
        AccessibilityService.GestureResultCallback cb = new AccessibilityService.GestureResultCallback() {
            @Override public void onCompleted(GestureDescription gestureDescription) { result[0] = true; latch.countDown(); }
            @Override public void onCancelled(GestureDescription gestureDescription) { result[0] = false; latch.countDown(); }
        };
        Handler handler = null;
        try { handler = new Handler(Looper.getMainLooper()); } catch (Throwable ignored) {}
        boolean dispatched = false;
        try {
            if (handler != null) dispatched = svc.dispatchGesture(desc, cb, handler);
            else dispatched = svc.dispatchGesture(desc, cb, null);
        } catch (Throwable ignored) { dispatched = false; }
        if (!dispatched) return false;
        try {
            latch.await(5000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return result[0];
    }

    private static String tap(String json) {
        RemoteAccessibilityService svc = RemoteAccessibilityService.peek();
        if (svc == null) return error("accessibility service not enabled");
        int x = UiJson.intField(json, "x", 0);
        int y = UiJson.intField(json, "y", 0);
        DisplayMetrics dm = displayMetrics(svc);
        x = clampX(x, dm); y = clampY(y, dm);
        Path path = new Path();
        path.moveTo(x, y);
        path.lineTo(x, y);
        GestureDescription desc = null;
        try { desc = new GestureDescription.Builder().addStroke(new StrokeDescription(path, 0L, 50L)).build(); } catch (Throwable ignored) { return error("gesture failed"); }
        boolean ok = dispatchGesture(svc, desc);
        if (!ok) return error("gesture failed");
        settle(json);
        return "{\"status\":\"ok\",\"executed\":\"tap\"}";
    }

    private static String swipe(String json) {
        RemoteAccessibilityService svc = RemoteAccessibilityService.peek();
        if (svc == null) return error("accessibility service not enabled");
        int x1 = UiJson.intField(json, "x1", 0);
        int y1 = UiJson.intField(json, "y1", 0);
        int x2 = UiJson.intField(json, "x2", 0);
        int y2 = UiJson.intField(json, "y2", 0);
        long durationMs = UiJson.longField(json, "duration_ms", 300L);
        DisplayMetrics dm = displayMetrics(svc);
        x1 = clampX(x1, dm); y1 = clampY(y1, dm); x2 = clampX(x2, dm); y2 = clampY(y2, dm);
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        GestureDescription desc = null;
        try { desc = new GestureDescription.Builder().addStroke(new StrokeDescription(path, 0L, Math.max(16L, durationMs))).build(); } catch (Throwable ignored) { return error("gesture failed"); }
        boolean ok = dispatchGesture(svc, desc);
        if (!ok) return error("gesture failed");
        settle(json);
        return "{\"status\":\"ok\",\"executed\":\"swipe\"}";
    }

    private static String global(String json) {
        RemoteAccessibilityService svc = RemoteAccessibilityService.peek();
        if (svc == null) return error("accessibility service not enabled");
        String action = UiJson.field(json, "action");
        if (action == null) action = "";
        int act = -1;
        boolean known = true;
        if ("back".equals(action)) act = AccessibilityService.GLOBAL_ACTION_BACK;
        else if ("home".equals(action)) act = AccessibilityService.GLOBAL_ACTION_HOME;
        else if ("recents".equals(action)) act = AccessibilityService.GLOBAL_ACTION_RECENTS;
        else if ("notifications".equals(action)) act = AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS;
        else if ("quick_settings".equals(action)) act = AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS;
        else if ("power".equals(action)) act = AccessibilityService.GLOBAL_ACTION_POWER_DIALOG;
        else if ("lock".equals(action)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                act = AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN;
            } else {
                return error("lock requires Android 8+");
            }
        } else {
            known = false;
        }
        if (!known) return error("unknown global action");
        boolean ok = false;
        try { ok = svc.performGlobalAction(act); } catch (Throwable ignored) { ok = false; }
        if (!ok) {
            // Spec doesn't define failure message for global; treat as error with unknown? Use generic
            // But ok response only on success; failure should be error. Use "global action failed" as sensible.
            // Deviation noted.
            return error("global action failed");
        }
        settle(json);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"status\":\"ok\",\"action\":");
        appendNullableString(sb, action);
        sb.append("}");
        return sb.toString();
    }

    private static String launch(String json) {
        String pkg = UiJson.field(json, "package");
        if (pkg == null || pkg.trim().isEmpty()) return error("no launcher activity");
        Context ctx = null;
        try { ctx = appContext(); } catch (Throwable ignored) {}
        if (ctx == null) return error("no launcher activity");
        PackageManager pm = null;
        try { pm = ctx.getPackageManager(); } catch (Throwable ignored) {}
        if (pm == null) return error("no launcher activity");
        Intent i = null;
        try { i = pm.getLaunchIntentForPackage(pkg); } catch (Throwable ignored) {}
        if (i == null) return error("no launcher activity");
        try { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); } catch (Throwable ignored) {}
        try { ctx.startActivity(i); } catch (Throwable ignored) { return error("no launcher activity"); }
        settle(json);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"status\":\"ok\",\"package\":");
        appendNullableString(sb, pkg);
        sb.append("}");
        return sb.toString();
    }

    private static void appendNullableString(StringBuilder sb, String s) {
        if (s == null) sb.append("null");
        else sb.append("\"").append(UiJson.escape(s)).append("\"");
    }

    private static String error(String msg) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"status\":\"error\",\"message\":");
        appendNullableString(sb, msg == null ? "" : msg);
        sb.append("}");
        return sb.toString();
    }

    private static void audit(String type, String summary) {
        try {
            RemoteEventLog.post("ui " + type + " " + (summary == null ? "" : summary));
        } catch (Throwable ignored) {}
    }
}
