package com.remotetail.dialogs;

import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.EditText;
import android.widget.RadioButton;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.switchmaterial.SwitchMaterial;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;
import com.google.android.material.textview.MaterialTextView;
import com.remotetail.R;
import com.remotetail.remoteserver.NetworkInterceptor;
import com.remotetail.remoteserver.RemoteConfig;
import com.remotetail.remoteserver.RemoteEventLog;
import com.remotetail.remoteserver.RemoteServerService;
import com.remotetail.remoteserver.ShizukuRunner;

import android.view.ViewGroup;
import java.util.ArrayList;
import java.util.List;


/**
 * Configures and toggles the RemoteTail control socket.
 *
 * Everything security-relevant lives in this one dialog so it cannot be
 * configured in isolation from its consequences: token, scope and the on/off
 * switch appear together, and each scope spells out who can connect.
 *
 * The server refuses to start without a token, so the switch stays disabled
 * until one is set; otherwise a user could flip it and get no explanation for
 * why nothing happened.
 *
 * Every control persists the moment it changes. There is no Apply button: on a
 * tall screen the old apply/cancel row fell below the bottom sheet's visible
 * area, so an edit looked applied but never was. Dismissing the sheet now has
 * nothing to commit, because there is nothing left uncommitted.
 */
public class RemoteTailSettingsDialog extends BottomSheetDialog {

    // Live view references, retained for onShow() refresh: the dialog may
    // become visible again (behaviour state) after the service failed to
    // start in the background, and the error line must be re-read then,
    // not only when the constructor / Apply ran.
    private MaterialTextView mStatusText;
    private MaterialTextView mErrorText;
    private MaterialTextView mUiControlStatus;
    private SwitchMaterial mUiControlSwitch;
    private RadioButton mScopeTailscale;
    private RadioButton mScopeLan;
    private RadioButton mScopeAll;

