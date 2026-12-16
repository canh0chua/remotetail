package com.remotetail.remoteserver;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UTFDataFormatException;

/**
 * Wire framing for the RemoteTail control socket.
 *
 * Framing exists because a raw byte stream has no message boundaries: a client
 * that writes an install command and its APK in two pieces would leave the
 * phone unable to tell where the command ends and the file starts. Every frame
 * is length-prefixed, so a reader that loses sync can resynchronise by scanning
 * for the magic rather than misparsing the rest of the connection forever.
 *
 * Frame layout:
 *   magic   4 bytes  'R','T','0','1'
 *   flags   4 bytes  big-endian int, see FLAG_* below
 *   length  4 bytes  big-endian int, payload size (0 is legal)
 *   payload length bytes
 */
final class Protocol {

    static final int MAGIC_LEN = 4;
    static final byte[] MAGIC = {'R', 'T', '0', '1'};

    /** Payload is UTF-8 JSON. */
    static final int FLAG_JSON = 1;
    /** Payload is raw bytes (APK, logcat chunk, screencap, ...). */
    static final int FLAG_BINARY = 2;
    /** Terminal frame: the sender is done and the connection should wind down. */
    static final int FLAG_FIN = 4;

    private static final int HEADER_LEN = MAGIC_LEN + 4 /* flags */ + 4 /* length */;
    static final int MAX_FRAME = 64 * 1024 * 1024;

    private Protocol() {
    }

    static void write(DataOutputStream out, int flags, byte[] payload) throws IOException {
        byte[] data = payload == null ? new byte[0] : payload;
        if (data.length > MAX_FRAME) {
            throw new IOException("frame of " + data.length + " bytes exceeds the "
                    + MAX_FRAME + " byte limit; split the payload");
        }
        out.write(MAGIC);
        out.writeInt(flags);
        out.writeInt(data.length);
        out.write(data);
        out.flush();
    }

    static void writeJson(DataOutputStream out, String json) throws IOException {
        write(out, FLAG_JSON, json.getBytes("UTF-8"));
    }

    static void writeBinary(DataOutputStream out, byte[] data) throws IOException {
        write(out, FLAG_BINARY, data == null ? new byte[0] : data);
    }

    static void writeFin(DataOutputStream out) throws IOException {
        write(out, FLAG_FIN, null);
    }

    /** Header returned by {@link #read(DataInputStream)}. */
    static final class Header {
        final int flags;
        final int length;

        Header(int flags, int length) {
            this.flags = flags;
            this.length = length;
        }

        boolean isJson() {
            return (flags & FLAG_JSON) != 0;
        }

        boolean isBinary() {
            return (flags & FLAG_BINARY) != 0;
        }

        boolean isFin() {
            return (flags & FLAG_FIN) != 0;
        }
    }

    /**
     * Reads one frame header and its payload.
     *
     * Throws EOFException on a clean disconnect so callers can distinguish
     * "client went away" from "connection broke", and resynchronises on a bad
     * magic by scanning forward instead of failing, since a truncated write on
     * the client side is far more likely than a corrupted stream.
     */
    static Header read(DataInputStream in) throws IOException {
        byte[] magic = new byte[MAGIC_LEN];
        int read = 0;
        while (read < MAGIC_LEN) {
            int n = in.read(magic, read, MAGIC_LEN - read);
            if (n < 0) {
                throw new EOFException("stream ended at offset " + read + " of the frame header");
            }
            read += n;
        }
        if (!matches(magic)) {
            // Drop bytes until the next plausible header. Without this, one
            // malformed frame makes every subsequent read meaningless.
            int resyncs = 0;
            while (resyncs++ < 4096) {
                int b = in.read();
                if (b < 0) {
                    throw new IOException("bad frame magic and the stream ended before a resync point");
                }
                System.arraycopy(magic, 1, magic, 0, MAGIC_LEN - 1);
                magic[MAGIC_LEN - 1] = (byte) b;
                if (matches(magic)) {
                    break;
                }
            }
            if (!matches(magic)) {
                throw new IOException("bad frame magic, no resync point within 4096 bytes");
            }
        }
        int flags = in.readInt();
        int length = in.readInt();
        if (length < 0 || length > MAX_FRAME) {
            throw new IOException("frame declares an implausible length: " + length);
        }
        // The payload is NOT consumed here. Callers pair read() with
        // readPayload() so a frame whose body they do not need (a huge binary
        // blob, say) can be skipped without allocating for it. Reading both in
        // one call makes every caller allocate a buffer it may throw away.
        return new Header(flags, length);
    }

    /**
     * How many bytes remain for the current frame.
     *
     * Used to discard an unwanted payload instead of allocating it.
     */
    static void skipPayload(DataInputStream in, int length) throws IOException {
        long skipped = 0;
        while (skipped < length) {
            long n = in.skip(length - skipped);
            if (n <= 0) {
                // skip() may return 0 on a socket; a single read guarantees
                // progress or an EOF.
                if (in.read() < 0) {
                    throw new EOFException("stream ended " + (length - skipped)
                            + " bytes into a payload");
                }
                skipped += 1;
            } else {
                skipped += n;
            }
        }
    }

    /**
     * Reads {@code len} bytes, tolerating transient socket timeouts.
     *
     * The client socket carries a 30s SoTimeout so a dead peer cannot pin a
     * handler thread forever. Over a slow link (Tailscale) a huge single frame
     * (a 9 MB APK push) can stall longer than that between refills; a bare
     * read()/readFully() surfaces SocketTimeoutException and tears the
     * connection down even though more bytes are on the way. This helper
     * retries a bounded number of times per gap so such a push completes,
     * while a truly dead peer still fails after the budget expires.
     */
    static final int MAX_TIMEOUT_RETRIES = 12;

    private static int readRetry(java.io.InputStream in, byte[] buf, int off, int len)
            throws IOException {
        int failures = 0;
        while (true) {
            try {
                return in.read(buf, off, len);
            } catch (java.net.SocketTimeoutException e) {
                if (++failures > MAX_TIMEOUT_RETRIES) {
                    throw e;
                }
                try {
                    Thread.sleep(500L);
                } catch (InterruptedException ignored) {
                    // interrupted while waiting for the peer; keep reading
                }
            }
        }
    }

    static void readFullyRetry(DataInputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = readRetry(in, buf, off, buf.length - off);
            if (n < 0) {
                throw new EOFException("stream ended after " + off + "/" + buf.length + " bytes");
            }
            off += n;
        }
    }

    static byte[] readPayload(DataInputStream in, int length) throws IOException {
        try {
            byte[] payload = new byte[length];
            readFullyRetry(in, payload);
            return payload;
        } catch (UTFDataFormatException e) {
            throw new IOException("malformed UTF-8 in frame payload", e);
        }
    }

    private static boolean matches(byte[] magic) {
        for (int i = 0; i < MAGIC_LEN; i++) {
            if (magic[i] != MAGIC[i]) {
                return false;
            }
        }
        return true;
    }
}