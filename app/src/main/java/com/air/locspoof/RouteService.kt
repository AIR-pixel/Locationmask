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
 * 校园跑 & 连续路线模拟前台服务。
 *
 * 能力亮点：
 * - 单一持久化 `su` 会话写入 `Settings.Secure`（全程无 Magisk 提示刷屏）；
 * - 可选 Catmull-Rom 弯道平滑与拟真跑步运动学模型（起步加速 + 弯道减速 + 轻度疲劳 + 横向微摆动 + 温和海拔起伏）；
 * - 支持 **目标里程自动停表**（如 2.0 / 3.0 / 5.0 km，到达终点前自然收尾降速）、**暂停 / 继续**；
 * - 实时广播完整跑步遥测（距离、用时、实时配速、估算步频与步数），通知栏提供快捷暂停/停止。
 */
class RouteService : Service() {

    companion object {
        private const val TAG = "LocSpoof/Route"
        private const val CHANNEL_ID = "locspoof_route"
        private const val NOTIF_ID = 2026

        const val ACTION_START = "com.air.locspoof.action.ROUTE_START"
        const val ACTION_STOP = "com.air.locspoof.action.ROUTE_STOP"
        const val ACTION_PAUSE_TOGGLE = "com.air.locspoof.action.ROUTE_PAUSE_TOGGLE"
        const val ACTION_UPDATE = "com.air.locspoof.action.ROUTE_UPDATE"

        const val EXTRA_LATS = "lats"
        const val EXTRA_LONS = "lons"
        const val EXTRA_SPEED = "speed"
        const val EXTRA_ACC = "acc"
        const val EXTRA_ALT = "alt"
        const val EXTRA_MODE = "mode"
        const val EXTRA_TARGET_KM = "target_km"
        const val EXTRA_SMOOTH = "smooth"
        const val EXTRA_REALISTIC = "realistic"

        const val EXTRA_CUR_LAT = "cur_lat"
        const val EXTRA_CUR_LON = "cur_lon"
        const val EXTRA_CUR_BEARING = "cur_bearing"
        const val EXTRA_CUR_SPEED = "cur_speed"
        const val EXTRA_PROGRESS = "progress"
        const val EXTRA_RUNNING = "running"
        const val EXTRA_PAUSED = "paused"
        const val EXTRA_DIST_M = "dist_m"
        const val EXTRA_TARGET_M = "target_m"
        const val EXTRA_ELAPSED_SEC = "elapsed_sec"
        const val EXTRA_CADENCE = "cadence"
        const val EXTRA_STEPS = "steps"
        const val EXTRA_FINISHED = "finished"

        const val MODE_ONCE = 0
        const val MODE_LOOP = 1
        const val MODE_PINGPONG = 2

        @Volatile var isRunning: Boolean = false
            private set
        @Volatile var isPaused: Boolean = false
            private set

        fun start(
            ctx: Context,
            points: List<GpxCodec.Waypoint>,
            speedMps: Float,
            acc: Float,
            alt: Float,
            mode: Int,
            targetKm: Float = 0f,
            smooth: Boolean = true,
            realisticPace: Boolean = true,
        ) {
            val intent = Intent(ctx, RouteService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_LATS, points.map { it.lat }.toDoubleArray())
                putExtra(EXTRA_LONS, points.map { it.lon }.toDoubleArray())
                putExtra(EXTRA_SPEED, speedMps)
                putExtra(EXTRA_ACC, acc)
                putExtra(EXTRA_ALT, alt)
                putExtra(EXTRA_MODE, mode)
                putExtra(EXTRA_TARGET_KM, targetKm)
                putExtra(EXTRA_SMOOTH, smooth)
                putExtra(EXTRA_REALISTIC, realisticPace)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }

        fun togglePause(ctx: Context) {
            ctx.startService(Intent(ctx, RouteService::class.java).apply { action = ACTION_PAUSE_TOGGLE })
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
            ACTION_PAUSE_TOGGLE -> {
                if (isRunning) {
                    isPaused = !isPaused
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val lats = intent.getDoubleArrayExtra(EXTRA_LATS)
                val lons = intent.getDoubleArrayExtra(EXTRA_LONS)
                if (lats == null || lons == null || lats.size < 2 || lats.size != lons.size) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val rawPts = lats.indices.map { GpxCodec.Waypoint(lats[it], lons[it]) }
                val speed = intent.getFloatExtra(EXTRA_SPEED, 3.0f).coerceIn(0.3f, 80f)
                val acc = intent.getFloatExtra(EXTRA_ACC, 5f).coerceIn(1f, 50f)
                val alt = intent.getFloatExtra(EXTRA_ALT, 45f)
                val mode = intent.getIntExtra(EXTRA_MODE, MODE_LOOP)
                val targetKm = intent.getFloatExtra(EXTRA_TARGET_KM, 0f)
                val smooth = intent.getBooleanExtra(EXTRA_SMOOTH, true)
                val realistic = intent.getBooleanExtra(EXTRA_REALISTIC, true)

                val effectivePts = if (smooth && rawPts.size >= 3) {
                    TrackEngine.smoothCatmullRom(rawPts, closedLoop = mode == MODE_LOOP)
                } else {
                    rawPts
                }
                startRoute(effectivePts, speed, acc, alt, mode, targetKm, realistic)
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
        targetKm: Float,
        realistic: Boolean,
    ) {
        stopRoute()
        ensureChannel()
        val notif = buildNotification("准备开始模拟…", paused = false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        stopFlag = false
        isPaused = false
        isRunning = true
        val t = Thread(
            { runLoop(points, baseSpeed, acc, alt, mode, targetKm, realistic) },
            "LocSpoofRoute",
        )
        worker = t
        t.start()
    }

    private fun runLoop(
        rawPoints: List<GpxCodec.Waypoint>,
        baseSpeed: Float,
        acc: Float,
        baseAlt: Float,
        mode: Int,
        targetKm: Float,
        realistic: Boolean,
    ) {
        var pts = rawPoints
        var segIdx = 0
        var segOffsetM = 0.0
        var forward = true
        var elapsedSec = 0
        var coveredTotalM = 0.0
        var estSteps = 0.0
        var finishedGoal = false
        val phaseSeed = Random.nextDouble(0.0, 20.0)

        val lapDistM = TrackEngine.totalDistanceMeters(rawPoints).coerceAtLeast(1.0)
        val targetMeters = if (targetKm > 0.05f) targetKm * 1000.0 else 0.0
        val effectiveMode = if (targetMeters > 0.0 && mode == MODE_ONCE) MODE_LOOP else mode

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

        var lastLat = pts.first().lat
        var lastLon = pts.first().lon
        var lastBearing = 0f
        var pausedNotified = false

        try {
            writeSu("settings put secure ${Prefs.SECURE_KEY} 1")

            while (!stopFlag) {
                if (isPaused) {
                    if (!pausedNotified) {
                        pausedNotified = true
                        writeSu("settings put secure ${Prefs.SECURE_KEY}_speed 0.0")
                        updateNotification(
                            String.format(
                                Locale.US,
                                "已暂停 · %.2f km · %s",
                                coveredTotalM / 1000.0,
                                TrackEngine.formatDuration(elapsedSec),
                            ),
                            paused = true,
                        )
                    }
                    val progress = computeProgress(coveredTotalM, targetMeters, lapDistM, pts, segIdx, segOffsetM)
                    broadcastState(
                        running = true,
                        paused = true,
                        lat = lastLat,
                        lon = lastLon,
                        bearing = lastBearing,
                        speed = 0f,
                        progress = progress,
                        distM = coveredTotalM,
                        targetM = targetMeters,
                        elapsedSec = elapsedSec,
                        cadence = 0,
                        steps = estSteps.toInt(),
                        finished = false,
                    )
                    try {
                        Thread.sleep(500L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                pausedNotified = false

                val p1 = pts[segIdx]
                val p2 = pts[segIdx + 1]
                val segLen = CoordTransform.distanceMeters(p1.lat, p1.lon, p2.lat, p2.lon)
                if (segLen < 0.2) {
                    segIdx++
                    segOffsetM = 0.0
                    if (segIdx >= pts.lastIndex) {
                        when (effectiveMode) {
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

                val turnDeg = if (segIdx + 2 < pts.size) {
                    TrackEngine.turnAngleDegrees(p1, p2, pts[segIdx + 2])
                } else 0f
                val remTarget = if (targetMeters > 0.0) (targetMeters - coveredTotalM).coerceAtLeast(0.0) else null

                val curSpeed = if (realistic) {
                    TrackEngine.computeRealisticSpeed(
                        baseSpeed = baseSpeed,
                        elapsedSec = elapsedSec,
                        coveredMeters = coveredTotalM,
                        remainingTargetMeters = remTarget,
                        turnDeg = turnDeg,
                        phaseSeed = phaseSeed,
                    )
                } else {
                    (baseSpeed * (1.0 + 0.04 * sin(elapsedSec * 0.2))).toFloat().coerceAtLeast(0.2f)
                }

                val ratio = (segOffsetM / segLen).coerceIn(0.0, 1.0)
                val baseLat = p1.lat + (p2.lat - p1.lat) * ratio
                val baseLon = p1.lon + (p2.lon - p1.lon) * ratio
                val bearing = CoordTransform.bearingDegrees(p1.lat, p1.lon, p2.lat, p2.lon)

                // 横向自然微摆动 + 温和海拔起伏
                val (curLat, curLon) = if (realistic) {
                    val sway = 0.65 * sin(elapsedSec * 0.17 + phaseSeed)
                    TrackEngine.applyLateralSway(baseLat, baseLon, bearing, sway)
                } else {
                    baseLat to baseLon
                }
                val curAlt = if (realistic) {
                    (baseAlt + 1.4f * sin(elapsedSec * 0.06 + phaseSeed).toFloat())
                } else {
                    baseAlt
                }

                lastLat = curLat
                lastLon = curLon
                lastBearing = bearing

                writeSu(
                    Prefs.buildGeoCommands(
                        Config(curLat, curLon, acc, curSpeed, bearing, curAlt)
                    )
                )

                val cadence = TrackEngine.estimateCadence(curSpeed)
                estSteps += cadence / 60.0
                val progress = computeProgress(coveredTotalM, targetMeters, lapDistM, pts, segIdx, segOffsetM)

                if (elapsedSec % 2 == 0) {
                    val distPart = if (targetMeters > 0.0) {
                        String.format(Locale.US, "%.2f/%.2f km", coveredTotalM / 1000.0, targetMeters / 1000.0)
                    } else {
                        String.format(Locale.US, "%.2f km", coveredTotalM / 1000.0)
                    }
                    updateNotification(
                        "$distPart · ${TrackEngine.formatPace(curSpeed)} · $cadence spm",
                        paused = false,
                    )
                }

                broadcastState(
                    running = true,
                    paused = false,
                    lat = curLat,
                    lon = curLon,
                    bearing = bearing,
                    speed = curSpeed,
                    progress = progress,
                    distM = coveredTotalM,
                    targetM = targetMeters,
                    elapsedSec = elapsedSec,
                    cadence = cadence,
                    steps = estSteps.toInt(),
                    finished = false,
                )

                // 推进 1 秒
                val stepM = curSpeed * 1.0
                coveredTotalM += stepM
                segOffsetM += stepM
                elapsedSec++

                // 检查是否达成目标里程
                if (targetMeters > 0.0 && coveredTotalM >= targetMeters) {
                    finishedGoal = true
                    writeSu(Prefs.buildGeoCommands(Config(curLat, curLon, acc, 0f, bearing, curAlt)))
                    broadcastState(
                        running = false,
                        paused = false,
                        lat = curLat,
                        lon = curLon,
                        bearing = bearing,
                        speed = 0f,
                        progress = 100,
                        distM = coveredTotalM,
                        targetM = targetMeters,
                        elapsedSec = elapsedSec,
                        cadence = 0,
                        steps = estSteps.toInt(),
                        finished = true,
                    )
                    break
                }

                var remLen = segLen
                while (segOffsetM >= remLen && !stopFlag) {
                    segOffsetM -= remLen
                    segIdx++
                    if (segIdx >= pts.lastIndex) {
                        when (effectiveMode) {
                            MODE_LOOP -> segIdx = 0
                            MODE_PINGPONG -> {
                                forward = !forward
                                pts = if (forward) rawPoints else rawPoints.reversed()
                                segIdx = 0
                            }
                            else -> {
                                finishedGoal = true
                                val endPt = pts.last()
                                writeSu(
                                    Prefs.buildGeoCommands(
                                        Config(endPt.lat, endPt.lon, acc, 0f, bearing, curAlt)
                                    )
                                )
                                broadcastState(
                                    running = false,
                                    paused = false,
                                    lat = endPt.lat,
                                    lon = endPt.lon,
                                    bearing = bearing,
                                    speed = 0f,
                                    progress = 100,
                                    distM = coveredTotalM,
                                    targetM = targetMeters,
                                    elapsedSec = elapsedSec,
                                    cadence = 0,
                                    steps = estSteps.toInt(),
                                    finished = true,
                                )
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

                if (!stopFlag) {
                    try {
                        Thread.sleep(1000L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        } finally {
            runCatching {
                suWriter?.write("settings put secure ${Prefs.SECURE_KEY}_speed 0.0\nexit\n")
                suWriter?.flush()
            }
            runCatching { suWriter?.close() }
            runCatching { suProc?.destroy() }
            isRunning = false
            isPaused = false
            if (!finishedGoal) {
                broadcastState(
                    running = false,
                    paused = false,
                    lat = lastLat,
                    lon = lastLon,
                    bearing = lastBearing,
                    speed = 0f,
                    progress = 0,
                    distM = coveredTotalM,
                    targetM = targetMeters,
                    elapsedSec = elapsedSec,
                    cadence = 0,
                    steps = estSteps.toInt(),
                    finished = false,
                )
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun computeProgress(
        coveredTotalM: Double,
        targetMeters: Double,
        lapDistM: Double,
        pts: List<GpxCodec.Waypoint>,
        segIdx: Int,
        segOffsetM: Double,
    ): Int {
        if (targetMeters > 0.0) {
            return ((coveredTotalM / targetMeters) * 100.0).toInt().coerceIn(0, 100)
        }
        val lapCovered = (0 until segIdx).sumOf { i ->
            CoordTransform.distanceMeters(pts[i].lat, pts[i].lon, pts[i + 1].lat, pts[i + 1].lon)
        } + segOffsetM
        return ((lapCovered / lapDistM) * 100.0).toInt().coerceIn(0, 100)
    }

    private fun stopRoute() {
        stopFlag = true
        isPaused = false
        worker?.interrupt()
        worker = null
        isRunning = false
    }

    private fun broadcastState(
        running: Boolean,
        paused: Boolean,
        lat: Double,
        lon: Double,
        bearing: Float,
        speed: Float,
        progress: Int,
        distM: Double,
        targetM: Double,
        elapsedSec: Int,
        cadence: Int,
        steps: Int,
        finished: Boolean,
    ) {
        sendBroadcast(
            Intent(ACTION_UPDATE).apply {
                setPackage(packageName)
                putExtra(EXTRA_RUNNING, running)
                putExtra(EXTRA_PAUSED, paused)
                putExtra(EXTRA_CUR_LAT, lat)
                putExtra(EXTRA_CUR_LON, lon)
                putExtra(EXTRA_CUR_BEARING, bearing)
                putExtra(EXTRA_CUR_SPEED, speed)
                putExtra(EXTRA_PROGRESS, progress)
                putExtra(EXTRA_DIST_M, distM)
                putExtra(EXTRA_TARGET_M, targetM)
                putExtra(EXTRA_ELAPSED_SEC, elapsedSec)
                putExtra(EXTRA_CADENCE, cadence)
                putExtra(EXTRA_STEPS, steps)
                putExtra(EXTRA_FINISHED, finished)
            }
        )
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "校园跑 / 路线模拟", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }

    private fun updateNotification(content: String, paused: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIF_ID, buildNotification(content, paused))
    }

    private fun buildNotification(content: String, paused: Boolean): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pausePi = PendingIntent.getService(
            this, 2, Intent(this, RouteService::class.java).apply { action = ACTION_PAUSE_TOGGLE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, RouteService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_pin)
            .setContentTitle(if (paused) "LocSpoof 模拟已暂停" else "LocSpoof 校园跑 / 路线模拟中")
            .setContentText(content)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(0, if (paused) "继续" else "暂停", pausePi)
            .addAction(0, "停止", stopPi)
            .build()
    }

    override fun onDestroy() {
        stopRoute()
        super.onDestroy()
    }
}
