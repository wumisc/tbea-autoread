package io.github.wumisc.tbeaautoread;

import android.content.Context;
import android.content.SharedPreferences;

public final class Prefs {
    private static final String FILE = "settings";
    private static final String K_OP_DELAY = "op_delay_ms";
    private static final String K_SCROLL_DELAY = "scroll_delay_ms";
    private static final String K_MAX_ARTICLES = "max_articles";
    private static final String K_MAX_SCROLLS = "max_scrolls";
    private static final String K_RUN_REQUESTED = "run_requested";
    private static final String K_ACCESSIBILITY_MODE = "accessibility_mode";

    private Prefs() {}

    private static SharedPreferences sp(Context c) {
        return (c == null ? App.ctx() : c).getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static int opDelay() {
        return clamp(sp(null).getInt(K_OP_DELAY, 800), 300, 3000);
    }

    public static void setOpDelay(int v) {
        sp(null).edit().putInt(K_OP_DELAY, clamp(v, 300, 3000)).apply();
    }

    public static int scrollDelay() {
        return clamp(sp(null).getInt(K_SCROLL_DELAY, 700), 300, 3000);
    }

    public static void setScrollDelay(int v) {
        sp(null).edit().putInt(K_SCROLL_DELAY, clamp(v, 300, 3000)).apply();
    }

    public static int maxArticles() {
        return clamp(sp(null).getInt(K_MAX_ARTICLES, 0), 0, 500);
    }

    public static void setMaxArticles(int v) {
        sp(null).edit().putInt(K_MAX_ARTICLES, clamp(v, 0, 500)).apply();
    }

    public static int maxScrolls() {
        return clamp(sp(null).getInt(K_MAX_SCROLLS, 60), 10, 200);
    }

    public static void setMaxScrolls(int v) {
        sp(null).edit().putInt(K_MAX_SCROLLS, clamp(v, 10, 200)).apply();
    }

    public static boolean accessibilityMode() {
        return sp(null).getBoolean(K_ACCESSIBILITY_MODE, false);
    }

    public static void setAccessibilityMode(boolean v) {
        sp(null).edit().putBoolean(K_ACCESSIBILITY_MODE, v).apply();
    }

    public static boolean runRequested() {
        return sp(null).getBoolean(K_RUN_REQUESTED, false);
    }

    public static void setRunRequested(boolean v) {
        sp(null).edit().putBoolean(K_RUN_REQUESTED, v).apply();
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}