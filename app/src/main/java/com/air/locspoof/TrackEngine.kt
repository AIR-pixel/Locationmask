package com.air.locspoof

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

/**
 * 校园跑与拟真跑步轨迹引擎。
 *
 * 借鉴开源校园跑/运动轨迹模拟的物理运动学模型，提供：
 * 1. **标准 400m 田径操场跑道一键生成**（直道 84.39m + 半圆弯道 R=36.5m，支持任意旋转朝向、
 *    周长缩放与逆/顺时针，可在卫星图上精准对齐操场跑道线）；
 * 2. **Catmull-Rom 样条平滑**（将手绘折线航点转化为圆润弧线，避免生硬直角拐弯）；
 * 3. **拟真配速模型**（起步加速 ramp-up + 弯道曲率自然减速 + 三频正弦呼吸起伏 +
 *    轻度里程疲劳 + 微量随机噪声 + 横向 ±0.7m 自然摆动与温和海拔起伏）。
 */
object TrackEngine {

    /**
     * 以 `(centerLat, centerLon)` 为中心生成标准田径跑道闭环（WGS-84）。
     *
     * @param rotationDeg 跑道长轴旋转角（0°=标准南北向，90°=东西向）
     * @param perimeterMeters 目标单圈周长（默认 400m，可调 250~500m 适配不同操场或外道）
     * @param counterClockwise 是否逆时针（田径标准方向为 true）
     * @param samplesPerLap 每圈采样点数量
     */
    fun generateStandardTrack(
        centerLat: Double,
        centerLon: Double,
        rotationDeg: Float = 0f,
        perimeterMeters: Float = 400f,
        counterClockwise: Boolean = true,
        samplesPerLap: Int = 56,
    ): List<GpxCodec.Waypoint> {
        // 标准 400m 跑道第 1 道内沿参数：直道 L = 84.39m，半圆半径 R = 36.50m
        // 周长 = 2*L + 2*pi*R ≈ 398.11m，按目标周长等比例缩放
        val basePerimeter = 2.0 * 84.39 + 2.0 * PI * 36.50
        val scale = (perimeterMeters.coerceIn(200f, 600f)) / basePerimeter
        val straight = 84.39 * scale
        val radius = 36.50 * scale
        val halfStraight = straight / 2.0
        val arcLen = PI * radius
        val totalLen = 2.0 * straight + 2.0 * arcLen

        val radRot = Math.toRadians(rotationDeg.toDouble())
        val cosR = cos(radRot)
        val sinR = sin(radRot)
        val mPerDegLat = 111111.0
        val mPerDegLon = 111111.0 * cos(Math.toRadians(centerLat)).coerceAtLeast(0.1)

        val out = ArrayList<GpxCodec.Waypoint>(samplesPerLap + 1)
        for (i in 0..samplesPerLap) {
            val s = (i.toDouble() / samplesPerLap) * totalLen
            // 局部坐标：x=东，y=北（逆时针：东侧直道向北 → 北弯道 → 西侧直道向南 → 南弯道）
            var lx: Double
            var ly: Double
            when {
                s < straight -> {
                    lx = radius
                    ly = -halfStraight + s
                }
                s < straight + arcLen -> {
                    val theta = (s - straight) / radius // 0 .. PI
                    lx = radius * cos(theta)
                    ly = halfStraight + radius * sin(theta)
                }
                s < 2.0 * straight + arcLen -> {
                    val d = s - (straight + arcLen)
                    lx = -radius
                    ly = halfStraight - d
                }
                else -> {
                    val theta = PI + (s - (2.0 * straight + arcLen)) / radius // PI .. 2*PI
                    lx = radius * cos(theta)
                    ly = -halfStraight + radius * sin(theta)
                }
            }

            if (!counterClockwise) {
                lx = -lx
            }

            // 顺时针旋转 rotationDeg（0° 长轴指向正北）
            val eastM = lx * cosR + ly * sinR
            val northM = -lx * sinR + ly * cosR

            val lat = centerLat + northM / mPerDegLat
            val lon = centerLon + eastM / mPerDegLon
            out.add(GpxCodec.Waypoint(lat, lon))
        }
        return out
    }

