# GnssCrashGuard

独立 LSPosed Legacy 模块（`com.air.gnssguard`），守护 `system_server` 里的原生 GNSS 统计方法，防止设备因 `GnssMetrics` 访问空载波频率数组越界而整机软重启。

## 为什么需要它

在部分 HyperOS / Android 17 机型（实测小米 11 青春版 `renoir`，HyperOS `OS4.0.0.9.XPCCNXM` / Android 17）上，`/data/system/dropbox/system_server_crash@*` 会出现：

```text
java.lang.ArrayIndexOutOfBoundsException: length=0; index=0
    at android.location.GnssStatus.getCarrierFrequencyHz(GnssStatus.java:...)
    at com.android.server.location.gnss.GnssMetrics.logCn0L5(...)
    at com.android.server.location.gnss.GnssMetrics.logCn0(...)
```

**归因结论（已更正早期误判）**：这是 ROM / 高通 GNSS HAL 原生缺陷——底层喂给框架的卫星载波频率数组为空，`system_server` 自己调 `getCarrierFrequencyHz(0)` 抛越界。实测在 LocSpoof 的「系统框架」作用域已删除、`system_server` 内无任何定位模块钩子的情况下，dropbox 依然产生了新的同栈崩溃文件。

这类异常属于 `Location` 序列化之前的路径，App 侧 Hook 管不到，`system_server` 内模块的 `afterHookedMethod` 也来不及拦截（原方法先执行就崩了）。

## 原理

只钩三个入口（均返回 `void`）：

- `com.android.server.location.gnss.GnssMetrics.logCn0`
- `com.android.server.location.gnss.GnssMetrics.logCn0L5`
- `com.android.server.location.gnss.GnssLocationProvider.handleReportSvStatus`

在 `beforeHookedMethod` 中调用 `XposedBridge.invokeOriginalMethod` 执行原逻辑：正常时 `setResult(result)` 原样返回；一旦抛出 `Throwable`，写一条 `XposedBridge.log` 并 `param.setResult(null)` 提前返回，异常不会逃逸到系统服务主线程。`GnssStatus` 对象由调用方持有，跳过这一次统计日志对定位结果零影响。

实现注意点（源码 `Guard.java`）：

1. HyperOS 的 `system_server` 会被 LSPosed 依次回调 `android`、`com.android.providers.settings`、`com.android.server.telecom`，因此先用 `GnssMetrics` 类能否 `findClass` 定位目标进程，再要求 `packageName == "android"`，并用同进程 `synchronized + installedInProcess` 防重复装钩。
2. 日志走 `XposedBridge.log` 而非 `android.util.Log`——LSPosed 2.x 的 `modules_*.log` 只收录 `XposedBridge.log`。
3. `AndroidManifest.xml` 里 `xposedscope` 写 `android:value="system"`（分号分隔字符串，不是 resource 数组）。

## 安装与作用域

1. 从 [GnssCrashGuard v1.0 发布页](https://github.com/AIR-pixel/Locationmask/releases/tag/gnssguard-v1.0) 下载 `GnssCrashGuard-v1.0.apk` 并安装（页面上的 `/releases/latest` 默认留给主程序 locationmask，防崩模块请进此 tag 页下载）。
2. 在 LSPosed 管理器中启用 `GnssCrashGuard`。
3. 作用域**只勾「系统框架 / Android 系统」（`system`）**，不要勾普通应用（对普通 App 没用）。
4. 重启手机。

安装后若还要开启定位模块自身的系统层钩子（例如带 `SystemHooks` 的 LocSpoof 构建），可同时勾选 `com.air.locspoof` 的「系统框架」作用域——`GnssCrashGuard` 会把原生 GNSS 越界挡掉。

## 验证是否生效

```bash
adb shell "su -c 'grep -h GnssCrashGuard $(ls -t /data/adb/lspd/log/modules_*.log | head -1)'"
```

正常应看到（只需出现一次 `hooks installed`）：

```text
[GnssCrashGuard] hooks installed count=3 pkg=android
```

若触发过拦截，还会出现：

```text
[GnssCrashGuard] swallowed in logCn0: java.lang.ArrayIndexOutOfBoundsException: length=0; index=0
```

> 注意：logcat 里搜不到不代表没生效（模块走 `XposedBridge.log` 落盘，不走 logcat；部分机器 logd 被其他 Zygisk 模块重启还会丢 logcat）。

## 回滚

在 LSPosed 管理器关闭 `GnssCrashGuard` 开关（或直接 `pm uninstall com.air.gnssguard`）后重启手机即可，不会留下任何残留配置。

## 从源码构建

### 方式一：无 Gradle 独立构建（推荐）

依赖 JDK 17/21 和本机 Android SDK（build-tools + platform android-35），纯 Python 脚本完成 `javac` → `d8` → `aapt` → `zipalign` → `apksigner`（纯 v2 签名），Xposed 桩类只参与编译不进 APK：

```bash
python gnssguard/build.py --keystore your.keystore --storepass 密码 --keypass 密码
```

不传 `--keystore` 时会在 `gnssguard/build/` 下自动生成临时测试密钥库。产物在 `gnssguard/build/outputs/GnssCrashGuard-v1.0.apk`。

### 方式二：Gradle

已作为 `:gnssguard` 子模块注册在根工程 `settings.gradle.kts` 中：

```bash
gradle :gnssguard:assembleRelease
```
