package com.air.locspoof

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * 传感器回放：计步（TYPE_STEP_COUNTER / TYPE_STEP_DETECTOR）与气压（TYPE_PRESSURE）。
 *
 * 两种工作模式：
 *
 * 1. **合成模式**（默认）：开启「步频同步」且伪造速度 > 0.3 m/s 时，按速度推算合理步幅
 *    （步行 0.66–0.80m / 跑步 1.10–1.34m，带自然抖动），周期性投递合成计步事件。
 *    解决运动类 App「速度 > 0 但步数为 0」的物理矛盾。
 *
 * 2. **重演模式**（[Prefs.K_REPLAY] = 1）：不计步模型，直接读取 [ReplayService] 写入的
 *    录制累计步数与录制气压原值，按增量投递给已注册的监听者 —— 步频、步数、气压全部是
 *    用户实地示范时采到的真实数据，本模块不做任何二次加工。
 *    轨迹本身没有计步 / 气压数据时（例如下面导入的 GPX），分别回退到合成步频与
 *    「按回放海拔换算的标准大气压」。
 */
object SensorHooks {

    private const val TAG = "locationmask/Sensor"

    /** 重演模式下每 tick 从跨进程配置读到的真实传感器状态。 */
    data class ReplayTick(
        val steps: Float?,
        val pressure: Float?,
        val alt: Float,
    )

    private data class Entry(
        val listener: WeakReference<SensorEventListener>,
        val sensor: Sensor,
        val handler: Handler,
    )

    private val entries = CopyOnWriteArrayList<Entry>()