    public RemoteTailSettingsDialog(final Context context) {
        super(context);

        View view = View.inflate(context, R.layout.layout_remotetail_settings, null);

        final MaterialTextView statusText = view.findViewById(R.id.status_text);
        final MaterialTextView errorText = view.findViewById(R.id.error_text);
        final SwitchMaterial serverSwitch = view.findViewById(R.id.server_switch);
        final RadioButton scopeTailscale = view.findViewById(R.id.scope_tailscale);
        final RadioButton scopeLan = view.findViewById(R.id.scope_lan);
        final RadioButton scopeAll = view.findViewById(R.id.scope_all);
        final TextInputEditText tokenInput = view.findViewById(R.id.token_input);
        final EditText portInput = view.findViewById(R.id.port_input);
        final MaterialButton generate = view.findViewById(R.id.generate_button);
        final SwitchMaterial uiControlSwitch = view.findViewById(R.id.ui_control_switch);
        final MaterialTextView uiControlStatus = view.findViewById(R.id.ui_control_status);
        final MaterialButton openA11yButton = view.findViewById(R.id.open_a11y_button);

        // Retain for refreshOnShow(): views are found once, here.
        mStatusText = statusText;
        mErrorText = errorText;
        mUiControlStatus = uiControlStatus;
        mUiControlSwitch = uiControlSwitch;
        mScopeTailscale = scopeTailscale;
        mScopeLan = scopeLan;
        mScopeAll = scopeAll;

        final SwitchMaterial whitelistSwitch = view.findViewById(R.id.whitelist_switch);
        final SwitchMaterial whitelistAutoSwitch = view.findViewById(R.id.whitelist_auto_tailscale_switch);
        final MaterialTextView whitelistModeDesc = view.findViewById(R.id.whitelist_mode_desc);
        final MaterialTextView whitelistListTitle = view.findViewById(R.id.whitelist_list_title);
        final MaterialTextView whitelistAutoDesc = view.findViewById(R.id.whitelist_auto_tailscale_desc);
        final MaterialTextView whitelistEmpty = view.findViewById(R.id.whitelist_empty_text);
        final ViewGroup whitelistContainer = view.findViewById(R.id.whitelist_list_container);
        final TextInputLayout whitelistInputLayout = view.findViewById(R.id.whitelist_input_layout);
        final TextInputEditText whitelistInput = view.findViewById(R.id.whitelist_input);
        final MaterialButton whitelistAddButton = view.findViewById(R.id.whitelist_add_button);

        whitelistAutoSwitch.setChecked(RemoteConfig.whitelistAutoTailscale(context));
        boolean whitelistMode = RemoteConfig.whitelistMode(context);
        whitelistSwitch.setChecked(whitelistMode);
        whitelistAutoSwitch.setVisibility(whitelistMode ? View.VISIBLE : View.GONE);
        whitelistAutoDesc.setVisibility(whitelistMode ? View.VISIBLE : View.GONE);
        updateWhitelistUI(whitelistSwitch, whitelistModeDesc, whitelistEmpty, whitelistContainer, context);

        if (whitelistAddButton != null) {
            whitelistAddButton.setOnClickListener(v -> {
                String ip = textOf(whitelistInput).trim();
                if (!isIpv4Address(ip)) {
                    whitelistInputLayout.setError(
                            context.getString(R.string.remotetail_whitelist_invalid_ip));
                    RemoteEventLog.post("manual whitelist add rejected (not an IPv4 address): \""
                            + ip + "\"");
                    return;
                }
                whitelistInputLayout.setError(null);
                RemoteConfig.addToWhitelist(context, ip);
                RemoteEventLog.post(context.getString(R.string.remotetail_whitelist_added, ip));
                whitelistInput.setText("");
                updateWhitelistUI(whitelistSwitch, whitelistModeDesc, whitelistEmpty,
                        whitelistContainer, context);
                if (mStatusText != null) {
                    refreshOnShow();
                }
            });
        }

        uiControlSwitch.setOnCheckedChangeListener((btn, checked) ->
                updateUiControlStatus(uiControlStatus, checked, context));
        if (openA11yButton != null) {
            openA11yButton.setOnClickListener(v -> {
                Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(intent);
            });
        }

        boolean hasToken = RemoteConfig.hasToken(context);
        serverSwitch.setEnabled(whitelistMode || hasToken);

        // Surface Shizuku state in the dialog itself: flipping the server
        // switch starts a service that silently could not execute anything on
        // a device without Shizuku (or without the permission), with no
        // explanation otherwise.
        String shizukuWarning = ShizukuRunner.unavailableReason(context);
        if (shizukuWarning != null) {
            statusText.setText(shizukuWarning);
        }

        applySummary(statusText, errorText, context, scopeOf(scopeTailscale, scopeLan, scopeAll));

        // Scope persists on selection: with no Apply, a radio click that only
        // redrew the summary left the stored scope unchanged, which is worse
        // than the old behaviour because it looked like nothing was wrong.
        View.OnClickListener refresh = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int previous = RemoteConfig.scope(context);
                int next = scopeOf(scopeTailscale, scopeLan, scopeAll);
                applySummary(statusText, errorText, context, next);
                persistAll(whitelistSwitch, whitelistAutoSwitch, uiControlSwitch,
                        tokenInput, portInput, scopeTailscale, scopeLan, scopeAll,
                        serverSwitch, context);
                // Scope is read once when the service starts; a persisted change
                // does nothing to the live socket. If it's listening and the scope
                // actually changed, restart it so the new bind takes effect.
                if (previous != next && RemoteServerService.isListening()) {
                    serverSwitch.setEnabled(false);
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            RemoteServerService.restart(context);
                            if (v.getContext() instanceof android.app.Activity) {
                                android.app.Activity act = (android.app.Activity) v.getContext();
                                act.runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        serverSwitch.setEnabled(true);
                                    }
                                });
                            }
                        }
                    }).start();
                }
            }
        };
        scopeTailscale.setOnClickListener(refresh);
        scopeLan.setOnClickListener(refresh);
        scopeAll.setOnClickListener(refresh);

        // Restoring stored values fires the change listeners below, which is
        // NOT a user edit: without this guard, merely opening the sheet would
        // re-persist the state it just read, and - worse - would stop a
        // running server because serverSwitch has not been restored yet.
        final boolean[] initializing = {true};

        // Token and port persist on every keystroke. Both have validation: a
        // half-typed port must never be written (it would stop the service on
        // the next start), so the field keeps its error and the last good
        // value stays saved. A cleared token is refused unless whitelist mode
        // is on, for the same reason the old Apply refused it.
        final boolean[] suppressTextListener = {false};
        tokenInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void afterTextChanged(android.text.Editable s) {
                if (suppressTextListener[0]) {
                    return;
                }
                String token = s.toString().trim();
                if (token.isEmpty() && !whitelistSwitch.isChecked()) {
                    tokenInput.setError(
                            context.getString(R.string.remotetail_token_required));
                    return;
                }
                tokenInput.setError(null);
                RemoteConfig.setToken(context, token);
                applySummary(statusText, errorText, context,
                        scopeOf(scopeTailscale, scopeLan, scopeAll));
            }
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
        });

        portInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void afterTextChanged(android.text.Editable s) {
                if (suppressTextListener[0]) {
                    return;
                }
                String portText = s.toString().trim();
                if (portText.isEmpty()) {
                    return;
                }
                int port;
                try {
                    port = Integer.parseInt(portText);
                } catch (NumberFormatException e) {
                    portInput.setError(context.getString(R.string.remotetail_port_invalid));
                    return;
                }
                if (port < 1024 || port > 65535) {
                    portInput.setError(context.getString(R.string.remotetail_port_range));
                    return;
                }
                portInput.setError(null);
                RemoteConfig.setPort(context, port);
            }
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
        });



        generate.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // Generate means "give me a NEW random token", so it must not
                // use ensureToken(): that helper is idempotent by design and
                // returns the EXISTING token when one is already set, which
                // made this button look dead - the field just showed back the
                // same value it already had.
                String token = RemoteConfig.generateToken();
                RemoteConfig.setToken(context, token);
                // setText() fires the token TextWatcher above; suppress it so
                // the generated value is written once, by the explicit call.
                suppressTextListener[0] = true;
                tokenInput.setText(token);
                tokenInput.setSelection(token.length());
                suppressTextListener[0] = false;
                serverSwitch.setEnabled(true);
                tokenInput.setError(null);
                applySummary(statusText, errorText, context,
                        scopeOf(scopeTailscale, scopeLan, scopeAll));
                // The new value is the credential the user has to hand out, so
                // show it in the one-tap-copy sheet instead of leaving it at the
                // bottom of a scrollable form.
                RemoteConfig.setTokenRevealed(context, true);
                new TokensRevealDialog(context, token).show();
            }
        });

        // NOTE: no persistAll() here. This runs BEFORE the stored values are
        // restored below, so serverSwitch is still false and token/port are
        // still empty. Writing those would stop a running server (matching
        // "opening settings turns it off") and would overwrite a saved token
        // with an empty string (matching "the token I typed does not save").
        // Everything persists from its own listener, after restore.

        whitelistSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (initializing[0]) {
                return;
            }
            whitelistModeDesc.setVisibility(checked ? View.VISIBLE : View.GONE);
            whitelistAutoSwitch.setVisibility(checked ? View.VISIBLE : View.GONE);
            whitelistAutoDesc.setVisibility(checked ? View.VISIBLE : View.GONE);
            whitelistListTitle.setVisibility(checked ? View.VISIBLE : View.GONE);
            whitelistEmpty.setVisibility(checked ? View.VISIBLE : View.GONE);
            whitelistContainer.setVisibility(checked ? View.VISIBLE : View.GONE);
            View addLayout = findViewById(R.id.whitelist_input_layout);
            if (addLayout != null) addLayout.setVisibility(checked ? View.VISIBLE : View.GONE);
            View addBtn = findViewById(R.id.whitelist_add_button);
            if (addBtn != null) addBtn.setVisibility(checked ? View.VISIBLE : View.GONE);
            updateWhitelistUI(whitelistSwitch, whitelistModeDesc, whitelistEmpty, whitelistContainer, context);
            serverSwitch.setEnabled(checked || RemoteConfig.hasToken(context));
            persistAll(whitelistSwitch, whitelistAutoSwitch, uiControlSwitch,
                    tokenInput, portInput, scopeTailscale, scopeLan, scopeAll,
                    serverSwitch, context);
            refreshOnShow();
        });

        whitelistAutoSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (initializing[0]) {
                return;
            }
            persistAll(whitelistSwitch, whitelistAutoSwitch, uiControlSwitch,
                    tokenInput, portInput, scopeTailscale, scopeLan, scopeAll,
                    serverSwitch, context);
        });

        uiControlSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (initializing[0]) {
                return;
            }
            updateUiControlStatus(uiControlStatus, checked, context);
            RemoteConfig.setUiControlEnabled(context, checked);
            refreshOnShow();
            RemoteServerService.refreshNotification(context);
        });

        // A server switch flipped by hand is the commit too: it must start or
        // stop the service, which is what the old Apply button did without
        // the user having to reach a button that nobody could see.
        serverSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (initializing[0]) {
                return;
            }
            persistAll(whitelistSwitch, whitelistAutoSwitch, uiControlSwitch,
                    tokenInput, portInput, scopeTailscale, scopeLan, scopeAll,
                    serverSwitch, context);
            refreshOnShow();
        });

        // Restore stored values last: setChecked() fires the listeners above,
        // and we do not want restoring a persisted state to be counted as a
        // user edit (it would re-persist, and would restart the service on
        // every open of the sheet).
        // Keep-awake now lives on the main screen; this dialog only reflects it.
        // Leaving the toggle in place would double-write the same pref.
        suppressTextListener[0] = true;
        tokenInput.setText(RemoteConfig.token(context));
        portInput.setText(String.valueOf(RemoteConfig.port(context)));
        whitelistSwitch.setChecked(RemoteConfig.whitelistMode(context));
        whitelistAutoSwitch.setChecked(RemoteConfig.whitelistAutoTailscale(context));
        uiControlSwitch.setChecked(RemoteConfig.uiControlEnabled(context));
        updateUiControlStatus(uiControlStatus, uiControlSwitch.isChecked(), context);
        serverSwitch.setChecked(RemoteServerService.isListening());
        switch (RemoteConfig.scope(context)) {
            case NetworkInterceptor.SCOPE_ALL:
                scopeAll.setChecked(true);
                break;
            case NetworkInterceptor.SCOPE_LAN:
                scopeLan.setChecked(true);
                break;
            default:
                scopeTailscale.setChecked(true);
                break;
        }
        suppressTextListener[0] = false;
        // Restore is done; from here on listeners treat changes as user edits.
        initializing[0] = false;

        if (serverSwitch.isChecked() != RemoteServerService.isListening()) {
            // The service died or started outside this dialog: show the truth.
            serverSwitch.setChecked(RemoteServerService.isListening());
        }

        view.post(new Runnable() {
            @Override
            public void run() {
                android.widget.FrameLayout bottomSheet = findViewById(
                        com.google.android.material.R.id.design_bottom_sheet);
                if (bottomSheet != null) {
                    bottomSheet.getLayoutParams().height =
                            android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
                    BottomSheetBehavior behavior = BottomSheetBehavior.from(bottomSheet);
                    behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
                    behavior.setSkipCollapsed(true);
                    behavior.setFitToContents(true);
                }
            }
        });

        setContentView(view);
        // Re-read sLastError / token / Shizuku state on every show, not
        // only at construction: a dismissed-and-reshown sheet, or a start
        // refused by the service after this dialog was created, must
        // refresh error_text and status_text rather than showing the
        // values frozen at construction time.
        setOnShowListener(d -> {
            refreshOnShow();
            // Refresh whitelist visibility + list every time the sheet shows.
            SwitchMaterial sw = view.findViewById(R.id.whitelist_switch);
            MaterialTextView md = view.findViewById(R.id.whitelist_mode_desc);
            MaterialTextView we = view.findViewById(R.id.whitelist_empty_text);
            ViewGroup wc = view.findViewById(R.id.whitelist_list_container);
            if (sw != null) {
                SwitchMaterial auto = view.findViewById(R.id.whitelist_auto_tailscale_switch);
                if (auto != null) {
                    auto.setChecked(RemoteConfig.whitelistAutoTailscale(context));
                    auto.setVisibility(sw.isChecked() ? View.VISIBLE : View.GONE);
                }
                MaterialTextView autoDesc = view.findViewById(R.id.whitelist_auto_tailscale_desc);
                if (autoDesc != null) {
                    autoDesc.setVisibility(sw.isChecked() ? View.VISIBLE : View.GONE);
                }
                updateWhitelistUI(sw, md, we, wc, context);
            }
        });
        show();
    }

    /**
     * Re-runs the summary against current process state.
     *
     * Note on stale errors: scope radio clicks and port edits DO call
     * applySummary(), which re-reads sLastError — but it only re-displays
     * it, never clears or re-sets it. The only writers of sLastError are
     * RemoteServerService (start outcomes) and the deliberate
     * clearError() when the user turns the switch off in Apply. So a
     * scope/port edit cannot resurrect a cleared error, and cannot hide
     * a live one; it just re-renders the same failure beside the new
     * scope description.
     */
    private void refreshOnShow() {
        if (mUiControlSwitch != null) {
            mUiControlSwitch.setChecked(RemoteConfig.uiControlEnabled(getContext()));
        }
        if (mUiControlStatus != null) {
            updateUiControlStatus(mUiControlStatus,
                    mUiControlSwitch != null ? mUiControlSwitch.isChecked()
                            : RemoteConfig.uiControlEnabled(getContext()),
                    getContext());
        }
        if (mStatusText == null || mErrorText == null) {
            return;
        }
        applySummary(mStatusText, mErrorText, getContext(),
                (mScopeTailscale != null && mScopeLan != null && mScopeAll != null)
                        ? scopeOf(mScopeTailscale, mScopeLan, mScopeAll)
                        : RemoteConfig.scope(getContext()));
    }

    private void applySummary(MaterialTextView target, MaterialTextView errorTarget,
            Context context, int scope) {
        // Error line is CONCATENATED, never either/or: a missing token and a
        // missing Shizuku can both be true, and the old if/else let
        // lastError overwrite the live Shizuku warning (and vice versa).
        // Sources, in order:
        //   1. live no-token state (checked now, not only the stored error,
        //      so generating/clearing the token updates this immediately);
        //   2. live Shizuku unavailability (same reason);
        //   3. sLastError, only when it is not already represented by 1 or 2
        //      (e.g. a "Could not bind: ..." failure has no live equivalent).
        StringBuilder errors = new StringBuilder();
        boolean hasNoToken = !RemoteConfig.hasToken(context);
        boolean whitelistOn = RemoteConfig.whitelistMode(context);
        if (hasNoToken && !whitelistOn) {
            appendError(errors, context.getString(R.string.remotetail_no_token_warning));
        }
        String shizukuWarning = ShizukuRunner.unavailableReason(context);
        if (shizukuWarning != null) {
            appendError(errors, shizukuWarning);
        }
        String lastError = RemoteServerService.lastError();
        if (lastError != null
                && !(hasNoToken && lastError.equals(
                        context.getString(R.string.remotetail_no_token_warning)))
                && !lastError.equals(shizukuWarning)) {
            appendError(errors, lastError);
        }
        // Visibility is driven solely by whether there is anything to show;
        // it must never be hidden by the no-token early-return below.
        if (errors.length() > 0) {
            errorTarget.setText(errors.toString());
            errorTarget.setVisibility(View.VISIBLE);
        } else {
            errorTarget.setText(null);
            errorTarget.setVisibility(View.GONE);
        }
        if (hasNoToken && !whitelistOn) {
            target.setText(R.string.remotetail_no_token_warning);
            appendUiControlWarning(target, context);
            return;
        }
        if (lastError != null) {
            target.setText(R.string.remotetail_status_off);
        } else {
            target.setText(NetworkInterceptor.describe(scope));
        }
        appendUiControlWarning(target, context);
    }

    private void appendUiControlWarning(MaterialTextView target, Context context) {
        if (target == null || context == null) {
            return;
        }
        boolean uiOn = mUiControlSwitch != null ? mUiControlSwitch.isChecked()
                : RemoteConfig.uiControlEnabled(context);
        if (!uiOn) {
            return;
        }
        if (!isAccessibilityServiceEnabled(context)) {
            CharSequence current = target.getText();
            String warning = context.getString(R.string.remotetail_ui_control_state_a11y_off);
            boolean already = current != null && TextUtils.indexOf(current, warning) >= 0;
            if (!already) {
                target.append("\n");
                target.append(warning);
            }
        }
    }

    private static void updateUiControlStatus(MaterialTextView target, boolean enabled,
            Context context) {
        if (target == null) {
            return;
        }
        if (!enabled) {
            target.setText(R.string.remotetail_ui_control_state_off);
        } else if (isAccessibilityServiceEnabled(context)) {
            target.setText(R.string.remotetail_ui_control_state_on);
        } else {
            target.setText(R.string.remotetail_ui_control_state_a11y_off);
        }
    }

    private static boolean isAccessibilityServiceEnabled(Context context) {
        if (context == null) {
            return false;
        }
        String enabled = Settings.Secure.getString(
                context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabled)) {
            return false;
        }
        // Entries look like "pkg/.Service:other/pkg/.Service". Debug builds
        // carry applicationIdSuffix ".debug", so match package loosely
        // rather than hard-coding the full component name.
        String[] entries = enabled.split(":");
        for (String entry : entries) {
            if (TextUtils.isEmpty(entry)) {
                continue;
            }
            int slash = entry.indexOf('/');
            String pkg = slash >= 0 ? entry.substring(0, slash) : entry;
            if (pkg.contains("com.remotetail")) {
                return true;
            }
        }
        return enabled.contains("com.remotetail");
    }

    /**
 * Writes every control's current state into shared prefs, in one pass.
 *
 * Server start/stop lives here too: flipping the switch is the commit. This
 * is what the old Apply button did, minus the button that the user could
 * not reach.
 */
