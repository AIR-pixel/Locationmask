package com.air.locspoof

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * 跨 App 悬浮虚拟摇杆服务（参考 GoGoGo 影梭交互）。
 *
 * 允许用户在打开目标地图/打卡 App 的同时，直接拖动摇杆微调位置或步行/跑步移动：
 * - 顶部控制条可自由拖拽悬浮窗位置、一键切换速度档位（步 1.5 / 跑 3.0 / 快 8.0 m/s）与关闭；
 * - 复用单一持久化 `su` 会话写入 `Settings.Secure`，无 root 授权提示刷屏；
 * - 松开摇杆自动将速度归零。
 */
class JoystickService : Service() {

    companion object {
        private const val CHANNEL_ID = "locspoof_joystick"
        private const val NOTIF_ID = 2027
        const val ACTION_START = "com.air.locspoof.action.JOY_START"
        const val ACTION_STOP = "com.air.locspoof.action.JOY_STOP"
        const val ACTION_POS = "com.air.locspoof.action.JOY_POS"
        const val EXTRA_LAT = "lat"
        const val EXTRA_LON = "lon"

        @Volatile var isRunning: Boolean = false
            private set

        fun start(ctx: Context) {
            val intent = Intent(ctx, JoystickService::class.java).apply { action = ACTION_START }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, JoystickService::class.java).apply { action = ACTION_STOP })
        }
    }

    private var wm: WindowManager? = null
    private var rootView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var tvSpeedChip: TextView? = null

    private val speeds = floatArrayOf(1.5f, 3.0f, 8.0f)
    private val speedLabels = arrayOf("步 1.5", "跑 3.0", "快 8.0")
    private var speedIdx = 0

    @Volatile private var joyNormX = 0f
    @Volatile private var joyNormY = 0f
    @Volatile private var curLat = 39.908722
    @Volatile private var curLon = 116.397499
    @Volatile private var curAcc = 5f
    @Volatile private var curAlt = 45f
    @Volatile private var stopFlag = false

    private var writerThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            teardown()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (isRunning) return START_STICKY

        val eff = Prefs.readEffective(this)
        curLat = eff.lat ?: 39.908722
        curLon = eff.lon ?: 116.397499
        curAcc = eff.acc
        curAlt = eff.alt

        ensureChannel()
        val notif = buildNotif()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        showOverlay()
        startWriterLoop()
        isRunning = true
        return START_STICKY
    }

    private fun showOverlay() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        wm = getSystemService(WindowManager::class.java)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(20)
            y = dp(260)
        }
        layoutParams = lp

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(6), dp(8), dp(8))
            background = GradientDrawable().apply {
                setColor(0xDD0F172A.toInt())
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), 0x4494A3B8)
            }
        }

        // 顶部拖拽栏 + 速度切换 + 关闭
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(4))
        }

        val speedTv = TextView(this).apply {
            text = speedLabels[speedIdx]
            textSize = 11f
            setTextColor(0xFF93C5FD.toInt())
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = GradientDrawable().apply {
                setColor(0x333B82F6)
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener {
                speedIdx = (speedIdx + 1) % speeds.size
                text = speedLabels[speedIdx]
            }
        }
        tvSpeedChip = speedTv

        val dragHandle = TextView(this).apply {
            text = "  ⋮⋮  "
            textSize = 12f
            setTextColor(0xFF94A3B8.toInt())
        }

        val closeTv = TextView(this).apply {
            text = "✕"
            textSize = 12f
            setTextColor(0xFFFCA5A5.toInt())
            setPadding(dp(8), dp(2), dp(6), dp(2))
            setOnClickListener {
                teardown()
                stopSelf()
            }
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        val dragListener = View.OnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = lp.x
                    startY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX + (ev.rawX - downRawX).toInt()
                    lp.y = startY + (ev.rawY - downRawY).toInt()
                    runCatching { wm?.updateViewLayout(container, lp) }
                    true
                }
                else -> false
            }
        }
        dragHandle.setOnTouchListener(dragListener)

        topBar.addView(speedTv)
        topBar.addView(dragHandle)
        topBar.addView(closeTv)
        container.addView(topBar)

        val pad = JoystickPadView(this) { nx, ny ->
            joyNormX = nx
            joyNormY = ny
        }
        container.addView(pad, LinearLayout.LayoutParams(dp(116), dp(116)))

        rootView = container
        runCatching { wm?.addView(container, lp) }
    }

    private fun startWriterLoop() {
        stopFlag = false
        val t = Thread({
            var suProc: Process? = null
            var suWriter: BufferedWriter? = null
            var wasMoving = false

            fun writeSu(cmd: String) {
                runCatching {
                    if (suProc == null || suWriter == null) {
                        val p = ProcessBuilder("su").redirectErrorStream(true).start()
                        suProc = p
                        suWriter = BufferedWriter(OutputStreamWriter(p.outputStream))
                        suWriter!!.write("settings put secure ${Prefs.SECURE_KEY} 1\n")
                    }
                    suWriter!!.write(cmd)
                    suWriter!!.newLine()
                    suWriter!!.flush()
                }.onFailure {
                    runCatching { suWriter?.close() }
                    runCatching { suProc?.destroy() }
                    suWriter = null
                    suProc = null
                }
            }

            try {
                while (!stopFlag) {
                    val nx = joyNormX
                    val ny = joyNormY
                    val mag = hypot(nx.toDouble(), ny.toDouble()).coerceAtMost(1.0)
                    if (mag > 0.12) {
                        // 屏幕向上 ny < 0 代表正北
                        val spd = (speeds[speedIdx] * mag).toFloat()
                        val eastM = (nx / mag) * spd * 0.4
                        val northM = (-ny / mag) * spd * 0.4
                        val bearing = ((Math.toDegrees(atan2(eastM, northM)) + 360.0) % 360.0).toFloat()

                        curLat = (curLat + northM / 111111.0).coerceIn(-89.999, 89.999)
                        val cosLat = cos(Math.toRadians(curLat)).coerceAtLeast(0.1)
                        curLon = (curLon + eastM / (111111.0 * cosLat)).coerceIn(-179.999, 179.999)

                        val cfg = Config(curLat, curLon, curAcc, spd, bearing, curAlt)
                        writeSu(Prefs.buildGeoCommands(cfg))
                        wasMoving = true

                        sendBroadcast(Intent(ACTION_POS).apply {
                            setPackage(packageName)
                            putExtra(EXTRA_LAT, curLat)
                            putExtra(EXTRA_LON, curLon)
                        })
                    } else if (wasMoving) {
                        wasMoving = false
                        writeSu("settings put secure ${Prefs.SECURE_KEY}_speed 0.0")
                    }
                    try {
                        Thread.sleep(400L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            } finally {
                runCatching {
                    suWriter?.write("settings put secure ${Prefs.SECURE_KEY}_speed 0.0\nexit\n")
                    suWriter?.flush()
                }
                runCatching { suWriter?.close() }
                runCatching { suProc?.destroy() }
            }
        }, "LocSpoofJoystick")
        writerThread = t
        t.start()
    }

    private fun teardown() {
        stopFlag = true
        writerThread?.interrupt()
        writerThread = null
        Handler(Looper.getMainLooper()).post {
            rootView?.let { v -> runCatching { wm?.removeView(v) } }
            rootView = null
        }
        isRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "悬浮虚拟摇杆", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }

    private fun buildNotif(): Notification {
        val openPi = PendingIntent.getActivity(
            this, 10, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPi = PendingIntent.getService(
            this, 11, Intent(this, JoystickService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_pin)
            .setContentTitle("LocSpoof 悬浮摇杆已开启")
            .setContentText("拖动屏幕摇杆即可实时微调或移动定位")
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(0, "关闭摇杆", stopPi)
            .build()
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private class JoystickPadView(
        context: Context,
        private val onMove: (Float, Float) -> Unit,
    ) : View(context) {

        private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x3364748B
            style = Paint.Style.FILL
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x6694A3B8
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        private val dirPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xAA94A3B8.toInt()
            textSize = 22f
            textAlign = Paint.Align.CENTER
        }
        private val knobGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x553B82F6
            style = Paint.Style.FILL
        }
        private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF3B82F6.toInt()
            style = Paint.Style.FILL
        }

        private var normX = 0f
        private var normY = 0f

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = (minOf(width, height) / 2f) - 10f
            canvas.drawCircle(cx, cy, r, basePaint)
            canvas.drawCircle(cx, cy, r, ringPaint)
            canvas.drawText("N", cx, cy - r + 24f, dirPaint)

            val knobR = r * 0.34f
            val maxTravel = r - knobR
            val kx = cx + normX * maxTravel
            val ky = cy + normY * maxTravel
            canvas.drawCircle(kx, ky, knobR * 1.25f, knobGlow)
            canvas.drawCircle(kx, ky, knobR, knobPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val cx = width / 2f
            val cy = height / 2f
            val r = (minOf(width, height) / 2f) - 10f
            val maxTravel = (r * 0.66f).coerceAtLeast(1f)
            when (event.action) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - cx
                    val dy = event.y - cy
                    val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                    val clamped = dist.coerceAtMost(maxTravel)
                    if (dist > 1f) {
                        normX = (dx / dist) * (clamped / maxTravel)
                        normY = (dy / dist) * (clamped / maxTravel)
                    } else {
                        normX = 0f
                        normY = 0f
                    }
                    onMove(normX, normY)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    normX = 0f
                    normY = 0f
                    onMove(0f, 0f)
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
