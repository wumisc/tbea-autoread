package io.github.wumisc.tbeaautoread;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.webkit.ValueCallback;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 运行在 TBe+ 进程内：
 * 1. 监听 App 发来的 PING/START/STOP 广播；
 * 2. hook Nebula UCWebView（以及 UC 导出 WebView）的 loadUrl，页面加载后 evaluateJavascript 注入 AutoJs.SCRIPT；
 * 3. 轮询脚本状态，通过广播回传给 App，并把停止指令转发给脚本。
 */
final class ModuleController {
    private static final String TAG = "TBeAutoModule";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final java.util.ArrayDeque<String> PENDING_LOGS = new java.util.ArrayDeque<>();

    private static Context appCtx;
    private static volatile Object currentWebView;
    private static volatile boolean scriptInstalled = false;
    private static volatile boolean runRequested = false;
    private static volatile boolean startSent = false;
    private static volatile String runToken = "";
    private static volatile int cfgMaxArticles = 0;
    private static volatile int cfgMaxScrolls = 60;
    private static volatile int cfgScrollDelay = 700;

    private static String lastLogToken = "";
    private static int lastLogSeq = 0;
    private static String lastStateKey = "";
    private static int lastRead = 0;
    private static int lastLiked = 0;
    private static int lastFailed = 0;

    private static boolean watchdogScheduled = false;
    private static boolean receiverRegistered = false;

    private ModuleController() {}

