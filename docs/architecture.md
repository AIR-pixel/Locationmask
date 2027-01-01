# locationmask 架构与实现原理

本文档说明 locationmask 0.5.0 的核心设计取舍：为什么放弃 `system_server` 全局 Hook、如何在目标 App 进程内构建多维度物理自洽的定位数据链、跨进程配置为什么选择 `Settings.Secure`，以及「真实轨迹录制与重演」的数据模型。

---

## 1. 为什么放弃 `system_server` 全局 Hook？

Android 定位栈自顶向下分为五层：

```
L1  App 进程          LocationManager / Location / GnssStatus / WifiManager / SensorManager
L2  system_server     LocationManagerService / LocationProviderManager
L3  Provider          GNSS / Network / Fused
L4  GNSS HAL          android.hardware.gnss@* (厂商 .so)
L5  驱动 / 基带芯片
```

早期设计曾将模块挂进 `system_server` 并 Hook `Location.writeToParcel(Parcel, int)` 做全局替换。系统层注入在工程上有两个现实问题：

1. **任何异常都会被放大为整机软重启**：`system_server` 主线程未捕获异常会触发 `init` 软重启（内核 uptime 不归零），在部分 Android 17 机型上一旦反复软重启耗尽 A/B 槽位重试计数还会掉进 fastboot；超高频的 `writeToParcel` 路径上改写共享对象也会放大并发与兼容风险。
2. **根本挡不住 App 侧自研定位**：主流第三方定位 SDK 的 WiFi 指纹与基站反查压根不走 `LocationManager`，而 Android 11+ 的 `WifiServiceImpl` 属于独立 APEX classloader，在 `system_server` 中摸不到 —— 无论如何都必须注入目标 App 进程。

因此，locationmask 0.5.0 主模块确立为 **纯 App 进程内架构**：

- `MainHook.kt` 在入口处**硬性拒绝**注入 `android` / `system` / `com.android.phone` / `system_server`，即使旧版升级残留了 LSPosed 作用域记录也不会挂进系统进程；
- 全部 Hook 目标均为 boot classpath 上的 Android Framework 系统类，因此**天然免疫主流 DEX 加固壳**（在壳解密业务 DEX 之前系统类已完全可见）。

### 归因更正：`GnssMetrics.logCn0L5` 越界不是 `writeToParcel` Hook 引起的

早期文档把实测中的 `java.lang.ArrayIndexOutOfBoundsException: length=0; index=0`（`GnssStatus.getCarrierFrequencyHz` → `GnssMetrics.logCn0L5` → `GnssMetrics.logCn0` ← `GnssLocationProvider.handleReportSvStatus`）归咎于定位模块挂 `system_server`。后续在 HyperOS 4 / Android 17（`renoir`）上做了两件事，推翻了这一归因：

1. 反汇编 ROM 的 `services.jar`：`logCn0` / `logCn0L5` 直接调用 `GnssStatus.getCarrierFrequencyHz(int)` 读取卫星载波频率数组，中间不经过 `writeToParcel`。
2. 对照实验：把定位模块的 `system` 作用域从 LSPosed 配置库中**完全移除**、确认 `system_server` 内无任何定位钩子后，dropbox 依然生成了新的同栈崩溃文件 `system_server_crash@*.txt`。

结论：**这是 ROM / 高通 GNSS HAL 下发的载波频率数组为空导致的原生缺陷**，App 进程内 Hook 管不到它，`afterHookedMethod` 也拦不住原方法内部先抛出的异常（必须先捕获原方法执行）。

