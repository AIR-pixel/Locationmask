<div align="center">

# LocSpoof

**轻量、高自洽的 Android 全链路定位与路线模拟 Xposed 模块**

*不只是改经纬度 —— 在目标 App 进程内构建 GPS / Network / GNSS 星历 / NMEA / WiFi / 基站 / 步频传感器的自洽数据链*

[![Release](https://img.shields.io/github/v/release/AIR-pixel/renoir-location-spoofer?style=flat-square&color=2563EB)](https://github.com/AIR-pixel/renoir-location-spoofer/releases/latest)
[![Android](https://img.shields.io/badge/Android-9%20~%2017%20(API%2028%2B)-16A34A?style=flat-square)](https://github.com/AIR-pixel/renoir-location-spoofer/releases/latest)
[![Xposed](https://img.shields.io/badge/Xposed-API%2082%20%7C%20LSPosed%20%2F%20Vector-7C3AED?style=flat-square)](#框架兼容矩阵)
[![Arch](https://img.shields.io/badge/Arch-Pure%20DEX%20(No%20Native)-0EA5E9?style=flat-square)](#)
[![License](https://img.shields.io/badge/License-MIT-64748B?style=flat-square)](LICENSE)

[**直接下载最新 APK (`LocSpoof-v0.3.0.apk`)**](https://github.com/AIR-pixel/renoir-location-spoofer/releases/latest/download/LocSpoof-v0.3.0.apk) · [架构原理](docs/architecture.md) · [主流平台反作弊调研](docs/platform-research.md) · [排障与救砖手册](docs/troubleshooting.md)

</div>

---

## 为什么做 LocSpoof？

市面 99% 的模拟定位工具只停留在「向系统注入一组静态经纬度」。一旦遇到带基础风控的 App 或第三方定位 SDK（高德 / 百度 / 腾讯），立刻会暴露以下破绽：

- **数据自相矛盾**：`network` 定位返回 `5m` 精度、`Location.extras` 写 12 颗星而 `GnssStatus` 为 0 颗星、坐标 10 秒一动不动精确到小数点后 6 位；
- **多源旁路泄露**：SDK 绕过 `LocationManager`，直接读取 WiFi BSSID 扫描列表、当前连接 MAC、基站小区号或原始 NMEA `$GPGGA` 报文反查真实位置；
- **Hook 系统框架引发崩溃**：在 Android 14–17 上将模块挂进 `system_server` 极易触发 `GnssMetrics` 越界与 zygote FD 校验失败，导致整机软重启循环甚至掉进 fastboot。

**LocSpoof 的核心解法**：采用 **纯 App 进程内全链路 Hook 架构**（代码层强制跳过 `system_server`），在不碰系统框架、零重启风险的前提下，让目标 App 读到的每一层定位信号彼此自洽，并且**无需重启设备或强杀目标 App 即可即时生效与一键恢复真实定位**。

---

## 核心特性

| 维度 | LocSpoof v0.3.0 能力 | 解决什么痛点 |
|---|---|---|
| **架构安全** | **纯 App 进程内 Hook**，入口代码硬屏蔽 `system_server` / `android` | 彻底杜绝 Android 14–17 软重启循环与误勾系统框架导致的卡 fastboot |
| **物理自洽** | `gps`（5m + 12 颗真实 PRN 星历）与 `network`（≥30m + 无星历）自动分流；时间戳实时刷新 | 防止高德 / 百度等 SDK 将 `network + 5m` 判为脏数据丢弃并回落真实位置 |
| **拟真微漂移** | 阻尼随机游走（OU 近似，±1.8m）同步微调经纬度、海拔、精度与信噪比 | 消除连续固定 6 位小数的「冻结坐标」异常特征 |
| **主动投递** | 覆盖 `getLastKnownLocation` 全重载（含 API 30 无参版）、`getCurrentLocation` 与 `requestLocationUpdates` | 解决室内无真实 GPS 信号时调用方一直转圈直至超时的问题 |
| **GNSS & NMEA** | 伪造 12 颗真实 PRN 强信号 `GnssStatus`（含 L1 载波频率）；屏蔽 Raw GNSS；**实时重写 NMEA `$GGA`/`$RMC`/`$GLL` 并重算校验和** | 消除「GPS 弱信号」提示，堵住 NMEA 旁路泄露且不留静音空白 |
| **三档 WiFi/基站策略** | UI 可选：**严格屏蔽** / **虚拟 AP 伪装**（按坐标生成 4–6 个确定性虚拟 AP）/ **按包名兼容放行** | 兼顾高德/百度回落 GPS、规避「室内 0 AP」异常、以及腾讯自研 LBS 兼容 |
| **路线连续模拟** | 地图多点绘制 + 后台前台服务 + 持久化单 `su` 写入 + **GPX 导入/导出** + 步行/慢跑/骑行/驾车档位 + 单次/循环/往返 | 满足连续轨迹移动需求，自动计算真北航向角并叠加自然配速起伏 |
| **步频传感器同步** | 可选 Hook `SensorManager`（`TYPE_STEP_COUNTER` / `TYPE_STEP_DETECTOR`），按速度动态推算步幅并合成计步事件 | 补齐运动场景「坐标在动但步数为 0」的物理矛盾 |
| **反检测伪装** | 抹除 `isMock` / `isFromMockProvider`；覆盖 `Settings.Secure` 与 `NameValueCache` 全重载 `mock_location`；内置 `PackageManager` 包名自隐藏 | 抵御常见 `mock_location` 探测与已安装模拟定位清单扫描 |
| **多坐标系 & 离线友好** | 地图点击自动 GCJ-02 ↔ WGS-84；输入支持 **WGS-84 / GCJ-02 / BD-09**；内置离线快捷城市与自定义命名收藏 | 无需手动算火星/百度偏移，无网环境照常切换位置 |

---

## 实测兼容与已知边界

> 以下基于真机长期实测与针对性逆向取证整理，如实标注边界，不夸大效果。

| 平台 / 场景 | 实测表现 | 说明与建议 |
|---|---|---|
| **主流考勤 / 社交 / 地图 / 常规 LBS App** | ✅ **稳定通过** | 勾选目标 App 作用域 + 默认「严格屏蔽」即可，绝大多数平台实测有效 |
| **学习通（纯位置签到）** | ✅ **有条件通过** | 仅纯 GPS 围栏签到可用；建议开启「虚拟 AP 伪装」规避 0 AP 检测。若教师开启**蓝牙基站 / WiFi 同网 / 商汤活体人脸**则无效（详见 [平台调研](docs/platform-research.md#1-学习通位置签到机制调研)） |
| **微信小程序（如接龙管家）** | ⚠️ **不稳定** | 微信内小程序走腾讯自研多源 LBS + `appbrand` 子进程，且接龙管家服务端带围栏风控。建议在「高级 → 按包名兼容放行」加入 `com.tencent.mm` 测试，但无法保证长期稳定（详见 [平台调研](docs/platform-research.md#3-微信小程序与接龙管家分析)） |
| **强传感器交叉审计校园跑（如运动世界）** | ❌ **单靠改位置不够** | 服务端对 10 秒步频 / 位移 / 圈数据 / 固定打卡点做四维交叉审计，且含跑中随机人脸与信用分体系。本模块已补齐路线模拟与步频同步，但无法绕过活体人脸与离线补刷脸机制（详见 [平台调研](docs/platform-research.md#2-运动世界校园跑反作弊机制调研)） |
| **加固包免 Root（LSPatch）** | ❌ **不支持** | 爱加密 / 百度 DexHelper 等加固壳会校验 DEX 与签名完整性，必须走 Root + Xposed 框架路线 |

---

## 30 秒快速上手

### 1. 前置条件
- 已获取 Root（Magisk / KernelSU / APatch，或在 **VMOS Pro** 内开启自带 Root）
- 已安装任一支持经典 Xposed API 82 的框架：

#### 框架兼容矩阵

| 框架 | 支持系统 | 说明 |
|---|---|---|
| **LSPosed 1.9.2** (Zygisk) | Android 8.1 – 14 | 虚拟机（如 VMOS Pro Android 9）与老机型最稳妥选择 |
| **Vector 2.x** (JingMatrix fork) | Android 8.1 – 17 | 开源 GPL-3.0，Android 15–17 推荐 |
| **LSPosed 2.x** (2.2+) | Android 9 – 17 | 闭源，兼容加载 API 82 模块 |

### 2. 安装与激活
1. 从 [**Releases**](https://github.com/AIR-pixel/renoir-location-spoofer/releases/latest) 下载最新 `LocSpoof-v0.3.0.apk`（纯 DEX，无 native 库，arm64 / x86_64 通用，`minSdk 28`）。
2. 安装后在 LSPosed / Vector 管理器中**启用模块**。
3. **作用域勾选**：只勾选 **目标 App** + **`com.air.locspoof`**（用于界面内自检）。
   > ⚠️ **不要勾选「系统框架 / Android 系统」**。本模块为纯 App 架构，不需要也不响应 system_server 作用域。
4. 强行停止（Force Stop）目标 App 使其重新加载 Hook（无需重启整机）。
5. 打开 **LocSpoof** → 授予 Root 权限 → 点击地图选点（或输入坐标 / 绘制路线）→ 打开右上角开关 → 点击 **「验证定位」**。

看到回包出现 **`✓ 已命中目标`、`mock=否`、`卫星=12`**，即表示全链路生效。

### 3. 一键恢复真实定位
点击 **「恢复真实」**（或关闭右上角总开关），最多 **1 秒内**目标 App 即自动切回真实 GPS / WiFi / 基站定位，无需重启手机或取消模块勾选。

---

## 使用说明

### 单点定位
- **地图选点**：使用高德公开 XYZ 瓦片（无需 API Key），点击自动将 GCJ-02 反解为 WGS-84。
- **粘贴坐标**：支持直接粘贴地图 App 复制的任意含经纬度文本，自动识别「经度在前」格式，可按需选择 `WGS-84` / `GCJ-02` / `BD-09`。
- **离线可用**：定位 Hook 与「离线快捷城市」完全不依赖网络，仅地图瓦片加载需要联网。

### 路线模拟 & GPX
1. 切换到 **「路线模拟」** 标签（地图自动进入「绘制路线」模式）。
2. 在地图上依次点击添加航点，或复制标准 **GPX 1.1** 文本（或每行 `lat,lon` 文本）点击 **「导入 GPX」**。
3. 选择速度档位（步行 `1.4` / 慢跑 `2.8` / 骑行 `5.5` / 驾车 `12.0 m/s` 或自定义）与模式（单次 / 循环 / 往返）。
4. 点击 **「开始路线模拟」**，后台前台服务会通过单一持久 Root 会话每秒平滑推进坐标并自动计算航向角（无 Magisk 提示刷屏）；如需联动计步器，请在「高级」页开启 **步频传感器同步**。

### 高级策略（无需命令行）
全部策略已在 App 内提供可视化开关，修改后 **1 秒内即时生效**：
- **拟真 GPS 微漂移**：默认开启，避免连续返回完全静止的坐标。
- **步频传感器同步**：默认关闭，路线移动或运动测试时开启。
- **隐藏本模块包名**：默认开启，在目标 App 内过滤 `PackageManager` 扫描。
- **WiFi / 基站策略**：按目标 App 特征在「严格屏蔽 / 虚拟 AP 伪装 / 全局兼容放行」间切换，或仅将特定包名（如 `com.tencent.mm`）加入兼容白名单。

---

## 文档导航

为了保持主页清爽，所有深度技术原理、逆向取证报告与疑难排障均沉淀在 `docs/` 目录：

- 📐 **[docs/architecture.md](docs/architecture.md)** — 纯 App 进程内 9 层自洽定位架构、SELinux 跨进程配置通道、`Settings.Secure` 广播机制、NMEA 重写与步频同步原理
- 🔬 **[docs/platform-research.md](docs/platform-research.md)** — 主流平台定位风控与反作弊机制深度调研（学习通三链校验、运动世界四维时间序列与信用分审计、微信小程序 LBS 链路分析）
- 🛠️ **[docs/troubleshooting.md](docs/troubleshooting.md)** — Android 9–17 / VMOS Pro 部署手册、LSPosed 作用域数据库清理、Android 17 移植包 Zygote FIFO 崩溃排查与 `tools/fastboot-rescue.bat` 救砖指南

---

## 从源码编译

标准 Android SDK 35 + JDK 17+ 即可开箱编译，无需魔改 preview SDK：

```bash
git clone https://github.com/AIR-pixel/renoir-location-spoofer.git
cd renoir-location-spoofer
gradle :app:assembleDebug --no-daemon
```

产物位于 `app/build/outputs/apk/debug/app-debug.apk`。若部分 ROM 拦截 `adb install`，可通过 `adb push` 至 `/data/local/tmp` 后 `su -c 'pm install -r -d ...'` 安装。

---

## 相关项目

- [**android-adcleaner**](https://github.com/AIR-pixel/android-adcleaner) — 同一作者的控件级去广告 Xposed 模块（不碰 DEX，直接按 View 资源包名 / 类名 / 广告位 ID 识别隐藏，对加固包同样有效）

---

## 免责声明

本项目仅供 **个人设备测试、定位应用开发调试、隐私保护与移动安全机制研究** 使用。请勿用于伪造考勤、运动成绩、里程或违反目标平台服务条款的场景，因违规使用产生的账号封禁或其他后果由使用者自行承担。

Licensed under the [MIT License](LICENSE).
