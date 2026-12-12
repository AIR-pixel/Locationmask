package com.air.locspoof

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 真实轨迹录制服务。
 *
 * 用法：用户关掉伪造 → 实地跑一圈 → 本服务以 1 Hz 记录 **真实** 数据：
 * - `LocationManager` 的真实定位回包（纬度 / 经度 / 海拔 / 速度 / 航向 / 精度）；
 * - 硬件计步传感器 `TYPE_STEP_COUNTER` 的累计步数（需要 ACTIVITY_RECOGNITION）；
 * - 气压传感器 `TYPE_PRESSURE` 的原始 hPa（设备无气压计时记 -1，重演时按海拔换算）。
 *
 * 录制开始时会强制把伪造总开关写成 0——录到伪造数据等于自己录自己，重演毫无意义。
 * 停止后落盘到 [TraceStore]，供 [ReplayService] 原样重演。
 */
class TraceRecorder : Service() {

    companion object {
        private const val TAG = "locationmask/Recorder"
        private const val CHANNEL_ID = "locspoof_record"
        private const val NOTIF_ID = 2028
        private const val TICK_MS = 1000L
        private const val MAX_SAMPLES = 14400 // 4 小时上限，防止异常长跑撑爆存储

        const val ACTION_START = "com.air.locspoof.action.REC_START"
        const val ACTION_STOP = "com.air.locspoof.action.REC_STOP"
        const val ACTION_UPDATE = "com.air.locspoof.action.REC_UPDATE"

        const val EXTRA_NAME = "name"
        const val EXTRA_RUNNING = "running"
        const val EXTRA_ELAPSED_SEC = "elapsed_sec"
        const val EXTRA_DIST_M = "dist_m"
        const val EXTRA_STEPS = "steps"
        const val EXTRA_SAMPLES = "samples"
        const val EXTRA_ALT = "alt"
        const val EXTRA_SPEED = "speed"
        const val EXTRA_ACC = "acc"
        const val EXTRA_PRESSURE = "pressure"
        const val EXTRA_FINISHED = "finished"
        const val EXTRA_TRACE_ID = "trace_id"
        const val EXTRA_MESSAGE = "message"

        @Volatile var isRunning: Boolean = false
            private set

        /** 最近一次成功落盘的轨迹 id。 */
        @Volatile var lastTraceId: String? = null

        fun start(ctx: Context, name: String) {
            val intent = Intent(ctx, TraceRecorder::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_NAME, name)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, TraceRecorder::class.java).apply { action = ACTION_STOP })
        }

        /** 默认轨迹名：录制日期 + 时间。 */
        fun defaultName(): String =
            "示范轨迹 " + SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date())
    }

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var lm: LocationManager? = null
    private var sm: SensorManager? = null

    private val samples = ArrayList<TraceStore.Sample>()
    private var traceName: String = ""
    private var startMs = 0L
    private var lastLoc: Location? = null
    private var lastSteps = -1f
    private var lastPressure = -1f
    private var lastAlt = 0f
    private var stopFlag = false
    private var ticker: Runnable? = null

    private val locListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            lastLoc = location
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

        override fun onProviderEnabled(provider: String) = Unit

        override fun onProviderDisabled(provider: String) = Unit
    }

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val v = event.values.firstOrNull() ?: return
            when (event.sensor.type) {
                Sensor.TYPE_STEP_COUNTER -> lastSteps = v
                Sensor.TYPE_PRESSURE -> lastPressure = v
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (isRunning) {
                    toastBroadcast("已在录制中")
                } else {
                    traceName = intent.getStringExtra(EXTRA_NAME)?.trim().orEmpty()
                    startRecording()
                }
            }
            ACTION_STOP -> stopRecording(save = true)
        }
        return START_NOT_STICKY
    }

    private fun startRecording() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            fail("未授予定位权限，无法录制真实轨迹")
            return
        }
        val stepPermOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) ==
            PackageManager.PERMISSION_GRANTED

        ensureChannel()
        val notif = buildNotification("准备录制…")
        // API 34+ 起前台服务类型必须与 manifest 声明一致；这里按已声明的类型启动，
        // 若系统拒绝（例如未授予对应权限）则退化为不指定类型。
        val declared = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        } else -1
        val started = runCatching {
            if (declared > 0) startForeground(NOTIF_ID, notif, declared) else startForeground(NOTIF_ID, notif)
        }.recoverCatching {
            Log.w(TAG, "带类型 startForeground 失败，退化为无类型：${it.message}")
            startForeground(NOTIF_ID, notif)
        }
        if (started.isFailure) {
            fail("启动前台服务失败：${started.exceptionOrNull()?.message}")
            return
        }

        // 录制必须采真实数据：先把伪造总开关压成 0，否则录到的是自己伪造出来的轨迹
        runCatching {
            ProcessBuilder("su", "-c", "settings put secure ${Prefs.SECURE_KEY} 0")
                .redirectErrorStream(true)
                .start()
                .waitFor()
        }.onFailure { Log.w(TAG, "关闭伪造开关失败（可能无 root）：${it.message}") }

        samples.clear()
        lastLoc = null
        lastSteps = -1f
        lastPressure = -1f
        lastAlt = 0f
        stopFlag = false
        startMs = SystemClock.elapsedRealtime()

        val th = HandlerThread("locationmaskRecorder").apply { start() }
        thread = th
        val h = Handler(th.looper)
        handler = h

        val manager = getSystemService(LocationManager::class.java)
        lm = manager
        val sensors = getSystemService(SensorManager::class.java)
        sm = sensors

        h.post {
            val providers = runCatching { manager.getProviders(true) }.getOrDefault(emptyList())
            providers.forEach { p ->
                runCatching { manager.requestLocationUpdates(p, 1000L, 0f, locListener, th.looper) }
                    .onFailure { Log.w(TAG, "requestLocationUpdates($p) 失败：${it.message}") }
            }
            sensors?.let { s ->
                s.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)?.let {
                    s.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_NORMAL)
                }
                s.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let {
                    s.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_NORMAL)
                }
            }
            isRunning = true
            val note = if (!stepPermOk) "（未授予运动权限，本次不记录步数）" else ""
            broadcast(running = true, message = "录制中… 等待 GPS 定位$note")
            startTicker(h)
        }
    }

    private fun startTicker(h: Handler) {
        val tick = object : Runnable {
            override fun run() {
                if (stopFlag) return
                val loc = lastLoc
                val now = SystemClock.elapsedRealtime()
                val elapsed = ((now - startMs) / 1000L).toInt()
                if (loc != null && samples.size < MAX_SAMPLES) {
                    if (loc.hasAltitude()) lastAlt = loc.altitude.toFloat()
                    samples.add(
                        TraceStore.Sample(
                            t = now - startMs,
                            lat = loc.latitude,
                            lon = loc.longitude,
                            alt = lastAlt,
                            speed = if (loc.hasSpeed()) loc.speed else 0f,
                            bearing = if (loc.hasBearing()) loc.bearing else 0f,
                            acc = if (loc.hasAccuracy()) loc.accuracy else 5f,
                            steps = lastSteps,
                            pressure = lastPressure,
                        )
                    )
                    val dist = TraceStore.distanceOf(samples)
                    val stepsDelta = if (samples.size >= 2 && samples.first().steps >= 0f) {
                        (samples.last().steps - samples.first().steps).coerceAtLeast(0f)
                    } else 0f
                    updateNotification(
                        String.format(
                            Locale.US,
                            "%.2f km · %s · %d 点",
                            dist / 1000.0,
                            TrackEngine.formatDuration(elapsed),
                            samples.size,
                        )
                    )
                    broadcast(
                        running = true,
                        distM = dist,
                        elapsedSec = elapsed,
                        steps = stepsDelta,
                        samples = samples.size,
                        alt = lastAlt,
                        speed = if (loc.hasSpeed()) loc.speed else 0f,
                        acc = if (loc.hasAccuracy()) loc.accuracy else 5f,
                        pressure = lastPressure,
                    )
                } else {
                    // 还没等到定位：也要发遥测，让界面显示「等待 GPS」而不是卡在旧状态
                    broadcast(
                        running = true,
                        elapsedSec = elapsed,
                        message = "录制中… 等待 GPS 定位（户外空旷处更快）",
                    )
                }
                h.postDelayed(this, TICK_MS)
            }
        }
        ticker = tick
        h.postDelayed(tick, TICK_MS)
    }

    private fun stopRecording(save: Boolean) {
        if (!isRunning) {
            stopSelf()
            return
        }
        stopFlag = true
        val h = handler
        val finish = {
            runCatching { lm?.removeUpdates(locListener) }
            runCatching { sm?.unregisterListener(sensorListener) }
            ticker?.let { h?.removeCallbacks(it) }

            var savedId: String? = null
            val msg = when {
                !save -> "已取消录制"
                samples.size < 2 -> "录制时间太短（至少需要 2 个采样点）"
                else -> {
                    val trace = TraceStore.save(this, traceName, samples.toList())
                    if (trace != null) {
                        savedId = trace.id
                        lastTraceId = trace.id
                        String.format(
                            Locale.US,
                            "已保存「%s」：%.2f km · %d 点 · %d 步",
                            trace.name,
                            trace.distanceM / 1000.0,
                            trace.samples.size,
                            trace.stepCount.toInt(),
                        )
                    } else {
                        "保存轨迹失败"
                    }
                }
            }
            isRunning = false
            broadcast(running = false, finished = savedId != null, traceId = savedId, message = msg)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            thread?.quitSafely()
            thread = null
            handler = null
        }
        if (h != null) h.post(finish) else finish()
    }

    private fun fail(message: String) {
        isRunning = false
        broadcast(running = false, finished = false, message = message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun toastBroadcast(message: String) {
        broadcast(running = isRunning, message = message)
    }

    private fun broadcast(
        running: Boolean,
        finished: Boolean = false,
        message: String? = null,
        traceId: String? = null,
        distM: Double = 0.0,
        elapsedSec: Int = 0,
        steps: Float = 0f,
        samples: Int = 0,
        alt: Float = 0f,
        speed: Float = 0f,
        acc: Float = 0f,
        pressure: Float = -1f,
    ) {
        sendBroadcast(
            Intent(ACTION_UPDATE).apply {
                setPackage(packageName)
                putExtra(EXTRA_RUNNING, running)
                putExtra(EXTRA_FINISHED, finished)
                putExtra(EXTRA_DIST_M, distM)
                putExtra(EXTRA_ELAPSED_SEC, elapsedSec)
                putExtra(EXTRA_STEPS, steps)
                putExtra(EXTRA_SAMPLES, samples)
                putExtra(EXTRA_ALT, alt)
                putExtra(EXTRA_SPEED, speed)
                putExtra(EXTRA_ACC, acc)
                putExtra(EXTRA_PRESSURE, pressure)
                message?.let { putExtra(EXTRA_MESSAGE, it) }
                traceId?.let { putExtra(EXTRA_TRACE_ID, it) }
            }
        )
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "轨迹录制", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }

    private fun updateNotification(content: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIF_ID, buildNotification(content))
    }

    private fun buildNotification(content: String): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPi = PendingIntent.getService(
            this, 3, Intent(this, TraceRecorder::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_pin)
            .setContentTitle("locationmask 正在录制真实轨迹")
            .setContentText(content)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(0, "停止并保存", stopPi)
            .build()
    }

    override fun onDestroy() {
        stopFlag = true
        runCatching { lm?.removeUpdates(locListener) }
        runCatching { sm?.unregisterListener(sensorListener) }
        thread?.quitSafely()
        thread = null
        isRunning = false
        super.onDestroy()
    }
}
