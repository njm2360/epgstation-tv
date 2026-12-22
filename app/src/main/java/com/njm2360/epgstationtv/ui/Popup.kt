package com.njm2360.epgstationtv.ui

import android.animation.ObjectAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.Window
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.children
import com.njm2360.epgstationtv.R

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
    val guide = shownKeyGuide()
    val parentPanel = shownPanels.lastOrNull { it.context === this }
    // 番組内容はActivityと別のウィンドウなので、画面はキーガイドから求める。キーガイドの無い再生・視聴画面は、映像の上に出している帯だけが暗くなるので暗くしない
    val screen: View? = guide?.rootView?.findViewById(android.R.id.content)
    val bottomInset = guide?.height ?: 0

    /** 後ろがポップアップの場合は隠し、画面の場合は暗くする。INVISIBLEにするとカーソルの位置が失われるので、透明にする */
    fun setBehind(open: Boolean) {
        if (parentPanel == null) screen?.setDimmed(open, bottomInset)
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
            before = guide?.popupKeys
            guide?.popupKeys = keys
            setBehind(true)
        }
        setOnDismissListener {
            guide?.popupKeys = before
            setBehind(false)
        }
        val repeatThrottle = KeyRepeatThrottle()
        setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            if (!repeatThrottle.accept(event)) return@setOnKeyListener true
            if (keyCode == KeyEvent.KEYCODE_BACK) panel.playKeySound(keyCode)
            false
        }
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
        if (event.action == KeyEvent.ACTION_DOWN) {
            to.requestFocus()
            to.playKeySound(keyCode)
        }
        true
    }
    link(items.first(), KeyEvent.KEYCODE_DPAD_UP, items.last())
    link(items.last(), KeyEvent.KEYCODE_DPAD_DOWN, items.first())
}

/** 左右キーで[onSide]に-1・1と、長押しのリピートかを渡す。[onSide]は値が変わったかを返し、変わった場合だけ操作音を鳴らす。左右キーではフォーカスを動かさない */
private fun View.setOnSideKey(onSide: (Int, Boolean) -> Boolean) = setOnKeyListener { _, keyCode, event ->
    val delta = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT -> -1
        KeyEvent.KEYCODE_DPAD_RIGHT -> 1
        else -> return@setOnKeyListener false
    }
    if (event.action == KeyEvent.ACTION_DOWN && onSide(delta, event.repeatCount > 0)) playKeySound(keyCode)
    true
}

/** サブメニューの先頭に置き、左右キーで値を変える行。[move]は-1・1を受け取る。[canMove]がfalseの向きは矢印を消す */
class AdjustRow(val label: String, val value: () -> String, val canMove: (Int) -> Boolean, val move: (Int) -> Unit) {
    /** 行の表示を更新する。値がキー以外で変わった場合にも呼ぶ */
    var refresh = {}
}

/** 縦並びのメニューの項目の帯。ポップアップの背景も明るいので枠線を付ける */
private fun View.setMenuBar() {
    background = context.cursorBackground(Color.WHITE)
    foreground = context.rounded(Color.TRANSPARENT, 0, ROW_LINE_COLOR)
    setPadding(context.dp(16), context.dp(6), context.dp(16), context.dp(6))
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
    setMenuBar()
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
    setOnSideKey { delta, _ ->
        val canMove = row.canMove(delta)
        if (canMove) {
            row.move(delta)
            row.refresh()
        }
        canMove
    }
}

// 横並びの確認で、項目の上に出す内容の高さの上限。続きがあると分かるよう、行の途中で切れる値にする
private const val MAX_CONTENT_DP = 296

/** サブメニューと確認。[adjust]は項目の先頭に置き、最初のカーソルにする。[content]は項目の上に出す。[horizontal]は確認用の横並び。動作がnullの項目は選べない。横並びで[content]が長い場合は、[content]だけを上下キーでスクロールする。[loop]は縦並びの端で上下キーを押した場合に反対側の端へ移る。[itemGravity]は項目の文字の位置。縦並びでは[gapAfter]の位置の項目の下を広げ、続く項目と分ける */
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
    itemGravity: Int = Gravity.CENTER,
    gapAfter: Int = -1,
) {
    val list = LinearLayout(this).apply {
        orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(12), dp(10), dp(12), 0)
    }
    val contentScroll = content?.takeIf {
        it.measure(View.MeasureSpec.makeMeasureSpec(dp(widthDp), View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        horizontal && it.measuredHeight > dp(MAX_CONTENT_DP)
    }?.let {
        ScrollView(this).apply {
            isFocusable = false
            addView(it)
        }
    }
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        if (contentScroll != null) addView(contentScroll, LinearLayout.LayoutParams(MATCH_PARENT, dp(MAX_CONTENT_DP)))
        else content?.let { addView(it) }
        addView(list)
    }
    val select = if (items.count { it.second != null } + (if (adjust != null) 1 else 0) < 2) null else if (horizontal) Key.LEFT_RIGHT else Key.UP_DOWN
    val keys = popupKeys(select).toMutableList()
    if (contentScroll != null) keys.add(0, Key.UP_DOWN to "スクロール")
    // 項目が画面の高さに収まらない場合は、カーソルに合わせてスクロールする
    val dialog = popup(title, SoundScrollView(this).apply { addView(body) }, widthDp, keys)
    val adjustView = adjust?.let { adjustView(it) }?.apply { setOnClickListener { dialog.dismiss() } }
    adjustView?.let { list.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(3) }) }
    val views = items.map { (text, action) ->
        label(17f).apply {
            this.text = text
            maxLines = 1
            setSelectable(action != null)
            gravity = itemGravity
            if (horizontal) {
                background = cursorBackground(Color.WHITE)
                setPadding(dp(16), dp(8), dp(16), dp(8))
                minWidth = dp(140)
            } else setMenuBar()
            if (action != null) setOnClickListener {
                dialog.dismiss()
                action()
            }
            if (contentScroll != null) setOnKeyListener { _, keyCode, event ->
                val direction = when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> -1
                    KeyEvent.KEYCODE_DPAD_DOWN -> 1
                    else -> return@setOnKeyListener false
                }
                if (event.action == KeyEvent.ACTION_DOWN) contentScroll.scrollByKey(keyCode, direction * dp(MAX_CONTENT_DP / 3))
                true
            }
        }
    }
    views.forEachIndexed { i, view ->
        list.addView(view, if (horizontal) LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(dp(12), 0, dp(12), 0) }
        else LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(if (i == gapAfter) 12 else 3) })
    }
    if (loop) list.setLoop()
    dialog.show()
    (adjustView ?: (views.drop(focus) + views).firstOrNull { it.isFocusable })?.requestFocus()
}

