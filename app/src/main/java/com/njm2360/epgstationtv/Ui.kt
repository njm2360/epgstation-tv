package com.njm2360.epgstationtv

import android.animation.ArgbEvaluator
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.ReplacementSpan
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
import android.view.Window
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import androidx.core.view.children
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

const val TEXT_COLOR = 0xFF000000.toInt()
const val CURSOR_COLOR = 0xFFF5C342.toInt()
const val ROW_COLOR = 0xFFEDEEEF.toInt()
const val ROW_LINE_COLOR = 0xFF9CA1A6.toInt()
const val BAND_COLOR = 0xFF4E5257.toInt()
const val MARK_BLUE = 0xFF2C64B4.toInt()
const val MARK_RED = 0xFFD2382C.toInt()
const val MARK_GREEN = 0xFF2E8B45.toInt()
const val MARK_GREY = 0xFF7B8085.toInt()
private const val SATURDAY_COLOR = 0xFF1E5BC6.toInt()
private const val SUNDAY_COLOR = 0xFFD0281E.toInt()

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

fun Context.rounded(color: Int, radiusDp: Int, strokeColor: Int? = null) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radiusDp).toFloat()
    strokeColor?.let { setStroke(dp(1), it) }
}

/** 予約・録画の状態マーク */
fun Context.mark(text: String, color: Int) = label(14f, Color.WHITE).apply {
    this.text = text
    gravity = Gravity.CENTER
    background = rounded(color, 2)
    setPadding(dp(4), dp(2), dp(4), dp(2))
    minWidth = dp(24)
    layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(4) }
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

enum class Key { OK, BACK, MENU, PLAY_PAUSE, REWIND, FAST_FORWARD, UP_DOWN, LEFT_RIGHT }

typealias KeyEntries = List<Pair<Key, String>>

// 表示中の画面のキーガイド。最後が最も手前の画面
private val shownGuides = mutableListOf<LinearLayout>()

/** 2段。画面で使えるキーだけを並べる。ポップアップの表示中はポップアップのキーに替わる */
fun Context.keyGuide(vararg entries: Pair<Key, String>) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFF62666B.toInt(), BAND_COLOR))
    setPadding(dp(40), dp(5), dp(40), dp(7))
    showKeys(entries.toList())
    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            shownGuides += this@apply
        }

        override fun onViewDetachedFromWindow(v: View) {
            shownGuides -= this@apply
        }
    })
}

/** 並べたキーはtagに持つ */
private fun LinearLayout.showKeys(entries: KeyEntries) {
    tag = entries
    removeAllViews()
    entries.chunked((entries.size + 1) / 2).forEach { row ->
        addView(LinearLayout(context).apply {
            row.forEach { (key, text) ->
                addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(KeyIcon(context, key), LinearLayout.LayoutParams(context.dp(24), context.dp(18)))
                    addView(context.label(16f, Color.WHITE).apply { this.text = text }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = context.dp(6) })
                }, LinearLayout.LayoutParams(context.dp(220), context.dp(22)))
            }
        })
    }
}

