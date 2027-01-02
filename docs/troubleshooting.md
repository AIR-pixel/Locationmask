# 跨设备部署、排障与救砖手册

本文档汇总 Android 9–17 物理机、部分定制系统（含第三方移植包）以及**虚拟机环境**的部署要点、常见问题排查和 A/B 槽位救砖方法。

---

## 1. 各平台部署差异

| 平台 | Root 获取 | 推荐 Xposed 框架 | 注意事项 |
|---|---|---|---|
| **Android 15–17 物理机** | Magisk 27+ / KernelSU / APatch | Vector 2.x（开源）或 LSPosed 2.x | locationmask 0.5.0 无需勾「系统框架」；遇原生 GNSS 越界软重启或开启系统层注入时搭配 [GnssCrashGuard](../gnssguard/README.md)；Magisk 需开启 Zygisk 或使用 Zygisk Next |
| **Android 9–14 物理机** | Magisk 24+ | LSPosed 1.9.2 (Zygisk) | 轻量稳定，兼容性最好 |
| **部分定制系统 / 第三方移植包** | 同上，按 ROM 支持情况选择 | Vector 2.x 或 LSPosed 2.x | 移植包常见 Zygote FD 校验更严，务必只勾选目标 App 作用域；遇到反复软重启见第 5 节 |
| **虚拟机环境（推荐 Android 9 64-bit ROM）** | 虚拟机内 设置 → 开发者选项 → Root 开关 | 虚拟机工具箱内置 Xposed，或 LSPosed 1.9.2 | **务必关闭虚拟机自带的定位模拟功能**（设置 → 位置信息），否则容易与本模块互相覆盖导致难以排查 |
| **免 Root（LSPatch）** | 无 | — | 对主流 DEX 加固壳不可行（签名与 DEX 完整性校验会直接闪退） |

> 💡 **关于虚拟机环境**：较新的官方 ROM 镜像常出现「开机卡进度条」类问题，**Android 9.0 (64-bit) 镜像**最稳妥。locationmask `minSdk = 28` 且为纯 DEX 无 native 库，可直接安装运行。

---

## 2. 如何确认 Hook 已真正注入

### 方法 A：App 内一键验证（最快）

在 LSPosed 作用域勾选 `com.air.locspoof` 后，打开 locationmask → 写入目标坐标并打开开关 → 点击 **「验证定位」**：

```text
回包[实时] 39.908722, 116.397499
provider=gps  精度=5.0m  mock=否  卫星=12
✓ 已命中目标（偏差 1.2m）
```

> 看到微小的 1–2m 偏差属于正常的 **拟真 GPS 微漂移**（可在「策略 · 诊断」页关闭）。

### 方法 B：查看 LSPosed / Vector 模块日志

Xposed 日志不写 `logcat`，落盘路径在 `/data/adb/lspd/log/modules_*.log`。日志行前缀是模块内部的 `TAG` 常量（见 `AppHooks.kt` / `RouteService.kt` / `SensorHooks.kt`），按前缀过滤即可：

```bash
adb shell "su -c 'ls -t /data/adb/lspd/log/modules_*.log | head -1 | xargs grep -E \"\\[.+/App\\]\" | tail -n 30'"
```

正常注入日志应包含（`<TAG>` 为模块内部日志前缀）：

```text
[<TAG>/App] forged location getters (lastKnown overloads=...)
[<TAG>/App] hooked provider availability x...
[<TAG>/App] faked gnss status x...
[<TAG>/App] blocked raw gnss x..., hooked nmea x...
[<TAG>/App] hooked getCurrentLocation x...
[<TAG>/App] hooked requestLocationUpdates x...
[<TAG>/App] hooked wifi scan x...
[<TAG>/App] masked mock_location getters on Secure x...
[<TAG>/App] armed for <目标包名>
```

---

## 3. 常见失败模式对照表

