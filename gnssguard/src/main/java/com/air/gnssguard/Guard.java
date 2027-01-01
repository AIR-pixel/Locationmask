package com.air.gnssguard;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import java.lang.reflect.Member;
import java.lang.reflect.Method;

/**
 * 守护 system_server 中原生 GNSS 统计方法，防止高通 HAL 上报空卫星/空载波数组时
 * 触发 GnssStatus.getCarrierFrequencyHz 越界（ArrayIndexOutOfBoundsException）而软重启。
 *
 * 只钩 GnssMetrics.logCn0 / logCn0L5 与 GnssLocationProvider.handleReportSvStatus。
 * 正常路径调用 invokeOriginalMethod 原样返回；抛异常时吞掉并 setResult(null)（三者均为 void）。
 */
public class Guard implements IXposedHookLoadPackage {
    private static boolean installedInProcess = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam == null || lpparam.packageName == null || lpparam.classLoader == null) {
            return;
        }
        // HyperOS 的 system_server 内还会收到 com.android.providers.settings /
        // com.android.server.telecom 等包名回调，必须按类存在性判断并在同进程只装一次。
        synchronized (Guard.class) {
            if (installedInProcess) {
                return;
            }
            try {
                XposedHelpers.findClass("com.android.server.location.gnss.GnssMetrics", lpparam.classLoader);
            } catch (Throwable t) {
                return;
            }
            if (!"android".equals(lpparam.packageName)) {
                return;
            }

            int count = 0;
            count += hookByNames(lpparam.classLoader,
                    "com.android.server.location.gnss.GnssMetrics",
                    new String[]{"logCn0", "logCn0L5"});
            count += hookByNames(lpparam.classLoader,
                    "com.android.server.location.gnss.GnssLocationProvider",
                    new String[]{"handleReportSvStatus"});
            installedInProcess = true;
            XposedBridge.log("[GnssCrashGuard] hooks installed count=" + count
                    + " pkg=" + lpparam.packageName);
        }
    }

    private int hookByNames(ClassLoader cl, String className, String[] names) {
        int count = 0;
        try {
            Class<?> clazz = XposedHelpers.findClass(className, cl);
            for (Method m : clazz.getDeclaredMethods()) {
                for (String name : names) {
                    if (name.equals(m.getName())) {
                        final Member target = m;
                        try {
                            XposedBridge.hookMethod(target, new XC_MethodHook() {
                                @Override
                                protected void beforeHookedMethod(MethodHookParam param) {
                                    try {
                                        Object result = XposedBridge.invokeOriginalMethod(
                                                target, param.thisObject, param.args);
                                        param.setResult(result);
                                    } catch (Throwable t) {
                                        XposedBridge.log("[GnssCrashGuard] swallowed in "
                                                + target.getName() + ": " + t);
                                        param.setResult(null);
                                    }
                                }
                            });
                            count++;
                        } catch (Throwable t) {
                            XposedBridge.log(t);
                            XposedBridge.log("[GnssCrashGuard] hook failed " + target.getName());
                        }
                    }
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
        return count;
    }
}
