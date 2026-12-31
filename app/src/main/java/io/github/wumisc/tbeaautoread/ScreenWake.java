package io.github.wumisc.tbeaautoread;

import android.content.Context;
import android.os.PowerManager;

/** 本应用进程持有的屏幕唤醒锁，确保 TBe+ 前台窗口即使没有保持亮屏标志也不会息屏。 */
final class ScreenWake {
    private static PowerManager.WakeLock lock;

    private ScreenWake() {}

    @SuppressWarnings("deprecation")
    static synchronized void sync(Context ctx, boolean on) {
        if (ctx == null) return;
        try {
            if (on) {
                if (lock == null) {
                    PowerManager pm = (PowerManager) ctx.getApplicationContext()
                            .getSystemService(Context.POWER_SERVICE);
                    if (pm == null) return;
                    lock = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP, "tbeaautoread:screen");
                    lock.setReferenceCounted(false);
                }
                if (!lock.isHeld()) lock.acquire();
            } else if (lock != null && lock.isHeld()) {
                lock.release();
            }
        } catch (Throwable ignored) {}
    }
}
