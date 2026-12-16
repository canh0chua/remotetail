package com.remotetail.dialogs;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.view.View;
import android.widget.Toast;

import androidx.annotation.NonNull;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;

import com.remotetail.R;
import com.remotetail.dialogs.RemoteTailSettingsDialog;
import com.remotetail.remoteserver.RemoteConfig;

/**
 * One-time reveal of the auto-generated access token.
 *
 * The token is generated and persisted by the app before this is shown, so
 * there is never a "no token, server cannot start" state the user has to dig
 * out of by hand. Cancelling does not undo the generation: the value is already
 * saved and stays valid, and the settings sheet remains the place to read it at
 * any time.
 */
public class TokensRevealDialog extends BottomSheetDialog {

    private final String mToken;
    private boolean mDismissed = false;

    public TokensRevealDialog(@NonNull Context context, @NonNull String token) {
        super(context);
        mToken = token;

        setContentView(R.layout.layout_token_reveal);

        // reveal_token_text is a TextInputEditText (monospace, selectable,
        // inputType=textVisiblePassword) so the token can be copied. Casting
        // it to MaterialTextView crashes the host activity on first launch.
        TextInputEditText tokenText = findViewById(R.id.reveal_token_text);
        if (tokenText != null) {
            tokenText.setText(mToken);
        }

        MaterialButton copy = findViewById(R.id.reveal_copy_button);
        if (copy != null) {
            copy.setOnClickListener(v -> {
                ClipboardManager clipboard =
                        (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("RemoteTail token", mToken));
                    Toast.makeText(context, R.string.remotetail_token_copied,
                            Toast.LENGTH_SHORT).show();
                }
            });
        }

        MaterialButton openSettings = findViewById(R.id.reveal_open_settings_button);
        if (openSettings != null) {
            openSettings.setOnClickListener(v -> {
                dismiss();
                new RemoteTailSettingsDialog(context).show();
            });
        }

        MaterialButton ok = findViewById(R.id.reveal_ok_button);
        if (ok != null) {
            ok.setOnClickListener(v -> dismiss());
        }

        // Cancel is "I do not want to look now", not "never generate one";
        // confirm so a dismiss by accident does not feel like data loss.
        setOnCancelListener(d -> {
            if (mDismissed) {
                return;
            }
            new MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.remotetail_token_keep_hidden_title)
                    .setMessage(R.string.remotetail_token_keep_hidden_message)
                    .setNegativeButton(R.string.cancel,
                            (d2, w) -> TokensRevealDialog.this.show())
                    .setPositiveButton(R.string.remotetail_token_keep_hidden_ok, (d2, w) -> dismiss())
                    .show();
        });

        // Expanding by default: the sheet is short, and a collapsed sheet hides
        // the Copy/OK row behind the grabber on small screens.
        View root = findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (root != null) {
            com.google.android.material.bottomsheet.BottomSheetBehavior<?> behavior =
                    com.google.android.material.bottomsheet.BottomSheetBehavior.from(root);
            behavior.setState(com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED);
            behavior.setSkipCollapsed(true);
        }
    }

    /**
     * Shows the dialog once, on first launch only, and only when no token
     * exists yet. Safe to call on every activity start: both the reveal flag
     * and an existing token make it a no-op.
     */
    public static void showOnce(@NonNull Context context) {
        if (RemoteConfig.hasToken(context)
                || RemoteConfig.tokenRevealed(context)) {
            return;
        }
        String token = RemoteConfig.ensureToken(context);
        RemoteConfig.setTokenRevealed(context, true);
        new TokensRevealDialog(context, token).show();
    }

    @Override
    public void dismiss() {
        mDismissed = true;
        super.dismiss();
    }
}