package com.ghostcat.deadzone.services

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.ghostcat.deadzone.models.GeoLocation
import kotlin.math.*

class DeadReckoningService(context: Context, private var lastKnownLocation: GeoLocation?) {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyroscope = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val magnetometer = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

    private var currentLocation: GeoLocation? = lastKnownLocation

    // Kalman filter state for heading (azimuth, radians)
    private var headingEstimate = 0.0
    private var headingVariance = PI * PI  // high initial uncertainty

    // Gyroscope integration
    private var lastGyroTimestamp = 0L

    // Raw sensor buffers shared between accelerometer and magnetometer
    private val gravity = FloatArray(3)
    private val geomagnetic = FloatArray(3)

    // Magnetometer interference detection
    private val magMagnitudeWindow = ArrayDeque<Float>()
    private var consecutiveInterference = 0
    private var consecutiveClean = 0

    var magnetometerActive = true
        private set

    // Step detection
    private var stepCount = 0
    private var accelBaseline = GRAVITY_MS2
    private var lastDynamic = 0.0
    private var lastStepNanos = 0L

    // ---- Public API ----

    fun startDeadReckoning(): GeoLocation? {
        sensorManager.registerListener(sensorListener, accelerometer, SensorManager.SENSOR_DELAY_GAME)
        sensorManager.registerListener(sensorListener, gyroscope, SensorManager.SENSOR_DELAY_GAME)
        sensorManager.registerListener(sensorListener, magnetometer, SensorManager.SENSOR_DELAY_GAME)
        return currentLocation
    }

    fun stopDeadReckoning() {
        sensorManager.unregisterListener(sensorListener)
    }

    fun updateLastKnownLocation(location: GeoLocation) {
        lastKnownLocation = location
        currentLocation = location
    }

    fun getCurrentLocation(): GeoLocation? = currentLocation

