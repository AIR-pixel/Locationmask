package com.air.locspoof

import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock

/**
 * 构造物理自洽的伪造 Location 对象。
 *
 * 关键自洽约束：
 * 1. `elapsedRealtimeNanos` 必须为真实当前时钟，否则会被系统年龄校验或 SDK 当陈旧数据丢弃；
 * 2. `provider` 与精度必须匹配：`network` 现实精度为 30m~2km，`network + 5m` 会被高德/百度等 SDK
 *    判为脏数据直接扔掉；同理 `network` 不应携带 GPS 卫星星历 extras；
 * 3. `verticalAccuracyMeters` / `speedAccuracyMetersPerSecond` / `bearingAccuracyDegrees`
 *    等运动学字段补齐，避免结构化比对异常。
 */
object FakeLoc {

    const val SAT_COUNT = 12

    fun build(
        cfg: Config,
        provider: String = LocationManager.GPS_PROVIDER,
        maxCn0: Int = 42,
        meanCn0: Int = 34,
    ): Location {
        val isNetwork = provider == LocationManager.NETWORK_PROVIDER
        val acc = if (isNetwork) cfg.acc.coerceAtLeast(30f) else cfg.acc.coerceAtLeast(1f)
        return Location(provider).apply {
            latitude = cfg.lat
            longitude = cfg.lon
            accuracy = acc
            altitude = cfg.alt.toDouble()
            speed = cfg.speed
            bearing = cfg.bearing
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                verticalAccuracyMeters = acc
                speedAccuracyMetersPerSecond = if (isNetwork) 0.6f else 0.15f
                bearingAccuracyDegrees = if (isNetwork) 12f else 1.5f
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                isMock = false
            }

            if (!isNetwork) {
                extras = Bundle().apply {
                    putInt("satellites", SAT_COUNT)
                    putInt("maxCn0", maxCn0)
                    putInt("meanCn0", meanCn0)
                }
            }
        }
    }
}
