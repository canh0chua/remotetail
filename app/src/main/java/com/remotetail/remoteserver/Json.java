package com.remotetail.remoteserver;

/**
 * Minimal string-oriented JSON helpers.
 *
 * Not using org.json because it is unavailable inside the Shizuku UserService
 * process, and these messages are all shallow objects with known keys. Keeping
 * to "find the key, read the value" means the request parser cannot be made to
 * allocate unexpected object graphs from hostile input: the worst case is a
 * wrong answer, not a crash or an OOM.
 */
final class Json {

    private Json() {
    }

    /**
     * Reads a top-level string field. Returns null when the key is absent.
     *
     * Only string values are supported, and only at the top level: every
     * message RemoteTail exchanges is a flat object, so anything else in the
     * payload is a malformed request, not something to decode further.
     */
    static String miniField(String json, String key) {
        if (json == null || key == null) {
            return null;
        }
        String needle = "\"" + key + "\"";
        int valueStart = json.indexOf(needle);
        if (valueStart < 0) {
            return null;
        }
        int colon = json.indexOf(':', valueStart + needle.length());
        if (colon < 0) {
            return null;
        }
        int cursor = colon + 1;
        while (cursor < json.length() && Character.isWhitespace(json.charAt(cursor))) {
            cursor++;
        }
        if (cursor >= json.length() || json.charAt(cursor) != '"') {
            return null;
        }
        StringBuilder value = new StringBuilder();
        for (int i = cursor + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                char next = json.charAt(++i);
                switch (next) {
                    case 'n':
                        value.append('\n');
                        break;
                    case 'r':
                        value.append('\r');
                        break;
                    case 't':
                        value.append('\t');
                        break;
                    case 'b':
                        value.append('\b');
                        break;
                    case 'f':
                        value.append('\f');
                        break;
                    case 'u':
                        if (i + 4 < json.length()) {
                            try {
                                value.append((char) Integer.parseInt(
                                        json.substring(i + 1, i + 5), 16));
                                i += 4;
                            } catch (NumberFormatException ignored) {
                            }
                        }
                        break;
                    default:
                        value.append(next);
                        break;
                }
            } else if (c == '"') {
                return value.toString();
            } else {
                value.append(c);
            }
        }
        return null;
    }

    static String escape(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '"':
                    out.append("\\\"");
                    break;
                case '\\':
                    out.append("\\\\");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                case '\b':
                    out.append("\\b");
                    break;
                case '\f':
                    out.append("\\f");
                    break;
                default:
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                    break;
            }
        }
        return out.toString();
    }
}