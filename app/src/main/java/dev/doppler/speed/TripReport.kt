package dev.doppler.speed

/** 一次会话结束时的汇总：给「巡航报告」弹窗和 GPX 导出用 */
data class TripReport(
    val distM: Double,
    val sec: Double,
    val maxKmh: Double,
    val avgKmh: Double,
    /** 卫星参与定位的时间占比 0..1 */
    val gnssRatio: Double,
    /** 各速度区间累计秒数，顺序：静止/慢速/城郊/高速/超高速 */
    val bands: List<Pair<String, Double>>,
    val csvPath: String?
) {
    fun text(): String = buildString {
        append("里程 ").append(fmtDist(distM))
        append("　时长 ").append(fmtDur(sec)).append('\n')
        append("均速 ").append(String.format(java.util.Locale.US, "%.1f", avgKmh)).append(" km/h")
        append("　峰值 ").append(String.format(java.util.Locale.US, "%.1f", maxKmh)).append(" km/h\n")
        append("卫星覆盖率 ").append(String.format(java.util.Locale.US, "%.0f", gnssRatio * 100)).append("%\n\n")
        bands.forEach { (name, s) ->
            if (s >= 1.0) append("· ").append(name).append(' ').append(fmtDur(s)).append('\n')
        }
    }

    companion object {
        fun fmtDist(m: Double): String =
            if (m < 1000.0) String.format(java.util.Locale.US, "%.0f m", m)
            else String.format(java.util.Locale.US, "%.2f km", m / 1000.0)

        fun fmtDur(sec: Double): String {
            val s = sec.toLong()
            return if (s >= 3600) String.format(java.util.Locale.US, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
            else String.format(java.util.Locale.US, "%02d:%02d", s / 60, s % 60)
        }
    }
}
