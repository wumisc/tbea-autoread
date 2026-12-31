package io.github.wumisc.tbeaautoread;

/**
 * App 进程与 TBe+ 进程内 LSPosed 模块之间的广播协议。
 */
public final class ModuleProtocol {
    public static final String TARGET_PKG = "com.alibaba.android.rimet.tbea";
    public static final String SELF_PKG = "io.github.wumisc.tbeaautoread";

    public static final String ACTION_PING = "io.github.wumisc.tbeaautoread.action.PING";
    public static final String ACTION_START = "io.github.wumisc.tbeaautoread.action.START";
    public static final String ACTION_STOP = "io.github.wumisc.tbeaautoread.action.STOP";
    public static final String ACTION_STATUS = "io.github.wumisc.tbeaautoread.action.MODULE_STATUS";

    public static final String EXTRA_ALIVE = "alive";
    public static final String EXTRA_MODULE_VERSION = "module_version";
    public static final String EXTRA_BOOT_ID = "boot_id";
    public static final String EXTRA_HAS_STATE = "has_state";
    public static final String EXTRA_PHASE = "phase";
    public static final String EXTRA_STATUS = "status";
    public static final String EXTRA_READ = "read";
    public static final String EXTRA_LIKED = "liked";
    public static final String EXTRA_FAILED = "failed";
    public static final String EXTRA_CURRENT = "current";
    public static final String EXTRA_NEW_LOGS = "new_logs";
    public static final String EXTRA_LOG_HISTORY = "log_history";
    public static final String EXTRA_RUN_ID = "run_id";

    public static final String EXTRA_MAX_ARTICLES = "max_articles";
    public static final String EXTRA_MAX_SCROLLS = "max_scrolls";
    public static final String EXTRA_SCROLL_DELAY = "scroll_delay";
    public static final String EXTRA_ACCESSIBILITY_ASSIST = "accessibility_assist";

    public static final String MODULE_VERSION = "14";

    private ModuleProtocol() {}
}