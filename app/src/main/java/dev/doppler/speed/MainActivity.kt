package dev.doppler.speed

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import android.widget.EditText
import android.widget.Toast
import com.amap.api.maps.MapsInitializer
import com.amap.api.maps.TextureMapView
import java.util.Locale

/**
 * 界面层：只负责显示 [Telemetry] 快照和下发开始/停止/归零指令。
 * 真正的采样与积分在 [SpeedService] 里，所以切后台、熄屏都不会中断。
 */
class MainActivity : Activity() {

    private lateinit var gauge: SpeedGaugeView
    private lateinit var trace: TraceView
    private lateinit var map: TextureMapView
    private lateinit var mapCtl: TrackMap
    private lateinit var btnMap: TextView
    private lateinit var tvSource: TextView
    private lateinit var tvSat: TextView
    private lateinit var tvMax: TextView
    private lateinit var tvAvg: TextView
    private lateinit var tvDist: TextView
    private lateinit var tvTime: TextView
    private lateinit var tvHint: TextView
    private lateinit var btnUnit: TextView
    private lateinit var btnReset: TextView
    private lateinit var btnShare: TextView
    private lateinit var btnLimit: TextView
    private lateinit var btnToggle: TextView

    private var useMph = false
    private var lastTickMs = 0L
    private var shownKmh = 0.0
    private var lastFallbackSeq = 0
    private var mapVisible = false
    private var lastRunning: Boolean? = null
    private lateinit var floating: FloatingSpeed
    private var limitArrowed = true
    private var shownReport: TripReport? = null

    private val ui = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            try {
              refresh()
            } catch (e: Throwable) {
              // 主线程异常会直接闪退：先兜住，留下日志并在提示行里显示
              CrashLog.record(this@MainActivity, "refresh", e)
              runCatching { tvHint.text = "界面异常: " + (e.message ?: e.javaClass.simpleName) }
            }
            ui.postDelayed(this, 100L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this)
        // 高德合规接口：声明已展示隐私政策并取得同意（地图渲染前必须调用）
        runCatching {
            MapsInitializer.updatePrivacyShow(this, true, true)
            MapsInitializer.updatePrivacyAgree(this, true)
        }
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyEdgeToEdge()

        gauge = findViewById(R.id.gauge)
        trace = findViewById(R.id.trace)
        map = findViewById(R.id.map)
        mapCtl = TrackMap(map).also { it.onCreate(savedInstanceState) }
        floating = FloatingSpeed(this)
        btnMap = findViewById(R.id.btnMap)
        useMph = AppSettings.mph(this)
        tvSource = findViewById(R.id.tvSource)
        tvSat = findViewById(R.id.tvSat)
        findViewById<TextView>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        tvMax = findViewById(R.id.tvMax)
        tvAvg = findViewById(R.id.tvAvg)
        tvDist = findViewById(R.id.tvDist)
        tvTime = findViewById(R.id.tvTime)
        tvHint = findViewById(R.id.tvHint)
        btnUnit = findViewById(R.id.btnUnit)
        btnReset = findViewById(R.id.btnReset)
        btnShare = findViewById(R.id.btnShare)
        btnLimit = findViewById(R.id.btnLimit)
        btnToggle = findViewById(R.id.btnToggle)

