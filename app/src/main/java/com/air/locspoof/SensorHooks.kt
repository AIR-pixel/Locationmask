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
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * 步频传感器同步（TYPE_STEP_COUNTER / TYPE_STEP_DETECTOR）。
 *
 * 解决运动类 App 的「速度 > 0 但步数为 0」物理矛盾：
 * 当开启「步频同步」且当前伪造速度 > 0.3 m/s 时，按速度推算合理步幅
 * （步行 0.68–0.80m / 跑步 1.12–1.34m，带自然抖动），向已注册的
 * `SensorEventListener` 周期性投递合成的计步事件。
 *
 * 仅在 `spoofOn() && stepSyncOn() && speed > 0.3f` 时激活，静止或关闭时零干预。
 */
object SensorHooks {

    private const val TAG = "LocSpoof/Sensor"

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

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val eventCtor: Constructor<SensorEvent>? by lazy {
        runCatching {
            SensorEvent::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType).apply {
                isAccessible = true
            }
        }.getOrNull()
    }

    fun install(
        cl: ClassLoader,
        isEnabled: () -> Boolean,
        speedProvider: () -> Float,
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
                            if (sensor.type != Sensor.TYPE_STEP_COUNTER &&
                                sensor.type != Sensor.TYPE_STEP_DETECTOR
                            ) return
                            val h = param.args.filterIsInstance<Handler>().firstOrNull() ?: mainHandler
                            addEntry(li, sensor, h)
                            ensureTicker(isEnabled, speedProvider)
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
                if (entries.isNotEmpty() && isEnabled()) {
                    val speed = speedProvider()
                    if (speed > 0.3f) {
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
                }
                mainHandler.postDelayed(this, 1000L)
            }
        }
        mainHandler.postDelayed(tick, 1000L)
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

    private fun buildEvent(sensor: Sensor, value: Float, timestampNs: Long): SensorEvent? = runCatching {
        val ev = eventCtor?.newInstance(1) ?: return@runCatching null
        ev.sensor = sensor
        ev.accuracy = android.hardware.SensorManager.SENSOR_STATUS_ACCURACY_HIGH
        ev.timestamp = timestampNs
        ev.values[0] = value
        ev
    }.getOrNull()
}
