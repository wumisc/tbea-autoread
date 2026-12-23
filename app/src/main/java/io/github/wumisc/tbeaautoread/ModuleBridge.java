package io.github.wumisc.tbeaautoread;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

/**
 * App 侧的 LSPosed 模块控制与状态同步。
 */
public final class ModuleBridge {
    private static volatile long lastAliveAt = 0L;
    private static volatile String moduleVersion = "";

    private ModuleBridge() {}

    public static boolean isConnected() {
        return lastAliveAt > 0 && SystemClock.elapsedRealtime() - lastAliveAt < 10000L;
    }

    public static String version() {
        return moduleVersion;
    }

    public static boolean isCurrentVersion() {
        return ModuleProtocol.MODULE_VERSION.equals(moduleVersion);
    }

    public static boolean isReady() {
        return isConnected() && isCurrentVersion();
    }

    public static long lastAliveAt() {
        return lastAliveAt;
    }

    public static void ping(Context c) {
        send(c, new Intent(ModuleProtocol.ACTION_PING));
    }

    public static void start(Context c, int maxArticles, int maxScrolls, int scrollDelay) {
        Intent i = new Intent(ModuleProtocol.ACTION_START);
        i.putExtra(ModuleProtocol.EXTRA_MAX_ARTICLES, maxArticles);
        i.putExtra(ModuleProtocol.EXTRA_MAX_SCROLLS, maxScrolls);
        i.putExtra(ModuleProtocol.EXTRA_SCROLL_DELAY, scrollDelay);
        send(c, i);
    }

    public static void stop(Context c) {
        send(c, new Intent(ModuleProtocol.ACTION_STOP));
    }

    private static void send(Context c, Intent i) {
        try {
            i.setPackage(ModuleProtocol.TARGET_PKG);
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            c.sendBroadcast(i);
        } catch (Throwable t) {
            RuntimeState.log("发送模块指令失败：" + t.getMessage());
        }
    }

    public static void onModuleStatus(Context c, Intent i) {
        boolean wasConnected = isConnected();
        lastAliveAt = SystemClock.elapsedRealtime();
        String ver = i.getStringExtra(ModuleProtocol.EXTRA_MODULE_VERSION);
        if (ver != null && ver.length() > 0) moduleVersion = ver;
        if (!wasConnected) {
            RuntimeState.log("LSPosed 模块已连接（v" + (moduleVersion.isEmpty() ? "?" : moduleVersion) + "）");
        }

        boolean hasState = i.getBooleanExtra(ModuleProtocol.EXTRA_HAS_STATE, false);
        String newLogs = i.getStringExtra(ModuleProtocol.EXTRA_NEW_LOGS);
        if (newLogs != null && newLogs.length() > 0) {
            for (String line : newLogs.split("\n")) {
                if (line != null && line.length() > 0) RuntimeState.log(line);
            }
        }

        if (hasState) {
            String phase = i.getStringExtra(ModuleProtocol.EXTRA_PHASE);
            String status = i.getStringExtra(ModuleProtocol.EXTRA_STATUS);
            int read = i.getIntExtra(ModuleProtocol.EXTRA_READ, RuntimeState.readCount);
            int liked = i.getIntExtra(ModuleProtocol.EXTRA_LIKED, RuntimeState.likeCount);
            int failed = i.getIntExtra(ModuleProtocol.EXTRA_FAILED, RuntimeState.failedLikeCount);
            String current = i.getStringExtra(ModuleProtocol.EXTRA_CURRENT);
            RuntimeState.readCount = read;
            RuntimeState.likeCount = liked;
            RuntimeState.failedLikeCount = failed;
            if (current != null && current.length() > 0) RuntimeState.currentTitle = current;
            if (phase != null) {
                RuntimeState.mode = RuntimeState.MODE_MODULE;
                boolean finished = "done".equals(phase) || "stopped".equals(phase) || "error".equals(phase);
                RuntimeState.running = !finished;
                if (status != null && status.length() > 0) RuntimeState.status = status;
                RuntimeState.notifyListeners();
            } else {
                RuntimeState.notifyListeners();
            }
        } else {
            RuntimeState.notifyListeners();
        }
    }
}