        btnUnit.setOnClickListener {
            useMph = !useMph
            AppSettings.setMph(this, useMph)
            applyUnits()
        }
        btnReset.setOnClickListener {
            SpeedService.reset(this)
            trace.clear()
            shownKmh = 0.0
            tvMax.text = "0"
            tvAvg.text = "0"
            tvDist.text = "0 m"
            tvTime.text = "00:00"
        }
        btnMap.setOnClickListener { toggleMap() }
        btnShare.setOnClickListener { chooseExport() }
        btnLimit.setOnClickListener { editLimit() }
        btnMap.setOnLongClickListener {
            toggleFloating()
            true
        }
        btnToggle.setOnClickListener {
            if (Telemetry.running) SpeedService.stop(this) else startSession()
        }
        tvSource.setOnLongClickListener { showModeDialog(); true }
        tvSource.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
        }
        tvSat.setOnClickListener { showDiagDialog() }
        tvHint.setOnClickListener { showDiagDialog() }

        applyUnits()
        val lim = limitKmh()
        if (lim > 0) btnLimit.text = String.format(Locale.US, "%.0f", lim)
        ensurePermission()
        showLastCrashIfAny()
    }

    override fun onResume() {
        super.onResume()
        if (hasLocationPermission() && !autoStarted) {
            autoStarted = true
            startSession()
        }
        mapCtl.onResume()
        shownKmh = Telemetry.speedKmh
        lastTickMs = System.currentTimeMillis()
        ui.removeCallbacks(ticker)
        ui.post(ticker)
    }

    override fun onDestroy() {
        runCatching { floating.hide() }
        mapCtl.onDestroy()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapCtl.onSave(outState)
    }

    override fun onPause() {
        super.onPause()
        mapCtl.onPause()
        ui.removeCallbacks(ticker)
    }

    // ---------------- 权限 ----------------

    private fun hasLocationPermission(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun ensurePermission() {
        if (!hasLocationPermission()) {
            requestPermissions(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ),
                REQ_LOCATION
            )
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_LOCATION -> {
                val idx = permissions.indexOf(Manifest.permission.ACCESS_FINE_LOCATION)
                val granted = idx >= 0 && grantResults.getOrNull(idx) == PackageManager.PERMISSION_GRANTED
                if (granted) {
                    autoStarted = true
                    startSession()
                    ensurePermission()
                } else {
                    setSource("未授予定位权限 · 点此设置", R.color.danger)
                    tvHint.text = "没有定位权限就无法获取卫星速度，请在系统设置中允许「精确位置」"
                }
            }
            REQ_NOTIFY -> Unit // 通知被拒不影响测速，只是通知栏不显示读数
        }
    }

    private fun coarseOnly(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED &&
            !hasLocationPermission()

    private fun hasBackgroundLocation(): Boolean =
        Build.VERSION.SDK_INT < 29 ||
            checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun startSession() {
        if (coarseOnly()) {
            promptPreciseLocation()
            return
        }
        if (!hasLocationPermission()) {
            ensurePermission()
            return
        }
        SpeedService.start(this)
        maybePromptBackground()
    }

    /** 只给了「大致位置」时，卫星测速根本跑不起来，必须引导到精确位置 */
    private fun promptPreciseLocation() {
        AlertDialog.Builder(this)
            .setTitle("需要「精确位置」")
            .setMessage("当前只授予了大致位置，系统不会把卫星数据交给应用，测速无法工作。请在应用设置里把位置权限改成「精确」。")
            .setPositiveButton("去设置") { _, _ -> openAppPermissionSettings() }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** Android 10+ 后台定位无法用弹窗授予，只能在设置页选「始终允许」，这里做一次引导 */
    private fun maybePromptBackground() {
        if (Build.VERSION.SDK_INT < 29) return
        if (hasBackgroundLocation()) return
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_BG_ASKED, false)) return
        prefs.edit().putBoolean(KEY_BG_ASKED, true).apply()
        AlertDialog.Builder(this)
            .setTitle("后台继续测速")
            .setMessage("熄屏或切到后台时，Android 要求位置权限为「始终允许」才会继续给卫星数据。这个选项只能去设置里授予。")
            .setPositiveButton("去设置") { _, _ -> openAppPermissionSettings() }
            .setNegativeButton("以后再说", null)
            .show()
    }

    private fun openAppPermissionSettings() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        }
    }

    /** 诊断面板：把 LiveUpdateDiag 的分层自证和四项权限状态摊开，一个按钮直达系统设置 */
    private fun showDiagDialog() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        val report = LiveUpdateDiag.build(
            this,
            nm,
            SpeedService.CHANNEL_ID,
            SpeedService.NOTIF_ID,
            null
        )
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val tv = TextView(this).apply {
            text = report.text
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
            inputType = InputType.TYPE_NULL
            setPadding(pad, pad, pad, pad)
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        val builder = AlertDialog.Builder(this)
            .setTitle("实时动态诊断 · ${report.verdict}")
            .setView(scroll)
            .setPositiveButton("应用设置") { _, _ -> openAppPermissionSettings() }
            .setNegativeButton("关闭", null)
        if (Build.VERSION.SDK_INT >= 36) {
            builder.setNeutralButton("实时动态设置") { _, _ -> openSystemSettings() }
        }
        val dialog = builder.create()
        dialog.setOnShowListener { tv.requestFocus() }
        dialog.show()
    }

    // ---------------- 刷新 ----------------

    private fun refresh() {
        // 每次链路降级只提示一次，恢复卫星后自然消失
        if (Telemetry.fallbackSeq != lastFallbackSeq) {
            lastFallbackSeq = Telemetry.fallbackSeq
            if (Telemetry.fallbackReason.isNotEmpty()) {
                Toast.makeText(this, Telemetry.fallbackReason, Toast.LENGTH_LONG).show()
            }
        }

        val kmh = Telemetry.speedKmh
        // 轻微低通，抑制指针抖动（时间常数约 0.25 s）
        shownKmh += (kmh - shownKmh) * 0.35

        val disp = displaySpeed(shownKmh)
        autoRange(disp)
        gauge.value = disp
        trace.push(disp.toFloat())

        tvMax.text = fmt(displaySpeed(Telemetry.maxKmh))
        tvAvg.text = if (Telemetry.elapsedSec > 0.5) {
            fmt(displaySpeed(Telemetry.distanceM / Telemetry.elapsedSec * 3.6))
        } else "0"
        tvDist.text = fmtDistance(Telemetry.distanceM)
        tvTime.text = fmtDuration(Telemetry.elapsedSec)

        Telemetry.tripReport?.let { r ->
            if (r !== shownReport) {
                shownReport = r
                showTripReport(r)
            }
        }
        checkSpeedLimit(shownKmh)
        if (floating.isShowing()) {
            floating.update(shownKmh, useMph, Telemetry.sourceLabel)
        }

        val lvl = Telemetry.sourceLevel
        setSource(
            Telemetry.sourceLabel,
            when (lvl) {
                Telemetry.LVL_OK -> R.color.ok
                Telemetry.LVL_WARN -> R.color.warn
                Telemetry.LVL_FALLBACK -> R.color.danger
                else -> R.color.muted
            }
        )

        if (mapVisible) {
            mapCtl.update(Telemetry.lat, Telemetry.lon, Telemetry.hAcc, Telemetry.track)
        }

        val sv = Telemetry.speedSigmaMps
        val svText = if (sv.isFinite() && sv > 0.0) String.format(Locale.US, "%.2f", sv) else "--"
        val cn0Text = if (Telemetry.cn0 > 0f) " · CN0 ${Telemetry.cn0.toInt()}" else ""
        tvSat.text = "SAT ${Telemetry.satUsed}/${Telemetry.satTotal}$cn0Text · σ${svText}m/s"

        val running = Telemetry.running
        val text = if (running) "结束测速" else "开始测速"
        if (btnToggle.text != text || lastRunning != running) {
            btnToggle.text = text
            btnToggle.setBackgroundResource(if (running) R.drawable.btn_stop else R.drawable.btn_primary)
            btnToggle.setTextColor(if (running) getColor(R.color.danger) else 0xFFFFFFFF.toInt())
            lastRunning = running
        }

        val logName = Telemetry.logPath?.substringAfterLast('/')
        val gpsOn = gpsEnabled()
        tvHint.text = when {
            !hasLocationPermission() -> "未授予定位权限 · 点此去设置"
            !gpsOn -> "系统定位服务已关闭 · 点此开启"
            !Telemetry.running -> "已停止 · 点「开始测速」重新采集"
            Telemetry.fallbackReason.isNotEmpty() -> Telemetry.fallbackReason + " · 点此诊断"
            Telemetry.running && Telemetry.highSpeedProfile && Telemetry.cn0 in 0.1f..22f ->
                "高铁模式 · 卫星信号偏弱（CN0 ${Telemetry.cn0.toInt()}）· 靠窗放置更稳"
            Build.VERSION.SDK_INT >= 36 && !Telemetry.promoted -> "系统里关掉了实时动态 · 点此开启"
            Build.VERSION.SDK_INT >= 36 && Telemetry.isLiveUpdate ->
                "实时动态已上岛" + if (logName != null) " · 记录 $logName" else ""
            Build.VERSION.SDK_INT >= 36 -> "已请求实时动态 · 等待系统提升 · 点此诊断"
            else -> "多普勒测速 · 量程随速度自动切换（200/400/1200）· 点此诊断"
        }
    }

    private fun showLastCrashIfAny() {
        val text = CrashLog.peek(this) ?: return
        CrashLog.clear(this)
        val tv = TextView(this).apply {
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            textSize = 10f
            setPadding(24, 24, 24, 24)
            setText(text.take(6000))
        }
        AlertDialog.Builder(this)
            .setTitle("上次闪退了 · 日志")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("复制") { d, _ ->
                CrashLog.copy(this, text)
                Toast.makeText(this, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
                d.dismiss()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    // ---------------- 巡航报告 ----------------

    private fun showTripReport(r: TripReport) {
        AlertDialog.Builder(this)
            .setTitle("本次巡航报告")
            .setMessage(r.text().trimEnd())
            .setPositiveButton("分享记录") { _, _ -> shareFile(r.csvPath) }
            .setNeutralButton("导出 GPX") { _, _ -> exportGpx() }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 顶栏长按快速切模式，完整设置走齿轮 */
    private fun showModeDialog() {
        val modes = TravelMode.values()
        val labels = modes.map { "${it.label} · ${it.hint}" }.toTypedArray()
        val cur = modes.indexOf(AppSettings.mode(this)).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("出行模式")
            .setSingleChoiceItems(labels, cur) { d, which ->
                AppSettings.setMode(this, modes[which])
                d.dismiss()
                Toast.makeText(this, "已切换「${modes[which].label}」，重新开始测速后完全生效", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun limitKmh(): Double =
        getSharedPreferences("speed_prefs", MODE_PRIVATE).getFloat("limit_kmh", 0f).toDouble()

    private fun checkSpeedLimit(kmh: Double) {
        val limit = limitKmh()
        if (limit <= 0.0) {
            limitArrowed = true
            return
        }
        if (kmh > limit && limitArrowed) {
            limitArrowed = false
            runCatching {
                val vb = getSystemService(android.os.Vibrator::class.java)
                val pattern = longArrayOf(0, 300, 200, 300)
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    vb.vibrate(android.os.VibrationEffect.createWaveform(pattern, -1))
                } else {
                    @Suppress("DEPRECATION") vb.vibrate(pattern, -1)
                }
            }
            Toast.makeText(this, String.format(Locale.US, "超过限速 %.0f km/h", limit), Toast.LENGTH_SHORT).show()
        } else if (kmh < limit - 5.0) {
            limitArrowed = true
        }
    }

    private fun editLimit() {
        val cur = limitKmh()
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint = "0 表示关闭提醒"
            setText(if (cur > 0) String.format(Locale.US, "%.0f", cur) else "")
            setPadding(48, 24, 48, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("超速提醒")
            .setMessage("超过这个速度震动一次；回落到阈值以下 5 km/h 后重新生效。")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val v = (input.text.toString().toFloatOrNull() ?: 0f).coerceIn(0f, 2000f)
                getSharedPreferences("speed_prefs", MODE_PRIVATE)
                    .edit().putFloat("limit_kmh", v).apply()
                btnLimit.text = if (v > 0) String.format(Locale.US, "%.0f", v) else "限速"
                limitArrowed = true
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 导出 ----------------

    private fun chooseExport() {
        AlertDialog.Builder(this)
            .setTitle("导出")
            .setItems(arrayOf("分享 CSV 记录", "导出 GPX 轨迹")) { _, which ->
                if (which == 0) shareFile(Telemetry.logPath) else exportGpx()
            }
            .show()
    }

    private fun shareFile(path: String?) {
        val f = path?.let { java.io.File(it) }
        if (f == null || !f.exists() || f.length() == 0L) {
            Toast.makeText(this, "还没有可分享的数据，先开始测速", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = if (f.name.endsWith(".gpx")) "application/gpx+xml" else "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "多普勒速度计 · ${f.name}")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, "分享测速记录")) }
            .onFailure { Toast.makeText(this, "分享失败：" + it.message, Toast.LENGTH_LONG).show() }
    }

    private fun exportGpx() {
        val track = Telemetry.track
        if (track.size < 2) {
            Toast.makeText(this, "轨迹点太少，先跑一段", Toast.LENGTH_SHORT).show()
            return
        }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(java.util.Date())
        val dir = getExternalFilesDir("logs") ?: java.io.File(filesDir, "logs")
        dir.mkdirs()
        val f = java.io.File(dir, "track_$stamp.gpx")
        val iso = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<gpx version=\"1.1\" creator=\"DopplerSpeed\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        sb.append("  <trk><name>").append(stamp).append("</name><trkseg>\n")
        track.forEach { p ->
            sb.append("    <trkpt lat=\"").append(p.lat).append("\" lon=\"").append(p.lon).append("\">")
            sb.append("<time>").append(iso.format(java.util.Date(p.tMs))).append("</time></trkpt>\n")
        }
        sb.append("  </trkseg></trk>\n</gpx>\n")
        runCatching { f.writeText(sb.toString()) }
            .onSuccess { shareFile(f.absolutePath) }
            .onFailure { Toast.makeText(this, "写出 GPX 失败：" + it.message, Toast.LENGTH_LONG).show() }
    }

    // ---------------- 悬浮窗 ----------------

    private fun toggleFloating() {
        if (floating.isShowing()) {
            floating.hide()
            Toast.makeText(this, "已关闭悬浮速度条", Toast.LENGTH_SHORT).show()
            return
        }
        if (!floating.canShow()) {
            Toast.makeText(this, "需要「显示在其他应用上层」权限", Toast.LENGTH_LONG).show()
            runCatching {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:$packageName")
                    )
                )
            }
            return
        }
        if (floating.show()) Toast.makeText(this, "长按「地图」关闭悬浮条", Toast.LENGTH_SHORT).show()
    }

    /** 表盘与地图互斥，占同一块区域；轨迹条在地图模式下让位 */
    private fun toggleMap() {
        CrashLog.lastWhere = "map-toggle:" + !mapVisible
        mapVisible = !mapVisible
        map.visibility = if (mapVisible) View.VISIBLE else View.GONE
        gauge.visibility = if (mapVisible) View.GONE else View.VISIBLE
        trace.visibility = if (mapVisible) View.GONE else View.VISIBLE
        btnMap.setTextColor(getColor(if (mapVisible) R.color.accent else R.color.fg))
        if (mapVisible) {
            mapCtl.update(Telemetry.lat, Telemetry.lon, Telemetry.hAcc, Telemetry.track)
            mapCtl.recenter()
        }
    }

    /**
     * Android 15（targetSdk 35+）起强制 edge-to-edge，主题里的 statusBarColor 不再生效，
     * 必须自己把内容让开状态栏/导航栏/挖孔，否则顶部条状标签会被摄像头挖孔压住。
     */
    private fun applyEdgeToEdge() {
        if (Build.VERSION.SDK_INT < 35) return
        window.setDecorFitsSystemWindows(false)
        val root = findViewById<View>(R.id.root)
        val pl = root.paddingLeft
        val pt = root.paddingTop
        val pr = root.paddingRight
        val pb = root.paddingBottom
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            v.setPadding(pl + bars.left, pt + bars.top, pr + bars.right, pb + bars.bottom)
            insets
        }
        root.requestApplyInsets()
    }

    /** 实时动态提升设置页（只有 API 36 有这个 Action） */
    private fun openSystemSettings() {
        if (Build.VERSION.SDK_INT < 36) return
        val target = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
            .putExtra(Intent.EXTRA_PACKAGE_NAME, packageName)
        runCatching { startActivity(target) }.onFailure { openAppPermissionSettings() }
    }

    private fun gpsEnabled(): Boolean = runCatching {
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
    }.getOrDefault(true)

    // 巡航自动量程：跟车/绿皮 → 200，高铁级 → 400，飞机巡航 → 1200
    private var rangeIdx = 0
    private var rangeUpSince = 0L
    private var rangeDownSince = 0L
    private val rangesKmh = doubleArrayOf(200.0, 400.0, 1200.0)
    private val rangesMph = doubleArrayOf(125.0, 250.0, 750.0)

    private fun applyRange() {
        val r = (if (useMph) rangesMph else rangesKmh)[rangeIdx]
        gauge.maxScale = r
        trace.maxScale = r * 0.45
    }

    /** 超过 82% 持续 1.2 s 换大表；低于 28% 持续 8 s 换小表（避免刹车时来回跳） */
    private fun autoRange(disp: Double) {
        val ranges = if (useMph) rangesMph else rangesKmh
        val cur = ranges[rangeIdx]
        val now = android.os.SystemClock.uptimeMillis()
        if (disp > cur * 0.82 && rangeIdx < ranges.size - 1) {
            if (rangeUpSince == 0L) rangeUpSince = now
            if (now - rangeUpSince >= 1200) {
                rangeIdx++
                rangeUpSince = 0
                applyRange()
            }
        } else {
            rangeUpSince = 0
        }
        if (disp < cur * 0.28 && rangeIdx > 0) {
            if (rangeDownSince == 0L) rangeDownSince = now
            if (now - rangeDownSince >= 8000) {
                rangeIdx--
                rangeDownSince = 0
                applyRange()
            }
        } else {
            rangeDownSince = 0
        }
    }

    private fun applyUnits() {
        rangeIdx = 0
        rangeUpSince = 0
        rangeDownSince = 0
        gauge.unitLabel = if (useMph) "mph" else "km/h"
        applyRange()
        btnUnit.text = if (useMph) "mph" else "km/h"
        lastTickMs = System.currentTimeMillis()
    }

    private fun displaySpeed(kmh: Double): Double = if (useMph) kmh / 1.609344 else kmh

    private fun fmt(v: Double): String = String.format(Locale.US, "%.1f", v)

    private fun fmtDistance(m: Double): String =
        if (m < 1000.0) String.format(Locale.US, "%.0f m", m)
        else String.format(Locale.US, "%.2f km", m / 1000.0)

    private fun fmtDuration(sec: Double): String {
        val total = sec.toLong()
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    private fun setSource(text: String, colorRes: Int) {
        if (tvSource.text == text && tvSource.currentTextColor == getColor(colorRes)) return
        tvSource.text = text
        tvSource.setTextColor(getColor(colorRes))
    }

    companion object {
        private const val PREFS = "speed_prefs"
        private const val KEY_BG_ASKED = "bg_location_asked"
        private const val REQ_LOCATION = 1001
        private const val REQ_NOTIFY = 1002
        /** 只在本次进程首次进入时自动开始，用户手动结束后不再反复拉起 */
        private var autoStarted = false
    }
}
