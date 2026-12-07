package dev.doppler.speed

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.max
import kotlin.math.sqrt

/** 一次定位结果（已归一化为速度量测） */
data class Fix(
    val speed: Double,          // m/s
    val sigma: Double,          // m/s，速度标准差
    val courseDeg: Double,      // 度，正北顺时针
    val hasCourse: Boolean,
    val timeMs: Long,
    val accuracy: Double,       // 水平精度 m
    val lat: Double,
    val lon: Double
)

/**
 * GPS Provider + GnssStatus 卫星计数。
 *
 * 速度有两个估计器，按标准差择优：
 *
 * 1) 芯片多普勒：Location.speed，σ 取 speedAccuracyMetersPerSecond；
 *    比任何位移差分都稳，是首选。
 * 2) 位置最小二乘回归：取最近 6 s 内的定位点，对东/北两个方向各拟合一条直线求斜率。
 *    两点差分的噪声是 σ_pos/(Δt)，1 s 间隔下能到 5 m/s 量级；换成长基线回归，
 *    σ 会按 1/√Σ(t-t̄)² 收缩，6 个点 6 s 窗口大致能压到 1 m/s 以内，适合低速和弱信号。
 *
 * 两点差分只在样本不足 4 个时兜底。
 */
class GnssMonitor(
    context: Context,
    private val onFix: (Fix) -> Unit,
    private val onSatellites: (used: Int, total: Int, cn0: Float) -> Unit
) {

    private val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private var lastCourse = 0.0
    private var hasCourse = false

    /** 高铁/高速档：窗口拉长、精度门限放宽、速度做沿航向的一维投影 */
    @Volatile var highSpeed = false

    private val samples = ArrayList<Sample>(40)

    private class Sample(val tNs: Long, val lat: Double, val lon: Double, val acc: Double)

    val gpsEnabled: Boolean
        get() = runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) = handle(location)
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit
    }

    private val satCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            var used = 0
            var cn0 = 0.0f
            for (i in 0 until status.satelliteCount) {
                if (status.usedInFix(i)) {
                    used++
                    val c = status.getCn0DbHz(i)
                    if (c.isFinite() && c > 0f) cn0 += c
                }
            }
            onSatellites(used, status.satelliteCount, if (used > 0) cn0 / used else 0f)
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        runCatching {
            lm.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                MIN_INTERVAL_MS,
                0f,
                listener,
                Looper.getMainLooper()
            )
            lm.registerGnssStatusCallback(satCallback, Handler(Looper.getMainLooper()))
        }
    }

    fun stop() {
        runCatching {
            lm.removeUpdates(listener)
            lm.unregisterGnssStatusCallback(satCallback)
        }
        synchronized(samples) { samples.clear() }
        hasCourse = false
        onSatellites(0, 0, 0f)
    }

    private fun handle(loc: Location) {
        val hAcc = loc.accuracy.toDouble()
        if (!loc.latitude.isFinite() || !loc.longitude.isFinite()) return
        if (hAcc > 200.0) return
        push(Sample(loc.elapsedRealtimeNanos, loc.latitude, loc.longitude, hAcc))

        val picked = pick(dopplerSpeed(loc), regressionSpeed()) ?: return
        val speed = picked.first
        val sigma = picked.second

        if (loc.hasBearing() && speed > 0.8) {
            lastCourse = loc.bearing.toDouble()
            hasCourse = true
        }

        onFix(
            Fix(
                speed = speed,
                sigma = sigma,
                courseDeg = lastCourse,
                hasCourse = hasCourse,
                timeMs = if (loc.time > 0) loc.time else System.currentTimeMillis(),
                accuracy = hAcc,
                lat = loc.latitude,
                lon = loc.longitude
            )
        )
    }

    private fun pick(
        doppler: Pair<Double, Double>?,
        regress: Pair<Double, Double>?
    ): Pair<Double, Double>? {
        if (doppler != null && doppler.second <= 1.2) return doppler
        if (regress != null && regress.second <= 1.2) return regress
        if (doppler != null && regress != null) return if (doppler.second <= regress.second) doppler else regress
        return doppler ?: regress
    }

    private fun dopplerSpeed(loc: Location): Pair<Double, Double>? {
        if (!loc.hasSpeed()) return null
        val v = loc.speed.toDouble()
        if (!v.isFinite() || v < 0.0) return null
        val acc = if (loc.hasSpeedAccuracy()) loc.speedAccuracyMetersPerSecond.toDouble() else Double.NaN
        val sigma = if (acc.isNaN() || acc <= 0.0) max(0.3, loc.accuracy * 0.35) else acc
        if (sigma > if (highSpeed) 3.0 else 2.0) return null
        return v to max(0.05, sigma)
    }

    /**
     * 位置回归速度（ENU 局部平面）。
     *
     * 普通档：6 s 窗口，二维最小二乘。
     * 高铁档：窗口拉到 12 s、放宽到 60 m 精度，且**沿航向做一维投影回归**——
     * 高铁上横向摆动大（金属车体多径、隧道口重捕），投影到行进轴能把
     * 垂直于轨道的抖动全部当噪声滤掉，σ 通常比二维小一半以上。
     * 两种模式都用精度平方倒数的加权 + 一轮 Huber 重加权，压掉个别几十米的跳点。
     */
    private fun regressionSpeed(): Pair<Double, Double>? {
        val windowNs = if (highSpeed) HS_WINDOW_NS else WINDOW_NS
        val maxAcc = if (highSpeed) 60.0 else 25.0
        val minN = if (highSpeed) 5 else 4
        val minSpan = if (highSpeed) 5.0 else 2.5

        var recent: List<Sample>
        val nowNs: Long
        synchronized(samples) {
            if (samples.isEmpty()) return null
            nowNs = samples.last().tNs
            recent = samples.filter { nowNs - it.tNs <= windowNs && it.acc <= maxAcc }
            if (recent.size > 1 && recent[1].tNs < recent[0].tNs) recent = recent.sortedBy { it.tNs }
        }
        if (recent.size < minN) return null

        val t0 = recent[0].tNs
        val lat0 = recent[0].lat
        val lon0 = recent[0].lon
        val cosLat = cos(Math.toRadians(lat0))

        val n = recent.size
        val t = DoubleArray(n)
        val x = DoubleArray(n)
        val y = DoubleArray(n)
        val w = DoubleArray(n)
        for (i in 0 until n) {
            val s = recent[i]
            t[i] = (s.tNs - t0) / 1e9
            x[i] = Math.toRadians(s.lon - lon0) * cosLat * EARTH_R
            y[i] = Math.toRadians(s.lat - lat0) * EARTH_R
            val acc = s.acc.coerceIn(3.0, 80.0)
            w[i] = 1.0 / (acc * acc)
        }
        val span = t[n - 1] - t[0]
        if (span < minSpan) return null

        // 高铁：一维沿航向投影
        if (highSpeed && hasCourse && lastCourse.isFinite()) {
            val c = Math.toRadians(lastCourse)
            val ex = sin(c)   // 东分量
            val ey = cos(c)   // 北分量
            val sv = DoubleArray(n) { x[it] * ex + y[it] * ey }
            val res = weightedSlope(t, sv, w) ?: return null
            val sigmaFloor = 0.6
            return abs(res.first) to max(res.second, sigmaFloor)
        }

        val rx = weightedSlope(t, x, w) ?: return null
        val ry = weightedSlope(t, y, w) ?: return null
        return hypot(rx.first, ry.first) to hypot(rx.second, ry.second).coerceAtLeast(0.15)
    }

    /**
     * 加权最小二乘斜率 + Huber 一轮重加权。
     * @return slope (单位/秒) 与斜率标准差
     */
    private fun weightedSlope(t: DoubleArray, v: DoubleArray, w0: DoubleArray): Pair<Double, Double>? {
        var w = w0.copyOf()
        var slope = 0.0
        var sigma = 0.0
        repeat(2) { pass ->
            var sw = 0.0
            var tw = 0.0
            var vw = 0.0
            for (i in t.indices) {
                sw += w[i]
                tw += w[i] * t[i]
                vw += w[i] * v[i]
            }
            if (sw <= 1e-9) return null
            val tb = tw / sw
            val vb = vw / sw
            var sxx = 0.0
            var sxt = 0.0
            for (i in t.indices) {
                val dt = t[i] - tb
                sxx += w[i] * dt * dt
                sxt += w[i] * dt * (v[i] - vb)
            }
            if (sxx <= 1e-9) return null
            slope = sxt / sxx

            var rss = 0.0
            var dof = 0.0
            for (i in t.indices) {
                val r = v[i] - (vb + slope * (t[i] - tb))
                rss += w[i] * r * r
                dof += w[i]
            }
            val s2 = rss / (dof - 2.0).coerceAtLeast(1e-3)
            sigma = sqrt(max(0.0, s2) / sxx)
            if (pass == 0) {
                // Huber：残差超过 2.5σ 的点降权
                for (i in t.indices) {
                    val r = v[i] - (vb + slope * (t[i] - tb))
                    val a = abs(r)
                    if (a > 2.5 * sigma && a > 1e-9) {
                        w[i] *= (2.5 * sigma / a).coerceIn(0.05, 1.0)
                    }
                }
            }
        }
        return if (slope.isFinite() && sigma.isFinite()) slope to sigma else null
    }

    private fun push(s: Sample) {
        synchronized(samples) {
            samples.add(s)
            while (samples.isNotEmpty() && s.tNs - samples[0].tNs > 20_000_000_000L) {
                samples.removeAt(0)
            }
            if (samples.size > 40) samples.removeAt(0)
        }
    }

    companion object {
        private const val MIN_INTERVAL_MS = 1000L
        private const val WINDOW_NS = 6_000_000_000L
        private const val HS_WINDOW_NS = 12_000_000_000L
        private const val EARTH_R = 6378137.0
    }
}
