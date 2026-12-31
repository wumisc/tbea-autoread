package io.github.wumisc.tbeaautoread;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.WindowManager;
import android.webkit.ValueCallback;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 运行在 TBe+ 进程内：
 * 1. 监听 App 发来的 PING/START/STOP 广播；
 * 2. hook Nebula UCWebView（以及 UC 导出 WebView）的 loadUrl 和构造器，页面加载后 evaluateJavascript 注入 AutoJs.SCRIPT；
 * 3. 轮询脚本状态，通过广播回传给 App，并把停止指令转发给脚本。
 *
 * 诊断日志采用“模块保留滚动历史、每次回报全量快照”的方式：即使 App 当时不在前台、
 * 或广播被合并导致某次日志丢失，下一次心跳/PING 也会补齐，App 侧按 seq 去重。
 */
final class ModuleController {
    private static final String TAG = "TBeAutoModule";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final String BOOT_ID = System.currentTimeMillis() + "-" + android.os.Process.myPid();

    private static final int MAX_LOG_HISTORY = 80;
    private static final java.util.ArrayDeque<String> LOG_HISTORY = new java.util.ArrayDeque<>();
    private static int logSeq = 0;

    private static Context appCtx;
    private static volatile Object currentWebView;
    private static volatile boolean scriptInstalled = false;
    private static volatile boolean runRequested = false;
    private static volatile boolean startSent = false;
    private static volatile String runToken = "";
    private static volatile String runId = "";
    private static volatile int cfgMaxArticles = 0;
    private static volatile int cfgMaxScrolls = 60;
    private static volatile int cfgScrollDelay = 700;
    private static volatile boolean cfgAccessibilityAssist = false;
    private static volatile long lastAssistWaitLogAt = 0L;

    private static volatile String lastPhase = "idle";
    private static volatile String lastStatus = "";
    private static volatile String lastCurrent = "";

    private static String lastLogToken = "";
    private static int lastLogSeq = 0;
    private static String lastStateKey = "";
    private static int lastRead = 0;
    private static int lastLiked = 0;
    private static int lastFailed = 0;

    private static String lastLoadedUrl = "";
    private static long lastLoadedAt = 0L;
    private static final StringBuilder HOOK_SUMMARY = new StringBuilder();

    private static boolean watchdogScheduled = false;
    private static boolean heartbeatScheduled = false;
    private static boolean urlWatchScheduled = false;
    private static boolean receiverRegistered = false;

    private static final List<WeakReference<Object>> TRACKED_WEBVIEWS = new ArrayList<>();

    private static volatile WeakReference<Activity> LAST_ACTIVITY = new WeakReference<>(null);
    private static volatile String lastNavActivity = "";
    private static volatile long navStartedAt = 0L;
    private static volatile long lastNewsClickAt = 0L;
    private static volatile long lastHomeRelaunchAt = 0L;
    private static volatile long lastViewDumpAt = 0L;
    private static volatile int homeRelaunchCount = 0;
    private static volatile boolean navScheduled = false;
    private static volatile long lastDeepLinkAt = 0L;
    private static volatile int deepLinkTries = 0;
    private static volatile long activityResumedAt = 0L;
    private static volatile String lastFocusedActivity = "";
    private static volatile long lastNavDiagAt = 0L;
    private static volatile int pageGeneration = 0;
    private static volatile PowerManager.WakeLock screenWakeLock;

    private ModuleController() {}

