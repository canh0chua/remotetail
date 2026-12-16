package com.remotetail.remoteserver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Shell-only hook: the agent (via USB adb) adds a peer to the whitelist
 * without showing an Approve/Deny notification. exported=false so only
 * uid 2000 (adb / shell) can fire it; no other app can bypass the gate.
 */
public class WhitelistShellReceiver extends BroadcastReceiver {
    public static final String ACTION_ADD = "com.remotetail.WHITELIST_ADD";
    public static final String ACTION_REMOVE = "com.remotetail.WHITELIST_REMOVE";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        String peer = intent.getStringExtra("peer");
        if (peer == null || peer.trim().isEmpty()) {
            RemoteEventLog.post("adb: whitelist broadcast ignored (missing peer)");
            return;
        }
        Context appContext = context.getApplicationContext();
        if (ACTION_ADD.equals(action)) {
            RemoteConfig.addToWhitelist(appContext, peer);
            // Resolve any pending approval for this peer so the waiting
            // server thread unblocks instead of timing out.
            WhitelistApprovalService.decide(appContext, peer, true);
            RemoteEventLog.post("adb: whitelisted peer " + peer);
        } else if (ACTION_REMOVE.equals(action)) {
            RemoteConfig.removeFromWhitelist(appContext, peer);
            RemoteEventLog.post("adb: removed peer " + peer);
        }
    }
}
