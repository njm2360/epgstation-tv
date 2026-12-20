package com.njm2360.epgstationtv

import android.app.Dialog
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.njm2360.epgstationtv.EpgGridView.Companion.HOUR
import com.njm2360.epgstationtv.EpgGridView.Companion.HOURS
import java.io.IOException
import java.util.Calendar

class EpgActivity : AppCompatActivity() {

    private val worker = Worker(this, TAG)

    private var columns = emptyList<Column>()
    private var reserveList = emptyList<Reserve>()
    private var rules = emptyMap<Int, Rule>()
    private var rangeStart = 0L
    private var rangeEnd = 0L

    /** 左右キーの移り先を決める時刻 */
    private var cursorTime = 0L

    /** 開いている番組内容のボタンを予約状態に合わせる */
    private var refreshDetail: (() -> Unit)? = null

    private lateinit var grid: EpgGridView
    private lateinit var dayTabs: LinearLayout
    private lateinit var prevDayTab: TextView
    private lateinit var dayTab: TextView
    private lateinit var nextDayTab: TextView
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
    }

    private fun loadSchedule() {
        // EPGStationは終了した番組を返さないので、時間帯は現在時刻の正時から始める
        val start = floorHour(System.currentTimeMillis())
        worker.execute {
            try {
                // EPGStationは番組情報を持つ範囲だけを返す
                val newColumns = Api.schedules(start, start + 9 * DAY)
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
                    grid.cursorColumn = 0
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
        val logos = columns.mapNotNull { column ->
            try {
                Api.logo(column.channelId)?.let { column.channelId to it }
            } catch (e: Exception) {
                Log.w(TAG, "logo ${column.channelId}: ${e.message}")
                null
            }
        }.toMap()
        worker.post {
            grid.logos = logos
            grid.invalidate()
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
        grid.invalidate()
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

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || columns.isEmpty()) return super.dispatchKeyEvent(event)
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> moveVertical(-1)
            KeyEvent.KEYCODE_DPAD_DOWN -> moveVertical(1)
            KeyEvent.KEYCODE_DPAD_LEFT -> moveColumn(grid.cursorColumn - 1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> moveColumn(grid.cursorColumn + 1)
            KeyEvent.KEYCODE_MEDIA_REWIND -> moveView(grid.viewTop - HOURS * HOUR)
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> moveView(grid.viewTop + HOURS * HOUR)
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

    private fun cursorProgram() = columns.getOrNull(grid.cursorColumn)?.programs?.getOrNull(grid.cursorIndex)

    private fun moveVertical(delta: Int) {
        val programs = columns[grid.cursorColumn].programs
        val index = grid.cursorIndex + delta
        if (index !in programs.indices) return
        grid.cursorIndex = index
        scrollTo(programs[index])
        cursorTime = maxOf(programs[index].startAt, grid.viewTop)
        render()
    }

    private fun moveColumn(target: Int) {
        val column = Math.floorMod(target, columns.size)
        grid.cursorColumn = column
        grid.cursorIndex = indexAt(column, cursorTime)
        val p = cursorProgram() ?: return render()
        // 番組の無い時刻では、次の番組に移る
        if (cursorTime !in p.startAt until p.endAt) {
            scrollTo(p)
            cursorTime = maxOf(p.startAt, grid.viewTop)
        }
        render()
    }

    /** カーソルは同じ局で、表示範囲と同じだけ時刻を送った番組に置く */
    private fun moveView(top: Long) {
        val oldTop = grid.viewTop
        grid.viewTop = clampTop(top)
        cursorTime = (cursorTime + grid.viewTop - oldTop).coerceIn(grid.viewTop, grid.viewTop + HOURS * HOUR - 1)
        grid.cursorIndex = indexAt(grid.cursorColumn, cursorTime)
        render()
    }

    /** 1時間単位で送って[p]を表示範囲に入れる */
    private fun scrollTo(p: Program) {
        var top = grid.viewTop
        if (p.endAt > top + HOURS * HOUR) top = maxOf(top, minOf(floorHour(p.startAt), floorHour(p.endAt - 1) + HOUR - HOURS * HOUR))
        if (p.startAt < top) top = floorHour(p.startAt)
        grid.viewTop = clampTop(top)
    }

    private fun clampTop(top: Long) = top.coerceIn(rangeStart, maxOf(rangeStart, floorHour(rangeEnd - 1) + HOUR - HOURS * HOUR))

    /** [time]に放送中の番組。無い場合は次の番組、次も無い場合は最後の番組 */
    private fun indexAt(column: Int, time: Long): Int {
        val programs = columns[column].programs
        return EpgGridView.firstEndingAfter(programs, time).coerceAtMost(programs.size - 1).coerceAtLeast(0)
    }

    private fun showSubmenu() {
        showMenu("サブメニュー", listOf(
            "前日" to { moveView(grid.viewTop - DAY) },
            "翌日" to { moveView(grid.viewTop + DAY) },
            "日付選択" to { showDates() },
        ))
    }

    private fun showDates() {
        val days = generateSequence(dayStart(rangeStart)) { it + DAY }.takeWhile { it < rangeEnd }.toList()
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
        val button = label(20f).apply {
            background = rounded(CURSOR_COLOR, 4, ROW_LINE_COLOR)
            setPadding(dp(40), dp(8), dp(40), dp(8))
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFFFFFFFF.toInt(), 2, ROW_LINE_COLOR)
            setPadding(dp(24), dp(16), dp(24), dp(16))
            addView(label(17f).apply { text = "${formatPeriod(p.startAt, p.endAt)}  ${column.name}" })
            if (attributes.isNotEmpty()) addView(label(16f, MARK_GREY).apply { text = attributes.joinToString("　") })
            addView(label(20f).apply {
                text = p.name
                typeface = Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
            addView(View(this@EpgActivity).apply { setBackgroundColor(ROW_LINE_COLOR) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply { topMargin = dp(12) })
            addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = dp(12) })
            addView(button, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(12)
            })
        }
        val dialog = Dialog(this, android.R.style.Theme_NoTitleBar_Fullscreen)
        dialog.setContentView(screen(header(screenTitle("番組内容")), panel, keyGuide(Key.OK to "決定", Key.UP_DOWN to "スクロール", Key.BACK to "戻る")))
        refreshDetail = { button.text = if (grid.reserves[p.id] == null) "番組予約" else "予約修正" }
        refreshDetail?.invoke()
        dialog.setOnDismissListener { refreshDetail = null }
        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> scroll.smoothScrollBy(0, -dp(120))
                KeyEvent.KEYCODE_DPAD_DOWN -> scroll.smoothScrollBy(0, dp(120))
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    val r = grid.reserves[p.id]
                    if (r == null) confirmReserve(p, dialog) else editReserve(r)
                }
                else -> return@setOnKeyListener false
            }
            true
        }
        dialog.show()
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
        fun tab(sizeSp: Float, color: Int) = label(sizeSp).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFFFFFFFF.toInt(), color)).apply {
                val r = dp(6).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(dp(1), ROW_LINE_COLOR)
            }
            setPadding(dp(12), dp(3), dp(12), dp(3))
        }
        prevDayTab = tab(HEADER_TEXT_SP, 0xFFCDD0D4.toInt())
        dayTab = tab(20f, 0xFFEDEEF0.toInt()).apply { setPadding(dp(24), dp(4), dp(24), dp(4)) }
        nextDayTab = tab(HEADER_TEXT_SP, 0xFFCDD0D4.toInt())
        // 日付が決まるまで場所だけ取って隠す
        dayTabs = LinearLayout(this).apply {
            gravity = Gravity.BOTTOM
            visibility = View.INVISIBLE
            addView(prevDayTab)
            addView(dayTab, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(dp(4), 0, dp(4), 0) })
            addView(nextDayTab)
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
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(info, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(grid, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = dp(4) })
        }
        val keys = keyGuide(
            Key.PLAY_PAUSE to "ワンタッチ予約", Key.REWIND to "前の時間帯", Key.FAST_FORWARD to "次の時間帯",
            Key.MENU to "サブメニュー", Key.BACK to "戻る", Key.OK to "番組内容",
        )
        remainingText = label(HEADER_TEXT_SP)
        setContentView(screen(header(LinearLayout(this).apply {
            gravity = Gravity.BOTTOM
            addView(screenTitle("地上デジタル番組表"))
            addView(dayTabs, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(48) })
        }, remainingText), content, keys))
    }

    private fun render() {
        val day = dayStart(grid.viewTop)
        // 文字を変えると画面全体を再レイアウトするので、日付が変わった時だけ
        if (day != shownDay) {
            shownDay = day
            dayTab.text = formatDateColored(day)
            prevDayTab.text = formatDateColored(day - DAY, "d(E)")
            nextDayTab.text = formatDateColored(day + DAY, "d(E)")
            prevDayTab.visibility = if (day > rangeStart) View.VISIBLE else View.INVISIBLE
            nextDayTab.visibility = if (day + DAY < rangeEnd) View.VISIBLE else View.INVISIBLE
            dayTabs.visibility = View.VISIBLE
        }
        val p = cursorProgram()
        periodText.text = p?.let { TextUtils.concat(formatDateColored(it.startAt, "M月d日(E)"), "\n${formatTime(it.startAt)}～${formatTime(it.endAt)}") } ?: ""
        infoText.text = p?.let { program ->
            SpannableStringBuilder(program.name).apply {
                if (program.description.isNotBlank()) append("\n").append(program.description.take(INFO_DESCRIPTION_CHARS), ForegroundColorSpan(0xFF4A4E52.toInt()), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } ?: ""
        grid.invalidate()
    }

    private fun dayStart(ms: Long) = Calendar.getInstance().apply {
        timeInMillis = floorHour(ms)
        set(Calendar.HOUR_OF_DAY, 0)
    }.timeInMillis

    companion object {
        private const val TAG = "Epg"
        private const val DAY = 24 * HOUR

        /** ARIBのgenre1 */
        private val GENRES = mapOf(
            0 to "ニュース／報道", 1 to "スポーツ", 2 to "情報／ワイドショー", 3 to "ドラマ", 4 to "音楽", 5 to "バラエティ",
            6 to "映画", 7 to "アニメ／特撮", 8 to "ドキュメンタリー／教養", 9 to "劇場／公演", 10 to "趣味／教育", 11 to "福祉",
        )

        /** ARIBの音声のcomponent_type。EPGStationは二重音声の番組も3（ステレオ）で返すことがある。二重音声は番組名の[二]で見分ける */
        private val AUDIO_TYPES = mapOf(1 to "モノラル", 2 to "二重音声", 3 to "ステレオ", 9 to "5.1ch")

        // 1行分あれば足りる。全文だとキー操作のたびのレイアウトが重い
        private const val INFO_DESCRIPTION_CHARS = 60
        private const val INFO_HEIGHT_DP = 50
    }
}
