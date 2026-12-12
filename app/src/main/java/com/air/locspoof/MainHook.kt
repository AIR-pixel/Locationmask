package com.air.locspoof

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * Xposed 模块入口（`assets/xposed_init`）。
 *
 * **硬性安全护栏：代码层明确拒绝注入 `system_server` / `android` / `com.android.phone`。**
 *
 * 即使旧版升级残留了 LSPosed 数据库里的 `system` 作用域，或用户误勾了「系统框架」，
 * 模块也会在这里直接跳过，不会再引发 Android 17 上 `GnssMetrics` 越界或
 * zygote FD 校验导致的 runtime restart / fastboot 循环。
 */
class MainHook : IXposedHookLoadPackage, IXposedHookZygoteInit {

    companion object {
        private val SYSTEM_SKIP_PKGS = setOf(
            "android",
            "system",
            "com.android.phone",
            "com.android.systemui",
        )
    }

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        log("initZygote, path=${startupParam.modulePath}")
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName in SYSTEM_SKIP_PKGS || lpparam.processName == "system_server") {
            log("skip system process (${lpparam.packageName}/${lpparam.processName}) — App-only architecture")
            return
        }
        AppHooks.install(lpparam)
    }

    private fun log(s: String) = XposedBridge.log("[locationmask] $s")
}
