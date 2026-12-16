package com.remotetail.remoteserver;

import android.content.Context;

import com.remotetail.utils.Utils;

import java.security.SecureRandom;
import java.util.Locale;

/**
 * RemoteTail's own settings: port, bind scope, access token, autostart.
 *
 * RemoteTail's own preferences, independent of any other settings store in
 * the app.
 *
 * Defaults are deliberately conservative: tailscale-only scope (SCOPE_TAILSCALE),
 * a port in the IANA ephemeral range but fixed at 5555-ish so the desktop client
 * can be told once, and an empty token which *disables* the server rather than
 * silently letting anyone in.
 */
public final class RemoteConfig {

    private static final String KEY_PORT = "remotetail_port";
    private static final String KEY_SCOPE = "remotetail_scope";
    private static final String KEY_TOKEN = "remotetail_token";
    private static final String KEY_TOKEN_REVEALED = "remotetail_token_revealed";
    private static final String KEY_AUTOSTART = "remotetail_autostart";
    private static final String KEY_WAS_RUNNING = "remotetail_was_running";
    private static final String KEY_WHITELIST_MODE = "remotetail_whitelist_mode";
    private static final String KEY_WHITELIST = "remotetail_whitelist";
    private static final String KEY_WHITELIST_AUTO_TAILSCALE = "remotetail_whitelist_auto_tailscale";
    private static final String KEY_UI_CONTROL = "remotetail_ui_control_enabled";
    private static final String KEY_KEEP_AWAKE = "remotetail_keep_awake_enabled";

    public static final int DEFAULT_PORT = 5555;
    public static final int DEFAULT_SCOPE = NetworkInterceptor.SCOPE_TAILSCALE;
    public static final String DEFAULT_TOKEN = "";

    private RemoteConfig() {
    }

    public static int port(Context context) {
        return Utils.getInt(KEY_PORT, DEFAULT_PORT, context);
    }

    public static void setPort(Context context, int port) {
        Utils.saveInt(KEY_PORT, port, context);
    }

    public static int scope(Context context) {
        return Utils.getInt(KEY_SCOPE, DEFAULT_SCOPE, context);
    }

    public static void setScope(Context context, int scope) {
        if (scope != NetworkInterceptor.SCOPE_TAILSCALE
                && scope != NetworkInterceptor.SCOPE_ALL
                && scope != NetworkInterceptor.SCOPE_LAN) {
            scope = DEFAULT_SCOPE;
        }
        Utils.saveInt(KEY_SCOPE, scope, context);
    }

    /**
     * The shared secret every client must present after connecting.
     *
     * An empty value means "no token configured", and the server refuses to
     * start in that case: a privileged shell listener with no credential is
     * equivalent to an unauthenticated adbd, which is precisely the situation
     * the user asked to avoid.
     */
    public static String token(Context context) {
        return Utils.getString(KEY_TOKEN, DEFAULT_TOKEN, context);
    }

    public static boolean hasToken(Context context) {
        String token = token(context);
        return token != null && !token.trim().isEmpty();
    }