为此仓库提供了独立的系统层守护模块 **[`gnssguard/`（GnssCrashGuard）](../gnssguard/README.md)**（`com.air.gnssguard`）：只挂 `system` 作用域，钩住上述三个返回 `void` 的统计入口，在 `beforeHookedMethod` 中调用 `XposedBridge.invokeOriginalMethod` 包裹 `try/catch`，命中异常时吞掉并 `param.setResult(null)` 返回。装上它之后：
- 即使不开定位模块的 `system` 作用域，也能防住 ROM 自身的 GNSS 越界软重启；
- 若使用带 `SystemHooks`（`Location.writeToParcel` / `getLastLocation`）的定位模块构建并开启 `system` 作用域，系统层定位注入可与 `GnssCrashGuard` 安全共存。

---

## 2. 九层自洽 Hook 模型（`AppHooks.kt`）

市面上大多数模拟定位失败，并非坐标没改过去，而是**不同接口之间的物理含义互相打架**。locationmask 在目标进程内维护 9 层相互一致的信号：

| 层 | Hook 点 | 自洽设计要点 |
|---|---|---|
| **1. Location Getter** | `android.location.Location` 全量 getter | 通过反射私有字段 `mProvider` 判断原始来源：`network` 保留 `"network"` 且精度强制 `≥ 30m`、不注入卫星 extras；`gps` / `fused` 使用目标精度并附带 12 颗星 extras；刷新 `time` 与 `elapsedRealtimeNanos` 避免被判陈旧数据 |
| **2. 拟真微漂移** | `AppHooks.geo()` | 1 秒步进的阻尼随机游走（OU 过程近似，半径 ±1.8m），同一次 1s 窗口内 `getLatitude()` 与 `getLongitude()` 严格成对返回，同时微调海拔、精度与 Cn0，消除「坐标完全冻结」特征 |
| **3. Provider 可用性** | `LocationManager.isProviderEnabled` / `isLocationEnabled` / `getProviders` | 消除「系统层 GPS 未就绪但 App 收到高精度 GPS fix」的状态矛盾 |
| **4. 主动投递** | `getLastKnownLocation`（全重载，含 API 30 无参版）、`getCurrentLocation`、`requestLocationUpdates` | 室内无真实 GPS fix 时主动向 `Consumer` / `LocationListener` 投递；尊重调用方注册的 `minTime` 避免被去重逻辑丢弃；补全 `onProviderEnabled` 与 `onStatusChanged(AVAILABLE)` 生命周期回调；移动中持续投递直到 `removeUpdates` |
| **5. GNSS 星座伪造** | `android.location.GnssStatus` | 12 颗真实分布 PRN（3/7/8/10/15/16/18/21/23/26/27/29），信噪比 30–42 dB-Hz，含 GPS L1 `1575.42 MHz` 载波频率，数量与 `Location.extras.satellites` 严格一致 |
| **6. Raw GNSS & NMEA** | `LocationManager` GNSS / NMEA 注册入口 + `NmeaSpoofer.kt` | 屏蔽 `GnssMeasurements` / `GnssNavigationMessage` / `AntennaInfo` 旁路；拦截 NMEA 监听器回调，实时重写 `$GPGGA`/`$GNGGA`/`$GPRMC`/`$GNRMC`/`$GPGLL`/`$GNGLL` 并重算合法 XOR 校验和 |
| **7. 三档 WiFi/基站策略** | `WifiManager.getScanResults`、`WifiInfo.getBSSID/getSSID`、`TelephonyManager.getAllCellInfo/getCellLocation` | 运行时动态评估三档策略：① 严格屏蔽（空列表）；② 虚拟 AP 伪装（按目标坐标 100m 网格确定性生成 4–6 个本地管理 MAC 虚拟 AP，避免「0 AP 异常」同时查不到真实指纹）；③ 按包名白名单 / 全局兼容放行 |
| **8. Mock 痕迹抹除** | `Location.isMock` / `isFromMockProvider` + `Settings$Secure` & `Settings$NameValueCache` | 按方法名反射覆盖 2 参、3 参带默认值、`*ForUser` 变体以及内部汇聚点 `NameValueCache`，扫描全部 `String` 参数命中 `"mock_location"` 即返回 `0`/`"0"`/`false` |
| **9. 步频与自隐藏** | `SensorHooks.kt` + `ApplicationPackageManager` | 可选按当前伪造速度动态合成 `TYPE_STEP_COUNTER` / `TYPE_STEP_DETECTOR` 事件（步行 0.66–0.80m / 跑步 1.10–1.34m 步幅 + 自然抖动）；可选在目标进程内隐藏 `com.air.locspoof` 包名 |

