package com.remotetail.remoteserver;

import android.content.Context;
import android.util.Log;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The control socket that makes the phone behave like an adb endpoint.
 *
 * One listening thread accepts connections; one handler thread per client. The
 * handler is where the protocol actually lives, and it is the only place that
 * knows about framing, the token handshake, and the three verbs (shell, push,
 * hello).
 *
 * Design notes worth keeping:
 * - Handlers are tracked so shutdown can interrupt them. Without this, killing
 *   the server leaves client threads blocked on readForever and the socket is
 *   never reclaimed.
 * - Strictly one command in flight per connection. Concurrent commands would
 *   race on response ordering and make the client's request/response matching
 *   guesswork. Deeper parallelism would need a request id; that belongs in the
 *   protocol before it belongs here.
 */
final class RemoteServer {

    private static final String TAG = "RemoteTail";
    private static final int MAX_CLIENTS = 4;

    interface Listener {
        void onStarted(String bindDescription);

        void onStopped();

        void onClientConnected(String peer);

        void onClientDisconnected(String peer);

        void onError(String message);
    }

    private final List<ClientHandler> mHandlers = new CopyOnWriteArrayList<>();
    private final int mPort;
    private final int mScope;
    private final Listener mListener;

    private volatile ServerSocket mServerSocket;
    private volatile boolean mRunning;
    private Thread mAcceptThread;

    RemoteServer(int port, int scope, Listener listener) {
        mPort = port;
        mScope = scope;
        mListener = listener;
    }

    boolean isRunning() {
        return mRunning && mServerSocket != null && !mServerSocket.isClosed();
    }

    /**
     * Binds and starts accepting.
     *
     * The bind happens on the caller's thread on purpose: if it fails (port in
     * use, Tailscale down, permission) the caller learns immediately with a
     * real exception, instead of a "started" notification followed by an
     * unrelated failure on a thread it cannot see.
     */
    void start() throws IOException {
        NetworkInterceptor.BindAddress bind = NetworkInterceptor.bindAddress(mScope, null);
        if (bind == null) {
            throw new IOException("no address to bind for this scope: "
                    + NetworkInterceptor.describe(mScope));
        }

        ServerSocket server = new ServerSocket();
        // SO_REUSEADDR matters on Android: without it a quick stop/start cycle
        // hits "address already in use" because the previous socket lingers in
        // TIME_WAIT, which looks like a bug in the app rather than a TCP detail.
        server.setReuseAddress(true);
        InetSocketAddress address = new InetSocketAddress(bind.address, mPort);
        server.bind(address);

        mServerSocket = server;
        mRunning = true;

        String detail = NetworkInterceptor.describe(mScope);
        Log.i(TAG, "listening on " + address + " scope=" + scopeName(mScope) + " [" + detail + "]");
        RemoteEventLog.post("server listening on " + detail + " :" + mPort);

        mAcceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "remotetail-accept");
        mAcceptThread.start();

