package dev.doppler.speed

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 闪退取证：把未捕获异常写到 filesDir/last_crash.txt，下次启动时弹窗可复制。
 * 纯本地、不上报，用户愿意的话把文本发出来就能定位。
 */
object CrashLog {

    private const val FILE = "last_crash.txt"

    @Volatile private var installed = false

    fun install(ctx: Context) {
        if (installed) return
        installed = true
        val app = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { write(app, t, e) }
            prev?.uncaughtException(t, e)
                ?: run { android.os.Process.killProcess(android.os.Process.myPid()) }
        }
    }

    private fun write(ctx: Context, t: Thread, e: Throwable) {
        val sw = StringWriter()
        PrintWriter(sw).use { e.printStackTrace(it) }
        val head = buildString {
            append("time: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())).append('\n')
            append("thread: ").append(t.name).append('\n')
            append("device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" · Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("version: ").append(BuildConfig.VERSION_NAME).append('\n')
            append("where: ").append(lastWhere).append("\n\n")
        }
        File(ctx.filesDir, FILE).writeText(head + sw.toString())
    }

    /** 记录最后一次关键动作，方便判断是点地图还是切前后台 */
    @Volatile
    var lastWhere: String = "app-start"

    /** 主动记录一次可恢复异常（不杀进程），供下次启动弹窗或当场展示 */
    fun record(ctx: Context, where: String, e: Throwable) {
        lastWhere = where
        runCatching { write(ctx.applicationContext, Thread.currentThread(), e) }
    }

    fun peek(ctx: Context): String? {
        val f = File(ctx.filesDir, FILE)
        if (!f.exists()) return null
        return runCatching { f.readText() }.getOrNull()
    }

    fun clear(ctx: Context) {
        runCatching { File(ctx.filesDir, FILE).delete() }
    }

    fun copy(ctx: Context, text: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("crash", text))
    }
}
