package dev.doppler.speed

import android.content.Context
import android.os.SystemClock
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 会话日志。10 Hz 一行，落在
 *   /sdcard/Android/data/dev.doppler.speed/files/logs/speed_<时间戳>.csv
 * 不需要存储权限（属于应用专属外部目录），取回方式：
 *   adb pull /sdcard/Android/data/dev.doppler.speed/files/logs
 */
class CsvLog(private val context: Context) {

    var file: File? = null
        private set

    private var writer: BufferedWriter? = null
    private var lastFlushMs = 0L

    fun start() {
        stop()
        val dir = context.getExternalFilesDir("logs") ?: File(context.filesDir, "logs")
        if (!dir.exists()) dir.mkdirs()
        runCatching {
            val f = File(dir, "speed_" + STAMP.format(Date()) + ".csv")
            val w = BufferedWriter(FileWriter(f, true))
            w.write("t_iso,elapsed_s,speed_mps,speed_kmh,source,sat_used,h_acc_m\n")
            w.flush()
            file = f
            writer = w
            lastFlushMs = SystemClock.elapsedRealtime()
        }
    }

    fun write(elapsedSec: Double, speedMps: Double, source: String, satUsed: Int, hAcc: Double) {
        val w = writer ?: return
        val line = String.format(
            Locale.US,
            "%s,%.1f,%.3f,%.2f,%s,%d,%s\n",
            STAMP.format(Date()),
            elapsedSec,
            speedMps,
            speedMps * 3.6,
            source,
            satUsed,
            if (hAcc.isNaN()) "" else String.format(Locale.US, "%.2f", hAcc)
        )
        runCatching {
            w.write(line)
            val now = SystemClock.elapsedRealtime()
            if (now - lastFlushMs > 2000) {
                w.flush()
                lastFlushMs = now
            }
        }
    }

    fun stop() {
        runCatching {
            writer?.flush()
            writer?.close()
        }
        writer = null
    }

    companion object {
        private val STAMP = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    }
}
