package com.auri.camera.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.sqrt

/** Gravity and rotation of the phone: orientation at the shutter press, spirit level, tripod, and turning away. */
class MotionTracker(context: Context, private val handler: Handler) {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val _level = MutableStateFlow(SpiritLevel())
    val level: StateFlow<SpiritLevel> = _level.asStateFlow()

    @Volatile
    private var rate = 0.0
    private var lastGyro = 0L
    private val turn = DoubleArray(3)

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val x = e.values[0].toDouble()
            val y = e.values[1].toDouble()
            val z = e.values[2].toDouble()
            if (e.sensor.type == Sensor.TYPE_GYROSCOPE) {
                rate = sqrt(x * x + y * y + z * z)
                val dt = (e.timestamp - lastGyro) / 1e9
                lastGyro = e.timestamp
                if (dt in 0.0..0.5) synchronized(turn) {
                    turn[0] += x * dt
                    turn[1] += y * dt
                    turn[2] += z * dt
                }
            } else {
                val g = sqrt(x * x + y * y + z * z)
                // Android reports the force that holds the phone up, the opposite of gravity
                if (g > 1) _level.value = MotionMath.level(-x / g, -y / g, -z / g, rate, _level.value.orientation)
            }
        }

        override fun onAccuracyChanged(s: Sensor?, accuracy: Int) = Unit
    }

    fun start() {
        if (sensors == null) return
        stop()
        val gravity = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val gyro = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        // Without a gyroscope nothing is known to be steady
        rate = if (gyro == null) 1.0 else 0.0
        gravity?.let { sensors.registerListener(listener, it, PERIOD_US, handler) }
        gyro?.let { sensors.registerListener(listener, it, PERIOD_US, handler) }
    }

    fun stop() {
        sensors?.unregisterListener(listener)
    }

    /** Degrees turned in total since the last [reset]. */
    fun turned(reset: Boolean): Double = synchronized(turn) {
        if (reset) turn.fill(0.0)
        Math.toDegrees(sqrt(turn[0] * turn[0] + turn[1] * turn[1] + turn[2] * turn[2]))
    }

    private companion object {
        const val PERIOD_US = 1_000_000 / 24
    }
}
