package io.github.wumisc.tbeaautoread;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 接收 TBe+ 进程内 LSPosed 模块发回的心跳、进度与日志。
 */
public class ModuleStatusReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ModuleProtocol.ACTION_STATUS.equals(intent.getAction())) return;
        ModuleBridge.onModuleStatus(context, intent);
    }
}