# GnssCrashGuard

独立 LSPosed Legacy 模块（`com.air.gnssguard`），守护 `system_server` 里的原生 GNSS 统计方法，防止设备因 `GnssMetrics` 访问空载波频率数组越界而整机软重启。

## 为什么需要它

在部分 HyperOS / Android 17 机型（实测小米 11 青春版 `renoir`，HyperOS `OS4.0.0.9.XPCCNXM` / Android 17）上，`/data/system/dropbox/system_server_crash@*` 会出现以下两类同根崩溃栈：

**A. 原生 AOSP GNSS 统计路径（`services.jar`，v1.0 已覆盖）**

```text
java.lang.ArrayIndexOutOfBoundsException: length=0; index=0
    at android.location.GnssStatus.getCarrierFrequencyHz(GnssStatus.java:...)
    at com.android.server.location.gnss.GnssMetrics.logCn0L5(...)
    at com.android.server.location.gnss.GnssMetrics.logCn0(...)
```

**B. 小米 DFS 策略路径（`miui-services.jar`，v1.1 新增覆盖）**

```text
java.lang.ArrayIndexOutOfBoundsException: length=0; index=0
    at android.location.GnssStatus.getCarrierFrequencyHz(GnssStatus.java:370)
    at com.android.server.location.gnss.dfs.GnssDfsManagerImpl.handleSvStatus(GnssDfsManagerImpl.java:265)
    at com.android.server.location.gnss.dfs.GnssDfsManagerImpl.-$$Nest$mhandleSvStatus(GnssDfsManagerImpl.java:0)
    at com.android.server.location.gnss.dfs.GnssDfsManagerImpl$2.handleMessage(GnssDfsManagerImpl.java:153)
```

**归因结论**：两者同源，都是 ROM / 高通 GNSS HAL 原生缺陷——底层喂给框架的 `GnssStatus` 卫星数大于 0 但载波频率数组长度为 0，框架侧调 `getCarrierFrequencyHz(i)` 抛越界。实测在定位模块未挂 `system_server`（`system` 作用域已移除）时依然产生同栈崩溃。

**v1.1 修复说明（重要经验）**：v1.0 只钩了 AOSP 的 `GnssMetrics` 与 `GnssLocationProvider.handleReportSvStatus`，能拦住路径 A，但拦不住路径 B——`GnssDfsManagerImpl` 在 `miui-services.jar` 里，通过 `GnssDfsManagerImpl$1.onSatelliteStatusChanged` 发消息给自己的 **`$2` HandlerThread**，在其 `handleMessage` 里异步调用 `handleSvStatus`。外层 `handleReportSvStatus` 早已返回，异常在 DFS 自己的 Handler 线程里抛出。v1.1 直接把 `GnssDfsManagerImpl.handleSvStatus`（以及 `GnssMetrics.logSvStatus`）也纳入保护。实测拉起真实 GPS 会话时三条钩子同时拦截成功、`system_server` 进程不重启。

这类异常发生在 `Location` 交付之前，App 侧 Hook 管不到，`system_server` 内模块的 `afterHookedMethod` 也来不及拦截（原方法先执行就崩了）。

## 原理

只钩返回 `void` 的统计/上报入口（v1.1 共 5 个方法钩子）：

- `com.android.server.location.gnss.GnssMetrics`：`logCn0`、`logCn0L5`、`logSvStatus`
- `com.android.server.location.gnss.GnssLocationProvider`：`handleReportSvStatus`
- `com.android.server.location.gnss.dfs.GnssDfsManagerImpl`：`handleSvStatus`（HyperOS `miui-services.jar` 扩展；只做 L1/L5/B1/B2 信噪比均值与卫星数统计供 DFS 切频/省电策略用，不计算定位坐标）

在 `beforeHookedMethod` 中调用 `XposedBridge.invokeOriginalMethod` 执行原逻辑：正常时 `setResult(result)` 原样返回；一旦抛出 `Throwable`，写一条 `XposedBridge.log` 并 `param.setResult(null)` 提前返回，异常不会逃逸到系统服务主线程。`GnssStatus` 对象由调用方持有，跳过这一次统计日志对定位结果零影响。

实现注意点（源码 `Guard.java`）：

1. HyperOS 的 `system_server` 会被 LSPosed 依次回调 `android`、`com.android.providers.settings`、`com.android.server.telecom`，因此先用 `GnssMetrics` 类能否 `findClass` 定位目标进程，再要求 `packageName == "android"`，并用同进程 `synchronized + installedInProcess` 防重复装钩。
2. 日志走 `XposedBridge.log` 而非 `android.util.Log`——LSPosed 2.x 的 `modules_*.log` 只收录 `XposedBridge.log`。
3. `AndroidManifest.xml` 里 `xposedscope` 写 `android:value="system"`（分号分隔字符串，不是 resource 数组）。

## 安装与作用域

1. 从 [GnssCrashGuard v1.1 发布页](https://github.com/AIR-pixel/Locationmask/releases/tag/gnssguard-v1.1) 下载 `GnssCrashGuard-v1.1.apk` 并安装（v1.0 用户可直接覆盖安装，签名证书相同；注意必须用 v1.1 及以上版本才能覆盖 HyperOS DFS 崩溃路径）。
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
[GnssCrashGuard] v1.1 hooks installed count=5 pkg=android
```

若触发过拦截，还会出现：

```text
[GnssCrashGuard] swallowed in handleSvStatus: java.lang.ArrayIndexOutOfBoundsException: length=0; index=0
[GnssCrashGuard] swallowed in logCn0L5: java.lang.ArrayIndexOutOfBoundsException: length=0; index=0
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

不传 `--keystore` 时会在 `gnssguard/build/` 下自动生成临时测试密钥库。产物在 `gnssguard/build/outputs/GnssCrashGuard-v1.1.apk`。

### 方式二：Gradle

已作为 `:gnssguard` 子模块注册在根工程 `settings.gradle.kts` 中：

```bash
gradle :gnssguard:assembleRelease
```