    @Volatile private var tickerStarted = false
    @Volatile private var cumulativeSteps = 1200f + Random.nextInt(800)
    @Volatile private var stepFraction = 0.0
    @Volatile private var lastTickMs = 0L
    @Volatile private var lastReplaySteps = -1f

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val eventCtor: Constructor<SensorEvent>? by lazy {
        runCatching {
            SensorEvent::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType).apply {
                isAccessible = true
            }
        }.getOrNull()
    }

    private fun interesting(type: Int): Boolean =
        type == Sensor.TYPE_STEP_COUNTER ||
            type == Sensor.TYPE_STEP_DETECTOR ||
            type == Sensor.TYPE_PRESSURE

    fun install(
        cl: ClassLoader,
        isEnabled: () -> Boolean,
        speedProvider: () -> Float,
        replayProvider: () -> ReplayTick?,
    ) {
        val sm = runCatching {
            XposedHelpers.findClass("android.hardware.SensorManager", cl)
        }.getOrNull() ?: return

        var regHooked = 0
        sm.declaredMethods
            .filter { it.name == "registerListener" }
            .forEach { m ->
                val pTypes = m.parameterTypes
                val liIdx = pTypes.indexOfFirst { SensorEventListener::class.java.isAssignableFrom(it) }
                val sIdx = pTypes.indexOfFirst { Sensor::class.java.isAssignableFrom(it) }
                if (liIdx < 0 || sIdx < 0) return@forEach

                runCatching {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (param.result != true) return
                            val li = param.args.getOrNull(liIdx) as? SensorEventListener ?: return
                            val sensor = param.args.getOrNull(sIdx) as? Sensor ?: return
                            if (!interesting(sensor.type)) return
                            val h = param.args.filterIsInstance<Handler>().firstOrNull() ?: mainHandler
                            addEntry(li, sensor, h)
                            ensureTicker(isEnabled, speedProvider, replayProvider)
                        }
                    })
                    regHooked++
                }
            }

        sm.declaredMethods
            .filter { it.name == "unregisterListener" }
            .forEach { m ->
                val liIdx = m.parameterTypes.indexOfFirst {
                    SensorEventListener::class.java.isAssignableFrom(it)
                }
                if (liIdx < 0) return@forEach
                runCatching {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val li = param.args.getOrNull(liIdx) as? SensorEventListener ?: return
                            val sensor = param.args.filterIsInstance<Sensor>().firstOrNull()
                            entries.removeAll { e ->
                                val ref = e.listener.get()
                                ref == null || (ref === li && (sensor == null || e.sensor === sensor))
                            }
                        }
                    })
                }
            }

        XposedBridge.log("$TAG hooked SensorManager.registerListener x$regHooked")
    }

    private fun addEntry(li: SensorEventListener, sensor: Sensor, h: Handler) {
        entries.removeAll { it.listener.get() == null }
        val dup = entries.any { it.listener.get() === li && it.sensor.type == sensor.type }
        if (!dup) {
            entries.add(Entry(WeakReference(li), sensor, h))
        }
    }

    private fun ensureTicker(
        isEnabled: () -> Boolean,
        speedProvider: () -> Float,
        replayProvider: () -> ReplayTick?,
    ) {
        if (tickerStarted) return
        synchronized(this) {
            if (tickerStarted) return
            tickerStarted = true
        }
        lastTickMs = SystemClock.elapsedRealtime()
        val tick = object : Runnable {
            override fun run() {
                val now = SystemClock.elapsedRealtime()
                val dtSec = ((now - lastTickMs).coerceIn(100L, 3000L)) / 1000.0
                lastTickMs = now

                entries.removeAll { it.listener.get() == null }
                if (entries.isNotEmpty()) {
                    val replay = replayProvider()
                    if (replay != null) {
                        runReplayTick(replay, speedProvider(), dtSec)
                    } else if (isEnabled()) {
                        lastReplaySteps = -1f
                        syntheticSteps(speedProvider(), dtSec)
                    }
                }
                mainHandler.postDelayed(this, 1000L)
            }
        }
        mainHandler.postDelayed(tick, 1000L)
    }

    // ---- 重演模式：按录制数据投递 ----

    private fun runReplayTick(replay: ReplayTick, speed: Float, dtSec: Double) {
        val steps = replay.steps
        if (steps != null && steps >= 0f) {
            if (lastReplaySteps >= 0f) {
                val delta = (steps - lastReplaySteps).roundToInt()
                // delta < 0 = 轨迹循环回卷，重新对齐基线，不投递
                if (delta > 0) {
                    cumulativeSteps += delta
                    dispatchSteps(delta)
                }
            }
            lastReplaySteps = steps
        } else {
            lastReplaySteps = -1f
            syntheticSteps(speed, dtSec)
        }

        val pressure = if (replay.pressure != null && replay.pressure > 0f) {
            replay.pressure
        } else {
            pressureFromAltitude(replay.alt)
        }
        dispatchPressure(pressure)
    }

    // ---- 合成模式：按速度推算步幅 ----

    private fun syntheticSteps(speed: Float, dtSec: Double) {
        if (speed <= 0.3f) return
        // 根据速度自适应步幅：步行 ~0.74m，跑步 ~1.22m，叠加 ±6% 自然抖动
        val baseStride = if (speed < 2.2f) {
            0.66 + (speed / 2.2) * 0.14
        } else {
            (1.10 + ((speed - 2.2).coerceAtMost(3.5) / 3.5) * 0.24)
        }
        val stride = baseStride * (0.94 + Random.nextDouble() * 0.12)
        stepFraction += (speed * dtSec) / stride
        val deltaSteps = stepFraction.toInt()
        if (deltaSteps > 0) {
            stepFraction -= deltaSteps
            cumulativeSteps += deltaSteps
            dispatchSteps(deltaSteps)
        }
    }

    private fun dispatchSteps(deltaSteps: Int) {
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val total = cumulativeSteps.roundToInt().toFloat()
        for (e in entries) {
            val li = e.listener.get() ?: continue
            val value = if (e.sensor.type == Sensor.TYPE_STEP_COUNTER) total else 1.0f
            val repeats = if (e.sensor.type == Sensor.TYPE_STEP_DETECTOR) deltaSteps.coerceAtMost(4) else 1
            e.handler.post {
                repeat(repeats) {
                    val ev = buildEvent(e.sensor, value, nowNs + it * 200_000_000L) ?: return@post
                    runCatching { li.onSensorChanged(ev) }
                }
            }
        }
    }

    private fun dispatchPressure(hPa: Float) {
        val nowNs = SystemClock.elapsedRealtimeNanos()
        for (e in entries) {
            if (e.sensor.type != Sensor.TYPE_PRESSURE) continue
            val li = e.listener.get() ?: continue
            e.handler.post {
                val ev = buildEvent(e.sensor, hPa, nowNs) ?: return@post
                runCatching { li.onSensorChanged(ev) }
            }
        }
    }

    /** 标准大气压换算：h = 0 → 1013.25 hPa，每升高 100m 约降 12 hPa。 */
    private fun pressureFromAltitude(altM: Float): Float {
        val h = altM.toDouble().coerceIn(-500.0, 9000.0)
        return (1013.25 * (1.0 - 2.25577e-5 * h).pow(5.25588)).toFloat()
    }

    private fun buildEvent(sensor: Sensor, value: Float, timestampNs: Long): SensorEvent? = runCatching {
        val ev = eventCtor?.newInstance(1) ?: return@runCatching null
        ev.sensor = sensor
        ev.accuracy = android.hardware.SensorManager.SENSOR_STATUS_ACCURACY_HIGH
        ev.timestamp = timestampNs
        ev.values[0] = value
        ev
    }.getOrNull()
}
