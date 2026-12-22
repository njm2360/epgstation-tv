package com.njm2360.epgstationtv.ui

import android.content.Context
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView

/** [key]は読み込み直した後も同じ項目を見分ける値 */
interface PagedRow {
    val key: String
}

interface PagedRowViews {
    val root: View
}

/**
 * 録画一覧と予約一覧に共通の、ページ単位で送る一覧。右下にページ番号を出す。
 * [drawFocus]は行ごとのカーソルの度合い（[RowFocus]）を受け取る。[header]は行の上に出す
 */
class PagedList<R : PagedRow, V : PagedRowViews>(
    context: Context,
    private val pageSize: Int,
    private val emptyText: String,
    buildRow: () -> V,
    drawFocus: (List<V>, FloatArray) -> Unit,
    private val bindRow: (V, R) -> Unit,
    header: View? = null,
) {
    var rows = emptyList<R>()
        private set
    private var cursor = 0
    val current get() = rows.getOrNull(cursor)

    val rowViews = List(pageSize) { buildRow() }
    private val message = context.label(20f).apply { setPadding(context.dp(8), context.dp(24), 0, 0) }
    private val pageText = context.label(17f).apply { gravity = Gravity.END }
    private val focus = RowFocus(pageSize) { drawFocus(rowViews, it) }
    private var keyRepeating = false
    private val list = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        header?.let { addView(it) }
        addView(message)
        rowViews.forEach { addView(it.root) }
    }
    val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        addView(pageText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    /** カーソルを[cursorKey]の行に置く。行が無い場合は同じ位置に置く */
    fun setRows(newRows: List<R>, cursorKey: String? = current?.key) {
        rows = newRows
        val index = rows.indexOfFirst { it.key == cursorKey }
        cursor = if (index >= 0) index else cursor.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
    }

    /** タブの切り替えで、カーソルを先頭に戻す */
    fun moveToTop() {
        cursor = 0
        list.fadeSwap()
    }

    /** 上下・早戻し・早送りキーでカーソルを動かし、動いた場合に[onMoved]を呼ぶ。ほかのキーはfalse。押したキーがリピートかを記録するので、すべてのキーで呼ぶ */
    fun handleKey(event: KeyEvent, onMoved: () -> Unit): Boolean {
        keyRepeating = event.repeatCount > 0
        val page = cursor / pageSize
        val index = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> cursor - 1
            KeyEvent.KEYCODE_DPAD_DOWN -> cursor + 1
            KeyEvent.KEYCODE_MEDIA_REWIND -> (page - 1) * pageSize
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> (page + 1) * pageSize
            else -> return false
        }
        if (index in rows.indices) {
            if (index / pageSize != page) list.fadeSwap()
            cursor = index
            view.playKeySound(event.keyCode)
            onMoved()
        }
        return true
    }

    fun showMessage(text: String) = message.showMessage(text)

    fun render() {
        val top = cursor / pageSize * pageSize
        val shown = List(pageSize) { rows.getOrNull(top + it) }
        pageText.text = formatPage(cursor, rows.size, pageSize)
        if (rows.isEmpty()) message.showMessage(emptyText) else message.visibility = View.GONE
        focus.set(cursor - top, shown.map { it?.key }, animate = !keyRepeating)
        rowViews.forEachIndexed { i, views ->
            val row = shown[i]
            views.root.visibility = if (row == null) View.GONE else View.VISIBLE
            if (row != null) bindRow(views, row)
        }
    }
}

private fun formatPage(cursor: Int, count: Int, pageSize: Int) =
    "ページ %03d/%03d".format(cursor / pageSize + 1, ((count + pageSize - 1) / pageSize).coerceAtLeast(1))

/** 一覧の行の代わりに出す文 */
private fun TextView.showMessage(message: String) {
    text = message
    visibility = View.VISIBLE
}
