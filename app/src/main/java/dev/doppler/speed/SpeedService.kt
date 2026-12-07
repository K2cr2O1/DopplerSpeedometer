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
