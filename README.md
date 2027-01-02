# locationmask

Android Xposed 模块。在目标 App 的进程内改写定位与传感器输出（Location、GNSS 星历、NMEA、WiFi / 基站、计步、气压），提供定点位置模拟、路线模拟、真实轨迹录制与重演。

适用于位置签到、运动打卡等需要位置与运动数据的场景，以及定位 / 运动类应用的开发调试。

主模块只在目标 App 进程内 Hook，不挂 `system_server`，所以改坐标、换策略、恢复真实定位都在 1 秒内生效，不需要重启手机或强杀目标 App。

配套独立模块 [GnssCrashGuard](gnssguard/README.md) 专门守护 `system_server` 的 GNSS 统计方法：在部分 ROM 遇到原生 GNSS 越界软重启时兜底，也方便需要开启系统层 `Location` 注入的设备安全使用「系统框架」作用域。

## 功能

| 功能 | 说明 |
|---|---|
| 定点位置模拟 | 指定任意坐标，或在地图上点选、搜索地点、粘贴坐标 |
| 路线模拟 | 手绘路线或一键生成 400m 标准跑道，按配速与目标里程自动跑完 |
| 真实轨迹录制与重演 | 先实地跑一圈录下真实 GPS、计步、气压数据，之后按原时间轴原样重演 |
| 悬浮摇杆 | 在其他 App 上层拖动摇杆实时移动位置 |
| 策略与诊断 | GPS 微漂移、步频同步、WiFi / 基站三档策略、包名白名单、环境检测 |

## 环境要求

- 已获取 Root（Magisk / KernelSU / APatch）
- 支持经典 Xposed API 82 的框架：LSPosed 1.9.2、LSPosed 2.x 或 Vector 2.x
- Android 9 及以上（`minSdk 28`，`targetSdk 35`）
- 模块为纯 DEX，无 native 库，arm64 / x86_64 通用

免 Root 方案（LSPatch）不可用：主流 DEX 加固壳会校验 DEX 与签名完整性。

## 安装

