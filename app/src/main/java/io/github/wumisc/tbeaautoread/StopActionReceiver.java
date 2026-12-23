package io.github.wumisc.tbeaautoread;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class StopActionReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        AutoReadAccessibilityService.requestStop(context, "用户从通知栏停止");
    }
}