    /**
     * 对任意航点列做 Catmull-Rom 样条平滑插值，生成圆润曲线。
     */
    fun smoothCatmullRom(
        raw: List<GpxCodec.Waypoint>,
        closedLoop: Boolean,
        subdivisionsPerSeg: Int = 6,
    ): List<GpxCodec.Waypoint> {
        if (raw.size < 3) return raw

        // 去掉相邻重合点，避免零长度段导致插值退化
        val pts = mutableListOf<GpxCodec.Waypoint>()
        for (p in raw) {
            if (pts.isEmpty() ||
                CoordTransform.distanceMeters(pts.last().lat, pts.last().lon, p.lat, p.lon) > 0.5
            ) {
                pts.add(p)
            }
        }
        if (pts.size < 3) return raw

        val isClosed = closedLoop &&
            CoordTransform.distanceMeters(pts.first().lat, pts.first().lon, pts.last().lat, pts.last().lon) < 30.0
        val core = if (isClosed && pts.size > 3) pts.dropLast(1) else pts
        val n = core.size
        val segCount = if (isClosed) n else n - 1

        fun at(idx: Int): GpxCodec.Waypoint = if (isClosed) {
            core[((idx % n) + n) % n]
        } else {
            core[idx.coerceIn(0, n - 1)]
        }

        val out = ArrayList<GpxCodec.Waypoint>(segCount * subdivisionsPerSeg + 1)
        for (i in 0 until segCount) {
            val p0 = at(i - 1)
            val p1 = at(i)
            val p2 = at(i + 1)
            val p3 = at(i + 2)
            // 短于 6m 的段减少细分，长段适当增加细分
            val segLen = CoordTransform.distanceMeters(p1.lat, p1.lon, p2.lat, p2.lon)
            val steps = when {
                segLen < 6.0 -> 2
                segLen > 120.0 -> (subdivisionsPerSeg * 2).coerceAtMost(14)
                else -> subdivisionsPerSeg
            }
            for (s in 0 until steps) {
                val t = s.toDouble() / steps
                val lat = catmullRom1D(p0.lat, p1.lat, p2.lat, p3.lat, t)
                val lon = catmullRom1D(p0.lon, p1.lon, p2.lon, p3.lon, t)
                out.add(GpxCodec.Waypoint(lat, lon))
            }
        }
        out.add(if (isClosed) core.first() else core.last())
        return out
    }

    private fun catmullRom1D(p0: Double, p1: Double, p2: Double, p3: Double, t: Double): Double {
        val t2 = t * t
        val t3 = t2 * t
        return 0.5 * (
            (2.0 * p1) +
                (-p0 + p2) * t +
                (2.0 * p0 - 5.0 * p1 + 4.0 * p2 - p3) * t2 +
                (-p0 + 3.0 * p1 - 3.0 * p2 + p3) * t3
            )
    }

    /** 计算航点序列总长度（米）。 */
    fun totalDistanceMeters(points: List<GpxCodec.Waypoint>): Double {
        if (points.size < 2) return 0.0
        var sum = 0.0
        for (i in 0 until points.lastIndex) {
            sum += CoordTransform.distanceMeters(
                points[i].lat, points[i].lon,
                points[i + 1].lat, points[i + 1].lon,
            )
        }
        return sum
    }

    /**
     * 估算某航段的弯道转角（0..180°），用于弯道自然减速。
     */
    fun turnAngleDegrees(
        prev: GpxCodec.Waypoint,
        cur: GpxCodec.Waypoint,
        next: GpxCodec.Waypoint,
    ): Float {
        val b1 = CoordTransform.bearingDegrees(prev.lat, prev.lon, cur.lat, cur.lon)
        val b2 = CoordTransform.bearingDegrees(cur.lat, cur.lon, next.lat, next.lon)
        var diff = abs(b2 - b1) % 360f
        if (diff > 180f) diff = 360f - diff
        return diff
    }

