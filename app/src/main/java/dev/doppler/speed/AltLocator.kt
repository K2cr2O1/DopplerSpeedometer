package dev.doppler.speed

import android.content.Context
import com.amap.api.location.AMapLocation
import com.amap.api.location.AMapLocationClient
import com.amap.api.location.AMapLocationClientOption
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** 回退层级：NET = WiFi+基站，CELL = 仅基站，BASIC = 缓存/最后已知位置 */
enum class AltTier(val label: String) { NET("WiFi/基站"), CELL("基站"), BASIC("缓存/基站") }

/** 网络/基站定位解算出的位置与（可选的）速度 */
data class AltFix(
    val lat: Double,
    val lon: Double,
    val accuracy: Double,
    val speed: Double?,
    val sigma: Double?,
    val type: String,
    val timeMs: Long,
    val bearing: Double?,
    val hasBearing: Boolean
)

/**
 * 卫星不可用时的替代定位：高德定位 SDK 走 WiFi / 基站 / 离线 混合。
 *
 * 速度不用 SDK 给的瞬时值（网络定位没有多普勒），而是用两次定位的位移除以时间：
 * 位移噪声 ±(精度和)，所以 σ 直接按 (accA+accB)/Δt 估，通常在 3–10 m/s，
 * 只会以极低权重参与融合，主要作用是「别让位置和轨迹断掉」。
 */
class AltLocator(
    context: Context,
    private val tier: AltTier,
    private val onAlt: (AltFix) -> Unit
) {

    private class P(val tNs: Long, val lat: Double, val lon: Double, val acc: Double)

    private val ctx = context.applicationContext
    private val history = ArrayList<P>(16)
    private var client: AMapLocationClient? = null
    private var running = false

    fun start() {
        if (running) return
        running = true
        runCatching {
            AMapLocationClient.updatePrivacyShow(ctx, true, true)
            AMapLocationClient.updatePrivacyAgree(ctx, true)
            val c = AMapLocationClient(ctx)
            val opt = AMapLocationClientOption().apply {
                // NET：GPS 开着就走高精度，GPS 关了走低功耗（WiFi+基站）
                // CELL：强制低功耗，SDK 只会用基站/WiFi 清单解算，不唤醒 GNSS
                locationMode = if (tier == AltTier.CELL) {
                    AMapLocationClientOption.AMapLocationMode.Battery_Saving
                } else {
                    AMapLocationClientOption.AMapLocationMode.Hight_Accuracy
                }
                isNeedAddress = false
                isOnceLocation = false
                isOnceLocationLatest = false
                isMockEnable = false
                isLocationCacheEnable = false
                isSensorEnable = true
                interval = 1000L
            }
            c.setLocationOption(opt)
            c.setLocationListener { loc -> handle(loc) }
            c.startLocation()
            client = c
        }.onFailure { running = false }
    }

    fun stop() {
        running = false
        runCatching { client?.stopLocation() }
        runCatching { client?.onDestroy() }
        client = null
        synchronized(history) { history.clear() }
    }

    fun isRunning(): Boolean = running

    private fun handle(loc: AMapLocation?) {
        if (loc == null) return
        if (loc.errorCode != 0) return
        val acc = loc.accuracy.toDouble()
        // 基站解算动辄 300–500 m，仍然保留：位置没用，但点间位移能推粗略速度
        if (!acc.isFinite() || acc <= 0.0 || acc > 600.0) return
        val lat = loc.latitude
        val lon = loc.longitude
        if (!lat.isFinite() || !lon.isFinite()) return

        val tNs = loc.time * 1_000_000L   // AMap 给的是毫秒时间戳
        val tMs = if (loc.time > 0) loc.time else System.currentTimeMillis()
        val type = when (loc.locationType) {
            1 -> "GPS"
            2 -> "前定位"
            3 -> "基站"
            4 -> "WiFi"
            5, 6 -> "离线/缓存"
            8 -> "网络"
            else -> "混合"
        }
        // 低功耗模式下即使 SDK 报 WiFi，只要没有 WiFi 连接就是基站解算
        val label = if (tier == AltTier.CELL) "基站" else type

        val v = speedFromHistory(tNs, lat, lon, acc)
        val bearing = if (loc.bearing.isFinite() && loc.bearing >= 0f) loc.bearing.toDouble() else null
        onAlt(
            AltFix(
                lat = lat, lon = lon, accuracy = acc,
                speed = v?.first, sigma = v?.second,
                type = label, timeMs = tMs,
                bearing = bearing, hasBearing = bearing != null
            )
        )
        synchronized(history) {
            history.add(P(tNs, lat, lon, acc))
            while (history.isNotEmpty() && tNs - history[0].tNs > 16_000_000_000L) history.removeAt(0)
            if (history.size > 18) history.removeAt(0)
        }
    }

    /** 取 4–14 s 前的一个点做长基线差分，返回 速度 m/s 与 σ */
    private fun speedFromHistory(tNs: Long, lat: Double, lon: Double, acc: Double): Pair<Double, Double>? {
        val pts = synchronized(history) { ArrayList(history) }
        if (pts.isEmpty()) return null
        val base = pts.firstOrNull { (tNs - it.tNs) in 4_000_000_000L..14_000_000_000L } ?: return null
        val dt = (tNs - base.tNs) / 1e9
        if (dt < 3.5) return null

        val dLat = Math.toRadians(lat - base.lat)
        val dLon = Math.toRadians(lon - base.lon) * cos(Math.toRadians((lat + base.lat) / 2.0))
        val dist = 6378137.0 * sqrt(dLat * dLat + dLon * dLon)
        if (!dist.isFinite()) return null

        val speed = dist / dt
        // 位置噪声按精度和估，除以时间得到速度噪声
        val sigma = max(0.6, (acc + base.acc) / dt * 0.6)
        return speed to min(sigma, 45.0)
    }
}
