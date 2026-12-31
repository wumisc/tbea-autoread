package io.github.wumisc.tbeaautoread;

import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 进程内运行状态 + 日志。服务与界面同进程，界面通过 listener 实时刷新。
 */
public final class RuntimeState {
    public interface Listener {
        void onStateChanged();
    }

    private static final int MAX_LOGS = 400;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final List<String> LOGS = new ArrayList<>();
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    public static final int MODE_NONE = 0;
    public static final int MODE_ACCESSIBILITY = 1;
    public static final int MODE_MODULE = 2;

    public static volatile boolean serviceConnected = false;
    public static volatile boolean running = false;
    public static volatile int mode = MODE_NONE;
    public static volatile String status = "空闲";
    public static volatile int readCount = 0;
    public static volatile int likeCount = 0;
    public static volatile int failedLikeCount = 0;
    public static volatile String currentTitle = "";

    private RuntimeState() {}

    public static void resetRunState() {
        readCount = 0;
        likeCount = 0;
        failedLikeCount = 0;
        currentTitle = "";
        running = true;
        mode = MODE_ACCESSIBILITY;
        status = "准备启动…";
        notifyListeners();
    }

    public static void startModuleRun() {
        readCount = 0;
        likeCount = 0;
        failedLikeCount = 0;
        currentTitle = "";
        running = true;
        mode = MODE_MODULE;
        status = "正在连接 LSPosed 模块…";
        notifyListeners();
    }

    public static void setStatus(String s) {
        status = s == null ? "" : s;
        notifyListeners();
    }

    public static void setRunning(boolean v) {
        running = v;
        notifyListeners();
    }

    public static void addListener(Listener l) {
        if (l != null && !LISTENERS.contains(l)) LISTENERS.add(l);
    }

    public static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }

    public static void notifyListeners() {
        ScreenWake.sync(App.ctx(), running);
        MAIN.post(() -> {
            for (Listener l : LISTENERS) {
                try {
                    l.onStateChanged();
                } catch (Throwable ignored) {}
            }
        });
    }

    public static void clearLogs() {
        synchronized (LOGS) {
            LOGS.clear();
        }
        notifyListeners();
    }

    public static void log(String msg) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new Date());
        String line = time + "  " + msg;
        synchronized (LOGS) {
            LOGS.add(line);
            while (LOGS.size() > MAX_LOGS) LOGS.remove(0);
        }
        appendToFile(line);
        notifyListeners();
    }

    public static List<String> logsSnapshot() {
        synchronized (LOGS) {
            return new ArrayList<>(LOGS);
        }
    }

    public static String logsText() {
        List<String> list = logsSnapshot();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private static void appendToFile(String line) {
        try {
            if (App.ctx() == null) return;
            File dir = new File(App.ctx().getExternalFilesDir(null), "logs");
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, "autoread.log");
            if (f.length() > 256 * 1024) {
                File old = new File(dir, "autoread.old.log");
                if (old.exists()) old.delete();
                f.renameTo(old);
            }
            try (FileOutputStream fos = new FileOutputStream(f, true)) {
                fos.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }
}