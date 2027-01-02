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
 * 覆盖（均返回 void）：
 * - GnssMetrics: logCn0 / logCn0L5 / logSvStatus
 * - GnssLocationProvider: handleReportSvStatus
 * - HyperOS GnssDfsManagerImpl: handleSvStatus（miui-services.jar，独立 HandlerThread 异步回调，v1.1 补齐）
 *
 * 正常路径调用 invokeOriginalMethod 原样返回；抛异常时吞掉并 setResult(null)。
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
            if (!"android".equals(lpparam.packageName)) {
                return;
            }
            ClassLoader cl = lpparam.classLoader;
            Class<?> gm = findClassSafe("com.android.server.location.gnss.GnssMetrics", cl);
            if (gm == null) {
                return;
            }

            int count = 0;
            count += hookClass(gm, "GnssMetrics", new String[]{"logCn0", "logCn0L5", "logSvStatus"});
            count += hookClass(
                    findClassSafe("com.android.server.location.gnss.GnssLocationProvider", cl),
                    "GnssLocationProvider", new String[]{"handleReportSvStatus"});
            // HyperOS 扩展在 miui-services.jar 中：GnssDfsManagerImpl.handleSvStatus 通过
            // $2 HandlerThread 延迟/异步处理卫星状态，钩外层 handleReportSvStatus 挡不住这里的异常。
            // 该方法只做 L1/L5 等信噪比均值与卫星数统计供 DFS 策略使用，不计算定位坐标。
            count += hookClass(
                    findClassSafe("com.android.server.location.gnss.dfs.GnssDfsManagerImpl", cl),
                    "GnssDfsManagerImpl", new String[]{"handleSvStatus"});

            if (count > 0) {
                installedInProcess = true;
            }
            XposedBridge.log("[GnssCrashGuard] v1.1 hooks installed count=" + count
                    + " pkg=" + lpparam.packageName);
        }
    }

    private Class<?> findClassSafe(String name, ClassLoader primary) {
        ClassLoader[] loaders = new ClassLoader[]{primary, Guard.class.getClassLoader(), ClassLoader.getSystemClassLoader(), null};
        for (ClassLoader loader : loaders) {
            try {
                if (loader != null) {
                    return XposedHelpers.findClass(name, loader);
                } else {
                    Class<?> c = Class.forName(name, false, null);
                    if (c != null) {
                        return c;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            return Class.forName(name);
        } catch (Throwable t) {
            return null;
        }
    }

    private int hookClass(Class<?> clazz, String tagName, String[] names) {
        int count = 0;
        if (clazz == null) {
            XposedBridge.log("[GnssCrashGuard] target class not found: " + tagName);
            return 0;
        }
        try {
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
                                        Throwable cause = (t instanceof java.lang.reflect.InvocationTargetException
                                                && t.getCause() != null) ? t.getCause() : t;
                                        XposedBridge.log("[GnssCrashGuard] swallowed in "
                                                + target.getName() + ": " + cause);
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