    static void install(final XC_LoadPackage.LoadPackageParam lp) {
        // TBe+ 是多进程应用（main、channel、gpu_process、normal_render_proc0…）。
        // 只在主进程注册广播接收器、Hook Activity/WebView，避免多个进程同时回心跳/状态把日志和状态搅乱。
        if (lp.processName != null && !ModuleProtocol.TARGET_PKG.equals(lp.processName)) {
            xlog("跳过子进程 " + lp.processName + "（模块只在主进程工作）");
            return;
        }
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
        try {
            XposedHelpers.findAndHookMethod("android.app.Activity", lp.classLoader, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!(param.thisObject instanceof Activity)) return;
                        Activity a = (Activity) param.thisObject;
                        if (!ModuleProtocol.TARGET_PKG.equals(a.getPackageName())) return;
                        onForegroundActivity(a, "onResume");
                    } catch (Throwable t) {
                        mlog("Activity.onResume handler failed: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            mlog("hook Activity.onResume 失败: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod("android.app.Activity", lp.classLoader, "onWindowFocusChanged",
                    boolean.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (!(param.thisObject instanceof Activity)) return;
                                boolean focus = param.args != null && param.args.length > 0
                                        && Boolean.TRUE.equals(param.args[0]);
                                if (!focus) return;
                                Activity a = (Activity) param.thisObject;
                                if (!ModuleProtocol.TARGET_PKG.equals(a.getPackageName())) return;
                                onForegroundActivity(a, "windowFocus");
                            } catch (Throwable t) {
                                mlog("Activity.onWindowFocusChanged handler failed: " + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            mlog("hook Activity.onWindowFocusChanged 失败: " + t);
        }
        hookWebView(lp, "com.alipay.mobile.nebulauc.impl.UCWebView");
        hookWebView(lp, "com.uc.webview.export.WebView");
        hookWebView(lp, "android.webkit.WebView");
        ensureUrlWatch();
        mlog("模块初始化完成");
    }

    /** TBe+ 有前台窗口（onResume 或真正拿到窗口焦点）时更新导航目标。 */
    private static void onForegroundActivity(Activity a, String source) {
        if (a == null) return;
        LAST_ACTIVITY = new WeakReference<>(a);
        activityResumedAt = System.currentTimeMillis();
        setKeepScreenOn(a, runRequested);
        String cn = a.getClass().getName();
        if (runRequested) {
            boolean focusChanged = "windowFocus".equals(source) && !cn.equals(lastFocusedActivity);
            if (focusChanged) lastFocusedActivity = cn;
            if (!cn.equals(lastNavActivity) || focusChanged) {
                mlog("当前 Activity: " + cn + "（" + source + "）");
                lastNavActivity = cn;
            }
            if (!hasUsableNewsWebView()) kickNavigation();
        } else {
            lastNavActivity = cn;
        }
    }

    private static boolean isNewsUrl(String url) {
        return url != null && url.startsWith("http") && url.contains("tbeanews.tbea.com");
    }

    private static String getWebViewUrl(Object wv) {
        if (wv == null) return "";
        try {
            Object u = XposedHelpers.callMethod(wv, "getUrl");
            return u instanceof String ? (String) u : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 只有真正在前台显示、且当前 URL 属于 TBe+ 新闻 H5 的 WebView 才能作为自动化目标。 */
    private static boolean isWebViewUsable(Object wv) {
        if (wv == null || !isNewsUrl(getWebViewUrl(wv))) return false;
        if (wv instanceof View) {
            View v = (View) wv;
            try {
                return v.isAttachedToWindow() && v.isShown()
                        && v.getWindowVisibility() == View.VISIBLE
                        && v.getWidth() > 0 && v.getHeight() > 0;
            } catch (Throwable ignored) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasUsableNewsWebView() {
        return isWebViewUsable(currentWebView);
    }

    /** 屏幕唤醒锁：不依赖 TBe+ 页面是否给窗口设置 FLAG_KEEP_SCREEN_ON。 */
    @SuppressWarnings("deprecation")
    private static void acquireScreenWakeLock(Context ctx) {
        if (ctx == null) return;
        try {
            if (screenWakeLock == null) {
                PowerManager pm = (PowerManager) ctx.getApplicationContext()
                        .getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                screenWakeLock = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                        | PowerManager.ACQUIRE_CAUSES_WAKEUP, "tbeaautoread:module-screen");
                screenWakeLock.setReferenceCounted(false);
            }
            if (!screenWakeLock.isHeld()) screenWakeLock.acquire();
        } catch (Throwable t) {
            mlog("获取屏幕唤醒锁失败: " + t);
        }
    }

    private static void releaseScreenWakeLock() {
        try {
            if (screenWakeLock != null && screenWakeLock.isHeld()) screenWakeLock.release();
        } catch (Throwable ignored) {}
    }

    /** 自动阅读期间给 TBe+ 当前前台窗口加 FLAG_KEEP_SCREEN_ON，停止/完成后清除。 */
    private static void setKeepScreenOn(Activity a, boolean on) {
        if (a == null || a.isFinishing() || a.isDestroyed()) return;
        try {
            if (a.getWindow() == null) return;
            if (on) {
                a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        } catch (Throwable t) {
            xlog("setKeepScreenOn failed: " + t);
        }
    }

    private static void setKeepScreenOnForLastActivity(boolean on) {
        WeakReference<Activity> ref = LAST_ACTIVITY;
        Activity a = ref != null ? ref.get() : null;
        setKeepScreenOn(a, on);
    }

    private static void ensureNavigation() {
        if (!runRequested || hasUsableNewsWebView()) return;
        if (navScheduled) return;
        navScheduled = true;
        MAIN.postDelayed(NAVIGATE, 650L);
    }

    /** 新 Activity 一恢复就尽快检查一次界面，不必等下一轮 900ms 轮询。 */
    private static void kickNavigation() {
        if (!runRequested || hasUsableNewsWebView()) return;
        MAIN.removeCallbacks(NAVIGATE);
        navScheduled = true;
        MAIN.postDelayed(NAVIGATE, 220L);
    }

    /** 模块自身完成“进入 TBe+ 首页 → 点「新闻」”，不再依赖系统无障碍服务。 */
    private static final Runnable NAVIGATE = new Runnable() {
        @Override
        public void run() {
            navScheduled = false;
            try {
                if (runRequested && !hasUsableNewsWebView()) tryOpenNews();
            } catch (Throwable t) {
                mlog("模块导航异常: " + t);
            }
            if (runRequested && !hasUsableNewsWebView()) {
                navScheduled = true;
                MAIN.postDelayed(this, 900L);
            }
        }
    };

    private static void navDiag(String msg) {
        long now = System.currentTimeMillis();
        if (now - lastNavDiagAt < 3500L) return;
        lastNavDiagAt = now;
        mlog("模块导航等待中：" + msg);
    }

    private static void tryOpenNews() {
        if (appCtx == null) { navDiag("appCtx=null"); return; }
        if (hasUsableNewsWebView()) return;
        WeakReference<Activity> ref = LAST_ACTIVITY;
        Activity a = ref != null ? ref.get() : null;
        if (a == null || a.isFinishing() || a.isDestroyed()) {
            navDiag("LAST_ACTIVITY=" + (a == null ? "null" : "finishing/destroyed"));
            return;
        }
        View decor = a.getWindow() != null ? a.getWindow().getDecorView() : null;
        if (decor == null) { navDiag("decor=null"); return; }

        long now = System.currentTimeMillis();
        if (navStartedAt == 0L) navStartedAt = now;
        int limitTop = a.getResources().getDisplayMetrics().heightPixels / 2;

        if (cfgAccessibilityAssist) {
            // 无障碍模式：首页「新闻」由系统无障碍服务点击，模块不要同时重复点；
            // 只有无障碍迟迟没进入新闻页时才走直达未读列表兜底。
            if (now - lastAssistWaitLogAt > 5000L) {
                lastAssistWaitLogAt = now;
                mlog("模块导航：无障碍模式等待无障碍服务点击「新闻」并加载 H5…");
            }
            long resumedFor = activityResumedAt > 0 ? now - activityResumedAt : 0L;
            if (resumedFor > 5000L && now - lastDeepLinkAt > 6500L && deepLinkTries < 4) {
                lastDeepLinkAt = now;
                deepLinkTries++;
                try {
                    String targetUrl = "https://tbeanews.tbea.com/pc/list?unread=1";
                    String d = "dingtalk://dingtalkclient/page/link?url="
                            + URLEncoder.encode(targetUrl, "UTF-8") + "&webview_windows_show=true";
                    Intent di = new Intent(Intent.ACTION_VIEW, Uri.parse(d));
                    di.setClassName(ModuleProtocol.TARGET_PKG, "com.alibaba.android.rimet.biz.BokuiActivity");
                    di.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    appCtx.startActivity(di);
                    mlog("模块导航：无障碍未进入新闻页，尝试用 TBe+ 内置页面直接打开未读列表（第 " + deepLinkTries + " 次）");
                } catch (Throwable t) {
                    mlog("模块导航：直接打开未读链接失败 " + t);
                }
            }
            return;
        }

        View[] found = new View[1];
        findNewsView(decor, limitTop, new int[]{Integer.MAX_VALUE}, found);
        View news = found[0];
        if (news != null) {
            if (now - lastNewsClickAt < 4000L) return;
            lastNewsClickAt = now;
            String how = clickNewsView(news);
            mlog("模块导航：点击首页「新闻」入口（" + how + "） class=" + a.getClass().getSimpleName());
            return;
        }

        String cls = a.getClass().getName();
        boolean homeish = cls.contains("HomeActivity") || cls.contains("LaunchHome");
        if (!homeish && now - navStartedAt > 3000L
                && now - lastHomeRelaunchAt > 5500L && homeRelaunchCount < 5) {
            lastHomeRelaunchAt = now;
            homeRelaunchCount++;
            mlog("模块导航：当前在 " + a.getClass().getSimpleName() + "，拉起 TBe+ 首页");
            try {
                Intent li = appCtx.getPackageManager().getLaunchIntentForPackage(ModuleProtocol.TARGET_PKG);
                if (li != null) {
                    li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    appCtx.startActivity(li);
                }
            } catch (Throwable t) {
                mlog("模块导航：拉起首页失败 " + t);
            }
            return;
        }

        // 兜底：直接通过 TBe+ 自己的 dingtalk://dingtalkclient/page/link 打开未读列表 H5，
        // 不依赖首页控件结构（首页可能改版或「新闻」在 WebView/RN 里）。
        // 必须等当前 Activity 真正恢复并完成布局一小段时间，否则冷启动时首页还没来得及
        // 画出「新闻」入口就直接跳到兜底，用户会看到点击首页「新闻」这一步从未执行。
        long resumedFor = activityResumedAt > 0 ? now - activityResumedAt : 0L;
        if (resumedFor > 1500L && now - lastDeepLinkAt > 6500L && deepLinkTries < 4) {
            lastDeepLinkAt = now;
            deepLinkTries++;
            try {
                String targetUrl = "https://tbeanews.tbea.com/pc/list?unread=1";
                String d = "dingtalk://dingtalkclient/page/link?url="
                        + URLEncoder.encode(targetUrl, "UTF-8") + "&webview_windows_show=true";
                Intent di = new Intent(Intent.ACTION_VIEW, Uri.parse(d));
                di.setClassName(ModuleProtocol.TARGET_PKG, "com.alibaba.android.rimet.biz.BokuiActivity");
                di.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                appCtx.startActivity(di);
                mlog("模块导航：未找到首页入口，尝试用 TBe+ 内置页面直接打开未读列表（第 " + deepLinkTries + " 次）");
            } catch (Throwable t) {
                mlog("模块导航：直接打开未读链接失败 " + t);
            }
            return;
        }

        if (now - lastViewDumpAt > 6000L) {
            lastViewDumpAt = now;
            mlog("模块导航：未找到「新闻」入口，当前 Activity=" + a.getClass().getSimpleName()
                    + " 可见文本=[" + collectVisibleTexts(decor, limitTop) + "]");
        }
    }

    private static void findNewsView(View node, int limitTop, int[] bestTop, View[] result) {
        if (node == null || node.getVisibility() != View.VISIBLE) return;
        String text = "";
        if (node instanceof TextView) {
            try { text = String.valueOf(((TextView) node).getText()).trim(); } catch (Throwable ignored) {}
        }
        CharSequence cd = node.getContentDescription();
        String desc = cd == null ? "" : String.valueOf(cd).trim();
        boolean match = "新闻".equals(text) || "新闻".equals(desc);
        if (match && node.isShown() && node.getWidth() > 0 && node.getHeight() > 0) {
            int[] loc = new int[2];
            node.getLocationOnScreen(loc);
            if (loc[1] >= 0 && loc[1] <= limitTop && loc[1] < bestTop[0]) {
                bestTop[0] = loc[1];
                result[0] = node;
            }
        }
        if (node instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) node;
            for (int i = 0; i < g.getChildCount(); i++) {
                findNewsView(g.getChildAt(i), limitTop, bestTop, result);
            }
        }
    }

    private static String clickNewsView(View news) {
        View cur = news;
        for (int i = 0; i < 8 && cur != null; i++) {
            if (cur.isClickable() && cur.isEnabled()) {
                try {
                    if (cur.performClick()) return "performClick↑" + i;
                } catch (Throwable ignored) {}
            }
            ViewParent p = cur.getParent();
            cur = p instanceof View ? (View) p : null;
        }
        try {
            int[] loc = new int[2];
            news.getLocationInWindow(loc);
            float x = loc[0] + news.getWidth() / 2f;
            float y = loc[1] + news.getHeight() / 2f;
            View decor = news.getRootView();
            long down = SystemClock.uptimeMillis();
            MotionEvent d = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0);
            MotionEvent u = MotionEvent.obtain(down, down + 40, MotionEvent.ACTION_UP, x, y, 0);
            boolean h1 = decor.dispatchTouchEvent(d);
            boolean h2 = decor.dispatchTouchEvent(u);
            d.recycle();
            u.recycle();
            return (h1 || h2) ? "touch" : "none";
        } catch (Throwable t) {
            return "fail:" + t;
        }
    }

    private static String collectVisibleTexts(View node, int limitTop) {
        StringBuilder sb = new StringBuilder();
        collectTexts(node, limitTop, sb);
        return sb.toString();
    }

    private static void collectTexts(View node, int limitTop, StringBuilder sb) {
        if (node == null || node.getVisibility() != View.VISIBLE) return;
        if (node instanceof TextView) {
            String t = "";
            try { t = String.valueOf(((TextView) node).getText()).trim(); } catch (Throwable ignored) {}
            CharSequence cdesc = node.getContentDescription();
            if (t.length() == 0 && cdesc != null) t = String.valueOf(cdesc).trim();
            if (t.length() > 0 && t.length() <= 20 && node.isShown()) {
                int[] loc = new int[2];
                node.getLocationOnScreen(loc);
                if (loc[1] >= 0 && loc[1] <= limitTop) {
                    if (sb.indexOf(t) < 0) {
                        if (sb.length() > 0) sb.append(", ");
                        sb.append(t);
                    }
                }
            }
        }
        if (node instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) node;
            for (int i = 0; i < g.getChildCount() && sb.length() < 400; i++) {
                collectTexts(g.getChildAt(i), limitTop, sb);
            }
        }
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
            mlog("未找到类 " + className + " 或 loadUrl hook 失败");
        }
        int ctors = 0;
        try {
            for (Constructor<?> ctor : clazz.getDeclaredConstructors()) {
                try {
                    XposedBridge.hookMethod(ctor, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            trackWebView(param.thisObject);
                        }
                    });
                    ctors++;
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        String line = className + " loadUrl=" + hooked + " 构造器=" + ctors;
        synchronized (HOOK_SUMMARY) {
            if (HOOK_SUMMARY.length() > 0) HOOK_SUMMARY.append("; ");
            HOOK_SUMMARY.append(line);
        }
        mlog("类 " + className + " 已 hook " + hooked + " 个 loadUrl，跟踪 " + ctors + " 个构造器");
    }

    private static void trackWebView(Object wv) {
        if (wv == null) return;
        synchronized (TRACKED_WEBVIEWS) {
            for (int i = TRACKED_WEBVIEWS.size() - 1; i >= 0; i--) {
                Object w = TRACKED_WEBVIEWS.get(i).get();
                if (w == null) TRACKED_WEBVIEWS.remove(i);
                else if (w == wv) return;
            }
            TRACKED_WEBVIEWS.add(new WeakReference<>(wv));
            while (TRACKED_WEBVIEWS.size() > 12) TRACKED_WEBVIEWS.remove(0);
        }
    }

    private static void ensureUrlWatch() {
        if (urlWatchScheduled) return;
        urlWatchScheduled = true;
        MAIN.postDelayed(URL_WATCH, 1500L);
    }

    /** 兜底：有些 H5 不是通过 loadUrl(String) 打开（或打开时 hook 尚未就绪），轮询已构造的 WebView 当前 URL。 */
    private static final Runnable URL_WATCH = new Runnable() {
        @Override
        public void run() {
            urlWatchScheduled = false;
            try {
                Object active = currentWebView;
                String activeUrl = getWebViewUrl(active);
                if (isWebViewUsable(active)) {
                    // 当前目标仍在前台：只跟随它的 URL 变化（列表 -> 文章 -> 返回），
                    // 不再被后台保活/缓存里的另一个新闻 WebView 抢走。
                    if (!activeUrl.equals(lastLoadedUrl)) {
                        onNewsPageLoaded(active, activeUrl);
                    }
                } else {
                    List<WeakReference<Object>> snap;
                    synchronized (TRACKED_WEBVIEWS) {
                        snap = new ArrayList<>(TRACKED_WEBVIEWS);
                    }
                    Object candidate = null;
                    String candidateUrl = "";
                    for (int i = snap.size() - 1; i >= 0; i--) {
                        Object w = snap.get(i).get();
                        if (!isWebViewUsable(w)) continue;
                        candidate = w;
                        candidateUrl = getWebViewUrl(w);
                        break;
                    }
                    if (candidate != null && (candidate != currentWebView || !candidateUrl.equals(lastLoadedUrl))) {
                        mlog("URL 轮询发现前台新闻 WebView: " + trim(candidateUrl, 100));
                        onNewsPageLoaded(candidate, candidateUrl);
                    }
                }
            } catch (Throwable t) {
                xlog("URL_WATCH failed: " + t);
            } finally {
                urlWatchScheduled = true;
                MAIN.postDelayed(this, 1500L);
            }
        }
    };

    private static void onNewsPageLoaded(Object wv, String url) {
        if (wv == null || !isNewsUrl(url) || !isWebViewUsable(wv)) return;
        long now = System.currentTimeMillis();
        if (wv == currentWebView && url.equals(lastLoadedUrl)) return;
        lastLoadedUrl = url;
        lastLoadedAt = now;
        mlog("命中新闻页: " + trim(url, 120));
        if (appCtx == null) {
            try {
                Class<?> helper = Class.forName("de.robv.android.xposed.AndroidAppHelper");
                Object app = helper.getMethod("currentApplication").invoke(null);
                if (app instanceof Context) initContext((Context) app);
            } catch (Throwable ignored) {}
        }
        trackWebView(wv);
        currentWebView = wv;
        scriptInstalled = false;
        startSent = false;
        lastStateKey = "";
        final int gen = ++pageGeneration;
        final Object target = wv;
        long[] delays = {500L, 1400L, 2800L};
        for (long d : delays) {
            MAIN.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (pageGeneration == gen && currentWebView == target
                            && isWebViewUsable(target) && !scriptInstalled) {
                        injectScript(target);
                    }
                }
            }, d);
        }
        if (runRequested) ensureWatchdog();
    }

    private static void initContext(Context ctx) {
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
            sendAlive(appCtx);
            ensureHeartbeat();
        } catch (Throwable t) {
            mlog("注册广播接收器失败: " + t);
        }
    }

