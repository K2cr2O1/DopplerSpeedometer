package dev.doppler.speed

/**
 * 前台服务与界面之间唯一的共享状态。
 *
 * 采样、融合、里程统计全部在 [SpeedService] 里做，界面只读这里的快照，
 * 这样 Activity 前后台切换、旋转屏幕都不会打断计时和积分。
 */
object Telemetry {

    const val LVL_NONE = 0      // 无数据
    const val LVL_OK = 1        // 卫星定位良好
    const val LVL_WARN = 2      // 卫星弱信号 / 等待定位
    const val LVL_FALLBACK = 3  // 卫星丢失，本机传感器推算

    const val LINK_UNKNOWN = 0  // 还没判过
    const val LINK_OK = 1       // 卫星链路正常
    const val LINK_WEAK = 2     // 卫星可用但星数不足 / 精度一般
    const val LINK_LOST = 3     // 链路判定丢失，已切本机传感器

    @Volatile var running = false
    /** 融合速度，km/h */
    @Volatile var speedKmh = 0.0
    /** 融合速度的标准差 m/s（卡尔曼 P[0,0]） */
    @Volatile var speedSigmaMps = Double.NaN
    @Volatile var sourceLabel = "未启动"
    @Volatile var sourceLevel = LVL_NONE
    @Volatile var satUsed = 0
    @Volatile var satTotal = 0
    /** 水平定位精度 m */
    @Volatile var hAcc = Double.NaN
    /** 距上一次有效卫星速度的秒数 */
    @Volatile var gnssAgeSec = 999.0
    /** 卫星链路状态：UNKNOWN/OK/WEAK/LOST */
    @Volatile var linkState = LINK_UNKNOWN
    /** 切换到传感器推算时的原因（恢复卫星后清空） */
    @Volatile var fallbackReason = ""
    /** 每次切入传感器推算 +1，界面据此只弹一次提示 */
    @Volatile var fallbackSeq = 0
    /** 卫星是否连续多秒看不到（疑似室内/地下/隧道） */
    @Volatile var undergroundSuspected = false
    @Volatile var maxKmh = 0.0
    @Volatile var distanceM = 0.0
    @Volatile var elapsedSec = 0.0
    /** 当前位置（WGS84），给地图用 */
    @Volatile var lat = Double.NaN
    @Volatile var lon = Double.NaN
    /** 轨迹点快照（不可变副本，随 fix 更新） */
    @Volatile var track: List<TrackPoint> = emptyList()
    /** 本次会话的 CSV 路径 */
    @Volatile var logPath: String? = null
    /** Android 16 实时动态是否可提升（用户未在设置里关闭） */
    @Volatile var promoted = false
    /** 当前通知是否真的被系统提升为实时动态（读回 FLAG_PROMOTED_ONGOING） */
    @Volatile var isLiveUpdate = false
    /** 已用卫星的平均载噪比 dB-Hz */
    @Volatile var cn0 = 0f
    /** 当前速度是否来自粗略位移估计（基站/缓存） */
    @Volatile var coarse = false
    /** 是否进入高铁/高速档 */
    @Volatile var highSpeedProfile = false
    /** 是否正在用网络/基站定位兜位置 */
    @Volatile var altActive = false
    /** 网络定位的类型：WiFi / 基站 / 混合… */
    @Volatile var altType = ""
    /** 网络定位的水平精度 m */
    @Volatile var altAcc = Double.NaN
    /** 上岛失败的首个原因（一句话），界面直接显示 */
    @Volatile var diagVerdict = "尚未诊断"
    /** 上一次会话的巡航报告（结束测速时由服务写入，界面弹一次后清空） */
    @Volatile var tripReport: TripReport? = null
    /** 完整诊断报告（多行，等宽字体展示） */
    @Volatile var diagText = ""
}
