package dev.doppler.speed

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 把加速度计原始读数旋到地理坐标系（ENU），去掉重力，再投影到航向轴。
 *
 * 两个关键点：
 *
 * 1) 旋转矩阵方向。SensorManager.getRotationMatrixFromVector 给出的 R 是
 *    「设备系 -> 世界系」，行主序：world = R * device，即
 *      wx = R[0]*ax + R[1]*ay + R[2]*az
 *      wy = R[3]*ax + R[4]*ay + R[5]*az
 *      wz = R[6]*ax + R[7]*ay + R[8]*az
 *    写成 R[i]*x + R[4+i]*y + R[8+i]*z 等于取转置，投影会镜像，转弯时符号反。
 *
 * 2) 世界系里重力恒定是 +9.80665 沿 Z（向上，静止时加速度计测的是支撑力），
 *    所以直接从 wz 减掉常量即可，不必再估重力方向；手机怎么翻转都不影响。
 *
 * 航向由旋转矢量给（磁力计 + 陀螺融合出的绝对方位），并在有 GNSS 航迹角时
 * 学出一个固定偏置（手机在口袋/支架里与行进方向的夹角），卫星丢失后航向仍可继续。
 */
class ImuSource(
    context: Context,
    private val onAccel: (forward: Double, magnitude: Double, timestampNs: Long) -> Unit
) {

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accel: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    // 优先带磁力计的旋转矢量（绝对方位）；没有罗盘的机器退到 game rotation vector，
    // 它的方位是相对的，靠 GNSS 航迹角学出的偏置补上绝对基准
    private val rotVec: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        ?: sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

    /** 设备系 -> 世界系 ENU，行主序 */
    private val rMat = FloatArray(9)

    @Volatile
    private var rValid = false

    /** 设备前进轴（屏幕 +Y）的真北方位角，度；NaN = 尚未观测到 */
    @Volatile
    private var devHeadingDeg = Double.NaN

    /** GNSS 航迹角与设备前进轴之间的固定夹角，度 */
    private var headingOffsetDeg = 0.0

    /** 投影使用的航向（真北顺时针，度） */
    @Volatile
    var headingDeg = Double.NaN
        private set

    val available: Boolean get() = accel != null && rotVec != null

    private val rotListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.values.size < 3) return
            try {
                SensorManager.getRotationMatrixFromVector(rMat, event.values)
            } catch (e: IllegalArgumentException) {
                return
            }
            rValid = true
            updateDeviceHeading()
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private val accListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!rValid || event.values.size < 3) return
            val ax = event.values[0]
            val ay = event.values[1]
            val az = event.values[2]

            val wx = rMat[0] * ax + rMat[1] * ay + rMat[2] * az
            val wy = rMat[3] * ax + rMat[4] * ay + rMat[5] * az
            val wz = rMat[6] * ax + rMat[7] * ay + rMat[8] * az

            val up = wz - 9.80665f
            val mag = sqrt((wx * wx + wy * wy + up * up).toDouble())

            val h = headingDeg
            if (h.isNaN()) return
            val c = Math.toRadians(h)
            // ENU：X 东、Y 北；航向单位向量 = (sin C, cos C)
            val forward = (wx * sin(c) + wy * cos(c)).toDouble()

            onAccel(forward, mag, event.timestamp)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** 由旋转矩阵更新设备前进轴方位（低通抑制磁力计抖动） */
    private fun updateDeviceHeading() {
        val fx = rMat[1]
        val fy = rMat[4]
        // 前进轴水平投影太短（手机接近竖直）时方位不可观测，保留旧值
        if (sqrt(fx * fx + fy * fy) < 0.30f) return

        val raw = Math.toDegrees(atan2(fx.toDouble(), fy.toDouble()))
        val prev = devHeadingDeg
        devHeadingDeg = if (prev.isNaN()) raw else prev + wrapDeg(raw - prev) * HEADING_LPF
        headingDeg = normalizeDeg(devHeadingDeg + headingOffsetDeg)
    }

    /**
     * 喂入 GNSS 航迹角。速度足够时把「真实行进方向 - 设备轴」学进偏置，
     * 这样手机没正对前方（口袋、横放支架）也能在卫星丢失后继续投影。
     */
    fun onGnssCourse(courseDeg: Double, speedMps: Double) {
        if (!courseDeg.isFinite() || speedMps < 3.0) return
        if (devHeadingDeg.isNaN()) {
            headingDeg = normalizeDeg(courseDeg)
            return
        }
        val diff = wrapDeg(courseDeg - devHeadingDeg)
        headingOffsetDeg += diff * COURSE_GAIN
        headingDeg = normalizeDeg(devHeadingDeg + headingOffsetDeg)
    }

    fun start() {
        accel?.let { sm.registerListener(accListener, it, SAMPLING_US) }
        rotVec?.let { sm.registerListener(rotListener, it, SAMPLING_US) }
    }

    fun stop() {
        sm.unregisterListener(accListener)
        sm.unregisterListener(rotListener)
        rValid = false
        devHeadingDeg = Double.NaN
        headingDeg = Double.NaN
    }

    private fun wrapDeg(v: Double): Double {
        var x = v
        while (x > 180.0) x -= 360.0
        while (x < -180.0) x += 360.0
        return x
    }

    private fun normalizeDeg(v: Double): Double {
        var x = v % 360.0
        if (x < 0.0) x += 360.0
        return x
    }

    companion object {
        // 20 ms = 50 Hz：够积分用，又不至于把主线程压垮
        private const val SAMPLING_US = 20000
        private const val HEADING_LPF = 0.25
        private const val COURSE_GAIN = 0.15
    }
}