| 现象 | 常见原因 | 解决方法 |
|---|---|---|
| 点击「验证定位」提示「✗ 未命中目标」 | 未在 LSPosed 启用模块，或未勾选 `com.air.locspoof` | 在管理器中启用模块、勾选 `com.air.locspoof` 与目标 App，然后强行停止（Force Stop）对应 App |
| 界面显示已生效，目标 App 仍显示真实位置 | ① 目标 App 未加入作用域；② 目标 App 未重启进程；③ 目标 App 走自研 WiFi 指纹但当前处于兼容放行模式 | 确认作用域已勾选 → Force Stop 目标 App → 在「策略 · 诊断」页将 WiFi 策略设为「严格屏蔽」或「虚拟 AP 伪装」 |
| 地图一直是灰色网格 | 设备未联网（瓦片来自在线地图服务 `webrd01.is.autonavi.com`） | 检查网络链路；定位模拟本身不依赖网络，离线可直接手填坐标或点「离线快捷城市」 |
| 小程序容器内的定位一直转圈或报「定位异常」 | 容器自研多源 LBS 在 WiFi / 基站被完全屏蔽后融合不出定位点 | 在「策略 · 诊断」页把**容器包名**加入「按包名兼容放行白名单」并保存；只放行容器，其余 App 保持严格屏蔽 |
| `adb install` 报错 `INSTALL_FAILED_USER_RESTRICTED` | 部分定制系统拦截 USB 安装 | `adb push locationmask.apk /data/local/tmp/` 后执行 `adb shell "su -c 'pm install -r -d /data/local/tmp/locationmask.apk'"` |
| 录制轨迹时没有步频 / 气压数据 | 设备没有对应传感器，或录制时未授予「身体活动」权限（`ACTIVITY_RECOGNITION`，API 29+） | 重新录制并在系统设置里给 locationmask 授予身体活动权限；无气压计的机型该字段留空，重演时按回放海拔换算标准大气压 |
| 重演时位置在动但计步为 0 | 录制阶段没采到计步事件（轨迹本身无步数），或轨迹是从 GPX 导入的 | 在轨迹库确认该轨迹「N 步」大于 0；GPX 导入的轨迹没有计步与气压，重演时步频按速度合成，需真实步数请重新实地录制 |
| 录制开始后定位仍是伪造坐标 | 录制服务没能拿到 Root，伪造总开关没被压成 0 | 停止录制，给 locationmask 授予 Root 后重新录制；录制期间「定位生效中」应显示为「录制真实轨迹中」 |
| 部分 App 闪退 | 加固壳检测到 Root / Xposed 框架或虚拟机环境 | 使用 Zygisk Next + Shamiko / Hide My Applist 做好环境隐藏；locationmask 已内置自身包名隐藏 |

---

## 4. 关于 `system` 作用域与离线修改 LSPosed 数据库

- 使用仓库默认的 locationmask 0.5.0：代码层跳过 `system_server`（`MainHook.kt`），勾不勾「系统框架」都不会挂进系统进程，日常不勾即可。
- 若因 ROM 原生 GNSS 越界导致软重启：不需要靠删 `system` 作用域解决（删了也还会崩），装 [GnssCrashGuard](../gnssguard/README.md) 即可；带 `SystemHooks` 的构建开启 `system` 作用域时也要搭配它。
- 若确实需要清理旧的 `system` 作用域记录，优先在 LSPosed 管理器里取消勾选。

若设备采用寄生模式（Parasitic Manager）无法打开图形界面，可通过拨号/广播唤起，或离线修改 `/data/adb/lspd/config/modules_config.db`：

```bash
# 唤起寄生模式管理器（T9 键盘 5776733 = LSPOSED）
adb shell "su -c 'am broadcast -a android.telephony.action.SECRET_CODE -d android_secret_code://5776733 android'"
```

**离线改库的安全步骤（踩坑总结，顺序别省）：**

1. **拉库必须连 `-wal` 一起拉**：最新写入的行往往在 WAL 里，只拉 `.db` 会漏行。先在手机端用 `su -c` 显式路径拷贝到 `/data/local/tmp/`（命令里不要用会被多层 shell 提前展开的 `$变量`），再用 `su -c 'cat ...'` 拉回 PC，并校验文件大小（防止拉到几十字节的 `No such file or directory` 报错文本覆盖本地库）。
2. 本地用 Python `sqlite3` 修改后 checkpoint 并切回非 WAL 模式：

```python
import sqlite3
con = sqlite3.connect("mc.db")
con.execute("DELETE FROM scope WHERE module_pkg_name='com.air.locspoof' AND app_pkg_name='system'")
con.commit()
con.execute("PRAGMA wal_checkpoint(TRUNCATE)")
con.execute("PRAGMA journal_mode=DELETE")
print(con.execute("PRAGMA integrity_check").fetchone())
con.close()
```

3. 推回替换前**先 `ls -laZ` 记录原文件权限与 SELinux 上下文**：权限恢复 `chmod 600`、`chown root:root`；**SELinux 上下文保持原值**——不少 ROM（如本例 HyperOS）上是 `u:object_r:adb_data_file:s0` 而不是 `system_file:s0`，盲目 `chcon system_file:s0` 会导致 lspd 打不开数据库。
4. 删除旧 `-wal` / `-shm` 后立即重启，避免运行中的 lspd 把内存里的旧状态回写覆盖。
5. 正常 `pm install -r` 覆盖安装模块后，lspd 的包监听器会自动更新 `modules` 表里的 `apk_path`，无需手工改路径。

