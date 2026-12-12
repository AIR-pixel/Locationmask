package com.air.locspoof

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationProvider
import android.net.wifi.ScanResult
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executor
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.random.Random

/**
 * 目标 App 进程内的全链路定位伪造 Hook。
 *
 * 架构说明：
 * 本模块采用 **纯 App 进程内 Hook**，完全不挂 `system_server`，从而彻底规避
 * Android 14–17 上高频 hook system_server 引发的 zygote / GNSS 崩溃与重启循环。
 *
 * 覆盖层次：
 * 1. `Location` 全量 getter 改写（保持 GPS / Network provider 与精度、星历 extras 自洽）
 * 2. 拟真微漂移（Correlated GPS Jitter），避免连续固定 6 位小数触发"冻结定位"风控
 * 3. `LocationManager` 主动投递（`getLastKnownLocation` 全重载、`getCurrentLocation`、`requestLocationUpdates`）
 * 4. `LocationManager` 状态对齐（`isProviderEnabled` / `isLocationEnabled` / `getProviders`）
 * 5. `GnssStatus` 强信号星座伪造 + App 侧 Raw GNSS 屏蔽 + NMEA 语句实时重写（含有效校验和）
 * 6. 三档 WiFi / 基站策略（严格屏蔽 / 虚拟 AP 伪装 / 按包名或全局兼容放行）
 * 7. `isMock` / `isFromMockProvider` + `Settings.Secure` / `NameValueCache` 全重载 `mock_location` 抹除
 * 8. `SensorManager` 步频同步（`TYPE_STEP_COUNTER` / `TYPE_STEP_DETECTOR`，按需开启）
 * 9. `PackageManager` 自隐藏（防止目标 App 扫描已安装定位模块包名）
 */
object AppHooks {

    private const val TAG = "locationmask/App"
    private const val SELF_PKG = "com.air.locspoof"
    private const val SAT_COUNT = FakeLoc.SAT_COUNT
    private const val DELIVER_MAX = 10

    /** 真实分布的 GPS 星座 PRN 编号，避免 1..12 连续号一眼假。 */
    private val PRN = intArrayOf(3, 7, 8, 10, 15, 16, 18, 21, 23, 26, 27, 29)

    private val SSID_PREFIXES = arrayOf(
        "ChinaNet-", "CMCC-", "CU_", "TP-LINK_", "Xiaomi_", "HUAWEI-", "MERCURY_", "FAST_"
    )

