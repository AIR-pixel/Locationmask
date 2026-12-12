package com.air.locspoof

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.floor

/**
 * NMEA-0183 报文重写器。
 *
 * 相比直接屏蔽 `registerGnssNmeaCallback`（导致调用方读不到任何 `$GPGGA` 而显露异常），
 * 本工具在保留原句型前缀（`$GP` / `$GN`）的基础上，将经纬度、海拔、速度、航向、
 * UTC 时间与校验和全部改写为与当前伪造坐标一致的合法 NMEA 语句。
 */
object NmeaSpoofer {

    private const val M_PER_SEC_TO_KNOTS = 1.9438444924406

    fun rewrite(
        raw: String,
        lat: Double,
        lon: Double,
        altMeters: Double,
        speedMps: Float,
        bearingDeg: Float,
        satCount: Int = 12,
        nowMillis: Long = System.currentTimeMillis(),
    ): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("$") || trimmed.length < 7) return raw
        val body = trimmed.substring(1).substringBefore('*')
        val parts = body.split(',')
        if (parts.size < 6) return raw

        val header = parts[0]
        val talker = header.take(2)
        val type = header.drop(2)

        val (latStr, ns) = toNmeaLat(lat)
        val (lonStr, ew) = toNmeaLon(lon)

        val utcTime = formatUtc(nowMillis, "HHmmss.SS")
        val utcDate = formatUtc(nowMillis, "ddMMyy")

        val rewrittenBody = when (type) {
            "GGA" -> {
                // $GPGGA,time,lat,N,lon,E,fixQuality,numSats,hdop,alt,M,geoid,M,,
                val altStr = String.format(Locale.US, "%.1f", altMeters)
                val sats = String.format(Locale.US, "%02d", satCount.coerceIn(4, 24))
                "$talker" + "GGA,$utcTime,$latStr,$ns,$lonStr,$ew,1,$sats,0.9,$altStr,M,0.0,M,,"
            }
            "RMC" -> {
                // $GPRMC,time,A,lat,N,lon,E,speedKnots,bearing,date,,,A
                val knots = String.format(Locale.US, "%.2f", speedMps * M_PER_SEC_TO_KNOTS)
                val track = String.format(Locale.US, "%.1f", ((bearingDeg % 360f) + 360f) % 360f)
                "$talker" + "RMC,$utcTime,A,$latStr,$ns,$lonStr,$ew,$knots,$track,$utcDate,,,A"
            }
            "GLL" -> {
                // $GPGLL,lat,N,lon,E,time,A,A
                "$talker" + "GLL,$latStr,$ns,$lonStr,$ew,$utcTime,A,A"
            }
            else -> return raw
        }

        val cs = checksum(rewrittenBody)
        val lineEnd = if (raw.endsWith("\r\n")) "\r\n" else if (raw.endsWith("\n")) "\n" else ""
        return "$$rewrittenBody*$cs$lineEnd"
    }

    private fun toNmeaLat(lat: Double): Pair<String, String> {
        val ns = if (lat >= 0) "N" else "S"
        val absLat = abs(lat)
        val deg = floor(absLat).toInt()
        val min = (absLat - deg) * 60.0
        return String.format(Locale.US, "%02d%07.4f", deg, min) to ns
    }

    private fun toNmeaLon(lon: Double): Pair<String, String> {
        val ew = if (lon >= 0) "E" else "W"
        val absLon = abs(lon)
        val deg = floor(absLon).toInt()
        val min = (absLon - deg) * 60.0
        return String.format(Locale.US, "%03d%07.4f", deg, min) to ew
    }

    private fun formatUtc(millis: Long, pattern: String): String {
        val sdf = SimpleDateFormat(pattern, Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(millis))
    }

    private fun checksum(body: String): String {
        var xor = 0
        for (ch in body) {
            xor = xor xor ch.code
        }
        return String.format(Locale.US, "%02X", xor and 0xFF)
    }
}
