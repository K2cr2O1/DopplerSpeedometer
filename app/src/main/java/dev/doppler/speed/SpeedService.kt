package dev.doppler.speed

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.util.Locale

/**
 * 前台服务：持有 GNSS / IMU / 融合器，负责会话计时、里程、峰值和 CSV 记录。
 *
 * 放在服务里而不是 Activity 里，是为了熄屏、切到后台、锁进兜里也能继续测速，
 * 并且途中不会被系统当成后台进程回收。
 */
class SpeedService : Service() {

    private val ui = Handler(Looper.getMainLooper())

    private val engine = SpeedEngine()
    private var gnss: GnssMonitor? = null
    private var imu: ImuSource? = null
    private var alt: AltLocator? = null
    private var altTierNow: AltTier? = null
    private var lastBasicMs = 0L
    private var curLevel = LocLevel.HIGH
    private var probe: ProbeLog? = null
    private var sim: Simulator? = null
    private var lastSimFixMs = 0L
    private var lastMode: TravelMode? = null
    private var log: CsvLog? = null
    private var wake: PowerManager.WakeLock? = null

    private var running = false
    private var maxKmh = 0.0
    private var distM = 0.0
    private var elapsedSec = 0.0
    private var lastTickMs = 0L
    private var lastDiagMs = 0L
    private var lastDiagVerdict: String? = null
    private var lastNotifSec = -1L

    // 巡航报告统计
    private var gnssTicks = 0
    private var totalTicks = 0
    private val bandSec = DoubleArray(5)

    private var satUsed = 0
    private var satTotal = 0
    private var lastFixWall = 0L
    private var cn0 = 0f
    private var hsSince = 0L
    private var luSince = 0L
    private var hsOn = false
    private var hAcc = Double.NaN
    private var sessionStartMs = 0L
    private val trackPoints = ArrayList<TrackPoint>(256)
    private var linkState = Telemetry.LINK_UNKNOWN

    /** 一旦见过 >250 km/h（飞机巡航量级），卫星丢失时不再让加速度计硬推 */
    private var highSpeedLock = false
    private var lastLostSec = 0.0

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            tick()
            ui.postDelayed(this, TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startSession()
            ACTION_RESET -> resetTrip()
            else -> startSession()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    // ---------------- 会话生命周期 ----------------

    private fun startSession() {
        if (running) return
        running = true

        engine.reset()
        maxKmh = 0.0
        distM = 0.0
        elapsedSec = 0.0
        trackPoints.clear()
        Telemetry.track = emptyList()
        lastTickMs = System.currentTimeMillis()
        lastNotifSec = -1L
        gnssTicks = 0
        totalTicks = 0
        bandSec.fill(0.0)
        sessionStartMs = lastTickMs
        linkState = Telemetry.LINK_UNKNOWN

        createChannel()
        val stub = buildNotification("0", "正在获取卫星…", "0km/h")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, stub, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIF_ID, stub)
        }
        acquireWake()

        if (gnss == null) {
            gnss = GnssMonitor(this, onFix = { fix -> handleFix(fix) }, onSatellites = { u, t, c ->
                satUsed = u
                satTotal = t
                cn0 = c
            })
        }
        if (imu == null) {
            imu = ImuSource(this) { forward, magnitude, ts ->
                val skip = highSpeedLock && lastLostSec > 4.0 && satUsed == 0
                if (!skip) engine.onImu(forward, magnitude, ts, System.currentTimeMillis())
            }
        }
        curLevel = AppSettings.level(this)
        val simProfile = AppSettings.sim(this)
        sim = if (simProfile != SimProfile.OFF) Simulator(simProfile) else null

        if (sim == null && curLevel != LocLevel.POWER && curLevel != LocLevel.CELL) {
            gnss?.start()
            imu?.start()
        } else if (sim == null) {
            // 省电/仅基站级别：不订阅卫星，靠网络解算
            gnss?.stop()
            imu?.stop()
        } else {
            // 模拟模式不采真实定位，避免两路数据打架
            gnss?.stop()
            imu?.stop()
            lastSimFixMs = 0L
        }

        if (AppSettings.probeEnabled(this)) {
            probe = ProbeLog(this)
            probe?.event("session_start", AppSettings.mode(this).key, "sim=${simProfile.key}")
        }

