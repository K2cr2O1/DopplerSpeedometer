package dev.doppler.speed

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 速度融合器：二维卡尔曼滤波，状态 x = [v, b]
 *
 *  v : 融合后的地速 (m/s)，恒为非负
 *  b : 加速度计沿航向零偏 (m/s^2)
 *
 *  GNSS（Doppler）速度作为量测做更新；两次定位之间用 IMU 沿航向加速度积分做预测。
 *  静止判定触发 ZUPT（零速修正），把积分漂移钳回零。
 */
class SpeedEngine {

    /** 融合速度 m/s */
    var velocity = 0.0
        private set

    /** 当前速度估计的标准差 m/s = sqrt(P[0,0])，直接给界面做「±x.xx」显示 */
    val velocitySigma: Double
        get() = sqrt(max(0.0, p00))

    /** 估计出的加速度零偏 m/s^2 */
    var bias = 0.0
        private set

    /** 最近一次 GNSS 速度 m/s */
    var gnssSpeed = 0.0
        private set

    /** 最近一次 GNSS 速度标准差 m/s */
    var gnssSigma = 1.0
        private set

    /** 最近一次 GNSS fix 的时间戳（System.currentTimeMillis） */
    var gnssTimeMs = 0L
        private set

    var gnssSeen = false
        private set

    // 协方差矩阵 P = [[p00, p01], [p01, p11]]
    private var p00 = 4.0
    private var p01 = 0.0
    private var p11 = 0.09

    /** 高铁/高速档：过程噪声放大、关掉 ZUPT、放宽新息门限 */
    @Volatile var highSpeedProfile = false

    private var lastImuNs = 0L
    private var stillAccumMs = 0.0

    companion object {
        private const val Q_ACC = 0.6          // 白噪声加速度谱密度 m^2/s^3
        private const val Q_BIAS = 3e-4        // 零偏随机游走
        private const val ZUPT_SPEED = 1.4     // 低于此速度才可能判定静止 m/s
        private const val STILL_ACC = 0.45     // 静止时加速度模长阈值 m/s^2
        private const val STILL_MS = 2500.0    // 持续静止多久后钳零
        private const val MAX_INNOV = 8.0      // 新息异常阈值（顺带防 GNSS 野值）
        private const val HS_Q_ACC = 2.2       // 高速档过程噪声：允许真实加减速（0–250 km/h 约 70 s）
    }

    /**
     * 喂入一个 IMU 采样。
     * @param accelForward 世界系下沿航向的线加速度（已去重力）m/s^2
     * @param accelMag     三轴合成加速度模长（已去重力）m/s^2，用于静止判定
     * @param timestampNs  SensorEvent.timestamp（单调时钟）
     * @param nowMs        墙钟时间，用于判断 GNSS 是否过期
     */
    fun onImu(accelForward: Double, accelMag: Double, timestampNs: Long, nowMs: Long) {
        if (lastImuNs == 0L) {
            lastImuNs = timestampNs
            return
        }
        val dt = (timestampNs - lastImuNs) / 1e9
        lastImuNs = timestampNs
        if (dt <= 0.0 || dt > 0.25) return        // 掉帧或时间戳跳变直接丢弃

        // ---------- 预测 ----------
        velocity = max(0.0, velocity + (accelForward - bias) * dt)

        val staleSec = if (gnssTimeMs > 0) (nowMs - gnssTimeMs) / 1000.0 else 99.0
        // 卫星越久没更新，过程噪声越大，让滤波器更愿意接受下一次量测
        val qBase = if (highSpeedProfile) HS_Q_ACC else Q_ACC
        val qAcc = qBase * (1.0 + min(3.0, staleSec / 4.0))

        val q00 = qAcc * dt * dt * dt / 3.0
        val q01 = qAcc * dt * dt / 2.0
        val q11 = qAcc * dt + Q_BIAS * dt

        val n00 = p00 - 2.0 * dt * p01 + dt * dt * p11 + q00
        val n01 = p01 - dt * p11 + q01
        val n11 = p11 + q11
        p00 = n00
        p01 = n01
        p11 = n11

        // ---------- 静止检测 / ZUPT ----------
        // 高铁档整车都在动，加速度计的「静止」判据会误杀（过隧道时持续抖动反而不会触发，
        // 但进站前减速 + 轨道接缝会让模长时高时低），直接关掉更稳
        if (!highSpeedProfile && accelMag < STILL_ACC && velocity < ZUPT_SPEED) {
            stillAccumMs += dt * 1000.0
        } else {
            stillAccumMs = 0.0
        }
        if (stillAccumMs > STILL_MS) {
            velocity = 0.0
            bias = bias * 0.8 + accelForward * 0.2   // 静止时用重力残差学零偏
            p00 = min(p00, 0.02)
        }
    }

    /**
     * 喂入一个 GNSS 速度量测。
     * @param speed  地速 m/s
     * @param sigma  速度标准差 m/s（来自 speedAccuracy 或水平精度换算）
     * @param timeMs fix 时间戳
     */
    fun onGnss(speed: Double, sigma: Double, timeMs: Long) {
        gnssSpeed = speed
        gnssSigma = sigma
        gnssTimeMs = timeMs
        gnssSeen = true

        // 定位头几帧速度可能尚未 Doppler 稳定，也允许纯位移差分结果参与
        val r = max(0.02, sigma * sigma)
        val s = p00 + r
        if (s <= 1e-9) return

        val innov = speed - velocity

        // 严重不一致（IMU 跑飞或 GNSS 野值）时直接对齐，避免滤波器被拖死
        val innovLimit = if (highSpeedProfile) 3.0 * MAX_INNOV else MAX_INNOV
        if (abs(innov) > innovLimit && sigma < (if (highSpeedProfile) 3.0 else 2.0)) {
            velocity = max(0.0, speed)
            p00 = max(p00, r)
            stillAccumMs = 0.0
            return
        }

        val k0 = p00 / s
        val k1 = p01 / s
        velocity = max(0.0, velocity + k0 * innov)
        bias += k1 * innov

        val n00 = (1.0 - k0) * p00
        val n01 = (1.0 - k0) * p01
        val n11 = p11 - k1 * p01
        p00 = n00
        p01 = n01
        p11 = n11

        if (velocity < ZUPT_SPEED && speed < ZUPT_SPEED) {
            // 静止区间：把速度压到零附近，抑制慢漂移
            velocity *= 0.9
        }
    }

    fun reset() {
        velocity = 0.0
        bias = 0.0
        gnssSpeed = 0.0
        gnssTimeMs = 0L
        gnssSeen = false
        p00 = 4.0
        p01 = 0.0
        p11 = 0.09
        lastImuNs = 0L
        stillAccumMs = 0.0
        highSpeedProfile = false
    }
}
