package com.remotetail.a11y;

/**
 * Minimal string-oriented JSON helpers for UI control requests, mirrored from
 * com.remotetail.remoteserver.Json defensive style.
 */
final class UiJson {

    private UiJson() {
    }

    static String field(String json, String key) {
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

    private static String tolerantValue(String json, String key) {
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
        if (cursor >= json.length()) {
            return null;
        }
        int end = cursor;
        while (end < json.length()) {
            char c = json.charAt(end);
            if (c == ',' || c == '}' || c == ']' || Character.isWhitespace(c)) {
                break;
            }
            end++;
        }
        if (end <= cursor) {
            return null;
        }
        return json.substring(cursor, end);
    }

    static int intField(String json, String key, int fallback) {
        String raw = tolerantValue(json, key);
        if (raw == null) {
            return fallback;
        }
        try {
            if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length() >= 2) {
                return Integer.parseInt(raw.substring(1, raw.length() - 1).trim());
            }
            return Integer.parseInt(raw.trim());
        } catch (Throwable ignored) {
            String s = field(json, key);
            if (s != null) {
                try { return Integer.parseInt(s.trim()); } catch (Throwable ignored2) { return fallback; }
            }
            return fallback;
        }
    }

    static long longField(String json, String key, long fallback) {
        String raw = tolerantValue(json, key);
        if (raw == null) {
            return fallback;
        }
        try {
            if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length() >= 2) {
                return Long.parseLong(raw.substring(1, raw.length() - 1).trim());
            }
            return Long.parseLong(raw.trim());
        } catch (Throwable ignored) {
            String s = field(json, key);
            if (s != null) {
                try { return Long.parseLong(s.trim()); } catch (Throwable ignored2) { return fallback; }
            }
            return fallback;
        }
    }

    static boolean boolField(String json, String key, boolean fallback) {
        String raw = tolerantValue(json, key);
        if (raw == null) {
            // Try string form "true"/"false"
            String s = field(json, key);
            if (s != null) {
                if ("true".equalsIgnoreCase(s.trim())) return true;
                if ("false".equalsIgnoreCase(s.trim())) return false;
            }
            return fallback;
        }
        if ("true".equalsIgnoreCase(raw)) {
            return true;
        }
        if ("false".equalsIgnoreCase(raw)) {
            return false;
        }
        if ("\"true\"".equalsIgnoreCase(raw)) {
            return true;
        }
        if ("\"false\"".equalsIgnoreCase(raw)) {
            return false;
        }
        return fallback;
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
