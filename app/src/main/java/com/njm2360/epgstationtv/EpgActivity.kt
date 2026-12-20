package com.njm2360.epgstationtv

import android.app.Dialog
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.njm2360.epgstationtv.EpgGridView.Companion.DAY
import com.njm2360.epgstationtv.EpgGridView.Companion.DAY_MODES
import com.njm2360.epgstationtv.EpgGridView.Companion.HOUR
import com.njm2360.epgstationtv.EpgGridView.Companion.MODES
import java.io.IOException
import java.util.Calendar

class EpgActivity : AppCompatActivity() {

    private val worker = Worker(this, TAG)
    private val prefs by lazy { getSharedPreferences("epg", MODE_PRIVATE) }

    /** 表示内容。trueは「すべて」で、同じ局のサブチャンネルも並べる */
    private val showAll get() = prefs.getBoolean(KEY_ALL, false)

    private var columns = emptyList<Column>()
    private var reserveList = emptyList<Reserve>()
    private var rules = emptyMap<Int, Rule>()
    private var rangeStart = 0L
    private var rangeEnd = 0L

    /** 日付タブと日付選択に出す各日の0時 */
    private var days = emptyList<Long>()

    /** 左右キーの移り先を決める時刻 */
    private var cursorTime = 0L

    /** 1局表示に入る前の表示チャンネル数とカーソルの画面上の列。全局の表示に戻る時に使う */
    private lateinit var allMode: EpgGridView.Mode
    private var allSlot = 0

    /** 開いている番組内容のボタンを予約状態と現在時刻に合わせる */
    private var refreshDetail: (() -> Unit)? = null

