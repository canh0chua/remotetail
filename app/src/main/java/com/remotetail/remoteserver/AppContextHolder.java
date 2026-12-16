package com.remotetail.remoteserver;

import android.app.Application;
import android.content.Context;

/**
 * Holds a process-wide Context so the networking layer can reach system
 * services without being handed one.
 *
 * The places that need connectivity data are the ones that cannot easily
 * receive a Context: the bind decision runs on the service's start thread and
 * the address classification runs before any UI exists. Threading a Context
 * through every call for one getSystemService is more indirection than the value
 * is worth.
 *
 * It is the *application* context, never an Activity: holding an Activity would
 * leak it, and the client threads outlive whatever screen happened to create
 * them.
 */
final class AppContextHolder {

    private static volatile Context sAppContext;

    private AppContextHolder() {
    }

    static void init(Context context) {
        if (context == null) {
            return;
        }
        if (context instanceof Application) {
            sAppContext = context;
        } else {
            sAppContext = context.getApplicationContext();
        }
    }

    /**
     * The application context, or null before initialization.
     *
     * Returning null rather than throwing keeps startup-time callers honest
     * about the ordering requirement instead of papering over it: callers must
     * handle a null context, because before onCreate there is nowhere to get
     * one.
     */
    static Context get() {
        return sAppContext;
    }
}