        if (mListener != null) {
            mListener.onStarted(NetworkInterceptor.describe(mScope) + " :" + mPort);
        }
    }

    private void acceptLoop() {
        while (mRunning) {
            ServerSocket server = mServerSocket;
            if (server == null || server.isClosed()) {
                break;
            }
            Socket client = null;
            try {
                client = server.accept();
            } catch (IOException e) {
                // A closed socket throws here during shutdown; that is the
                // normal exit path, not an error worth reporting.
                if (mRunning) {
                    Log.w(TAG, "accept failed: " + e.getMessage());
                    if (mListener != null) {
                        mListener.onError("accept failed: " + e.getMessage());
                    }
                }
                return;
            }

            InetAddress peer = client.getInetAddress();
            if (!NetworkInterceptor.acceptPeer(peer, mScope)) {
                Log.w(TAG, "rejected peer " + peer);
                RemoteEventLog.post("peer rejected (scope): " + peer);
                Context appContext = AppContextHolder.get();
                if (appContext != null) {
                    SuspiciousAlert.post(appContext, appContext.getString(com.remotetail.R.string.remotetail_suspicious_peer_rejected), String.valueOf(peer));
                }
                closeQuietly(client);
                continue;
            }
            if (mHandlers.size() >= MAX_CLIENTS) {
                Log.w(TAG, "client cap reached, rejecting " + peer);
                RemoteEventLog.post("client cap reached, rejected " + peer);
                Context appContext = AppContextHolder.get();
                if (appContext != null) {
                    SuspiciousAlert.post(appContext, appContext.getString(com.remotetail.R.string.remotetail_suspicious_cap_reached), String.valueOf(peer));
                }
                closeQuietly(client);
                continue;
            }

            try {
                // Push latency down to sub-second so a remote shell feels like a
                // local one. The default Nagle+buffer behaviour batches small
                // frames and turns every command into a visible stall.
                client.setTcpNoDelay(true);
                client.setKeepAlive(true);
                // Drop idle connections that have never reached commandLoop
                // (or that have sat idle) instead of holding one of four
                // slots indefinitely. Read timeout is a ceiling on auth time
                // and after that on each frame read; 30s is far longer than
                // a single command loop in practice but bounds the worst case.
                client.setSoTimeout(30000);
            } catch (IOException ignored) {
            }

            String peerName = peer.getHostAddress();
            Log.i(TAG, "client connected: " + peerName);
            // "client connected from ..." is reported once via the listener
            // callback (RemoteServerService.onClientConnected). Posting it here
            // as well would duplicate every connection in the log.
            ClientHandler handler;
            try {
                handler = new ClientHandler(client, peerName);
            } catch (IOException e) {
                Log.w(TAG, "handler creation failed: " + e.getMessage());
                closeQuietly(client);
                continue;
            }
            mHandlers.add(handler);
            if (mListener != null) {
                mListener.onClientConnected(peerName);
            }
            handler.start();
        }
    }

    void stop() {
        mRunning = false;
        ServerSocket server = mServerSocket;
        mServerSocket = null;
        if (server != null) {
            closeQuietly(server);
        }
        // Interrupt first, then wait: an interrupted read throws immediately,
        // so the handlers can run their cleanup before their sockets are closed.
        for (ClientHandler handler : mHandlers) {
            handler.shutdown();
        }
        for (ClientHandler handler : mHandlers) {
            try {
                handler.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        mHandlers.clear();
        if (mListener != null) {
            mListener.onStopped();
        }
        // "server stopped" is reported once via the listener callback
        // (RemoteServerService.onStopped). Posting it here as well would
        // duplicate every stop in the log.
    }

    List<String> connectedPeers() {
        List<String> peers = new CopyOnWriteArrayList<>();
        for (ClientHandler handler : mHandlers) {
            peers.add(handler.peer);
        }
        return peers;
    }

    static String scopeName(int scope) {
        switch (scope) {
            case NetworkInterceptor.SCOPE_ALL:
                return "all";
            case NetworkInterceptor.SCOPE_LAN:
                return "lan";
            case NetworkInterceptor.SCOPE_TAILSCALE:
            default:
                return "tailscale";
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(ServerSocket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    /**
     * One client connection.
     *
     * Kept as an inner class only so it can report back to the Listener; all
     * per-connection state is instance state, never shared.
     */
    private final class ClientHandler extends Thread {

        private static final int NO_CONTEXT = -1;

        private final Socket mSocket;
        private final DataOutputStream mOut;
        private final DataInputStream mIn;
        private final String peer;
        /**
         * UI refs for this connection only.
         *
         * Node ids handed out by ui_tree are generation-scoped, so two clients
         * must never share the map: a ref from one session would otherwise be
         * resolved against the other's tree and act on the wrong element.
         */
        private final com.remotetail.a11y.UiSession mUiSession = new com.remotetail.a11y.UiSession();
        private volatile boolean mDisconnected;

        private ClientHandler(Socket socket, String peer) throws IOException {
            super("remotetail-client");
            mSocket = socket;
            mOut = new DataOutputStream(socket.getOutputStream());
            mIn = new DataInputStream(socket.getInputStream());
            this.peer = peer;
        }

        @Override
        public void run() {
            try {
                if (!authenticate()) {
                    Log.w(TAG, "auth failed for " + peer);
                    return;
                }
                commandLoop();
            } catch (Exception e) {
                if (!mDisconnected) {
                    Log.w(TAG, "session with " + peer + " ended: " + e.getMessage());
                }
            } finally {
                cleanup();
            }
        }

        /**
         * Expects exactly one hello frame carrying the token.
         *
         * Auth happens before any command is parsed, so an unauthenticated
         * peer learns nothing about the protocol beyond "wrong credentials",
         * and there is no window in which the server will execute a command
         * from an unknown source.
         *
         * The client's leading auth frame is consumed in EVERY path, not just
         * the token path. Whitelist mode decides on the address, not the
         * token, but the frame is still sitting on the wire: leaving it unread
         * shifts every later request by one, so the server answers
         * {"type":"hello"} with the reply to {"token":...} ("unknown request
         * type") and the reply to ui_tree lands on whichever frame the client
         * sent next. That looked like a missing UI-control feature when it
         * was only a stream desync.
         */
        private boolean authenticate() throws IOException {
            // Slight delay so an attacker cannot spray brute-force attempts
            // faster than the constant-time token check chews through.
            try {
                Thread.sleep(200);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            Protocol.Header header = Protocol.read(mIn);
            if (header.isFin()) {
                return false;
            }
            String presented = null;
            if (header.length > 0) {
                byte[] payload = Protocol.readPayload(mIn, header.length);
                String json = new String(payload, "UTF-8");
                presented = Json.miniField(json, "token");
            }

            Context appContext = AppContextHolder.get();

            // Whitelist mode: the user approves each new client via notification.
            // If the client is already on the whitelist (or token is empty), skip ahead.
            if (appContext != null && RemoteConfig.whitelistMode(appContext)) {
                if (RemoteConfig.isWhitelisted(appContext, peer)) {
                    Protocol.writeJson(mOut, "{\"status\":\"ok\",\"message\":\"authenticated\"}");
                    RemoteEventLog.post("client authenticated (whitelisted): " + peer);
                    return true;
                }
                if (RemoteConfig.whitelistAutoTailscale(appContext)) {
                    try {
                        if (NetworkInterceptor.isTailscale(java.net.InetAddress.getByName(peer))) {
                            Protocol.writeJson(mOut, "{\"status\":\"ok\",\"message\":\"authenticated\"}");
                            RemoteEventLog.post("client authenticated (tailscale auto-allow): " + peer);
                            return true;
                        }
                    } catch (java.net.UnknownHostException ignored) {
                        // Fall through to the approval flow below.
                    }
                }
                // Pending approval notification; wait for the user's decision.
                WhitelistApprovalService.requestApproval(appContext, peer, peer);
                Boolean decision = WhitelistApprovalService.waitForDecision(peer, 30000L);
                if (decision != null && decision) {
                    Protocol.writeJson(mOut, "{\"status\":\"ok\",\"message\":\"authenticated\"}");
                    RemoteEventLog.post("[APPROVED] " + peer + " (user approved)");
                    RemoteEventLog.post("client authenticated (user approved): " + peer);
                    return true;
                }
                // Denied, or timed out: drop the connection.
                if (decision == null) {
                    RemoteEventLog.post("[REJECTED] " + peer + " (no answer in 30s, timed out — retry to prompt again)");
                } else {
                    RemoteEventLog.post("[REJECTED] " + peer + " (user denied)");
                }
                RemoteEventLog.post("auth FAILED from " + peer
                        + (decision == null ? " (no decision)" : " (user denied)"));
                SuspiciousAlert.post(appContext, appContext.getString(com.remotetail.R.string.remotetail_suspicious_auth_fail), peer);
                try {
                    Protocol.writeJson(mOut, "{\"status\":\"error\",\"message\":\"not approved by user\"}");
                } catch (Exception ignored) {
                }
                return false;
            }

            // presented was already consumed above, before the whitelist
            // branch, so every path leaves the stream at the first command.

            if (!hasToken()) {
                RemoteEventLog.post("auth FAILED from " + peer + " (no token configured)");
                if (appContext != null) {
                    SuspiciousAlert.post(appContext, appContext.getString(com.remotetail.R.string.remotetail_suspicious_auth_fail), peer);
                }
                Protocol.writeJson(mOut, "{\"status\":\"error\",\"message\":\"no token configured on this phone\"}");
                return false;
            }
            if (!tokenMatches(presented)) {
                RemoteEventLog.post("auth FAILED from " + peer);
                if (appContext != null) {
                    SuspiciousAlert.post(appContext, appContext.getString(com.remotetail.R.string.remotetail_suspicious_auth_fail), peer);
                }
                Protocol.writeJson(mOut, "{\"status\":\"error\",\"message\":\"authentication failed\"}");
                return false;
            }
            Protocol.writeJson(mOut, "{\"status\":\"ok\",\"message\":\"authenticated\"}");
            RemoteEventLog.post("client authenticated: " + peer);
            return true;
        }

        private void commandLoop() throws IOException {
            while (!mDisconnected) {
                Protocol.Header header = Protocol.read(mIn);
                if (header.isFin()) {
                    break;
                }
                if (header.length == 0) {
                    continue;
                }
                byte[] payload = Protocol.readPayload(mIn, header.length);
                if (header.isBinary()) {
                    // A binary frame is an APK upload. It is paired with the
                    // install request that precedes it.
                    handleUpload(payload);
                } else {
                    String json = new String(payload, "UTF-8");
                    String type = Json.miniField(json, "type");
                    if ("shell".equals(type)) {
                        handleShell(Json.miniField(json, "command"));
                    } else if ("pull".equals(type)) {
                        handlePull(Json.miniField(json, "path"));
                    } else if ("push".equals(type)) {
                        // The frame immediately following a push request is
                        // the file payload; it must be binary. Read it here
                        // (the single canonical pairing point) and pass the
                        // already-decoded payload to handlePush so nothing
                        // downstream reads a second frame off the socket.
                        Protocol.Header next = Protocol.read(mIn);
                        if (next.isFin()) {
                            if (next.length > 0) {
                                Protocol.skipPayload(mIn, next.length);
                            }
                            break;
                        }
                        if (!next.isBinary()) {
                            if (next.length > 0) {
                                Protocol.skipPayload(mIn, next.length);
                            }
                            Protocol.writeJson(mOut, "{\"status\":\"error\",\"message\":\"expected binary upload frame after push request\"}");
                            continue;
                        }
                        byte[] apk = Protocol.readPayload(mIn, next.length);
                        handlePush(Json.miniField(json, "path"), apk);
                    } else if ("hello".equals(type)) {
                        // hello is a harmless capabilities probe clients send
                        // before choosing a verb; keep it a first-class reply
                        // instead of logging it as an unknown type.
                        Context appContext = AppContextHolder.get();
                        boolean ui = appContext != null && RemoteConfig.uiControlEnabled(appContext);
                        boolean keepAwake = appContext != null && RemoteConfig.keepAwakeEnabled(appContext);
                        int scope = appContext != null ? RemoteConfig.scope(appContext)
                                : NetworkInterceptor.SCOPE_TAILSCALE;

                        String tailscaleJson = "null";
                        StringBuilder lanJson = new StringBuilder();
                        boolean firstLan = true;
                        for (NetworkInterceptor.BindAddress ba :
                                NetworkInterceptor.snapshotAddresses()) {
                            String ip = ba.address.getHostAddress();
                            if (NetworkInterceptor.isTailscale(ba.address)) {
                                tailscaleJson = "\"" + ip + "\"";
                            } else {
                                if (!firstLan) {
                                    lanJson.append(",");
                                }
                                lanJson.append("\"").append(ip).append("\"");
                                firstLan = false;
                            }
                        }

                        Protocol.writeJson(mOut,
                                "{\"status\":\"ok\",\"message\":\"hello\","
                                        + "\"capabilities\":{\"ui\":" + ui
                                        + ",\"keep_awake\":" + keepAwake + "},"
                                        + "\"addresses\":{\"tailscale\":" + tailscaleJson
                                        + ",\"lan\":[" + lanJson + "]},"
                                        + "\"scope\":" + scope + "}");
                    } else if ("keep_awake".equals(type)) {
                        // Agent-driven keep-awake toggle. enable defaults to
                        // true when absent so a bare {"type":"keep_awake"} flips it on.
                        // The reply carries the new state; the wake lock itself is
                        // applied in RemoteServerService.applyKeepAwake() which
                        // is the single place that acquires/releases the lock.
                        Context appContext = AppContextHolder.get();
                        if (appContext == null) {
                            Protocol.writeJson(mOut,
                                    "{\"status\":\"error\",\"message\":\"no context\"}");
                            continue;
                        }
                        String flag = Json.miniField(json, "enable");
                        boolean enable = !"false".equals(flag) && !"0".equals(flag);
                        if (flag == null) {
                            // No explicit enable field: toggle.
                            enable = !RemoteConfig.keepAwakeEnabled(appContext);
                        }
                        RemoteConfig.setKeepAwakeEnabled(appContext, enable);
                        RemoteServerService.applyKeepAwake(appContext);
                        RemoteEventLog.post("keep_awake -> " + (enable ? "on" : "off") + " (client)");
                        Protocol.writeJson(mOut,
                                "{\"status\":\"ok\",\"message\":\"keep_awake\","
                                        + "\"enabled\":" + enable + "}");
                    } else if (type != null && type.startsWith("ui_")) {
                        handleUi(type, json);
                    } else {
                        RemoteEventLog.post("unknown type from " + peer + ": " + type);
                        Context appContext = AppContextHolder.get();
                        if (appContext != null) {
                            SuspiciousAlert.post(appContext, appContext.getString(com.remotetail.R.string.remotetail_suspicious_unknown), peer);
                        }
                        Protocol.writeJson(mOut,
                                "{\"status\":\"error\",\"message\":\"unknown request type: \""
                                        + Json.escape(type) + "\"}");
                    }
                }
            }
        }

        /**
         * Runs one remote shell command and streams its output back.
         *
         * Output arrives as binary frames rather than JSON lines because logcat
         * and screencap emit arbitrary bytes, and encoding those as JSON would
         * double their size and mangle anything non-UTF-8. A final JSON frame
         * carries the exit status so the client knows when the command is done.
         *
         * UI control rides on a separate handler below: ui_* frames arrive from
         * the remote UI control client and are dispatched to the accessibility
         * controller rather than the shell runner.
         */

        /**
         * Routes a ui_* request into the accessibility controller.
         *
         * The flag check lives here as well as in the controller so the kill
         * switch is one obvious place: even if the controller's own check is
         * ever bypassed, this socket never forwards a UI command that the
         * user has not opted into. A null context can only happen before
         * AppContextHolder.init(), which is not a running server.
         */
        private void handleUi(String type, String json) throws IOException {
            Context appContext = AppContextHolder.get();
            if (appContext == null || !RemoteConfig.uiControlEnabled(appContext)) {
                Protocol.writeJson(mOut,
                        "{\"status\":\"error\",\"message\":\"ui control disabled\"}");
                return;
            }
            // UiController never throws: every failure is an error JSON, so
            // one malformed frame cannot take the connection down.
            String reply = com.remotetail.a11y.UiController.handle(type, json, mUiSession);
            RemoteEventLog.post(peer + " ui " + type);
            Protocol.writeJson(mOut, reply);
        }

        private void handleShell(final String command) {
            if (command == null || command.isEmpty()) {
                try {
                    sendError("missing command");
                } catch (IOException ignored) {
                }
                return;
            }
            RemoteEventLog.post(peer + " > " + command);
            ShizukuRunner.exec(command, new ShizukuRunner.Callback() {
                @Override
                public void onOutput(String line, boolean stderr) {
                    String tag = stderr ? "[stderr] " : "";
                    RemoteEventLog.post(peer + " < " + tag + line);
                    try {
                        byte[] data = (line + "\n").getBytes("UTF-8");
                        Protocol.writeBinary(mOut, data);
                    } catch (IOException e) {
                        forceDisconnect();
                    }
                }

                @Override
                public void onFinished(int exitCode) {
                    RemoteEventLog.post("command finished, exit=" + exitCode);
                    try {
                        Protocol.writeJson(mOut, "{\"status\":\"done\",\"exit\":\""
                                + exitCode + "\"}");
                    } catch (IOException e) {
                        forceDisconnect();
                    }
                }
            });
        }

        /**
         * Streams a file back to the client over the wire.
         *
         * The bytes go out as binary frames, exactly like shell output but
         * with no HTML-escape and no line-splitting: the shell runner HTML-
         * escapes every line, and a large file desyncs that stream. The pull
         * path uses the binary shell channel instead, which relays raw bytes,
         * so the APK comes through bit-for-bit. The final frame is always a
         * JSON status so the client can tell when the transfer is done.
         */
        private void handlePull(final String path) {
            if (path == null || path.trim().isEmpty()) {
                try {
                    sendError("missing path");
                } catch (IOException ignored) {
                }
                return;
            }
            final String trimmed = path.trim();
            RemoteEventLog.post(peer + " pull " + trimmed);
            ShizukuRunner.execBinary("cat " + shellQuote(trimmed), new ShizukuRunner.BinaryCallback() {
                @Override
                public void onChunk(byte[] bytes) {
                    if (bytes == null || bytes.length == 0) {
                        return;
                    }
                    try {
                        Protocol.writeBinary(mOut, bytes);
                    } catch (IOException e) {
                        forceDisconnect();
                    }
                }

                @Override
                public void onFinished(int exitCode) {
                    RemoteEventLog.post("pull finished, exit=" + exitCode);
                    try {
                        Protocol.writeJson(mOut, "{\"status\":\"done\",\"exit\":\""
                                + exitCode + "\"}");
                    } catch (IOException e) {
                        forceDisconnect();
                    }
                }
            });
        }

        /**
         * Writes an uploaded APK to a temp file and installs it as uid 2000.
         *
         * The frame immediately following a push request is the file payload;
         * it must be binary. commandLoop() reads that frame and passes the
         * already-decoded payload here; this method must not read another
         * frame off the socket, or the stream desynchronises for every
         * subsequent request on this connection.
         *
         * The install runs as a separate shell process rather than through
         * PackageInstaller because PackageInstaller's session API is built for
         * user-confirmed installs and gives no reliable exit status; pm gives
         * one line of output and an exit code, which is all a remote client
         * needs to decide whether to keep going.
         *
         * Path validation: null/blank-after-trim falls back to the default
         * /data/local/tmp/remotetail-upload.apk. A non-empty path is
         * canonicalised and rejected when its parent directory does not
         * exist, or when it is not a plain .apk file directly under a
         * writable temp location (strictly /data/local/tmp or the app cache
         * dir). This confines a remote client to throwaway locations instead
         * of any path this uid can write, and prevents overwriting arbitrary
         * existing files (e.g. /data/system/... or a parent-dir traversal).
         * Note the parent-existence + allowlist checks are the confinement;
         * canonicalisation alone would still permit any absolute path.
         */
        private void handlePush(String path, byte[] apk) throws IOException {
            if (apk == null) {
                sendError("missing upload payload");
                return;
            }
            String trimmed = path == null ? "" : path.trim();
            String target;
            if (trimmed.isEmpty()) {
                // The app's uid-2000 server process cannot write
                // /data/local/tmp (shell-owned on modern Android), but its own
                // cache dir is always writable and pm install accepts any
                // path the calling uid can read.
                target = uploadTarget();
            } else {
                java.io.File candidate = new java.io.File(trimmed).getCanonicalFile();
                java.io.File parent = candidate.getParentFile();
                if (parent == null || !parent.isDirectory()) {
                    sendError("invalid push path: parent directory does not exist");
                    return;
                }
                String parentPath = parent.getPath();
                boolean inTmp = "/data/local/tmp".equals(parentPath);
                String cachePath = null;
                try {
                    android.content.Context ctx = AppContextHolder.get();
                    if (ctx != null && ctx.getCacheDir() != null) {
                        cachePath = ctx.getCacheDir().getCanonicalPath();
                    }
                } catch (Exception ignored) {
                }
                boolean inCache = cachePath != null && cachePath.equals(parentPath);
                if (!inTmp && !inCache) {
                    sendError("invalid push path: parent outside allowed upload directories");
                    return;
                }
                if (!candidate.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) {
                    sendError("invalid push path: must end with .apk");
                    return;
                }
                if (candidate.exists() && !candidate.isFile()) {
                    sendError("invalid push path: not a regular file");
                    return;
                }
                target = candidate.getPath();
            }
            java.io.FileOutputStream out = null;
            try {
                out = new java.io.FileOutputStream(target);
                out.write(apk);
                out.flush();
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (IOException ignored) {
                    }
                }
            }
            Protocol.writeJson(mOut, "{\"status\":\"stored\",\"path\":\""
                    + Json.escape(target) + "\"}");
            RemoteEventLog.post("push stored at " + target);

            // pm (system_server) cannot read app-private or sdcard paths, so
            // stream the file into the install session from the shell side:
            // the UserService runs as uid 2000, which CAN read our cache file,
            // and 'pm install' reads the apk on stdin when given -S <size>.
            // 'cat | pm install' needs sh -c, which is what the runner does.
            final String command = "cat " + shellQuote(target) + " | pm install -r -d -S "
                    + apk.length;
            handleShell(command);
        }

        /**
         * Default landing spot for pushed APKs: the app's own cache dir.
         *
         * /data/local/tmp looks natural but is owned by root:shell with
         * 0771 on modern Android, so a uid-2000 *app* process gets EACCES
         * on open(). The Shizuku UserService runs as uid 2000, but this
         * server process does not - it runs as the app itself.
         */
        private String uploadTarget() {
            java.io.File dir = null;
            try {
                android.content.Context ctx = AppContextHolder.get();
                if (ctx != null) {
                    dir = ctx.getExternalCacheDir();
                    if (dir == null) {
                        dir = ctx.getCacheDir();
                    }
                }
            } catch (Exception ignored) {
            }
            if (dir == null) {
                dir = new java.io.File("/data/local/tmp");
            }
            return new java.io.File(dir, "remotetail-upload.apk").getPath();
        }

        private void handleUpload(byte[] data) throws IOException {
            Protocol.writeJson(mOut, "{\"status\":\"error\",\"message\":\"unexpected upload frame\"}");
        }

        private String statusOk(String what) {
            return "{\"status\":\"ok\",\"type\":\"" + Json.escape(what) + "\"}";
        }

        private void sendError(String message) throws IOException {
            Protocol.writeJson(mOut, "{\"status\":\"error\",\"message\":\""
                    + Json.escape(message) + "\"}");
        }

        private boolean hasToken() {
            return RemoteConfig.hasToken(AppContextHolder.get());
        }

        private boolean tokenMatches(String presented) {
            if (presented == null) {
                return false;
            }
            return RemoteConfig.tokenValid(AppContextHolder.get(), presented);
        }

        private void forceDisconnect() {
            mDisconnected = true;
            closeQuietly(mSocket);
        }

        private void shutdown() {
            mDisconnected = true;
            closeQuietly(mSocket);
            interrupt();
        }

        private void cleanup() {
            mDisconnected = true;
            mHandlers.remove(this);
            closeQuietly(mSocket);
            if (mListener != null) {
                mListener.onClientDisconnected(peer);
            }
        }

        private void closeQuietly(Socket socket) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }

        private String shellQuote(String value) {
            return "'" + value.replace("'", "'\\''") + "'";
        }
    }
}
