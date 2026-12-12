package com.air.locspoof

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 真实轨迹（录制结果）的持久化存储。
 *
 * 一条轨迹 = 一次实地示范跑圈期间采到的 **真实** 数据序列：
 * - 位置：纬度 / 经度 / 海拔 / 速度 / 航向 / 精度（来自系统 LocationManager 真实回包）；
 * - 计步：硬件 `TYPE_STEP_COUNTER` 累计值（未做任何合成）；
 * - 气压：`TYPE_PRESSURE` 原始 hPa（设备无气压计时为 -1，重演时按海拔换算）。
 *
 * 采样点按相对录制起点的毫秒时间戳保存（通常约 1 Hz），重演时按时间轴线性插值，
 * 因此速度、步频、海拔起伏都是「原样回放」而不是重新合成。
 *
 * 落盘格式（JSON，samples 用紧凑数组以控制体积）：
 * ```
 * {"v":1,"id":"tr_1700000000000","name":"…","createdAt":…,"durationMs":…,"distanceM":…,
 *  "samples":[[t,lat,lon,alt,speed,bearing,acc,steps,pressure], …]}
 * ```
 */
object TraceStore {

    private const val FORMAT_VERSION = 1

    /** 单个采样点。 */
    data class Sample(
        val t: Long,
        val lat: Double,
        val lon: Double,
        val alt: Float,
        val speed: Float,
        val bearing: Float,
        val acc: Float,
        val steps: Float,
        val pressure: Float,
    )

    /** 一条完整轨迹。 */
    data class Trace(
        val id: String,
        val name: String,
        val createdAt: Long,
        val durationMs: Long,
        val distanceM: Double,
        val samples: List<Sample>,
    ) {
        /** 录制期间的真实步数增量。 */
        val stepCount: Float
            get() = if (samples.size < 2) 0f
            else (samples.last().steps - samples.first().steps).coerceAtLeast(0f)

        val hasSteps: Boolean get() = stepCount > 0f
        val hasPressure: Boolean get() = samples.any { it.pressure > 0f }

        /** 平均步频（步/分钟）。 */
        val avgCadence: Int
            get() {
                if (durationMs < 1000L || stepCount <= 0f) return 0
                return ((stepCount / (durationMs / 1000.0)) * 60.0).toInt()
            }
    }

    /** 轨迹库列表用的轻量元信息。 */
    data class Meta(
        val id: String,
        val name: String,
        val createdAt: Long,
        val durationMs: Long,
        val distanceM: Double,
        val sampleCount: Int,
        val stepCount: Float,
        val hasPressure: Boolean,
    )

    private fun dir(ctx: Context): File =
        File(ctx.filesDir, "traces").apply { if (!exists()) mkdirs() }

    private fun fileOf(ctx: Context, id: String): File = File(dir(ctx), "$id.json")

    private fun sanitizeId(id: String): String = id.filter { it.isLetterOrDigit() || it == '_' || it == '-' }

    /** 保存一条轨迹，返回落盘后的对象；样本不足 2 个时返回 null。 */
    fun save(
        ctx: Context,
        name: String,
        samples: List<Sample>,
        id: String = "tr_${System.currentTimeMillis()}",
    ): Trace? {
        if (samples.size < 2) return null
        val durationMs = (samples.last().t - samples.first().t).coerceAtLeast(0L)
        val trace = Trace(
            id = sanitizeId(id),
            name = name,
            createdAt = System.currentTimeMillis(),
            durationMs = durationMs,
            distanceM = distanceOf(samples),
            samples = samples,
        )
        return runCatching {
            fileOf(ctx, trace.id).writeText(encode(trace))
            trace
        }.getOrNull()
    }

    fun list(ctx: Context): List<Meta> {
        val files = dir(ctx).listFiles()?.filter { it.isFile && it.name.endsWith(".json") } ?: return emptyList()
        return files.mapNotNull { f ->
            runCatching { decode(f.readText()) }.getOrNull()?.let { metaOf(it) }
        }.sortedByDescending { it.createdAt }
    }

    fun load(ctx: Context, id: String): Trace? = runCatching {
        val f = fileOf(ctx, sanitizeId(id))
        if (!f.isFile) return null
        decode(f.readText())
    }.getOrNull()

