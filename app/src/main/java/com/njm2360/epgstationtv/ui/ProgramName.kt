package com.njm2360.epgstationtv.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ReplacementSpan
import kotlin.math.roundToInt

// EPGStationがARIBの囲み文字（番組名の外字）を置き換えた文字列。EPGStationのStrUtil.tsの表と同じ。isHalfWidth=trueで取得するので英字は半角
private val ARIB_SYMBOL = Regex("\\[(HV|SD|MV|SS|PPV|[PWSBN]|ほか|[手字双デ二多解天交映無料鍵前後再新初終生販声吹秘])\\]")

/** 番組名順に並べる時の番組名。先頭の[新]などで並びが分かれないように外す */
fun programNameForSort(name: String) = ARIB_SYMBOL.replace(name, "").trim()

/** 番組名の[字]などを、テレビの番組表と同じく枠で囲んだ文字で描く。文字列は変えない */
fun programName(name: String): CharSequence {
    val text = SpannableString(name)
    ARIB_SYMBOL.findAll(name).forEach { text.setSpan(SymbolSpan(it.groupValues[1]), it.range.first, it.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
    return text
}

/** 枠と中の文字は文字色で描く。寸法は文字の大きさに対する比 */
private class SymbolSpan(private val symbol: String) : ReplacementSpan() {
    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        // 行の高さは周りの文字と同じにする
        fm?.let { paint.getFontMetricsInt(it) }
        val shown = ellipsized(text, start, end) ?: return (boxWidth(paint) + 2 * GAP * paint.textSize).roundToInt()
        return paint.measureText(shown).roundToInt()
    }

    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        ellipsized(text, start, end)?.let {
            canvas.drawText(it, x, y.toFloat(), paint)
            return
        }
        val size = paint.textSize
        val style = paint.style
        val strokeWidth = paint.strokeWidth
        val align = paint.textAlign
        val left = x + GAP * size
        val width = boxWidth(paint)
        val center = y - CENTER * size
        paint.style = Paint.Style.STROKE
        // 線は文字の線より細くする
        paint.strokeWidth = maxOf(1f, size / 32)
        canvas.drawRect(left, center - BOX * size / 2, left + width, center + BOX * size / 2, paint)
        paint.style = style
        paint.strokeWidth = strokeWidth
        paint.textSize = INNER * size
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText(symbol, left + width / 2, center + CENTER * paint.textSize, paint)
        paint.textSize = size
        paint.textAlign = align
    }

    /** Layoutの末尾の省略は文字を「…」とU+FEFFに置き換え、ReplacementSpanは残す。置き換えられた場合に代わりに描く文字。nullは置き換えなし */
    private fun ellipsized(text: CharSequence, start: Int, end: Int) = when {
        text[start] == '[' && text[end - 1] == ']' -> null
        TextUtils.indexOf(text, '…', start, end) >= 0 -> "…"
        else -> ""
    }

    /** 1文字は正方形、2文字以上は横に伸ばす */
    private fun boxWidth(paint: Paint): Float {
        val size = paint.textSize
        paint.textSize = INNER * size
        val width = paint.measureText(symbol)
        paint.textSize = size
        return maxOf(width + PAD * size, BOX * size)
    }

    companion object {
        private const val BOX = 0.9f
        private const val INNER = 0.72f
        private const val PAD = 0.2f
        private const val GAP = 0.08f

        // 日本語の字面の中心は基準線から文字の大きさの0.38倍上
        private const val CENTER = 0.38f
    }
}
