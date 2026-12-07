package dev.doppler.speed

import android.content.Context
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 原始数据探针：每秒一行 JSONL，方便离线核对算法与外部数据源。
 * 字段刻意保持扁平，pandas / Excel 都能直接读。
 */
class ProbeLog(context: Context) {

    val file: File
    private var writer: BufferedWriter? = null

    init {
        val dir = context.getExternalFilesDir("logs") ?: context.filesDir
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        file = File(dir, "probe_$stamp.jsonl")
        runCatching {
            dir.mkdirs()
            writer = BufferedWriter(FileWriter(file, true))
            writer?.write(header())
            writer?.newLine()
        }
    }

    private fun header(): String =
        """{"#":"doppler probe v1","app":"3.8","time":"${iso(System.currentTimeMillis())}"}"""

    fun fix(
        fix: Fix,
        speedSigma: Double,
        source: String,
        mode: String,
        sats: Int,
        cn0: Float,
        extra: String = ""
    ) {
        val sb = StringBuilder(160)
        sb.append('{')
        kv(sb, "t", fix.timeMs)
        kv(sb, "iso", iso(fix.timeMs))
        kv(sb, "lat", fmt(fix.lat))
        kv(sb, "lon", fmt(fix.lon))
        kv(sb, "hacc", fmt(fix.accuracy))
        kv(sb, "speed", fmt(fix.speed))
        kv(sb, "kmh", fmt(fix.speed * 3.6))
        kv(sb, "sigma", fmt(sigmaOf(fix, speedSigma)))
        kv(sb, "course", if (fix.hasCourse) fmt(fix.courseDeg) else "null")
        kv(sb, "sats", sats)
        kv(sb, "cn0", fmt(cn0.toDouble()))
        kv(sb, "src", quote(source))
        kv(sb, "mode", quote(mode))
        if (extra.isNotEmpty()) sb.append(",\"x\":").append(quote(extra))
        sb.append('}')
        writeLine(sb.toString())
        flushSoft()
    }

    fun event(kind: String, mode: String, detail: String) {
        val sb = StringBuilder(120)
        sb.append('{')
        kv(sb, "t", System.currentTimeMillis())
        kv(sb, "iso", iso(System.currentTimeMillis()))
        kv(sb, "event", quote(kind))
        kv(sb, "mode", quote(mode))
        kv(sb, "detail", quote(detail))
        sb.append('}')
        writeLine(sb.toString())
    }

    private fun sigmaOf(fix: Fix, engineSigma: Double): Double =
        if (fix.sigma.isFinite() && fix.sigma > 0) fix.sigma else engineSigma

    private fun kv(sb: StringBuilder, k: String, v: Any) {
        if (sb.length > 1) sb.append(',')
        sb.append('"').append(k).append("\":").append(v)
    }

    private fun quote(s: String): String =
        '"' + s.replace("\\", "\\\\").replace("\"", "\\\"") + '"'

    private fun fmt(v: Double): String = String.format(Locale.US, "%.3f", v)

    private fun iso(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(Date(ms))

    private fun writeLine(line: String) {
        runCatching {
            writer?.write(line)
            writer?.newLine()
        }
    }

    private var lastFlush = 0L
    private fun flushSoft() {
        val now = System.currentTimeMillis()
        if (now - lastFlush < 2000) return
        lastFlush = now
        runCatching { writer?.flush() }
    }

    fun close() {
        runCatching { writer?.flush() }
        runCatching { writer?.close() }
        writer = null
    }
}