---

## 3. 跨进程配置通道：为什么用 `Settings.Secure`？

在 Android 10+ 上，每个 App 的私有数据目录都被赋予独立的 SELinux category（例如 `u:object_r:app_data_file:s0:c83,c257,c512,c768`），目标 App 既读不到本模块的私有目录，也读不到 `/data/system/` 下的系统文件；此外在 Android 17 部分 ROM 中，SharedPreferences 落盘路径还会迁移至 `/data/misc/apexdata/<uuid>/prefs/`。

`Settings.Secure` 是天然跨进程、跨 SELinux 隔离的公开读通道：

- **写入端**：本 App 与 `RouteService` 通过 Root 执行单次批量 `settings put secure locspoof_on* ...`（路线模式下复用单一持久化 `su` 进程 stdin，避免每秒重复创建进程与触发 Magisk 授权提示刷屏）。
- **读取端**：`AppHooks` 在目标进程内直接通过 `ContentResolver` 读取并做 1 秒内存缓存（**仅缓存成功结果**，避免冷启动早期 `currentApplication() == null` 锁死 1 秒）。
- **收益**：修改坐标、切换 WiFi 策略、增删兼容白名单、点击「恢复真实定位」全部在 **1 秒内即时生效**，不需要重启手机也不需要强杀目标 App。

### 使用的 `Settings.Secure` 键清单

> 键名沿用代码中的历史前缀 `locspoof_*`（代码包名 `com.air.locspoof` 未随品牌改名），与对外品牌名 locationmask 无关。

| 键名 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `locspoof_on` | int | `0` | 总开关（`1` 启用 / `0` 停用） |
| `locspoof_on_lat` / `_lon` | string | — | 目标 WGS-84 经纬度（字符串存储避免 Float 截断） |
| `locspoof_on_acc` / `_speed` / `_bearing` / `_alt` | string | `5` / `0` / `0` / `45` | 精度(m)、速度(m/s)、真北方位角(°)、海拔(m) |
| `locspoof_wifi_mode` | int | `0` | `0`=严格屏蔽，`1`=虚拟 AP 伪装，`2`=全局兼容放行 |
| `locspoof_compat_pkgs` | string | 空 | 逗号分隔的按包名兼容放行列表（自动匹配 `:subproc` 子进程） |
| `locspoof_jitter` | int | `1` | 拟真 GPS 微漂移开关 |
| `locspoof_step_sync` | int | `0` | 步频传感器同步开关 |
| `locspoof_hide_self` | int | `1` | 对目标 App 隐藏本模块包名 |
| `locspoof_replay` | int | `0` | 真实轨迹重演中（`1`=重演，重演期间关闭额外随机漂移，传感器按录制数据投递） |
| `locspoof_replay_step` | string | `-1` | 重演写入的录制累计步数（`-1` = 该轨迹无计步数据，回退合成步频） |
| `locspoof_replay_pressure` | string | `-1` | 重演写入的录制气压 hPa（`-1` = 该轨迹无气压数据，回退按海拔换算） |

---

## 4. 坐标系转换、路线模拟引擎与悬浮摇杆

