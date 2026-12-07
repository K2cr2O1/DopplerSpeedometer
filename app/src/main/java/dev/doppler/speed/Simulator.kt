package dev.doppler.speed

import kotlin.math.cos

/**
 * 合成轨迹，用来在没有实车/实机的情况下压测滤波与量程：
 * 速度曲线 + 位置积分 + 隧道（定位中断）区段。
 * 只喂「GNSS 速度量测」，不喂 IMU，所以能直接看出滤波在丢星时的保持能力。
 */
class Simulator(val profile: SimProfile) {

    var tSec = 0.0
        private set

    var speedMps = 0.0
        private set

    var lat = 30.35
        private set

    var lon = 120.15
        private set

    /** 航向：约东北 40°，位置按平面近似累加 */
    private val heading = Math.toRadians(40.0)
    private val northRate = cos(heading)

    fun step(dtSec: Double) {
        val vMid = speedAt(tSec + dtSec / 2.0)
        speedMps = speedAt(tSec)
        val d = vMid * dtSec
        val dNorth = d * northRate
        val dEast = d * Math.sin(heading)
        lat += Math.toDegrees(dNorth / EARTH_R)
        lon += Math.toDegrees(dEast / (EARTH_R * cos(Math.toRadians(lat))))
        tSec += dtSec
    }

    fun speedAt(t: Double): Double = when (profile) {
        SimProfile.HSR, SimProfile.TUNNEL -> 97.2 * ramp(t, 0.0, 300.0)
        SimProfile.TRAIN -> 33.3 * ramp(t, 0.0, 150.0)
        SimProfile.FLIGHT -> 250.0 * ramp(t, 0.0, 600.0)
        SimProfile.OFF -> 0.0
    }

    /** 隧道：高铁 90–140 s、200–260 s 无定位；飞机 600–660 s 模拟卫星丢失 */
    fun inOutage(): Boolean = when (profile) {
        SimProfile.TUNNEL -> (tSec in 90.0..140.0) || (tSec in 200.0..260.0)
        SimProfile.FLIGHT -> tSec in 600.0..660.0
        else -> false
    }

    /** 0→1 的加速段，之后保持（smoothstep，避免阶跃） */
    private fun ramp(t: Double, t0: Double, t1: Double): Double {
        if (t <= t0) return 0.0
        if (t >= t1) return 1.0
        val x = (t - t0) / (t1 - t0)
        return x * x * (3.0 - 2.0 * x)
    }

    companion object {
        private const val EARTH_R = 6378137.0
    }
}