/** [choices]がある場合は選択肢を並べ、[value]と同じものを塗る。[value]が空の場合は値の枠を描かない。[side]は左右キーで-1・1を受け取る。長押しのリピートは[repeatSide]が受け取る */
class SettingRow(
    val label: String,
    val value: () -> CharSequence,
    val choices: List<String>? = null,
    val repeatSide: ((Int) -> Unit)? = null,
    val side: ((Int) -> Unit)? = null,
)

/** [onEnter]は項目の位置（[button]は先頭、[buttonLast]の場合は末尾）を受け取り、trueで閉じる。[valueDp]は値の欄の幅。[note]は行の下に出す文。戻り値は行の表示を更新する関数 */
fun Context.showSettings(title: String, button: String?, rows: List<SettingRow>, buttonLast: Boolean = false, valueDp: Int = 220, note: String? = null, onEnter: (Int) -> Boolean): () -> Unit {
    val list = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(10), dp(12), 0)
    }
    val keys = popupKeys(Key.UP_DOWN).toMutableList()
    if (rows.any { it.side != null }) keys.add(1, Key.LEFT_RIGHT to "設定変更")
    val dialog = popup(title, list, 240 + valueDp, keys)
    val views = mutableListOf<View>()
    var refresh = {}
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
            cells.forEach { addView(it, LinearLayout.LayoutParams(dp(valueDp) / cells.size, WRAP_CONTENT)) }
            setOnSideKey { delta, isRepeat ->
                // 色付きの文字は、文字が同じでも作り直すと等しくならない
                val before = row.value().toString()
                (row.repeatSide?.takeIf { isRepeat } ?: row.side)?.invoke(delta)
                refresh()
                row.value().toString() != before
            }
        }
        val update = {
            val value = row.value()
            cells.forEachIndexed { i, cell ->
                val text = row.choices?.get(i) ?: value
                cell.text = text
                val selected = text == value
                cell.setTextColor(if (selected) TEXT_COLOR else MARK_GREY)
                cell.background = if (selected && value.isNotEmpty()) rounded(Color.WHITE, 2, ROW_LINE_COLOR) else null
            }
        }
        update
    }
    refresh = { refreshers.forEach { it() } }
    if (button != null) views.add(if (buttonLast) views.size else 0, label(17f).apply {
        text = button
        gravity = Gravity.CENTER
        background = cursorBackground(Color.WHITE)
        setPadding(dp(16), dp(8), dp(16), dp(8))
    })
    // ボタンと行の間は、行どうしの間より広げる
    val gapAfter = if (button == null) -1 else if (buttonLast) views.size - 2 else 0
    views.forEachIndexed { i, view ->
        view.isFocusable = true
        view.setOnClickListener { if (onEnter(i)) dialog.dismiss() }
        list.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(if (i == gapAfter) 12 else 3) })
    }
    note?.let {
        list.addView(label(14f).apply {
            text = it
            setPadding(dp(4), dp(6), dp(4), 0)
        })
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
        background = cursorBackground(Color.WHITE)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        // setOnClickListenerを使うと、決定で画面キーボードが開かなくなる
        setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER && event.action == KeyEvent.ACTION_DOWN) playKeySound(keyCode)
            false
        }
    }
    val body = FrameLayout(this).apply {
        setPadding(dp(12), dp(10), dp(12), 0)
        addView(edit)
    }
    // 数字は数桁しか入力しない
    val dialog = popup(title, body, if (inputType == InputType.TYPE_CLASS_NUMBER) 280 else 760, popupKeys(null))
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
private fun Context.showText(title: CharSequence, text: String) {
    val body = label(17f).apply {
        this.text = text
        linePitch(22)
        setPadding(dp(20), dp(14), dp(20), dp(8))
    }
    // 十字キーでスクロールさせるため、ScrollViewにフォーカスを置く
    val scroll = SoundScrollView(this).apply {
        isFocusable = true
        addView(body)
    }
    popup(title, scroll, 760, listOf(Key.UP_DOWN to "スクロール", Key.BACK to "戻る"), 420).show()
    scroll.requestFocus()
}

/** [header]は日時と放送局の行 */
fun Context.showDescription(name: String, header: String, description: String, extended: String) =
    showText(programName(name), listOf(header, description, extended).filter { it.isNotBlank() }.joinToString("\n\n"))