    static void install(final XC_LoadPackage.LoadPackageParam lp) {
        mlog("模块加载 package=" + lp.packageName + " process=" + lp.processName);
        try {
            XposedHelpers.findAndHookMethod("android.app.Application", lp.classLoader, "attach", Context.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Context ctx = (Context) param.args[0];
                                if (ctx != null) initContext(ctx);
                            } catch (Throwable t) {
                                xlog("initContext failed: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            xlog("hook Application.attach failed: " + t);
        }
        hookWebView(lp, "com.alipay.mobile.nebulauc.impl.UCWebView");
        hookWebView(lp, "com.uc.webview.export.WebView");
        hookWebView(lp, "android.webkit.WebView");
        mlog("模块初始化完成");
    }

    private static void hookWebView(final XC_LoadPackage.LoadPackageParam lp, final String className) {
        Class<?> clazz;
        try {
            clazz = XposedHelpers.findClass(className, lp.classLoader);
        } catch (Throwable t) {
            mlog("未找到类 " + className);
            return;
        }
        int hooked = 0;
        try {
            java.util.HashSet<Method> seen = new java.util.HashSet<>();
            java.util.ArrayList<Method> all = new java.util.ArrayList<>();
            for (Method m : clazz.getDeclaredMethods()) all.add(m);
            for (Method m : clazz.getMethods()) all.add(m);
            for (Method m : all) {
                if (!"loadUrl".equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length < 1 || ps[0] != String.class) continue;
                if (!seen.add(m)) continue;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            String url = param.args != null && param.args.length > 0 && param.args[0] != null
                                    ? String.valueOf(param.args[0]) : "";
                            if (url.startsWith("http")
                                    && (url.contains("tbea") || url.contains("news") || url.contains("comment") || url.contains("article"))) {
                                mlog("loadUrl: " + trim(url, 140));
                            }
                            if (url.startsWith("http") && url.contains("tbeanews.tbea.com")) {
                                onNewsPageLoaded(param.thisObject, url);
                            }
                        } catch (Throwable t) {
                            xlog("loadUrl after failed: " + t);
                        }
                    }
                });
                hooked++;
            }
        } catch (Throwable t) {
            mlog("未找到类 " + className + " 或 hook 失败");
        }
        mlog("类 " + className + " 已 hook " + hooked + " 个 loadUrl 方法");
    }

    private static void onNewsPageLoaded(Object wv, String url) {
        mlog("命中新闻页 loadUrl: " + trim(url, 120));
        if (appCtx == null) {
            try {
                Class<?> helper = Class.forName("de.robv.android.xposed.AndroidAppHelper");
                Object app = helper.getMethod("currentApplication").invoke(null);
                if (app instanceof Context) initContext((Context) app);
            } catch (Throwable ignored) {}
        }
        currentWebView = wv;
        scriptInstalled = false;
        startSent = false;
        lastLogToken = "";
        lastLogSeq = 0;
        lastStateKey = "";
        final Object target = wv;
        long[] delays = {650L, 1900L, 3800L, 6500L};
        for (long d : delays) {
            MAIN.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (currentWebView == target && !scriptInstalled) injectScript(target);
                }
            }, d);
        }
        if (runRequested) ensureWatchdog();
    }

    private static void initContext(Context ctx) {
        if (appCtx != null) return;
        appCtx = ctx.getApplicationContext();
        if (receiverRegistered) return;
        IntentFilter f = new IntentFilter();
        f.addAction(ModuleProtocol.ACTION_PING);
        f.addAction(ModuleProtocol.ACTION_START);
        f.addAction(ModuleProtocol.ACTION_STOP);
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                try {
                    handleCommand(context, intent);
                } catch (Throwable t) {
                    xlog("command failed: " + t);
                }
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, f, Context.RECEIVER_EXPORTED);
            } else {
                ctx.registerReceiver(receiver, f);
            }
            receiverRegistered = true;
            mlog("广播接收器已注册 pid=" + android.os.Process.myPid());
            sendAlive(appCtx, "boot");
            flushLogs(appCtx);
        } catch (Throwable t) {
            mlog("注册广播接收器失败: " + t);
        }
    }

    private static void handleCommand(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        if (ModuleProtocol.ACTION_PING.equals(action)) {
            mlog("收到 PING（模块存活）");
            sendAlive(context, "pong");
            return;
        }
        if (ModuleProtocol.ACTION_START.equals(action)) {
            cfgMaxArticles = intent.getIntExtra(ModuleProtocol.EXTRA_MAX_ARTICLES, 0);
            cfgMaxScrolls = intent.getIntExtra(ModuleProtocol.EXTRA_MAX_SCROLLS, 60);
            cfgScrollDelay = intent.getIntExtra(ModuleProtocol.EXTRA_SCROLL_DELAY, 700);
            runToken = String.valueOf(System.currentTimeMillis());
            runRequested = true;
            startSent = false;
            lastLogToken = runToken;
            lastLogSeq = 0;
            lastStateKey = "";
            lastRead = 0;
            lastLiked = 0;
            lastFailed = 0;
            mlog("收到 START token=" + runToken + " cfg=" + cfgMaxArticles + "/" + cfgMaxScrolls + "/" + cfgScrollDelay
                    + " 当前WebView=" + (currentWebView != null) + " 脚本已装=" + scriptInstalled);
            sendAlive(context, "start");
            sendSimpleState(context, "running", "已连接模块，等待进入 TBe+「新闻」页面…", 0, 0, 0, "");
            Object wv = currentWebView;
            if (wv != null) {
                if (scriptInstalled) callStart(wv);
                else injectScript(wv);
            }
            ensureWatchdog();
            return;
        }
        if (ModuleProtocol.ACTION_STOP.equals(action)) {
            mlog("收到 STOP token=" + runToken);
            runRequested = false;
            startSent = false;
            Object wv = currentWebView;
            if (wv != null) {
                evaluate(wv, "window.__tbeaAutoRead && window.__tbeaAutoRead.stop();", null);
            }
            sendSimpleState(context, "stopped",
                    "已停止：已读 " + lastRead + " 篇，点赞 " + lastLiked + " 篇", lastRead, lastLiked, lastFailed, "");
            return;
        }
    }

    private static void ensureWatchdog() {
        if (watchdogScheduled) return;
        watchdogScheduled = true;
        MAIN.postDelayed(WATCHDOG, 700L);
    }

    private static final Runnable WATCHDOG = new Runnable() {
        @Override
        public void run() {
            watchdogScheduled = false;
            if (!runRequested) return;
            Object wv = currentWebView;
            if (wv != null) {
                if (!scriptInstalled) {
                    injectScript(wv);
                } else {
                    if (!startSent) callStart(wv);
                    else pollState(wv);
                }
            }
            watchdogScheduled = true;
            MAIN.postDelayed(this, 750L);
        }
    };

    private static void injectScript(final Object wv) {
        if (wv == null || wv != currentWebView) return;
        final ValueCallback<String> cb = new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                String v = String.valueOf(value);
                if (v.contains("installed")) {
                    if (wv != currentWebView) return;
                    if (!scriptInstalled) mlog("脚本注入成功");
                    scriptInstalled = true;
                    sendAlive(appCtx, "installed");
                    if (runRequested && !startSent) callStart(wv);
                    ensureWatchdog();
                } else {
                    mlog("脚本注入返回: " + trim(v, 80));
                }
            }
        };
        evaluate(wv, AutoJs.SCRIPT, cb);
    }

    private static void callStart(final Object wv) {
        if (wv == null || wv != currentWebView) return;
        startSent = true;
        String js = "window.__tbeaAutoRead && window.__tbeaAutoRead.start('" + runToken + "', {"
                + "maxArticles:" + cfgMaxArticles + ","
                + "maxScrolls:" + cfgMaxScrolls + ","
                + "scrollDelay:" + cfgScrollDelay + "});";
        evaluate(wv, js, new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                mlog("start 调用返回: " + trim(String.valueOf(value), 80));
            }
        });
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (runRequested && currentWebView == wv) pollState(wv);
            }
        }, 250L);
    }

    private static void pollState(final Object wv) {
        if (wv == null || wv != currentWebView) return;
        evaluate(wv, "window.__tbeaAutoRead ? window.__tbeaAutoRead.getStateJson() : ''",
                new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        String v = decodeJsString(value);
                        if (v == null || v.length() == 0) {
                            // 页面刷新/重新加载后脚本对象会消失：重新注入
                            if (runRequested && wv == currentWebView) {
                                long now = System.currentTimeMillis();
                                if (now - lastEmptyPollLogAt > 4000) {
                                    lastEmptyPollLogAt = now;
                                    mlog("页面中未找到注入脚本，重新注入");
                                }
                                scriptInstalled = false;
                                startSent = false;
                                injectScript(wv);
                            }
                            return;
                        }
                        handleState(value, wv);
                    }
                });
    }

    private static void handleState(String rawValue, Object wv) {
        try {
            String raw = decodeJsString(rawValue);
            if (raw == null || raw.length() == 0 || "null".equals(raw)) return;
            JSONObject o = new JSONObject(raw);
            String token = o.optString("runToken", "");
            String phase = o.optString("phase", "idle");
            String status = o.optString("status", "");
            int read = o.optInt("read", 0);
            int liked = o.optInt("liked", 0);
            int failed = o.optInt("failed", 0);
            String current = o.optString("current", "");
            if ("idle".equals(phase)) {
                if (runRequested && startSent && wv == currentWebView) {
                    startSent = false;
                    callStart(wv);
                }
                return;
            }
            if (!token.equals(lastLogToken) || o.optInt("logSeq", 0) < lastLogSeq) {
                lastLogToken = token;
                lastLogSeq = 0;
            }
            lastRead = read;
            lastLiked = liked;
            lastFailed = failed;

            JSONArray logs = o.optJSONArray("logs");
            StringBuilder newLogs = new StringBuilder();
            int maxId = lastLogSeq;
            if (logs != null) {
                for (int i = 0; i < logs.length(); i++) {
                    JSONObject it = logs.optJSONObject(i);
                    if (it == null) continue;
                    int id = it.optInt("id", 0);
                    if (id > lastLogSeq) {
                        if (newLogs.length() > 0) newLogs.append('\n');
                        newLogs.append(it.optString("msg", ""));
                        if (id > maxId) maxId = id;
                    }
                }
            }
            lastLogSeq = maxId;

            String key = token + "|" + phase + "|" + status + "|" + read + "|" + liked + "|" + failed + "|" + current;
            boolean changed = !key.equals(lastStateKey) || newLogs.length() > 0;
            if (changed) {
                lastStateKey = key;
                sendState(appCtx, phase, status, read, liked, failed, current, newLogs.toString());
                mlog("状态: " + phase + " 已读=" + read + " 点赞=" + liked + " " + trim(status, 40));
            }
            if ("done".equals(phase) || "stopped".equals(phase) || "error".equals(phase)) {
                runRequested = false;
                startSent = false;
            }
        } catch (Throwable t) {
            xlog("handleState failed: " + t);
        }
    }

    private static String decodeJsString(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() == 0 || "null".equals(s) || "undefined".equals(s)) return "";
        try {
            Object o = new JSONTokener(s).nextValue();
            if (o instanceof String) return (String) o;
        } catch (Throwable ignored) {}
        return s;
    }

    private static void evaluate(final Object wv, final String js, final ValueCallback<String> cb) {
        if (wv == null) return;
        final ValueCallback<String> callback = cb != null ? cb : new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {}
        };
        Runnable r = new Runnable() {
            @Override
            public void run() {
                try {
                    XposedHelpers.callMethod(wv, "evaluateJavascript", js, callback);
                } catch (Throwable t) {
                    mlog("evaluateJavascript 失败: " + t);
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else MAIN.post(r);
    }

    private static void sendAlive(Context ctx, String reason) {
        if (ctx == null) return;
        try {
            Intent i = new Intent(ModuleProtocol.ACTION_STATUS);
            i.setPackage(ModuleProtocol.SELF_PKG);
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            i.putExtra(ModuleProtocol.EXTRA_ALIVE, true);
            i.putExtra(ModuleProtocol.EXTRA_MODULE_VERSION, ModuleProtocol.MODULE_VERSION);
            i.putExtra(ModuleProtocol.EXTRA_HAS_STATE, false);
            ctx.sendBroadcast(i);
        } catch (Throwable t) {
            xlog("sendAlive failed: " + t);
        }
    }

    private static void sendSimpleState(Context ctx, String phase, String status, int read, int liked, int failed, String newLogs) {
        sendState(ctx, phase, status, read, liked, failed, "", newLogs);
    }

    private static void sendState(Context ctx, String phase, String status, int read, int liked, int failed, String current, String newLogs) {
        if (ctx == null) return;
        try {
            Intent i = new Intent(ModuleProtocol.ACTION_STATUS);
            i.setPackage(ModuleProtocol.SELF_PKG);
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            i.putExtra(ModuleProtocol.EXTRA_ALIVE, true);
            i.putExtra(ModuleProtocol.EXTRA_MODULE_VERSION, ModuleProtocol.MODULE_VERSION);
            i.putExtra(ModuleProtocol.EXTRA_HAS_STATE, true);
            i.putExtra(ModuleProtocol.EXTRA_PHASE, phase);
            i.putExtra(ModuleProtocol.EXTRA_STATUS, status);
            i.putExtra(ModuleProtocol.EXTRA_READ, read);
            i.putExtra(ModuleProtocol.EXTRA_LIKED, liked);
            i.putExtra(ModuleProtocol.EXTRA_FAILED, failed);
            i.putExtra(ModuleProtocol.EXTRA_CURRENT, current);
            if (newLogs != null && newLogs.length() > 0) i.putExtra(ModuleProtocol.EXTRA_NEW_LOGS, newLogs);
            ctx.sendBroadcast(i);
        } catch (Throwable t) {
            xlog("sendState failed: " + t);
        }
    }

    private static long lastEmptyPollLogAt = 0L;

    private static void mlog(String s) {
        xlog(s);
        synchronized (PENDING_LOGS) {
            PENDING_LOGS.addLast(s);
            while (PENDING_LOGS.size() > 80) PENDING_LOGS.removeFirst();
            if (appCtx != null) flushLogs(appCtx);
        }
    }

    private static void flushLogs(Context ctx) {
        if (ctx == null) return;
        String joined;
        synchronized (PENDING_LOGS) {
            if (PENDING_LOGS.isEmpty()) return;
            StringBuilder sb = new StringBuilder();
            while (!PENDING_LOGS.isEmpty()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(PENDING_LOGS.removeFirst());
            }
            joined = sb.toString();
        }
        try {
            Intent i = new Intent(ModuleProtocol.ACTION_STATUS);
            i.setPackage(ModuleProtocol.SELF_PKG);
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            i.putExtra(ModuleProtocol.EXTRA_ALIVE, true);
            i.putExtra(ModuleProtocol.EXTRA_MODULE_VERSION, ModuleProtocol.MODULE_VERSION);
            i.putExtra(ModuleProtocol.EXTRA_HAS_STATE, false);
            i.putExtra(ModuleProtocol.EXTRA_NEW_LOGS, joined);
            ctx.sendBroadcast(i);
        } catch (Throwable ignored) {}
    }

    private static String trim(String s, int max) {
        String t = s == null ? "" : s;
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    private static void xlog(String s) {
        try {
            XposedBridge.log(TAG + ": " + s);
        } catch (Throwable ignored) {}
    }
}