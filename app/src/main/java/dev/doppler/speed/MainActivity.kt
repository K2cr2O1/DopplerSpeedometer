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
