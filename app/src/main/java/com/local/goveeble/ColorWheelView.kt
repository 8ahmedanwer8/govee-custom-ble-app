package com.local.goveeble

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Lightweight, zero-dependency touch-draggable HSV Color Wheel.
 * Angle = Hue (0..360), distance from center = Saturation (0 = white, 1 = vivid color).
 */
class ColorWheelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val huePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val satPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val selectorOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
        color = Color.WHITE
    }
    private val selectorInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private var centerX = 0f
    private var centerY = 0f
    private var radius = 0f

    private var currentHue = 30f
    private var currentSat = 0.85f

    var onColorChanged: ((color: Int, isFinal: Boolean) -> Unit)? = null

    fun setColor(colorInt: Int) {
        val hsv = FloatArray(3)
        Color.colorToHSV(colorInt, hsv)
        currentHue = hsv[0]
        currentSat = hsv[1]
        invalidate()
    }

    fun getCurrentColor(): Int = Color.HSVToColor(floatArrayOf(currentHue, currentSat, 1f))

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        centerX = w / 2f
        centerY = h / 2f
        radius = (min(w, h) / 2f) - 18f
        if (radius <= 0f) return

        val hueColors = intArrayOf(
            Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN,
            Color.BLUE, Color.MAGENTA, Color.RED
        )
        huePaint.shader = SweepGradient(centerX, centerY, hueColors, null)
        satPaint.shader = RadialGradient(
            centerX, centerY, radius,
            Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (radius <= 0f) return

        canvas.drawCircle(centerX, centerY, radius, huePaint)
        canvas.drawCircle(centerX, centerY, radius, satPaint)

        // Draw thumb indicator
        val angleRad = Math.toRadians(currentHue.toDouble())
        val thumbDist = currentSat * radius
        val tx = centerX + (cos(angleRad) * thumbDist).toFloat()
        val ty = centerY + (sin(angleRad) * thumbDist).toFloat()

        selectorInnerPaint.color = getCurrentColor()
        canvas.drawCircle(tx, ty, 16f, selectorInnerPaint)
        canvas.drawCircle(tx, ty, 16f, selectorOuterPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                updateFromTouch(event.x, event.y, isFinal = false)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                updateFromTouch(event.x, event.y, isFinal = true)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateFromTouch(x: Float, y: Float, isFinal: Boolean) {
        if (radius <= 0f) return
        val dx = x - centerX
        val dy = y - centerY
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val angleDeg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
        currentHue = (angleDeg + 360f) % 360f
        currentSat = (dist / radius).coerceIn(0f, 1f)
        invalidate()
        onColorChanged?.invoke(getCurrentColor(), isFinal)
    }
}
