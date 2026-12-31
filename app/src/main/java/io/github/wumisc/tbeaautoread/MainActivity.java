package io.github.wumisc.tbeaautoread;

import android.Manifest;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements RuntimeState.Listener {
    private TextView pillService;
    private TextView pillModule;
    private TextView btnServiceSettings;
    private TextView pillRun;
    private TextView tvStats;
    private TextView tvStatusDetail;
    private TextView btnModeModule;
    private TextView btnModeAccessibility;
    private TextView btnPrimary;
    private TextView tvLog;
    private ScrollView logScroll;
    private String lastLogShown = "";
    private String pendingRunId = "";
    private int startRetryToken = 0;
    private String ackLoggedRunId = "";

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildContent());
        applySystemBarAppearance();
        requestNotificationPermissionIfNeeded();
        RuntimeState.addListener(this);
    }

    /**
     * 状态栏/导航栏跟随系统深浅色：浅色底用深色图标，深色底用浅色图标。
     * 主题与颜色资源由 values / values-night 自动切换；系统切换深浅色时 Activity 会重建。
     */
    @SuppressWarnings("deprecation")
    private void applySystemBarAppearance() {
        boolean dark = (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int bg = getColor(R.color.bg);
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                int lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(dark ? 0 : lightBars, lightBars);
            }
        } else {
            int uiFlags = 0;
            if (!dark) {
                uiFlags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    uiFlags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
            }
            getWindow().getDecorView().setSystemUiVisibility(uiFlags);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!RuntimeState.running) {
            Prefs.setRunRequested(false);
        }
        updateUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 只发一次 PING 刷新连接状态。不要在几秒后把运行中的模块任务判成空闲：
        // 点击开始时 App 刚拉起 TBe+，TBe+ 主进程冷启动并加载模块可能需要十几秒，
        // 这时开始指令会由 sendStartWithRetry 持续重发，直到模块确认。
        ModuleBridge.ping(this);
        updateUi();
        new Handler(Looper.getMainLooper()).postDelayed(this::updateUi, 1500);
    }

    @Override
    protected void onDestroy() {
        RuntimeState.removeListener(this);
        super.onDestroy();
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 12);
        }
    }

    // ====================== UI 构建 ======================

    private View buildContent() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setBackgroundColor(getColor(R.color.bg));
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(0, insets.getSystemWindowInsetTop(), 0, insets.getSystemWindowInsetBottom());
            return insets;
        });

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(18), dp(18), dp(30));
        scroll.addView(root, new ScrollView.LayoutParams(ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));

        root.addView(buildHeader(), lpMatchWrap(0, 0, 0, dp(18)));

        // 状态卡片
        LinearLayout statusCard = card();
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setGravity(Gravity.CENTER_VERTICAL);
        TextView lbl2 = makeText("运行状态", 15, R.color.text_main, true);
        row2.addView(lbl2, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        pillRun = makePill("空闲");
        row2.addView(pillRun);
        statusCard.addView(row2);

        tvStats = makeText("尚未开始", 13, R.color.text_sub, false);
        tvStats.setPadding(0, dp(6), 0, 0);
        statusCard.addView(tvStats);

        tvStatusDetail = makeText("", 12, R.color.text_sub, false);
        tvStatusDetail.setPadding(0, dp(2), 0, 0);
        statusCard.addView(tvStatusDetail);

        statusCard.addView(divider(dp(14), dp(12)));

        LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);
        row3.setGravity(Gravity.CENTER_VERTICAL);
        TextView lbl3 = makeText("LSPosed 模块", 15, R.color.text_main, true);
        row3.addView(lbl3, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        pillModule = makePill("未连接");
        row3.addView(pillModule);
        statusCard.addView(row3);

        TextView desc3 = makeText("模块模式完全在 TBe+ 进程内完成：自己进入首页「新闻」、注入脚本翻看未读并点赞，不需要开启无障碍服务。请在 LSPosed 中启用本模块并勾选 TBe+，覆盖安装后强行停止 TBe+ 一次。", 12, R.color.text_sub, false);
        desc3.setPadding(0, dp(6), 0, 0);
        desc3.setLineSpacing(dp(2), 1f);
        statusCard.addView(desc3);

        statusCard.addView(divider(dp(12), dp(10)));

        LinearLayout row4 = new LinearLayout(this);
        row4.setOrientation(LinearLayout.HORIZONTAL);
        row4.setGravity(Gravity.CENTER_VERTICAL);
        TextView lbl4 = makeText("无障碍服务", 15, R.color.text_main, true);
        row4.addView(lbl4, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        pillService = makePill("未开启");
        row4.addView(pillService);
        btnServiceSettings = makeSmallOutlineButton("去开启");
        btnServiceSettings.setOnClickListener(v -> openAccessibilitySettings());
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(8);
        row4.addView(btnServiceSettings, slp);
        statusCard.addView(row4);

        TextView desc4 = makeText("无障碍模式：系统无障碍负责在 TBe+ 首页点「新闻」；进入新闻 H5 后仍由 LSPosed 脚本翻看未读、滑到底并点赞（TBe+ 的 H5 不向无障碍树暴露内容）。", 12, R.color.text_sub, false);
        desc4.setPadding(0, dp(6), 0, 0);
        desc4.setLineSpacing(dp(2), 1f);
        statusCard.addView(desc4);

        statusCard.addView(divider(dp(12), dp(10)));

        TextView modeLabel = makeText("运行模式", 15, R.color.text_main, true);
        statusCard.addView(modeLabel);
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRow.setPadding(0, dp(8), 0, 0);
        btnModeModule = makeModeButton("LSPosed 模块模式");
        btnModeModule.setOnClickListener(v -> switchMode(false));
        modeRow.addView(btnModeModule, modeBtnLp(true));
        btnModeAccessibility = makeModeButton("无障碍模式");
        btnModeAccessibility.setOnClickListener(v -> switchMode(true));
        modeRow.addView(btnModeAccessibility, modeBtnLp(false));
        statusCard.addView(modeRow);

        root.addView(statusCard, lpMatchWrap(0, 0, 0, dp(14)));

        // 主按钮
        btnPrimary = new TextView(this);
        btnPrimary.setText("开始自动阅读");
        btnPrimary.setTextColor(getColor(R.color.on_btn_primary));
        btnPrimary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        btnPrimary.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        btnPrimary.setGravity(Gravity.CENTER);
        btnPrimary.setBackgroundResource(R.drawable.bg_btn_primary);
        btnPrimary.setClickable(true);
        btnPrimary.setFocusable(true);
        btnPrimary.setElevation(dp(2));
        btnPrimary.setOnClickListener(v -> onPrimaryClicked());
        root.addView(btnPrimary, lpMatchHeight(dp(56), 0, dp(0), 0, dp(8)));

        TextView startHint = makeText("点击后会自动跳转到 TBe+，从首页「新闻」入口开始。", 12, R.color.text_sub, false);
        startHint.setGravity(Gravity.CENTER_HORIZONTAL);
        root.addView(startHint, lpMatchWrap(0, 0, 0, dp(16)));

        // 设置卡片
        LinearLayout settingsCard = card();
        settingsCard.addView(makeText("节奏设置", 16, R.color.text_main, true));
        TextView settingsSub = makeText("默认适合大多数情况；如果网络慢或容易漏点，可把间隔调大。", 12, R.color.text_sub, false);
        settingsSub.setPadding(0, dp(4), 0, dp(6));
        settingsCard.addView(settingsSub);

        settingsCard.addView(new StepperRow("操作间隔", "点击、返回后的等待时间",
                Prefs.opDelay(), 300, 3000, 100,
                v -> String.format(Locale.CHINA, "%.1f 秒", v / 1000f),
                Prefs::setOpDelay));
        settingsCard.addView(divider(dp(2), dp(2)));
        settingsCard.addView(new StepperRow("翻页间隔", "每次上滑后的停留时间",
                Prefs.scrollDelay() / 100, 3, 30, 1,
                v -> String.format(Locale.CHINA, "%.1f 秒", v / 10f),
                v -> Prefs.setScrollDelay(v * 100)));
        settingsCard.addView(divider(dp(2), dp(2)));
        settingsCard.addView(new StepperRow("最多阅读", "「全部」会一直读到未读列表清空",
                Prefs.maxArticles(), 0, 500, 1,
                v -> v == 0 ? "全部" : v + " 篇",
                Prefs::setMaxArticles));
        settingsCard.addView(divider(dp(2), dp(2)));
        settingsCard.addView(new StepperRow("单篇最多翻页", "遇到超长文章时可适当调大",
                Prefs.maxScrolls(), 10, 200, 5,
                v -> v + " 次",
                Prefs::setMaxScrolls));

        root.addView(settingsCard, lpMatchWrap(0, 0, 0, dp(14)));

        // 日志卡片
        LinearLayout logCard = card();
        LinearLayout logHead = new LinearLayout(this);
        logHead.setOrientation(LinearLayout.HORIZONTAL);
        logHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView logTitle = makeText("运行日志", 16, R.color.text_main, true);
        logHead.addView(logTitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView copyBtn = makeTextButton("复制");
        copyBtn.setOnClickListener(v -> copyLogs());
        logHead.addView(copyBtn);
        TextView clearBtn = makeTextButton("清空");
        clearBtn.setOnClickListener(v -> {
            RuntimeState.clearLogs();
            lastLogShown = "";
            updateUi();
        });
        logHead.addView(clearBtn);
        logCard.addView(logHead);

        logScroll = new ScrollView(this);
        logScroll.setBackground(roundBg(getColor(R.color.log_bg), dp(12), dp(1), getColor(R.color.line)));
        logScroll.setPadding(dp(12), dp(10), dp(12), dp(10));
        logScroll.setClipToPadding(false);
        logScroll.setVerticalScrollBarEnabled(true);
        tvLog = new TextView(this);
        tvLog.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvLog.setTextColor(getColor(R.color.log_text));
        tvLog.setTypeface(Typeface.MONOSPACE);
        tvLog.setLineSpacing(dp(2), 1f);
        tvLog.setText("暂无日志。点击上方按钮开始后，这里会显示每一步的执行情况。");
        logScroll.addView(tvLog, new ScrollView.LayoutParams(ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(190));
        logLp.topMargin = dp(10);
        logCard.addView(logScroll, logLp);

        root.addView(logCard, lpMatchWrap(0, 0, 0, dp(14)));

        // 说明卡片
        LinearLayout helpCard = card();
        helpCard.addView(makeText("使用说明", 16, R.color.text_main, true));
        addHelpItem(helpCard, "1", "两种模式都要先在 LSPosed 启用本模块并勾选 TBe+，再强行停止一次 TBe+（或重启手机）。模块模式不需要无障碍；无障碍模式需在系统设置里开启本应用的无障碍服务。");
        addHelpItem(helpCard, "2", "回到本页，确认「LSPosed 模块」显示「已连接」。如果显示「需重启 TBe+」，说明 TBe+ 进程里还是旧版模块：请到 设置→应用→TBe+→强行停止（或重启手机）后再打开本应用。");
        addHelpItem(helpCard, "3", "流程：首页点「新闻」→ 自动点右上角「我的未读」→ 打开第一篇 → 滑到文章底部「阅读量」→ 点旁边的大拇指 → 返回 → 下一篇，直到未读清空。无障碍模式由系统无障碍负责点首页「新闻」，H5 里的翻页和点赞仍由 LSPosed 脚本完成。");
        addHelpItem(helpCard, "4", "如果「路况预览」等悬浮窗挡住了「我的未读」，请在 TBe+ 里先关掉或挪开；也可以先手动进入「我的未读」列表再点开始。");
        addHelpItem(helpCard, "5", "模块只在 TBe+ 进程内工作：找不到「新闻」入口时会自动拉起 TBe+ 首页重试，并在日志里输出当前 Activity 与首页可见文字，方便排查。");
        addHelpItem(helpCard, "6", "运行中可回本应用点「停止自动阅读」；模块模式会同时通知页面脚本停止。");
        root.addView(helpCard, lpMatchWrap(0, 0, 0, dp(14)));

        TextView footer = makeText("本工具不申请联网权限，所有界面内容都只在本机处理、不保存、不上传。", 11, R.color.text_footer, false);
        footer.setGravity(Gravity.CENTER_HORIZONTAL);
        root.addView(footer, lpMatchWrap(dp(6), 0, 0, 0));

        return scroll;
    }

    private LinearLayout buildHeader() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView logo = new TextView(this);
        logo.setText("阅");
        logo.setTextColor(getColor(R.color.on_logo));
        logo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        logo.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        logo.setGravity(Gravity.CENTER);
        GradientDrawable logoBg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{getColor(R.color.logo_start), getColor(R.color.logo_end)});
        logoBg.setCornerRadius(dp(16));
        logo.setBackground(logoBg);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(54), dp(54));
        logoLp.rightMargin = dp(13);
        row.addView(logo, logoLp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView title = makeText("TBe+ 自动阅读", 23, R.color.text_main, true);
        texts.addView(title);
        TextView sub = makeText("自动打开「我的未读」· 滑到底部 · 自动点赞", 12, R.color.text_sub, false);
        sub.setPadding(0, dp(3), 0, 0);
        texts.addView(sub);
        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    private void addHelpItem(LinearLayout parent, String num, String text) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(9), 0, 0);
        TextView n = makeText(num, 12, R.color.primary, true);
        n.setGravity(Gravity.CENTER);
        n.setBackground(roundBg(getColor(R.color.primary_soft), dp(12), 0, 0));
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(dp(22), dp(22));
        nlp.rightMargin = dp(9);
        nlp.topMargin = dp(1);
        row.addView(n, nlp);
        TextView t = makeText(text, 13, R.color.text_body, false);
        t.setLineSpacing(dp(3), 1f);
        row.addView(t, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        parent.addView(row);
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(15), dp(16), dp(15));
        c.setBackground(roundBg(getColor(R.color.surface), dp(18), dp(1), getColor(R.color.line)));
        return c;
    }

    private TextView makeText(String s, float sp, int colorRes, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(getColor(colorRes));
        if (bold) tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return tv;
    }

    private TextView makePill(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tv.setPadding(dp(10), dp(4), dp(10), dp(4));
        tv.setGravity(Gravity.CENTER);
        return tv;
    }

    private void stylePill(TextView pill, String text, int textColor, int bgColor) {
        pill.setText(text);
        pill.setTextColor(textColor);
        pill.setBackground(roundBg(bgColor, dp(20), 0, 0));
    }

    private TextView makeSmallOutlineButton(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTextColor(getColor(R.color.primary));
        tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tv.setPadding(dp(10), dp(5), dp(10), dp(5));
        tv.setBackground(roundBg(getColor(R.color.primary_soft), dp(12), 0, 0));
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    private TextView makeModeButton(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(8), dp(9), dp(8), dp(9));
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    private LinearLayout.LayoutParams modeBtnLp(boolean first) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        if (first) lp.rightMargin = dp(5);
        else lp.leftMargin = dp(5);
        return lp;
    }

    private void styleModeButton(TextView tv, boolean selected) {
        if (tv == null) return;
        if (selected) {
            tv.setTextColor(getColor(R.color.on_btn_primary));
            tv.setBackground(roundBg(getColor(R.color.primary), dp(14), 0, 0));
        } else {
            tv.setTextColor(getColor(R.color.text_sub));
            tv.setBackground(roundBg(getColor(R.color.primary_soft), dp(14), 0, 0));
        }
    }

    private void switchMode(boolean accessibility) {
        if (RuntimeState.running) {
            Toast.makeText(this, "请先停止当前运行，再切换模式", Toast.LENGTH_SHORT).show();
            return;
        }
        Prefs.setAccessibilityMode(accessibility);
        RuntimeState.log(accessibility ? "已切换到无障碍模式（无障碍点「新闻」+ LSPosed 脚本翻页点赞）"
                : "已切换到 LSPosed 模块模式");
        updateUi();
    }

    private TextView makeTextButton(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTextColor(getColor(R.color.primary));
        tv.setPadding(dp(9), dp(4), dp(4), dp(4));
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    private View divider(int top, int bottom) {
        View v = new View(this);
        v.setBackgroundColor(getColor(R.color.line));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.7f)));
        lp.topMargin = top;
        lp.bottomMargin = bottom;
        v.setLayoutParams(lp);
        return v;
    }

    private GradientDrawable roundBg(int color, int radius, int strokeWidth, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(color);
        g.setCornerRadius(radius);
        if (strokeWidth > 0) g.setStroke(strokeWidth, strokeColor);
        return g;
    }

    private LinearLayout.LayoutParams lpMatchWrap(int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(left, top, right, bottom);
        return lp;
    }

    private LinearLayout.LayoutParams lpMatchHeight(int height, int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, height);
        lp.setMargins(left, top, right, bottom);
        return lp;
    }

    // ====================== 交互与状态 ======================

    private boolean isAccessibilityEnabled() {
        try {
            AccessibilityManager am = (AccessibilityManager) getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am == null) return false;
            List<AccessibilityServiceInfo> enabled = am.getEnabledAccessibilityServiceList(
                    AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
            String prefix = getPackageName() + "/";
            for (AccessibilityServiceInfo info : enabled) {
                if (info.getId() != null && info.getId().startsWith(prefix)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private void openAccessibilitySettings() {
        try {
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            Toast.makeText(this, "请在无障碍列表中找到「TBe+ 自动阅读」并开启", Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开系统无障碍设置：" + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void onPrimaryClicked() {
        if (RuntimeState.running) {
            startRetryToken++;
            pendingRunId = "";
            AutoReadAccessibilityService.requestStop(this, "用户停止");
            if (RuntimeState.mode == RuntimeState.MODE_MODULE || ModuleBridge.isConnected()) {
                ModuleBridge.stop(this);
                RuntimeState.log("已向 LSPosed 模块发送停止指令");
            } else {
                RuntimeState.setRunning(false);
            }
            return;
        }
        if (Prefs.accessibilityMode()) {
            if (!isAccessibilityEnabled()) {
                RuntimeState.log("无障碍模式需要先开启「TBe+ 自动阅读」无障碍服务");
                Toast.makeText(this, "请先开启「TBe+ 自动阅读」无障碍服务", Toast.LENGTH_LONG).show();
                openAccessibilitySettings();
                return;
            }
            if (AutoReadAccessibilityService.getInstance() == null) {
                RuntimeState.log("无障碍服务已开启但尚未连接，请稍等 1～2 秒再点开始");
                Toast.makeText(this, "无障碍服务正在连接，请稍等再试", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        if (tryStartModuleOrExplain()) {
            return;
        }
        // 模块可能因 TBe+ 被划掉而暂时离线：先发 PING，再拉起 TBe+ 激活模块并复查一次
        RuntimeState.log("正在检测 LSPosed 模块…");
        RuntimeState.setStatus("正在检测 LSPosed 模块…");
        ModuleBridge.ping(this);
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (RuntimeState.running) return;
            if (tryStartModuleOrExplain()) return;
            Intent launch = getPackageManager().getLaunchIntentForPackage(AutoReadAccessibilityService.TARGET_PKG);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                try { startActivity(launch); } catch (Throwable ignored) {}
            }
            probeModule(30, 800);
        }, 550);
    }

    private void probeModule(int attemptsLeft, long intervalMs) {
        ModuleBridge.ping(this);
        if (attemptsLeft == 20 || attemptsLeft == 10) {
            RuntimeState.log("仍在等待 LSPosed 模块启动（TBe+ 冷启动可能较慢）…");
        }
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (RuntimeState.running) return;
            if (tryStartModuleOrExplain()) return;
            if (attemptsLeft > 0) {
                probeModule(attemptsLeft - 1, intervalMs);
                return;
            }
            RuntimeState.log("未检测到可用的 LSPosed 模块（v" + ModuleProtocol.MODULE_VERSION
                    + "）。请确认 LSPosed 已启用本模块并勾选 TBe+，然后到 设置→应用→TBe+→强行停止 后重试");
            RuntimeState.running = false;
            RuntimeState.mode = RuntimeState.MODE_NONE;
            RuntimeState.status = "未检测到 LSPosed 模块：请启用模块并强行停止 TBe+ 后重试";
            RuntimeState.notifyListeners();
        }, intervalMs);
    }

    private boolean tryStartModuleOrExplain() {
        if (ModuleBridge.isReady()) {
            startModuleFlow();
            return true;
        }
        if (ModuleBridge.isConnected() && !ModuleBridge.isCurrentVersion()) {
            showModuleRestartNeeded();
            return true;
        }
        return false;
    }

    private void showModuleRestartNeeded() {
        String v = ModuleBridge.version();
        RuntimeState.log("TBe+ 里仍是旧版模块（v" + (v == null || v.isEmpty() ? "?" : v)
                + "），需要强行停止 TBe+ 或重启手机后才会加载新版");
        RuntimeState.setStatus("模块待重启：请到 设置→应用→TBe+→强行停止 后再试");
        Toast.makeText(this,
                "TBe+ 里还是旧版模块。请到 设置→应用→TBe+→强行停止（或重启手机），再重新打开本应用。",
                Toast.LENGTH_LONG).show();
        updateUi();
    }

    private void startModuleFlow() {
        if (!ModuleBridge.isReady()) {
            showModuleRestartNeeded();
            return;
        }
        if (RuntimeState.running) return;
        final boolean accessibilityMode = Prefs.accessibilityMode();
        if (accessibilityMode) {
            if (!isAccessibilityEnabled()) {
                RuntimeState.log("无障碍模式需要先开启「TBe+ 自动阅读」无障碍服务");
                Toast.makeText(this, "请先开启「TBe+ 自动阅读」无障碍服务", Toast.LENGTH_LONG).show();
                openAccessibilitySettings();
                return;
            }
            if (AutoReadAccessibilityService.getInstance() == null) {
                RuntimeState.log("无障碍服务尚未连接，请稍等 1～2 秒再试");
                Toast.makeText(this, "无障碍服务正在连接，请稍等再试", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        Prefs.setRunRequested(false);
        RuntimeState.clearLogs();
        lastLogShown = "";
        ackLoggedRunId = "";
        RuntimeState.startModuleRun();
        if (accessibilityMode) {
            RuntimeState.log("使用无障碍模式启动自动阅读：无障碍点首页「新闻」，LSPosed 脚本翻看未读并点赞");
        } else {
            RuntimeState.log("使用 LSPosed 模块模式启动自动阅读");
        }
        pendingRunId = String.valueOf(System.currentTimeMillis());
        final String rid = pendingRunId;
        final int token = ++startRetryToken;
        Intent launch = getPackageManager().getLaunchIntentForPackage(AutoReadAccessibilityService.TARGET_PKG);
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            try {
                startActivity(launch);
            } catch (Throwable t) {
                RuntimeState.log("拉起 TBe+ 失败：" + t.getMessage() + "（请手动切过去）");
            }
        } else {
            RuntimeState.log("未找到 TBe+（" + AutoReadAccessibilityService.TARGET_PKG + "），请确认已安装");
        }
        if (accessibilityMode) {
            AutoReadAccessibilityService.requestClickNewsOnce(this);
        }
        new Handler(Looper.getMainLooper()).postDelayed(() -> sendStartWithRetry(rid, token, 0), 700);
    }

    /**
     * 向 TBe+ 里的模块下发开始指令，并在没收到模块状态回应时用同一个 runId 重发。
     * 模块对同一个 runId 的重复 START 是幂等的，因此不会重开脚本。
     */
    private void sendStartWithRetry(String rid, int token, int attempt) {
        if (token != startRetryToken || !RuntimeState.running || !rid.equals(pendingRunId)) return;
        if (ModuleBridge.isConnected() && !ModuleBridge.isCurrentVersion()) {
            startRetryToken++;
            pendingRunId = "";
            RuntimeState.running = false;
            showModuleRestartNeeded();
            return;
        }
        if (ModuleBridge.isStartAcked(rid)) {
            if (!rid.equals(ackLoggedRunId)) {
                ackLoggedRunId = rid;
                RuntimeState.log("LSPosed 模块已确认开始指令");
                updateUi();
            }
            return;
        }
        final boolean assist = Prefs.accessibilityMode();
        if (attempt == 0) {
            ModuleBridge.start(this, rid, Prefs.maxArticles(), Prefs.maxScrolls(), Prefs.scrollDelay(), assist);
            if (assist) RuntimeState.log("已向 LSPosed 模块发送开始指令（无障碍模式：等待无障碍点「新闻」后注入翻页/点赞脚本）");
            else RuntimeState.log("已向 LSPosed 模块发送开始指令（模块将自行进入 TBe+「新闻」页，无需无障碍）");
        } else {
            if (attempt == 2 || attempt == 6 || attempt == 12 || attempt == 22) {
                RuntimeState.log("LSPosed 模块尚未应答开始指令，第 " + (attempt + 1) + " 次重发…");
            }
            ModuleBridge.start(this, rid, Prefs.maxArticles(), Prefs.maxScrolls(), Prefs.scrollDelay(), assist);
        }
        if (attempt >= 35) {
            RuntimeState.log("LSPosed 模块始终没有应答开始指令。请到 LSPosed 确认模块已启用并勾选 TBe+，再强行停止 TBe+ 后重新打开本应用");
            RuntimeState.running = false;
            RuntimeState.status = "模块未应答开始指令：请强行停止 TBe+ 或重启手机后重试";
            RuntimeState.notifyListeners();
            return;
        }
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (token != startRetryToken || !RuntimeState.running || !rid.equals(pendingRunId)) return;
            if (ModuleBridge.isStartAcked(rid)) {
                if (!rid.equals(ackLoggedRunId)) {
                    ackLoggedRunId = rid;
                    RuntimeState.log("LSPosed 模块已确认开始指令");
                    updateUi();
                }
                return;
            }
            sendStartWithRetry(rid, token, attempt + 1);
        }, 1400);
    }

    private void startAccessibilityFlow() {
        if (!isAccessibilityEnabled()) {
            RuntimeState.setStatus("请先开启无障碍服务，或启用 LSPosed 模块");
            Toast.makeText(this, "请先开启「TBe+ 自动阅读」的无障碍服务，或在 LSPosed 中启用本模块", Toast.LENGTH_LONG).show();
            openAccessibilitySettings();
            return;
        }
        if (AutoReadAccessibilityService.getInstance() == null) {
            Toast.makeText(this, "无障碍服务还未就绪，请稍等 2 秒再试", Toast.LENGTH_LONG).show();
            RuntimeState.log("无障碍服务尚未连接，请关闭再重新打开无障碍开关");
            return;
        }
        RuntimeState.clearLogs();
        lastLogShown = "";
        Prefs.setRunRequested(true);
        AutoReadAccessibilityService.requestStart(this);
        Intent launch = getPackageManager().getLaunchIntentForPackage(AutoReadAccessibilityService.TARGET_PKG);
        if (launch == null) {
            Toast.makeText(this, "未找到 TBe+（" + AutoReadAccessibilityService.TARGET_PKG + "）", Toast.LENGTH_LONG).show();
            AutoReadAccessibilityService.requestStop(this, "未安装 TBe+");
            return;
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            startActivity(launch);
        } catch (Throwable t) {
            Toast.makeText(this, "无法自动打开 TBe+，请手动切换过去", Toast.LENGTH_LONG).show();
            RuntimeState.log("自动拉起 TBe+ 失败：" + t.getMessage() + "（请手动切换过去）");
        }
    }

    private void copyLogs() {
        String text = RuntimeState.logsText();
        if (TextUtils.isEmpty(text)) {
            Toast.makeText(this, "暂无日志", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("TBe+ 自动阅读日志", text));
            Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onStateChanged() {
        runOnUiThread(this::updateUi);
    }

    private void updateUi() {
        boolean running = RuntimeState.running;
        // 运行期间本应用窗口也保持亮屏；TBe+ 前台窗口的保持亮屏由模块内 Hook 设置
        if (running) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        boolean moduleConnected = ModuleBridge.isConnected();
        boolean moduleReady = moduleConnected && ModuleBridge.isCurrentVersion();

        if (pillModule != null) {
            if (moduleReady) {
                stylePill(pillModule, "已连接", getColor(R.color.green), getColor(R.color.green_bg));
            } else if (moduleConnected) {
                stylePill(pillModule, "需重启 TBe+", getColor(R.color.red), getColor(R.color.red_bg));
            } else {
                stylePill(pillModule, "未连接", getColor(R.color.red), getColor(R.color.red_bg));
            }
        }

        boolean accessibilityMode = Prefs.accessibilityMode();
        boolean a11yEnabled = isAccessibilityEnabled();
        boolean a11yConnected = AutoReadAccessibilityService.getInstance() != null;
        if (pillService != null) {
            if (a11yConnected) {
                stylePill(pillService, "已连接", getColor(R.color.green), getColor(R.color.green_bg));
            } else if (a11yEnabled) {
                stylePill(pillService, "已开启", getColor(R.color.primary), getColor(R.color.primary_soft));
            } else {
                stylePill(pillService, "未开启", getColor(R.color.red), getColor(R.color.red_bg));
            }
        }
        if (btnServiceSettings != null) {
            btnServiceSettings.setText(a11yEnabled ? "设置" : "去开启");
        }
        styleModeButton(btnModeModule, !accessibilityMode);
        styleModeButton(btnModeAccessibility, accessibilityMode);

        if (running) {
            String runLabel = accessibilityMode ? "无障碍模式运行中"
                    : (RuntimeState.mode == RuntimeState.MODE_MODULE ? "模块运行中" : "运行中");
            stylePill(pillRun, runLabel, getColor(R.color.primary), getColor(R.color.primary_soft));
            btnPrimary.setText("停止自动阅读");
            btnPrimary.setBackgroundResource(R.drawable.bg_btn_danger);
        } else {
            stylePill(pillRun, "空闲", getColor(R.color.pill_idle_text), getColor(R.color.pill_idle_bg));
            btnPrimary.setText("开始自动阅读");
            btnPrimary.setBackgroundResource(R.drawable.bg_btn_primary);
            btnPrimary.setAlpha(moduleReady ? 1f : 0.92f);
        }

        if (running) {
            tvStats.setText("已读 " + RuntimeState.readCount + " 篇 · 已点赞 " + RuntimeState.likeCount + " 篇"
                    + (RuntimeState.failedLikeCount > 0 ? " · 未确认 " + RuntimeState.failedLikeCount + " 篇" : ""));
        } else if (RuntimeState.readCount > 0 || RuntimeState.status.startsWith("已完成") || RuntimeState.status.startsWith("已停止")) {
            tvStats.setText("本次：已读 " + RuntimeState.readCount + " 篇 · 已点赞 " + RuntimeState.likeCount + " 篇");
        } else if (moduleConnected && !moduleReady) {
            tvStats.setText("模块待重启：请强行停止 TBe+ 后重新打开本应用");
        } else if (moduleReady && accessibilityMode && a11yEnabled && a11yConnected) {
            tvStats.setText("无障碍模式已就绪（无障碍点「新闻」+ LSPosed v" + ModuleBridge.version() + " 脚本）");
        } else if (moduleReady && accessibilityMode) {
            tvStats.setText("请先到系统设置开启本应用的无障碍服务");
        } else if (moduleReady) {
            tvStats.setText("LSPosed 模块已就绪（v" + ModuleBridge.version() + "），可以开始");
        } else {
            tvStats.setText("LSPosed 模块未就绪：请启用模块并强行停止 TBe+");
        }
        tvStatusDetail.setText(RuntimeState.status == null ? "" : RuntimeState.status);
        tvStatusDetail.setVisibility(TextUtils.isEmpty(RuntimeState.status) ? View.GONE : View.VISIBLE);

        String logs = RuntimeState.logsText();
        if (!logs.equals(lastLogShown)) {
            lastLogShown = logs;
            tvLog.setText(logs.isEmpty() ? "暂无日志。点击开始后，这里会显示每一步的执行情况。" : logs);
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    // ====================== 步进设置行 ======================

    private class StepperRow extends LinearLayout {
        private final int step;
        private final int min;
        private final int max;
        private int value;
        private final Formatter formatter;
        private final IntConsumer onChange;
        private final TextView valueView;

        StepperRow(String label, String sub, int value, int min, int max, int step,
                   Formatter formatter, IntConsumer onChange) {
            super(MainActivity.this);
            this.step = step;
            this.min = min;
            this.max = max;
            this.value = value;
            this.formatter = formatter;
            this.onChange = onChange;
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(0, dp(10), 0, dp(10));

            LinearLayout left = new LinearLayout(MainActivity.this);
            left.setOrientation(VERTICAL);
            TextView l = makeText(label, 14, R.color.text_main, true);
            left.addView(l);
            TextView s = makeText(sub, 11, R.color.text_sub, false);
            s.setPadding(0, dp(2), 0, 0);
            left.addView(s);
            addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            LinearLayout right = new LinearLayout(MainActivity.this);
            right.setOrientation(HORIZONTAL);
            right.setGravity(Gravity.CENTER_VERTICAL);

            TextView minus = makeStepButton("−");
            minus.setOnClickListener(v -> change(-step));
            right.addView(minus);

            valueView = makeText("", 14, R.color.primary, true);
            valueView.setGravity(Gravity.CENTER);
            valueView.setSingleLine(true);
            right.addView(valueView, new LinearLayout.LayoutParams(dp(68), dp(34)));

            TextView plus = makeStepButton("+");
            plus.setOnClickListener(v -> change(step));
            right.addView(plus);

            addView(right, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            render();
        }

        private TextView makeStepButton(String s) {
            TextView b = new TextView(MainActivity.this);
            b.setText(s);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
            b.setTextColor(getColor(R.color.primary));
            b.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            b.setGravity(Gravity.CENTER);
            b.setBackground(roundBg(getColor(R.color.primary_soft), dp(17), 0, 0));
            b.setClickable(true);
            b.setFocusable(true);
            b.setLayoutParams(new LinearLayout.LayoutParams(dp(34), dp(34)));
            return b;
        }

        private void change(int delta) {
            int nv = Math.max(min, Math.min(max, value + delta));
            if (nv == value) return;
            value = nv;
            render();
            if (onChange != null) onChange.accept(value);
        }

        private void render() {
            valueView.setText(formatter.format(value));
        }
    }

    private interface Formatter {
        String format(int v);
    }

    private interface IntConsumer {
        void accept(int v);
    }
}