---

## 5. Android 17 / 移植包软重启排查与 Fastboot 救砖

### 区分「内核重启」与「框架软重启」

遇到运行中突然黑屏重载时，先执行：

```bash
adb shell cat /proc/uptime
```

- 如果数值很大（没有归零），说明是 `system_server` 崩溃引发的 `init second_stage` 软重启，**第一现场在 `/data/system/dropbox/system_server_crash@*`**，而不是 `/data/tombstones/`。
- 部分 Android 17 第三方移植包搭配 Zygisk Next 时，Zygote 在 `forkSystemServer` 阶段枚举继承 FD 遇到未设 `CLOEXEC` 的 FIFO 会触发 `JNI FatalError: Unsupported st_mode for FD 5: FIFO`（实测该现象在 **Magisk 内置 Zygisk 与 Zygisk Next 同时开启** 时发生；关掉内置 `zygisk=0` 只用 ZN 后消失，见 6.1 节）。一旦反复软重启把 ABL 的启动重试计数耗尽，设备会停在 fastboot 界面：

```text
slot-unbootable:a: yes      slot-retry-count:a: 0
```

### 一键恢复（系统本身并未损坏）

只需重置 A/B 槽位重试计数即可开机，**不要双清或重刷**：

```bash
fastboot --set-active=a     # 将 retry-count 重置为 7、unbootable=no
fastboot reboot
```

Windows 用户也可直接运行仓库自带的 [`tools/fastboot-rescue.bat`](../tools/fastboot-rescue.bat)。

### 预防槽位重试计数耗尽：开机自动标记 boot successful

如果设备会因为「连续重启约 7 次就标 `unbootable` 掉 fastboot」，说明 ROM 开机后没有正常调用 `mark-boot-successful`（只清了内存状态没写 GPT 槽位属性）。把 [`tools/99-mark-boot-ok.sh`](../tools/99-mark-boot-ok.sh) 装进 `service.d` 持久执行：

```bash
adb push tools/99-mark-boot-ok.sh /data/local/tmp/99-mark-boot-ok.sh
adb shell "su -c 'cp /data/local/tmp/99-mark-boot-ok.sh /data/adb/service.d/99-mark-boot-ok.sh && chmod 0755 /data/adb/service.d/99-mark-boot-ok.sh && chown root:root /data/adb/service.d/99-mark-boot-ok.sh'"
adb reboot
```

脚本等待 `sys.boot_completed=1` 后调用 `bootctl mark-boot-successful`（优先使用 `/data/adb/ksu/bin/bootctl` HIDL 客户端，直接写 GPT 分区属性）并回读 `is-slot-marked-successful <当前槽位号>` 校验，最多重试 5 次。开机后查日志确认 `try=1 mark_rc=0 slot0_ok=0`：

```bash
adb shell "su -c 'cat /data/adb/noksu/boot-ok.log 2>/dev/null || cat /data/adb/boot-ok.log'"
```

---

## 6. HyperOS 4 / Android 17 实测排障记录（Zygisk Next + LSPosed 2.2.3，renoir）

以下来自小米 11 青春版（`renoir` / M2101K9C，HyperOS `OS4.0.0.9.XPCCNXM`，Android 17 SDK 37，内核内置 KernelSU `5.4.268-reUNST` + ramdisk Magisk 30.7 `30700`）的真机修复记录。全程不换 boot / 内核包、不换 ROM 包。

### 6.1 Zygisk Next 显示「未启用 / Multiple (Magisk,KSU)」

- **现象**：`module.prop` 报 `❌Multiple (Magisk,KSU)`，denylist 失效；开了 Magisk 内置 Zygisk 又会每次开机 `plt_hook failed` / `system_server` 崩溃回滚。
- **根因**：内核带 `CONFIG_KSU`（内核态驱动版本 `35003`）且 ramdisk 又刷了 Magisk。Zygisk Next 自 1.2.2 起要同时满足「内核有 KSU」+「用户空间存在 `/data/adb/ksud`」才认定 KSU Root。
- **解法**（不改 ZN 任何脚本）：
  1. 备份 `/data/adb/ksud` 到电脑后**把它移走/删除**，让 ZN 只识别 Magisk。
  2. 关掉 Magisk 内置 Zygisk：`magisk --sqlite "UPDATE settings SET value=0 WHERE key='zygisk'"`（用 ZN 注入，不要两套一起开）。
  3. 重启后确认 `module.prop` 显示 `Root: ✅Magisk (30700)`、`✅zygote` 正常。
