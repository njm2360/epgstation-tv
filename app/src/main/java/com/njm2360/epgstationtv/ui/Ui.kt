package com.njm2360.epgstationtv.ui

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import android.widget.Toast
import com.njm2360.epgstationtv.R

const val TEXT_COLOR = 0xFF000000.toInt()
const val CURSOR_COLOR = 0xFFF5C342.toInt()
const val ROW_COLOR = 0xFFEDEEEF.toInt()
const val ROW_LINE_COLOR = 0xFF9CA1A6.toInt()
const val BAND_COLOR = 0xFF4E5257.toInt()
const val MARK_BLUE = 0xFF2C64B4.toInt()
const val MARK_RED = 0xFFD2382C.toInt()
const val MARK_GREEN = 0xFF2E8B45.toInt()
const val MARK_GREY = 0xFF7B8085.toInt()

/** キーと錠前の図柄 */
const val ICON_COLOR = 0xFF33373B.toInt()

/** 映像に重ねる時計と次の番組名の文字 */
const val OVERLAY_TEXT_COLOR = 0xFFE6E6E6.toInt()

// アニメーションの長さ（ms）。res/values/integers.xmlと同じ値にする。キー入力と状態はすぐ変え、描画だけを動かす
/** カーソルの移動と表示内容の入れ替え */
const val MOVE_MS = 120L

/** 画面・ポップアップ・枠を出す */
const val OPEN_MS = 180L

/** 画面・枠を消す */
const val CLOSE_MS = 150L

/** ポップアップとまとめ番組の枠を出す時の大きさ。res/anim/popup_enter.xmlと同じ値にする */
const val POPUP_SCALE_FROM = 0.96f

/** 出るものは減速、消えるものは加速 */
val ENTER_INTERPOLATOR = DecelerateInterpolator()
val LEAVE_INTERPOLATOR = AccelerateInterpolator()

fun Context.toast(text: CharSequence) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

fun Context.dp(value: Int) = (value * resources.displayMetrics.density).toInt()

/** [open]が目標の表示状態。非表示はアニメーションの終了時にGONEにする。途中で逆を呼んだ場合は描いている位置から戻す */
fun View.setOpen(open: Boolean, scaleFrom: Float = 1f, slideFrom: Float = 0f, closeMs: Long = CLOSE_MS) {
    if (open == isOpen) return
    setTag(R.id.open, open)
    animate().cancel()
    if (open) {
        if (visibility != View.VISIBLE) {
            alpha = 0f
            scaleX = scaleFrom
            scaleY = scaleFrom
            translationY = slideFrom
            visibility = View.VISIBLE
        }
        animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(OPEN_MS).setInterpolator(ENTER_INTERPOLATOR)
    } else {
        animate().alpha(0f).scaleX(scaleFrom).scaleY(scaleFrom).translationY(slideFrom).setDuration(closeMs).setInterpolator(LEAVE_INTERPOLATOR)
            // 消している途中に出した場合も終了時の処理が残ることがあるので、目標を確かめる
            .withEndAction { if (!isOpen) visibility = View.GONE }
    }
}

/** setOpenの目標。アニメーション中もvisibilityでなくこちらで判断する */
val View.isOpen get() = getTag(R.id.open) as Boolean? ?: (visibility == View.VISIBLE)

/** ページ・タブの切り替え。透明度を下げてから戻す */
fun View.fadeSwap() {
    animate().cancel()
    alpha = minOf(alpha, 0.3f)
    animate().alpha(1f).setDuration(MOVE_MS).setInterpolator(ENTER_INTERPOLATOR)
}

/**
 * 一覧の画面上の行ごとのカーソルの度合い（0～1）を動かし、[draw]に全行分を渡す。行の項目が替わった場合（ページ・タブの切り替え）は動かさない。
 * 全行を1つのアニメーションで同じ割合だけ動かすので、度合いの合計は途中で別のキーが来ても常に1になる
 */
