# LocSpoof 架构与实现原理

本文档说明 LocSpoof v0.3.0 的核心设计取舍：为什么放弃 `system_server` 全局 Hook、如何在目标 App 进程内构建多维度物理自洽的定位数据链，以及跨进程配置为什么选择 `Settings.Secure`。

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

早期设计曾将模块挂进 `system_server` 并 Hook `Location.writeToParcel(Parcel, int)` 做全局替换。但在 Android 14–17（尤其第三方移植包与新版本 ART）实测中，这条路线存在两个致命问题：

1. **高危稳定性风险**：`writeToParcel` 是系统超高频序列化路径，在其中改写共享 `Location` 字段或 `GnssStatus` 元数据极易触发系统服务异常（例如实测中 `GnssMetrics.logCn0L5` 访问空载波频率数组抛出 `ArrayIndexOutOfBoundsException`）。一旦 `system_server` 崩溃触发 `init` 软重启，在 Android 17 上极易撞上 Zygote `FileDescriptorTable::Create` 对 FIFO FD 的严格校验并直接 `JNI FatalError`，演变为反复重启直至耗尽 A/B 槽位重试计数掉进 fastboot。
2. **根本挡不住 App 侧自研定位**：高德、百度、腾讯等 SDK 的 WiFi 指纹与基站反查压根不走 `LocationManager`，而 Android 11+ 的 `WifiServiceImpl` 属于独立 APEX classloader，在 `system_server` 中摸不到 —— 无论如何都必须注入目标 App 进程。

因此，LocSpoof 确立为 **纯 App 进程内架构**：
- `MainHook.kt` 在入口处**硬性拒绝**注入 `android` / `system` / `com.android.phone` / `system_server`，即使旧版升级残留了 LSPosed 作用域记录也不会引发系统崩溃；
- 全部 Hook 目标均为 boot classpath 上的 Android Framework 系统类，因此**天然免疫爱加密、百度 DexHelper、360、梆梆等 DEX 加固壳**（在壳解密业务 DEX 之前系统类已完全可见）。

---

## 2. 九层自洽 Hook 模型（`AppHooks.kt`）

市面上大多数模拟定位失败，并非坐标没改过去，而是**不同接口之间的物理含义互相打架**。LocSpoof 在目标进程内维护 9 层相互一致的信号：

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

---

## 4. 坐标系转换、校园跑轨迹引擎与悬浮摇杆

- **三坐标系统一转换（`CoordTransform.kt`）**：内部一律存标准 WGS-84，支持高德/腾讯 `GCJ-02`（5 次不动点迭代反解，厘米级精度）与百度 `BD-09` 自动换算。
- **校园跑轨迹引擎（`TrackEngine.kt` + `RouteService.kt`）**：
  - **标准 400m 操场生成**：基于国际田联直道 84.39m + 半圆弯道 R=36.50m 几何参数，支持任意朝向旋转角（0°–180°）、周长缩放（250–480m）与逆/顺时针切换；
  - **Catmull-Rom 样条平滑**：将手绘折线航点插值为圆润弧线并计算局部转角；
  - **拟真配速模型**：组合起步加速（ramp-up）、终点收尾减速、轻度里程疲劳、弯道曲率减速、三频正弦呼吸起伏、横向 ±0.65m 自然摆动与温和海拔起伏；支持目标里程自动停表与暂停/续跑。
- **跨 App 悬浮虚拟摇杆（`JoystickService.kt`）**：基于 `TYPE_APPLICATION_OVERLAY` 与自定义 Canvas 摇杆，复用单一持久化 `su` 会话实时写入位置与方向，松手自动归零速度。
- **免 Key 地名搜索（`PlaceSearch.kt`）**：在线走 OpenStreetMap Nominatim / Photon 公开地理编码，断网时自动回退内置城市与高校地标库。
