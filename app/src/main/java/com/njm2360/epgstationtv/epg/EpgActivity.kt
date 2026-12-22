package com.njm2360.epgstationtv.epg

import android.graphics.Color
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
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.njm2360.epgstationtv.data.*
import com.njm2360.epgstationtv.epg.EpgGridView.Companion.DAY_MODES
import com.njm2360.epgstationtv.epg.EpgGridView.Companion.DESCRIPTION_COLOR
import com.njm2360.epgstationtv.epg.EpgGridView.Companion.MODES
import com.njm2360.epgstationtv.live.LiveActivity
import com.njm2360.epgstationtv.reserve.ReserveControl
import com.njm2360.epgstationtv.ui.*
import java.io.IOException

class EpgActivity : AppCompatActivity() {

    private val worker = Worker(this, TAG)
    private val reserveControl = ReserveControl(this, worker, onChange = ::showReserves, onLoad = ::loadRemaining)
    private val prefs by lazy { getSharedPreferences("epg", MODE_PRIVATE) }

    /** 表示対象。trueは「すべて」で、同じ局のサブチャンネルも並べる */
    private val showAll get() = prefs.getBoolean(KEY_ALL, false)

    private var columns = emptyList<Column>()
    private var rangeStart = 0L
    private var rangeEnd = 0L

    /** 日付タブと日付選択に出す各日の0時 */
    private var days = emptyList<Long>()

    /** 左右キーの移り先を決める時刻 */
    private var cursorTime = 0L

    /** 1局表示に入る前の表示チャンネル数とカーソルの画面上の列。全局の表示に戻る時に使う */
    private lateinit var allMode: EpgGridView.Mode
    private var allSlot = 0

