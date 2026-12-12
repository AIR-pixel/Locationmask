package com.air.locspoof

import android.content.Context
import android.provider.Settings
import java.util.Locale

/**
 * 跨进程配置通道。
 *
 * 当前采用纯 App 进程内 Hook 架构（不挂 system_server），因此配置统一经由
 * `Settings.Secure` 传递：
 * - 写入侧（本 App / RouteService）通过单次批量 `su` 调用写入 `Settings.Secure`；
 * - 读取侧（目标 App 进程内的 AppHooks）直接读 `Settings.Secure`（任意 App 可读，
 *   不受 Android 10+ SELinux app_data_file category 隔离影响，且无需重启目标进程即可生效）。
 */
object Prefs {

    private const val NAME = "locspoof"

    // SharedPreferences 本地记忆键
    const val K_ENABLED = "enabled"
    const val K_LAT = "lat_str"
    const val K_LON = "lon_str"
    const val K_LAT_LEGACY = "lat"
    const val K_LON_LEGACY = "lon"
    const val K_ACC = "acc"
    const val K_SPEED = "speed"
    const val K_BEARING = "bearing"
    const val K_ALT = "alt"
    const val K_FAVS = "favs_v2"
    const val K_FAVS_LEGACY = "favs"
    const val K_SAVED_ROUTES = "saved_routes_v1"

    // Settings.Secure 跨进程键
    const val SECURE_KEY = "locspoof_on"
    const val K_COMPAT = "locspoof_compat"
    const val K_COMPAT_PKGS = "locspoof_compat_pkgs"

    /**
     * WiFi / 基站策略：
     * - 0 = 严格屏蔽（返回空扫描列表与空基站，适合高德/百度等标准 SDK）
     * - 1 = 虚拟 AP 伪装（按目标坐标生成稳定的虚拟周边 AP，避免"0 个 AP"异常特征）
     * - 2 = 全局兼容放行（透传真实 WiFi/基站，仅伪造 GPS + GNSS）
     */
    const val K_WIFI_MODE = "locspoof_wifi_mode"
    const val WIFI_MODE_BLOCK = 0
    const val WIFI_MODE_SYNTHETIC = 1
    const val WIFI_MODE_COMPAT = 2

    /** 拟真 GPS 漂移开关（1=开，默认开；0=关）。 */
    const val K_JITTER = "locspoof_jitter"

    /** 步频传感器同步开关（1=开，0=关，默认关；移动或路线模拟时建议开启）。 */
    const val K_STEP_SYNC = "locspoof_step_sync"

    /** 对作用域内目标 App 隐藏本模块包名（1=开，默认开；0=关）。 */
    const val K_HIDE_SELF = "locspoof_hide_self"

    /** 真实轨迹重演中（1=重演，0=否）。重演期间关闭额外随机漂移，传感器按录制数据投递。 */
    const val K_REPLAY = "locspoof_replay"

    /** 重演时写入的录制累计步数（-1 = 该轨迹无计步数据，回退合成步频）。 */
    const val K_REPLAY_STEP = "locspoof_replay_step"

    /** 重演时写入的录制气压 hPa（-1 = 该轨迹无气压数据，回退按海拔换算）。 */
    const val K_REPLAY_PRESSURE = "locspoof_replay_pressure"

    fun write(ctx: Context) = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** 读取当前在 Settings.Secure 中实际生效的配置。 */
    fun readEffective(ctx: Context): EffectiveState {
        val cr = ctx.contentResolver
        val enabled = runCatching { Settings.Secure.getInt(cr, SECURE_KEY, 0) != 0 }.getOrDefault(false)
        val lat = runCatching { Settings.Secure.getString(cr, "${SECURE_KEY}_lat")?.toDoubleOrNull() }.getOrNull()
        val lon = runCatching { Settings.Secure.getString(cr, "${SECURE_KEY}_lon")?.toDoubleOrNull() }.getOrNull()
        val acc = runCatching { Settings.Secure.getString(cr, "${SECURE_KEY}_acc")?.toFloatOrNull() }.getOrNull() ?: 5f
        val speed = runCatching { Settings.Secure.getString(cr, "${SECURE_KEY}_speed")?.toFloatOrNull() }.getOrNull() ?: 0f
        val bearing = runCatching { Settings.Secure.getString(cr, "${SECURE_KEY}_bearing")?.toFloatOrNull() }.getOrNull() ?: 0f
        val alt = runCatching { Settings.Secure.getString(cr, "${SECURE_KEY}_alt")?.toFloatOrNull() }.getOrNull() ?: 45f
        val wifiMode = runCatching {
            val legacyCompat = Settings.Secure.getInt(cr, K_COMPAT, 0) != 0
            Settings.Secure.getInt(cr, K_WIFI_MODE, if (legacyCompat) WIFI_MODE_COMPAT else WIFI_MODE_BLOCK)
        }.getOrDefault(WIFI_MODE_BLOCK)
        val compatPkgs = runCatching { Settings.Secure.getString(cr, K_COMPAT_PKGS) ?: "" }.getOrDefault("")
        val jitter = runCatching { Settings.Secure.getInt(cr, K_JITTER, 1) != 0 }.getOrDefault(true)
        val stepSync = runCatching { Settings.Secure.getInt(cr, K_STEP_SYNC, 0) != 0 }.getOrDefault(false)
        val hideSelf = runCatching { Settings.Secure.getInt(cr, K_HIDE_SELF, 1) != 0 }.getOrDefault(true)
        return EffectiveState(
            enabled = enabled,
            lat = lat,
            lon = lon,
            acc = acc,
            speed = speed,
            bearing = bearing,
            alt = alt,
            wifiMode = wifiMode,
            compatPkgs = compatPkgs,
            jitter = jitter,
            stepSync = stepSync,
            hideSelf = hideSelf,
        )
    }