- **三坐标系统一转换（`CoordTransform.kt`）**：内部一律存标准 WGS-84，支持 `GCJ-02`（5 次不动点迭代反解，厘米级精度）与 `BD-09` 自动换算。
- **路线模拟引擎（`TrackEngine.kt` + `RouteService.kt`）**：
  - **标准 400m 跑道生成**：基于国际田联直道 84.39m + 半圆弯道 R=36.50m 几何参数，支持任意朝向旋转角（0°–180°）、周长缩放（250–480m）与逆/顺时针切换；
  - **Catmull-Rom 样条平滑**：将手绘折线航点插值为圆润弧线并计算局部转角；
  - **拟真配速模型**：组合起步加速（ramp-up）、终点收尾减速、轻度里程疲劳、弯道曲率减速、三频正弦呼吸起伏、横向 ±0.65m 自然摆动与温和海拔起伏；支持目标里程自动停表与暂停/续跑。
- **跨 App 悬浮虚拟摇杆（`JoystickService.kt`）**：基于 `TYPE_APPLICATION_OVERLAY` 与自定义 Canvas 摇杆，复用单一持久化 `su` 会话实时写入位置与方向，松手自动归零速度。
- **免 Key 地名搜索（`PlaceSearch.kt`）**：在线走 OpenStreetMap Nominatim / Photon 公开地理编码，断网时自动回退内置城市与地标库。

---

## 5. 真实轨迹录制与重演

「路线模拟」是**生成**一条合理轨迹；「录制重演」是**采集**一条真实轨迹再原样回放。两者的数据通路不同：生成走 `TrackEngine` 的运动学模型，录制走传感器与定位回调的原始采样。

### 5.1 录制阶段采什么

录制期间按固定采样间隔（与定位回调节拍对齐）落一条采样点，字段覆盖：

| 字段 | 来源 | 说明 |
|---|---|---|
| 位置（纬度 / 经度） | 真实 GPS / Network fix | 原样保留，不做平滑、不做坐标偏移 |
| 速度 / 航向 | `Location.getSpeed()` / `getBearing()` | 保留原始值，缺省时按相邻点差分补算 |
| 精度 | `Location.getAccuracy()` | 回放时用于重建 provider 分流后的精度表现 |
| 海拔 | `Location.getAltitude()` | 与气压读数成对记录 |
| 步频 / 步数 | `TYPE_STEP_COUNTER` / `TYPE_STEP_DETECTOR` | 以「累计步数 + 时间戳」形式记录，回放时按增量还原 |
| 气压 | `Sensor.TYPE_PRESSURE` | 用于重建海拔与气压的一致性 |
| 时间戳 | `elapsedRealtimeNanos` | 回放的唯一时间基准，保证节奏与录制时一致 |

### 5.2 重演阶段怎么放

- **定位回放**（`ReplayService.kt`）：按录制时间轴逐点把采样喂进与路线模式相同的投递通道（第 1–4 层），因此 `getLastKnownLocation` / `getCurrentLocation` / `requestLocationUpdates` 三条路径看到的都是同一条真实轨迹；`gps` 与 `network` 的精度分流、卫星数与 NMEA 报文同样按采样点重建。tick 为 0.5 秒，样本间线性插值，支持单次 / 循环 / 往返、1.0×–2.0× 倍速与目标里程自动停表。
- **传感器回放**（`SensorHooks.kt`）：重演期间 `locspoof_replay=1`，计步与气压不再走合成模型，直接按 `locspoof_replay_step` / `locspoof_replay_pressure` 的增量投递给已注册的监听者；轨迹缺这两类数据时分别回退到合成步频与「按回放海拔换算的标准大气压」。
- **微漂移的处理**：录制数据本身已含真实抖动，重演时 `AppHooks.geo()` 直接返回原始坐标，不叠加第二层随机游走。
- **互斥**：录制会先把 `locspoof_on` 压成 `0`（否则录到的是自己伪造的轨迹）；重演与路线模拟、录制互不同时运行。
- **产物**（`TraceStore.kt`）：录制轨迹单独存放在应用私有目录 `files/traces/*.json`，支持命名保存、重命名、删除，以及与 GPX 1.1 的双向导入导出（导入的 GPX 无计步与气压，重演时步频按速度合成）。