    fun delete(ctx: Context, id: String): Boolean =
        runCatching { fileOf(ctx, sanitizeId(id)).delete() }.getOrDefault(false)

    fun rename(ctx: Context, id: String, newName: String): Boolean {
        val trace = load(ctx, id) ?: return false
        val renamed = trace.copy(name = newName.trim().ifEmpty { trace.name })
        return runCatching {
            fileOf(ctx, renamed.id).writeText(encode(renamed))
            true
        }.getOrDefault(false)
    }

    fun metaOf(trace: Trace): Meta = Meta(
        id = trace.id,
        name = trace.name,
        createdAt = trace.createdAt,
        durationMs = trace.durationMs,
        distanceM = trace.distanceM,
        sampleCount = trace.samples.size,
        stepCount = trace.stepCount,
        hasPressure = trace.hasPressure,
    )

    fun distanceOf(samples: List<Sample>): Double {
        if (samples.size < 2) return 0.0
        var sum = 0.0
        for (i in 0 until samples.lastIndex) {
            val a = samples[i]
            val b = samples[i + 1]
            sum += CoordTransform.distanceMeters(a.lat, a.lon, b.lat, b.lon)
        }
        return sum
    }

    // ---- JSON 编解码 ----

    private fun encode(trace: Trace): String {
        val arr = JSONArray()
        for (s in trace.samples) {
            arr.put(
                JSONArray()
                    .put(s.t)
                    .put(s.lat)
                    .put(s.lon)
                    .put(s.alt.toDouble())
                    .put(s.speed.toDouble())
                    .put(s.bearing.toDouble())
                    .put(s.acc.toDouble())
                    .put(s.steps.toDouble())
                    .put(s.pressure.toDouble())
            )
        }
        return JSONObject().apply {
            put("v", FORMAT_VERSION)
            put("id", trace.id)
            put("name", trace.name)
            put("createdAt", trace.createdAt)
            put("durationMs", trace.durationMs)
            put("distanceM", trace.distanceM)
            put("samples", arr)
        }.toString()
    }

    private fun decode(text: String): Trace {
        val obj = JSONObject(text)
        val arr = obj.optJSONArray("samples") ?: JSONArray()
        val samples = ArrayList<Sample>(arr.length())
        for (i in 0 until arr.length()) {
            val a = arr.optJSONArray(i) ?: continue
            val lat = a.optDouble(1, Double.NaN)
            val lon = a.optDouble(2, Double.NaN)
            if (lat.isNaN() || lon.isNaN()) continue
            samples.add(
                Sample(
                    t = a.optLong(0, 0L),
                    lat = lat,
                    lon = lon,
                    alt = a.optDouble(3, 0.0).toFloat(),
                    speed = a.optDouble(4, 0.0).toFloat(),
                    bearing = a.optDouble(5, 0.0).toFloat(),
                    acc = a.optDouble(6, 5.0).toFloat(),
                    steps = a.optDouble(7, -1.0).toFloat(),
                    pressure = a.optDouble(8, -1.0).toFloat(),
                )
            )
        }
        return Trace(
            id = obj.optString("id"),
            name = obj.optString("name", "未命名轨迹"),
            createdAt = obj.optLong("createdAt", 0L),
            durationMs = obj.optLong("durationMs", 0L),
            distanceM = obj.optDouble("distanceM", 0.0),
            samples = samples,
        )
    }

    // ---- GPX 互操作 ----

