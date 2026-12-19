package com.remotetail.fragments;

import android.Manifest;
import android.os.Build;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import android.widget.FrameLayout;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.switchmaterial.SwitchMaterial;
import com.google.android.material.textview.MaterialTextView;

import com.remotetail.R;
import com.remotetail.dialogs.RemoteTailSettingsDialog;
import com.remotetail.remoteserver.DozeWatch;
import com.remotetail.remoteserver.NetworkInterceptor;
import com.remotetail.remoteserver.RemoteConfig;
import com.remotetail.remoteserver.RemoteEventLog;
import com.remotetail.remoteserver.RemoteServerService;
import com.remotetail.remoteserver.WhitelistApprovalService;

import java.util.ArrayList;
import java.util.List;

/**
 * The first tab: turns the RemoteTail socket on and off, shows why it is not
 * running when it cannot be, and streams every server event into a live log
 * so the user can watch remote activity instead of trusting a status dot.
 *
 * Reads one shot of history from RemoteEventLog on attach, then receives each
 * new line through the listener, so reconnecting to the process never loses
 * what already happened.
 */
public class RemoteFragment extends Fragment implements RemoteEventLog.Listener {

    private SwitchMaterial mServerSwitch;
    private SwitchMaterial mKeepAwakeSwitch;
    private MaterialTextView mStatusText;
    private MaterialTextView mDetailText;
    private MaterialTextView mListenerText;
    private MaterialTextView mUptimeText;
    private MaterialTextView mErrorText;
    private MaterialButton mClearButton;
    private android.widget.LinearLayout mPendingCard;
    private MaterialTextView mPendingText;
    private MaterialButton mAllowButton;
    private MaterialButton mDenyButton;
    private String mPendingPeer;
    private RecyclerView mLogView;
    private LogAdapter mLogAdapter;
    private MaterialTextView mLatestLine;
    private MaterialTextView mNewLinesChip;
    private int mNewLineCount;
    private boolean mIsAtTop = true;

    private final RemoteEventLog.Listener mEventRelay = new RemoteEventLog.Listener() {
        @Override
        public void onRemoteEvent(String line) {
            refreshStatus();
        }
    };