    private static void ensureHeartbeat() {
        if (heartbeatScheduled) return;
        heartbeatScheduled = true;
        MAIN.postDelayed(HEARTBEAT, 2000L);
    }

    /** 每 2 秒一次存活心跳；顺带把模块日志历史带给 App，App 按 seq 去重。 */
    private static final Runnable HEARTBEAT = new Runnable() {
        @Override
        public void run() {
            heartbeatScheduled = false;
            try {
                if (receiverRegistered && appCtx != null) sendAlive(appCtx);
            } catch (Throwable ignored) {}
            heartbeatScheduled = true;
            MAIN.postDelayed(this, 2000L);
        }
    };

    private static void handleCommand(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        if (ModuleProtocol.ACTION_PING.equals(action)) {
            mlog("收到 PING（模块存活）");
            sendAlive(context);
            return;
        }
        if (ModuleProtocol.ACTION_START.equals(action)) {
            String incomingId = intent.getStringExtra(ModuleProtocol.EXTRA_RUN_ID);
            if (incomingId == null || incomingId.length() == 0) incomingId = String.valueOf(System.currentTimeMillis());
            if (runRequested && incomingId.equals(runId)) {
                // 重发同一条开始指令（App 没收到 ACK 时的重试）：幂等，只回状态，不重开脚本
                mlog("收到重复 START runId=" + runId + "，回状态");
                sendAlive(context);
                sendState(context, lastPhase, lastStatus, lastRead, lastLiked, lastFailed, lastCurrent, "");
                return;
            }
            runId = incomingId;
            runToken = incomingId;
            cfgMaxArticles = intent.getIntExtra(ModuleProtocol.EXTRA_MAX_ARTICLES, 0);
            cfgMaxScrolls = intent.getIntExtra(ModuleProtocol.EXTRA_MAX_SCROLLS, 60);
            cfgScrollDelay = intent.getIntExtra(ModuleProtocol.EXTRA_SCROLL_DELAY, 700);
            cfgAccessibilityAssist = intent.getBooleanExtra(ModuleProtocol.EXTRA_ACCESSIBILITY_ASSIST, false);
            runRequested = true;
            startSent = false;
            acquireScreenWakeLock(context);
            // 每次开始都强制重新导航：上一轮留下的 currentWebView 可能只是后台缓存的旧页面，
            // 继续沿用它会让「点击首页新闻」整步被跳过。旧脚本先停掉，再从 TBe+ 当前页重新进入。
            Object staleWv = currentWebView;
            if (staleWv != null) {
                evaluate(staleWv, "window.__tbeaAutoRead && window.__tbeaAutoRead.stop();", null);
            }
            currentWebView = null;
            scriptInstalled = false;
            lastLoadedUrl = "";
            pageGeneration++;
            navScheduled = false;
            MAIN.removeCallbacks(NAVIGATE);
            activityResumedAt = System.currentTimeMillis();
            lastLogToken = runToken;
            lastLogSeq = 0;
            lastStateKey = "";
            lastRead = 0;
            lastLiked = 0;
            lastFailed = 0;
            lastCurrent = "";
            lastPhase = "running";
            lastStatus = "已连接模块，等待进入 TBe+「新闻」页面…";
            navStartedAt = System.currentTimeMillis();
            lastNewsClickAt = 0L;
            lastHomeRelaunchAt = 0L;
            lastViewDumpAt = 0L;
            homeRelaunchCount = 0;
            lastDeepLinkAt = 0L;
            deepLinkTries = 0;
            lastNavActivity = "";
            lastFocusedActivity = "";
            lastNavDiagAt = 0L;
            lastAssistWaitLogAt = 0L;
            String summary;
            synchronized (HOOK_SUMMARY) { summary = HOOK_SUMMARY.toString(); }
            mlog("收到 START runId=" + runId + " cfg=" + cfgMaxArticles + "/" + cfgMaxScrolls + "/" + cfgScrollDelay
                    + " 旧WebView=" + (staleWv != null) + " 无障碍协助=" + cfgAccessibilityAssist + " 已清理并重新导航");
            mlog("已开启保持亮屏（屏幕唤醒锁 + 前台窗口常亮，自动阅读结束后自动恢复）");
            mlog("hook状态: " + summary);
            Activity cur = LAST_ACTIVITY.get();
            mlog("当前 Activity: " + (cur == null ? "无（等待 TBe+ 回到前台）" : cur.getClass().getName()));
            sendAlive(context);
            sendSimpleState(context, "running", "已连接模块，等待进入 TBe+「新闻」页面…", 0, 0, 0, "");
            ensureWatchdog();
            ensureNavigation();
            return;
        }
        if (ModuleProtocol.ACTION_STOP.equals(action)) {
            mlog("收到 STOP token=" + runToken);
            runRequested = false;
            startSent = false;
            releaseScreenWakeLock();
            setKeepScreenOnForLastActivity(false);
            Object wv = currentWebView;
            if (wv != null) {
                evaluate(wv, "window.__tbeaAutoRead && window.__tbeaAutoRead.stop();", null);
            }
            sendState(context, "stopped",
                    "已停止：已读 " + lastRead + " 篇，点赞 " + lastLiked + " 篇", lastRead, lastLiked, lastFailed, "", "");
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
            if (wv != null && isWebViewUsable(wv)) {
                if (!scriptInstalled) {
                    injectScript(wv);
                } else {
                    if (!startSent) callStart(wv);
                    else pollState(wv);
                }
            } else if (!hasUsableNewsWebView()) {
                if (!navScheduled) ensureNavigation();
            }
            watchdogScheduled = true;
            MAIN.postDelayed(this, 780L);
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
                    sendAlive(appCtx);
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
            lastCurrent = current;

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
                if (newLogs.length() > 0) {
                    // 把脚本日志并入模块日志，随历史快照回传，避免单次广播丢失
                    mlog("脚本: " + trim(newLogs.toString().replace('\n', ' '), 140));
                }
            }
            if ("done".equals(phase) || "stopped".equals(phase) || "error".equals(phase)) {
                runRequested = false;
                startSent = false;
                releaseScreenWakeLock();
                setKeepScreenOnForLastActivity(false);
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

    private static String logSnapshot() {
        synchronized (LOG_HISTORY) {
            if (LOG_HISTORY.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (String line : LOG_HISTORY) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
            return sb.toString();
        }
    }

    private static void sendAlive(Context ctx) {
        if (ctx == null) return;
        try {
            Intent i = new Intent(ModuleProtocol.ACTION_STATUS);
            i.setPackage(ModuleProtocol.SELF_PKG);
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            i.putExtra(ModuleProtocol.EXTRA_ALIVE, true);
            i.putExtra(ModuleProtocol.EXTRA_MODULE_VERSION, ModuleProtocol.MODULE_VERSION);
            i.putExtra(ModuleProtocol.EXTRA_BOOT_ID, BOOT_ID);
            i.putExtra(ModuleProtocol.EXTRA_HAS_STATE, false);
            i.putExtra(ModuleProtocol.EXTRA_LOG_HISTORY, logSnapshot());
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
        lastPhase = phase;
        lastStatus = status;
        lastCurrent = current;
        try {
            Intent i = new Intent(ModuleProtocol.ACTION_STATUS);
            i.setPackage(ModuleProtocol.SELF_PKG);
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            i.putExtra(ModuleProtocol.EXTRA_ALIVE, true);
            i.putExtra(ModuleProtocol.EXTRA_MODULE_VERSION, ModuleProtocol.MODULE_VERSION);
            i.putExtra(ModuleProtocol.EXTRA_BOOT_ID, BOOT_ID);
            i.putExtra(ModuleProtocol.EXTRA_RUN_ID, runId);
            i.putExtra(ModuleProtocol.EXTRA_HAS_STATE, true);
            i.putExtra(ModuleProtocol.EXTRA_PHASE, phase);
            i.putExtra(ModuleProtocol.EXTRA_STATUS, status);
            i.putExtra(ModuleProtocol.EXTRA_READ, read);
            i.putExtra(ModuleProtocol.EXTRA_LIKED, liked);
            i.putExtra(ModuleProtocol.EXTRA_FAILED, failed);
            i.putExtra(ModuleProtocol.EXTRA_CURRENT, current);
            i.putExtra(ModuleProtocol.EXTRA_LOG_HISTORY, logSnapshot());
            if (newLogs != null && newLogs.length() > 0) i.putExtra(ModuleProtocol.EXTRA_NEW_LOGS, newLogs);
            ctx.sendBroadcast(i);
        } catch (Throwable t) {
            xlog("sendState failed: " + t);
        }
    }

    private static long lastEmptyPollLogAt = 0L;

    private static void mlog(String s) {
        xlog(s);
        synchronized (LOG_HISTORY) {
            logSeq++;
            LOG_HISTORY.addLast(logSeq + "|" + s);
            while (LOG_HISTORY.size() > MAX_LOG_HISTORY) LOG_HISTORY.removeFirst();
        }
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