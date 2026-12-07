package dev.doppler.speed

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * 实时动态诊断。
 *
 * 上岛失败在应用侧只有三种可能：不是 Android 16、硬条件没满足、系统（或 ROM）不肯提升。
 * 这三层里前两层能自证，第三层只能靠 FLAG_PROMOTED_ONGOING 读回。所以把每一项都摊开，
 * 再拿平台自己的 Notification#hasPromotableCharacteristics() 当裁判 —— 它返回 false 就说明
 * 是我们构造成的通知不合规，返回 true 却仍没提升，锅在系统/ROM。
 */
object LiveUpdateDiag {

    private const val PERM_PROMOTED = "android.permission.POST_PROMOTED_NOTIFICATIONS"

    data class Report(val verdict: String, val text: String)

    fun build(
        ctx: Context,
        nm: NotificationManager,
        channelId: String,
        notifId: Int,
        built: Notification?
    ): Report {
        val sdk = Build.VERSION.SDK_INT
        val target = ctx.applicationInfo.targetSdkVersion
        val pkg = ctx.packageName
        val version = runCatching { ctx.packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull() ?: "?"

        val postNotif = ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val fine = ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val background = if (sdk >= 29) {
            ctx.checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        } else null
        val promotedPerm = runCatching {
            ctx.checkSelfPermission(PERM_PROMOTED) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        val canPost = if (sdk >= 36) {
            runCatching { nm.canPostPromotedNotifications() }.getOrDefault(false)
        } else false

        val channelImportance = runCatching { nm.getNotificationChannel(channelId)?.importance }.getOrNull()
        val activeAll = runCatching { nm.getActiveNotifications() }.getOrNull()
        val activeOne = activeAll?.firstOrNull { it.id == notifId }
        val activeNotif = activeOne?.notification

        val promotable = if (sdk >= 36) {
            runCatching { built?.hasPromotableCharacteristics() == true }.getOrDefault(false)
        } else false

        val promotedFlag = if (sdk >= 36 && activeNotif != null) {
            (activeNotif.flags and Notification.FLAG_PROMOTED_ONGOING) != 0
        } else false

        val requestExtra = runCatching {
            built?.extras?.getBoolean("android.requestPromotedOngoing", false) == true
        }.getOrDefault(false)
        val chipText = if (sdk >= 36) runCatching { built?.shortCriticalText }.getOrNull() else null
        val ongoing = built != null && (built.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val title = built?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()

        val variants = if (sdk >= 36 && built != null) categoryVariants(ctx, built) else emptyList()

        val verdict = when {
            sdk < 36 -> "设备 API $sdk（Android ${Build.VERSION.RELEASE}），不是 Android 16"
            !postNotif -> "通知权限未授予"
            !promotedPerm -> "清单未声明 POST_PROMOTED_NOTIFICATIONS"
            !canPost -> "系统设置里关闭了本应用的实时动态"
            built == null -> "通知尚未构建"
            !promotable -> "通知不满足可提升特征"
            activeOne == null -> "通知没挂起（可能被清理或被前台服务回收）"
            !promotedFlag -> "条件满足但系统未提升（疑似 ROM 策略）"
            else -> "已上岛"
        }

        val text = buildString {
            appendLine("=== 环境 ===")
            appendLine("设备      : ${Build.MANUFACTURER}/${Build.MODEL}")
            appendLine("系统      : Android ${Build.VERSION.RELEASE}（API $sdk）")
            appendLine("应用      : $pkg v$version，targetSdk $target")
            appendLine()
            appendLine("=== 资格（系统侧）===")
            appendLine("API>=36            : ${sdk >= 36}${if (sdk < 36) "   ← 必需，先升级到 Android 16" else ""}")
            appendLine("POST_NOTIFICATIONS : $postNotif")
            appendLine("POST_PROMOTED_...  : $promotedPerm")
            appendLine("canPostPromoted    : $canPost")
            appendLine("hasPromotableChar  : $promotable")
            appendLine()
            appendLine("=== 权限（运行时）===")
            appendLine("精确位置 FINE       : $fine${if (!fine) "   ← 测速必需" else ""}")
            appendLine("大致位置 COARSE     : $coarse")
            appendLine("后台位置 BACKGROUND : ${background ?: "不适用(API<29)"}${if (background == false) "   ← 熄屏续测需「始终允许」" else ""}")
            appendLine("通知 POST_NOTIF     : $postNotif")
            appendLine()
            appendLine("=== 通知内容（应用侧）===")
            appendLine("渠道 importance    : ${channelImportance ?: "-"}${if (channelImportance == 0) "   ← 不能为 0(MIN)" else ""}")
            appendLine("ongoing            : $ongoing")
            appendLine("contentTitle       : $title")
            appendLine("shortCriticalText  : ${chipText ?: "(未设置)"}")
            appendLine("requestPromoted    : $requestExtra")
            appendLine()
            appendLine("=== 系统反馈 ===")
            appendLine("活动通知中存在本通知 : ${activeOne != null}")
            appendLine("FLAG_PROMOTED_ONGOING: $promotedFlag")
            appendLine("活跃通知总数        : ${activeAll?.size ?: -1}")
            if (variants.isNotEmpty()) {
                appendLine()
                appendLine("=== category 变体 ===")
                variants.forEach { (cat, ok) -> appendLine("${cat.padEnd(20)}: $ok") }
            }
            appendLine()
            append("结论: $verdict")
        }
        return Report(verdict, text)
    }

    /** 用系统自带的 recoverBuilder 复制同一份通知，只换 category，看是否影响可提升判定 */
    private fun categoryVariants(ctx: Context, built: Notification): List<Pair<String, Boolean>> {
        val pairs = listOf(
            "SERVICE(当前)" to Notification.CATEGORY_SERVICE,
            "PROGRESS" to Notification.CATEGORY_PROGRESS,
            "NAVIGATION" to Notification.CATEGORY_NAVIGATION,
            "WORKOUT" to Notification.CATEGORY_WORKOUT,
            "STOPWATCH" to Notification.CATEGORY_STOPWATCH
        )
        val out = ArrayList<Pair<String, Boolean>>()
        // recoverBuilder 在个别 ROM 上可能被裁掉，先探一次，不可用就整组跳过
        if (runCatching { Notification.Builder.recoverBuilder(ctx, built) }.getOrNull() == null) {
            return out
        }
        pairs.forEachIndexed { i, (label, cat) ->
            val ok = runCatching {
                val b = Notification.Builder.recoverBuilder(ctx, built)
                if (i > 0) b.setCategory(cat)
                b.build().hasPromotableCharacteristics()
            }.getOrDefault(false)
            out.add(label to ok)
        }
        return out
    }
}
