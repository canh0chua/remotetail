package com.remotetail.activities;

import android.os.Bundle;

import com.remotetail.R;
import com.remotetail.dialogs.TokensRevealDialog;
import com.remotetail.fragments.RemoteFragment;

/**
 * Single-screen entry point for RemoteTail. The app is a remote shell server
 * with one dashboard; there is no tab structure or navigation graph.
 */
public class MainActivity extends BaseActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main, R.id.root);

        if (savedInstanceState == null) {
            getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new RemoteFragment())
                    .commit();
            // After the first frame so the dialog does not queue on top of an
            // unfinished window transition.
            getWindow().getDecorView().post(() -> TokensRevealDialog.showOnce(this));
        }
    }
}
