package dev.doppler.speed

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import java.util.Locale

/**
 * 悬浮速度条：导航或看视频时也能瞄一眼当前速度。
 * 需要「显示在其他应用上层」权限，未授权时返回 false，由界面引导去开。
 */
class FloatingSpeed(private val ctx: Context) {

    private var view: TextView? = null
    private var wm: WindowManager? = null

    fun canShow(): Boolean =
        Build.VERSION.SDK_INT >= 23 && Settings.canDrawOverlays(ctx)

    fun show(): Boolean {
        if (view != null) return true
        if (!canShow()) return false
        val w = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val tv = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(18, 10, 18, 10)
            background = GradientDrawable().apply {
                cornerRadius = 40f
                setColor(0xE61B2029.toInt())
                setStroke(2, 0xFF272F3B.toInt())
            }
            text = "0.0"
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 200
        }
        return runCatching {
            w.addView(tv, lp)
            wm = w
            view = tv
            true
        }.getOrDefault(false)
    }

    fun update(kmh: Double, mph: Boolean, label: String) {
        val v = view ?: return
        val value = if (mph) kmh / 1.609344 else kmh
        v.text = String.format(Locale.US, "%.1f %s\n%s", value, if (mph) "mph" else "km/h", label)
    }

    fun hide() {
        val v = view ?: return
        runCatching { wm?.removeView(v) }
        view = null
        wm = null
    }

    fun isShowing(): Boolean = view != null
}
