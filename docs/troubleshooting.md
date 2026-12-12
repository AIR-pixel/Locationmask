# 跨设备部署、排障与救砖手册

本文档汇总 Android 9–17 物理机、部分定制系统（含第三方移植包）以及**虚拟机环境**的部署要点、常见问题排查和 A/B 槽位救砖方法。

---

## 1. 各平台部署差异

| 平台 | Root 获取 | 推荐 Xposed 框架 | 注意事项 |
|---|---|---|---|
| **Android 15–17 物理机** | Magisk 27+ / KernelSU / APatch | Vector 2.x（开源）或 LSPosed 2.x | 绝对不要勾选「系统框架」；Magisk 需开启 Zygisk 或使用 Zygisk Next |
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

## 4. 旧版升级必读：清理 LSPosed 残留的 `system` 作用域

如果你曾安装过非常早期的版本，手动勾选过「系统框架」：

- **代码层早已强制跳过 `system_server`**（`MainHook.kt`），即便残留记录也不会再触发崩溃；
- 但仍建议保持作用域干净，在 LSPosed 管理器中取消勾选「系统框架」。

若设备采用寄生模式（Parasitic Manager）无法打开图形界面，可通过拨号/广播唤起或离线清理 `/data/adb/lspd/config/modules_config.db`：

```bash
# 唤起寄生模式管理器（T9 键盘 5776733 = LSPOSED）
adb shell "su -c 'am broadcast -a android.telephony.action.SECRET_CODE -d android_secret_code://5776733 android'"
```

离线清理数据库步骤（需将 db 与 wal 拉到本地用 Python `sqlite3` 处理并做两次 `PRAGMA wal_checkpoint(TRUNCATE)`，推回后删除 `-wal`/`-shm` 并恢复 `chmod 600`、`chown root:root`、`chcon u:object_r:system_file:s0` 后重启）：

```python
import sqlite3
con = sqlite3.connect("mc.db")
con.execute("PRAGMA wal_checkpoint(TRUNCATE)")
con.execute("DELETE FROM scope WHERE module_pkg_name='com.air.locspoof' AND app_pkg_name='system'")
con.commit()
con.execute("PRAGMA wal_checkpoint(TRUNCATE)")
con.close()
```

---

## 5. Android 17 / 移植包软重启排查与 Fastboot 救砖

### 区分「内核重启」与「框架软重启」

遇到运行中突然黑屏重载时，先执行：

```bash
adb shell cat /proc/uptime
```

- 如果数值很大（没有归零），说明是 `system_server` 崩溃引发的 `init second_stage` 软重启，**第一现场在 `/data/system/dropbox/system_server_crash@*`**，而不是 `/data/tombstones/`。
- 部分 Android 17 第三方移植包搭配 Zygisk Next 时，Zygote 在 `forkSystemServer` 阶段枚举继承 FD 遇到未设 `CLOEXEC` 的 FIFO 会触发 `JNI FatalError: Unsupported st_mode for FD 5: FIFO`。一旦反复软重启把 ABL 的启动重试计数耗尽，设备会停在 fastboot 界面：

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
