package com.air.locspoof

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 轻量 GPX 1.1 解析与导出工具（无第三方依赖）。
 *
 * 支持标准 `<trkpt>` / `<rtept>` / `<wpt>` 节点，也兼容每行 `lat,lon` 的纯文本路线。
 */
object GpxCodec {

    data class Waypoint(val lat: Double, val lon: Double)

    private val GPX_PT = Regex(
        """<(?:trkpt|rtept|wpt)\b[^>]*?\blat\s*=\s*["']([-+]?\d+(?:\.\d+)?)["'][^>]*?\blon\s*=\s*["']([-+]?\d+(?:\.\d+)?)["']""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    private val GPX_PT_REV = Regex(
        """<(?:trkpt|rtept|wpt)\b[^>]*?\blon\s*=\s*["']([-+]?\d+(?:\.\d+)?)["'][^>]*?\blat\s*=\s*["']([-+]?\d+(?:\.\d+)?)["']""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    fun parse(text: String): List<Waypoint> {
        val pts = mutableListOf<Waypoint>()

        GPX_PT.findAll(text).forEach { m ->
            val lat = m.groupValues[1].toDoubleOrNull()
            val lon = m.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) {
                pts.add(Waypoint(lat, lon))
            }
        }
        if (pts.isNotEmpty()) return pts

        GPX_PT_REV.findAll(text).forEach { m ->
            val lon = m.groupValues[1].toDoubleOrNull()
            val lat = m.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) {
                pts.add(Waypoint(lat, lon))
            }
        }
        if (pts.isNotEmpty()) return pts

        // 回退：解析每行一对坐标（如 "39.9042, 116.4074"）
        val numRe = Regex("""-?\d{1,3}\.\d{3,}""")
        text.lineSequence().forEach { line ->
            val nums = numRe.findAll(line).mapNotNull { it.value.toDoubleOrNull() }.toList()
            if (nums.size >= 2) {
                val lat = nums[0]
                val lon = nums[1]
                if (lat in -90.0..90.0 && lon in -180.0..180.0) {
                    pts.add(Waypoint(lat, lon))
                }
            }
        }
        return pts
    }

    fun export(points: List<Waypoint>, name: String = "locationmask Route"): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val ts = sdf.format(Date())
        return buildString {
            appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            appendLine("""<gpx version="1.1" creator="locationmask" xmlns="http://www.topografix.com/GPX/1/1">""")
            appendLine("  <metadata><name>${escapeXml(name)}</name><time>$ts</time></metadata>")
            appendLine("  <trk>")
            appendLine("    <name>${escapeXml(name)}</name>")
            appendLine("    <trkseg>")
            for (p in points) {
                appendLine(
                    String.format(
                        Locale.US,
                        """      <trkpt lat="%.6f" lon="%.6f"></trkpt>""",
                        p.lat,
                        p.lon,
                    )
                )
            }
            appendLine("    </trkseg>")
            appendLine("  </trk>")
            appendLine("</gpx>")
        }
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
}