    private lateinit var grid: EpgGridView
    private lateinit var root: LinearLayout
    private lateinit var allKeys: View
    private lateinit var channelKeys: View
    private lateinit var titleText: TextView
    private lateinit var dayTabs: LinearLayout
    private lateinit var periodText: TextView
    private lateinit var infoText: TextView
    private lateinit var remainingText: TextView
    private var shownDay = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildViews()
        loadSchedule()
    }

    override fun onResume() {
        super.onResume()
        // 予約一覧で変わった予約を反映する
        if (columns.isNotEmpty()) worker.execute { loadReserves(null) }
        tick.run()
    }

    override fun onPause() {
        super.onPause()
        grid.removeCallbacks(tick)
    }

    /** 毎分0秒に終了した番組を除く。番組の終了時刻は分の単位 */
    private val tick = object : Runnable {
        override fun run() {
            if (columns.isNotEmpty()) dropEnded()
            refreshDetail?.invoke()
            grid.postDelayed(this, MINUTE - System.currentTimeMillis() % MINUTE)
        }
    }

    /** 終了した番組を除き、時間帯を現在時刻の正時から始める。開いた直後と同じ表示になる */
    private fun dropEnded() {
        val now = System.currentTimeMillis()
        val column = grid.cursorColumn
        val cursorId = cursorProgram()?.id
        columns = columns.map { c -> c.copy(programs = c.programs.drop(EpgGridView.firstEndingAfter(c.programs, now))) }
        rangeStart = floorHour(now)
        // 列を替えると、放送が始まった番組の分を消すため番組表を描き直す
        grid.columns = columns
        grid.viewTop = clampTop(grid.viewTop)
        // カーソルは同じ番組に置く。終了した番組と、表示範囲の上端が進んで列から外れた番組は、同じ列の上端に放送中の番組に移す
        val index = columns[column].programs.indexOfFirst { it.id == cursorId }
        if (index >= 0 && columns[column].programs[index].endAt > cursorTop) {
            grid.cursorIndex = index
        } else {
            grid.cursorIndex = indexAt(column, cursorTop)
            cursorProgram()?.let { cursorTime = maxOf(it.startAt, cursorTop) }
        }
        render()
    }

    private fun loadSchedule() {
        // EPGStationは終了した番組を返さないので、時間帯は現在時刻の正時から始める
        val start = floorHour(System.currentTimeMillis())
        worker.execute {
            try {
                // EPGStationは番組情報を持つ範囲だけを返す
                val newColumns = Api.schedules(start, start + 9 * DAY, showAll)
                if (newColumns.isEmpty()) throw IOException("no channels")
                val newReserves = Api.reserves()
                val newRules = Api.rules()
                val available = Api.storageAvailableOrNull()
                worker.post {
                    remainingText.showRemaining(available)
                    columns = newColumns
                    rangeStart = start
                    rangeEnd = newColumns.maxOf { it.programs.lastOrNull()?.endAt ?: start }
                    grid.columns = newColumns
                    setReserves(newReserves, newRules)
                    val now = System.currentTimeMillis()
                    grid.viewTop = start
                    grid.offset = 0
                    grid.cursorSlot = 0
                    cursorTime = now
                    grid.cursorIndex = indexAt(0, now)
                    render()
                }
                loadLogos(newColumns)
            } catch (e: Exception) {
                Log.e(TAG, "load failed", e)
                worker.post { infoText.text = "番組表を取得できません" }
            }
        }
    }

    /** workerで呼ぶ */
    private fun loadLogos(columns: List<Column>) {
        val logos = Api.logos(columns)
        worker.post {
            grid.logos = logos
            showTitle()
        }
    }

    /** [conflictsBefore]がある場合は、新たに重複になった予約を知らせる。workerで呼ぶ */
    private fun loadReserves(conflictsBefore: Set<Int>?) {
        try {
            val list = Api.reserves()
            val newRules = Api.rules()
            val available = Api.storageAvailableOrNull()
            worker.post {
                remainingText.showRemaining(available)
                setReserves(list, newRules)
                val conflict = list.firstOrNull { it.isConflict && conflictsBefore != null && it.id !in conflictsBefore }
                if (conflict != null) showConflict(conflict)
            }
        } catch (e: Exception) {
            Log.e(TAG, "reserves failed", e)
        }
    }

    private fun setReserves(list: List<Reserve>, ruleList: List<Rule>) {
        reserveList = list
        rules = ruleList.associateBy { it.id }
        // 同じ番組の重複予約（isOverlap）は録画されないので、マークには使わない
        grid.reserves = list.filter { it.programId != null && !it.isOverlap }.associateBy { it.programId!! }
        refreshDetail?.invoke()
    }

    private fun update(errorText: String, action: () -> Unit) {
        val conflictsBefore = reserveList.filter { it.isConflict }.map { it.id }.toSet()
        worker.update(errorText, action) { loadReserves(conflictsBefore) }
    }

    /** [week]はルールの曜日。0は1回だけの予約 */
    private fun reserve(p: Program, week: Int = 0) {
        val channelId = columns[grid.cursorColumn].channelId
        update("予約できません") {
            try {
                if (week == 0) Api.addReserve(p.id) else addRepeatRule(channelId, p.name, p.startAt, p.endAt, week)
                Log.i(TAG, "reserved program=${p.id} week=$week")
            } catch (e: ReserveConflictException) {
                Log.i(TAG, "reserve conflict program=${p.id}")
                worker.post { showRejectedConflict(p) }
            }
        }
    }

    private fun showRejectedConflict(p: Program) {
        showMenu(
            "予約重複",
            listOf("はい" to { startActivity(ReserveListActivity.conflictIntent(this, p)) }, "いいえ" to {}),
            message = "チューナーが空いていないため予約できません。\n予約重複確認画面を表示しますか？",
        )
    }

    private fun editReserve(r: Reserve) = showReserveEdit(r, rules[r.ruleId]) { action ->
        update("予約を変更できません") {
            action()
            Log.i(TAG, "edited reserve=${r.id}")
        }
    }

    private fun showConflict(r: Reserve) {
        showMenu(
            "予約重複",
            listOf("はい" to { startActivity(ReserveListActivity.conflictIntent(this, r)) }, "いいえ" to {}),
            message = "予約が重複しています。\n予約が実行されない場合があります。\n予約重複確認画面を表示しますか？",
        )
    }

    // ----カーソルと表示範囲----

    private val repeatThrottle = KeyRepeatThrottle()

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || columns.isEmpty()) return super.dispatchKeyEvent(event)
        if (!repeatThrottle.accept(event)) return true
        val single = grid.channel != null
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> moveVertical(-1)
            KeyEvent.KEYCODE_DPAD_DOWN -> moveVertical(1)
            KeyEvent.KEYCODE_DPAD_LEFT -> if (single) moveDay(-1) else moveColumn(-1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (single) moveDay(1) else moveColumn(1)
            KeyEvent.KEYCODE_MEDIA_REWIND -> if (single) moveChannel(-1) else moveView(grid.viewTop - viewSpan)
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> if (single) moveChannel(1) else moveView(grid.viewTop + viewSpan)
            KeyEvent.KEYCODE_BACK -> if (single) showAllChannels() else return super.dispatchKeyEvent(event)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> cursorProgram()?.let { showDetail(it) }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> cursorProgram()?.let { p ->
                val r = grid.reserves[p.id]
                if (r == null) reserve(p) else editReserve(r)
            }
            KeyEvent.KEYCODE_MENU -> showSubmenu()
            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    /** 表示範囲の長さ（ms） */
    private val viewSpan get() = grid.mode.hours * HOUR

    private fun cursorProgram() = columns.getOrNull(grid.cursorColumn)?.programs?.getOrNull(grid.cursorIndex)

    private fun moveVertical(delta: Int) {
        val programs = columns[grid.cursorColumn].programs
        val index = grid.cursorIndex + delta
        if (index !in programs.indices) return
        grid.cursorIndex = index
        scrollTo(programs[index])
        cursorTime = maxOf(programs[index].startAt, cursorTop)
        render()
    }

    /** カーソルの列の表示範囲の上端 */
    private val cursorTop get() = grid.slotTop(grid.cursorSlot)

    /** 画面の端を越える場合は表示を1列送る。局は環状に並ぶ */
    private fun moveColumn(delta: Int) {
        val slot = grid.cursorSlot + delta
        if (slot in 0 until grid.mode.channels) grid.cursorSlot = slot else grid.offset = Math.floorMod(grid.offset + delta, columns.size)
        moveToCursorTime()
    }

    /** 1局表示で前後の局に替える。局は環状に並ぶ */
    private fun moveChannel(delta: Int) {
        grid.channel = Math.floorMod(grid.cursorColumn + delta, columns.size)
        showTitle()
        moveToCursorTime()
    }

    /** 1局表示で前後の日に移る。画面の端を越える場合は表示を1日送る。番組表の最初と最後の日で止まる */
    private fun moveDay(delta: Int) {
        val time = cursorTime + delta * DAY
        val programs = columns[grid.cursorColumn].programs
        if (time < rangeStart || time >= (programs.lastOrNull()?.endAt ?: 0)) return
        val slot = grid.cursorSlot + delta
        if (slot in 0 until grid.mode.channels) grid.cursorSlot = slot else grid.viewTop = clampTop(grid.viewTop + delta * DAY)
        cursorTime = time
        moveToCursorTime()
    }

    /** カーソルを[cursorTime]に放送中の番組に置く。番組の無い時刻では、次の番組に移る */
    private fun moveToCursorTime() {
        grid.cursorIndex = indexAt(grid.cursorColumn, cursorTime)
        val p = cursorProgram() ?: return render()
        if (cursorTime !in p.startAt until p.endAt) {
            scrollTo(p)
            cursorTime = maxOf(p.startAt, cursorTop)
        }
        render()
    }

    /** カーソルは同じ局で、表示範囲と同じだけ時刻を送った番組に置く */
    private fun moveView(top: Long) {
        val oldTop = grid.viewTop
        grid.viewTop = clampTop(top)
        cursorTime = (cursorTime + grid.viewTop - oldTop).coerceIn(cursorTop, cursorTop + viewSpan - 1)
        grid.cursorIndex = indexAt(grid.cursorColumn, cursorTime)
        render()
    }

    /** 1時間単位で送って[p]をカーソルの列の表示範囲に入れる。1局表示で表示範囲の下限より前に終わる番組は、前の日の列に移す */
    private fun scrollTo(p: Program) {
        while (grid.channel != null && grid.cursorSlot > 0 && p.endAt - grid.cursorSlot * DAY <= rangeStart) grid.cursorSlot--
        val shift = cursorTop - grid.viewTop
        val start = p.startAt - shift
        val end = p.endAt - shift
        var top = grid.viewTop
        if (end > top + viewSpan) top = maxOf(top, minOf(floorHour(start), floorHour(end - 1) + HOUR - viewSpan))
        if (start < top) top = floorHour(start)
        grid.viewTop = clampTop(top)
    }

    private fun clampTop(top: Long) = top.coerceIn(rangeStart, maxOf(rangeStart, floorHour(rangeEnd - 1) + HOUR - viewSpan))

    /** [time]に放送中の番組。無い場合は次の番組、次も無い場合は最後の番組 */
    private fun indexAt(column: Int, time: Long): Int {
        val programs = columns[column].programs
        return EpgGridView.firstEndingAfter(programs, time).coerceAtMost(programs.size - 1).coerceAtLeast(0)
    }

    /** 1局表示は列が日付で、左右キーで日を送るので、日付を移す項目を出さない */
    private fun showSubmenu() {
        showMenu("サブメニュー", if (grid.channel != null) listOf("表示日数切換" to { showDayCounts() }) else listOf(
            "前日" to { moveView(grid.viewTop - DAY) },
            "翌日" to { moveView(grid.viewTop + DAY) },
            "日付選択" to { showDates() },
            "1局番組表" to { showChannel() },
            "表示内容" to { showContents() },
            "表示チャンネル数" to { showChannelCounts() },
        ))
    }

    /** カーソルの局の1局表示に替える。カーソルは同じ番組に置く */
    private fun showChannel() {
        allMode = grid.mode
        allSlot = grid.cursorSlot
        grid.channel = grid.cursorColumn
        grid.cursorSlot = 0
        grid.mode = DAY_MODES.first { it.channels == prefs.getInt(KEY_DAYS, 7) }
        showGuide(channelKeys)
        showTitle()
        cursorProgram()?.let { scrollTo(it) }
        render()
    }

    /** 全局の表示に戻す。カーソルは同じ番組に置く */
    private fun showAllChannels() {
        val column = grid.cursorColumn
        val top = cursorTop
        grid.channel = null
        grid.mode = allMode
        grid.cursorSlot = allSlot
        grid.offset = Math.floorMod(column - allSlot, columns.size)
        grid.viewTop = clampTop(top)
        showGuide(allKeys)
        showTitle()
        cursorProgram()?.let { scrollTo(it) }
        render()
    }

    private fun showDayCounts() {
        showMenu("表示日数切換", DAY_MODES.map { mode -> "${mode.channels}日表示" to { setDays(mode) } }, focus = DAY_MODES.indexOf(grid.mode))
    }

    /** カーソルの日と時刻を保つ */
    private fun setDays(mode: EpgGridView.Mode) {
        prefs.edit().putInt(KEY_DAYS, mode.channels).apply()
        val slot = grid.cursorSlot.coerceAtMost(mode.channels - 1)
        grid.viewTop += (grid.cursorSlot - slot) * DAY
        grid.cursorSlot = slot
        grid.mode = mode
        moveView(grid.viewTop)
    }

    private fun showContents() {
        val choices = listOf(false to "設定チャンネル", true to "すべて")
        showMenu("表示内容", choices.map { (all, text) ->
            text to {
                if (all != showAll) {
                    prefs.edit().putBoolean(KEY_ALL, all).apply()
                    loadSchedule()
                }
            }
        }, focus = choices.indexOfFirst { it.first == showAll })
    }

    private fun showChannelCounts() {
        showMenu("表示チャンネル数", MODES.map { mode -> "${mode.channels}チャンネル表示" to { setMode(mode) } }, focus = MODES.indexOf(grid.mode))
    }

    /** カーソルの局と時刻を保つ */
    private fun setMode(mode: EpgGridView.Mode) {
        prefs.edit().putInt(KEY_CHANNELS, mode.channels).apply()
        val column = grid.cursorColumn
        grid.mode = mode
        grid.cursorSlot = grid.cursorSlot.coerceAtMost(mode.channels - 1)
        grid.offset = Math.floorMod(column - grid.cursorSlot, columns.size)
        moveView(grid.viewTop)
    }

    private fun showDates() {
        val timeOfDay = grid.viewTop - dayStart(grid.viewTop)
        showMenu("日付選択", days.map { day -> formatDate(day) to { moveView(day + timeOfDay) } }, focus = days.indexOf(dayStart(grid.viewTop)))
    }

    // ----番組内容と番組予約----

    private fun showDetail(p: Program) {
        val column = columns[grid.cursorColumn]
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
        // 放送の終わった番組でも、放送局の今の番組を映す
        val watchButton = button {
            dialog.dismiss()
            LiveActivity.start(this, column.channelId)
        }.apply { text = "今すぐ見る" }
        val reserveButton = button {
            val r = grid.reserves[p.id]
            if (r == null) confirmReserve(p, dialog) else editReserve(r)
        }.apply { setSelectable(true) }
        val buttons = LinearLayout(this).apply {
            listOf(watchButton, reserveButton).forEach {
                addView(it, LinearLayout.LayoutParams(dp(220), WRAP_CONTENT).apply { setMargins(dp(12), 0, dp(12), 0) })
            }
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFFFFFFFF.toInt(), 2, ROW_LINE_COLOR)
            setPadding(dp(24), dp(16), dp(24), dp(16))
            addView(label(17f).apply { text = "${formatPeriod(p.startAt, p.endAt)}  ${column.name}" })
            if (attributes.isNotEmpty()) addView(label(16f, MARK_GREY).apply { text = attributes.joinToString("　") })
            addView(label(20f).apply {
                text = programName(p.name)
                typeface = Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
            addView(View(this@EpgActivity).apply { setBackgroundColor(ROW_LINE_COLOR) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply { topMargin = dp(12) })
            addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = dp(12) })
            addView(buttons, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(12)
            })
        }
        val keys = listOfNotNull(
            Key.OK to "決定", (Key.LEFT_RIGHT to "項目選択").takeIf { p.startAt <= System.currentTimeMillis() },
            Key.UP_DOWN to "スクロール", Key.BACK to "戻る",
        )
        dialog.window?.setWindowAnimations(R.style.ScreenWindowAnimation)
        dialog.setContentView(screen(header(screenTitle("番組内容")), panel, keyGuide(*keys.toTypedArray())))
        refreshDetail = {
            reserveButton.text = if (grid.reserves[p.id] == null) "番組予約" else "予約修正"
            watchButton.setSelectable(p.startAt <= System.currentTimeMillis())
        }
        refreshDetail?.invoke()
        dialog.setOnDismissListener { refreshDetail = null }
        val repeatThrottle = KeyRepeatThrottle()
        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            if (!repeatThrottle.accept(event)) return@setOnKeyListener true
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> scroll.smoothScrollBy(0, -dp(120))
                KeyEvent.KEYCODE_DPAD_DOWN -> scroll.smoothScrollBy(0, dp(120))
                else -> return@setOnKeyListener false
            }
            true
        }
        dialog.show()
        (if (watchButton.isFocusable) watchButton else reserveButton).requestFocus()
    }

    private fun confirmReserve(p: Program, detail: Dialog) {
        fun reserveAndClose(week: Int) {
            detail.dismiss()
            reserve(p, week)
        }
        showMenu("番組予約", listOf(
            "この番組だけを予約する" to { reserveAndClose(0) },
            "毎週予約する" to { reserveAndClose(dayBit(p.startAt)) },
            "詳細設定へ" to { showReserveSettings("詳細設定", "予約を登録する", 0, dayBit(p.startAt)) { reserveAndClose(it) } },
        ), message = "この設定内容で番組予約しますか？", horizontal = false)
    }

    // ----表示----

    private fun buildViews() {
        // 日付が決まるまで、表示中の日のタブ1つ分の高さを取って隠す
        dayTabs = LinearLayout(this).apply {
            gravity = Gravity.BOTTOM
            visibility = View.INVISIBLE
            addView(dayTab().apply { setDayTabShown(true) })
        }
        periodText = label(17f).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFFDCDFE2.toInt())
            setPadding(dp(12), 0, dp(12), 0)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        infoText = label(17f).apply {
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(12), 0, dp(12), 0)
            text = "読み込み中"
        }
        val info = LinearLayout(this).apply {
            background = rounded(0xFFFFFFFF.toInt(), 0, ROW_LINE_COLOR)
            // 高さ固定。文字を変えるたびに画面全体を再レイアウトさせないため
            addView(periodText, LinearLayout.LayoutParams(dp(170), dp(INFO_HEIGHT_DP)))
            addView(infoText, LinearLayout.LayoutParams(0, dp(INFO_HEIGHT_DP), 1f))
        }
        grid = EpgGridView(this)
        MODES.firstOrNull { it.channels == prefs.getInt(KEY_CHANNELS, 0) }?.let { grid.mode = it }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(info, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(grid, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = dp(4) })
        }
        allKeys = keyGuide(
            Key.PLAY_PAUSE to "ワンタッチ予約", Key.REWIND to "前の時間帯", Key.FAST_FORWARD to "次の時間帯",
            Key.MENU to "サブメニュー", Key.BACK to "戻る", Key.OK to "番組内容",
        )
        channelKeys = keyGuide(
            Key.PLAY_PAUSE to "ワンタッチ予約", Key.REWIND to "前の局", Key.FAST_FORWARD to "次の局",
            Key.MENU to "サブメニュー", Key.BACK to "戻る", Key.OK to "番組内容",
        )
        remainingText = label(HEADER_TEXT_SP)
        titleText = screenTitle()
        showTitle()
        val head = header(LinearLayout(this).apply {
            gravity = Gravity.BOTTOM
            addView(titleText)
            addView(dayTabs, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(32) })
        }, remainingText)
        root = screen(head, content, allKeys)
        setContentView(root)
        // タブの下端を情報欄の上の枠線に重ね、表示中の日のタブが情報欄とつながって見えるようにする。文字は元の位置に残す
        (head.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin = -dp(1)
        head.translationZ = 1f
        (listOf(titleText) + (1 until head.childCount).map { head.getChildAt(it) }).forEach {
            (it.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin = dp(7)
        }
    }

    private fun dayTab() = label(HEADER_TEXT_SP).apply {
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(dp(1), 0, dp(1), 0) }
        maxLines = 1
    }

    private fun TextView.setDayTabShown(shown: Boolean) {
        typeface = if (shown) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        val face = GradientDrawable().apply {
            setColor(if (shown) 0xFFFFFFFF.toInt() else 0xFFDCDFE2.toInt())
            val r = dp(6).toFloat()
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setStroke(dp(1), ROW_LINE_COLOR)
        }
        // 表示中の日のタブは下の枠線をタブの外に出して描かない
        background = if (shown) InsetDrawable(face, 0, 0, 0, -dp(2)) else face
        if (shown) setPadding(dp(12), dp(7), dp(12), dp(5)) else setPadding(dp(8), dp(3), dp(8), dp(3))
    }

    /** 1局表示では局のロゴ・番号・名前を並べる */
    private fun showTitle() {
        val column = grid.channel?.let { columns[it] }
        titleText.text = if (column == null) "地上デジタル番組表" else SpannableStringBuilder("1局番組表　").apply {
            grid.logos[column.channelId]?.let { logo ->
                val height = titleText.paint.fontMetricsInt.let { it.descent - it.ascent }
                val drawable = BitmapDrawable(resources, logo).apply { setBounds(0, 0, height * logo.width / logo.height, height) }
                append(" ", ImageSpan(drawable), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                append(" ")
            }
            append("${column.number} ${column.name}")
        }
    }

    /** キーガイドは画面の最後の子。ポップアップは表示中のキーガイドを書き換えるので、文字を書き換えずに差し替える */
    private fun showGuide(keys: View) {
        root.removeViewAt(root.childCount - 1)
        root.addView(keys, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun render() {
        // 表示範囲の先頭が届く日だけを並べる。届く範囲は表示チャンネル数で変わる
        val reachable = generateSequence(dayStart(rangeStart)) { it + DAY }.takeWhile { it <= clampTop(rangeEnd) }.toList()
        if (reachable != days) {
            days = reachable
            dayTabs.removeAllViews()
            days.forEach { day -> dayTabs.addView(dayTab().apply { text = formatDateColored(day, "dE") }) }
            shownDay = 0
        }
        val day = dayStart(grid.viewTop)
        // タブを変えると画面全体を再レイアウトするので、日付が変わった時だけ
        if (day != shownDay) {
            shownDay = day
            days.forEachIndexed { i, d -> (dayTabs.getChildAt(i) as TextView).setDayTabShown(d == day) }
        }
        // 1局表示は列の見出しが日付なので、タブを隠す。見出しの高さを保つため、GONEにしない
        dayTabs.visibility = if (grid.channel == null) View.VISIBLE else View.INVISIBLE
        val p = cursorProgram()
        periodText.text = p?.let { TextUtils.concat(formatDateColored(it.startAt, "M月d日(E)"), "\n${formatTime(it.startAt)}～${formatTime(it.endAt)}") } ?: ""
        infoText.text = p?.let { program ->
            SpannableStringBuilder(programName(program.name)).apply {
                if (program.description.isNotBlank()) append("\n").append(program.description.take(INFO_DESCRIPTION_CHARS), ForegroundColorSpan(0xFF4A4E52.toInt()), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } ?: ""
        grid.update()
    }

    private fun dayStart(ms: Long) = Calendar.getInstance().apply {
        timeInMillis = floorHour(ms)
        set(Calendar.HOUR_OF_DAY, 0)
    }.timeInMillis

    companion object {
        private const val TAG = "Epg"
        private const val KEY_ALL = "show_all"
        private const val KEY_CHANNELS = "channels"
        private const val MINUTE = 60_000L

        /** 1局表示の表示日数 */
        private const val KEY_DAYS = "days"

        /** ARIBのgenre1 */
        private val GENRES = mapOf(
            0 to "ニュース／報道", 1 to "スポーツ", 2 to "情報／ワイドショー", 3 to "ドラマ", 4 to "音楽", 5 to "バラエティ",
            6 to "映画", 7 to "アニメ／特撮", 8 to "ドキュメンタリー／教養", 9 to "劇場／公演", 10 to "趣味／教育", 11 to "福祉",
        )

        /** ARIBの音声のcomponent_type。二か国語放送は主音声と副音声を別々のステレオESで送ることがあり、その場合は3になる。二か国語放送は番組名の[二]で見分ける */
        private val AUDIO_TYPES = mapOf(1 to "モノラル", 2 to "二重音声", 3 to "ステレオ", 9 to "5.1ch")

        // 1行分あれば足りる。全文だとキー操作のたびのレイアウトが重い
        private const val INFO_DESCRIPTION_CHARS = 60
        private const val INFO_HEIGHT_DP = 50
    }
}