    private val hookedNmeaClasses = Collections.synchronizedSet(mutableSetOf<String>())
    private val activeListeners = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<LocationListener, Boolean>())
    )

    fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        val pkg = lpparam.packageName

        forgeLocation(cl)
        hookProviderAvailability(cl)
        hookMockFlag(cl)
        hookMockSetting(cl)
        fakeGnssStatus(cl)
        hookRawGnssAndNmea(cl)
        hookCurrentLocation(cl)
        hookLocationUpdates(cl)
        hookWifiScan(cl)
        neutralizeWifiInfo(cl)
        hookCellInfo(cl)
        SensorHooks.install(
            cl = cl,
            isEnabled = { spoofOn() && stepSyncOn() },
            speedProvider = { rawGeo()?.speed ?: 0f },
            replayProvider = { replayTick() },
        )
        if (pkg != SELF_PKG) {
            hookPackageHide(cl)
        }
        log("armed for $pkg (wifiMode/compat/jitter/stepSync evaluated dynamically)")
    }

    // ---- 跨进程配置读取（全部走 Settings.Secure + 1s 缓存） ----

    private data class Flags(
        val spoofOn: Boolean,
        val wifiMode: Int,
        val compatHit: Boolean,
        val jitterOn: Boolean,
        val stepSyncOn: Boolean,
        val hideSelfOn: Boolean,
        val replayOn: Boolean,
    )

    @Volatile private var flagsCache: Flags? = null
    @Volatile private var flagsAt = 0L

    private fun flags(): Flags {
        val now = SystemClock.elapsedRealtime()
        val cached = flagsCache
        if (cached != null && now - flagsAt < 1000L) return cached

        val fresh = runCatching {
            val app = android.app.AndroidAppHelper.currentApplication()
                ?: return@runCatching null
            val cr = app.contentResolver
            val on = Settings.Secure.getInt(cr, Prefs.SECURE_KEY, 0) != 0
            val legacyCompat = Settings.Secure.getInt(cr, Prefs.K_COMPAT, 0) != 0
            val wifiMode = Settings.Secure.getInt(
                cr,
                Prefs.K_WIFI_MODE,
                if (legacyCompat) Prefs.WIFI_MODE_COMPAT else Prefs.WIFI_MODE_BLOCK,
            )
            val pkg = app.packageName
            val list = Settings.Secure.getString(cr, Prefs.K_COMPAT_PKGS)
            val pkgHit = !list.isNullOrBlank() && pkg.isNotEmpty() && list.split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .any { it == pkg || pkg.startsWith("$it:") }
            val jitter = Settings.Secure.getInt(cr, Prefs.K_JITTER, 1) != 0
            val stepSync = Settings.Secure.getInt(cr, Prefs.K_STEP_SYNC, 0) != 0
            val hideSelf = Settings.Secure.getInt(cr, Prefs.K_HIDE_SELF, 1) != 0
            val replay = Settings.Secure.getInt(cr, Prefs.K_REPLAY, 0) != 0

            Flags(
                spoofOn = on,
                wifiMode = wifiMode,
                compatHit = pkgHit || wifiMode == Prefs.WIFI_MODE_COMPAT,
                jitterOn = jitter,
                stepSyncOn = stepSync,
                hideSelfOn = hideSelf,
                replayOn = replay,
            )
        }.getOrNull()

        if (fresh != null) {
            flagsCache = fresh
            flagsAt = now
            return fresh
        }
        return cached ?: Flags(
            spoofOn = false,
            wifiMode = Prefs.WIFI_MODE_BLOCK,
            compatHit = false,
            jitterOn = true,
            stepSyncOn = false,
            hideSelfOn = true,
            replayOn = false,
        )
    }

    private fun spoofOn(): Boolean = flags().spoofOn
    private fun compatMode(): Boolean = flags().compatHit
    private fun wifiMode(): Int = if (compatMode()) Prefs.WIFI_MODE_COMPAT else flags().wifiMode
    private fun stepSyncOn(): Boolean = flags().stepSyncOn
    private fun hideSelfOn(): Boolean = flags().hideSelfOn
    private fun replayOn(): Boolean = flags().replayOn

    /**
     * 重演模式下的真实传感器快照（由 [ReplayService] 每 tick 写入 `Settings.Secure`）。
     * 未处于重演时返回 null，[SensorHooks] 退回合成步频逻辑。
     */
    private fun replayTick(): SensorHooks.ReplayTick? {
        if (!spoofOn() || !replayOn()) return null
        return runCatching {
            val app = android.app.AndroidAppHelper.currentApplication()
                ?: return@runCatching null
            val cr = app.contentResolver
            val steps = Settings.Secure.getString(cr, Prefs.K_REPLAY_STEP)?.toFloatOrNull()
            val pressure = Settings.Secure.getString(cr, Prefs.K_REPLAY_PRESSURE)?.toFloatOrNull()
            SensorHooks.ReplayTick(
                steps = steps?.takeIf { it >= 0f },
                pressure = pressure?.takeIf { it > 0f },
                alt = rawGeo()?.alt ?: 0f,
            )
        }.getOrNull()
    }

    @Volatile private var geoCache: Config? = null
    @Volatile private var geoAt = 0L

    /** 读取未加漂移的原始目标配置（1s 缓存，仅缓存成功结果）。 */
    private fun rawGeo(): Config? {
        val now = SystemClock.elapsedRealtime()
        val cached = geoCache
        if (cached != null && now - geoAt < 1000L) return cached

        val g = runCatching {
            val app = android.app.AndroidAppHelper.currentApplication()
                ?: return@runCatching null
            val cr = app.contentResolver
            fun s(suffix: String): String? =
                Settings.Secure.getString(cr, Prefs.SECURE_KEY + suffix)
            val lat = s("_lat")?.toDoubleOrNull() ?: return@runCatching null
            val lon = s("_lon")?.toDoubleOrNull() ?: return@runCatching null
            if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return@runCatching null
            Config(
                lat = lat,
                lon = lon,
                acc = s("_acc")?.toFloatOrNull() ?: 5f,
                speed = s("_speed")?.toFloatOrNull() ?: 0f,
                bearing = s("_bearing")?.toFloatOrNull() ?: 0f,
                alt = s("_alt")?.toFloatOrNull() ?: 45f,
            )
        }.getOrNull()

        if (g != null) {
            geoCache = g
            geoAt = now
        }
        return g
    }

    // ---- 平滑 GPS 微漂移（1 秒步进，保证同一次 fix 内 lat/lon 读值一致） ----

    @Volatile private var driftAt = 0L
    @Volatile private var driftNorthM = 0.0
    @Volatile private var driftEastM = 0.0
    @Volatile private var driftAltM = 0f
    @Volatile private var driftAccM = 0f
    @Volatile private var driftCn0Delta = 0

    private fun geo(): Config? {
        val base = rawGeo() ?: return null
        // 重演模式下位置已是用户实跑的原始数据，不再叠加任何随机漂移
        if (!flags().jitterOn || replayOn()) return base

        val now = SystemClock.elapsedRealtime()
        val moving = base.speed > 0.25f
        if (now - driftAt >= 1000L) {
            driftAt = now
            // 静止时 ±2.0m 阻尼游走；路线移动中（RouteService 已有横向微摆动）收敛到 ±0.5m，
            // 防止叠加过抖导致配速波动超出窗口。
            val maxR = if (moving) 0.55 else 2.2
            val step = if (moving) Random.nextDouble(0.05, 0.22) else Random.nextDouble(0.15, 0.75)
            val angle = Random.nextDouble(0.0, Math.PI * 2.0)
            driftNorthM = (driftNorthM * 0.72 + cos(angle) * step).coerceIn(-maxR, maxR)
            driftEastM = (driftEastM * 0.72 + sin(angle) * step).coerceIn(-maxR, maxR)
            driftAltM = (driftAltM * 0.75f + (Random.nextFloat() - 0.5f) * 0.5f).coerceIn(-0.9f, 0.9f)
            driftAccM = ((Random.nextFloat() - 0.5f) * 0.8f)
            driftCn0Delta = Random.nextInt(-2, 3)
        }

        val dLat = driftNorthM / 111111.0
        val cosLat = cos(Math.toRadians(base.lat)).coerceAtLeast(0.1)
        val dLon = driftEastM / (111111.0 * cosLat)
        return base.copy(
            lat = (base.lat + dLat).coerceIn(-89.999999, 89.999999),
            lon = (base.lon + dLon).coerceIn(-179.999999, 179.999999),
            acc = (base.acc + driftAccM).coerceAtLeast(1.5f),
            alt = base.alt + driftAltM,
        )
    }

    // ---- 1. Location 全量 getter 改写（保持 provider 与精度自洽） ----

    private fun forgeLocation(cl: ClassLoader) {
        val loc = runCatching { XposedHelpers.findClass("android.location.Location", cl) }
            .getOrNull() ?: return log("Location missing")

        val byName = loc.declaredMethods
            .filter { it.parameterTypes.isEmpty() }
            .groupBy { it.name }

        fun hookOne(name: String, value: (Config, Any?) -> Any) {
            byName[name]?.forEach { m ->
                safeHook(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!spoofOn()) return
                        val g = geo() ?: return
                        param.result = value(g, param.thisObject)
                    }
                })
            }
        }

        hookOne("getLatitude") { g, _ -> g.lat }
        hookOne("getLongitude") { g, _ -> g.lon }
        // 精度随 provider 自适应：network 绝不返回 5m（物理上不可能，会被高德/百度当脏数据丢弃）
        hookOne("getAccuracy") { g, obj ->
            if (providerOf(obj) == LocationManager.NETWORK_PROVIDER) {
                g.acc.coerceAtLeast(30f)
            } else {
                g.acc
            }
        }
        hookOne("getVerticalAccuracyMeters") { g, obj ->
            if (providerOf(obj) == LocationManager.NETWORK_PROVIDER) {
                g.acc.coerceAtLeast(30f)
            } else {
                g.acc
            }
        }
        hookOne("getSpeedAccuracyMetersPerSecond") { _, obj ->
            if (providerOf(obj) == LocationManager.NETWORK_PROVIDER) 0.6f else 0.15f
        }
        hookOne("getBearingAccuracyDegrees") { _, obj ->
            if (providerOf(obj) == LocationManager.NETWORK_PROVIDER) 12f else 1.5f
        }
        hookOne("getAltitude") { g, _ -> g.alt.toDouble() }
        hookOne("getSpeed") { g, _ -> g.speed }
        hookOne("getBearing") { g, _ -> g.bearing }

        // 保留合法标准 provider（gps / network / fused / passive），只把异常/mock provider 归正为 gps。
        // 早期无条件返回 "gps" 会让按 provider 过滤的 listener（走 network 通道的第三方定位 SDK）直接丢包。
        hookOne("getProvider") { _, obj ->
            val p = providerOf(obj)
            if (p == "gps" || p == "network" || p == "fused" || p == "passive") p else "gps"
        }

        hookOne("getTime") { _, _ -> System.currentTimeMillis() }
        hookOne("getElapsedRealtimeNanos") { _, _ -> SystemClock.elapsedRealtimeNanos() }
        hookOne("hasAccuracy") { _, _ -> true }
        hookOne("hasAltitude") { _, _ -> true }
        hookOne("hasSpeed") { _, _ -> true }
        hookOne("hasBearing") { _, _ -> true }
        hookOne("isMock") { _, _ -> false }
        hookOne("isFromMockProvider") { _, _ -> false }

        byName["getExtras"]?.forEach { m ->
            safeHook(m, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!spoofOn()) return
                    if (rawGeo() == null) return
                    // network fix 不带卫星星历，避免自相矛盾
                    if (providerOf(param.thisObject) == LocationManager.NETWORK_PROVIDER) return
                    param.result = Bundle().apply {
                        putInt("satellites", SAT_COUNT)
                        putInt("maxCn0", (42 + driftCn0Delta).coerceIn(36, 46))
                        putInt("meanCn0", (34 + driftCn0Delta).coerceIn(29, 39))
                    }
                }
            })
        }

        // 覆盖 getLastKnownLocation 全部重载（含 API 30+ 无参版）
        val lm = runCatching { XposedHelpers.findClass("android.location.LocationManager", cl) }
            .getOrNull()
        var lk = 0
        lm?.declaredMethods
            ?.filter { it.name == "getLastKnownLocation" }
            ?.forEach { m ->
                safeHook(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!spoofOn()) return
                        val g = geo() ?: return
                        val provider = param.args.firstOrNull() as? String
                            ?: LocationManager.GPS_PROVIDER
                        param.result = buildLocation(g, provider)
                    }
                })
                lk++
            }
        log("forged location getters (lastKnown overloads=$lk)")
    }

    private fun providerOf(loc: Any?): String? = runCatching {
        XposedHelpers.getObjectField(loc, "mProvider") as? String
    }.getOrNull()

    private fun buildLocation(g: Config, provider: String = LocationManager.GPS_PROVIDER): Location =
        FakeLoc.build(
            cfg = g,
            provider = provider,
            maxCn0 = (42 + driftCn0Delta).coerceIn(36, 46),
            meanCn0 = (34 + driftCn0Delta).coerceIn(29, 39),
        )

    // ---- 2. Provider 可用性对齐（解决「系统 GPS 未就绪但 App 拿到 GPS fix」的矛盾） ----

    private fun hookProviderAvailability(cl: ClassLoader) {
        val lm = runCatching { XposedHelpers.findClass("android.location.LocationManager", cl) }
            .getOrNull() ?: return
        var n = 0

        lm.declaredMethods
            .filter { it.name == "isProviderEnabled" && it.parameterTypes.size == 1 }
            .forEach { m ->
                safeHook(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!spoofOn()) return
                        val p = param.args.getOrNull(0) as? String ?: return
                        if (p == LocationManager.GPS_PROVIDER ||
                            p == LocationManager.NETWORK_PROVIDER ||
                            p == "fused"
                        ) {
                            param.result = true
                        }
                    }
                })
                n++
            }

        lm.declaredMethods
            .filter { it.name == "isLocationEnabled" && it.parameterTypes.isEmpty() }
            .forEach { m ->
                safeHook(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!spoofOn()) return
                        param.result = true
                    }
                })
                n++
            }

        lm.declaredMethods
            .filter { it.name == "getProviders" && it.returnType == java.util.List::class.java }
            .forEach { m ->
                safeHook(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!spoofOn()) return
                        @Suppress("UNCHECKED_CAST")
                        val list = (param.result as? List<String>)?.toMutableList() ?: mutableListOf()
                        if (LocationManager.GPS_PROVIDER !in list) {
                            list.add(0, LocationManager.GPS_PROVIDER)
                            param.result = list
                        }
                    }
                })
                n++
            }
        log("hooked provider availability x$n")
    }

    // ---- 3. 主动投递（getCurrentLocation + requestLocationUpdates） ----

    private fun hookCurrentLocation(cl: ClassLoader) {
        val lm = runCatching { XposedHelpers.findClass("android.location.LocationManager", cl) }
            .getOrNull() ?: return
        var n = 0
        lm.declaredMethods.filter { it.name == "getCurrentLocation" }.forEach { m ->
            safeHook(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!spoofOn()) return
                    probe("gCL hit provider=${param.args.getOrNull(0)}")
                    val g = geo() ?: return
                    val consumer = param.args.lastOrNull() ?: return
                    val sig = param.args.filterIsInstance<CancellationSignal>().firstOrNull()
                    if (sig?.isCanceled == true) {
                        param.result = null
                        return
                    }
                    val provider = param.args.getOrNull(0) as? String ?: LocationManager.GPS_PROVIDER
                    val loc = buildLocation(g, provider)
                    val deliver = Runnable { acceptTo(consumer, loc) }
                    val ex = param.args.filterIsInstance<Executor>().firstOrNull()
                    if (ex != null) {
                        runCatching { ex.execute(deliver) }
                            .onFailure { Handler(Looper.getMainLooper()).post(deliver) }
                    } else {
                        Handler(Looper.getMainLooper()).post(deliver)
                    }
                    param.result = null
                }
            })
            n++
        }
        log("hooked getCurrentLocation x$n")
    }

    private fun acceptTo(consumer: Any, loc: Location) {
        val ok = runCatching {
            val m = consumer.javaClass.methods
                .firstOrNull { it.name == "accept" && it.parameterTypes.size == 1 }
            if (m != null) {
                m.invoke(consumer, loc)
                true
            } else {
                false
            }
        }.getOrDefault(false)
        if (ok) return
        runCatching {
            java.util.function.Consumer::class.java
                .getMethod("accept", Any::class.java)
                .invoke(consumer, loc)
        }.onFailure { log("getCurrentLocation deliver fail: ${it.message}") }
    }

    private fun hookLocationUpdates(cl: ClassLoader) {
        val lm = runCatching { XposedHelpers.findClass("android.location.LocationManager", cl) }
            .getOrNull() ?: return
        val liClass = runCatching {
            XposedHelpers.findClass("android.location.LocationListener", cl)
        }.getOrNull() ?: return

        // 跟踪 removeUpdates，停止对已注销 listener 的继续投递
        lm.declaredMethods.filter { it.name == "removeUpdates" }.forEach { m ->
            val liIdx = m.parameterTypes.indexOfFirst { liClass.isAssignableFrom(it) }
            if (liIdx < 0) return@forEach
            safeHook(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val li = param.args.getOrNull(liIdx) as? LocationListener ?: return
                    activeListeners.remove(li)
                }
            })
        }

        var n = 0
        lm.declaredMethods.filter { it.name == "requestLocationUpdates" }.forEach { m ->
            val liIdx = m.parameterTypes.indexOfFirst { liClass.isAssignableFrom(it) }
            if (liIdx < 0) return@forEach
            safeHook(m, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!spoofOn()) return
                    val li = param.args.getOrNull(liIdx) as? LocationListener ?: return
                    activeListeners.add(li)
                    val looper = param.args.filterIsInstance<Looper>().firstOrNull()
                        ?: Looper.getMainLooper()
                    val provider = param.args.getOrNull(0) as? String ?: LocationManager.GPS_PROVIDER
                    val minGap = minIntervalOf(param.args).coerceIn(1000L, 5000L)
                    probe("rLU hit provider=$provider thread=${looper.thread.name} minGap=$minGap")

                    val h = Handler(looper)
                    var tries = 0
                    var delivered = 0
                    val tick = object : Runnable {
                        override fun run() {
                            if (!spoofOn() || !activeListeners.contains(li)) return
                            val g = geo()
                            if (g == null) {
                                probe("tick geo=null tries=$tries")
                            } else {
                                if (delivered == 0) {
                                    runCatching { li.onProviderEnabled(provider) }
                                    @Suppress("DEPRECATION")
                                    runCatching {
                                        li.onStatusChanged(provider, LocationProvider.AVAILABLE, null)
                                    }
                                }
                                runCatching { li.onLocationChanged(buildLocation(g, provider)) }
                                    .onFailure { log("deliver fail: ${it.message}") }
                                delivered++
                                probe("delivered #$delivered -> ${li.javaClass.simpleName}")
                            }
                            tries++
                            // 若正在移动（路线模式 speed > 0），保持持续投递直到 listener 被移除；
                            // 静态单点模式则最多投递 DELIVER_MAX 次以省电。
                            val moving = (rawGeo()?.speed ?: 0f) > 0.1f
                            if ((moving && activeListeners.contains(li)) ||
                                (tries < 20 && delivered < DELIVER_MAX)
                            ) {
                                h.postDelayed(this, minGap)
                            }
                        }
                    }
                    h.postDelayed(tick, minGap)
                }
            })
            n++
        }
        log("hooked requestLocationUpdates x$n")
    }

    private fun minIntervalOf(args: Array<Any?>?): Long {
        if (args == null) return 1000L
        for (a in args) {
            if (a is Long && a > 0) return a
            if (a != null && a.javaClass.name == "android.location.LocationRequest") {
                val v = runCatching {
                    a.javaClass.getMethod("getIntervalMillis").invoke(a) as? Long
                }.getOrNull()
                if (v != null && v > 0) return v
            }
        }
        return 1000L
    }

    // ---- 4. GnssStatus 伪造 + App 侧 Raw GNSS 屏蔽 + NMEA 语句重写 ----

    private fun fakeGnssStatus(cl: ClassLoader) {
        val gs = runCatching { XposedHelpers.findClass("android.location.GnssStatus", cl) }
            .getOrNull() ?: return log("GnssStatus missing")
        val constellationGps = 1
        var n = 0

        fun install(m: Method, body: (Int) -> Any?) {
            safeHook(m, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!spoofOn()) return
                    val i = (param.args.getOrNull(0) as? Int) ?: 0
                    param.result = body(i)
                }
            })
            n++
        }

        gs.declaredMethods.forEach { m ->
            val idxOnly = m.parameterTypes.size == 1 && m.parameterTypes[0] == java.lang.Integer.TYPE
            when {
                m.name == "getSatelliteCount" && m.parameterTypes.isEmpty() ->
                    install(m) { SAT_COUNT }
                !idxOnly -> {}
                m.name == "getSvid" ->
                    install(m) { i -> PRN[i % PRN.size] }
                m.name == "getConstellationType" ->
                    install(m) { _ -> constellationGps }
                m.name == "getCn0DbHz" ->
                    install(m) { i -> (40f - (i % 6) * 2 + driftCn0Delta).coerceIn(24f, 46f) }
                m.name == "getBasebandCn0DbHz" ->
                    install(m) { i -> (38f - (i % 5) * 2 + driftCn0Delta).coerceIn(22f, 44f) }
                m.name == "getElevationDegrees" ->
                    install(m) { i -> (32f + (i * 5) % 52) }
                m.name == "getAzimuthDegrees" ->
                    install(m) { i -> ((i * 31) % 360).toFloat() }
                m.name == "getCarrierFrequencyHz" ->
                    install(m) { _ -> 1575420000f } // GPS L1 1575.42 MHz
                m.name == "hasCarrierFrequencyHz" ||
                m.name == "usedInFix" ||
                m.name == "hasAlmanacData" ||
                m.name == "hasEphemerisData" ||
                m.name == "hasBasebandCn0DbHz" ->
                    install(m) { _ -> true }
            }
        }
        log("faked gnss status x$n")
    }

    /**
     * App 侧补齐 Raw GNSS 防线 + NMEA 重写。
     * 不再依赖 system_server 作用域，直接在目标进程的 LocationManager 拦住旁路。
     */
    private fun hookRawGnssAndNmea(cl: ClassLoader) {
        val lm = runCatching { XposedHelpers.findClass("android.location.LocationManager", cl) }
            .getOrNull() ?: return

        val rawNames = setOf(
            "registerGnssMeasurementsCallback",
            "addGnssMeasurementsListener",
            "registerGnssNavigationMessageCallback",
            "addGnssNavigationMessageListener",
            "registerAntennaInfoListener",
            "addGnssAntennaInfoListener",
        )
        var rawN = 0
        lm.declaredMethods.filter { it.name in rawNames }.forEach { m ->
            safeHook(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!spoofOn()) return
                    param.result = when (m.returnType) {
                        java.lang.Boolean.TYPE -> false
                        java.lang.Integer.TYPE -> 0
                        else -> null
                    }
                }
            })
            rawN++
        }

        // NMEA：拦截监听器类的 onNmeaMessage，把真实经纬度实时替换为伪造值并重算校验和
        var nmeaN = 0
        lm.declaredMethods
            .filter { it.name == "addNmeaListener" || it.name == "registerGnssNmeaCallback" }
            .forEach { m ->
                safeHook(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val listener = param.args.firstOrNull { arg ->
                            arg != null && arg.javaClass.methods.any {
                                it.name == "onNmeaMessage" || it.name == "onNmeaReceived"
                            }
                        } ?: return
                        hookNmeaListenerClass(listener.javaClass)
                    }
                })
                nmeaN++
            }
        log("blocked raw gnss x$rawN, hooked nmea x$nmeaN")
    }

    private fun hookNmeaListenerClass(cls: Class<*>) {
        if (!hookedNmeaClasses.add(cls.name)) return
        cls.declaredMethods
            .filter { it.name == "onNmeaMessage" || it.name == "onNmeaReceived" }
            .forEach { m ->
                safeHook(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!spoofOn()) return
                        val g = geo() ?: return
                        val strIdx = param.args.indexOfFirst { it is String }
                        if (strIdx < 0) return
                        val raw = param.args[strIdx] as? String ?: return
                        param.args[strIdx] = NmeaSpoofer.rewrite(
                            raw = raw,
                            lat = g.lat,
                            lon = g.lon,
                            altMeters = g.alt.toDouble(),
                            speedMps = g.speed,
                            bearingDeg = g.bearing,
                            satCount = SAT_COUNT,
                        )
                    }
                })
            }
    }

    // ---- 5. 三档 WiFi / 基站策略（严格屏蔽 / 虚拟 AP 伪装 / 兼容放行） ----

    private fun hookWifiScan(cl: ClassLoader) {
        val wm = runCatching { XposedHelpers.findClass("android.net.wifi.WifiManager", cl) }
            .getOrNull() ?: return log("WifiManager missing")
        var n = 0
        wm.declaredMethods.filter { it.name == "getScanResults" }.forEach { m ->
            safeHook(m, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!spoofOn()) return
                    when (wifiMode()) {
                        Prefs.WIFI_MODE_COMPAT -> return
                        Prefs.WIFI_MODE_SYNTHETIC -> {
                            val g = rawGeo()
                            param.result = if (g != null) buildSyntheticScanResults(g) else emptyList<Any>()
                        }
                        else -> param.result = emptyList<Any>()
                    }
                }
            })
            n++
        }
        log("hooked wifi scan x$n")
    }

    /**
     * 按目标坐标所属约 100m 网格生成稳定的虚拟 AP 列表。
     *
     * 用途：防止个别风控把「城市/室内扫到 0 个 WiFi AP」当成异常特征；
     * 同时这些本地管理 MAC（02:xx:...）不在第三方 WiFi 指纹库中，SDK 查无结果后会自然回落到伪造 GPS。
     */
    private fun buildSyntheticScanResults(g: Config): List<ScanResult> {
        val cellLat = floor(g.lat * 1000.0).toLong()
        val cellLon = floor(g.lon * 1000.0).toLong()
        val rng = Random(cellLat * 1_000_003L xor cellLon * 9176L)
        val count = 4 + rng.nextInt(3) // 4~6 个 AP
        val tsUs = SystemClock.elapsedRealtimeNanos() / 1000L
        val freqs = intArrayOf(2412, 2437, 2462, 5180, 5220, 5745)

        val out = ArrayList<ScanResult>(count)
        for (i in 0 until count) {
            val sr = runCatching { ScanResult() }.getOrNull() ?: continue
            val b1 = rng.nextInt(256)
            val b2 = rng.nextInt(256)
            val b3 = rng.nextInt(256)
            val b4 = rng.nextInt(256)
            val b5 = rng.nextInt(256)
            val bssid = String.format(
                java.util.Locale.US,
                "02:%02x:%02x:%02x:%02x:%02x",
                b1, b2, b3, b4, b5,
            )
            val prefix = SSID_PREFIXES[rng.nextInt(SSID_PREFIXES.size)]
            val ssid = prefix + String.format(java.util.Locale.US, "%04X", rng.nextInt(0x10000))

            @Suppress("DEPRECATION")
            sr.SSID = ssid
            sr.BSSID = bssid
            sr.capabilities = "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]"
            sr.level = -54 - i * 5 - rng.nextInt(5)
            sr.frequency = freqs[i % freqs.size]
            sr.timestamp = tsUs - rng.nextInt(50_000, 400_000)
            // API 33+ 同步填充 wifiSsid（若存在）
            if (Build.VERSION.SDK_INT >= 33) {
                runCatching {
                    val wsCls = Class.forName("android.net.wifi.WifiSsid")
                    val ws = wsCls.getMethod("fromBytes", ByteArray::class.java)
                        .invoke(null, ssid.toByteArray())
                    XposedHelpers.setObjectField(sr, "wifiSsid", ws)
                }
            }
            out.add(sr)
        }
        return out
    }

    private fun neutralizeWifiInfo(cl: ClassLoader) {
        val wi = runCatching { XposedHelpers.findClass("android.net.wifi.WifiInfo", cl) }
            .getOrNull() ?: return log("WifiInfo missing")
        var n = 0
        wi.declaredMethods
            .filter { it.parameterTypes.isEmpty() && (it.name == "getBSSID" || it.name == "getSSID") }
            .forEach { m ->
                safeHook(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!spoofOn()) return
                        if (wifiMode() == Prefs.WIFI_MODE_COMPAT) return
                        param.result = if (m.name == "getSSID") "\"AndroidWifi\"" else "02:00:00:00:00:00"
                    }
                })
                n++
            }
        log("hooked wifi info x$n")
    }

    private fun hookCellInfo(cl: ClassLoader) {
        val tm = runCatching { XposedHelpers.findClass("android.telephony.TelephonyManager", cl) }
            .getOrNull() ?: return log("TelephonyManager missing")
        var n = 0
        tm.declaredMethods
            .filter {
                it.name == "getAllCellInfo" ||
                    it.name == "getNeighboringCellInfo" ||
                    it.name == "getCellLocation"
            }
            .filter { it.parameterTypes.isEmpty() }
            .forEach { m ->
                safeHook(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!spoofOn()) return
                        if (wifiMode() == Prefs.WIFI_MODE_COMPAT) return
                        param.result = when {
                            m.returnType == java.util.List::class.java -> emptyList<Any>()
                            else -> null
                        }
                    }
                })
                n++
            }
        log("hooked cell info x$n")
    }

    // ---- 6. Mock 标记与 Settings.Secure mock_location 全路径抹除 ----

    private fun hookMockFlag(cl: ClassLoader) {
        val loc = runCatching { XposedHelpers.findClass("android.location.Location", cl) }
            .getOrNull() ?: return

        loc.declaredMethods
            .filter { (it.name == "isMock" || it.name == "isFromMockProvider") && it.parameterTypes.isEmpty() }
            .forEach { m ->
                safeHook(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!spoofOn()) return
                        param.result = false
                    }
                })
            }
    }

    private fun hookMockSetting(cl: ClassLoader) {
        val secure = runCatching {
            XposedHelpers.findClass("android.provider.Settings\$Secure", cl)
        }.getOrNull() ?: return log("Settings.Secure missing")

        hookMockGetters(secure)
        runCatching {
            XposedHelpers.findClass("android.provider.Settings\$NameValueCache", cl)
        }.getOrNull()?.let { hookMockGetters(it) }
    }

    private val MOCK_GETTERS = listOf(
        "getString", "getInt", "getLong", "getFloat", "getBoolean",
        "getStringForUser", "getIntForUser", "getLongForUser",
        "getFloatForUser", "getBooleanForUser",
    )

    private fun hookMockGetters(cls: Class<*>) {
        var n = 0
        MOCK_GETTERS.forEach { name ->
            cls.declaredMethods
                .filter { it.name == name && it.returnType != Void.TYPE }
                .forEach { m ->
                    safeHook(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!spoofOn()) return
                            val hit = param.args.filterIsInstance<String>()
                                .any { it == "mock_location" }
                            if (!hit) return
                            param.result = zeroFor(m.returnType)
                        }
                    })
                    n++
                }
        }
        log("masked mock_location getters on ${cls.simpleName} x$n")
    }

    private fun zeroFor(t: Class<*>): Any? = when (t) {
        String::class.java -> "0"
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Boolean.TYPE -> false
        else -> null
    }

    // ---- 7. PackageManager 自隐藏（防止目标 App 扫描已安装模拟定位模块） ----

    private fun hookPackageHide(cl: ClassLoader) {
        val pm = runCatching {
            XposedHelpers.findClass("android.app.ApplicationPackageManager", cl)
        }.getOrNull() ?: return

        var n = 0
        pm.declaredMethods
            .filter { it.name == "getInstalledPackages" || it.name == "getInstalledApplications" }
            .forEach { m ->
                safeHook(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!hideSelfOn()) return
                        val list = param.result as? List<*> ?: return
                        val filtered = list.filter { item ->
                            when (item) {
                                is PackageInfo -> item.packageName != SELF_PKG
                                is ApplicationInfo -> item.packageName != SELF_PKG
                                else -> true
                            }
                        }
                        if (filtered.size != list.size) {
                            param.result = filtered
                        }
                    }
                })
                n++
            }

        pm.declaredMethods
            .filter { it.name == "getPackageInfo" || it.name == "getApplicationInfo" }
            .forEach { m ->
                safeHook(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!hideSelfOn()) return
                        val target = param.args.firstOrNull() as? String ?: return
                        if (target == SELF_PKG) {
                            param.throwable = PackageManager.NameNotFoundException(SELF_PKG)
                        }
                    }
                })
                n++
            }
        log("hooked package self-hide x$n")
    }

    // ---- 工具 ----

    private fun safeHook(m: Method, cb: XC_MethodHook) {
        runCatching { XposedBridge.hookMethod(m, cb) }
            .onFailure { log("hook fail ${m.name}: ${it.message}") }
    }

    private var probeN = 0
    private fun probe(s: String) {
        if (probeN < 40) {
            probeN++
            log(s)
        }
    }

    private fun log(s: String) = XposedBridge.log("$TAG $s")
}
