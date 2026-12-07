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