class RowFocus(size: Int, private val draw: (FloatArray) -> Unit) {
    private val degrees = FloatArray(size)
    private val from = FloatArray(size)
    private val targets = FloatArray(size)
    private var keys: List<Any?>? = null
    private var animator: ValueAnimator? = null
    private val start = Choreographer.FrameCallback { animator?.start() }
    private val startNext = Choreographer.FrameCallback { Choreographer.getInstance().postFrameCallback(start) }

    /**
     * [cursor]はカーソルの行の画面上の位置。[keys]は画面上の行ごとの項目。
     * [animate]がfalseの場合は動かさずに置く。キーのリピートの間隔はMOVE_MSより短い。リピートで動かすとアニメーションが毎回途中で打ち切られるので、リピートでは動かさない
     */
    fun set(cursor: Int, keys: List<Any?>, animate: Boolean) {
        val sameKeys = keys == this.keys
        if (sameKeys && targets.indices.all { targets[it] == if (it == cursor) 1f else 0f }) return
        val animate = animate && sameKeys
        this.keys = keys
        animator?.cancel()
        Choreographer.getInstance().removeFrameCallback(startNext)
        Choreographer.getInstance().removeFrameCallback(start)
        for (i in targets.indices) targets[i] = if (i == cursor) 1f else 0f
        if (!animate) {
            targets.copyInto(degrees)
            draw(degrees)
            return
        }
        degrees.copyInto(from)
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = MOVE_MS
            interpolator = ENTER_INTERPOLATOR
            addUpdateListener {
                val f = it.animatedValue as Float
                for (i in degrees.indices) degrees[i] = if (f == 1f) targets[i] else from[i] + (targets[i] - from[i]) * f
                draw(degrees)
            }
        }
        // キーを受けたフレームは行の作り直しで実機では100ms近くかかる。動く時間をそのフレームから数えると動きの大半が描かれないので、次のフレームから数える
        Choreographer.getInstance().postFrameCallback(startNext)
    }
}

/**
 * 長押しで繰り返すのは十字キーと早送り・早戻しだけにし、[KEY_REPEAT_MS]ごとに間引いてカーソル・タブ・ページの送りを遅くする。
 * 決定・メニューなどのリピートは捨てる。捨てない場合は、押した画面の次に開いた画面やポップアップでも決定が続く
 */
class KeyRepeatThrottle {
    private var acceptedAt = 0L

    fun accept(event: KeyEvent): Boolean {
        if (event.repeatCount > 0 && (event.keyCode !in REPEATABLE || event.eventTime - acceptedAt < KEY_REPEAT_MS)) return false
        acceptedAt = event.eventTime
        return true
    }

    private companion object {
        const val KEY_REPEAT_MS = 150
        val REPEATABLE = setOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
        )
    }
}

/** 操作音を鳴らす。Androidが自動で鳴らすのは、標準のフォーカス移動とsetOnClickListenerの決定だけなので、それ以外でキーを処理した場合に呼ぶ */
fun View.playKeySound(keyCode: Int) = playSoundEffect(when (keyCode) {
    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MEDIA_REWIND -> SoundEffectConstants.NAVIGATION_UP
    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> SoundEffectConstants.NAVIGATION_DOWN
    KeyEvent.KEYCODE_DPAD_LEFT -> SoundEffectConstants.NAVIGATION_LEFT
    KeyEvent.KEYCODE_DPAD_RIGHT -> SoundEffectConstants.NAVIGATION_RIGHT
    else -> SoundEffectConstants.CLICK
})

fun Activity.playKeySound(keyCode: Int) = window.decorView.playKeySound(keyCode)

/** [dy]だけスクロールする。端で動かない場合は操作音を鳴らさない */
fun ScrollView.scrollByKey(keyCode: Int, dy: Int) {
    if (canScrollVertically(dy)) playKeySound(keyCode)
    smoothScrollBy(0, dy)
}

/** 上下キーでのスクロールとフォーカス移動で操作音を鳴らす。標準のScrollViewは、内容が高さに収まらない場合にフォーカスを自分で動かすので音が鳴らない */
class SoundScrollView(context: Context) : ScrollView(context) {
    override fun arrowScroll(direction: Int) = super.arrowScroll(direction).also { moved ->
        if (moved) playSoundEffect(SoundEffectConstants.getContantForFocusDirection(direction))
    }
}

