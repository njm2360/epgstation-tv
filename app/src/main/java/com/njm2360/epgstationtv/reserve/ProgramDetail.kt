package com.njm2360.epgstationtv.reserve

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import com.njm2360.epgstationtv.R
import com.njm2360.epgstationtv.data.*
import com.njm2360.epgstationtv.ui.*

/**
 * 番組内容の画面。[reserve]は番組の現在の予約、[onWatch]は「今すぐ見る」で画面を閉じた後の処理、[onReserve]はルールの曜日（0は1回だけの予約）を受け取る。[onTimeReserve]は時間指定予約の画面を開き、登録した時に受け取った関数を呼ぶ。
 * 戻り値はボタンを予約状態と現在時刻に合わせる関数
 */
fun Activity.showProgramDetail(
    p: Program,
    column: Column,
    reserve: () -> Reserve?,
    onWatch: () -> Unit,
    onReserve: (Int) -> Unit,
    onTimeReserve: (() -> Unit) -> Unit,
    onEdit: (Reserve) -> Unit,
    onDismiss: () -> Unit,
): () -> Unit {
    val body = label(17f).apply {
        text = listOf("■番組概要" to p.description, "■番組詳細内容" to p.extended)
            .filter { it.second.isNotBlank() }.joinToString("\n\n") { "${it.first}\n${it.second}" }
        linePitch(22)
    }
    val attributes = listOfNotNull(GENRES[p.genre1], p.videoResolution.ifEmpty { null }, AUDIO_TYPES[p.audioComponentType])
    val scroll = ScrollView(this).apply { addView(body) }
    fun button(action: () -> Unit) = label(20f).apply {
        gravity = Gravity.CENTER
        background = cursorBackground(ROW_COLOR)
        setPadding(dp(40), dp(8), dp(40), dp(8))
        setOnClickListener { action() }
    }
    val dialog = Dialog(this, android.R.style.Theme_NoTitleBar_Fullscreen)
    val watchButton = button {
        dialog.dismiss()
        onWatch()
    }.apply { text = "今すぐ見る" }
    val reserveButton = button {
        val r = reserve()
        if (r == null) confirmReserve(p, dialog, onReserve, onTimeReserve) else onEdit(r)
    }.apply { setSelectable(true) }
    val buttons = LinearLayout(this).apply {
        listOf(watchButton, reserveButton).forEach {
            addView(it, LinearLayout.LayoutParams(dp(220), WRAP_CONTENT).apply { setMargins(dp(12), 0, dp(12), 0) })
        }
    }
    val panel = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(Color.WHITE, 2, ROW_LINE_COLOR)
        setPadding(dp(24), dp(16), dp(24), dp(16))
        addView(label(17f).apply { text = "${formatReservePeriod(p.startAt, p.endAt)}　$BROADCAST_LABEL ${column.number}　${column.name}" })
        if (attributes.isNotEmpty()) addView(label(16f, MARK_GREY).apply { text = attributes.joinToString("　") })
        addView(label(20f).apply {
            text = programName(p.name)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        addView(View(context).apply { setBackgroundColor(ROW_LINE_COLOR) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply { topMargin = dp(12) })
        addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = dp(12) })
        addView(buttons, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(12)
        })
    }
    val keys = listOfNotNull(
        Key.OK to "決定", (Key.LEFT_RIGHT to "項目選択").takeIf { p.startAt <= System.currentTimeMillis() },
        Key.UP_DOWN to "スクロール", Key.REWIND to "前ページ", Key.FAST_FORWARD to "次ページ", Key.BACK to "戻る",
    )
    dialog.window?.setWindowAnimations(R.style.ScreenWindowAnimation)
    // 全画面のDialogに隠れたActivityのFLAG_KEEP_SCREEN_ONは効かない。視聴中にスクリーンセーバーが始まらないように引き継ぐ
    dialog.window?.addFlags(window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    dialog.setContentView(screen(header(screenTitle("番組内容")), panel, keyGuide(*keys.toTypedArray())))
    val refresh = {
        reserveButton.text = if (reserve() == null) "番組予約へ" else "予約修正"
        watchButton.setSelectable(p.startAt <= System.currentTimeMillis())
    }
    refresh()
    dialog.setOnDismissListener { onDismiss() }
    // 前のページの最後の1行を次のページにも出す
    fun pageHeight() = scroll.height - body.lineHeight
    val repeatThrottle = KeyRepeatThrottle()
    dialog.setOnKeyListener { _, keyCode, event ->
        if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
        if (!repeatThrottle.accept(event)) return@setOnKeyListener true
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> scroll.scrollByKey(keyCode, -dp(120))
            KeyEvent.KEYCODE_DPAD_DOWN -> scroll.scrollByKey(keyCode, dp(120))
            KeyEvent.KEYCODE_MEDIA_REWIND -> scroll.scrollByKey(keyCode, -pageHeight())
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> scroll.scrollByKey(keyCode, pageHeight())
            KeyEvent.KEYCODE_BACK -> {
                scroll.playKeySound(keyCode)
                return@setOnKeyListener false
            }
            else -> return@setOnKeyListener false
        }
        true
    }
    dialog.show()
    (if (watchButton.isFocusable) watchButton else reserveButton).requestFocus()
    return refresh
}

private fun Context.confirmReserve(p: Program, detail: Dialog, onReserve: (Int) -> Unit, onTimeReserve: (() -> Unit) -> Unit) {
    fun reserveAndClose(week: Int) {
        detail.dismiss()
        onReserve(week)
    }
    val single = "この番組だけを予約する" to { reserveAndClose(0) }
    if (weeklyKeyword(p.name).isEmpty()) return showMenu("番組予約", listOf(single), message = "この番組は毎週予約できません。", horizontal = false)
    showMenu("番組予約", listOf(
        single,
        "毎週予約する" to { reserveAndClose(dayBit(p.startAt)) },
        "詳細設定へ" to { showReserveSettings("予約を登録する", 0, dayBit(p.startAt), { onTimeReserve(detail::dismiss) }) { reserveAndClose(it) } },
    ), message = "この設定内容で番組予約しますか？", horizontal = false)
}

/** ARIBのgenre1 */
private val GENRES = mapOf(
    0 to "ニュース／報道", 1 to "スポーツ", 2 to "情報／ワイドショー", 3 to "ドラマ", 4 to "音楽", 5 to "バラエティ",
    6 to "映画", 7 to "アニメ／特撮", 8 to "ドキュメンタリー／教養", 9 to "劇場／公演", 10 to "趣味／教育", 11 to "福祉",
)

/** ARIBの音声のcomponent_type。二か国語放送は主音声と副音声を別々のステレオESで送ることがあり、その場合は3になる。二か国語放送は番組名の[二]で見分ける */
private val AUDIO_TYPES = mapOf(1 to "モノラル", 2 to "二重音声", 3 to "ステレオ", 9 to "5.1ch")
