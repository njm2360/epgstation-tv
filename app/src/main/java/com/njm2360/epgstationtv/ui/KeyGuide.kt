package com.njm2360.epgstationtv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout

/** [OK_HOLD]は決定キーの長押し */
enum class Key { OK, OK_HOLD, BACK, MENU, PLAY_PAUSE, REWIND, FAST_FORWARD, UP_DOWN, LEFT_RIGHT }

typealias KeyEntries = List<Pair<Key, String>>

// 表示中の画面のキーガイド。最後が最も手前の画面
private val shownGuides = mutableListOf<KeyGuide>()

/** 同じActivityの最も手前の画面のキーガイド */
fun Context.shownKeyGuide() = shownGuides.lastOrNull { it.context === this }

fun Context.keyGuide(vararg entries: Pair<Key, String>) = KeyGuide(this, entries.toList())

/** 2段。画面で使えるキーだけを並べる。[keys]は画面のキー */
class KeyGuide(context: Context, keys: KeyEntries) : LinearLayout(context) {
    var keys = keys
        set(value) {
            field = value
            showKeys()
        }

    /** ポップアップの表示中に[keys]の代わりに出すキー */
    var popupKeys: KeyEntries? = null
        set(value) {
            field = value
            showKeys()
        }

    init {
        orientation = VERTICAL
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFF62666B.toInt(), BAND_COLOR))
        setPadding(context.dp(40), context.dp(5), context.dp(40), context.dp(7))
        showKeys()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        shownGuides += this
    }

    override fun onDetachedFromWindow() {
        shownGuides -= this
        super.onDetachedFromWindow()
    }

    private fun showKeys() {
        removeAllViews()
        val keys = popupKeys ?: keys
        keys.chunked((keys.size + 1) / 2).forEach { row ->
            addView(
                LinearLayout(context).apply {
                    row.forEach { (key, text) ->
                        addView(
                            LinearLayout(context).apply {
                                gravity = Gravity.CENTER_VERTICAL
                                // 長押しの図柄は枠からはみ出す
                                clipChildren = false
                                addView(KeyIcon(context, key), LinearLayout.LayoutParams(context.dp(24), context.dp(18)))
                                addView(context.label(16f, Color.WHITE).apply { this.text = text }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = context.dp(6) })
                            },
                            LinearLayout.LayoutParams(context.dp(220), context.dp(22))
                        )
                    }
                }
            )
        }
    }
}

/** Fire TVリモコンのキーの図柄 */
private class KeyIcon(context: Context, private val key: Key) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val u = h / 10
        val hold = key == Key.OK_HOLD
        val cx = width / 2f
        // 右下に重ねる「長押し」の文字で円が隠れないように、円を上に寄せる
        val cy = if (hold) h / 2 - u else h / 2
        val round = key == Key.OK || hold || key == Key.BACK || key == Key.MENU || key == Key.UP_DOWN || key == Key.LEFT_RIGHT
        paint.style = Paint.Style.FILL
        paint.color = if (round) 0xFFE4E6E8.toInt() else MARK_BLUE
        if (round) canvas.drawCircle(cx, cy, h / 2, paint) else canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), h), h / 6, h / 6, paint)
        paint.color = if (round) ICON_COLOR else Color.WHITE
        path.reset()
        when (key) {
            Key.OK, Key.OK_HOLD -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = u
                canvas.drawCircle(cx, cy, 3 * u, paint)
                if (hold) drawHoldLabel(canvas, cx + 3 * u, h, u)
            }

            Key.BACK -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = u
                path.moveTo(cx - u, cy - 2.5f * u)
                path.lineTo(cx + u, cy - 2.5f * u)
                path.arcTo(RectF(cx - 1.5f * u, cy - 2.5f * u, cx + 3.5f * u, cy + 2.5f * u), -90f, 180f)
                path.lineTo(cx - 2 * u, cy + 2.5f * u)
                canvas.drawPath(path, paint)
                paint.style = Paint.Style.FILL
                path.reset()
                triangle(cx - u, cy - 2.5f * u, -2.5f * u, 2 * u)
                canvas.drawPath(path, paint)
            }

            Key.MENU -> for (dy in listOf(-2.5f, 0f, 2.5f)) canvas.drawRect(cx - 3 * u, cy + (dy - 0.5f) * u, cx + 3 * u, cy + (dy + 0.5f) * u, paint)

            Key.UP_DOWN -> {
                triangle(cx, cy - u, -3 * u, 3 * u, vertical = true)
                triangle(cx, cy + u, 3 * u, 3 * u, vertical = true)
                canvas.drawPath(path, paint)
            }

            Key.LEFT_RIGHT -> {
                triangle(cx - u, cy, -3 * u, 3 * u)
                triangle(cx + u, cy, 3 * u, 3 * u)
                canvas.drawPath(path, paint)
            }

            Key.PLAY_PAUSE -> {
                triangle(cx - 4 * u, cy, 3 * u, 3 * u)
                canvas.drawPath(path, paint)
                canvas.drawRect(cx + 0.5f * u, cy - 3 * u, cx + 1.7f * u, cy + 3 * u, paint)
                canvas.drawRect(cx + 2.8f * u, cy - 3 * u, cx + 4f * u, cy + 3 * u, paint)
            }

            Key.REWIND -> {
                // 2つの三角形を1つのPathで描くと、実機では左の三角形の内側が塗られない。三角形ごとに描く
                triangle(cx, cy, -3.5f * u, 3 * u)
                canvas.drawPath(path, paint)
                path.reset()
                triangle(cx + 3.5f * u, cy, -3.5f * u, 3 * u)
                canvas.drawPath(path, paint)
            }

            Key.FAST_FORWARD -> {
                triangle(cx - 3.5f * u, cy, 3.5f * u, 3 * u)
                triangle(cx, cy, 3.5f * u, 3 * u)
                canvas.drawPath(path, paint)
            }
        }
    }

    /** 円の右下に重ねる「長押し」の文字。円の上でも読めるように縁取る */
    private fun drawHoldLabel(canvas: Canvas, cx: Float, baseline: Float, u: Float) {
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = 4.4f * u
        paint.textScaleX = 0.9f
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.4f * u
        paint.strokeJoin = Paint.Join.ROUND
        paint.color = ICON_COLOR
        canvas.drawText("長押し", cx, baseline, paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawText("長押し", cx, baseline, paint)
    }

    /** 底辺の中点が([x], [y])、頂点が[length]先の三角形をpathに足す */
    private fun triangle(x: Float, y: Float, length: Float, half: Float, vertical: Boolean = false) {
        if (vertical) {
            path.moveTo(x - half, y)
            path.lineTo(x + half, y)
            path.lineTo(x, y + length)
        } else {
            path.moveTo(x, y - half)
            path.lineTo(x, y + half)
            path.lineTo(x + length, y)
        }
        path.close()
    }
}