    private val PT_FULL = Regex(
        """<(trkpt|rtept|wpt)\b([^>]*?)(?:/>|>(.*?)</\1>)""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val ATTR_LAT = Regex("""\blat\s*=\s*["']([-+]?\d+(?:\.\d+)?)["']""", RegexOption.IGNORE_CASE)
    private val ATTR_LON = Regex("""\blon\s*=\s*["']([-+]?\d+(?:\.\d+)?)["']""", RegexOption.IGNORE_CASE)
    private val TAG_ELE = Regex("""<ele>\s*([-+]?\d+(?:\.\d+)?)\s*</ele>""", RegexOption.IGNORE_CASE)
    private val TAG_TIME = Regex("""<time>\s*([^<]+?)\s*</time>""", RegexOption.IGNORE_CASE)

    private fun iso(fmt: String) = SimpleDateFormat(fmt, Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    /** 导出为带海拔与时间的 GPX 1.1。 */
    fun toGpx(trace: Trace): String {
        val sdf = iso("yyyy-MM-dd'T'HH:mm:ss'Z'")
        return buildString {
            appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            appendLine("""<gpx version="1.1" creator="locationmask" xmlns="http://www.topografix.com/GPX/1/1">""")
            appendLine("  <metadata><name>${esc(trace.name)}</name></metadata>")
            appendLine("  <trk><name>${esc(trace.name)}</name><trkseg>")
            for (s in trace.samples) {
                appendLine(
                    String.format(
                        Locale.US,
                        """      <trkpt lat="%.7f" lon="%.7f"><ele>%.2f</ele><time>%s</time></trkpt>""",
                        s.lat,
                        s.lon,
                        s.alt,
                        sdf.format(Date(trace.createdAt + s.t)),
                    )
                )
            }
            appendLine("    </trkseg></trk>")
            appendLine("</gpx>")
        }
    }

    /**
     * 从 GPX 文本导入轨迹（无计步 / 气压数据，重演时步频按速度合成）。
     * 返回 null 表示没解析出至少 2 个有效点。
     */
    fun fromGpx(text: String, name: String): Trace? {
        val pts = ArrayList<Sample>()
        var baseTime = -1L
        for (m in PT_FULL.findAll(text)) {
            val attrs = m.groupValues[2]
            val inner = m.groupValues[3]
            val lat = ATTR_LAT.find(attrs)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: continue
            val lon = ATTR_LON.find(attrs)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: continue
            if (lat !in -90.0..90.0 || lon !in -180.0..180.0) continue
            val ele = TAG_ELE.find(inner)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: 0.0
            val timeMs = TAG_TIME.find(inner)?.groupValues?.getOrNull(1)?.let { parseIso(it) } ?: -1L
            if (baseTime < 0L && timeMs > 0L) baseTime = timeMs
            val t = if (timeMs > 0L && baseTime > 0L) timeMs - baseTime else pts.size * 1000L
            pts.add(
                Sample(
                    t = t,
                    lat = lat,
                    lon = lon,
                    alt = ele.toFloat(),
                    speed = 0f,
                    bearing = 0f,
                    acc = 5f,
                    steps = -1f,
                    pressure = -1f,
                )
            )
        }
        if (pts.size < 2) return null
        val filled = ArrayList<Sample>(pts.size)
        for (i in pts.indices) {
            val cur = pts[i]
            val next = pts.getOrNull(i + 1)
            val prev = pts.getOrNull(i - 1)
            val ref = next ?: prev
            var speed = cur.speed
            var bearing = cur.bearing
            if (ref != null) {
                val dt = ((ref.t - cur.t).coerceAtLeast(1L)) / 1000.0
                val d = CoordTransform.distanceMeters(cur.lat, cur.lon, ref.lat, ref.lon)
                speed = (d / dt).toFloat().coerceIn(0f, 40f)
                bearing = CoordTransform.bearingDegrees(cur.lat, cur.lon, ref.lat, ref.lon)
            }
            filled.add(cur.copy(speed = speed, bearing = bearing))
        }
        val durationMs = (filled.last().t - filled.first().t).coerceAtLeast(0L)
        return Trace(
            id = "tr_${System.currentTimeMillis()}",
            name = name,
            createdAt = System.currentTimeMillis(),
            durationMs = durationMs,
            distanceM = distanceOf(filled),
            samples = filled,
        )
    }

    private fun parseIso(s: String): Long {
        val clean = s.trim().removeSuffix("Z").substringBefore('.').let { "$it Z" }
        for (fmt in arrayOf("yyyy-MM-dd'T'HH:mm:ss Z", "yyyy-MM-dd'T'HH:mm:ss'Z'")) {
            val parsed = runCatching { iso(fmt).parse(clean) }.getOrNull()
            if (parsed != null) return parsed.time
        }
        return -1L
    }

    private fun esc(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
}