    private final ActivityResultLauncher<String> mLocalNetworkPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) {
                    RemoteEventLog.post("local network permission: granted");
                    toggleServer(true);
                } else {
                    mErrorText.setText(getString(R.string.remotetail_local_network_denied));
                    mErrorText.setVisibility(View.VISIBLE);
                    mServerSwitch.setChecked(false);
                }
            });

    private final ActivityResultLauncher<String> mNotificationPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) {
                    RemoteEventLog.post("notification permission: granted");
                    if (RemoteServerService.isListening()) {
                        RemoteServerService.refreshNotification(requireContext());
                    }
                } else {
                    mErrorText.setText(getString(R.string.remotetail_notifications_denied));
                    mErrorText.setVisibility(View.VISIBLE);
                }
            });

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater,
                             @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_remote, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        mServerSwitch = view.findViewById(R.id.server_switch);
        mKeepAwakeSwitch = view.findViewById(R.id.keep_awake_switch);
        mStatusText = view.findViewById(R.id.status_text);
        mDetailText = view.findViewById(R.id.detail_text);
        mListenerText = view.findViewById(R.id.listener_text);
        mUptimeText = view.findViewById(R.id.uptime_text);
        mErrorText = view.findViewById(R.id.error_text);
        mClearButton = view.findViewById(R.id.clear_button);
        mPendingCard = view.findViewById(R.id.pending_card);
        mPendingText = view.findViewById(R.id.pending_text);
        mAllowButton = view.findViewById(R.id.allow_button);
        mDenyButton = view.findViewById(R.id.deny_button);
        mLogView = view.findViewById(R.id.log_view);
        mLatestLine = view.findViewById(R.id.latest_line);
        mNewLinesChip = view.findViewById(R.id.new_lines_chip);

        mLogAdapter = new LogAdapter();
        LinearLayoutManager layout = new LinearLayoutManager(requireContext());
        layout.setStackFromEnd(false);
        mLogView.setLayoutManager(layout);
        mLogView.setAdapter(mLogAdapter);
        mLogView.setItemAnimator(null);
        mLogView.setHasFixedSize(true);

        mNewLinesChip.setOnClickListener(v -> {
            mNewLineCount = 0;
            mNewLinesChip.setVisibility(View.GONE);
            mLogView.scrollToPosition(0);
        });
        mLogView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(RecyclerView recyclerView, int dx, int dy) {
                LinearLayoutManager lm = (LinearLayoutManager) mLogView.getLayoutManager();
                if (lm == null) {
                    return;
                }
                int first = lm.findFirstCompletelyVisibleItemPosition();
                if (first == 0) {
                    if (!mIsAtTop) {
                        mIsAtTop = true;
                        mNewLineCount = 0;
                        mNewLinesChip.setVisibility(View.GONE);
                    }
                } else {
                    mIsAtTop = false;
                }
            }
        });

        mServerSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (buttonView.isPressed()) {
                if (isChecked && localNetworkBlocked()) {
                    mServerSwitch.setChecked(false);
                    mLocalNetworkPermissionLauncher.launch(
                            Manifest.permission.ACCESS_LOCAL_NETWORK);
                    return;
                }
                if (isChecked && notificationsBlocked()) {
                    mServerSwitch.setChecked(false);
                    ensureNotificationPermission();
                    return;
                }
                toggleServer(isChecked);
            }
        });

        view.findViewById(R.id.settings_button).setOnClickListener(v ->
                new RemoteTailSettingsDialog(requireContext()).show());

        mKeepAwakeSwitch.setChecked(RemoteConfig.keepAwakeEnabled(requireContext()));
        mKeepAwakeSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (btn.isPressed()) {
                RemoteConfig.setKeepAwakeEnabled(requireContext(), checked);
                RemoteServerService.applyKeepAwake(requireContext());
            }
        });

        mClearButton.setOnClickListener(v -> {
            RemoteEventLog.clear();
            mLogAdapter.clear();
            setLatestLine(null);
            mNewLineCount = 0;
            mNewLinesChip.setVisibility(View.GONE);
            mIsAtTop = true;
        });

        if (mAllowButton != null) {
            mAllowButton.setOnClickListener(v -> decidePending(true));
        }
        if (mDenyButton != null) {
            mDenyButton.setOnClickListener(v -> decidePending(false));
        }

        mLogAdapter.replaceAll(RemoteEventLog.snapshot());
        setLatestLine(mLogAdapter.latestLine());
        mIsAtTop = true;
        mNewLineCount = 0;
        mNewLinesChip.setVisibility(View.GONE);
        mLogView.scrollToPosition(0);
        refreshStatus();
        refreshPendingApprovals();

        refreshStatus();
    }

    @Override
    public void onResume() {
        super.onResume();
        RemoteEventLog.addListener(this);
        RemoteEventLog.addListener(mEventRelay);
        refreshStatus();
        refreshPendingApprovals();
    }

    @Override
    public void onPause() {
        super.onPause();
        RemoteEventLog.removeListener(this);
        RemoteEventLog.removeListener(mEventRelay);
    }

    /** Each new line lands at position 0 (top); auto-scroll to the top when already at it. */
    @Override
    public void onRemoteEvent(String line) {
        mLogAdapter.prepend(line);
        setLatestLine(line);
        if (mIsAtTop) {
            mLogView.scrollToPosition(0);
            if (mNewLinesChip.getVisibility() == View.VISIBLE) {
                mNewLineCount = 0;
                mNewLinesChip.setVisibility(View.GONE);
            }
        } else {
            mNewLineCount++;
            mNewLinesChip.setText(getString(R.string.remotetail_log_new_lines, mNewLineCount));
            mNewLinesChip.setVisibility(View.VISIBLE);
        }
    }

    private void setLatestLine(String line) {
        if (line == null) {
            mLatestLine.setText(getString(R.string.remotetail_log_empty));
            return;
        }
        mLatestLine.setText(line);
    }

    /** Mirrors the live service state, including the reason a start failed. */
    private void refreshStatus() {
        // Scheduled via postDelayed from several call sites; on an unfold the
        // fragment can be detached between scheduling and firing. A detached
        // fragment has nothing to refresh and must not throw: drop the tick.
        if (!isAdded()) {
            return;
        }
        refreshPendingApprovals();
        Context context = getContext() != null ? getContext() : requireContext();
        boolean listening = RemoteServerService.isListening();
        mServerSwitch.setOnCheckedChangeListener(null);
        mServerSwitch.setChecked(listening);
        mServerSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (buttonView.isPressed()) {
                if (isChecked && localNetworkBlocked()) {
                    mServerSwitch.setChecked(false);
                    mLocalNetworkPermissionLauncher.launch(
                            Manifest.permission.ACCESS_LOCAL_NETWORK);
                    return;
                }
                toggleServer(isChecked);
            }
        });

        mKeepAwakeSwitch.setOnCheckedChangeListener(null);
        mKeepAwakeSwitch.setChecked(RemoteConfig.keepAwakeEnabled(context));
        mKeepAwakeSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (btn.isPressed()) {
                RemoteConfig.setKeepAwakeEnabled(context, checked);
                RemoteServerService.applyKeepAwake(context);
                RemoteServerService.refreshNotification(context);
            }
        });

        // Doze standoff: a deep-doze device accepts RT01 TCP connects but the
        // frozen process never runs the accept loop, so framed auth attempts
        // go silent and read exactly like a pending whitelist prompt. Surface
        // the risk on the main screen with a one-tap path to the system
        // battery-optimization dialog instead of letting operators debug the
        // wrong layer. Disappears once keep-awake is on or the exemption is
        // granted (both clear DozeWatch.dozeRisk()).
        boolean dozeRisk = listening && DozeWatch.dozeRisk(context);
        if (dozeRisk) {
            mErrorText.setText(R.string.remotetail_doze_banner);
            mErrorText.setVisibility(View.VISIBLE);
            mErrorText.setOnClickListener(v -> DozeWatch.requestExemption(context));
        } else {
            mErrorText.setOnClickListener(null);
        }

        int port = RemoteConfig.port(context);
        if (listening) {
            mStatusText.setText(getString(R.string.remote_status_listening, bindLabel()) + " (on)");
            mDetailText.setText(context.getString(R.string.remotetail_settings_title)
                    + " \u00b7 " + RemoteServerService.tokenSummary(context)
                    + " \u00b7 " + context.getString(R.string.remotetail_status_listening));
            mListenerText.setText("Listening on " + NetworkInterceptor.describe(RemoteConfig.scope(context)) + " :" + port);
            mListenerText.setVisibility(View.VISIBLE);
            long start = RemoteServerService.startTimeSeconds();
            long now = System.currentTimeMillis() / 1000L;
            long elapsed = start > 0 ? Math.max(0L, now - start) : 0L;
            int hours = (int) (elapsed / 3600);
            int mins = (int) ((elapsed % 3600) / 60);
            int secs = (int) (elapsed % 60);
            mUptimeText.setText(String.format(java.util.Locale.US, "Uptime %d:%02d:%02d \u00b7 Clients %d",
                    hours, mins, secs, RemoteServerService.clientCount()));
            mUptimeText.setVisibility(View.VISIBLE);
            // Keep the doze-risk banner visible while listening; only the
            // generic error line is cleared here.
            if (!dozeRisk) {
                mErrorText.setVisibility(View.GONE);
            }
            mLogView.postDelayed(this::refreshStatus, 1000);
        } else {
            mStatusText.setText("Not running (off)");
            String error = RemoteServerService.lastError();
            if (error != null) {
                mErrorText.setText(error);
                mErrorText.setVisibility(View.VISIBLE);
            } else {
                mErrorText.setVisibility(View.GONE);
            }
            mListenerText.setVisibility(View.GONE);
            mUptimeText.setVisibility(View.GONE);
            mDetailText.setText(context.getString(R.string.remotetail_port_hint) + ": "
                    + port + " \u00b7 " + bindLabel());
        }
    }

    /** Shows/hides the pending-approval block from WhitelistApprovalService. */
    private void refreshPendingApprovals() {
        if (!isAdded() || mPendingCard == null || mPendingText == null) {
            return;
        }
        List<String> pending;
        try {
            pending = WhitelistApprovalService.pendingPeers();
        } catch (Exception e) { android.util.Log.w("RemoteTail", "pendingPeers failed: " + e); pending = null; }
        if (pending == null || pending.isEmpty()) {
            mPendingPeer = null;
            mPendingCard.setVisibility(View.GONE);
            return;
        }
        mPendingPeer = pending.get(0);
        String text = "New client waiting: " + String.join(", ", pending);
        if (pending.size() > 1) {
            text += " (showing first)";
        }
        // Buttons act on the first peer (mPendingPeer = pending.get(0)).
        mPendingText.setText(text);
        mPendingCard.setVisibility(View.VISIBLE);
    }

    private void decidePending(boolean approve) {
        if (!isAdded() || mPendingPeer == null) {
            return;
        }
        String peer = mPendingPeer;
        try {
            WhitelistApprovalService.decide(requireContext(), peer, approve);
        } catch (Exception e) { android.util.Log.w("RemoteTail", "decide failed: " + e); }
        refreshPendingApprovals();
        refreshStatus();
    }

    private boolean notificationsBlocked() {
        Context context = requireContext();
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        if (context instanceof Activity &&
                ((Activity) context).getPackageManager()
                        .checkPermission(Manifest.permission.POST_NOTIFICATIONS, context.getPackageName())
                        == PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        return true;
    }

    private boolean localNetworkBlocked() {
        // Android 17 Local Network Protection (API 37+): without this
        // runtime permission, LAN TCP is silently dropped -- connects
        // time out with no server log and no error. Only scopes that
        // serve LAN peers need it; Tailscale-only binds the tailnet
        // address and is unaffected. Older Android versions have no
        // such permission, so requesting it there would be a no-op
        // denial -- gate on SDK 37 exactly like the enforcement.
        if (Build.VERSION.SDK_INT < 37) {
            return false;
        }
        int scope = RemoteConfig.scope(requireContext());
        if (scope == NetworkInterceptor.SCOPE_TAILSCALE) {
            return false;
        }
        return ContextCompat.checkSelfPermission(requireContext(),
                Manifest.permission.ACCESS_LOCAL_NETWORK)
                != PackageManager.PERMISSION_GRANTED;
    }

    private void ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) {
            RemoteServerService.refreshNotification(requireContext());
            return;
        }
        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) {
            RemoteServerService.refreshNotification(requireContext());
            return;
        }
        mNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
    }

    private String bindLabel() {
        Context context = getContext() != null ? getContext() : requireContext();
        switch (RemoteConfig.scope(context)) {
            case NetworkInterceptor.SCOPE_ALL:
                return context.getString(R.string.remotetail_scope_all);
            case NetworkInterceptor.SCOPE_LAN:
                return context.getString(R.string.remotetail_scope_lan);
            default:
                return context.getString(R.string.remotetail_scope_tailscale);
        }
    }

    private void toggleServer(boolean enable) {
        Context context = requireContext();
        if (enable) {
            if (!RemoteConfig.hasToken(context) && !RemoteConfig.whitelistMode(context)) {
                mErrorText.setText(R.string.remotetail_no_token_warning);
                mErrorText.setVisibility(View.VISIBLE);
                mServerSwitch.setChecked(false);
                new RemoteTailSettingsDialog(context).show();
                return;
            }
            RemoteServerService.clearError();
            RemoteEventLog.post("server switch: on");
            RemoteServerService.start(context);
        } else {
            RemoteEventLog.post("server switch: off");
            RemoteServerService.stop(context);
        }
        // onStartCommand / onDestroy update the notification and the log;
        // a short delay lets those land before the status row is re-read.
        mLogView.postDelayed(this::refreshStatus, 600);
    }

    /** Minimal log adapter: newest entry at position 0 so the latest line lands at the top. */
    private static class LogAdapter extends RecyclerView.Adapter<LogHolder> {

        private final List<String> mLines = new ArrayList<>();
        private boolean mPlaceholder;

        void replaceAll(List<String> lines) {
            mLines.clear();
            // RemoteEventLog.snapshot() returns oldest-first; flip so newest is at position 0.
            for (int i = lines.size() - 1; i >= 0; i--) {
                mLines.add(lines.get(i));
            }
            mPlaceholder = mLines.isEmpty();
            notifyDataSetChanged();
        }

        void prepend(String line) {
            dropPlaceholder();
            mLines.add(0, line);
            notifyItemInserted(0);
        }

        void dropPlaceholder() {
            if (mPlaceholder) {
                mPlaceholder = false;
                mLines.clear();
                notifyDataSetChanged();
            }
        }

        void clear() {
            mLines.clear();
            mPlaceholder = true;
            notifyDataSetChanged();
        }

        String latestLine() {
            return mLines.isEmpty() ? null : mLines.get(0);
        }

        @NonNull
        @Override
        public LogHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_remote_log, parent, false);
            return new LogHolder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull LogHolder holder, int position) {
            holder.text.setText(mLines.get(position));
        }

        @Override
        public int getItemCount() {
            return mLines.size();
        }
    }

    private static class LogHolder extends RecyclerView.ViewHolder {
        final MaterialTextView text;

        LogHolder(View itemView) {
            super(itemView);
            text = itemView.findViewById(R.id.log_line);
        }
    }
}