    private lateinit var grid: EpgGridView
    private lateinit var keys: KeyGuide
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
        if (columns.isNotEmpty()) worker.execute { reserveControl.load() }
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
            reserveControl.refreshDetail?.invoke()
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
        // 列を替えると、放送が始まった番組の開始の分を消すため番組表を描き直す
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
                    reserveControl.set(newReserves, newRules)
                    val now = System.currentTimeMillis()
                    grid.viewTop = start
                    grid.offset = 0
                    grid.cursorSlot = 0
                    cursorTime = now
                    grid.cursorIndex = indexAt(0, now)
                    render()
                    Log.i(TAG, "shown channels=${newColumns.size}")
                }
                loadLogos(newColumns)
            } catch (e: Exception) {
                worker.logError("load", e)
                worker.post { infoText.text = "番組表を取得できません" }
            }
        }
    }

    private fun showReserves() {
        grid.reserveColors = reserveControl.byProgram.mapValues { reserveControl.markColor(it.value) }
    }

    /** workerで呼ぶ */
    private fun loadLogos(columns: List<Column>) {
        val logos = Api.logos(columns)
        worker.post {
            grid.logos = logos
            showTitle()
        }
    }

    /** workerで呼ぶ */
    private fun loadRemaining() {
        val available = Api.storageAvailableOrNull()
        worker.post { remainingText.showRemaining(available) }
    }

    // ----カーソルと表示範囲----

    private val repeatThrottle = KeyRepeatThrottle()
    private val longPressMenu = LongPressMenu(this)

    override fun dispatchKeyEvent(keyEvent: KeyEvent): Boolean {
        val event = longPressMenu.translate(keyEvent) ?: return true
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.repeatCount == 0) playKeySound(event.keyCode)
        if (columns.isEmpty()) return super.dispatchKeyEvent(event)
        if (!repeatThrottle.accept(event)) return true
        val single = grid.channel != null
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> moveByKey(event) { moveVertical(-1) }

            KeyEvent.KEYCODE_DPAD_DOWN -> moveByKey(event) { moveVertical(1) }

            KeyEvent.KEYCODE_DPAD_LEFT -> moveByKey(event) { if (single) moveDay(-1) else moveColumn(-1) }

            KeyEvent.KEYCODE_DPAD_RIGHT -> moveByKey(event) { if (single) moveDay(1) else moveColumn(1) }

            KeyEvent.KEYCODE_MEDIA_REWIND -> moveByKey(event) { if (single) moveChannel(-1) else moveView(grid.viewTop - viewSpan) }

            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> moveByKey(event) { if (single) moveChannel(1) else moveView(grid.viewTop + viewSpan) }

            KeyEvent.KEYCODE_BACK -> if (single) showAllChannels() else return super.dispatchKeyEvent(event)

            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> cursorProgram()?.let {
                playKeySound(event.keyCode)
                showDetail(it)
            }

            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> cursorProgram()?.let { p ->
                playKeySound(event.keyCode)
                val r = reserveControl.byProgram[p.id]
                if (r == null) reserveControl.reserve(p, columns[grid.cursorColumn].channelId) else reserveControl.edit(r)
            }

            KeyEvent.KEYCODE_MENU -> {
                playKeySound(event.keyCode)
                showSubmenu()
            }

            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    /** [move]でカーソルか表示範囲が動いた場合だけ操作音を鳴らす */
    private fun moveByKey(event: KeyEvent, move: () -> Unit) {
        fun position() = listOf(grid.cursorColumn, grid.cursorSlot, grid.cursorIndex, grid.viewTop)
        val before = position()
        move()
        if (position() != before) playKeySound(event.keyCode)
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
        if (grid.isStripAtTop()) grid.viewTop = clampTop(grid.viewTop - HOUR)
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
        showMenu(
            "サブメニュー",
            if (grid.channel != null) {
                listOf("表示日数切換" to { showDayCounts() })
            } else {
                listOf(
                    "前日" to { moveView(grid.viewTop - DAY) },
                    "翌日" to { moveView(grid.viewTop + DAY) },
                    "日付選択" to { showDates() },
                    "チャンネル別表示" to { showChannel() },
                    "表示対象" to { showContents() },
                    "表示チャンネル数" to { showChannelCounts() }
                )
            }
        )
    }

    /** カーソルの局の1局表示に替える。カーソルは同じ番組に置く */
    private fun showChannel() {
        allMode = grid.mode
        allSlot = grid.cursorSlot
        grid.channel = grid.cursorColumn
        grid.cursorSlot = 0
        grid.mode = DAY_MODES.first { it.channels == prefs.getInt(KEY_DAYS, 7) }
        keys.keys = keyEntries()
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
        keys.keys = keyEntries()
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
        showMenu(
            "表示対象",
            choices.map { (all, text) ->
                text to {
                    if (all != showAll) {
                        prefs.edit().putBoolean(KEY_ALL, all).apply()
                        loadSchedule()
                    }
                }
            },
            focus = choices.indexOfFirst { it.first == showAll }
        )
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

    // ----番組内容----

    private fun showDetail(p: Program) {
        val column = columns[grid.cursorColumn]
        // 放送の終わった番組でも、放送局の今の番組を映す
        reserveControl.showDetail(p, column) { LiveActivity.start(this, column.channelId) }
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
            setBackgroundColor(DATE_BACKGROUND_COLOR)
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
            background = rounded(Color.WHITE, 0, ROW_LINE_COLOR)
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
        keys = KeyGuide(this, keyEntries())
        remainingText = label(HEADER_TEXT_SP)
        titleText = screenTitle()
        showTitle()
        val head = header(
            LinearLayout(this).apply {
                gravity = Gravity.BOTTOM
                addView(titleText)
                addView(dayTabs, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(32) })
            },
            remainingText
        )
        setContentView(screen(head, content, keys))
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
            setColor(if (shown) Color.WHITE else DATE_BACKGROUND_COLOR)
            val r = dp(6).toFloat()
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setStroke(dp(1), ROW_LINE_COLOR)
        }
        // 表示中の日のタブは下の枠線をタブの外に出して描かない
        background = if (shown) InsetDrawable(face, 0, 0, 0, -dp(2)) else face
        // 8日分のタブがHDD残量の左に収まる幅にする
        if (shown) setPadding(dp(12), dp(7), dp(12), dp(5)) else setPadding(dp(4), dp(3), dp(4), dp(3))
    }

    /** 1局表示では局のロゴ・番号・名前を並べる */
    private fun showTitle() {
        val column = grid.channel?.let { columns[it] }
        titleText.text = if (column == null) {
            "地上デジタル番組表"
        } else {
            SpannableStringBuilder("チャンネル別表示　").apply {
                grid.logos[column.channelId]?.let { logo ->
                    val height = titleText.paint.fontMetricsInt.let { it.descent - it.ascent }
                    val drawable = BitmapDrawable(resources, logo).apply { setBounds(0, 0, height * logo.width / logo.height, height) }
                    append(" ", ImageSpan(drawable), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    append(" ")
                }
                append("${column.number} ${column.name}")
            }
        }
    }

    /** 早戻し・早送りキーの動作は、1局表示で変わる */
    private fun keyEntries(): KeyEntries {
        val isSingle = grid.channel != null
        return listOf(
            Key.PLAY_PAUSE to "ワンタッチ予約",
            Key.REWIND to if (isSingle) "前の局" else "前の時間帯",
            Key.FAST_FORWARD to if (isSingle) "次の局" else "次の時間帯",
            submenuKey,
            Key.BACK to "戻る",
            Key.OK to "番組内容"
        )
    }

    private fun render() {
        // 表示範囲の先頭が届く日だけを並べる。届く範囲は表示チャンネル数で変わる
        val reachable = generateSequence(dayStart(rangeStart)) { it + DAY }.takeWhile { it <= clampTop(rangeEnd) }.toList()
        if (reachable != days) {
            days = reachable
            dayTabs.removeAllViews()
            repeat(days.size) { dayTabs.addView(dayTab()) }
            shownDay = 0
        }
        val day = dayStart(grid.viewTop)
        // タブを変えると画面全体を再レイアウトするので、日付が変わった時だけ
        if (day != shownDay) {
            shownDay = day
            days.forEachIndexed { i, d ->
                (dayTabs.getChildAt(i) as TextView).apply {
                    text = formatDateColored(d, if (d == day) "M/d(E)" else "d(E)")
                    setDayTabShown(d == day)
                }
            }
        }
        // 1局表示は列の見出しが日付なので、タブを隠す。見出しの高さを保つため、GONEにしない
        dayTabs.visibility = if (grid.channel == null) View.VISIBLE else View.INVISIBLE
        val p = cursorProgram()
        periodText.text = p?.let { formatPeriodLines(it.startAt, it.endAt) } ?: ""
        infoText.text = p?.let { program ->
            SpannableStringBuilder(programName(program.name)).apply {
                if (program.description.isNotBlank()) append("\n").append(program.description.take(INFO_DESCRIPTION_CHARS), ForegroundColorSpan(DESCRIPTION_COLOR), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } ?: ""
        grid.update()
    }

    companion object {
        private const val TAG = "Epg"
        private const val KEY_ALL = "show_all"
        private const val KEY_CHANNELS = "channels"

        /** 1局表示の表示日数 */
        private const val KEY_DAYS = "days"

        // 1行分あれば足りる。全文だとキー操作のたびのレイアウトが重い
        private const val INFO_DESCRIPTION_CHARS = 60
        private const val INFO_HEIGHT_DP = 50

        /** 番組の日時の欄と、表示中でない日のタブ */
        private const val DATE_BACKGROUND_COLOR = 0xFFDCDFE2.toInt()
    }
}