1. 从 [Releases](https://github.com/AIR-pixel/Locationmask/releases/latest) 下载 `locationmask-v0.5.0.apk` 并安装。
2. 在 LSPosed / Vector 管理器中启用模块。
3. 作用域勾选**目标 App** 和 **`com.air.locspoof`**（后者用于界面内自检）。主模块默认无需勾选「系统框架 / Android 系统」。
4. 强行停止目标 App，让它重新加载 Hook。
5. 打开 locationmask，授予 Root 权限与定位权限。

### 配套模块：GnssCrashGuard

部分 ROM（实测 HyperOS 4 / Android 17，`renoir` 机型）存在**高通 GNSS HAL 原生缺陷**：底层向 `system_server` 上报空卫星/空载波数组，`GnssMetrics.logCn0L5` 调 `GnssStatus.getCarrierFrequencyHz(0)` 抛出 `ArrayIndexOutOfBoundsException: length=0; index=0`，直接崩掉 `system_server` 引发整机软重启（内核 `uptime` 不归零，崩溃栈在 `/data/system/dropbox/system_server_crash@*`）。

**这是 ROM / HAL 自身的问题，不是定位模块引起的**——实测在定位模块未挂 `system_server`（`system` 作用域已移除）的情况下依然复现同栈崩溃。App 内 Hook 管不到 `system_server` 里的这条统计路径，为此提供了独立的守护模块 [GnssCrashGuard](gnssguard/README.md)：

- 包名 `com.air.gnssguard`，只作用于**系统框架（`system`）**，不修改任何定位数据。
- v1.1 钩住 5 个 `void` 方法：`GnssMetrics` 的 `logCn0` / `logCn0L5` / `logSvStatus`、`GnssLocationProvider.handleReportSvStatus`，以及 HyperOS 小米扩展（`miui-services.jar`）里的 **`GnssDfsManagerImpl.handleSvStatus`**（v1.0 漏了 DFS 在独立 HandlerThread 异步处理的这一路径；该方法只做信噪比/卫星数统计供 DFS 切频策略用，拦截异常不影响定位）。
- 安装后在 LSPosed 启用 `GnssCrashGuard`、只勾「系统框架」并重启；日志确认（在 `modules_*.log` 中，非 logcat）：

```bash
adb shell "su -c 'grep -h GnssCrashGuard $(ls -t /data/adb/lspd/log/modules_*.log | head -1)'"
# 期望输出：[GnssCrashGuard] v1.1 hooks installed count=5 pkg=android
```

**「系统框架」作用域怎么选：**
- 使用仓库默认的 locationmask v0.5.0：代码层跳过 `system_server`，无需勾选「系统框架」；但若手机本身有上述 ROM 原生 GNSS 越界软重启，仍建议单装 `GnssCrashGuard` 保护系统。
- 使用带 `SystemHooks` 的定位模块构建（会在 `system_server` 注入 `Location.writeToParcel` / `getLastLocation`）：可以勾选 `system` 获得系统层定位注入，但**务必同时安装并启用 `GnssCrashGuard`**，否则原生 GNSS 越界仍可能软重启。

下载地址：[GnssCrashGuard v1.1 发布页](https://github.com/AIR-pixel/Locationmask/releases/tag/gnssguard-v1.1)（直接下载 `GnssCrashGuard-v1.1.apk`；v1.0 用户请务必升级到 v1.1）。详细原理、构建与回滚见 [gnssguard/README.md](gnssguard/README.md)。

## 使用

界面底部四个页签：**定位**、**路线 · 运动**、**录制 · 重演**、**策略 · 诊断**。顶部是搜索栏、状态胶囊和总开关，右侧悬浮工具条是卫星图切换、悬浮摇杆、快速验证、面板折叠。

### 1. 定点模拟（定位页）

1. 在搜索栏输入地名、地标或经纬度，或切到「点选」模式直接点地图。
2. 坐标系按数据来源选 **WGS-84 / GCJ-02 / BD-09**，粘贴的坐标默认按 GCJ-02 解析。
3. 「微调 ▾」可改精度、速度、海拔。
4. 点「应用位置」，顶部状态变为「定位生效中」。
5. 点「恢复真实」切回真实定位。

常用地点可点「收藏」保存，长按删除。

### 2. 路线模拟（路线 · 运动页）

**准备路线**，二选一：

- 点「一键生成 400m 标准操场」，在地图中心生成标准跑道（直道 84.39m + 半圆弯道 R=36.5m）。用朝向滑块（0°–180°）、周长滑块（250–480m）、逆/顺时针切换和「对齐地图中心」把它对到实际跑道线上，开卫星图更准。
- 切到「画线」模式，在地图上依次点航点。「撤销航点」「清空」可修改。

**设置运动参数**：

- 配速：拖滑块（1.0–12.0 m/s），或点预设 步行 11'50" / 慢跑 6'00" / 跑步 5'00" / 快跑 4'15" / 骑行 3'00"。
- 目标里程：1.5 / 2.0 / 3.0 / 5.0 km，到里程自动收尾停表；或选 单次 / 往返 / 无限循环。
- 可选项：「弯道平滑」（Catmull-Rom 样条）、「拟真配速起伏」（起步加速、弯道减速、里程疲劳、横向微摆动、海拔起伏）、「自动同步步频」。

**运行**：点「开始跑步模拟」。地图底部显示里程、配速、步频、用时，可暂停、继续、停止。

**路线库**：「保存当前路线」命名保存，「路线库」加载或清空；「导入 GPX」「复制 GPX」走剪贴板，格式为 GPX 1.1。

### 3. 录制与重演（录制 · 重演页）

**录制**

1. 点「开始录制」，输入轨迹名称。首次会申请定位、身体活动（Android 10+）和通知权限。
2. 录制期间模块自动关闭定位伪造，记录真实数据；状态区显示用时、里程、步数、采样点数、海拔、速度、气压。
3. 跑完后点「停止并保存」，轨迹进入轨迹库并自动选中。

采样频率约 1 Hz，每个采样点记录：纬度、经度、海拔、速度、航向、精度、累计步数、气压、时间戳。轨迹保存在应用私有目录 `files/traces/<id>.json`。

**重演**

1. 在「轨迹库」选一条轨迹，地图会预览路线。
2. 选模式（单次 / 循环 / 往返）、倍速（1.0× / 1.25× / 1.5× / 2.0×）和里程上限（不限 / 1.5 / 2.0 / 3.0 km）。
3. 点「开始重演」。

重演按录制时间轴逐点回放，位置、速度、航向、精度、海拔、步数增量、气压与录制时一致，不叠加额外随机漂移。轨迹没有计步或气压数据时（例如从 GPX 导入的），步频按速度合成，气压按回放海拔换算。

轨迹库支持重命名、删除、导出 GPX 到剪贴板、导入 GPX。

录制、重演、路线模拟三者互斥，不能同时运行。

### 4. 策略与诊断（策略 · 诊断页）

| 项 | 作用 |
|---|---|
| 拟真 GPS 微漂移 | 给坐标加小幅随机游走，避免坐标完全冻结 |
| 步频传感器同步 | 向目标 App 投递 `TYPE_STEP_COUNTER` / `TYPE_STEP_DETECTOR` 事件 |
| 对目标 App 隐藏本模块包名 | 防止目标 App 扫描已安装的定位模块 |
| 悬浮虚拟摇杆 | 开关跨 App 悬浮摇杆 |
| WiFi / 基站指纹防线策略 | 严格屏蔽 / 虚拟 AP 伪装 / 全局兼容放行 |
| 按包名兼容白名单 | 逗号分隔的包名，这些 App 透传真实 WiFi / 基站 |

改完点「保存策略」。下方「环境检测」显示 Root 与框架是否就绪。

三档 WiFi / 基站策略的差别：

- **严格屏蔽**（默认）：返回空扫描列表，迫使第三方定位 SDK 回落到 GPS。
- **虚拟 AP 伪装**：按目标坐标生成 4–6 个确定性虚拟 AP，避免室内 0 AP 的异常特征。
- **全局兼容放行**：透传真实 WiFi / 基站，会暴露真实位置，只在排查问题时用。

### 5. 悬浮摇杆

在「策略 · 诊断」页打开，或点右侧工具条的摇杆图标。摇杆浮在其他 App 上层，拖动即实时移动位置，顶部可切换速度档（1.5 / 3.0 / 8.0 m/s）和关闭。

### 6. 验证是否生效

点右侧工具条的靶心图标（快速验证定位）。模块向系统请求定位并显示：

```text
回包[实时] 39.908722, 116.397499
provider=gps  精度=5.0m  mock=否  卫星=12
✓ 已命中目标（偏差 1.2m）
```

看到 `✓ 已命中目标`、`mock=否` 即表示全链路生效。偏差 1–2m 属于正常的 GPS 微漂移。

## 已知限制

- 只改定位与传感器层。目标方如果启用蓝牙基站、WiFi 同网校验、人脸核验或设备指纹校验，模块管不到。
- 小程序容器走自研多源 LBS 和独立子进程，稳定性随容器版本变化，可把容器包名加入兼容白名单测试。
- 路线模拟和重演都依赖 Root 写入配置；没有 Root 时模块无法生效。

## 从源码构建

需要 Android SDK 35 和 JDK 17 及以上：

```bash
git clone https://github.com/AIR-pixel/Locationmask.git
cd locationmask
gradle :app:assembleDebug --no-daemon
```

产物在 `app/build/outputs/apk/debug/app-debug.apk`。

配套模块 `GnssCrashGuard` 已注册为 `:gnssguard` 子模块，也支持无需 Gradle 的独立构建（JDK + Android SDK build-tools 即可，产出纯 v2 签名包）：

```bash
python gnssguard/build.py --keystore your.keystore --storepass 密码 --keypass 密码
```

## 目录结构

```text
app/src/main/java/com/air/locspoof/
├── MainHook.kt        入口，按包名过滤，跳过 system_server
├── AppHooks.kt        目标进程内的定位 / GNSS / NMEA / WiFi / 基站 / mock 标记 Hook
├── FakeLoc.kt         伪造坐标的数据模型与默认值
├── NmeaSpoofer.kt     NMEA 语句重写与校验和重算
├── SensorHooks.kt     计步与气压传感器 Hook（合成与重演两种模式）
├── Prefs.kt           配置读写与 Settings.Secure 写入命令
├── MainActivity.kt    界面与地图
├── RouteService.kt    路线模拟前台服务
├── TrackEngine.kt     跑道生成、样条平滑、配速模型
├── TraceRecorder.kt   真实轨迹录制前台服务
├── ReplayService.kt   真实轨迹重演前台服务
├── TraceStore.kt      轨迹存储与 GPX 转换
├── JoystickService.kt 悬浮摇杆前台服务
├── SuWriter.kt        持久化 su 会话
├── PlaceSearch.kt     地名搜索
├── CoordTransform.kt  WGS-84 / GCJ-02 / BD-09 换算
└── GpxCodec.kt        路线 GPX 导入导出
gnssguard/             配套独立模块 GnssCrashGuard（com.air.gnssguard，system_server GNSS 防崩）
tools/                 救砖与调试脚本（fastboot-rescue.bat、99-mark-boot-ok.sh 防槽位重试耗尽等）
docs/                  架构、机制调研、排障手册
```

## 文档

- [gnssguard/README.md](gnssguard/README.md) — GnssCrashGuard 模块原理、安装、验证与独立构建
- [docs/architecture.md](docs/architecture.md) — 架构与实现原理、配置通道、录制重演的数据模型
- [docs/platform-research.md](docs/platform-research.md) — 定位校验机制的通用调研与能力边界
- [docs/troubleshooting.md](docs/troubleshooting.md) — 各平台部署差异、HyperOS / Android 17 ZN 与 LSPosed 2.x 排障、GNSS 防崩、A/B 槽位防掉 fastboot 与救砖

## 说明

本项目仅供个人设备测试、定位与运动应用开发调试、隐私保护与移动定位机制研究使用。请勿用于伪造考勤、运动成绩、里程或违反目标平台服务条款的场景，违规使用的后果由使用者自行承担。

代码包名 `com.air.locspoof` 与配置键前缀 `locspoof_*` 沿用历史命名，与仓库名无关。

Licensed under the [MIT License](LICENSE).
