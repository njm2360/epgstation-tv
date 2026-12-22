package com.njm2360.epgstationtv.recorded

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import com.njm2360.epgstationtv.ui.*
import kotlin.math.abs

/** 再生状態のマーク。早送り・早戻しは[levels]個の三角形を重ねて並べ、段の位置を塗る */
class StateMarkView(context: Context, private val levels: Int) : View(context) {

    private var level = 0
    private var paused = false

    private val triangleW = context.dp(14).toFloat()
    private val triangleH = context.dp(16).toFloat()

    /** 隣の三角形との間隔。[triangleW]より短い分だけ重なる */
    private val pitch = context.dp(9).toFloat()
    private val triangle = Path().apply {
        lineTo(triangleW, triangleH / 2)
        lineTo(0f, triangleH)
        close()
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val outline = Paint(fill).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(1).toFloat()
    }

    /** 背面の三角形の線を、前面の三角形の内側と周囲で消す */
    private val knockout = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MARK_BLUE
        style = Paint.Style.FILL_AND_STROKE
        strokeWidth = context.dp(3).toFloat()
    }

    init {
        background = context.rounded(MARK_BLUE, 3)
    }

    /** [level]の正は早送り、負は早戻しの段。0は通常再生か一時停止 */
    fun show(level: Int, paused: Boolean) {
        if (level == this.level && paused == this.paused) return
        this.level = level
        this.paused = paused
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension((triangleW + pitch * (levels - 1)).toInt() + context.dp(20), context.dp(28))

    override fun onDraw(canvas: Canvas) {
        // 早戻しは早送りの左右を反転する
        if (level < 0) canvas.scale(-1f, 1f, width / 2f, 0f)
        canvas.translate(width / 2f, (height - triangleH) / 2)
        when {
            level != 0 -> {
                val active = abs(level) - 1
                canvas.translate(-(triangleW + pitch * (levels - 1)) / 2, 0f)
                // 塗る三角形に近いほど前面に重ねる
                (0 until levels).sortedByDescending { abs(it - active) }.forEach { i ->
                    canvas.save()
                    canvas.translate(pitch * i, 0f)
                    canvas.drawPath(triangle, knockout)
                    canvas.drawPath(triangle, if (i == active) fill else outline)
                    canvas.restore()
                }
            }
            paused -> {
                val bar = triangleW / 3
                canvas.drawRect(-bar * 1.5f, 0f, -bar / 2, triangleH, fill)
                canvas.drawRect(bar / 2, 0f, bar * 1.5f, triangleH, fill)
            }
            else -> {
                canvas.translate(-triangleW / 2, 0f)
                canvas.drawPath(triangle, fill)
            }
        }
    }
}