- **千万不要改 `/data/adb/modules/zygisksu/` 里的脚本**：ZN 有目录哈希自检，改动会报 `Module files corrupted` 并自动写 `disable` 文件自禁用。如果不慎改坏，还原原版脚本后检查并删掉 `modules/zygisksu/disable` 与 `/data/adb/zygisksu/.abort_msg` 再重启。

### 6.2 LSPosed 2.2.3 显示「部分激活 / HyperOS Runtime 注入失败」

- **原因**：LSPosed 2.2.3 的 HyperOS Runtime（`/system_ext/bin/hyos_spawner`、Rust Runtime hooks、`artd`/`installd`）需要 **Zygisk Next API v4**；ZN 1.4.5 最高只支持 API v3。
- **版本选择**：
  - 选 **Zygisk Next 1.5.3**（首次 1.5.0 起支持 HyperOS Runtime；1.5.3 `MIN_MAGISK_VERSION=26402`，兼容 Magisk 30.7 = 30700，支持 Android 17 QPR3）。
  - **不要用 ZN 1.5.4**：它要求 Magisk ≥ 31100，30.7 装不上或起不来；也不要为了它去刷更高版本 Magisk（违背不动 boot 包原则）。
- **安装**：`magisk --install-module zn-1.5.3.zip`（只更新模块目录），重启。
- **验证**：
  - `adb shell "su -c '/data/adb/modules/zygisk_lsposed/lspctl --json status'"` → `daemonRunning:true`、`safeMode:false`，管理器显示绿色「已激活」。
  - `/data/adb/lspd/hyos_monitor` socket 存在，verbose 日志有 `HyperOS Runtime injected`。
  - 管理器 App 普通启动入口：`adb shell am start -n org.lsposed.manager/.ui.activity.MainActivity`（用普通 shell 身份，不要加 `su`）。

### 6.3 验证模块注入与 `lspctl` 的坑

- **`modules_*.log` 只收 `XposedBridge.log`**：模块直接调用 `android.util.Log` 打的日志**不会**出现在 `modules_*.log` 里。验证自写模块是否加载，用 `XposedBridge.log` 或持久系统属性，别只看 logcat。
- **logcat 会被清空**：部分 ZN 配置下 `auditpatch` 钩子会触发 logd 重启（日志见 `Logd maybe crashed`），logcat 缓冲区丢失，造成「模块没执行」的假象。
- **HyperOS `system_server` 多次回调**：同一进程内 LSPosed 会依次以 `android`、`com.android.providers.settings`、`com.android.server.telecom` 包名回调 `handleLoadPackage`，写钩子时要用 `static boolean` 做同进程防重复安装。
- **别乱开 `lspctl` 开发者模式**：`lspctl module/scope/hook-debug` 等子命令不仅要开管理器「设置 → 调试 → 开发者模式」，还有严格的「ADB root shell」来源鉴权——实测即便临时 `resetprop ro.secure 0 / ro.debuggable 1` 拿到 `uid=0` 也返回 `AUTH_DENIED`。普通状态查询 `lspctl --json status` 不需要开发者模式，查完保持开发者模式关闭、`ro.secure=1`、`ro.debuggable=0`。
- **HyperOS GNSS 越界有两个调用栈（装 GnssCrashGuard v1.1+）**：
  - AOSP 栈：`GnssMetrics.logCn0L5` ← `logCn0` ← `GnssLocationProvider.handleReportSvStatus`（在 `services.jar`）。
  - 小米 DFS 栈：`GnssDfsManagerImpl.handleSvStatus` ← `$2.handleMessage`（在 **`/system_ext/framework/miui-services.jar`**，独立 HandlerThread 异步处理卫星状态，钩外层 `handleReportSvStatus` 挡不住它）。DFS 延迟统计常在 GPS 拉起后几秒到十几秒触发，只做 L1/L5 信噪比统计不参与定位。`GnssCrashGuard` **v1.0 只护了 AOSP 栈，必须升到 v1.1**（同时钩 `GnssDfsManagerImpl.handleSvStatus`）才能同时防住两路崩溃。
- **Legacy 模块打包要点**：
  - `xposedscope` 写 `android:value="system"`（分号分隔字符串），不是 `android:resource` 数组；
  - `assets/xposed_init` 写入口类全名，带标准 Launcher Activity；
  - build-tools 37 的 `apksigner` 默认只出 v3 签名（`v2: false`），老钩子识别或兼容更稳的做法是显式纯 v2：`--min-sdk-version 30 --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled false`（`gnssguard/build.py` 已内置这套参数）。
