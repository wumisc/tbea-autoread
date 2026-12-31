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
    private static volatile String bootId = "";
    private static volatile int lastModuleLogSeq = 0;
    private static volatile long lastConnectionLogAt = 0L;

    private static volatile String currentRunId = "";
    private static volatile long startAckedAt = 0L;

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

    /** 开始一次运行；runId 用于让模块识别重复下发（App 未收到 ACK 时会重发同一条 start）。 */
    public static void start(Context c, String runId, int maxArticles, int maxScrolls, int scrollDelay,
                             boolean accessibilityAssist) {
        currentRunId = runId == null ? "" : runId;
        startAckedAt = 0L;
        Intent i = new Intent(ModuleProtocol.ACTION_START);
        i.putExtra(ModuleProtocol.EXTRA_RUN_ID, currentRunId);
        i.putExtra(ModuleProtocol.EXTRA_MAX_ARTICLES, maxArticles);
        i.putExtra(ModuleProtocol.EXTRA_MAX_SCROLLS, maxScrolls);
        i.putExtra(ModuleProtocol.EXTRA_SCROLL_DELAY, scrollDelay);
        i.putExtra(ModuleProtocol.EXTRA_ACCESSIBILITY_ASSIST, accessibilityAssist);
        send(c, i);
    }

    public static boolean isStartAcked(String runId) {
        return runId != null && runId.equals(currentRunId) && startAckedAt > 0L;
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

        String newBootId = i.getStringExtra(ModuleProtocol.EXTRA_BOOT_ID);
        boolean bootChanged = newBootId != null && newBootId.length() > 0 && !newBootId.equals(bootId);
        if (bootChanged) {
            bootId = newBootId;
            // TBe+ 进程重启后模块日志序号从头开始，这里同步归零，保证新进程的启动日志能回放出来
            lastModuleLogSeq = 0;
        }

        long now = SystemClock.elapsedRealtime();
        if (!wasConnected) {
            RuntimeState.log("LSPosed 模块已连接（v" + (moduleVersion.isEmpty() ? "?" : moduleVersion) + "）");
            lastConnectionLogAt = now;
        } else if (bootChanged) {
            RuntimeState.log("TBe+ 模块进程已重启（v" + moduleVersion + "）");
        }

        String history = i.getStringExtra(ModuleProtocol.EXTRA_LOG_HISTORY);
        if (history != null && history.length() > 0) {
            int maxSeq = lastModuleLogSeq;
            for (String line : history.split("\n")) {
                if (line == null || line.isEmpty()) continue;
                int bar = line.indexOf('|');
                if (bar <= 0) continue;
                int seq;
                try {
                    seq = Integer.parseInt(line.substring(0, bar));
                } catch (Throwable t) {
                    continue;
                }
                if (seq <= lastModuleLogSeq) continue;
                String msg = line.substring(bar + 1);
                if (msg.length() > 0) RuntimeState.log(msg);
                if (seq > maxSeq) maxSeq = seq;
            }
            lastModuleLogSeq = maxSeq;
        }

        boolean hasState = i.getBooleanExtra(ModuleProtocol.EXTRA_HAS_STATE, false);
        String newLogs = i.getStringExtra(ModuleProtocol.EXTRA_NEW_LOGS);
        if (newLogs != null && newLogs.length() > 0) {
            for (String line : newLogs.split("\n")) {
                if (line != null && line.length() > 0) RuntimeState.log("脚本：" + line);
            }
        }

        if (hasState) {
            String rid = i.getStringExtra(ModuleProtocol.EXTRA_RUN_ID);
            if (rid != null && rid.equals(currentRunId)) startAckedAt = now;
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