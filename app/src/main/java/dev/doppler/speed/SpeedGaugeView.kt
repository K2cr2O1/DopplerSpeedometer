package dev.doppler.speed

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** 270° 环形指针表盘，纯 Canvas 绘制 */
class SpeedGaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var maxScale = 200.0
        set(v) {
            field = v
            invalidate()
        }

    var value = 0.0
        set(v) {
            field = v
            invalidate()
        }

    var unitLabel = "km/h"
        set(v) {
            field = v
            invalidate()
        }

    private val startAngle = 135f
    private val sweepAngle = 270f

    private val arcRect = RectF()
    private var grad: Shader? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
        color = 0x1FFFFFFF
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x8A9AA6B4.toInt()
        textAlign = Paint.Align.CENTER
    }
    private val bigPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF3F7FB.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF798594.toInt()
        textAlign = Paint.Align.CENTER
    }
    private val needlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        alpha = 60
    }
    private val hubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val hubRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF2B323D.toInt()
    }
    private val needlePath = Path()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val pad = dp(10f)
        val size = min(w - 2 * pad, h - 2 * pad)
        val cx = w / 2f
        val cy = h / 2f
        arcRect.set(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f)

        val colors = intArrayOf(
            0xFF3D7BFF.toInt(),
            0xFF5AA0FF.toInt(),
            0xFFB0C4FF.toInt(),
            0xFFFFB74D.toInt(),
            0xFFFF6B6B.toInt()
        )
        val stops = floatArrayOf(0f, 0.22f, 0.52f, 0.68f, 0.80f)
        val g = SweepGradient(cx, cy, colors, stops)
        val m = Matrix()
        m.postRotate(startAngle, cx, cy)
        g.setLocalMatrix(m)
        grad = g
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (arcRect.width() <= 0f) return

        val cx = arcRect.centerX()
        val cy = arcRect.centerY()
        val r = arcRect.width() / 2f
        val frac = (value / maxScale).coerceIn(0.0, 1.0).toFloat()

        // 底盘刻度环
        trackPaint.strokeWidth = dp(6f)
        canvas.drawArc(arcRect, startAngle, sweepAngle, false, trackPaint)

        // 速度弧：外发光 + 主体
        if (frac > 0.004f) {
            arcPaint.shader = grad
            arcPaint.strokeWidth = dp(16f)
            arcPaint.alpha = 30
            canvas.drawArc(arcRect, startAngle, sweepAngle * frac, false, arcPaint)
            arcPaint.alpha = 255
            arcPaint.strokeWidth = dp(9f)
            canvas.drawArc(arcRect, startAngle, sweepAngle * frac, false, arcPaint)
            arcPaint.shader = null
        }

        // 刻度与数字
        val tickOuter = r - dp(17f)
        for (i in 0..40) {
            val angle = startAngle + sweepAngle * (i / 40f)
            val rad = Math.toRadians(angle.toDouble())
            val major = i % 4 == 0
            val len = if (major) dp(13f) else dp(6f)
            val inner = tickOuter - len

            tickPaint.color = if (major) 0x66FFFFFF else 0x2EFFFFFF
            tickPaint.strokeWidth = if (major) dp(2f) else dp(1.2f)
            canvas.drawLine(
                cx + cos(rad).toFloat() * tickOuter,
                cy + sin(rad).toFloat() * tickOuter,
                cx + cos(rad).toFloat() * inner,
                cy + sin(rad).toFloat() * inner,
                tickPaint
            )

            if (major) {
                labelPaint.textSize = dp(12f)
                val labelR = inner - dp(14f)
                canvas.drawText(
                    (i / 40f * maxScale).toInt().toString(),
                    cx + cos(rad).toFloat() * labelR,
                    cy + sin(rad).toFloat() * labelR + dp(4f),
                    labelPaint
                )
            }
        }

        // 指针
        val needleAngle = startAngle + sweepAngle * frac
        val nrad = Math.toRadians(needleAngle.toDouble())
        val nx = cos(nrad).toFloat()
        val ny = sin(nrad).toFloat()
        val needleLen = r - dp(32f)
        val halfBase = dp(6.5f)
        val px = -ny
        val py = nx

        glowPaint.color = colorFor(frac)
        glowPaint.strokeWidth = dp(9f)
        canvas.drawLine(cx, cy, cx + nx * needleLen, cy + ny * needleLen, glowPaint)

        needlePath.reset()
        needlePath.moveTo(cx + px * halfBase, cy + py * halfBase)
        needlePath.lineTo(cx + nx * needleLen, cy + ny * needleLen)
        needlePath.lineTo(cx - px * halfBase, cy - py * halfBase)
        needlePath.close()
        needlePaint.color = colorFor(frac)
        canvas.drawPath(needlePath, needlePaint)

        // 中心轴
        hubPaint.color = 0x33FFFFFF
        canvas.drawCircle(cx, cy, dp(15f), hubPaint)
        hubRingPaint.strokeWidth = dp(1.2f)
        hubRingPaint.color = 0x66FFFFFF
        canvas.drawCircle(cx, cy, dp(15f), hubRingPaint)
        hubPaint.color = colorFor(frac)
        canvas.drawCircle(cx, cy, dp(4f), hubPaint)

        // 数字读数
        bigPaint.textSize = dp(52f)
        val reading = if (value < 0.5) "0" else String.format("%.0f", value)
        canvas.drawText(reading, cx, cy + dp(13f), bigPaint)

        unitPaint.textSize = dp(13f)
        canvas.drawText(unitLabel, cx, cy + dp(42f), unitPaint)
    }

    private fun colorFor(t: Float): Int {
        val cyan = 0xFF3D7BFF.toInt()
        val amber = 0xFFB0C4FF.toInt()
        val orange = 0xFFFFB74D.toInt()
        val red = 0xFFFF6B6B.toInt()
        return when {
            t < 0.45f -> blend(cyan, amber, t / 0.45f)
            t < 0.68f -> blend(amber, orange, (t - 0.45f) / 0.23f)
            else -> blend(orange, red, ((t - 0.68f) / 0.32f).coerceAtMost(1f))
        }
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        val ar = Color.red(a); val ag = Color.green(a); val ab = Color.blue(a)
        val br = Color.red(b); val bg = Color.green(b); val bb = Color.blue(b)
        return Color.rgb(
            (ar + (br - ar) * k).toInt(),
            (ag + (bg - ag) * k).toInt(),
            (ab + (bb - ab) * k).toInt()
        )
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