    /**
     * 拟真跑步速度模型（每 1 秒 tick 调一次）。
     *
     * 组合 5 个物理因子：
     * - 起步加速（前 14 秒平滑提速）
     * - 终点收尾（剩余 < 25m 时自然放缓）
     * - 里程微疲劳（每公里约衰减 1%，最多 5%）
     * - 弯道曲率减速（急弯最多减速 10%）
     * - 三频正弦呼吸节奏 + 轻量随机扰动
     */
    fun computeRealisticSpeed(
        baseSpeed: Float,
        elapsedSec: Int,
        coveredMeters: Double,
        remainingTargetMeters: Double?,
        turnDeg: Float,
        phaseSeed: Double,
    ): Float {
        // 起步加速 ramp-up
        val ramp = if (elapsedSec < 14) {
            0.68 + 0.32 * (elapsedSec / 14.0)
        } else 1.0

        // 目标里程终点前收尾减速
        val finishBrake = if (remainingTargetMeters != null && remainingTargetMeters < 25.0) {
            (0.65 + 0.35 * (remainingTargetMeters.coerceAtLeast(0.0) / 25.0))
        } else 1.0

        // 温和疲劳（3km 仅降 ~3%）
        val fatigue = (1.0 - (coveredMeters / 1000.0) * 0.011).coerceAtLeast(0.94)

        // 弯道减速
        val curveFactor = (1.0 - (turnDeg / 180.0) * 0.14).coerceIn(0.86, 1.0)

        // 三频正弦波（模拟步频呼吸周期）+ 轻微随机噪声
        val t = elapsedSec.toDouble() + phaseSeed
        val wave = 1.0 +
            0.045 * sin(t * 0.09) +
            0.025 * sin(t * 0.23 + 1.3) +
            0.015 * sin(t * 0.51 + 2.7) +
            (Random.nextDouble() - 0.5) * 0.035

        val raw = baseSpeed * ramp * finishBrake * fatigue * curveFactor * wave
        // 钳制在基准速度 ±20% 内，避免异常毛刺
        return raw.toFloat().coerceIn(
            (baseSpeed * 0.62f).coerceAtLeast(0.3f),
            baseSpeed * 1.18f,
        )
    }

    /**
     * 沿垂直于行进方向施加 ±0.75m 的平滑横向微摆动（避免 GPS 点像激光一样死贴跑道中线）。
     */
    fun applyLateralSway(
        lat: Double,
        lon: Double,
        bearingDeg: Float,
        swayMeters: Double,
    ): Pair<Double, Double> {
        val perpRad = Math.toRadians((bearingDeg + 90f).toDouble())
        val eastM = sin(perpRad) * swayMeters
        val northM = cos(perpRad) * swayMeters
        val dLat = northM / 111111.0
        val dLon = eastM / (111111.0 * cos(Math.toRadians(lat)).coerceAtLeast(0.1))
        return (lat + dLat) to (lon + dLon)
    }

    /** 将 m/s 格式化为跑步配速字符串，如 `5'12"/km`。 */
    fun formatPace(speedMps: Float): String {
        if (speedMps < 0.2f) return "--'--\"/km"
        val secPerKm = (1000.0 / speedMps).toInt().coerceIn(60, 3599)
        val min = secPerKm / 60
        val sec = secPerKm % 60
        return String.format(Locale.US, "%d'%02d\"/km", min, sec)
    }

    /** 根据速度估算对应步频（spm，步/分钟）。 */
    fun estimateCadence(speedMps: Float): Int {
        if (speedMps < 0.3f) return 0
        val stride = if (speedMps < 2.2f) {
            0.66 + (speedMps / 2.2) * 0.14
        } else {
            1.10 + ((speedMps - 2.2).coerceAtMost(3.5) / 3.5) * 0.24
        }
        return ((speedMps / stride) * 60.0).toInt().coerceIn(60, 210)
    }

    /** 格式化用时 `mm:ss` 或 `h:mm:ss`。 */
    fun formatDuration(totalSec: Int): String {
        val s = totalSec.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
        else String.format(Locale.US, "%02d:%02d", m, sec)
    }

    /** 计算两点欧氏近似距离（仅用于快速启发式）。 */
    fun approxDist(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double =
        hypot((lat2 - lat1) * 111111.0, (lon2 - lon1) * 111111.0 * cos(Math.toRadians(lat1)))
}