    /**
     * A 128-bit token as 32 hex characters: beyond any remote brute force, and
     * safe to paste into a shell command without quoting problems.
     */
    public static String generateToken() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b));
        }
        return sb.toString();
    }

    /**
     * Generates and SAVES a token, for the first-run path where nobody has
     * typed one and the dialog should not have to.
     *
     * Idempotent: an existing token is never overwritten, so an update or a
     * fresh install cannot silently replace a credential the user has already
     * handed out.
     */
    public static String ensureToken(Context context) {
        String existing = token(context);
        if (existing != null && !existing.trim().isEmpty()) {
            return existing;
        }
        String generated = generateToken();
        setToken(context, generated);
        return generated;
    }

    /**
     * Whether the one-time "here is your access token" dialog has run.
     *
     * Sticky, so an update never re-shows a token the user may have already
     * copied: the settings sheet remains the place to read it at any time.
     */
    public static boolean tokenRevealed(Context context) {
        return Utils.getBoolean(KEY_TOKEN_REVEALED, false, context);
    }

    public static void setTokenRevealed(Context context, boolean revealed) {
        Utils.saveBoolean(KEY_TOKEN_REVEALED, revealed, context);
    }

    public static boolean tokenValid(Context context, String presented) {
        if (!hasToken(context)) {
            return false;
        }
        String expected = token(context);
        if (presented == null || presented.length() != expected.length()) {
            // Length check first so a wrong-length candidate cannot short
            // circuit the comparison on a prefix match.
            return false;
        }
        int diff = 0;
        for (int i = 0; i < expected.length(); i++) {
            diff |= expected.charAt(i) ^ presented.charAt(i);
        }
        return diff == 0;
    }

    public static void setToken(Context context, String token) {
        Utils.saveString(KEY_TOKEN, token.trim(), context);
    }

    /**
     * Whether the socket was running the last time the process went away.
     *
     * This is not a "should it be running" preference: autostart() is that.
     * This one is state, so a reboot or app update can restore what the user
     * actually had. Writing it on start and clearing it on stop is what makes
     * MY_PACKAGE_REPLACED behave like a crash-restart instead of losing the
     * setting.
     */
    public static boolean wasRunning(Context context) {
        return Utils.getBoolean(KEY_WAS_RUNNING, false, context);
    }

    public static void setWasRunning(Context context, boolean running) {
        Utils.saveBoolean(KEY_WAS_RUNNING, running, context);
    }

    public static boolean autostart(Context context) {
        return Utils.getBoolean(KEY_AUTOSTART, false, context);
    }

    public static void setAutostart(Context context, boolean enabled) {
        Utils.saveBoolean(KEY_AUTOSTART, enabled, context);
    }

    /**
     * Whitelist mode: when on, every client is remembered only after the user
     * explicitly approves it via a notification. Until approved, no IP is
     * remembered. In this mode the token is not required — the whitelist is the
     * auth boundary — but the token can still be configured and enforced if the
     * user prefers a belt-and-braces setup.
     */
    public static boolean whitelistMode(Context context) {
        return Utils.getBoolean(KEY_WHITELIST_MODE, false, context);
    }

    public static void setWhitelistMode(Context context, boolean enabled) {
        Utils.saveBoolean(KEY_WHITELIST_MODE, enabled, context);
    }

    /**
     * Optional convenience: when on and whitelist mode is active, Tailscale peers
     * (100.64.0.0/10) are implicitly approved, while LAN peers still require a
     * one-time notification approval.
     */
    public static boolean whitelistAutoTailscale(Context context) {
        return Utils.getBoolean(KEY_WHITELIST_AUTO_TAILSCALE, false, context);
    }

    public static void setWhitelistAutoTailscale(Context context, boolean enabled) {
        Utils.saveBoolean(KEY_WHITELIST_AUTO_TAILSCALE, enabled, context);
    }

    /**
     * Whether remote clients may drive the UI through the accessibility service.
     *
     * Defaults to off: the accessibility service is a strictly more powerful
     * capability than the shell channel beside it, so it needs its own opt-in
     * rather than riding along with the server being started. Turning this off
     * also acts as a local kill switch - every ui_* command is refused without
     * touching the shell channel or the socket itself.
     */
    public static boolean uiControlEnabled(Context context) {
        return Utils.getBoolean(KEY_UI_CONTROL, false, context);
    }

    public static void setUiControlEnabled(Context context, boolean enabled) {
        Utils.saveBoolean(KEY_UI_CONTROL, enabled, context);
    }

    /**
     * Whether the running server holds a PARTIAL_WAKE_LOCK so the device stays
     * responsive and the session survives screen-off. The screen itself still
     * turns off on the system timeout; a secure lock screen (PIN/pattern) can
     * still lock the device - no app can bypass that. Defaults to off.
     */
    public static boolean keepAwakeEnabled(Context context) {
        return Utils.getBoolean(KEY_KEEP_AWAKE, false, context);
    }

    public static void setKeepAwakeEnabled(Context context, boolean enabled) {
        Utils.saveBoolean(KEY_KEEP_AWAKE, enabled, context);
    }

    /**
     * The set of peer IPs the user has explicitly approved. Stored as a
     * newline-separated string; an empty string means "no approved peers".
     */
    public static String whitelist(Context context) {
        return Utils.getString(KEY_WHITELIST, "", context);
    }

    public static java.util.Set<String> whitelistSet(Context context) {
        java.util.Set<String> out = new java.util.HashSet<>();
        String raw = whitelist(context);
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        for (String line : raw.split("\n")) {
            String trimmed = line == null ? "" : line.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    public static boolean isWhitelisted(Context context, String host) {
        if (host == null || host.isEmpty()) {
            return false;
        }
        return whitelistSet(context).contains(host);
    }

    public static void addToWhitelist(Context context, String host) {
        if (host == null || host.isEmpty()) {
            return;
        }
        java.util.Set<String> set = whitelistSet(context);
        if (set.contains(host)) {
            return;
        }
        set.add(host);
        StringBuilder sb = new StringBuilder();
        for (String entry : set) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(entry);
        }
        Utils.saveString(KEY_WHITELIST, sb.toString(), context);
    }

    public static void removeFromWhitelist(Context context, String host) {
        if (host == null || host.isEmpty()) {
            return;
        }
        java.util.Set<String> set = whitelistSet(context);
        if (set.remove(host)) {
            StringBuilder sb = new StringBuilder();
            for (String entry : set) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(entry);
            }
            Utils.saveString(KEY_WHITELIST, sb.toString(), context);
        }
    }
}