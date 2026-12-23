package top.jessi.videoplayer.cache.internal;

import android.util.Log;
import java.util.regex.Pattern;

public final class Logger {

    private static final String TAG = "VideoCache";

    // URLs may contain credentials or signed query parameters; logging is opt-in.
    private static volatile boolean IS_DEBUG = false;
    private static final Pattern URL = Pattern.compile("(?i)https?://[^\\s\\\"'<>]+");

    private static String redact(String message) {
        return message == null ? "" : URL.matcher(message).replaceAll("[url]");
    }

    public static void setDebug(boolean isDebug) {
        IS_DEBUG = isDebug;
    }

    public static void debug(String msg) {
        if (IS_DEBUG) {
            Log.d(TAG, redact(msg));
        }
    }

    public static void info(String msg) {
        if (IS_DEBUG) {
            Log.i(TAG, redact(msg));
        }
    }

    public static void warn(String msg) {
        if (IS_DEBUG) {
            Log.w(TAG, redact(msg));
        }
    }

    public static void error(String msg) {
        if (IS_DEBUG) {
            Log.e(TAG, redact(msg));
        }
    }
}
