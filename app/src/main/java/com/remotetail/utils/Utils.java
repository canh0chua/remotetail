package com.remotetail.utils;

import android.content.Context;
import android.widget.Toast;

import androidx.preference.PreferenceManager;

/** Minimal preference + escaping helpers used by the remote server code. */
public final class Utils {

    private Utils() {
    }

    public static boolean getBoolean(String name, boolean def, Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context).getBoolean(name, def);
    }

    public static int getInt(String name, int def, Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context).getInt(name, def);
    }

    public static String getString(String name, String def, Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context).getString(name, def);
    }

    public static void saveBoolean(String name, boolean value, Context context) {
        PreferenceManager.getDefaultSharedPreferences(context).edit().putBoolean(name, value).apply();
    }

    public static void saveInt(String name, int value, Context context) {
        PreferenceManager.getDefaultSharedPreferences(context).edit().putInt(name, value).apply();
    }

    public static void saveString(String name, String value, Context context) {
        PreferenceManager.getDefaultSharedPreferences(context).edit().putString(name, value).apply();
    }

    /*
     * Shell output is rendered as HTML so errors can be coloured, which means anything
     * that is not markup has to be escaped first or it gets swallowed by the parser.
     */
    public static String escapeHtml(String text) {
        if (text == null || (text.indexOf('&') < 0 && text.indexOf('<') < 0 && text.indexOf('>') < 0)) {
            return text;
        }
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    public static Toast toast(CharSequence message, Context context) {
        return Toast.makeText(context, message, Toast.LENGTH_SHORT);
    }
}
