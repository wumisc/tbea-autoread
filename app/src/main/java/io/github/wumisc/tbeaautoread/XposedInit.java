package io.github.wumisc.tbeaautoread;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed 模块入口：只注入 TBe+（com.alibaba.android.rimet.tbea）。
 */
public class XposedInit implements IXposedHookLoadPackage {
    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam == null || !ModuleProtocol.TARGET_PKG.equals(lpparam.packageName)) return;
        try {
            ModuleController.install(lpparam);
        } catch (Throwable t) {
            XposedBridge.log("TBeAutoModule: init failed " + t);
        }
    }
}