<div align="center">

# LocSpoof

**轻量、高自洽的 Android 全链路定位、校园跑轨迹与悬浮摇杆 Xposed 模块**

*不只是改经纬度 —— 在目标 App 进程内构建 GPS / Network / GNSS 星历 / NMEA / WiFi / 基站 / 步频传感器的自洽数据链，内置 400m 标准操场生成器与拟真跑步引擎*

[![Release](https://img.shields.io/github/v/release/AIR-pixel/LocSpoof?style=flat-square&color=2563EB)](https://github.com/AIR-pixel/LocSpoof/releases/latest)
[![Android](https://img.shields.io/badge/Android-9%20~%2017%20(API%2028%2B)-16A34A?style=flat-square)](https://github.com/AIR-pixel/LocSpoof/releases/latest)
[![Xposed](https://img.shields.io/badge/Xposed-API%2082%20%7C%20LSPosed%20%2F%20Vector-7C3AED?style=flat-square)](#框架兼容矩阵)
[![Arch](https://img.shields.io/badge/Arch-Pure%20DEX%20(No%20Native)-0EA5E9?style=flat-square)](#)
[![License](https://img.shields.io/badge/License-MIT-64748B?style=flat-square)](LICENSE)

[**直接下载最新 APK (`LocSpoof-v0.4.0.apk`)**](https://github.com/AIR-pixel/LocSpoof/releases/latest/download/LocSpoof-v0.4.0.apk) · [架构原理](docs/architecture.md) · [主流平台反作弊调研](docs/platform-research.md) · [排障与救砖手册](docs/troubleshooting.md)

</div>

---

## 为什么选择 LocSpoof？

市面多数定位工具只停留在「向系统注入固定经纬度」，遇到带基础风控的 App、校园跑或第三方定位 SDK（高德 / 百度 / 腾讯）很容易露馅：

- **数据互相打架**：`network` 给出 `5m` 精度、`Location.extras` 写 12 颗星而 `GnssStatus` 是 0 颗星、坐标一动不动精确到小数点后 6 位；
- **多源旁路泄露**：SDK 绕过 `LocationManager`，直接读取 WiFi BSSID 扫描、当前连接 MAC、基站小区号或原始 NMEA `$GPGGA` 报文反查真实位置；
- **校园跑轨迹一眼假**：手绘折线硬拐角、恒定匀速、坐标在动但硬件计步器 `TYPE_STEP_COUNTER` 步数为 0；
- **Hook 系统框架极易重启**：在 Android 14–17 上将模块挂进 `system_server` 极易触发 `GnssMetrics` 越界与 Zygote FD 校验崩溃，导致整机软重启甚至掉进 fastboot。

**LocSpoof 的解法**：采用 **纯 App 进程内 9 层自洽 Hook 架构**（入口代码硬性跳过 `system_server`），不碰系统框架、零重启风险、**无需重启手机或强杀目标 App 即可即时生效与一键恢复真实定位**，并将专业校园跑轨迹引擎与 Material 3 地图优先交互合二为一。

---

## 核心特性

### 1. 全链路高自洽定位防线（纯 App 进程内）
| 维度 | LocSpoof v0.4.0 能力 |
|---|---|
| **零重启安全架构** | 纯 App 进程内 Hook，`MainHook` 硬性跳过 `system_server` / `android` / `com.android.phone`，彻底杜绝 Android 14–17 软重启与卡 fastboot |
| **Provider / 精度自洽** | 反射读取真实 `mProvider`：`gps`（5m + 12 颗真实 PRN 星历）与 `network`（≥30m + 无星历）严格分流，实时刷新时间戳，对齐 `isProviderEnabled` / `isLocationEnabled` |
| **拟真 GPS 微漂移** | 1 秒步进阻尼随机游走（OU 近似）同步微调经纬度、海拔、精度与 Cn0，消除「冻结坐标」特征 |
| **主动投递引擎** | 覆盖 `getLastKnownLocation` 全重载（含 API 30 无参版）、`getCurrentLocation` 与 `requestLocationUpdates`，彻底解决室内无真实 GPS 信号时调用方转圈超时 |
| **GNSS & NMEA 重写** | 伪造 12 颗真实 PRN 强信号 `GnssStatus`（含 L1 载波频率）；App 侧屏蔽 Raw GNSS；**实时重写 NMEA `$GGA`/`$RMC`/`$GLL` 并重算合法 XOR 校验和** |
| **三档 WiFi / 基站策略** | UI 可视化切换：**严格屏蔽** / **虚拟 AP 伪装**（按目标坐标 100m 网格生成 4–6 个确定性虚拟 AP，规避室内 0 AP 异常）/ **按包名兼容白名单**（如 `com.tencent.mm`） |
| **反检测伪装** | 抹除 `isMock` / `isFromMockProvider`；覆盖 `Settings.Secure` & `NameValueCache` 全重载 `mock_location`；内置 `PackageManager` 本模块包名自隐藏 |

### 2. 专为校园跑与连续移动打造的轨迹引擎
- **一键生成 400m 标准操场跑道**：按国际田联标准（直道 84.39m + 半圆弯道 R=36.5m）在地图中心一键生成椭圆跑道，配合 **高德卫星影像图层** + **实时旋转朝向滑块（0°–180°）** + **周长缩放（250–480m）** + **逆/顺时针切换**，10 秒精准贴合任意高校操场！
- **Catmull-Rom 弯道平滑**：手绘折线航点自动拟合为圆润弧线，告别生硬直角拐弯。
- **拟真跑步运动学模型**：直接按跑步习惯设置 **配速（如 `5'00"/km`）** 与 **目标里程（1.5 / 2.0 / 3.0 / 5.0 km 自动收尾停表）**；内置起步加速（ramp-up）、弯道曲率自然减速、三频正弦呼吸节奏起伏、轻度里程疲劳、±0.65m 横向自然摆动与温和海拔起伏。
- **步频传感器联动（`SensorHooks`）**：开跑时可自动开启 `TYPE_STEP_COUNTER` / `TYPE_STEP_DETECTOR` 步频同步，按当前速度动态映射步幅并合成自然抖动的计步事件。
- **实时跑步遥测 HUD & 暂停/继续**：地图底部浮显 `里程 / 配速 / 步频 / 用时` 与进度条，通知栏与界面均支持一键暂停、无缝续跑与停止；后台复用单一持久化 `su` 会话，零 Root 提示刷屏。
- **跨 App 悬浮虚拟摇杆**：参考影梭交互，支持在其他 App 上层自由拖动方向摇杆微调位置或步行/跑步移动（内置 3 档速度切换）。
- **我的路线库 & GPX 1.1**：支持命名保存多条常用操场/校园路线，并支持标准 GPX 1.1 剪贴板导入与导出。

### 3. Material 3 地图优先高效界面
- **全出血地图 + 可折叠面板**：顶部一体化浮动搜索栏（免 API Key 搜索地名 / 高校 / 坐标 + 状态胶囊 + 总开关）；右侧悬浮工具条一键切 **卫星图 / 悬浮摇杆 / 快速验证 / 地图全屏折叠**。
- **三坐标系与离线友好**：支持 **WGS-84 / GCJ-02 / BD-09** 自动换算、智能识别「经度在前」剪贴板坐标、自定义命名收藏与离线快捷城市。

---

## 实测兼容与已知边界

> 以下基于真机长期实测与针对性逆向取证整理，如实标注边界，不夸大效果。

| 平台 / 场景 | 实测表现 | 说明与建议 |
|---|---|---|
| **主流考勤 / 社交 / 地图 / 常规 LBS App** | ✅ **稳定通过** | 勾选目标 App 作用域 + 默认「严格屏蔽」即可，绝大多数平台实测有效 |
| **学习通（纯位置签到）** | ✅ **有条件通过** | 仅纯 GPS 围栏签到可用；建议开启「虚拟 AP 伪装」规避 0 AP 检测。若教师开启**蓝牙基站 / WiFi 同网 / 商汤活体人脸**则无效（详见 [平台调研](docs/platform-research.md#1-学习通位置签到机制调研)） |
| **微信小程序（如接龙管家）** | ⚠️ **不稳定** | 微信内小程序走腾讯自研多源 LBS + `appbrand` 子进程，且接龙管家服务端带围栏风控。建议在「策略 → 按包名兼容白名单」加入 `com.tencent.mm` 测试，但无法保证长期稳定（详见 [平台调研](docs/platform-research.md#3-微信小程序与接龙管家分析)） |
| **强风控校园跑（如运动世界等）** | ⚠️ **视学校风控配置** | 本模块已补齐标准 400m 操场、弯道平滑、拟真配速起伏、目标里程自动停表与硬件步频传感器同步；但若学校开启**跑中随机活体人脸、离线补刷脸、操场 AI 摄像头或服务端多维信用分审计**，纯定位与步频层仍无法绕过人脸硬墙（详见 [平台调研](docs/platform-research.md#2-运动世界校园跑反作弊机制调研)） |
| **加固包免 Root（LSPatch）** | ❌ **不支持** | 爱加密 / 百度 DexHelper 等加固壳校验 DEX 与签名完整性，必须走 Root + Xposed 框架路线 |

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
1. 从 [**Releases**](https://github.com/AIR-pixel/LocSpoof/releases/latest) 下载 `LocSpoof-v0.4.0.apk`（纯 DEX，无 native 库，arm64 / x86_64 通用，`minSdk 28`）。
2. 在 LSPosed / Vector 管理器中**启用模块**。
3. **作用域勾选**：只勾选 **目标 App** + **`com.air.locspoof`**（用于界面内自检）。
   > ⚠️ **不要勾选「系统框架 / Android 系统」**。本模块为纯 App 架构，不需要也不响应 `system_server` 作用域。
4. 强行停止（Force Stop）目标 App 使其重新加载 Hook（无需重启手机）。
5. 打开 **LocSpoof** → 授予 Root 权限 → 搜索/点选地点或生成 400m 操场 → 点击 **「应用位置」** 或 **「开始跑步模拟」** → 点击右侧靶心图标快速验证。

看到 **`✓ 已命中目标`、`mock=否`、`卫星=12`**，即表示全链路生效。点击 **「恢复真实」** 最慢 **1 秒内**切回真实 GPS / WiFi / 基站定位。

---

## 文档导航

- 📐 **[docs/architecture.md](docs/architecture.md)** — 纯 App 进程内 9 层自洽架构、`Settings.Secure` 跨进程通道、NMEA 重写、400m 跑道与拟真配速模型、步频同步原理
- 🔬 **[docs/platform-research.md](docs/platform-research.md)** — 主流平台定位风控与反作弊机制深度调研（学习通三链校验、运动世界四维时间序列与信用分审计、微信小程序 LBS 链路分析）
- 🛠️ **[docs/troubleshooting.md](docs/troubleshooting.md)** — Android 9–17 / VMOS Pro 部署手册、LSPosed 作用域数据库清理、Android 17 移植包 Zygote FIFO 崩溃排查与 `tools/fastboot-rescue.bat` 救砖指南

---

## 从源码编译

标准 Android SDK 35 + JDK 17+ 开箱即编：

```bash
git clone https://github.com/AIR-pixel/LocSpoof.git
cd LocSpoof
gradle :app:assembleDebug --no-daemon
```

产物位于 `app/build/outputs/apk/debug/app-debug.apk`。若部分 ROM 拦截 `adb install`，可通过 `adb push` 至 `/data/local/tmp` 后执行 `su -c 'pm install -r -d ...'` 安装。

---

## 相关项目

- [**android-adcleaner**](https://github.com/AIR-pixel/android-adcleaner) — 同一作者的控件级去广告 Xposed 模块（不碰 DEX，按 View 资源包名 / 类名 / 广告位 ID 识别隐藏，对加固包同样有效）

---

## 免责声明

本项目仅供 **个人设备测试、定位与运动应用开发调试、隐私保护与移动安全机制研究** 使用。请勿用于伪造考勤、运动成绩、里程或违反目标平台服务条款的场景，因违规使用产生的账号封禁或其他后果由使用者自行承担。

Licensed under the [MIT License](LICENSE).
