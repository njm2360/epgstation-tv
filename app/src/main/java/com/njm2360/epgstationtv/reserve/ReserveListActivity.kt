package com.njm2360.epgstationtv.reserve

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.njm2360.epgstationtv.data.*
import com.njm2360.epgstationtv.ui.*
import java.util.Calendar

/** 予約一覧。毎週一覧と予約重複確認も同じ行の形で並べる */
class ReserveListActivity : AppCompatActivity() {

    private enum class Mode(val title: String) { LIST("予約一覧"), WEEKLY("毎週一覧"), CONFLICT("予約重複確認") }

    private class RowViews(
        override val root: LinearLayout,
        val bar: View,
        val dateTime: TextView,
        val channel: TextView,
        val name: TextView,
        val repeatMark: TextView,
        val statusMark: TextView,
        val methodMark: TextView
    ) : PagedRowViews

    /** [reserve]は予約が0件の毎週予約の行ではnull。[repeatRule]は予約一覧の毎週予約の行だけ。日時と番組名は表示用で、予約の値とは限らない。[conflict]は重複している予約 */
    private class Row(
        val reserve: Reserve?,
        val repeatRule: Rule?,
        val channelId: Long,
        val startAt: Long,
        val endAt: Long,
        val name: String,
        val seriesEnd: Boolean = false,
        val conflict: Reserve? = null
    ) : PagedRow {
        constructor(r: Reserve) : this(r, null, r.channelId, r.startAt, r.endAt, r.name, conflict = r.takeIf { it.isConflict })

        /** 毎週予約の行。[reserves]は開始日時順。先の回だけが重複していても重複とする。どの回かは毎週一覧で分かる */
        constructor(reserves: List<Reserve>, repeatRule: Rule) : this(
            reserves[0],
            repeatRule,
            reserves[0].channelId,
            reserves[0].startAt,
            reserves[0].endAt,
            reserves[0].name,
            conflict = reserves.firstOrNull { it.isConflict }
        )

        override val key get() = repeatRule?.let { "rule${it.id}" } ?: reserveKey(reserve!!.id)
    }

    private val worker = Worker(this, TAG)

    private lateinit var mode: Mode

    /** 毎週一覧ではルール、予約重複確認では選んだ予約のID */
    private var targetId = 0

    /** 予約重複確認で並べる時間帯。選んだ予約を取り消した後も同じ時間帯を並べる */
    private var conflictStart = 0L
    private var conflictEnd = 0L

    /** 予約できなかった番組。予約し直せたら0にする */
    private var refusedProgramId = 0L

    private var channels = emptyMap<Long, Channel>()
    private var reserves = emptyList<Reserve>()
    private var rules = emptyMap<Int, Rule>()
    private val repeatThrottle = KeyRepeatThrottle()
    private val longPressMenu = LongPressMenu(this)

