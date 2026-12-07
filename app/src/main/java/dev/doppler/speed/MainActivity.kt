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
