package io.github.wumisc.tbeaautoread;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 基于无障碍服务的自动化引擎。
 *
 * 针对 TBe+（com.alibaba.android.rimet.tbea）内的 H5 文章页面：
 * 1. 首页点「新闻」；2. 点「我的未读」；3. 逐篇打开文章；
 * 4. 反复上滑直到出现底栏「阅读量 / 点赞」；5. 点 aria-label=点赞 的按钮；
 * 6. 系统返回，继续下一篇，直到未读列表为空。
 */
public class AutoReadAccessibilityService extends AccessibilityService {
    public static final String TARGET_PKG = "com.alibaba.android.rimet.tbea";
    private static final String CHANNEL_ID = "autoread_status";
    private static final int NOTIFICATION_ID = 2101;
    private static final String ACTION_STOP = "io.github.wumisc.tbeaautoread.action.STOP";
    private static final String TAG = "tbeaautoread:AutoRead";

    private static volatile AutoReadAccessibilityService instance;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object runLock = new Object();
    private Thread worker;
    private volatile boolean stopRequested = false;
    private volatile boolean finalizing = false;
    private volatile boolean expectingArticle = false;
    private volatile boolean newsClickOnlyRunning = false;
    private volatile boolean newsClickOnceRunning = false;
    private PowerManager.WakeLock wakeLock;

    private final Set<String> processedTitles = new HashSet<>();
    private int screenW = 1080;
    private int screenH = 2400;
    private int density = 3;
    private int maxScrolls = 60;

    public static AutoReadAccessibilityService getInstance() {
        return instance;
    }

    public static void requestStart(Context context) {
        Prefs.setRunRequested(true);
        AutoReadAccessibilityService svc = instance;
        if (svc != null) {
            svc.beginRun();
        } else {
            RuntimeState.log("无障碍服务尚未连接，请确认已在系统设置里开启「TBe+ 自动阅读」");
        }
    }

    public static void requestStop(Context context, String reason) {
        Prefs.setRunRequested(false);
        AutoReadAccessibilityService svc = instance;
        if (svc != null) {
            svc.stopRun(reason);
        } else {
            RuntimeState.setRunning(false);
            RuntimeState.setStatus("已停止");
        }
    }

    /**
     * 无障碍模式：只负责在 TBe+ 原生首页点一次「新闻」。
     * 点开后由 LSPosed 注入脚本完成「我的未读」、翻页和点赞（H5 不向无障碍树暴露节点）。
     */
    public static void requestClickNewsOnce(Context context) {
        AutoReadAccessibilityService svc = instance;
        if (svc == null) {
            RuntimeState.log("无障碍：服务尚未连接，请在系统设置里开启「TBe+ 自动阅读」无障碍服务；本次交给模块自行导航");
            return;
        }
        svc.beginClickNewsOnce();
    }

    private void beginClickNewsOnce() {
        if (newsClickOnceRunning) return;
        newsClickOnceRunning = true;
        stopRequested = false;
        refreshMetrics();
        Thread t = new Thread(() -> {
            try {
                RuntimeState.log("无障碍：等待 TBe+ 首页出现「新闻」入口…");
                long deadline = SystemClock.uptimeMillis() + 20_000;
                boolean sawTarget = false;
                while (!stopRequested && SystemClock.uptimeMillis() < deadline) {
                    AccessibilityNodeInfo root = getRoot();
                    if (!isTarget(root)) {
                        sleepPlain(350);
                        continue;
                    }
                    sawTarget = true;
                    // 已经能看到新闻 H5 的「我的未读」时不再点首页入口
                    // （不能把 looksLikeArticleManagement 当判据：首页消息列表里也有「新闻资讯」）
                    if (findUnreadLink(root) != null) {
                        RuntimeState.log("无障碍：当前已在 TBe+ 新闻页内，无需再点「新闻」");
                        return;
                    }
                    NodeRef news = findNewsShortcut(root);
                    if (news != null) {
                        RuntimeState.log("无障碍：点击首页「新闻」入口 (" + news.rect.centerX() + ", " + news.rect.centerY() + ")");
                        boolean ok = clickWithAncestor(news);
                        if (!ok) {
                            tap(news.rect.centerX(), news.rect.centerY());
                        }
                        sleepPlain(1500);
                        AccessibilityNodeInfo after = getRoot();
                        // 如果还是首页并仍能看到「新闻」入口，坐标补点一次
                        if (isTarget(after) && findNewsShortcut(after) != null
                                && findUnreadLink(after) == null) {
                            RuntimeState.log("无障碍：点击后仍停在首页，改用坐标补点一次「新闻」");
                            tap(news.rect.centerX(), news.rect.centerY());
                            sleepPlain(1500);
                        }
                        RuntimeState.log("无障碍：已完成首页「新闻」点击，后续翻页/点赞交给 LSPosed 脚本");
                        return;
                    }
                    sleepPlain(400);
                }
                if (!sawTarget) RuntimeState.log("无障碍：等待 TBe+ 界面超时，未执行首页点击");
                else if (!stopRequested) RuntimeState.log("无障碍：20 秒内未在首页看到「新闻」入口，交给模块导航兜底");
            } catch (Throwable t2) {
                RuntimeState.log("无障碍：点击「新闻」异常：" + t2.getMessage());
            } finally {
                newsClickOnceRunning = false;
            }
        }, "tbea-a11y-click-news-once");
        t.start();
    }

    /**
     * 模块模式下只帮一个忙：把 TBe+ 从首页切到「新闻」页面。
     * 后续的「我的未读」、文章列表、滚动和点赞全部由注入的 JS 完成。
     */
    public static void requestClickNewsOnly(Context context) {
        AutoReadAccessibilityService svc = instance;
        if (svc == null) {
            RuntimeState.log("辅助：无障碍服务未连接，无法自动点「新闻」；请手动进入 TBe+ 新闻页");
            return;
        }
        svc.beginNewsClickOnly();
    }