    private lateinit var remainingText: TextView
    private lateinit var titleText: TextView
    private lateinit var list: PagedList<Row, RowViews>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mode = Mode.valueOf(intent.getStringExtra(EXTRA_MODE) ?: Mode.LIST.name)
        targetId = intent.getIntExtra(EXTRA_ID, 0)
        conflictStart = intent.getLongExtra(EXTRA_START, 0L)
        conflictEnd = intent.getLongExtra(EXTRA_END, 0L)
        refusedProgramId = intent.getLongExtra(EXTRA_PROGRAM_ID, 0L)
        buildViews()
    }

    override fun onResume() {
        super.onResume()
        // 毎週一覧と予約重複確認で変えた予約を反映する
        load()
    }

    /** [before]は予約を変える前の一覧で、ある場合は新たに重複になった予約を知らせる */
    private fun load(before: List<Reserve>? = null) {
        worker.execute {
            try {
                val newChannels = channels.ifEmpty { Api.channels() }
                val newReserves = Api.reserves().filter { !it.isOverlap }.sortedBy { it.startAt }
                val newRules = Api.rules().associateBy { it.id }
                val newRows = when (mode) {
                    Mode.LIST -> listRows(newReserves, newRules)
                    Mode.WEEKLY -> newReserves.filter { it.ruleId == targetId }.map { Row(it) }
                    Mode.CONFLICT -> newReserves.filter { it.startAt < conflictEnd && it.endAt > conflictStart }.map { Row(it) }
                }
                val available = Api.storageAvailableOrNull()
                worker.post {
                    remainingText.showRemaining(available)
                    channels = newChannels
                    reserves = newReserves
                    rules = newRules
                    val cursorKey = list.current?.key ?: if (mode == Mode.CONFLICT) reserveKey(targetId) else null
                    // 予約の種類や時刻を変えると予約が作り直されて行のキーが変わるので、新しくできた行にカーソルを移す
                    val isReplaced = before != null && newRows.none { it.key == cursorKey }
                    list.setRows(newRows, if (isReplaced) (newRows.map { it.key } - list.rows.map { it.key }).firstOrNull() else cursorKey)
                    render()
                    Log.i(TAG, "shown rows=${newRows.size}")
                    if (before != null) showNewConflict(before, newReserves)
                }
            } catch (e: Exception) {
                worker.logError("load", e)
                worker.post { list.showMessage("予約一覧を取得できません") }
            }
        }
    }

    /** 毎週予約は1件1行で次の回を出す。おまかせ予約は回ごとに1行。workerで呼ぶ */
    private fun listRows(reserves: List<Reserve>, rules: Map<Int, Rule>): List<Row> {
        fun repeatRule(r: Reserve) = rules[r.ruleId]?.takeIf { ReserveType.of(it).isRepeat }
        val (repeat, others) = reserves.partition { repeatRule(it) != null }
        // reservesは開始日時順なので、ルールごとの先頭が次の回
        val byRule = repeat.groupBy { it.ruleId }
        val nextRows = byRule.values.map { Row(it, repeatRule(it.first())!!) }
        // EPGStationは時刻指定のルールの予約を番組表と関係なく作るので、0件になるのは番組で探す毎週予約だけ
        val emptyRows = rules.values.filter { it.enable && it.repeatHour != null && it.id !in byRule }.map { emptyRuleRow(it) }
        return (emptyRows + nextRows + others.map { Row(it) }).sortedBy { it.startAt }
    }

    /** 番組表に一致する番組が無い毎週予約。最後に録画した回の番組名と時刻を、次の回の日付で出す。workerで呼ぶ */
    private fun emptyRuleRow(rule: Rule): Row {
        val slot = nextRuleTime(rule)
        val last = Api.lastRecorded(rule.id) ?: return Row(null, rule, rule.channelId!!, slot, slot + HOUR, rule.keyword)
        // 追従で0時をまたいだ回でも日付がずれないよう、登録した時刻に最も近い同じ時刻にする
        val shift = Math.floorMod(last.startAt - slot + DAY / 2, DAY) - DAY / 2
        val start = slot + shift
        return Row(null, rule, rule.channelId!!, start, start + last.endAt - last.startAt, last.name, last.isFinalEpisode)
    }

    /** 登録した曜日と時刻のうち、現在時刻より後の最初の日時 */
    private fun nextRuleTime(rule: Rule): Long {
        val now = System.currentTimeMillis()
        val c = Calendar.getInstance().apply {
            timeInMillis = floorHour(now)
            set(Calendar.HOUR_OF_DAY, rule.repeatHour!!)
        }
        repeat(8) { if (c.timeInMillis <= now || rule.week and dayBit(c.timeInMillis) == 0) c.add(Calendar.DAY_OF_MONTH, 1) }
        return c.timeInMillis
    }

    override fun dispatchKeyEvent(keyEvent: KeyEvent): Boolean {
        // サブメニューは予約一覧だけにある
        val event = if (mode == Mode.LIST) longPressMenu.translate(keyEvent) ?: return true else keyEvent
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        if (!repeatThrottle.accept(event)) return true
        if (list.handleKey(event, ::render)) return true
        val row = list.current
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> select(row ?: return true)

            KeyEvent.KEYCODE_MENU -> if (mode == Mode.LIST && row != null) showSubmenu(row) else return true

            KeyEvent.KEYCODE_BACK -> {
                playKeySound(event.keyCode)
                return super.dispatchKeyEvent(event)
            }

            else -> return super.dispatchKeyEvent(event)
        }
        playKeySound(event.keyCode)
        return true
    }

    private fun typeOf(row: Row) = row.repeatRule?.let { ReserveType.of(it) } ?: ReserveType.of(row.reserve!!, rules[row.reserve.ruleId])

    /** 時刻指定の予約とルールは番組を持たない */
    private fun isTimeSpecified(row: Row) = row.reserve != null && row.reserve.programId == null

    /** 毎週予約が、登録した時間帯の外へ移った番組に追従したか */
    private fun isTimeChanged(r: Reserve): Boolean {
        val hour = rules[r.ruleId]?.repeatHour ?: return false
        return Calendar.getInstance().apply { timeInMillis = r.startAt }.get(Calendar.HOUR_OF_DAY) != hour
    }

    private fun select(row: Row) {
        val rule = row.repeatRule
        val r = row.reserve
        val run = ::update
        val change = changeAction(r, rule ?: rules[r?.ruleId], worker, run)
        val stop = r?.takeIf { it.isRecordingAt(System.currentTimeMillis()) }?.let { stopItem(it, run) }
        val conflict = row.conflict?.takeIf { stop == null }?.let { "予約重複確認" to { startActivity(conflictIntent(this, it)) } }
        if (rule != null) {
            return showMenu(
                null,
                listOfNotNull(
                    conflict,
                    stop ?: ("修正" to change!!),
                    "毎週一覧" to { startActivity(screenIntent(this, Mode.WEEKLY, rule.id)) }
                )
            )
        }
        r!!
        when {
            mode == Mode.LIST -> {
                val edit = { showReserveEdit(r, rules[r.ruleId], worker, run) }
                if (change == null && conflict == null) edit() else showMenu(null, listOfNotNull(conflict, stop ?: ("修正" to (change ?: edit))))
            }

            mode == Mode.WEEKLY && r.isConflict -> startActivity(conflictIntent(this, r))

            mode == Mode.WEEKLY -> showMenu(null, listOf(stop ?: skipItem(r, run)))

            else -> {
                val type = typeOf(row)
                showMenu(
                    "予約修正",
                    if (stop != null) {
                        listOf(stop)
                    } else {
                        listOfNotNull(
                            change?.let { "修正" to it },
                            // ルールの予約をその回だけ止める項目は「予約実行切」
                            ("取り消し" to { confirmCancel(r.name) { update { Api.deleteReserve(r.id) } } }).takeIf { r.ruleId == null },
                            r.ruleId?.let { skipItem(r, run) }
                        )
                    },
                    message = reserveSummary(r, type)
                )
            }
        }
    }

    private fun showSubmenu(row: Row) {
        val r = row.reserve
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (r != null) {
            items += "番組内容" to {
                showDescription(r.name, "${formatPeriod(r.startAt, r.endAt)}  ${channels[r.channelId]?.name.orEmpty()}", r.description, r.extended)
            }
        }
        if (r != null && r.isRecordingAt(System.currentTimeMillis())) {
            items += stopItem(r, ::update)
        } else {
            if (r?.ruleId != null) items += skipItem(r, ::update)
            // おまかせ予約は1回ごとにしか止められないので、予約実行切だけにする
            if (typeOf(row) != ReserveType.AUTO) {
                items += "予約取り消し" to {
                    confirmCancel(cancelName(row.name, typeOf(row), row.repeatRule)) {
                        update { if (r == null) Api.disableRule(row.repeatRule!!.id) else cancelReserve(r, typeOf(row)) }
                    }
                }
            }
        }
        showMenu("サブメニュー", items)
    }

    private fun update(action: () -> Unit) {
        val before = reserves
        worker.updateReserves(this, "予約を変更できません", {
            action()
            if (refusedProgramId != 0L) reserveRefused()
        }, { load(before) })
    }

    /** 予約できなかった番組を予約し直す。チューナーが空くかはEPGStationが判断するので、空いていない場合は次の変更で再び試す。workerで呼ぶ */
    private fun reserveRefused() {
        val text = try {
            Api.addReserve(refusedProgramId)
            refusedProgramId = 0L
            "「${intent.getStringExtra(EXTRA_NAME)}」を予約しました"
        } catch (e: ReserveConflictException) {
            return
        } catch (e: Exception) {
            worker.logError("retry reserve", e)
            "予約できません"
        }
        worker.post { toast(text) }
    }

    // ----表示----

    private fun buildViews() {
        remainingText = label(HEADER_TEXT_SP)
        val note = if (mode != Mode.CONFLICT) {
            null
        } else {
            label(17f).apply {
                // 予約できなかった番組は一覧に無いので、番組を文で示す
                val target = if (targetId == 0) TextUtils.concat("${formatReservePeriod(conflictStart, conflictEnd)}の「", programName(intent.getStringExtra(EXTRA_NAME).orEmpty()), "」") else "選択中の予約"
                text = TextUtils.concat(target, "と時間帯が重なる予約を表示しています。\n「重複」が付いた予約は、一部またはすべてが録画できません。重複を解消するには、いずれかの予約を取り消してください。")
                linePitch(22)
                setPadding(dp(8), 0, 0, dp(8))
            }
        }
        // 予約重複確認は上の文に番組名が入ると5行になる場合がある
        val pageSize = if (mode == Mode.CONFLICT) 6 else 8
        list = PagedList(this, pageSize, "予約がありません", ::buildRow, ::drawFocus, ::bindRow, note)
        val keys = if (mode == Mode.LIST) {
            keyGuide(
                Key.OK to "決定",
                Key.REWIND to "前ページ",
                Key.FAST_FORWARD to "次ページ",
                submenuKey,
                Key.BACK to "戻る"
            )
        } else {
            keyGuide(Key.OK to "決定", Key.REWIND to "前ページ", Key.BACK to "戻る", Key.FAST_FORWARD to "次ページ")
        }
        titleText = screenTitle(mode.title)
        setContentView(screen(header(titleText, remainingText), list.view, keys))
        list.showMessage("読み込み中")
    }

    private fun buildRow(): RowViews {
        fun separator() = View(this).apply { setBackgroundColor(ROW_LINE_COLOR) }

        fun twoLines(widthDp: Int) = label(17f).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            linePitch(19)
            layoutParams = LinearLayout.LayoutParams(dp(widthDp), MATCH_PARENT)
        }

        fun markLabel() = label(16f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            linePitch(17)
            layoutParams = LinearLayout.LayoutParams(dp(MARK_WIDTH_DP), dp(36)).apply { leftMargin = dp(6) }
        }
        val dateTime = twoLines(150)
        val channel = twoLines(72)
        val name = label(17f).apply {
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 2
            linePitch(19)
            ellipsize = TextUtils.TruncateAt.END
        }
        val repeatMark = markLabel()
        val statusMark = markLabel()
        val methodMark = markLabel()
        val bar = View(this)
        val root = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(44)).apply { bottomMargin = dp(3) }
            addView(bar, LinearLayout.LayoutParams(dp(8), MATCH_PARENT))
            addView(dateTime)
            addView(separator(), LinearLayout.LayoutParams(dp(1), MATCH_PARENT))
            addView(channel)
            addView(separator(), LinearLayout.LayoutParams(dp(1), MATCH_PARENT))
            addView(name, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { setMargins(dp(12), 0, dp(6), 0) })
            addView(repeatMark)
            addView(statusMark)
            addView(methodMark)
        }
        return RowViews(root, bar, dateTime, channel, name, repeatMark, statusMark, methodMark)
    }

    private fun render() {
        if (mode == Mode.LIST) titleText.text = "${mode.title}(${list.rows.size})"
        if (mode == Mode.WEEKLY) rules[targetId]?.let { titleText.text = "${mode.title}　${it.keyword}" }
        list.render()
    }

    private fun drawFocus(rowViews: List<RowViews>, values: FloatArray) = rowViews.forEachIndexed { i, views -> views.root.setBackgroundColor(blendColor(ROW_COLOR, CURSOR_COLOR, values[i])) }

    private fun bindRow(views: RowViews, row: Row) {
        views.bar.setBackgroundColor(if (mode == Mode.CONFLICT && row.reserve?.id == targetId) MARK_BLUE else 0xFF3C4044.toInt())
        views.dateTime.text = formatPeriodLines(row.startAt, row.endAt)
        views.channel.text = "$BROADCAST_LABEL\n${channels[row.channelId]?.number.orEmpty()}"
        views.name.text = programName(row.name)
        val type = typeOf(row)
        setMark(views.repeatMark, type.mark, MARK_BLUE)
        val r = row.reserve
        val now = System.currentTimeMillis()
        when {
            r == null -> setMark(views.statusMark, "番組\nなし", MARK_GREY)
            r.isMissedAt(now) -> setMark(views.statusMark, "未実行", MARK_GREY)
            r.isRecordingAt(now) -> setMark(views.statusMark, "●", Color.TRANSPARENT, MARK_RED)
            r.isSkip -> setMark(views.statusMark, "予約\n実行切", MARK_GREY)
            row.conflict != null -> setMark(views.statusMark, "重複", MARK_RED)
            isTimeChanged(r) -> setMark(views.statusMark, "変更\n可", MARK_BLUE)
            else -> setMark(views.statusMark, "録画\n可能", MARK_BLUE)
        }
        when {
            row.seriesEnd -> setMark(views.methodMark, "シリーズ\n終了", MARK_RED)
            isTimeSpecified(row) -> setMark(views.methodMark, "時間\n指定", MARK_BLUE)
            type == ReserveType.AUTO -> setMark(views.methodMark, "おまかせ\n予約", MARK_BLUE)
            else -> setMark(views.methodMark, "番組\n予約", MARK_BLUE)
        }
    }

    /** [text]が空の場合は欄を空ける。四角に入らない文字は横に縮める */
    private fun setMark(view: TextView, text: String, color: Int, textColor: Int = Color.WHITE) {
        view.visibility = if (text.isEmpty()) View.INVISIBLE else View.VISIBLE
        view.text = text
        view.setTextColor(textColor)
        view.background = rounded(color, 2)
        view.fitTextWidth(dp(MARK_WIDTH_DP) - dp(4))
    }

    companion object {
        private const val TAG = "ReserveList"
        private const val EXTRA_MODE = "mode"
        private const val EXTRA_ID = "id"
        private const val EXTRA_START = "start"
        private const val EXTRA_END = "end"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_PROGRAM_ID = "program_id"
        private const val MARK_WIDTH_DP = 40

        private fun reserveKey(id: Int) = "reserve$id"

        private fun screenIntent(context: Context, mode: Mode, id: Int) = Intent(context, ReserveListActivity::class.java).putExtra(EXTRA_MODE, mode.name).putExtra(EXTRA_ID, id)

        private fun conflictIntent(context: Context, startAt: Long, endAt: Long, reserveId: Int) = screenIntent(context, Mode.CONFLICT, reserveId).putExtra(EXTRA_START, startAt).putExtra(EXTRA_END, endAt)

        /** [r]と時間帯が重なる予約を並べる */
        fun conflictIntent(context: Context, r: Reserve) = conflictIntent(context, r.startAt, r.endAt, r.id)

        /** 追加されなかった予約と時間帯が重なる予約を並べる */
        fun conflictIntent(context: Context, e: RefusedReserveException) = conflictIntent(context, e.startAt, e.endAt, 0).putExtra(EXTRA_NAME, e.name).putExtra(EXTRA_PROGRAM_ID, e.programId)
    }
}