/** Fire TVリモコンのキーの図柄 */
private class KeyIcon(context: Context, private val key: Key) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val cx = width / 2f
        val cy = h / 2
        val round = key == Key.OK || key == Key.BACK || key == Key.MENU || key == Key.UP_DOWN || key == Key.LEFT_RIGHT
        paint.style = Paint.Style.FILL
        paint.color = if (round) 0xFFE4E6E8.toInt() else MARK_BLUE
        if (round) canvas.drawCircle(cx, cy, h / 2, paint) else canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), h), h / 6, h / 6, paint)
        paint.color = if (round) 0xFF33373B.toInt() else Color.WHITE
        val u = h / 10
        path.reset()
        when (key) {
            Key.OK -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = u
                canvas.drawCircle(cx, cy, 3 * u, paint)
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

// 表示中のポップアップの枠。最後が最も手前
private val shownPanels = mutableListOf<View>()

/** ポップアップとまとめ番組の枠の後ろに重ねる色 */
const val DIM_COLOR = 0x80000000.toInt()

/** ポップアップの後ろの画面を暗くする。下端の[bottomInset]は暗くしない */
private fun View.setDimmed(dimmed: Boolean, bottomInset: Int) {
    val shade = foreground ?: InsetDrawable(ColorDrawable(Color.BLACK), 0, 0, 0, bottomInset).also {
        it.alpha = 0
        foreground = it
        // AppCompatのレイアウトは画面のforegroundGravityをfill_horizontal|topにしている。高さの無いDrawableはそのままでは描かれない
        foregroundGravity = Gravity.FILL
    }
    ObjectAnimator.ofInt(shade, "alpha", if (dimmed) Color.alpha(DIM_COLOR) else 0).apply {
        duration = if (dimmed) OPEN_MS else CLOSE_MS
        setAutoCancel(true)
    }.start()
}

/** [keys]は表示中のキーガイドに出す。[heightDp]を指定した場合は[body]を[heightDp]まで広げる */
private fun Context.popup(title: CharSequence?, body: View, widthDp: Int, keys: KeyEntries, heightDp: Int? = null): Dialog {
    val panel = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = frameBackground(4, 2)
        setPadding(dp(2), dp(2), dp(2), dp(10))
        if (title != null) {
            addView(label(18f, Color.WHITE).apply {
                text = title
                maxLines = 2
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFF6A6E73.toInt(), BAND_COLOR))
                setPadding(dp(16), dp(8), dp(16), dp(8))
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        addView(body, LinearLayout.LayoutParams(MATCH_PARENT, if (heightDp == null) WRAP_CONTENT else 0, 1f))
    }
    val guide = shownGuides.lastOrNull { it.context === this }
    val parentPanel = shownPanels.lastOrNull { it.context === this }
    // 番組内容はActivityと別のウィンドウなので、画面はキーガイドから求める。キーガイドの無い再生・視聴画面ではActivityのウィンドウを使う
    val screen: View = (guide?.rootView ?: (this as Activity).window.decorView).findViewById(android.R.id.content)
    val bottomInset = guide?.height ?: 0

    /** 後ろがポップアップの場合は隠し、画面の場合は暗くする。INVISIBLEにするとカーソルの位置が失われるので、透明にする */
    fun setBehind(open: Boolean) {
        if (parentPanel == null) screen.setDimmed(open, bottomInset)
        else parentPanel.animate().alpha(if (open) 0f else 1f).setDuration(if (open) OPEN_MS else CLOSE_MS)
    }
    panel.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            shownPanels += v
        }

        override fun onViewDetachedFromWindow(v: View) {
            shownPanels -= v
        }
    })
    var before: KeyEntries? = null
    return Dialog(this).apply {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(panel)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window?.setLayout(dp(widthDp), heightDp?.let { dp(it) } ?: WRAP_CONTENT)
        window?.setDimAmount(0f)
        window?.setWindowAnimations(R.style.PopupAnimation)
        // Dialogは表示と消去のリスナーをメッセージキューで順に呼ぶ。ポップアップを閉じて次を開いた場合も、閉じた側の復元の後に次のキーを出す
        setOnShowListener {
            @Suppress("UNCHECKED_CAST")
            before = guide?.tag as KeyEntries?
            guide?.showKeys(keys)
            setBehind(true)
        }
        setOnDismissListener {
            before?.let { guide?.showKeys(it) }
            setBehind(false)
        }
        val repeatThrottle = KeyRepeatThrottle()
        setOnKeyListener { _, _, event -> event.action == KeyEvent.ACTION_DOWN && !repeatThrottle.accept(event) }
    }
}

/** [select]は項目選択に使う十字キー。nullは項目が1つ */
private fun popupKeys(select: Key?): KeyEntries =
    listOfNotNull(select?.let { it to "項目選択" }, Key.OK to "決定", Key.BACK to "戻る")

/** 端の項目で上下キーを押した場合に、反対側の端の項目へフォーカスを移す */
private fun LinearLayout.setLoop() {
    val items = children.filter { it.isFocusable }.toList()
    if (items.size < 2) return
    fun link(from: View, key: Int, to: View) = from.setOnKeyListener { _, keyCode, event ->
        if (keyCode != key) return@setOnKeyListener false
        if (event.action == KeyEvent.ACTION_DOWN) to.requestFocus()
        true
    }
    link(items.first(), KeyEvent.KEYCODE_DPAD_UP, items.last())
    link(items.last(), KeyEvent.KEYCODE_DPAD_DOWN, items.first())
}