    private void beginNewsClickOnly() {
        if (newsClickOnlyRunning) return;
        newsClickOnlyRunning = true;
        refreshMetrics();
        Thread t = new Thread(() -> {
            try {
                RuntimeState.log("辅助：准备进入 TBe+「新闻」页面");
                long deadline = SystemClock.uptimeMillis() + 15000;
                boolean targetSeen = false;
                while (SystemClock.uptimeMillis() < deadline) {
                    AccessibilityNodeInfo root = getRoot();
                    if (isTarget(root)) { targetSeen = true; break; }
                    sleepPlain(350);
                }
                if (!targetSeen) {
                    RuntimeState.log("辅助：等待 TBe+ 界面超时，请手动点「新闻」");
                    return;
                }
                for (int attempt = 0; attempt < 24; attempt++) {
                    AccessibilityNodeInfo root = getRoot();
                    if (!isTarget(root)) { sleepPlain(400); continue; }
                    NodeRef news = findNewsShortcut(root);
                    if (news != null) {
                        RuntimeState.log("辅助：点击首页「新闻」入口");
                        boolean ok = clickWithAncestor(news);
                        if (!ok) tap(news.rect.centerX(), news.rect.centerY());
                        sleepPlain(1500);
                        AccessibilityNodeInfo after = getRoot();
                        if (isTarget(after) && findNewsShortcut(after) != null
                                && !looksLikeArticleManagement(after)) {
                            RuntimeState.log("辅助：无障碍点击未跳转，改用坐标点击「新闻」");
                            tap(news.rect.centerX(), news.rect.centerY());
                            sleepPlain(1600);
                        }
                        AccessibilityNodeInfo cur = getRoot();
                        if (looksLikeArticleManagement(cur) || (cur != null && findUnreadLink(cur) != null)) {
                            RuntimeState.log("辅助：已打开新闻页");
                            return;
                        }
                        continue;
                    }
                    // 已在 TBe+「文章管理」H5 内（列表或文章页均可）：不要按返回键退栈，
                    // 注入脚本会在找不到列表页时自动跳到 /pc/list?unread=1。
                    if (looksLikeArticleManagement(root)) {
                        RuntimeState.log("辅助：已在 TBe+ 新闻页内，交给模块脚本接管");
                        return;
                    }
                    sleepPlain(500);
                }
                RuntimeState.log("辅助：未找到首页「新闻」入口，请手动回到 TBe+ 首页再进入新闻");
            } catch (Throwable t2) {
                RuntimeState.log("辅助：进入新闻页异常：" + t2.getMessage());
            } finally {
                newsClickOnlyRunning = false;
            }
        }, "tbea-click-news");
        t.start();
    }