    // ---- Sensor listener ----

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            if (event == null) return
            when (event.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> onAccelerometer(event)
                Sensor.TYPE_GYROSCOPE    -> onGyroscope(event)
                Sensor.TYPE_MAGNETIC_FIELD -> onMagnetometer(event)
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    // ---- Sensor handlers ----

    private fun onAccelerometer(event: SensorEvent) {
        System.arraycopy(event.values, 0, gravity, 0, 3)
        detectStep(event.values, event.timestamp)
    }

    private fun onGyroscope(event: SensorEvent) {
        val now = event.timestamp
        if (lastGyroTimestamp != 0L) {
            val dt = (now - lastGyroTimestamp) * 1e-9           // nanoseconds → seconds
            val yawRate = event.values[2].toDouble()             // rad/s around vertical axis
            val delta = yawRate * dt

            // Kalman predict: advance heading estimate and grow variance
            headingEstimate = normalizeAngle(headingEstimate + delta)
            val q = if (magnetometerActive) GYRO_PROCESS_NOISE else GYRO_ONLY_PROCESS_NOISE
            headingVariance += q * dt
        }
        lastGyroTimestamp = now
    }

    private fun onMagnetometer(event: SensorEvent) {
        System.arraycopy(event.values, 0, geomagnetic, 0, 3)

        val bx = event.values[0].toDouble()
        val by = event.values[1].toDouble()
        val bz = event.values[2].toDouble()
        val magnitude = sqrt(bx * bx + by * by + bz * bz).toFloat()

        checkInterference(magnitude)

        if (!magnetometerActive) return

        val magHeading = deriveMagHeading() ?: return

        // Kalman update: fuse magnetometer measurement into heading estimate
        val innovation = normalizeAngle(magHeading - headingEstimate)
        val s = headingVariance + MAG_MEASUREMENT_NOISE          // innovation covariance
        val k = headingVariance / s                              // Kalman gain
        headingEstimate = normalizeAngle(headingEstimate + k * innovation)
        headingVariance = (1.0 - k) * headingVariance
    }

    // ---- Magnetometer interference detection ----

    private fun checkInterference(magnitude: Float) {
        if (magMagnitudeWindow.size >= MAG_WINDOW_SIZE) magMagnitudeWindow.removeFirst()
        magMagnitudeWindow.addLast(magnitude)

        val anomalous = magnitude < MAG_MIN_UT || magnitude > MAG_MAX_UT || isHighVariance()

        if (anomalous) {
            consecutiveInterference++
            consecutiveClean = 0
            if (consecutiveInterference >= INTERFERENCE_TRIGGER && magnetometerActive) {
                magnetometerActive = false
            }
        } else {
            consecutiveClean++
            consecutiveInterference = 0
            if (consecutiveClean >= RECOVERY_TRIGGER && !magnetometerActive) {
                magnetometerActive = true
                // Inflate variance so the filter re-converges gradually rather than jumping
                headingVariance = REACQUISITION_VARIANCE
            }
        }
    }

    // High temporal variance in field magnitude is a reliable indicator of metallic interference
    private fun isHighVariance(): Boolean {
        if (magMagnitudeWindow.size < MAG_WINDOW_SIZE) return false
        val mean = magMagnitudeWindow.average()
        val variance = magMagnitudeWindow.sumOf { sample ->
            val diff = sample.toDouble() - mean
            diff * diff
        } / magMagnitudeWindow.size
        return variance > MAG_VARIANCE_THRESHOLD
    }

    // ---- Heading derivation from magnetometer + accelerometer ----

    private fun deriveMagHeading(): Double? {
        val r = FloatArray(9)
        val i = FloatArray(9)
        if (!SensorManager.getRotationMatrix(r, i, gravity, geomagnetic)) return null
        val angles = FloatArray(3)
        SensorManager.getOrientation(r, angles)
        return angles[0].toDouble()  // azimuth
    }

    // ---- Step detection ----

    private fun detectStep(acceleration: FloatArray, timestamp: Long) {
        val ax = acceleration[0].toDouble()
        val ay = acceleration[1].toDouble()
        val az = acceleration[2].toDouble()
        val raw = sqrt(ax * ax + ay * ay + az * az)

        // Low-pass filter tracks the gravity magnitude baseline, removing orientation effects
        accelBaseline = ACCEL_LPF_ALPHA * raw + (1.0 - ACCEL_LPF_ALPHA) * accelBaseline

        // High-pass: isolate the dynamic (motion) component
        val dynamic = raw - accelBaseline

        val elapsedS = if (lastStepNanos == 0L) Double.MAX_VALUE
                       else (timestamp - lastStepNanos) * 1e-9

        // Rising-edge peak: dynamic crosses threshold upward with minimum interval between steps
        if (dynamic > STEP_PEAK_THRESHOLD
            && lastDynamic <= STEP_PEAK_THRESHOLD
            && elapsedS > MIN_STEP_INTERVAL_S
        ) {
            stepCount++
            lastStepNanos = timestamp
            updateLocation()
        }

        lastDynamic = dynamic
    }

    // ---- Location update (called once per detected step) ----

    private fun updateLocation() {
        val lat = currentLocation?.latitude ?: return
        val lon = currentLocation?.longitude ?: return

        // Heading is azimuth from North, clockwise — decompose into cardinal displacements
        val northM = STRIDE_LENGTH_M * cos(headingEstimate)
        val eastM  = STRIDE_LENGTH_M * sin(headingEstimate)

        val latRad = lat * PI / 180.0
        val newLat = lat + (northM / EARTH_RADIUS) * (180.0 / PI)
        val newLon = lon + (eastM  / (EARTH_RADIUS * cos(latRad))) * (180.0 / PI)

        // Reported accuracy reflects accumulated heading uncertainty across all steps
        val accuracy = (stepCount * STRIDE_LENGTH_M * sqrt(headingVariance))
            .toFloat().coerceAtLeast(5f)

        currentLocation = GeoLocation(
            latitude  = newLat,
            longitude = newLon,
            accuracy  = accuracy,
            timestamp = System.currentTimeMillis()
        )
    }

    // ---- Utilities ----

    private fun normalizeAngle(angle: Double): Double {
        var a = angle % (2 * PI)
        if (a > PI)  a -= 2 * PI
        if (a < -PI) a += 2 * PI
        return a
    }

    companion object {
        private const val EARTH_RADIUS    = 6378137.0  // meters
        private const val GRAVITY_MS2     = 9.81        // m/s²
        private const val STRIDE_LENGTH_M = 0.78        // average stride, meters

        // Step detection
        private const val STEP_PEAK_THRESHOLD = 1.5    // m/s² above baseline to count as a step
        private const val MIN_STEP_INTERVAL_S = 0.3    // 300 ms guard (~3.3 Hz max cadence)
        private const val ACCEL_LPF_ALPHA     = 0.1    // low-pass smoothing factor for baseline

        // Kalman filter noise
        private const val GYRO_PROCESS_NOISE      = 0.001  // rad²/s — gyro drift with mag active
        private const val GYRO_ONLY_PROCESS_NOISE = 0.01   // rad²/s — higher drift without mag
        private const val MAG_MEASUREMENT_NOISE   = 0.05   // rad²  — magnetometer observation noise

        // Magnetometer interference thresholds
        private const val MAG_MIN_UT             = 20f     // µT — below this is anomalous
        private const val MAG_MAX_UT             = 80f     // µT — above this is anomalous
        private const val MAG_WINDOW_SIZE        = 20      // rolling window for variance check
        private const val MAG_VARIANCE_THRESHOLD = 25.0    // µT² — high variance signals interference
        private const val INTERFERENCE_TRIGGER   = 5       // consecutive bad readings to disable mag
        private const val RECOVERY_TRIGGER       = 15      // consecutive clean readings to re-enable
        private const val REACQUISITION_VARIANCE = 0.5     // rad² — inflated variance on re-enable
    }
}