/** 左右キーで[onSide]に-1・1を渡す。左右キーではフォーカスを動かさない */
private fun View.setOnSideKey(onSide: (Int) -> Unit) = setOnKeyListener { _, keyCode, event ->
    val delta = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT -> -1
        KeyEvent.KEYCODE_DPAD_RIGHT -> 1
        else -> return@setOnKeyListener false
    }
    if (event.action == KeyEvent.ACTION_DOWN) onSide(delta)
    true
}

/** サブメニューの先頭に置き、左右キーで値を変える行。[move]は-1・1を受け取る。[canMove]がfalseの向きは矢印を消す */
class AdjustRow(val label: String, val value: () -> String, val canMove: (Int) -> Boolean, val move: (Int) -> Unit) {
    /** 行の表示を更新する。値がキー以外で変わった場合にも呼ぶ */
    var refresh = {}
}

private fun Context.adjustView(row: AdjustRow) = LinearLayout(this).apply {
    fun cell(text: String) = label(17f).apply {
        this.text = text
        gravity = Gravity.CENTER
        maxLines = 1
    }
    val left = cell("◀")
    val value = cell("")
    val right = cell("▶")
    isFocusable = true
    background = cursorBackground()
    setPadding(dp(16), dp(8), dp(16), dp(8))
    addView(label(17f).apply { text = row.label }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    addView(left)
    addView(value, LinearLayout.LayoutParams(dp(64), WRAP_CONTENT))
    addView(right)
    row.refresh = {
        value.text = row.value()
        left.visibility = if (row.canMove(-1)) View.VISIBLE else View.INVISIBLE
        right.visibility = if (row.canMove(1)) View.VISIBLE else View.INVISIBLE
    }
    row.refresh()
    setOnSideKey { delta ->
        if (row.canMove(delta)) {
            row.move(delta)
            row.refresh()
        }
    }
}

/** サブメニューと確認。[adjust]は項目の先頭に置き、最初のカーソルにする。[content]は項目の上に出す。[horizontal]は確認用の横並び。動作がnullの項目は選べない。[loop]は縦並びの端で上下キーを押した場合に反対側の端へ移る */
fun Context.showMenu(
    title: String?,
    items: List<Pair<CharSequence, (() -> Unit)?>>,
    message: CharSequence? = null,
    focus: Int = 0,
    horizontal: Boolean = message != null,
    widthDp: Int = if (message == null) 280 else 560,
    content: View? = message?.let { text ->
        label(17f).apply {
            this.text = text
            setPadding(dp(20), dp(16), dp(20), dp(4))
            linePitch(22)
        }
    },
    adjust: AdjustRow? = null,
    loop: Boolean = false,
) {
    val list = LinearLayout(this).apply {
        orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(12), dp(10), dp(12), 0)
    }
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        content?.let { addView(it) }
        addView(list)
    }
    val select = if (items.count { it.second != null } + (if (adjust != null) 1 else 0) < 2) null else if (horizontal) Key.LEFT_RIGHT else Key.UP_DOWN
    // 項目が画面の高さに収まらない場合は、カーソルに合わせてスクロールする
    val dialog = popup(title, ScrollView(this).apply { addView(body) }, widthDp, popupKeys(select))
    val adjustView = adjust?.let { adjustView(it) }?.apply { setOnClickListener { dialog.dismiss() } }
    adjustView?.let { list.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
    val views = items.map { (text, action) ->
        label(17f).apply {
            this.text = text
            maxLines = 1
            setSelectable(action != null)
            background = cursorBackground(if (horizontal) 0xFFFFFFFF.toInt() else Color.TRANSPARENT)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            if (horizontal) {
                gravity = Gravity.CENTER
                minWidth = dp(140)
            }
            if (action != null) setOnClickListener {
                dialog.dismiss()
                action()
            }
        }
    }
    views.forEach {
        list.addView(it, if (horizontal) LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(dp(12), 0, dp(12), 0) }
        else LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
    if (loop) list.setLoop()
    dialog.show()
    (adjustView ?: (views.drop(focus) + views).firstOrNull { it.isFocusable })?.requestFocus()
}

/** [choices]がある場合は選択肢を並べ、[value]と同じものを塗る。[value]が空の場合は値の枠を描かない。[side]は左右キーで-1・1を受け取る */
class SettingRow(val label: String, val value: () -> String, val choices: List<String>? = null, val side: ((Int) -> Unit)? = null)

/** [onEnter]は項目の位置（[button]がある場合は[button]が0）を受け取り、trueで閉じる。戻り値は行の表示を更新する関数 */
fun Context.showSettings(title: String, button: String?, rows: List<SettingRow>, onEnter: (Int) -> Boolean): () -> Unit {
    val list = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(10), dp(12), 0)
    }
    val keys = popupKeys(Key.UP_DOWN).toMutableList()
    if (rows.any { it.side != null }) keys.add(1, Key.LEFT_RIGHT to "設定変更")
    val dialog = popup(title, list, 460, keys)
    val views = mutableListOf<View>()
    var refresh = {}
    if (button != null) views += label(17f).apply {
        text = button
        gravity = Gravity.CENTER
        background = cursorBackground(0xFFFFFFFF.toInt())
        setPadding(dp(16), dp(8), dp(16), dp(8))
    }
    val refreshers = rows.map { row ->
        val cells = (row.choices ?: listOf("")).map {
            label(17f).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(8), dp(4), dp(8), dp(4))
            }
        }
        views += LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = cursorBackground(ROW_COLOR)
            setPadding(dp(16), dp(6), dp(8), dp(6))
            addView(label(17f).apply { text = row.label }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            cells.forEach { addView(it, LinearLayout.LayoutParams(dp(220) / cells.size, WRAP_CONTENT)) }
            setOnSideKey { delta ->
                row.side?.invoke(delta)
                refresh()
            }
        }
        val update = {
            val value = row.value()
            cells.forEachIndexed { i, cell ->
                val text = row.choices?.get(i) ?: value
                cell.text = text
                val selected = text == value
                cell.setTextColor(if (selected) TEXT_COLOR else MARK_GREY)
                cell.background = if (selected && value.isNotEmpty()) rounded(0xFFFFFFFF.toInt(), 2, ROW_LINE_COLOR) else null
            }
        }
        update
    }
    refresh = { refreshers.forEach { it() } }
    views.forEachIndexed { i, view ->
        view.isFocusable = true
        view.setOnClickListener { if (onEnter(i)) dialog.dismiss() }
        list.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(if (i == 0 && button != null) 12 else 3) })
    }
    refresh()
    dialog.show()
    views.firstOrNull()?.requestFocus()
    return refresh
}