    private void sleepPlain(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        RuntimeState.serviceConnected = true;
        refreshMetrics();
        ensureNotificationChannel();
        RuntimeState.log("无障碍服务已连接");
        RuntimeState.notifyListeners();
        if (Prefs.runRequested() && !RuntimeState.running) {
            // 服务被系统重建时自动续跑
            mainHandler.postDelayed(this::beginRun, 800);
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 轮询式状态机，不依赖具体事件内容
    }

    @Override
    public void onInterrupt() {
        stopRun("服务被系统中断");
    }

    @Override
    public void onDestroy() {
        stopRequested = true;
        if (instance == this) instance = null;
        RuntimeState.serviceConnected = false;
        releaseWakeLock();
        super.onDestroy();
    }

    private void refreshMetrics() {
        try {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            screenW = dm.widthPixels;
            screenH = dm.heightPixels;
            density = Math.max(1, dm.densityDpi / 160);
        } catch (Throwable ignored) {}
        if (screenW <= 0) screenW = 1080;
        if (screenH <= 0) screenH = 2400;
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    private void beginRun() {
        synchronized (runLock) {
            if (worker != null && worker.isAlive()) return;
            refreshMetrics();
            maxScrolls = Prefs.maxScrolls();
            processedTitles.clear();
            stopRequested = false;
            finalizing = false;
            RuntimeState.resetRunState();
            acquireWakeLock();
            showProgressNotification("正在启动…");
            worker = new Thread(this::runFlow, "tbea-auto-reader");
            worker.start();
        }
    }

    private void stopRun(String reason) {
        stopRequested = true;
        if (RuntimeState.running) {
            RuntimeState.setStatus("正在停止…");
            RuntimeState.log(reason == null ? "收到停止请求" : reason);
        } else {
            RuntimeState.setStatus("已停止");
        }
    }

    private void finishRun() {
        if (finalizing) return;
        finalizing = true;
        releaseWakeLock();
        Prefs.setRunRequested(false);
        RuntimeState.running = false;
        String summary;
        if (stopRequested) {
            summary = "已停止：已读 " + RuntimeState.readCount + " 篇，点赞 " + RuntimeState.likeCount + " 篇";
        } else {
            summary = "已完成：共读 " + RuntimeState.readCount + " 篇，点赞 " + RuntimeState.likeCount + " 篇"
                    + (RuntimeState.failedLikeCount > 0 ? "（" + RuntimeState.failedLikeCount + " 篇未确认）" : "");
        }
        RuntimeState.setStatus(summary);
        RuntimeState.log(summary);
        RuntimeState.setRunning(false);
        showDoneNotification(summary);
        synchronized (runLock) {
            worker = null;
        }
    }

    private boolean shouldStop() {
        return stopRequested || Thread.currentThread().isInterrupted();
    }

    private void sleep(long ms) {
        long end = SystemClock.uptimeMillis() + ms;
        while (!shouldStop()) {
            long left = end - SystemClock.uptimeMillis();
            if (left <= 0) break;
            try {
                Thread.sleep(Math.min(100, left));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stopRequested = true;
                break;
            }
        }
    }

    // ====================== 主流程 ======================

    private void runFlow() {
        try {
            RuntimeState.setStatus("等待 TBe+ 界面…");
            RuntimeState.log("开始自动阅读（目标：TBe+）");
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            if (km != null && km.isKeyguardLocked()) {
                RuntimeState.log("提示：手机正处于锁屏状态，请先解锁屏幕");
            }
            if (!waitForTarget(120_000)) {
                if (!shouldStop()) {
                    RuntimeState.log("等待 TBe+ 超时，请手动切到 TBe+ 首页后重新点击开始");
                }
                return;
            }
            if (!ensureUnreadListOpen()) {
                if (!shouldStop()) {
                    RuntimeState.log("未能进入「我的未读」。请确认 TBe+ 已登录，且首页顶部能看到「新闻」");
                }
                return;
            }
            RuntimeState.log("已进入「我的未读」列表");
            int emptyScrolls = 0;

            while (!shouldStop()) {
                int maxArticles = Prefs.maxArticles();
                if (maxArticles > 0 && RuntimeState.readCount >= maxArticles) {
                    RuntimeState.log("达到设定上限：" + maxArticles + " 篇");
                    break;
                }
                AccessibilityNodeInfo root = getRoot();
                if (root == null || !isTarget(root)) {
                    sleep(600);
                    continue;
                }
                if (isArticlePage(root)) {
                    RuntimeState.log("检测到文章页，先返回未读列表");
                    if (!backToUnreadList()) {
                        if (!ensureUnreadListOpen()) break;
                    }
                    continue;
                }
                if (findUnreadLink(root) == null && findNewsShortcut(root) == null
                        && !hasExactText(root, "消息通知") && !hasExactText(root, "组织架构")) {
                    RuntimeState.log("当前不在未读列表，返回上一层");
                    if (!backToUnreadList()) {
                        if (!ensureUnreadListOpen()) break;
                    }
                    continue;
                }

                NodeRef item = findNextUnreadArticle(root);
                if (item == null) {
                    if (isEndOfUnread(root)) {
                        RuntimeState.log("「我的未读」已没有未读文章");
                        break;
                    }
                    if (isListLoading(root)) {
                        sleep(700);
                        continue;
                    }
                    // 从文章页返回后列表会重新挂载/拉取，先等一小会儿再判定
                    sleep(900);
                    root = getRoot();
                    if (isTarget(root)) item = findNextUnreadArticle(root);
                }
                if (item == null) {
                    if (isEndOfUnread(root)) {
                        RuntimeState.log("「我的未读」已没有未读文章");
                        break;
                    }
                    if (emptyScrolls >= 2) {
                        RuntimeState.log("未读列表已滑到底，没有更多文章");
                        break;
                    }
                    RuntimeState.log("当前屏没有新的未读文章，上滑列表继续查找");
                    swipe(0.80f, 0.30f, 350);
                    sleep(Math.max(650, Prefs.opDelay()));
                    emptyScrolls++;
                    continue;
                }
                emptyScrolls = 0;

                String title = item.title;
                String key = TextRules.normalizeTitleForCompare(title);
                processedTitles.add(key);
                RuntimeState.currentTitle = title;
                RuntimeState.setStatus("正在打开：" + shorten(title));
                RuntimeState.log("打开文章：" + title);

                expectingArticle = true;
                boolean opened = openArticle(item);
                if (!opened) {
                    expectingArticle = false;
                    RuntimeState.log("该文章未能打开，已跳过");
                    continue;
                }
                if (shouldStop()) break;

                boolean loaded = waitForArticleLoaded();
                if (!loaded) {
                    RuntimeState.log("文章未正常加载，返回列表");
                    if (!backToUnreadList()) {
                        if (!ensureUnreadListOpen()) break;
                    }
                    continue;
                }

                boolean liked = readToBottomAndLike();
                if (shouldStop()) break;

                RuntimeState.readCount++;
                if (liked) RuntimeState.likeCount++;
                else RuntimeState.failedLikeCount++;
                RuntimeState.setStatus("已读 " + RuntimeState.readCount + " 篇"
                        + (liked ? " · 已点赞" : " · 点赞未确认"));
                updateNotification("已读 " + RuntimeState.readCount + " 篇 · " + (liked ? "已赞" : "点赞未确认"));
                RuntimeState.log("第 " + RuntimeState.readCount + " 篇完成：" + (liked ? "已读到底并点赞" : "已读到底，点赞未确认"));

                if (!backToUnreadList()) {
                    RuntimeState.log("返回未读列表失败，尝试重新定位");
                    if (!ensureUnreadListOpen()) {
                        RuntimeState.log("无法回到未读列表，停止运行");
                        break;
                    }
                }
                sleep(Math.max(250, Prefs.opDelay() / 2));
            }

            if (shouldStop()) {
                RuntimeState.log("已按用户要求停止");
            } else {
                RuntimeState.log("全部未读已处理完");
            }
        } catch (Throwable t) {
            RuntimeState.log("运行异常：" + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : " " + t.getMessage()));
        } finally {
            finishRun();
        }
    }

    private String shorten(String s) {
        if (s == null) return "";
        return s.length() <= 14 ? s : s.substring(0, 14) + "…";
    }

    // ====================== 页面定位 ======================

    private AccessibilityNodeInfo getRoot() {
        try {
            return getRootInActiveWindow();
        } catch (Throwable t) {
            return null;
        }
    }

    private boolean isTarget(AccessibilityNodeInfo root) {
        try {
            return root != null && TARGET_PKG.equals(String.valueOf(root.getPackageName()));
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean waitForTarget(long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        long lastLog = 0;
        while (!shouldStop() && SystemClock.uptimeMillis() < deadline) {
            AccessibilityNodeInfo root = getRoot();
            if (isTarget(root)) return true;
            long now = SystemClock.uptimeMillis();
            if (now - lastLog > 6000) {
                RuntimeState.setStatus("等待 TBe+ 界面…（请确保已切到 TBe+）");
                lastLog = now;
            }
            sleep(300);
        }
        return false;
    }

    private boolean waitForUnreadList(long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (!shouldStop() && SystemClock.uptimeMillis() < deadline) {
            AccessibilityNodeInfo root = getRoot();
            if (isTarget(root) && isUnreadListPage(root)) {
                expectingArticle = false;
                return true;
            }
            sleep(350);
        }
        return false;
    }

    private boolean waitForAnyText(String text, long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (!shouldStop() && SystemClock.uptimeMillis() < deadline) {
            AccessibilityNodeInfo root = getRoot();
            if (isTarget(root) && !exactNodes(root, text).isEmpty()) return true;
            sleep(350);
        }
        return false;
    }

    /**
     * 从任意界面导航到「我的未读」列表。
     */
    private boolean ensureUnreadListOpen() {
        boolean afterNewsClick = false;
        int fallbackTaps = 0;
        for (int attempt = 0; attempt < 12 && !shouldStop(); attempt++) {
            AccessibilityNodeInfo root = getRoot();
            if (!isTarget(root)) {
                sleep(500);
                continue;
            }
            if (attempt == 3 || attempt == 6 || attempt == 9) {
                RuntimeState.log("当前界面文本：" + pageSummary(root));
            }
            if (isUnreadListPage(root)) {
                expectingArticle = false;
                return true;
            }

            if (isArticlePage(root)) {
                RuntimeState.log("检测到文章页，返回上一层");
                performGlobalAction(GLOBAL_ACTION_BACK);
                sleep(1100);
                continue;
            }

            NodeRef link = findUnreadLink(root);
            if (link != null) {
                RuntimeState.log("点击「我的未读」");
                boolean exact = isExactUnreadNode(link);
                boolean ok = exact && clickWithAncestor(link);
                if (!ok) {
                    int tx = exact ? link.rect.centerX() : unreadFallbackX();
                    RuntimeState.log("用坐标点击「我的未读」(" + tx + ", " + link.rect.centerY() + ")");
                    tap(tx, link.rect.centerY());
                } else {
                    sleep(650);
                    if (shouldStop()) return false;
                    AccessibilityNodeInfo after = getRoot();
                    if (isTarget(after) && !isUnreadListPage(after) && findUnreadLink(after) != null) {
                        RuntimeState.log("无障碍点击未生效，改用坐标点击「我的未读」");
                        tap(exact ? link.rect.centerX() : unreadFallbackX(), link.rect.centerY());
                    }
                }
                if (waitForUnreadList(7000)) return true;
                if (shouldStop()) return false;
                RuntimeState.log("点击「我的未读」后仍未识别到未读列表，当前界面文本：" + pageSummary(getRoot()));
                dumpPage(getRoot());
                fallbackTaps = tapUnreadTopRightIfPossible(fallbackTaps);
                if (waitForUnreadList(5000)) return true;
                afterNewsClick = true;
                continue;
            }

            NodeRef news = findNewsShortcut(root);
            if (news != null) {
                RuntimeState.log("点击 TBe+ 首页「新闻」入口");
                boolean ok = clickWithAncestor(news);
                if (!ok) tap(news.rect.centerX(), news.rect.centerY());
                sleep(1500);
                if (shouldStop()) return false;
                AccessibilityNodeInfo after = getRoot();
                if (isTarget(after) && findNewsShortcut(after) != null && findUnreadLink(after) == null) {
                    RuntimeState.log("无障碍点击「新闻」后界面未变化，改用坐标点击");
                    tap(news.rect.centerX(), news.rect.centerY());
                    sleep(1400);
                }
                afterNewsClick = true;
                if (waitForUnreadOrManagement(16_000)) {
                    continue;
                }
                AccessibilityNodeInfo cur = getRoot();
                RuntimeState.log("点击「新闻」后暂未看到文章管理页，当前界面文本：" + pageSummary(cur));
                dumpPage(cur);
                continue;
            }

            // 点过「新闻」后，即使 WebView 没把「我的未读」暴露成无障碍节点，
            // 也可以按文章管理页右上角的固定位置尝试进入未读列表。
            if (afterNewsClick || looksLikeArticleManagement(root)) {
                AccessibilityNodeInfo cur = root;
                if (!looksLikeArticleManagement(cur)) {
                    RuntimeState.log("当前界面未识别到「我的未读」，当前界面文本：" + pageSummary(cur));
                    dumpPage(cur);
                }
                fallbackTaps = tapUnreadTopRightIfPossible(fallbackTaps);
                if (waitForUnreadList(6000)) return true;
                if (shouldStop()) return false;
                RuntimeState.log("右上角坐标点击后仍未识别到未读列表，当前界面文本：" + pageSummary(getRoot()));
                dumpPage(getRoot());
                afterNewsClick = false;
                continue;
            }

            // 刚拉起 TBe+ 时首页可能还在加载，先等一会儿再决定是否返回
            if (waitForAnyText("新闻", 2500)) continue;
            RuntimeState.log("当前界面没有「新闻」或「我的未读」，尝试返回");
            performGlobalAction(GLOBAL_ACTION_BACK);
            sleep(1000);
        }
        return false;
    }

    private int tapUnreadTopRightIfPossible(int fallbackTaps) {
        if (fallbackTaps >= 2) return fallbackTaps;
        int x = unreadFallbackX();
        int y = (int) (screenH * 0.132f);
        RuntimeState.log("尝试点击文章管理页右上角「我的未读」位置 (" + x + ", " + y + ")");
        tap(x, y);
        return fallbackTaps + 1;
    }

    private int unreadFallbackX() {
        return (int) (screenW * 0.87f);
    }

    private boolean isExactUnreadNode(NodeRef n) {
        return "我的未读".equals(n.text) || "我的未读".equals(n.desc);
    }

    private boolean matchesUnreadLabel(String s) {
        return s != null && s.contains("我的未读");
    }

    /**
     * 查找「我的未读」链接。兼容 WebView 把搜索栏和链接合并成一个节点的情况
     * （此时文本是「搜索关键字 搜索 我的未读」，不能再用 equals 精确匹配）。
     */
    private NodeRef findUnreadLink(AccessibilityNodeInfo root) {
        NodeRef exact = null;
        NodeRef fuzzy = null;
        int limitTop = (int) (screenH * 0.52);
        for (NodeRef n : collect(root)) {
            if (!n.visible) continue;
            if (n.rect.top > limitTop) continue;
            if (isExactUnreadNode(n)) {
                if (exact == null || n.rect.top < exact.rect.top
                        || (n.rect.top == exact.rect.top && n.rect.left < exact.rect.left)) {
                    exact = n;
                }
            } else if (matchesUnreadLabel(n.text) || matchesUnreadLabel(n.desc)) {
                // 只接受顶部条这种正常高度的节点，排除整页合并成一个大节点的情况
                if (n.rect.height() > (int) (screenH * 0.22f)) continue;
                if (fuzzy == null || n.rect.top < fuzzy.rect.top) fuzzy = n;
            }
        }
        return exact != null ? exact : fuzzy;
    }

    private List<NodeRef> unreadLabelNodes(AccessibilityNodeInfo root) {
        List<NodeRef> out = new ArrayList<>();
        int limitTop = (int) (screenH * 0.58);
        int maxHeight = (int) (screenH * 0.22f);
        for (NodeRef n : collect(root)) {
            if (!n.visible) continue;
            if (n.rect.top > limitTop) continue;
            if (n.rect.height() > maxHeight && !isExactUnreadNode(n)) continue;
            if (isExactUnreadNode(n) || matchesUnreadLabel(n.text) || matchesUnreadLabel(n.desc)) out.add(n);
        }
        return out;
    }

    private boolean looksLikeArticleManagement(AccessibilityNodeInfo root) {
        if (root == null) return false;
        if (hasExactText(root, "搜索关键字") || hasExactText(root, "要闻") || hasExactText(root, "新闻资讯")) return true;
        for (NodeRef n : collect(root)) {
            if (!n.visible) continue;
            if (n.text.contains("文章管理") || n.desc.contains("文章管理")) return true;
        }
        return false;
    }

    private boolean waitForUnreadOrManagement(long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (!shouldStop() && SystemClock.uptimeMillis() < deadline) {
            AccessibilityNodeInfo root = getRoot();
            if (isTarget(root)) {
                if (isUnreadListPage(root) || findUnreadLink(root) != null
                        || looksLikeArticleManagement(root)) {
                    return true;
                }
            }
            sleep(350);
        }
        return false;
    }

    private boolean hasAnyTextContaining(AccessibilityNodeInfo root, String part) {
        for (NodeRef n : collect(root)) {
            if (n.text.contains(part) || n.desc.contains(part)) return true;
        }
        return false;
    }

    private void dumpPage(AccessibilityNodeInfo root) {
        if (root == null) {
            RuntimeState.log("界面结构：(空)");
            return;
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (NodeRef n : collect(root)) {
            if (n.text.isEmpty() && n.desc.isEmpty() && !n.clickable) continue;
            if (count > 0) sb.append(" || ");
            String cls = "";
            try {
                cls = String.valueOf(n.node.getClassName());
                int dot = cls.lastIndexOf('.');
                if (dot >= 0) cls = cls.substring(dot + 1);
            } catch (Throwable ignored) {}
            sb.append(cls);
            if (!n.text.isEmpty()) sb.append(" t=\"").append(cut(n.text, 60)).append('"');
            if (!n.desc.isEmpty()) sb.append(" d=\"").append(cut(n.desc, 60)).append('"');
            if (n.clickable) sb.append(" [click]");
            if (!n.visible) sb.append(" [invis]");
            sb.append(' ').append(n.rect.toShortString());
            count++;
            if (count >= 70) {
                sb.append(" || …");
                break;
            }
        }
        RuntimeState.log("界面结构：" + (sb.length() == 0 ? "(无文本节点)" : sb.toString()));
    }

    private String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private NodeRef findNewsShortcut(AccessibilityNodeInfo root) {
        List<NodeRef> all = collect(root);
        NodeRef best = null;
        int limitTop = (int) (screenH * 0.50);
        for (NodeRef n : all) {
            boolean match = "新闻".equals(n.text) || "新闻".equals(n.desc);
            if (!match) continue;
            if (n.rect.width() <= 0 || n.rect.height() <= 0) continue;
            if (n.rect.top > limitTop) continue;
            if (best == null || n.rect.top < best.rect.top) best = n;
        }
        return best;
    }

    private boolean isArticlePage(AccessibilityNodeInfo root) {
        List<NodeRef> all = collect(root);
        boolean hasMyUnread = false;
        for (NodeRef n : all) {
            if (isLikeLabel(n.desc) || isLikeLabel(n.text)) return true;
            if (n.text.startsWith("阅读量")) return true;
            if (matchesUnreadLabel(n.text) || matchesUnreadLabel(n.desc)) hasMyUnread = true;
        }
        // 评论输入框只在文章详情页出现（无论底栏是否已滚到可见区域）
        if (hasExactText(root, "请输入评论") || (hasExactText(root, "评论") && hasExactText(root, "发表评论"))) return true;
        if (!expectingArticle || hasMyUnread) return false;
        // 刚点击了列表条目：WebView 可能先出现空白/加载态，此时已看不到「我的未读」也不算失败
        if (hasExactText(root, "消息通知") || hasExactText(root, "组织架构")) return false;
        if (findNewsShortcut(root) != null) return false;
        return true;
    }

    private boolean isLikeLabel(String s) {
        return "点赞".equals(s) || "取消点赞".equals(s);
    }

    private boolean isUnreadListPage(AccessibilityNodeInfo root) {
        if (hasExactText(root, "要闻")) return false;
        if (hasExactText(root, "暂无资讯")) return findUnreadLink(root) != null || !unreadLabelNodes(root).isEmpty();
        if (hasExactText(root, "已经到底部，没有更多内容了") || hasExactText(root, "已经到底了")) return true;
        List<NodeRef> unread = unreadLabelNodes(root);
        if (unread.size() >= 2) return true;
        if (unread.isEmpty()) return false;
        // 列表向下滚动后，页面标题可能滚出屏幕，只剩顶栏的「我的未读」；此时若能看到列表条目也认为在列表页
        return findNextUnreadArticleInternal(root, Collections.<String>emptySet(), false) != null;
    }

    private boolean isEndOfUnread(AccessibilityNodeInfo root) {
        return hasExactText(root, "暂无资讯")
                || hasExactText(root, "已经到底部，没有更多内容了")
                || hasExactText(root, "已经到底了")
                || hasExactText(root, "没有更多内容了");
    }

    private boolean isListLoading(AccessibilityNodeInfo root) {
        return hasExactText(root, "载入中...")
                || hasExactText(root, "载入中…")
                || hasExactText(root, "加载中...")
                || hasExactText(root, "加载中…");
    }

    private String pageSummary(AccessibilityNodeInfo root) {
        List<String> parts = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (NodeRef n : collect(root)) {
            if (!n.visible) continue;
            String s = !n.text.isEmpty() ? n.text : n.desc;
            if (s.isEmpty() || s.length() > 40) continue;
            if (!seen.add(s)) continue;
            parts.add(s);
            if (parts.size() >= 14) break;
        }
        return parts.isEmpty() ? "(空)" : TextUtils.join(" | ", parts);
    }

    // ====================== 文章列表与打开 ======================

    private NodeRef findNextUnreadArticle(AccessibilityNodeInfo root) {
        return findNextUnreadArticleInternal(root, processedTitles, true);
    }

    private NodeRef findNextUnreadArticleInternal(AccessibilityNodeInfo root, Set<String> processed, boolean logFound) {
        List<NodeRef> all = collect(root);
        List<NodeRef> unread = new ArrayList<>();
        int anchorLimitTop = (int) (screenH * 0.55);
        for (NodeRef n : all) {
            if (!n.visible) continue;
            if (n.rect.top > anchorLimitTop) continue;
            if (matchesUnreadLabel(n.text) || matchesUnreadLabel(n.desc)) unread.add(n);
        }
        int anchorBottom;
        if (unread.size() >= 2) {
            Collections.sort(unread, Comparator.comparingInt((NodeRef n) -> n.rect.top));
            anchorBottom = unread.get(unread.size() - 1).rect.bottom;
        } else if (unread.size() == 1) {
            // 列表向下滚动后标题可能滚出屏幕，只剩顶栏的「我的未读」链接
            anchorBottom = unread.get(0).rect.bottom;
        } else {
            anchorBottom = (int) (screenH * 0.12);
        }

        // 第一轮：可点击的整张文章卡片
        for (NodeRef n : all) {
            if (!n.visible) continue;
            if (!hasClickableAncestor(n, 1)) continue;
            if (n.rect.top < anchorBottom - dp(4)) continue;
            if (n.rect.bottom > screenH + dp(6)) continue;
            if (n.rect.centerY() > screenH - dp(56)) continue;
            if (n.rect.width() < (int) (screenW * 0.55)) continue;
            if (n.rect.height() < dp(46) || n.rect.height() > (int) (screenH * 0.30)) continue;
            String raw = n.text.isEmpty() ? n.desc : n.text;
            String title = TextRules.extractTitle(raw);
            if (!TextRules.looksLikeTitle(title)) continue;
            String key = TextRules.normalizeTitleForCompare(title);
            if (processed.contains(key)) continue;
            NodeRef out = n.copy();
            out.title = title;
            if (logFound) RuntimeState.log("定位到未读条目（卡片）：" + title + "，区域 " + n.rect.toShortString());
            return out;
        }

        // 第二轮：标题文本节点（WebView 未把整张卡片合并时）
        for (NodeRef n : all) {
            if (!n.visible) continue;
            String raw = n.text;
            if (raw.length() < 4 || raw.length() > 180) continue;
            if (n.rect.top < anchorBottom - dp(2)) continue;
            if (n.rect.bottom > screenH + dp(6)) continue;
            if (n.rect.centerY() > screenH - dp(56)) continue;
            if (n.rect.width() < (int) (screenW * 0.32)) continue;
            String title = TextRules.extractTitle(raw);
            if (!TextRules.looksLikeTitle(title)) continue;
            String key = TextRules.normalizeTitleForCompare(title);
            if (processed.contains(key)) continue;
            // 标题节点本身大约 1~3 行文字，高度不会太大
            if (n.rect.height() > screenH * 0.25) continue;
            NodeRef out = n.copy();
            out.title = title;
            if (logFound) RuntimeState.log("定位到未读条目（标题）：" + title + "，区域 " + n.rect.toShortString());
            return out;
        }
        return null;
    }

    private boolean openArticle(NodeRef item) {
        for (int attempt = 0; attempt < 2 && !shouldStop(); attempt++) {
            if (attempt == 0) {
                boolean ok = clickWithAncestor(item);
                if (!ok) tap(item.rect.centerX(), item.rect.centerY());
            } else {
                RuntimeState.log("重试点击文章");
                tap(item.rect.centerX(), item.rect.centerY());
            }
            long deadline = SystemClock.uptimeMillis() + 9000;
            while (!shouldStop() && SystemClock.uptimeMillis() < deadline) {
                sleep(400);
                AccessibilityNodeInfo root = getRoot();
                if (isTarget(root) && isArticlePage(root)) return true;
            }
        }
        return false;
    }

    private boolean waitForArticleLoaded() {
        long deadline = SystemClock.uptimeMillis() + 28_000;
        boolean loggedLoading = false;
        while (!shouldStop() && SystemClock.uptimeMillis() < deadline) {
            AccessibilityNodeInfo root = getRoot();
            if (isTarget(root)) {
                if (hasExactText(root, "文章加载失败") || hasExactText(root, "文章地址无效")) {
                    RuntimeState.log("页面提示文章加载失败或地址无效");
                    return false;
                }
                if (hasExactText(root, "登录后查看文章")) {
                    RuntimeState.log("TBe+ 登录状态已失效，请在 TBe+ 内重新登录");
                    return false;
                }
                if (hasExactText(root, "文章加载中") || hasExactText(root, "载入中...")) {
                    if (!loggedLoading) {
                        RuntimeState.log("文章加载中，等待…");
                        loggedLoading = true;
                    }
                    sleep(450);
                    continue;
                }
                if (isArticlePage(root)) {
                    if (findVisibleLike(root) != null || findVisibleReadNum(root) != null) {
                        sleep(500);
                        return true;
                    }
                    List<NodeRef> all = collect(root);
                    int contentCount = 0;
                    boolean hasLongParagraph = false;
                    for (NodeRef n : all) {
                        if (!n.visible) continue;
                        if (n.text.length() >= 10 && !TextRules.isNoise(n.text)) {
                            contentCount++;
                            if (n.text.length() >= 25) hasLongParagraph = true;
                        }
                    }
                    if (contentCount >= 4 && hasLongParagraph) {
                        sleep(600);
                        return true;
                    }
                    // 某些 WebView 会把整篇正文合并成一个很长的节点，此时节点数很少但已有长正文
                    if (hasLongParagraph || contentCount >= 5) {
                        sleep(700);
                        return true;
                    }
                }
            }
            sleep(400);
        }
        return false;
    }

    // ====================== 阅读、翻页、点赞 ======================

    private NodeRef findLikeButton(AccessibilityNodeInfo root, boolean visibleOnly) {
        List<NodeRef> all = collect(root);
        NodeRef fuzzy = null;
        for (NodeRef n : all) {
            if (visibleOnly && !n.visible) continue;
            if (isLikeLabel(n.desc) || isLikeLabel(n.text)) return n;
            if (fuzzy == null && (n.desc.contains("点赞") || n.desc.contains("取消点赞"))) {
                if (!visibleOnly || n.visible) fuzzy = n;
            }
        }
        return fuzzy;
    }

    private NodeRef findVisibleLike(AccessibilityNodeInfo root) {
        return findLikeButton(root, true);
    }

    private NodeRef findVisibleReadNum(AccessibilityNodeInfo root) {
        List<NodeRef> all = collect(root);
        for (NodeRef n : all) {
            if (!n.visible) continue;
            if (n.text.startsWith("阅读量")) return n;
        }
        return null;
    }

    private boolean readToBottomAndLike() {
        int scrolls = 0;
        String lastSig = "";
        int stagnant = 0;
        while (!shouldStop() && scrolls < maxScrolls) {
            AccessibilityNodeInfo root = getRoot();
            if (!isTarget(root)) {
                sleep(400);
                continue;
            }
            if (hasExactText(root, "文章加载失败")) {
                RuntimeState.log("滚动过程中提示文章加载失败");
                return false;
            }
            NodeRef like = findVisibleLike(root);
            if (like != null) {
                if ("取消点赞".equals(like.desc) || "取消点赞".equals(like.text)) {
                    RuntimeState.log("该文章已经点过赞，跳过点赞");
                    return true;
                }
                RuntimeState.log("已到底部并找到点赞按钮（当前计数 " + safeText(like) + "）");
                return performLike(like);
            }
            NodeRef read = findVisibleReadNum(root);
            if (read != null) {
                RuntimeState.log("已看到底栏「" + read.text + "」，尝试定位右侧点赞按钮");
                return performLikeWithReadFallback(root, read);
            }

            String sig = visibleSignature(root);
            if (sig.equals(lastSig)) stagnant++;
            else stagnant = 0;
            lastSig = sig;

            swipe(0.78f, 0.24f, 330);
            sleep(Prefs.scrollDelay());
            scrolls++;

            if (stagnant >= 3 && scrolls > 3) {
                // 可能页面不再滚动，但底栏因惯性/吸底未露出，补一次小幅上滑
                swipe(0.62f, 0.38f, 260);
                sleep(Prefs.scrollDelay());
                stagnant = 0;
            }
        }
        if (!shouldStop()) {
            RuntimeState.log("已翻 " + scrolls + " 次仍未找到底部点赞栏（可在设置里加大「单篇最多翻页」）");
        }
        return false;
    }

    private String safeText(NodeRef n) {
        if (n == null) return "";
        if (!n.text.isEmpty()) return n.text;
        return n.desc;
    }

    private boolean performLike(NodeRef like) {
        String before = safeText(like);
        boolean clicked = clickWithAncestor(like);
        if (!clicked) {
            RuntimeState.log("点赞节点不可直接点击，改用坐标点击");
            tap(like.rect.centerX(), like.rect.centerY());
        }
        Boolean confirmed = waitLikeConfirmed(before, 6000);
        if (Boolean.TRUE.equals(confirmed)) {
            NodeRef after = findLikeButton(getRoot(), false);
            RuntimeState.log("点赞成功" + (after != null && !after.text.isEmpty() ? "（当前 " + after.text + "）" : ""));
            return true;
        }
        RuntimeState.log("已发出点赞点击，但 6 秒内未确认到「取消点赞」状态；为避免误取消，不再重复点击");
        return false;
    }

    private boolean performLikeWithReadFallback(AccessibilityNodeInfo root, NodeRef read) {
        List<NodeRef> all = collect(root);
        NodeRef button = null;
        int bestDx = Integer.MAX_VALUE;
        for (NodeRef n : all) {
            if (!n.visible) continue;
            if (n.rect.width() <= 0 || n.rect.height() <= 0) continue;
            if (Math.abs(n.rect.centerY() - read.rect.centerY()) > dp(30)) continue;
            if (n.rect.centerX() <= read.rect.centerX()) continue;
            if (n.rect.width() > (int) (screenW * 0.45)) continue;
            if (n.rect.height() > dp(90)) continue;
            if (!hasClickableAncestor(n, 3)) continue;
            int dx = n.rect.centerX() - read.rect.centerX();
            if (dx < bestDx) {
                bestDx = dx;
                button = n;
            }
        }
        if (button != null) {
            RuntimeState.log("定位到底栏点赞按钮（文本：" + safeText(button) + "）");
            return performLike(button);
        }
        int x = Math.min(screenW - dp(8), read.rect.right + dp(26));
        int y = read.rect.centerY();
        RuntimeState.log("无障碍树未暴露点赞按钮，按底栏位置点击 (" + x + ", " + y + ")");
        tap(x, y);
        Boolean confirmed = waitLikeConfirmed("", 4500);
        if (Boolean.TRUE.equals(confirmed)) {
            RuntimeState.log("点赞成功");
            return true;
        }
        RuntimeState.log("坐标点击后仍未确认点赞状态，为避免误取消不再重复点击");
        return false;
    }

    /**
     * 等待点赞状态变化。返回 TRUE 表示确认成功，FALSE 表示超时未确认。
     */
    private Boolean waitLikeConfirmed(String beforeText, long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (!shouldStop() && SystemClock.uptimeMillis() < deadline) {
            sleep(350);
            AccessibilityNodeInfo root = getRoot();
            if (!isTarget(root)) continue;
            List<NodeRef> all = collect(root);
            for (NodeRef n : all) {
                if ("取消点赞".equals(n.desc) || "取消点赞".equals(n.text)) return Boolean.TRUE;
                if (isLikeLabel(n.desc) || isLikeLabel(n.text)) {
                    if (n.selected || n.checked) return Boolean.TRUE;
                    if (!beforeText.isEmpty() && !n.text.isEmpty() && !beforeText.equals(n.text)) {
                        try {
                            long a = Long.parseLong(beforeText.replaceAll("[^0-9]", ""));
                            long b = Long.parseLong(n.text.replaceAll("[^0-9]", ""));
                            if (b > a) return Boolean.TRUE;
                        } catch (Throwable ignored) {}
                    }
                }
            }
        }
        return Boolean.FALSE;
    }

    private String visibleSignature(AccessibilityNodeInfo root) {
        List<NodeRef> all = collect(root);
        List<NodeRef> vis = new ArrayList<>();
        for (NodeRef n : all) {
            if (n.visible && !n.text.isEmpty()) vis.add(n);
        }
        Collections.sort(vis, Comparator.comparingInt((NodeRef n) -> n.rect.top));
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (NodeRef n : vis) {
            if (count++ > 120) break;
            sb.append(n.rect.top).append(':').append(n.text.length()).append(':').append(n.text.hashCode()).append('|');
        }
        return sb.toString();
    }

    private boolean backToUnreadList() {
        for (int attempt = 0; attempt < 5 && !shouldStop(); attempt++) {
            AccessibilityNodeInfo root = getRoot();
            if (!isTarget(root)) {
                sleep(500);
                continue;
            }
            if (isUnreadListPage(root)) {
                expectingArticle = false;
                return true;
            }

            if (isArticlePage(root)) {
                performGlobalAction(GLOBAL_ACTION_BACK);
                if (waitForUnreadList(7000)) return true;
                continue;
            }

            NodeRef link = findUnreadLink(root);
            if (link != null) {
                RuntimeState.log("返回后位于文章首页，点击「我的未读」");
                boolean exact = isExactUnreadNode(link);
                boolean ok = exact && clickWithAncestor(link);
                if (!ok) tap(exact ? link.rect.centerX() : unreadFallbackX(), link.rect.centerY());
                if (waitForUnreadList(6000)) return true;
                if (shouldStop()) return false;
                tapUnreadTopRightIfPossible(0);
                if (waitForUnreadList(5000)) return true;
                continue;
            }

            NodeRef news = findNewsShortcut(root);
            if (news != null) {
                RuntimeState.log("返回到了 TBe+ 首页，重新进入「新闻」");
                if (!clickWithAncestor(news)) tap(news.rect.centerX(), news.rect.centerY());
                sleep(1000);
                waitForUnreadOrManagement(10_000);
                continue;
            }

            performGlobalAction(GLOBAL_ACTION_BACK);
            if (waitForUnreadList(4000)) return true;
            sleep(500);
        }
        return false;
    }

    // ====================== 节点遍历与点击 ======================

    private final class NodeRef {
        final AccessibilityNodeInfo node;
        final String text;
        final String desc;
        final Rect rect;
        final boolean visible;
        final boolean clickable;
        final boolean selected;
        final boolean checked;
        String title = "";

        NodeRef(AccessibilityNodeInfo n) {
            node = n;
            text = TextRules.norm(n.getText() == null ? "" : n.getText().toString());
            String d = n.getContentDescription() == null ? "" : n.getContentDescription().toString();
            desc = TextRules.norm(d);
            rect = new Rect();
            n.getBoundsInScreen(rect);
            boolean vis;
            try {
                vis = n.isVisibleToUser();
            } catch (Throwable t) {
                vis = true;
            }
            visible = vis && rect.width() > 0 && rect.height() > 0
                    && rect.bottom > 0 && rect.right > 0 && rect.top < screenH && rect.left < screenW;
            clickable = n.isClickable();
            selected = n.isSelected();
            checked = n.isChecked();
        }

        NodeRef copy() {
            try {
                return new NodeRef(AccessibilityNodeInfo.obtain(node));
            } catch (Throwable t) {
                return this;
            }
        }
    }

    private List<NodeRef> collect(AccessibilityNodeInfo root) {
        List<NodeRef> out = new ArrayList<>();
        if (root == null) return out;
        collectRec(root, out, 0);
        return out;
    }

    private void collectRec(AccessibilityNodeInfo node, List<NodeRef> out, int depth) {
        if (node == null || depth > 48 || out.size() > 3500) return;
        try {
            out.add(new NodeRef(node));
        } catch (Throwable ignored) {}
        int n;
        try {
            n = node.getChildCount();
        } catch (Throwable t) {
            return;
        }
        for (int i = 0; i < n; i++) {
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
            } catch (Throwable ignored) {}
            if (child != null) collectRec(child, out, depth + 1);
        }
    }

    private List<NodeRef> exactNodes(AccessibilityNodeInfo root, String exactText) {
        List<NodeRef> out = new ArrayList<>();
        for (NodeRef n : collect(root)) {
            if (exactText.equals(n.text) || exactText.equals(n.desc)) out.add(n);
        }
        return out;
    }

    private boolean hasExactText(AccessibilityNodeInfo root, String exactText) {
        return !exactNodes(root, exactText).isEmpty();
    }

    private NodeRef minTop(List<NodeRef> list) {
        NodeRef best = null;
        for (NodeRef n : list) {
            if (best == null || n.rect.top < best.rect.top) best = n;
        }
        return best;
    }

    private boolean hasClickableAncestor(NodeRef ref, int maxDepth) {
        AccessibilityNodeInfo cur = ref.node;
        for (int i = 0; cur != null && i <= maxDepth; i++) {
            try {
                if (cur.isClickable()) return true;
                if (i == maxDepth) break;
                cur = cur.getParent();
            } catch (Throwable t) {
                return false;
            }
        }
        return false;
    }

    /**
     * 优先对节点或其可点击祖先执行 ACTION_CLICK；不依赖屏幕坐标，可绕过普通悬浮窗遮挡。
     */
    private boolean clickWithAncestor(NodeRef ref) {
        AccessibilityNodeInfo cur = ref.node;
        for (int i = 0; cur != null && i <= 5; i++) {
            try {
                if (cur.isClickable()) {
                    if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
                }
                if (i == 5) break;
                cur = cur.getParent();
            } catch (Throwable t) {
                return false;
            }
        }
        return false;
    }

    private boolean tap(float x, float y) {
        Path p = new Path();
        p.moveTo(clampX(x), clampY(y));
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(p, 0, 65);
        GestureDescription gd = new GestureDescription.Builder().addStroke(stroke).build();
        try {
            return dispatchGesture(gd, null, null);
        } catch (Throwable t) {
            RuntimeState.log("坐标点击失败：" + t);
            return false;
        }
    }

    private boolean swipe(float fromYRatio, float toYRatio, long durationMs) {
        float x = screenW * 0.5f;
        float y1 = screenH * fromYRatio;
        float y2 = screenH * toYRatio;
        Path p = new Path();
        p.moveTo(clampX(x), clampY(y1));
        p.lineTo(clampX(x), clampY(y2));
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(p, 0, Math.max(120, durationMs));
        GestureDescription gd = new GestureDescription.Builder().addStroke(stroke).build();
        try {
            return dispatchGesture(gd, null, null);
        } catch (Throwable t) {
            RuntimeState.log("滑动失败：" + t);
            return false;
        }
    }

    private float clampX(float x) {
        return Math.max(1, Math.min(screenW - 1, x));
    }

    private float clampY(float y) {
        return Math.max(1, Math.min(screenH - 1, y));
    }

    // ====================== 通知与唤醒锁 ======================

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(
                        PowerManager.SCREEN_DIM_WAKE_LOCK
                                | PowerManager.ACQUIRE_CAUSES_WAKEUP
                                | PowerManager.ON_AFTER_RELEASE,
                        TAG);
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) wakeLock.acquire(3 * 60 * 60 * 1000L);
        } catch (Throwable t) {
            RuntimeState.log("获取唤醒锁失败：" + t.getMessage());
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {}
    }

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "自动阅读状态", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("TBe+ 自动阅读的运行状态与完成提示");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String title, String text, boolean withStop) {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(this, 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_stat_auto)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(contentPi)
                .setOngoing(withStop)
                .setOnlyAlertOnce(true);
        if (withStop) {
            Intent stop = new Intent(this, StopActionReceiver.class).setAction(ACTION_STOP);
            PendingIntent stopPi = PendingIntent.getBroadcast(this, 2, stop,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            b.addAction(new Notification.Action.Builder(R.drawable.ic_stat_auto, "停止", stopPi).build());
        }
        return b.build();
    }

    private void showProgressNotification(String text) {
        try {
            ensureNotificationChannel();
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification("TBe+ 自动阅读中", text, true));
        } catch (Throwable ignored) {}
    }

    private void updateNotification(String text) {
        showProgressNotification(text);
    }

    private void showDoneNotification(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification("TBe+ 自动阅读", text, false));
        } catch (Throwable ignored) {}
    }
}