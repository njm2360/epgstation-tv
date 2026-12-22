package com.njm2360.epgstationtv.recorded

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import com.njm2360.epgstationtv.ui.*

/** 四角に文字を入れたマーク。大きさは置く側で決める */
fun Context.mark(text: String, color: Int) = label(14f, Color.WHITE).apply {
    this.text = text
    gravity = Gravity.CENTER
    background = rounded(color, 2)
    setPadding(dp(4), dp(2), dp(4), dp(2))
}

/** 文字のマーク。文字を横に縮めて、決まった大きさの枠に入れる。[isSheets]はまとめ番組のマークで、重ねた紙の形にする */
fun Context.textMark(text: String, color: Int, isSheets: Boolean) = mark(text, color).apply {
    // 2行のマークも1行のマークと同じ高さにする
    if (text.lines().size > 1) {
        textSize = 11f
        linePitch(11)
    }
    val step = if (isSheets) dp(2) else 0
    if (isSheets) {
        textSize = 13f
        background = SheetsDrawable(color, step.toFloat())
    }
    // 左右の余白は文字を縮めて空ける。paddingにすると、文字幅の端数で最後の文字が折り返す
    setPadding(0, 0, 2 * step, 2 * step)
    fitTextWidth(dp(TEXT_MARK_WIDTH_DP) - dp(4) - 2 * step)
}

const val TEXT_MARK_WIDTH_DP = 40
const val MARK_HEIGHT_DP = 24

/** 3枚の紙を右下へ[step]ずつずらして重ねた形。手前の紙が左上 */
private class SheetsDrawable(color: Int, private val step: Float) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = 0xFFE8EAEC.toInt()
        style = Paint.Style.STROKE
        strokeWidth = step / 2
    }

    override fun draw(canvas: Canvas) {
        for (i in 2 downTo 0) {
            val sheet = RectF(bounds.left + i * step, bounds.top + i * step, bounds.right - (2 - i) * step, bounds.bottom - (2 - i) * step)
            canvas.drawRoundRect(sheet, step, step, fill)
            canvas.drawRoundRect(sheet, step, step, edge)
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(filter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** プロテクトの錠前のマーク */
class PadlockView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ICON_COLOR }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val u = w / 18
        paint.style = Paint.Style.FILL
        canvas.drawRoundRect(RectF(u, h * 0.45f, w - u, h - u), 2 * u, 2 * u, paint)
        // 掛け金は半円と、本体までの縦線
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.5f * u
        val shackle = RectF(4.5f * u, 2 * u, w - 4.5f * u, 11 * u)
        canvas.drawArc(shackle, 180f, 180f, false, paint)
        for (x in listOf(shackle.left, shackle.right)) canvas.drawLine(x, shackle.centerY(), x, h / 2, paint)
    }
}