/** 決定でFire TVの画面キーボードを開き、完了で[onDone]に入力を渡す */
fun Context.showInput(
    title: String,
    initial: String,
    // Fire TVの画面キーボードはURIの指定でも開くたびにかな入力で始まる。英字にはメニューキーで切り替える
    inputType: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
    onDone: (String) -> Unit,
) {
    val edit = EditText(this).apply {
        setText(initial)
        setSelection(initial.length)
        textSize = 17f
        setTextColor(TEXT_COLOR)
        isSingleLine = true
        this.inputType = inputType
        imeOptions = EditorInfo.IME_ACTION_DONE
        background = cursorBackground(0xFFFFFFFF.toInt())
        setPadding(dp(16), dp(8), dp(16), dp(8))
    }
    val body = FrameLayout(this).apply {
        setPadding(dp(12), dp(10), dp(12), 0)
        addView(edit)
    }
    val dialog = popup(title, body, 760, popupKeys(null))
    edit.setOnEditorActionListener { _, actionId, _ ->
        if (actionId != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
        dialog.dismiss()
        onDone(edit.text.toString())
        true
    }
    dialog.show()
    edit.requestFocus()
}

/** 上下でスクロール、戻るキーで閉じる */
fun Context.showText(title: CharSequence, text: String) {
    val body = label(17f).apply {
        this.text = text
        linePitch(22)
        setPadding(dp(20), dp(14), dp(20), dp(8))
    }
    // 十字キーでスクロールさせるため、ScrollViewにフォーカスを置く
    val scroll = ScrollView(this).apply {
        isFocusable = true
        addView(body)
    }
    popup(title, scroll, 760, listOf(Key.UP_DOWN to "スクロール", Key.BACK to "戻る"), 420).show()
    scroll.requestFocus()
}

/** [header]は日時と放送局の行 */
fun Context.showDescription(name: String, header: String, description: String, extended: String) =
    showText(programName(name), listOf(header, description, extended).filter { it.isNotBlank() }.joinToString("\n\n"))

// EPGStationがARIBの囲み文字（番組名の外字）を置き換えた文字列。EPGStationのStrUtil.tsの表と同じ。isHalfWidth=trueで取得するので英字は半角
private val ARIB_SYMBOL = Regex("\\[(HV|SD|MV|SS|PPV|[PWSBN]|ほか|[手字双デ二多解天交映無料鍵前後再新初終生販声吹秘])\\]")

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

/** 一覧の行の代わりに出す文 */
fun TextView.showMessage(message: String) {
    text = message
    visibility = View.VISIBLE
}

/** 土曜は青、日曜は赤。色を付けるのは「(E)」、括弧が無い場合は末尾の曜日1文字 */
fun formatDateColored(ms: Long, pattern: String = "M/d(E)"): CharSequence {
    val text = SpannableString(SimpleDateFormat(pattern, Locale.JAPAN).format(Date(ms)))
    val color = weekdayColor(ms) ?: return text
    val open = text.indexOf('(').takeIf { it >= 0 } ?: (text.length - 1)
    text.setSpan(ForegroundColorSpan(color), open, text.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
    return text
}

/** 土曜は青、日曜は赤。平日はnull */
fun weekdayColor(ms: Long) = when (Calendar.getInstance().apply { timeInMillis = ms }.get(Calendar.DAY_OF_WEEK)) {
    Calendar.SATURDAY -> SATURDAY_COLOR
    Calendar.SUNDAY -> SUNDAY_COLOR
    else -> null
}

fun formatDate(ms: Long): String = SimpleDateFormat("M/d(E)", Locale.JAPAN).format(Date(ms))

fun formatTime(ms: Long): String = SimpleDateFormat("H:mm", Locale.JAPAN).format(Date(ms))

fun formatPeriod(startAt: Long, endAt: Long) = "${formatDate(startAt)} ${formatTime(startAt)}～${formatTime(endAt)}"

/** 予約の文の日時。「12月21日(月) 8:00～8:15」 */
fun formatReservePeriod(startAt: Long, endAt: Long) =
    "${SimpleDateFormat("M月d日(E)", Locale.JAPAN).format(Date(startAt))} ${formatTime(startAt)}～${formatTime(endAt)}"

/** 正時に切り捨てる */
fun floorHour(ms: Long) = Calendar.getInstance().apply {
    timeInMillis = ms
    set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0)
    set(Calendar.MILLISECOND, 0)
}.timeInMillis

/** nullの場合は消す。10時間未満は赤 */
fun TextView.showRemaining(bytes: Long?) {
    if (bytes == null) {
        text = ""
        return
    }
    text = "HDD残量 ${formatRecordable(bytes)}"
    // 明るい背景で読めるようMARK_REDより暗い赤
    setTextColor(if (recordableMinutes(bytes) < 10 * 60) 0xFFB00000.toInt() else TEXT_COLOR)
}

// 地上波録画TSの実測レート16.0～16.6Mbpsの上限で割る
private fun recordableMinutes(bytes: Long) = bytes * 8 / 16_600_000 / 60

/** 録画できる時間（h:mm） */
fun formatRecordable(bytes: Long): String {
    val minutes = recordableMinutes(bytes)
    return "%d:%02d".format(minutes / 60, minutes % 60)
}

fun formatPage(cursor: Int, count: Int, pageSize: Int) =
    "ページ %03d/%03d".format(cursor / pageSize + 1, ((count + pageSize - 1) / pageSize).coerceAtLeast(1))
