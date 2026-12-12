package com.air.locspoof

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.util.Locale
import kotlin.math.sin
import kotlin.random.Random

/**
 * 后台路线连续模拟前台服务。
 *
 * 特点：
 * - 复用**单条持久化 `su` 会话**持续写入 `Settings.Secure`，全程只弹一次 root 授权提示，无刷屏；
 * - 按真实球面距离插值航点、自动计算真北方位角 `bearing`、叠加 ±8% 自然配速起伏；
 * - 支持 单次（ONCE）/ 循环（LOOP）/ 往返（PINGPONG）三种巡航模式；
 * - 通知栏实时显示当前进度与坐标，支持一键停止。
 */
class RouteService : Service() {

    companion object {
        private const val TAG = "LocSpoof/Route"
        private const val CHANNEL_ID = "locspoof_route"
        private const val NOTIF_ID = 2026

        const val ACTION_START = "com.air.locspoof.action.ROUTE_START"
        const val ACTION_STOP = "com.air.locspoof.action.ROUTE_STOP"
        const val ACTION_UPDATE = "com.air.locspoof.action.ROUTE_UPDATE"

        const val EXTRA_LATS = "lats"
        const val EXTRA_LONS = "lons"
        const val EXTRA_SPEED = "speed"
        const val EXTRA_ACC = "acc"
        const val EXTRA_ALT = "alt"
        const val EXTRA_MODE = "mode"

        const val EXTRA_CUR_LAT = "cur_lat"
        const val EXTRA_CUR_LON = "cur_lon"
        const val EXTRA_CUR_BEARING = "cur_bearing"
        const val EXTRA_CUR_SPEED = "cur_speed"
        const val EXTRA_PROGRESS = "progress"
        const val EXTRA_RUNNING = "running"

        const val MODE_ONCE = 0
        const val MODE_LOOP = 1
        const val MODE_PINGPONG = 2

        @Volatile var isRunning: Boolean = false
            private set

        fun start(
            ctx: Context,
            points: List<GpxCodec.Waypoint>,
            speedMps: Float,
            acc: Float,
            alt: Float,
            mode: Int,
        ) {
            val intent = Intent(ctx, RouteService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_LATS, points.map { it.lat }.toDoubleArray())
                putExtra(EXTRA_LONS, points.map { it.lon }.toDoubleArray())
                putExtra(EXTRA_SPEED, speedMps)
                putExtra(EXTRA_ACC, acc)
                putExtra(EXTRA_ALT, alt)
                putExtra(EXTRA_MODE, mode)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, RouteService::class.java).apply { action = ACTION_STOP })
        }
    }

    @Volatile private var worker: Thread? = null
    @Volatile private var stopFlag = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRoute()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val lats = intent.getDoubleArrayExtra(EXTRA_LATS)
                val lons = intent.getDoubleArrayExtra(EXTRA_LONS)
                if (lats == null || lons == null || lats.size < 2 || lats.size != lons.size) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val pts = lats.indices.map { GpxCodec.Waypoint(lats[it], lons[it]) }
                val speed = intent.getFloatExtra(EXTRA_SPEED, 1.5f).coerceIn(0.3f, 80f)
                val acc = intent.getFloatExtra(EXTRA_ACC, 5f).coerceIn(1f, 50f)
                val alt = intent.getFloatExtra(EXTRA_ALT, 45f)
                val mode = intent.getIntExtra(EXTRA_MODE, MODE_LOOP)
                startRoute(pts, speed, acc, alt, mode)
            }
        }
        return START_NOT_STICKY
    }

    private fun startRoute(
        points: List<GpxCodec.Waypoint>,
        baseSpeed: Float,
        acc: Float,
        alt: Float,
        mode: Int,
    ) {
        stopRoute()
        ensureChannel()
        val notif = buildNotification("准备启动路线模拟…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        stopFlag = false
        isRunning = true
        val t = Thread({ runLoop(points, baseSpeed, acc, alt, mode) }, "LocSpoofRoute")
        worker = t
        t.start()
    }

    private fun runLoop(
        rawPoints: List<GpxCodec.Waypoint>,
        baseSpeed: Float,
        acc: Float,
        alt: Float,
        mode: Int,
    ) {
        // 构造实际路径段
        var pts = rawPoints
        var segIdx = 0
        var segOffsetM = 0.0
        var forward = true
        var tickCount = 0

        val totalDistM = (0 until rawPoints.lastIndex).sumOf { i ->
            CoordTransform.distanceMeters(
                rawPoints[i].lat, rawPoints[i].lon,
                rawPoints[i + 1].lat, rawPoints[i + 1].lon,
            )
        }.coerceAtLeast(1.0)

        var suProc: Process? = null
        var suWriter: BufferedWriter? = null

        fun writeSu(cmd: String): Boolean {
            return runCatching {
                if (suProc == null || suWriter == null) {
                    val p = ProcessBuilder("su").redirectErrorStream(true).start()
                    suProc = p
                    suWriter = BufferedWriter(OutputStreamWriter(p.outputStream))
                }
                suWriter!!.write(cmd)
                suWriter!!.newLine()
                suWriter!!.flush()
                true
            }.onFailure {
                Log.w(TAG, "su write failed: ${it.message}")
                runCatching { suWriter?.close() }
                runCatching { suProc?.destroy() }
                suWriter = null
                suProc = null
            }.getOrDefault(false)
        }

        try {
            // 先确保开关已打开
            writeSu("settings put secure ${Prefs.SECURE_KEY} 1")

            while (!stopFlag) {
                val p1 = pts[segIdx]
                val p2 = pts[segIdx + 1]
                val segLen = CoordTransform.distanceMeters(p1.lat, p1.lon, p2.lat, p2.lon)

                if (segLen < 0.2) {
                    segIdx++
                    segOffsetM = 0.0
                    if (segIdx >= pts.lastIndex) {
                        when (mode) {
                            MODE_LOOP -> segIdx = 0
                            MODE_PINGPONG -> {
                                forward = !forward
                                pts = if (forward) rawPoints else rawPoints.reversed()
                                segIdx = 0
                            }
                            else -> break
                        }
                    }
                    continue
                }

                // 自然配速波动（低频正弦 + 微随机，±8%）
                val paceWave = 1.0 + 0.06 * sin(tickCount * 0.22) + (Random.nextDouble() - 0.5) * 0.04
                val curSpeed = (baseSpeed * paceWave).toFloat().coerceAtLeast(0.2f)
                val ratio = (segOffsetM / segLen).coerceIn(0.0, 1.0)
                val curLat = p1.lat + (p2.lat - p1.lat) * ratio
                val curLon = p1.lon + (p2.lon - p1.lon) * ratio
                val bearing = CoordTransform.bearingDegrees(p1.lat, p1.lon, p2.lat, p2.lon)

                val cfg = Config(
                    lat = curLat,
                    lon = curLon,
                    acc = acc,
                    speed = curSpeed,
                    bearing = bearing,
                    alt = alt,
                )
                writeSu(Prefs.buildGeoCommands(cfg))

                val coveredM = (0 until segIdx).sumOf { i ->
                    CoordTransform.distanceMeters(pts[i].lat, pts[i].lon, pts[i + 1].lat, pts[i + 1].lon)
                } + segOffsetM
                val progress = ((coveredM / totalDistM) * 100.0).toInt().coerceIn(0, 100)

                if (tickCount % 2 == 0) {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm?.notify(
                        NOTIF_ID,
                        buildNotification(
                            String.format(
                                Locale.US,
                                "%.5f, %.5f · %.1f m/s · %d%%",
                                curLat, curLon, curSpeed, progress,
                            )
                        )
                    )
                }

                broadcastState(true, curLat, curLon, bearing, curSpeed, progress)

                // 推进 1 秒（若一步跨越多个短航段，连续扣除每段实际长度）
                segOffsetM += curSpeed * 1.0
                var remLen = segLen
                while (segOffsetM >= remLen && !stopFlag) {
                    segOffsetM -= remLen
                    segIdx++
                    if (segIdx >= pts.lastIndex) {
                        when (mode) {
                            MODE_LOOP -> {
                                segIdx = 0
                            }
                            MODE_PINGPONG -> {
                                forward = !forward
                                pts = if (forward) rawPoints else rawPoints.reversed()
                                segIdx = 0
                            }
                            else -> {
                                // 到达终点：最后写一次终点静止状态
                                val endPt = pts.last()
                                writeSu(
                                    Prefs.buildGeoCommands(
                                        Config(endPt.lat, endPt.lon, acc, 0f, bearing, alt)
                                    )
                                )
                                broadcastState(false, endPt.lat, endPt.lon, bearing, 0f, 100)
                                stopFlag = true
                                break
                            }
                        }
                    }
                    remLen = CoordTransform.distanceMeters(
                        pts[segIdx].lat, pts[segIdx].lon,
                        pts[segIdx + 1].lat, pts[segIdx + 1].lon,
                    )
                    if (remLen < 0.2) break
                }

                tickCount++
                if (!stopFlag) {
                    try {
                        Thread.sleep(1000L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        } finally {
            // 停止时把 speed 归零，避免目标 App 以为仍在移动
            runCatching {
                suWriter?.write("settings put secure ${Prefs.SECURE_KEY}_speed 0.0\nexit\n")
                suWriter?.flush()
            }
            runCatching { suWriter?.close() }
            runCatching { suProc?.destroy() }
            isRunning = false
            broadcastState(false, 0.0, 0.0, 0f, 0f, 0)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopRoute() {
        stopFlag = true
        worker?.interrupt()
        worker = null
        isRunning = false
    }

    private fun broadcastState(
        running: Boolean,
        lat: Double,
        lon: Double,
        bearing: Float,
        speed: Float,
        progress: Int,
    ) {
        sendBroadcast(
            Intent(ACTION_UPDATE).apply {
                setPackage(packageName)
                putExtra(EXTRA_RUNNING, running)
                putExtra(EXTRA_CUR_LAT, lat)
                putExtra(EXTRA_CUR_LON, lon)
                putExtra(EXTRA_CUR_BEARING, bearing)
                putExtra(EXTRA_CUR_SPEED, speed)
                putExtra(EXTRA_PROGRESS, progress)
            }
        )
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "路线模拟服务",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        description = "在后台持续更新路线模拟坐标"
                    }
                )
            }
        }
    }

    private fun buildNotification(content: String): Notification {
        val openPi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPi = PendingIntent.getService(
            this,
            1,
            Intent(this, RouteService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_pin)
            .setContentTitle("LocSpoof 路线模拟运行中")
            .setContentText(content)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(0, "停止模拟", stopPi)
            .build()
    }

    override fun onDestroy() {
        stopRoute()
        super.onDestroy()
    }
}
