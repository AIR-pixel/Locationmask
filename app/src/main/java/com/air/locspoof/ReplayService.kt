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
import java.util.Locale
import kotlin.math.abs

/**
 * 轨迹重演服务：把 [TraceStore] 里录好的 **真实** 轨迹按时间轴原样回放。
 *
 * 与 [RouteService]（合成运动学）不同，这里不做任何拟真建模：
 * - 位置 / 海拔 / 速度 / 航向 / 精度全部来自录制样本，按录制时的时间间隔线性插值；
 * - 计步把录制时的累计步数增量写进 `Settings.Secure`，由 [SensorHooks] 投递给目标 App；
 * - 气压把录制时的 hPa 原值写进 `Settings.Secure`，由 [SensorHooks] 投递给气压监听者
 *   （录制时设备没有气压计，则由 [SensorHooks] 按回放海拔换算标准大气压）。
 *
 * 支持单次 / 循环 / 往返、倍速与目标里程自动停表；tick 为 0.5 秒，比 1 秒更平滑。
 */
class ReplayService : Service() {

    companion object {
        private const val TAG = "locationmask/Replay"
        private const val CHANNEL_ID = "locspoof_replay"
        private const val NOTIF_ID = 2029
        private const val TICK_MS = 500L

        const val ACTION_START = "com.air.locspoof.action.REPLAY_START"
        const val ACTION_STOP = "com.air.locspoof.action.REPLAY_STOP"
        const val ACTION_PAUSE_TOGGLE = "com.air.locspoof.action.REPLAY_PAUSE_TOGGLE"
        const val ACTION_ERROR = "com.air.locspoof.action.REPLAY_ERROR"

        const val EXTRA_TRACE_ID = "trace_id"
        const val EXTRA_MODE = "mode"
        const val EXTRA_SCALE = "scale"
        const val EXTRA_TARGET_KM = "target_km"
        const val EXTRA_MESSAGE = "message"

        const val MODE_ONCE = 0
        const val MODE_LOOP = 1
        const val MODE_PINGPONG = 2

        @Volatile var isRunning: Boolean = false
            private set
        @Volatile var isPaused: Boolean = false
            private set

        fun start(
            ctx: Context,
            traceId: String,
            mode: Int = MODE_LOOP,
            scale: Float = 1.0f,
            targetKm: Float = 0f,
        ) {
            val intent = Intent(ctx, ReplayService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TRACE_ID, traceId)
                putExtra(EXTRA_MODE, mode)
                putExtra(EXTRA_SCALE, scale)
                putExtra(EXTRA_TARGET_KM, targetKm)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }

        fun togglePause(ctx: Context) {
            ctx.startService(Intent(ctx, ReplayService::class.java).apply { action = ACTION_PAUSE_TOGGLE })
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, ReplayService::class.java).apply { action = ACTION_STOP })
        }
    }

    @Volatile private var worker: Thread? = null
    @Volatile private var stopFlag = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopReplay()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE_TOGGLE -> {
                if (isRunning) isPaused = !isPaused
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (isRunning) {
                    // 已在重演中：忽略重复启动，避免旧 worker 的 finally 把新会话的开关写回 0
                    return START_NOT_STICKY
                }
                val traceId = intent.getStringExtra(EXTRA_TRACE_ID)
                if (traceId.isNullOrBlank()) {
                    fail("未指定轨迹")
                    return START_NOT_STICKY
                }
                val trace = TraceStore.load(this, traceId)
                if (trace == null || trace.samples.size < 2) {
                    fail("轨迹不存在或样本不足")
                    return START_NOT_STICKY
                }
                val mode = intent.getIntExtra(EXTRA_MODE, MODE_LOOP)
                val scale = intent.getFloatExtra(EXTRA_SCALE, 1.0f).coerceIn(0.25f, 4f)
                val targetKm = intent.getFloatExtra(EXTRA_TARGET_KM, 0f)
                // 互斥：重演与合成路线模拟、真实轨迹录制不能同时跑
                runCatching { if (RouteService.isRunning) RouteService.stop(this) }
                runCatching { if (TraceRecorder.isRunning) TraceRecorder.stop(this) }
                startReplay(trace, mode, scale, targetKm)
            }
        }
        return START_NOT_STICKY
    }

    private fun startReplay(trace: TraceStore.Trace, mode: Int, scale: Float, targetKm: Float) {
        stopReplay()
        ensureChannel()
        val notif = buildNotification("准备重演「${trace.name}」…", paused = false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        stopFlag = false
        isPaused = false
        isRunning = true
        val t = Thread({ runLoop(trace, mode, scale, targetKm) }, "locationmaskReplay")
        worker = t
        t.start()
    }

    private fun runLoop(trace: TraceStore.Trace, mode: Int, scale: Float, targetKm: Float) {
        val samples = trace.samples
        val t0 = samples.first().t
        val durationMs = (samples.last().t - t0).coerceAtLeast(1L)
        val targetM = if (targetKm > 0.05f) targetKm * 1000.0 else 0.0
        val tickSec = TICK_MS / 1000.0

        // 每个采样点的累计里程，用于进度条与里程显示
        val cum = DoubleArray(samples.size)
        for (i in 1 until samples.size) {
            cum[i] = cum[i - 1] + CoordTransform.distanceMeters(
                samples[i - 1].lat, samples[i - 1].lon,
                samples[i].lat, samples[i].lon,
            )
        }
        val lapTotalM = cum.last().coerceAtLeast(1.0)

        /** 返回 t 时刻所在区间下标 i（满足 samples[i].t <= t < samples[i+1].t）。 */
        fun segIndex(t: Long): Int {
            var lo = 0
            var hi = samples.lastIndex - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) / 2
                if (samples[mid].t <= t) lo = mid else hi = mid - 1
            }
            return lo.coerceIn(0, (samples.lastIndex - 1).coerceAtLeast(0))
        }

        val su = SuWriter()
        var traceT = 0.0
        var dir = 1
        var coveredM = 0.0
        var elapsedMs = 0L
        var stepsEmit = 0f
        var prevSteps = -1f
        var tickCount = 0
        var finishedGoal = false
        var lastLat = samples.first().lat
        var lastLon = samples.first().lon
        var lastBearing = samples.first().bearing
        var pausedNotified = false

        try {
            su.write("settings put secure ${Prefs.SECURE_KEY} 1")
            su.write("settings put secure ${Prefs.K_STEP_SYNC} 1")
            // 先把传感器通道清零：轨迹没有计步 / 气压数据时，SensorHooks 会回退到合成
            su.write("settings put secure ${Prefs.K_REPLAY_STEP} -1")
            su.write("settings put secure ${Prefs.K_REPLAY_PRESSURE} -1")
            su.write("settings put secure ${Prefs.K_REPLAY} 1")

            while (!stopFlag) {
                if (isPaused) {
                    if (!pausedNotified) {
                        pausedNotified = true
                        su.write("settings put secure ${Prefs.SECURE_KEY}_speed 0.0")
                        updateNotification(
                            String.format(
                                Locale.US,
                                "已暂停 · %.2f km · %s",
                                coveredM / 1000.0,
                                TrackEngine.formatDuration((elapsedMs / 1000L).toInt()),
                            ),
                            paused = true,
                        )
                    }
                    broadcastState(
                        running = true,
                        paused = true,
                        lat = lastLat,
                        lon = lastLon,
                        bearing = lastBearing,
                        speed = 0f,
                        progress = progressOf(coveredM, targetM, lapTotalM, 0.0),
                        distM = coveredM,
                        targetM = targetM,
                        elapsedSec = (elapsedMs / 1000L).toInt(),
                        cadence = 0,
                        steps = stepsEmit.toInt(),
                        finished = false,
                    )
                    try {
                        Thread.sleep(TICK_MS)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                pausedNotified = false

                val tAbs = t0 + traceT.toLong().coerceIn(0L, durationMs)
                val i = segIndex(tAbs)
                val a = samples[i]
                val b = samples[(i + 1).coerceAtMost(samples.lastIndex)]
                val span = (b.t - a.t).coerceAtLeast(1L)
                val r = ((tAbs - a.t).toDouble() / span).coerceIn(0.0, 1.0)

                val lat = a.lat + (b.lat - a.lat) * r
                val lon = a.lon + (b.lon - a.lon) * r
                val alt = (a.alt + (b.alt - a.alt) * r).toFloat()
                val speed = (a.speed + (b.speed - a.speed) * r).toFloat().coerceIn(0f, 60f)
                val bearing = lerpAngle(a.bearing, b.bearing, r)
                val acc = (a.acc + (b.acc - a.acc) * r).toFloat().coerceIn(1f, 200f)
                val lapNowM = cum[i] + (cum[(i + 1).coerceAtMost(samples.lastIndex)] - cum[i]) * r

                lastLat = lat
                lastLon = lon
                lastBearing = bearing

                su.write(Prefs.buildGeoCommands(Config(lat, lon, acc, speed, bearing, alt)))

                // 计步：轨迹自带真实步数时按增量累加（往返倒放取绝对值，保证计数单调递增）
                val hasSteps = a.steps >= 0f && b.steps >= 0f
                var cadence = TrackEngine.estimateCadence(speed)
                if (hasSteps) {
                    val stepsNow = (a.steps + (b.steps - a.steps) * r).toFloat()
                    if (prevSteps >= 0f) {
                        val delta = abs(stepsNow - prevSteps)
                        if (delta > 0.05f) {
                            stepsEmit += delta
                            cadence = ((delta / (tickSec * scale)) * 60f).toInt().coerceIn(0, 260)
                        }
                    }
                    prevSteps = stepsNow
                    su.write("settings put secure ${Prefs.K_REPLAY_STEP} ${String.format(Locale.US, "%.2f", stepsEmit)}")
                } else {
                    cadence = TrackEngine.estimateCadence(speed)
                    stepsEmit += cadence / 60.0f * tickSec.toFloat()
                }

                // 气压：轨迹自带真实 hPa 时原样回放
                if (a.pressure > 0f && b.pressure > 0f) {
                    val p = (a.pressure + (b.pressure - a.pressure) * r).toFloat()
                    su.write("settings put secure ${Prefs.K_REPLAY_PRESSURE} ${String.format(Locale.US, "%.3f", p)}")
                }

                coveredM += speed * tickSec
                elapsedMs += TICK_MS
                tickCount++

                if (tickCount % 4 == 0) {
                    val distPart = if (targetM > 0.0) {
                        String.format(Locale.US, "%.2f/%.2f km", coveredM / 1000.0, targetM / 1000.0)
                    } else {
                        String.format(Locale.US, "%.2f km", coveredM / 1000.0)
                    }
                    updateNotification(
                        "$distPart · ${TrackEngine.formatPace(speed)} · $cadence spm",
                        paused = false,
                    )
                }

                broadcastState(
                    running = true,
                    paused = false,
                    lat = lat,
                    lon = lon,
                    bearing = bearing,
                    speed = speed,
                    progress = progressOf(coveredM, targetM, lapTotalM, lapNowM),
                    distM = coveredM,
                    targetM = targetM,
                    elapsedSec = (elapsedMs / 1000L).toInt(),
                    cadence = cadence,
                    steps = stepsEmit.toInt(),
                    finished = false,
                )

                // 推进时间轴
                traceT += TICK_MS * scale * dir

                val reachedEnd = dir > 0 && traceT >= durationMs
                val reachedStart = dir < 0 && traceT <= 0.0
                if (reachedEnd || reachedStart) {
                    when (mode) {
                        MODE_LOOP -> {
                            traceT = 0.0
                            prevSteps = -1f
                        }
                        MODE_PINGPONG -> {
                            if (reachedEnd) {
                                traceT = durationMs.toDouble()
                                dir = -1
                            } else {
                                traceT = 0.0
                                dir = 1
                            }
                            prevSteps = -1f
                        }
                        else -> {
                            finishedGoal = true
                            finishAt(su, lat, lon, bearing, alt, coveredM, targetM, elapsedMs, stepsEmit)
                            break
                        }
                    }
                }

                if (targetM > 0.0 && coveredM >= targetM) {
                    finishedGoal = true
                    finishAt(su, lat, lon, bearing, alt, coveredM, targetM, elapsedMs, stepsEmit)
                    break
                }

                if (!stopFlag) {
                    try {
                        Thread.sleep(TICK_MS)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        } finally {
            runCatching { su.write("settings put secure ${Prefs.SECURE_KEY}_speed 0.0") }
            runCatching { su.write("settings put secure ${Prefs.K_REPLAY} 0") }
            runCatching { su.write("settings put secure ${Prefs.K_REPLAY_STEP} -1") }
            runCatching { su.write("settings put secure ${Prefs.K_REPLAY_PRESSURE} -1") }
            su.close()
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
                    distM = coveredM,
                    targetM = targetM,
                    elapsedSec = (elapsedMs / 1000L).toInt(),
                    cadence = 0,
                    steps = stepsEmit.toInt(),
                    finished = false,
                )
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun finishAt(
        su: SuWriter,
        lat: Double,
        lon: Double,
        bearing: Float,
        alt: Float,
        coveredM: Double,
        targetM: Double,
        elapsedMs: Long,
        steps: Float,
    ) {
        su.write(Prefs.buildGeoCommands(Config(lat, lon, 5f, 0f, bearing, alt)))
        broadcastState(
            running = false,
            paused = false,
            lat = lat,
            lon = lon,
            bearing = bearing,
            speed = 0f,
            progress = 100,
            distM = coveredM,
            targetM = targetM,
            elapsedSec = (elapsedMs / 1000L).toInt(),
            cadence = 0,
            steps = steps.toInt(),
            finished = true,
        )
    }

    private fun progressOf(coveredM: Double, targetM: Double, lapTotalM: Double, lapNowM: Double): Int {
        if (targetM > 0.0) return ((coveredM / targetM) * 100.0).toInt().coerceIn(0, 100)
        return ((lapNowM / lapTotalM) * 100.0).toInt().coerceIn(0, 100)
    }

    private fun lerpAngle(a: Float, b: Float, r: Double): Float {
        val d = ((b - a + 540f) % 360f) - 180f
        return ((a + d * r.toFloat()) + 360f) % 360f
    }

    private fun stopReplay() {
        stopFlag = true
        isPaused = false
        worker?.interrupt()
        worker = null
        isRunning = false
    }

    private fun fail(message: String) {
        isRunning = false
        sendBroadcast(
            Intent(ACTION_ERROR).apply {
                setPackage(packageName)
                putExtra(EXTRA_MESSAGE, message)
            }
        )
        stopSelf()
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
        // 复用 RouteService 的遥测通道，UI 侧 HUD 无需区分来源
        sendBroadcast(
            Intent(RouteService.ACTION_UPDATE).apply {
                setPackage(packageName)
                putExtra(RouteService.EXTRA_RUNNING, running)
                putExtra(RouteService.EXTRA_PAUSED, paused)
                putExtra(RouteService.EXTRA_CUR_LAT, lat)
                putExtra(RouteService.EXTRA_CUR_LON, lon)
                putExtra(RouteService.EXTRA_CUR_BEARING, bearing)
                putExtra(RouteService.EXTRA_CUR_SPEED, speed)
                putExtra(RouteService.EXTRA_PROGRESS, progress)
                putExtra(RouteService.EXTRA_DIST_M, distM)
                putExtra(RouteService.EXTRA_TARGET_M, targetM)
                putExtra(RouteService.EXTRA_ELAPSED_SEC, elapsedSec)
                putExtra(RouteService.EXTRA_CADENCE, cadence)
                putExtra(RouteService.EXTRA_STEPS, steps)
                putExtra(RouteService.EXTRA_FINISHED, finished)
            }
        )
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "轨迹重演", NotificationManager.IMPORTANCE_LOW)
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
            this, 2, Intent(this, ReplayService::class.java).apply { action = ACTION_PAUSE_TOGGLE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, ReplayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_pin)
            .setContentTitle(if (paused) "locationmask 重演已暂停" else "locationmask 正在重演真实轨迹")
            .setContentText(content)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(0, if (paused) "继续" else "暂停", pausePi)
            .addAction(0, "停止", stopPi)
            .build()
    }

    override fun onDestroy() {
        stopReplay()
        super.onDestroy()
    }
}
