package cn.sharinghub.headscale.tailscale_root.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import cn.sharinghub.headscale.tailscale_root.R

/**
 * 延迟折线图：每收到一次 ping 结果就追加一个数据点。
 */
class PingChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val points = mutableListOf<Float>()

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.brand_primary)
        style = Paint.Style.STROKE
        strokeWidth = 2f * resources.displayMetrics.density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.brand_primary)
        style = Paint.Style.FILL
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.app_outline)
        strokeWidth = resources.displayMetrics.density
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.app_on_surface_variant)
        textSize = 9f * resources.displayMetrics.scaledDensity
    }

    fun clear() {
        points.clear()
        invalidate()
    }

    fun addPoint(delayMs: Float) {
        points.add(delayMs)
        invalidate()
    }

    private fun dp(value: Float) = value * resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val padLeft = dp(30f)
        val padRight = dp(8f)
        val padTop = dp(10f)
        val padBottom = dp(14f)
        val left = padLeft
        val top = padTop
        val right = width - padRight
        val bottom = height - padBottom
        if (right <= left || bottom <= top) return

        val maxValue = ((points.maxOrNull() ?: 1f) * 1.15f).coerceAtLeast(1f)

        // 水平参考线：0 / 中值 / 最大值
        for (index in 0..2) {
            val y = bottom - (bottom - top) * index / 2f
            canvas.drawLine(left, y, right, y, gridPaint)
        }
        canvas.drawText("%.0f".format(maxValue), 0f, top + textPaint.textSize * 0.8f, textPaint)
        canvas.drawText("0", 0f, bottom, textPaint)

        if (points.isEmpty()) return

        // x 轴按 10 次测试预留槽位，逐点从左向右延伸
        val slotCount = maxOf(9, points.size - 1)
        val stepX = (right - left) / slotCount.toFloat()

        val path = Path()
        val positions = mutableListOf<Pair<Float, Float>>()
        points.forEachIndexed { index, value ->
            val x = left + stepX * index
            val y = bottom - (value / maxValue) * (bottom - top)
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            positions.add(x to y)
        }
        canvas.drawPath(path, linePaint)
        positions.forEach { (x, y) ->
            canvas.drawCircle(x, y, dp(3f), dotPaint)
        }
    }
}