/** [t]は0～1 */
fun blendColor(from: Int, to: Int, t: Float) = ArgbEvaluator().evaluate(t, from, to) as Int

fun Context.label(sizeSp: Float, color: Int = TEXT_COLOR) = TextView(this).apply {
    textSize = sizeSp
    setTextColor(color)
    includeFontPadding = false
}

/** 行の送りを[pitchDp]にする。日本語のフォールバックフォントの行高で送りが広がるので、フォールバックの行高を使わない */
fun TextView.linePitch(pitchDp: Int) {
    isFallbackLineSpacing = false
    lineHeight = context.dp(pitchDp)
}

/** 文字を横に縮めて、幅[widthPx]に収める */
fun TextView.fitTextWidth(widthPx: Int) {
    textScaleX = 1f
    textScaleX = minOf(1f, widthPx / text.lines().maxOf { paint.measureText(it) }.coerceAtLeast(1f))
}

fun Context.rounded(color: Int, radiusDp: Int, strokeColor: Int? = null) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radiusDp).toFloat()
    strokeColor?.let { setStroke(dp(1), it) }
}

/** 上端に見出し、下端にキーガイドを置き、[content]を間に広げる */
fun Context.screen(header: View, content: View, keyGuide: View) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    // res/drawable/window_background.xmlと同じ色にする
    background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFFF4F5F6.toInt(), 0xFFC9CDD1.toInt()))
    addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(dp(32), dp(14), dp(32), dp(6)) })
    addView(content, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { setMargins(dp(32), 0, dp(32), dp(6)) })
    addView(keyGuide, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
}

/** 上端の画面名・HDD残量・時計の文字 */
const val HEADER_TEXT_SP = 16f

fun Context.screenTitle(text: CharSequence = "") = label(HEADER_TEXT_SP).apply {
    this.text = text
    maxLines = 1
    ellipsize = TextUtils.TruncateAt.END
}

/** [status]は時計の左 */
fun Context.header(title: View, status: View? = null) = LinearLayout(this).apply {
    gravity = Gravity.BOTTOM
    addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    status?.let { addView(it, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(dp(24), 0, dp(40), 0) }) }
    addView(TextClock(this@header).apply {
        format12Hour = "H:mm"
        format24Hour = "H:mm"
        textSize = HEADER_TEXT_SP
        setTextColor(TEXT_COLOR)
        includeFontPadding = false
    })
}

/** [header]のstatusにHDD残量を出す。nullの場合は消す。10時間未満は赤 */
fun TextView.showRemaining(bytes: Long?) {
    if (bytes == null) {
        text = ""
        return
    }
    text = "HDD残量 ${formatRecordable(bytes)}"
    // 明るい背景で読めるようMARK_REDより暗い赤
    setTextColor(if (recordableMinutes(bytes) < 10 * 60) 0xFFB00000.toInt() else TEXT_COLOR)
}

/** フォーカス時は黄色 */
fun Context.cursorBackground(normal: Int = Color.TRANSPARENT): Drawable = StateListDrawable().apply {
    addState(intArrayOf(android.R.attr.state_focused), ColorDrawable(CURSOR_COLOR))
    addState(intArrayOf(), ColorDrawable(normal))
    setEnterFadeDuration(MOVE_MS.toInt())
    setExitFadeDuration(MOVE_MS.toInt())
}

/** ポップアップとまとめ番組の枠の背景 */
fun Context.frameBackground(radiusDp: Int, strokeDp: Int) =
    GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFFF7F8F9.toInt(), 0xFFD8DBDE.toInt())).apply {
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(dp(strokeDp), 0xFF5F6368.toInt())
    }

/** 決定で選ぶ項目。[enabled]がfalseの場合は灰色にしてカーソルを置かない */
fun TextView.setSelectable(enabled: Boolean) {
    isFocusable = enabled
    setTextColor(if (enabled) TEXT_COLOR else 0xFF9AA0A6.toInt())
}
