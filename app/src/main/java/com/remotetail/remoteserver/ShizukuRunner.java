package com.remotetail.remoteserver;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.util.Log;
import android.widget.Toast;


import java.util.List;

import com.remotetail.BuildConfig;
import com.remotetail.R;
import com.remotetail.services.ShellService;
import com.remotetail.utils.Utils;

import rikka.shizuku.Shizuku;

/**
 * Runs arbitrary shell commands as uid 2000 through the ShellService
 * UserService.
 *
 * This is the substance of "expose ADB over Tailscale": commands execute in the
 * same uid-2000 process that backs the on-device terminal, so a remote client
 * gets exactly the privileges and exactly the failures a local adb shell would.
 *
 * Note what this class deliberately does NOT do: it never calls Runtime.exec
 * directly in the app process. That would run the command in the app's own uid
 * with none of the shell privileges, and the remote client would silently get
 * permission-denied on everything interesting.
 */
public final class ShizukuRunner {

    interface Callback {
        void onOutput(String line, boolean stderr);

        void onFinished(int exitCode);
    }

    interface BinaryCallback {
        void onChunk(byte[] bytes);

        void onFinished(int exitCode);
    }

    private static final String TAG = "RemoteTail";

    private static volatile com.remotetail.IShellService sService;

    private ShizukuRunner() {
    }

    /**
     * Why shell commands cannot run right now, or null when they can.
     *
     * The remote server must never report \"listening\" while every command
     * would hang or -1 silently: bindUserService without a Shizuku binder
     * never calls back, so a remote client would wait forever.
     */
    public static String unavailableReason(Context context) {
        if (!Shizuku.pingBinder()) {
            return context.getString(R.string.remotetail_shizuku_missing);
        }
        if (Shizuku.isPreV11()) {
            return context.getString(R.string.remotetail_shizuku_pre_v11);
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            return context.getString(R.string.remotetail_shizuku_permission_required);
        }
        return null;
    }

    public static void warnUnavailable(Context context) {
        String reason = unavailableReason(context);
        if (reason != null) {
            Log.w(TAG, reason);
            try {
                new Handler(Looper.getMainLooper()).post(() ->
                        Utils.toast(reason, context).show());
            } catch (Exception ignored) {
            }
        }
    }

    static boolean available() {
        return sService != null && sService.asBinder().pingBinder();
    }

    /**
     * Binds the ShellService UserService if it is not up yet, then runs the
     * callback on the binder thread once it is. Re-entrant: a command that
     * arrives before the first bind completes queues itself rather than
     * failing, which is what happens on the first command after boot.
     */
    static void ensureService(final Runnable ready) {
        if (available()) {
            ready.run();
            return;
        }

        Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                // BuildConfig.APPLICATION_ID, not a hardcoded "com.remotetail":
                // the debug build is com.remotetail.debug, and Shizuku refuses
                // to bind a component from another package, so the remote
                // server could never execute on debug installs at all.
                // Same class/version used elsewhere so both
                // binders share one uid-2000 process.
                new ComponentName(BuildConfig.APPLICATION_ID, ShellService.class.getName()))
                .daemon(false)
                .processNameSuffix("shizuku_shell")
                .debuggable(BuildConfig.DEBUG)
                .version(BuildConfig.VERSION_CODE);

        Shizuku.bindUserService(args, new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                if (binder == null || !binder.pingBinder()) {
                    return;
                }
                sService = com.remotetail.IShellService.Stub.asInterface(binder);
                new Handler(Looper.getMainLooper()).post(ready);
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                sService = null;
            }
        });
    }

    /**
     * Executes one command and streams its output.
     *
     * ShellService already drains stdout and stderr on separate threads and
     * batches across binder calls, so this side only forwards lines. Draining
     * the pipes here instead would mean a second process whose buffers have to
     * be kept empty in parallel with the service's own, which is the classic
     * way a shell helper hangs.
     */
    static void exec(final String command, final Callback callback) {
        Context context = AppContextHolder.get();
        if (context != null) {
            String reason = unavailableReason(context);
            if (reason != null) {
                Log.w(TAG, "cannot run remote command: " + reason);
                callback.onOutput(reason, true);
                callback.onFinished(-2);
                return;
            }
        }
        ensureService(new Runnable() {
            @Override
            public void run() {
                com.remotetail.IShellService service = sService;
                if (service == null) {
                    callback.onFinished(-1);
                    return;
                }
                try {
                    service.runCommand(command,
                            new com.remotetail.IShellCallback.Stub() {
                        @Override
                        public void onLines(List<String> lines) {
                            for (String line : lines) {
                                callback.onOutput(stripMarkup(line), isStderr(line));
                            }
                        }

                        @Override
                        public void onFinished(int exitCode) {
                            callback.onFinished(exitCode);
                        }
                    });
                } catch (RemoteException e) {
                    callback.onFinished(-1);
                }
            }
        });
    }

    /**
     * Executes one command and streams raw stdout bytes.
     *
     * Same uid-2000 UserService channel as exec(); the difference is framing:
     * instead of HTML-escaped lines, the callback receives binary chunks so
     * the caller can relay them as RT01 binary frames without re-encoding.
     * stderr is drained but not forwarded (the binary channel only cares about stdout).
     */
    static void execBinary(final String command, final BinaryCallback callback) {
        Context context = AppContextHolder.get();
        if (context != null) {
            String reason = unavailableReason(context);
            if (reason != null) {
                Log.w(TAG, "cannot run binary command: " + reason);
                callback.onFinished(-2);
                return;
            }
        }
        ensureService(new Runnable() {
            @Override
            public void run() {
                com.remotetail.IShellService service = sService;
                if (service == null) {
                    callback.onFinished(-1);
                    return;
                }
                try {
                    service.runCommandBinary(command,
                            new com.remotetail.IShellBinaryCallback.Stub() {
                                @Override
                                public void onChunk(byte[] bytes) {
                                    if (bytes != null) {
                                        callback.onChunk(bytes);
                                    }
                                }

                                @Override
                                public void onFinished(int exitCode) {
                                    callback.onFinished(exitCode);
                                }
                            });
                } catch (RemoteException e) {
                    callback.onFinished(-1);
                }
            }
        });
    }

    /**
     * ShellService tags stderr lines with a font colour so its own UI can show
     * them in red. The wire protocol carries the flag separately, so the tag
     * has to come back off before the line is forwarded or the client sees
     * HTML in its shell output.
     */
    private static boolean isStderr(String line) {
        return line != null && line.contains("<font color=#FF0000>");
    }

    private static String stripMarkup(String line) {
        if (line == null) {
            return "";
        }
        return line.replace("<font color=#FF0000>", "").replace("</font>", "");
    }
}