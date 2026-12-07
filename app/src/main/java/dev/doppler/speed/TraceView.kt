package dev.doppler.speed

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/** 最近 20 秒速度走势条（环形缓冲） */
class TraceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val capacity = 200
    private val buf = FloatArray(capacity)
    private var count = 0
    private var head = 0

    var maxScale = 90.0
        set(v) {
            field = if (v <= 0) 1.0 else v
            invalidate()
        }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = 0x1AFFFFFF
    }
    private val path = Path()

    fun push(v: Float) {
        buf[head] = v
        head = (head + 1) % capacity
        if (count < capacity) count++
        invalidate()
    }

    fun clear() {
        count = 0
        head = 0
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        linePaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), 0f,
            intArrayOf(0xFF3D7BFF.toInt(), 0xFF5AA0FF.toInt(), 0xFF8FB8FF.toInt()),
            floatArrayOf(0f, 0.7f, 1f),
            Shader.TileMode.CLAMP
        )
        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            Color.argb(60, 61, 123, 255),
            Color.argb(0, 61, 123, 255),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val h = height.toFloat()
        val w = width.toFloat()
        if (w <= 0f || h <= 0f) return

        // 网格
        for (i in 1..3) {
            val y = h * i / 4f
            canvas.drawLine(0f, y, w, y, gridPaint)
        }

        if (count < 2) return

        val step = w / (capacity - 1)
        val baseY = h - 2f
        path.reset()

        var idx = (head - count + capacity) % capacity
        for (i in 0 until count) {
            val v = buf[idx]
            idx = (idx + 1) % capacity
            val x = i * step
            val ratio = (v / maxScale).coerceIn(0.0, 1.0)
            val y = baseY - (ratio * (h - 4f)).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, linePaint)
    }
}