private static void persistAll(SwitchMaterial whitelistSwitch,
        SwitchMaterial whitelistAutoSwitch, SwitchMaterial uiControlSwitch,
        EditText tokenInput, EditText portInput, RadioButton scopeTailscale,
        RadioButton scopeLan, RadioButton scopeAll, SwitchMaterial serverSwitch,
        Context context) {
    if (context == null) {
        return;
    }
    RemoteConfig.setWhitelistMode(context, whitelistSwitch.isChecked());
    RemoteConfig.setWhitelistAutoTailscale(context, whitelistAutoSwitch.isChecked());
    RemoteConfig.setUiControlEnabled(context, uiControlSwitch.isChecked());

    String token = textOf(tokenInput).trim();
    String portText = textOf(portInput).trim();
    boolean tokenOk = !token.isEmpty() || whitelistSwitch.isChecked();
    if (!tokenOk) {
        tokenInput.setError(context.getString(R.string.remotetail_token_required));
    } else {
        tokenInput.setError(null);
        RemoteConfig.setToken(context, token);
    }

    if (!portText.isEmpty()) {
        try {
            int port = Integer.parseInt(portText);
            if (port >= 1024 && port <= 65535) {
                portInput.setError(null);
                RemoteConfig.setPort(context, port);
            } else {
                portInput.setError(context.getString(R.string.remotetail_port_range));
            }
        } catch (NumberFormatException e) {
            portInput.setError(context.getString(R.string.remotetail_port_invalid));
        }
    }

    RemoteConfig.setScope(context, scopeOf(scopeTailscale, scopeLan, scopeAll));

    boolean wantRunning = serverSwitch.isChecked();
    if (wantRunning && !RemoteServerService.isListening()) {
        RemoteServerService.start(context);
    } else if (!wantRunning) {
        // Deliberately turning it off clears any stale failure so the next
        // open does not resurrect an old reason.
        RemoteServerService.clearError();
        if (RemoteServerService.isListening()) {
            RemoteServerService.stop(context);
        }
    }
}

    private static void appendError(StringBuilder target, String message) {
        if (message == null || message.isEmpty()) {
            return;
        }
        if (target.length() > 0) {
            target.append('\n');
        }
        target.append(message);
    }

    private static int scopeOf(RadioButton tailscale, RadioButton lan, RadioButton all) {
        if (all.isChecked()) {
            return NetworkInterceptor.SCOPE_ALL;
        }
        if (lan.isChecked()) {
            return NetworkInterceptor.SCOPE_LAN;
        }
        return NetworkInterceptor.SCOPE_TAILSCALE;
    }

    private static String textOf(EditText field) {
        return field.getText() == null ? "" : field.getText().toString();
    }

    /** Manual whitelist entries are peer IPs as seen in the auth path, i.e.
     * literal IPv4. Reject anything else before it can be persisted: a typo'd
     * entry that never matches is a silent lockout for that client, and a
     * whitespace/forged entry could be worse. */
    static boolean isIpv4Address(String ip) {
        if (ip == null) {
            return false;
        }
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) {
                return false;
            }
            if (p.length() > 1 && p.charAt(0) == '0') {
                return false;
            }
            for (int i = 0; i < p.length(); i++) {
                char c = p.charAt(i);
                if (c < '0' || c > '9') {
                    return false;
                }
            }
            if (Integer.parseInt(p) > 255) {
                return false;
            }
        }
        return true;
    }

    private void updateWhitelistUI(SwitchMaterial switchEl, MaterialTextView desc,
            MaterialTextView emptyView, ViewGroup container, Context context) {
        if (!switchEl.isChecked()) {
            desc.setVisibility(View.GONE);
            emptyView.setVisibility(View.GONE);
            container.setVisibility(View.GONE);
            return;
        }
        desc.setVisibility(View.VISIBLE);

        java.util.Set<String> set = RemoteConfig.whitelistSet(context);

        // Rebuild container (sorted so the order is stable between refreshes).
        container.removeAllViews();
        List<String> ordered = new ArrayList<>(set);
        java.util.Collections.sort(ordered);

        if (ordered.isEmpty()) {
            emptyView.setVisibility(View.VISIBLE);
            container.setVisibility(View.VISIBLE);
            return;
        }
        emptyView.setVisibility(View.GONE);
        container.setVisibility(View.VISIBLE);
        android.view.LayoutInflater inflater = android.view.LayoutInflater.from(context);
        for (String peer : ordered) {
            View row = inflater.inflate(R.layout.item_whitelisted_peer, container, false);
            MaterialTextView peerText = row.findViewById(R.id.peer_text);
            MaterialButton removeBtn = row.findViewById(R.id.remove_button);
            peerText.setText(peer);
            removeBtn.setOnClickListener(v -> {
                RemoteConfig.removeFromWhitelist(context, peer);
                updateWhitelistUI(switchEl, desc, emptyView, container, context);
                // Refresh the status line too (the whitelist gate is gone).
                if (mStatusText != null) {
                    refreshOnShow();
                }
            });
            container.addView(row);
        }
    }

    }