    /**
     * 单次 root shell 批量写入位置 + 开关。
     * 合并为 1 个 `su` 进程执行，避免连续多次弹出 Magisk root 提示与主线程卡顿。
     */
    fun syncLocationAndFlag(cfg: Config, enabled: Boolean): Result<Unit> = runCatching {
        val v = if (enabled) 1 else 0
        val cmd = buildGeoCommands(cfg) + " && settings put secure $SECURE_KEY $v"
        runSu(cmd)
    }

    /** 构造更新坐标的 shell 命令片段（可供持久化 su 会话复用）。 */
    fun buildGeoCommands(cfg: Config): String {
        val lat = String.format(Locale.US, "%.7f", cfg.lat)
        val lon = String.format(Locale.US, "%.7f", cfg.lon)
        val acc = String.format(Locale.US, "%.2f", cfg.acc)
        val speed = String.format(Locale.US, "%.2f", cfg.speed)
        val bearing = String.format(Locale.US, "%.2f", cfg.bearing)
        val alt = String.format(Locale.US, "%.2f", cfg.alt)
        return listOf(
            "settings put secure ${SECURE_KEY}_lat $lat",
            "settings put secure ${SECURE_KEY}_lon $lon",
            "settings put secure ${SECURE_KEY}_acc $acc",
            "settings put secure ${SECURE_KEY}_speed $speed",
            "settings put secure ${SECURE_KEY}_bearing $bearing",
            "settings put secure ${SECURE_KEY}_alt $alt",
        ).joinToString(" && ")
    }

    /** 单次 root shell 批量写入高级策略项。 */
    fun syncAdvanced(
        wifiMode: Int,
        compatPkgs: String,
        jitter: Boolean,
        stepSync: Boolean,
        hideSelf: Boolean,
    ): Result<Unit> = runCatching {
        // 清理包名白名单中的非法字符，防止 shell 注入
        val safePkgs = compatPkgs
            .split(',', '\n', ' ')
            .map { it.trim() }
            .filter { it.matches(Regex("""^[a-zA-Z0-9._:]+$""")) }
            .distinct()
            .joinToString(",")
        val legacyCompat = if (wifiMode == WIFI_MODE_COMPAT) 1 else 0
        val cmds = listOf(
            "settings put secure $K_WIFI_MODE ${wifiMode.coerceIn(0, 2)}",
            "settings put secure $K_COMPAT $legacyCompat",
            if (safePkgs.isEmpty()) "settings delete secure $K_COMPAT_PKGS"
            else "settings put secure $K_COMPAT_PKGS '$safePkgs'",
            "settings put secure $K_JITTER ${if (jitter) 1 else 0}",
            "settings put secure $K_STEP_SYNC ${if (stepSync) 1 else 0}",
            "settings put secure $K_HIDE_SELF ${if (hideSelf) 1 else 0}",
        )
        runSu(cmds.joinToString(" && "))
    }

    /** 仅快速更新步频同步开关（开跑时自动联动）。 */
    fun syncStepSync(enabled: Boolean): Result<Unit> = runCatching {
        runSu("settings put secure $K_STEP_SYNC ${if (enabled) 1 else 0}")
    }

    /** 单次 root shell 执行诊断探针，返回 (hasRoot, hasLspd)。 */
    fun probeEnvironment(): Pair<Boolean, Boolean> = runCatching {
        val out = runSuOutput(
            "id; if [ -d /data/adb/lspd ] || [ -d /data/adb/modules/zygisk_lsposed ] || [ -d /data/adb/modules/zygisk_vector ]; then echo LSPD_OK; fi"
        )
        val hasRoot = out.contains("uid=0")
        val hasLspd = out.contains("LSPD_OK")
        hasRoot to hasLspd
    }.getOrDefault(false to false)

    private fun runSu(cmd: String) {
        val p = ProcessBuilder("su", "-c", cmd)
            .redirectErrorStream(true)
            .start()
        val out = p.inputStream.bufferedReader().readText().trim()
        val code = p.waitFor()
        if (code != 0) error("su 退出码 $code: $out")
    }

    private fun runSuOutput(cmd: String): String {
        val p = ProcessBuilder("su", "-c", cmd)
            .redirectErrorStream(true)
            .start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return out
    }
}

data class Config(
    val lat: Double,
    val lon: Double,
    val acc: Float,
    val speed: Float,
    val bearing: Float,
    val alt: Float,
)

data class EffectiveState(
    val enabled: Boolean,
    val lat: Double?,
    val lon: Double?,
    val acc: Float,
    val speed: Float,
    val bearing: Float,
    val alt: Float,
    val wifiMode: Int,
    val compatPkgs: String,
    val jitter: Boolean,
    val stepSync: Boolean,
    val hideSelf: Boolean,
)
