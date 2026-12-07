package dev.doppler.speed

import android.content.Context

/** 出行模式：自动识别 / 汽车 / 普速火车 / 高铁 / 飞机 */
enum class TravelMode(val key: String, val label: String, val hint: String) {
    AUTO("auto", "自动识别", "按速度自动进出高速档（≥120 km/h）"),
    CAR("car", "汽车", "普通档：6 s 回归窗口、ZUPT 生效"),
    TRAIN("train", "普速火车", "10 s 窗口、关 ZUPT、判丢 8 s"),
    HSR("hsr", "高铁", "12 s 窗口 + 沿航向投影、判丢 10 s、禁网络定位速度"),
    FLIGHT("flight", "飞机", "弱信号保持速度、判丢 25 s、量程直上 1200");

    companion object {
        fun of(key: String?): TravelMode = values().firstOrNull { it.key == key } ?: AUTO
    }
}

/** 定位级别：允许使用的最好定位手段，向下一级自动回退 */
enum class LocLevel(val key: String, val label: String, val hint: String) {
    HIGH("high", "高精度", "卫星优先；丢星时用 WiFi+基站兜底，速度取多普勒/回归"),
    STANDARD("standard", "标准", "卫星 + 网络；精度差时用位移差分推粗略速度"),
    POWER("power", "省电", "关闭卫星接收，只用 WiFi/基站，靠位移差分推速度"),
    CELL("cell", "仅基站", "只用蜂窝基站，精度最差，速度按点间位移估算");

    companion object {
        fun of(key: String?): LocLevel = values().firstOrNull { it.key == key } ?: HIGH
    }
}

/** 模拟源：用来在没有实车的情况下验证算法 */
enum class SimProfile(val key: String, val label: String) {
    OFF("off", "关闭"),
    HSR("hsr", "高铁 350 km/h"),
    TRAIN("train", "普速 120 km/h"),
    FLIGHT("flight", "飞机 900 km/h"),
    TUNNEL("tunnel", "高铁 + 连续隧道");

    companion object {
        fun of(key: String?): SimProfile = values().firstOrNull { it.key == key } ?: OFF
    }
}

object AppSettings {
    const val PREFS = "speed_prefs"
    private const val K_MODE = "travel_mode"
    private const val K_PROBE = "probe_enabled"
    private const val K_SIM = "sim_profile"
    private const val K_MPH = "unit_mph"
    private const val K_LEVEL = "loc_level"

    fun mode(c: Context): TravelMode = TravelMode.of(prefs(c).getString(K_MODE, TravelMode.AUTO.key))
    fun setMode(c: Context, m: TravelMode) = prefs(c).edit().putString(K_MODE, m.key).apply()

    fun probeEnabled(c: Context): Boolean = prefs(c).getBoolean(K_PROBE, false)
    fun setProbe(c: Context, on: Boolean) = prefs(c).edit().putBoolean(K_PROBE, on).apply()

    fun sim(c: Context): SimProfile = SimProfile.of(prefs(c).getString(K_SIM, SimProfile.OFF.key))
    fun setSim(c: Context, p: SimProfile) = prefs(c).edit().putString(K_SIM, p.key).apply()

    fun level(c: Context): LocLevel = LocLevel.of(prefs(c).getString(K_LEVEL, LocLevel.HIGH.key))
    fun setLevel(c: Context, l: LocLevel) = prefs(c).edit().putString(K_LEVEL, l.key).apply()

    fun mph(c: Context): Boolean = prefs(c).getBoolean(K_MPH, false)
    fun setMph(c: Context, on: Boolean) = prefs(c).edit().putBoolean(K_MPH, on).apply()

    fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