        log = if (AppSettings.prefs(this).getBoolean("csv_enabled", true)) {
            CsvLog(this).also { it.start() }
        } else null
        Telemetry.logPath = log?.file?.absolutePath

        Telemetry.running = true
        Telemetry.sourceLabel = "正在获取卫星…"
        Telemetry.sourceLevel = Telemetry.LVL_WARN

        ui.removeCallbacks(ticker)
        ui.post(ticker)
    }

    private fun shutdown() {
        if (!running) return
        running = false
        if (elapsedSec > 0.5 || distM > 1.0) {
            Telemetry.tripReport = TripReport(
                distM = distM,
                sec = elapsedSec,
                maxKmh = maxKmh,
                avgKmh = if (elapsedSec > 0.5) distM / elapsedSec * 3.6 else 0.0,
                gnssRatio = if (totalTicks > 0) gnssTicks.toDouble() / totalTicks else 0.0,
                bands = listOf(
                    "静止/步行 <40" to bandSec[0] + bandSec[1],
                    "城郊 40–120" to bandSec[2],
                    "高速 120–300" to bandSec[3],
                    "超高速 >300" to bandSec[4]
                ),
                csvPath = Telemetry.logPath
            )
        }
        ui.removeCallbacks(ticker)
        probe?.event("session_end", AppSettings.mode(this).key, "dist=${distM.toInt()}m")
        probe?.close()
        probe = null
        sim = null
        gnss?.stop()
        imu?.stop()
        alt?.stop()
        alt = null
        altTierNow = null
        Telemetry.altActive = false
        log?.stop()
        releaseWake()

        Telemetry.running = false
        Telemetry.speedKmh = 0.0
        Telemetry.sourceLabel = "已停止"
        Telemetry.sourceLevel = Telemetry.LVL_NONE

        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    private fun resetTrip() {
        maxKmh = 0.0
        distM = 0.0
        elapsedSec = 0.0
        lastTickMs = System.currentTimeMillis()
        Telemetry.maxKmh = 0.0
        Telemetry.distanceM = 0.0
        trackPoints.clear()
        Telemetry.track = emptyList()
        Telemetry.elapsedSec = 0.0
        // 另起一个文件，方便把「归零」后的行程单独看
        log?.start()
        Telemetry.logPath = log?.file?.absolutePath
    }

    // ---------------- 数据回调 ----------------

    private fun handleFix(fix: Fix) {
        Telemetry.coarse = false
        lastFixWall = fix.timeMs
        hAcc = fix.accuracy
        Telemetry.lat = fix.lat
        Telemetry.lon = fix.lon
        appendTrack(fix)
        if (fix.hasCourse) {
            imu?.onGnssCourse(fix.courseDeg, fix.speed)
        }
        val fixKmh = fix.speed * 3.6
        if (AppSettings.mode(this) != TravelMode.FLIGHT) {
            if (fixKmh > 250.0) highSpeedLock = true
            else if (fixKmh < 200.0) highSpeedLock = false
        }
        engine.onGnss(fix.speed, fix.sigma, fix.timeMs)
        if (AppSettings.probeEnabled(this)) {
            if (probe == null) probe = ProbeLog(this)
            probe?.fix(fix, engine.velocitySigma, "gnss", AppSettings.mode(this).key, satUsed, cn0)
        }
    }

    private fun appendTrackRaw(lat: Double, lon: Double, timeMs: Long) {
        if (!lat.isFinite() || !lon.isFinite()) return
        val last = trackPoints.lastOrNull()
        if (last != null) {
            val dLat = Math.toRadians(lat - last.lat)
            val dLon = Math.toRadians(lon - last.lon) * Math.cos(Math.toRadians(lat))
            val d = 6378137.0 * kotlin.math.hypot(dLat, dLon)
            if (d < 3.0) return
            if (d > 20000.0) return
        }
        trackPoints.add(TrackPoint(lat, lon, timeMs))
        if (trackPoints.size > 4000) trackPoints.removeAt(0)
        Telemetry.track = trackPoints.toList()
    }

    /** 3 m 以上的位移才记一个点，避免静止时把列表塞满 */
    private fun appendTrack(fix: Fix) {
        val last = trackPoints.lastOrNull()
        if (last != null) {
            val dLat = Math.toRadians(fix.lat - last.lat)
            val dLon = Math.toRadians(fix.lon - last.lon) * Math.cos(Math.toRadians(fix.lat))
            val d = 6378137.0 * kotlin.math.hypot(dLat, dLon)
            if (d < 3.0) return
        }
        trackPoints.add(TrackPoint(fix.lat, fix.lon, fix.timeMs))
        if (trackPoints.size > 4000) trackPoints.removeAt(0)
        Telemetry.track = trackPoints.toList()
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        val dt = if (lastTickMs > 0) ((now - lastTickMs) / 1000.0).coerceIn(0.0, 0.6) else 0.0
        lastTickMs = now

        val v = engine.velocity
        val kmh = v * 3.6
        distM += v * dt
        if (kmh > 0.6) elapsedSec += dt
        if (kmh > maxKmh) maxKmh = kmh

        val lostSec = if (lastFixWall > 0) {
            (now - lastFixWall) / 1000.0
        } else {
            ((now - sessionStartMs) / 1000.0).coerceAtLeast(0.0)
        }
        lastLostSec = lostSec
        syncMode(now, engine.velocity * 3.6)
        runSim(dt, now)
        updateAlt(lostSec, now)
        val label = sourceLabel(lostSec)
        val level = sourceLevel(lostSec)
        updateLink(lostSec, now)

        totalTicks++
        if (level == Telemetry.LVL_OK) gnssTicks++
        val band = when {
            kmh < 3 -> 0
            kmh < 40 -> 1
            kmh < 120 -> 2
            kmh < 300 -> 3
            else -> 4
        }
        bandSec[band] += dt.coerceAtLeast(0.0)

        Telemetry.running = true
        Telemetry.speedKmh = kmh
        Telemetry.speedSigmaMps = engine.velocitySigma
        Telemetry.sourceLabel = label
        Telemetry.sourceLevel = level
        Telemetry.satUsed = satUsed
        Telemetry.cn0 = cn0
        Telemetry.satTotal = satTotal
        Telemetry.hAcc = hAcc
        Telemetry.gnssAgeSec = lostSec
        Telemetry.maxKmh = maxKmh
        Telemetry.distanceM = distM
        Telemetry.elapsedSec = elapsedSec

        log?.write(elapsedSec, v, label, satUsed, hAcc)

        val sec = now / 1000
        if (sec != lastNotifSec) {
            lastNotifSec = sec
            updateNotification(kmh, label)
        }
    }

    /**
     * 链路判定 + 自动降级。
     *
     * 时间阈值：4 s 无有效速度就算丢失（原有行为）；8 s 一颗卫星都看不到、或 12 s 精度劣于 50 m、
     * 或 15 s 彻底没 fix，额外标记「疑似室内/地下/隧道」，因为这种情况下继续等定位没有意义。
     * 状态带迟滞：只有完整拿到 fix 且星数 >= 5 才回到 LINK_OK，避免在门口来回抖动。
     */
    private fun updateLink(lostSec: Double, now: Long) {
        // 冷启动先给 12 s 搜星时间，已经定位过则 4 s 就算丢
        val graceSec = if (lastFixWall == 0L) 12.0 else when (lastMode) {
            TravelMode.FLIGHT -> 25.0
            TravelMode.HSR -> 10.0
            TravelMode.TRAIN -> 8.0
            TravelMode.CAR -> 4.0
            else -> if (hsOn) 10.0 else 4.0
        }
        val underground = lostSec >= 15.0 &&
            (satUsed == 0 || (hAcc.isFinite() && hAcc > 50.0))
        val link = when {
            lostSec < graceSec && satUsed >= 5 -> Telemetry.LINK_OK
            lostSec < graceSec -> Telemetry.LINK_WEAK
            else -> Telemetry.LINK_LOST
        }
        if (link == Telemetry.LINK_LOST && linkState != Telemetry.LINK_LOST) {
            Telemetry.fallbackSeq++
            Telemetry.fallbackReason = lostReason(lostSec, underground)
        }
        if (link != Telemetry.LINK_LOST && Telemetry.fallbackReason.isNotEmpty()) {
            Telemetry.fallbackReason = ""
        }
        linkState = link
        Telemetry.linkState = link
        Telemetry.undergroundSuspected = underground
    }

    /**
     * 手动模式优先：AUTO 才跑速度自适应；其它模式固定参数。
     * 每 tick 读一次 prefs（内存缓存，成本可忽略），设置里改完立刻生效。
     */
    private fun syncMode(now: Long, kmh: Double) {
        val mode = AppSettings.mode(this)
        if (mode != lastMode) {
            lastMode = mode
            when (mode) {
                TravelMode.AUTO -> Unit
                TravelMode.CAR -> { setHighSpeed(false); highSpeedLock = false }
                TravelMode.TRAIN, TravelMode.HSR -> { setHighSpeed(true); highSpeedLock = false }
                TravelMode.FLIGHT -> { setHighSpeed(true); highSpeedLock = true }
            }
            probe?.event("mode", mode.key, mode.label)
        }
        if (mode == TravelMode.AUTO) updateProfile(now, kmh)
    }

    /** 合成轨迹：1 Hz 喂速度量测，隧道段故意不喂，检验保持能力 */
    private fun runSim(dt: Double, now: Long) {
        val s = sim ?: return
        s.step(dt)
        Telemetry.lat = s.lat
        Telemetry.lon = s.lon
        Telemetry.hAcc = 3.0
        satUsed = if (s.inOutage()) 0 else 20
        satTotal = if (s.inOutage()) 0 else 40
        cn0 = if (s.inOutage()) 0f else 34f

        if (!s.inOutage() && now - lastSimFixMs >= 950) {
            lastSimFixMs = now
            lastFixWall = now
            engine.onGnss(s.speedMps, 0.7, now)
            if (s.speedMps * 3.6 > 250.0) highSpeedLock = true else if (s.speedMps * 3.6 < 200.0) highSpeedLock = false
            probe?.fix(
                Fix(
                    speed = s.speedMps, sigma = 0.7,
                    courseDeg = 40.0, hasCourse = true,
                    timeMs = now, accuracy = 3.0,
                    lat = s.lat, lon = s.lon
                ),
                engine.velocitySigma, "sim", AppSettings.mode(this).key, satUsed, cn0, "sim=${s.profile.key}"
            )
        }
    }

    private fun updateProfile(now: Long, kmh: Double) {
        if (AppSettings.mode(this) != TravelMode.AUTO) return
        if (kmh >= 120.0) {
            luSince = 0L
            if (hsSince == 0L) hsSince = now
            if (!hsOn && now - hsSince >= 15_000) setHighSpeed(true)
        } else if (kmh <= 90.0) {
            hsSince = 0L
            if (hsOn) {
                if (luSince == 0L) luSince = now
                if (now - luSince >= 30_000) setHighSpeed(false)
            }
        }
    }

    private fun setHighSpeed(on: Boolean) {
        hsOn = on
        engine.highSpeedProfile = on
        gnss?.highSpeed = on
        Telemetry.highSpeedProfile = on
        if (on) {
            // 高铁上基站切换频繁，网络定位位置粗、速度基本不可用，只留位置兜底不喂速度
            alt?.let { if (it.isRunning()) it.stop() }
            alt = null
            altTierNow = null
            Telemetry.altActive = false
            Telemetry.altType = ""
        }
    }

    /**
     * 回退层级：WiFi 可用 → NET（WiFi+基站）；只有蜂窝数据 → CELL（纯基站解算）；
     * 列网都没了 → BASIC（拿系统最后已知位置兜底，标注缓存时长）。
     */
    private fun desiredTier(): AltTier {
        if (curLevel == LocLevel.CELL) return AltTier.CELL
        val wifi = runCatching {
            val wm = getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager
            wm.isWifiEnabled
        }.getOrDefault(false)
        val online = runCatching {
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            cm.activeNetwork != null
        }.getOrDefault(false)
        return when {
            wifi -> AltTier.NET
            online -> AltTier.CELL
            else -> AltTier.BASIC
        }
    }

    private fun startAlt(tier: AltTier) {
        alt?.stop()
        alt = null
        altTierNow = tier
        if (tier == AltTier.BASIC) return   // BASIC 不走 SDK，直接轮询最后已知位置
        alt = AltLocator(this, tier) { f -> handleAlt(f) }
        alt?.start()
    }

    private fun updateAlt(lostSec: Double, now: Long) {
        if (sim != null) return
        val forced = curLevel == LocLevel.POWER || curLevel == LocLevel.CELL
        if (hsOn && !forced) return

        val need = forced ||
            !(gnss?.gpsEnabled ?: true) ||
            (satUsed == 0 && lostSec >= 6.0) ||
            linkState == Telemetry.LINK_LOST ||
            (hAcc.isFinite() && hAcc > 80.0)
        if (need) {
            val tier = desiredTier()
            if (alt == null && altTierNow != AltTier.BASIC) startAlt(tier)
            else if (altTierNow == AltTier.BASIC && tier != AltTier.BASIC) startAlt(tier)
            else if (alt != null && altTierNow != tier) startAlt(tier)
            else if (altTierNow == AltTier.BASIC) basicPoll(now)
        } else if (satUsed >= 5 && lostSec < 4.0) {
            alt?.stop()
            alt = null
            altTierNow = null
            Telemetry.altActive = false
            Telemetry.altType = ""
        }
    }

    /** 连 Wi-Fi 和蜂窝都没有时，只能拿系统缓存的最后位置当锚点 */
    private fun basicPoll(now: Long) {
        if (now - lastBasicMs < 10_000) return
        lastBasicMs = now
        val lm = getSystemService(android.location.LocationManager::class.java) ?: return
        val cands = listOf(
            android.location.LocationManager.GPS_PROVIDER,
            android.location.LocationManager.NETWORK_PROVIDER,
            android.location.LocationManager.PASSIVE_PROVIDER
        ).mapNotNull { p ->
            runCatching { lm.getLastKnownLocation(p) }.getOrNull()
        }
        val best = cands.maxByOrNull { it.time } ?: return
        val ageMin = ((now - best.time) / 60000.0).coerceAtLeast(0.0).toInt()
        if (ageMin > 60) {
            Telemetry.altActive = true
            Telemetry.altType = "缓存超时"
            return
        }
        Telemetry.lat = best.latitude
        Telemetry.lon = best.longitude
        Telemetry.hAcc = best.accuracy.toDouble()
        Telemetry.altActive = true
        Telemetry.altType = "缓存 ${ageMin}min"
        Telemetry.altAcc = best.accuracy.toDouble()
        if (best.accuracy <= 40.0) appendTrackRaw(best.latitude, best.longitude, best.time)
    }

    private fun handleAlt(f: AltFix) {
        Telemetry.altActive = true
        Telemetry.altType = f.type
        Telemetry.altAcc = f.accuracy

        if (hsOn && curLevel != LocLevel.POWER && curLevel != LocLevel.CELL) return

        Telemetry.coarse = f.accuracy > 40.0 || f.type.startsWith("缓存") || altTierNow == AltTier.CELL

        // 位置：网络定位精度差，只在卫星明显失效时顶替界面坐标；轨迹只收较准的点
        val gnssStale = lastFixWall == 0L || (System.currentTimeMillis() - lastFixWall) > 6000
        if (gnssStale && f.lat.isFinite() && f.lon.isFinite()) {
            Telemetry.lat = f.lat
            Telemetry.lon = f.lon
            Telemetry.hAcc = f.accuracy
        }
        if (f.accuracy <= 40.0) appendTrackRaw(f.lat, f.lon, f.timeMs)

        // 速度：网络定位只能靠位移差分，σ 很大，仅作弱约束
        val v = f.speed
        val sigma = f.sigma
        if (gnssStale && v != null && sigma != null && v.isFinite() && sigma.isFinite()) {
            val kmh = v * 3.6
            // 基站级位移速度可能很差，但用户要「哪怕不精准也推一个速度」，放宽到 40 m/s 的 σ
            if (kmh in 1.0..600.0) engine.onGnss(v, sigma.coerceIn(1.0, 40.0), f.timeMs)
        }
    }

    private fun lostReason(lostSec: Double, underground: Boolean): String {
        val sec = lostSec.toInt().coerceAtMost(999)
        return when {
            !(gnss?.gpsEnabled ?: true) ->
                "系统定位服务已关闭，正在用本机传感器推算"
            highSpeedLock ->
                "高速巡航中卫星被机舱/车厢遮挡：加速度计在 250 km/h 以上无法推算，已保持最后速度"
            underground && satTotal == 0 ->
                "连续 ${sec}s 扫不到卫星（疑似室内/地下/隧道），已切本机传感器推算"
            underground && satUsed == 0 ->
                "可见 ${satTotal} 颗卫星但都没参与定位（疑似被遮挡或在地下），已切本机传感器推算"
            underground ->
                "定位精度 ±${String.format(Locale.US, "%.0f", hAcc)} m、${sec}s 无有效速度（疑似地下/城市峡谷），已切本机传感器推算"
            satTotal == 0 ->
                "${sec}s 还没搜到卫星，先切本机传感器推算"
            satUsed == 0 ->
                "可见 ${satTotal} 颗卫星但没参与定位，已切本机传感器推算"
            else ->
                "${sec}s 没有有效卫星速度，已切本机传感器推算"
        }
    }

    private fun sourceLabel(age: Double): String = when {
        sim != null -> "模拟 · ${sim?.profile?.label ?: ""}" + if (sim?.inOutage() == true) " · 失星保持" else " · 合成轨迹"
        Telemetry.altActive ->
            (if (Telemetry.coarse) "粗略 · " else "") +
            (if (altTierNow == AltTier.BASIC) "仅基站/缓存定位" else "网络定位") +
                " · ${Telemetry.altType} · ±${if (Telemetry.altAcc.isFinite()) String.format(Locale.US, "%.0f", Telemetry.altAcc) + "m" else "?"}"
        !(gnss?.gpsEnabled ?: true) -> "定位关闭 · 传感器推算"
        hsOn && satUsed >= 1 && age < (if (lastMode == TravelMode.FLIGHT) 25.0 else 10.0) ->
            when (lastMode) {
                TravelMode.HSR -> "高铁模式"
                TravelMode.TRAIN -> "火车模式"
                TravelMode.FLIGHT -> "飞行模式"
                else -> "高速档"
            } + " · 卫星 $satUsed 颗 · 沿航向回归"
        highSpeedLock && age >= 4.0 -> "高速巡航 · 卫星丢失 ${age.toInt().coerceAtMost(999)}s · 保持速度"
        age < 4.0 && satUsed >= 5 -> "卫星定位 · $satUsed 颗"
        age < 4.0 && satUsed >= 1 -> "卫星弱信号 · $satUsed 颗"
        engine.gnssSeen -> "传感器推算 · 卫星丢失 ${age.toInt().coerceAtMost(999)}s"
        else -> "传感器推算 · 无卫星基准"
    }

    private fun sourceLevel(age: Double): Int = when {
        sim != null -> if (sim?.inOutage() == true) Telemetry.LVL_FALLBACK else Telemetry.LVL_OK
        Telemetry.altActive -> if (!Telemetry.coarse && Telemetry.altAcc in 0.0..35.0) Telemetry.LVL_OK else Telemetry.LVL_WARN
        !(gnss?.gpsEnabled ?: true) -> Telemetry.LVL_NONE
        hsOn && age < 10.0 && satUsed >= 1 -> Telemetry.LVL_OK
        highSpeedLock && age >= 4.0 -> Telemetry.LVL_WARN
        age < 4.0 && satUsed >= 5 -> Telemetry.LVL_OK
        age < 4.0 -> Telemetry.LVL_WARN
        engine.gnssSeen -> Telemetry.LVL_FALLBACK
        else -> Telemetry.LVL_WARN
    }

    // ---------------- 通知 ----------------

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "测速会话", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            ch.setSound(null, null)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(main: String, sub: String, chip: String?): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getBroadcast(
            this, 1,
            Intent(this, SpeedControlReceiver::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("$main km/h")
            .setContentText(sub)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat_cross), "结束", stop).build()
            )
            .setCategory(Notification.CATEGORY_SERVICE)

        // Android 16（API 36）实时动态。平台 android.jar 里没有公开的 requestPromotedOngoing()，
        // 提升请求就是 extras 里的布尔位 "android.requestPromotedOngoing"（NotificationCompat 同款）。
        // 其余硬条件是：标准样式 + ongoing + contentTitle + 无 RemoteViews + 非群组摘要 +
        // 未 setColorized + 渠道不是 IMPORTANCE_MIN，这里都满足。
        if (chip != null && Build.VERSION.SDK_INT >= 36) {
            runCatching {
                builder.addExtras(Bundle().apply { putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true) })
                builder.setShortCriticalText(chip)
            }
        }
        return builder.build()
    }

    /** 每秒刷一次通知，并把「是否真的被系统提升为实时动态」读回来给界面用 */
    private fun updateNotification(kmh: Double, label: String) {
        val main = fmt(kmh)
        val sub = if (Telemetry.linkState == Telemetry.LINK_LOST) {
            "⚠ 无卫星 · 传感器推算 · $satUsed/$satTotal SAT"
        } else {
            "$label · $satUsed/$satTotal SAT"
        }
        val chip = "${main}km/h"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val is36 = Build.VERSION.SDK_INT >= 36

        // 提升请求始终带上（用户在设置里放开后立刻生效），canPost 只用于提示与诊断
        val allowed = if (is36) {
            runCatching { nm.canPostPromotedNotifications() }.getOrDefault(false)
        } else false
        Telemetry.promoted = allowed

        val built = buildNotification(main, sub, if (is36) chip else null)
        post(built)

        // 提升是系统异步决定的，读回活动通知上的 FLAG_PROMOTED_ONGOING 才作数
        if (is36) {
            val mine = runCatching {
                nm.getActiveNotifications()?.firstOrNull { it.id == NOTIF_ID }
            }.getOrNull()
            Telemetry.isLiveUpdate = mine != null &&
                (mine.notification.flags and Notification.FLAG_PROMOTED_ONGOING) != 0
        } else {
            Telemetry.isLiveUpdate = false
        }

        // 诊断每 2 s 重算一次，结论变化时落盘，界面上点开就能看到最新读数
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed - lastDiagMs > 2000) {
            lastDiagMs = nowElapsed
            val report = LiveUpdateDiag.build(this, nm, CHANNEL_ID, NOTIF_ID, built)
            Telemetry.diagText = report.text
            Telemetry.diagVerdict = report.verdict
            if (report.verdict != lastDiagVerdict) {
                lastDiagVerdict = report.verdict
                writeDiag(report.text)
            }
        }
    }

    /** 诊断报告落到 logs/diag.txt，方便连同 CSV 一起发出来 */
    private fun writeDiag(text: String) {
        Thread {
            runCatching {
                val dir = getExternalFilesDir("logs") ?: File(filesDir, "logs")
                if (!dir.exists()) dir.mkdirs()
                File(dir, "diag.txt").writeText(text)
            }
        }.start()
    }

    private fun post(n: Notification) {
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, n)
        }
    }

    private fun acquireWake() {
        if (wake == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "doppler:speed").apply {
                setReferenceCounted(false)
            }
        }
        wake?.acquire(6 * 60 * 60 * 1000L)
    }

    private fun releaseWake() {
        runCatching { if (wake?.isHeld == true) wake?.release() }
    }

    private fun fmt(v: Double): String = String.format(Locale.US, "%.0f", v)

    companion object {
        const val ACTION_START = "dev.doppler.speed.START"
        const val ACTION_STOP = "dev.doppler.speed.STOP"
        const val ACTION_RESET = "dev.doppler.speed.RESET"

        const val CHANNEL_ID = "speed_session"
        const val NOTIF_ID = 1001
        private const val TICK_MS = 100L

        /** NotificationCompat.NotificationCompat#EXTRA_REQUEST_PROMOTED_ONGOING 的真实字符串 */
        private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

        fun start(context: Context) {
            val i = Intent(context, SpeedService::class.java).setAction(ACTION_START)
            runCatching { context.startForegroundService(i) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, SpeedService::class.java)) }
        }

        fun reset(context: Context) {
            runCatching {
                context.startService(Intent(context, SpeedService::class.java).setAction(ACTION_RESET))
            }
        }
    }
}
