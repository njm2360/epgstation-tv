package com.njm2360.epgstationtv

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.njm2360.epgstationtv.EpgGridView.Companion.HOUR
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
        val methodMark: TextView,
    ) : PagedRowViews

    /** [reserve]は予約が0件の毎週予約の行ではnull。[repeatRule]は予約一覧の毎週予約の行だけ。日時と番組名は表示用で、予約の値とは限らない */
    private class Row(
        val reserve: Reserve?,
        val repeatRule: Rule?,
        val channelId: Long,
        val startAt: Long,
        val endAt: Long,
        val name: String,
        val seriesEnd: Boolean = false,
        val isConflict: Boolean = false,
    ) : PagedRow {
        constructor(r: Reserve) : this(r, null, r.channelId, r.startAt, r.endAt, r.name, isConflict = r.isConflict)

        /** 毎週予約の行。[reserves]は開始日時順。先の回だけが重複していても重複とする。どの回かは毎週一覧で分かる */
        constructor(reserves: List<Reserve>, repeatRule: Rule) : this(
            reserves[0], repeatRule, reserves[0].channelId, reserves[0].startAt, reserves[0].endAt, reserves[0].name,
            isConflict = reserves.any { it.isConflict },
        )

        override val key get() = repeatRule?.let { "rule${it.id}" } ?: "reserve${reserve!!.id}"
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

    private lateinit var remainingText: TextView
    private lateinit var titleText: TextView
    private lateinit var countText: TextView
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
                // isOverlapは、ルールの設定により録画済みの番組として録画しない予約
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
                    val cursorKey = list.current?.key ?: if (mode == Mode.CONFLICT) "reserve$targetId" else null
                    // 予約の種類や時刻を変えると予約が作り直されて行のキーが変わるので、新しくできた行にカーソルを移す
                    val isReplaced = before != null && newRows.none { it.key == cursorKey }
                    list.setRows(newRows, if (isReplaced) (newRows.map { it.key } - list.rows.map { it.key }).firstOrNull() else cursorKey)
                    render()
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
        val emptyRows = rules.values.filter { it.enable && ReserveType.of(it).isRepeat && it.id !in byRule }.map { emptyRuleRow(it) }
        return (emptyRows + nextRows + others.map { Row(it) }).sortedBy { it.startAt }
    }

    /** 番組表に一致する番組が無い毎週予約。最後に録画した回の番組名と時刻を、次の回の日付で出す。workerで呼ぶ */
    private fun emptyRuleRow(rule: Rule): Row {
        val slot = nextRuleTime(rule)
        val last = Api.lastRecorded(rule.id) ?: return Row(null, rule, rule.channelId!!, slot, slot + HOUR, rule.keyword)
        // 追従で0時をまたいだ回でも日付がずれないよう、登録した時刻に最も近い同じ時刻にする
        val shift = Math.floorMod(last.startAt - slot + DAY / 2, DAY) - DAY / 2
        val start = slot + shift
        return Row(null, rule, rule.channelId!!, start, start + last.endAt - last.startAt, last.name, "[終]" in last.name)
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

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        if (!repeatThrottle.accept(event)) return true
        if (list.handleKey(event, ::render)) return true
        val row = list.current
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> row?.let { select(it) }
            KeyEvent.KEYCODE_MENU -> if (mode == Mode.LIST) row?.let { showSubmenu(it) }
            else -> return super.dispatchKeyEvent(event)
        }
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
        val stop = r?.takeIf { it.isRecordingAt(System.currentTimeMillis()) }?.let { stopItem(it, run) }
        if (rule != null) return showMenu(null, listOf(
            stop ?: ("修正" to { showReserveChange(r, rule, run) }),
            "毎週一覧" to { startActivity(screenIntent(this, Mode.WEEKLY, rule.id)) },
        ))
        r!!
        when {
            mode == Mode.LIST && r.ruleId == null && canChange(r, null) -> showMenu(null, listOf(stop ?: ("修正" to { showReserveChange(r, null, run) })))
            mode == Mode.LIST -> showReserveEdit(r, rules[r.ruleId], run)
            mode == Mode.WEEKLY && r.isConflict -> startActivity(conflictIntent(this, r))
            mode == Mode.WEEKLY -> showMenu(null, listOf(stop ?: skipItem(r, run)))
            else -> {
                val type = typeOf(row)
                val rule = rules[r.ruleId]
                showMenu("予約修正", if (stop != null) listOf(stop) else listOfNotNull(
                    ("修正" to { showReserveChange(r, rule, run) }).takeIf { canChange(r, rule) },
                    ("取り消し" to { confirmCancel(r.name) { update { Api.deleteReserve(r.id) } } }).takeUnless { r.isSkip || type == ReserveType.AUTO },
                    r.ruleId?.let { skipItem(r, run) },
                ), message = reserveSummary(r, type))
            }
        }
    }

    private fun showSubmenu(row: Row) {
        val r = row.reserve
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (r != null) items += "番組内容" to {
            showDescription(r.name, "${formatPeriod(r.startAt, r.endAt)}  ${channels[r.channelId]?.name.orEmpty()}", r.description, r.extended)
        }
        if (r != null && r.isRecordingAt(System.currentTimeMillis())) items += stopItem(r, ::update)
        else {
            if (r?.ruleId != null) items += skipItem(r, ::update)
            // おまかせ予約は1回ごとにしか止められないので、予約実行切だけにする
            if (typeOf(row) != ReserveType.AUTO) items += "予約取り消し" to {
                confirmCancel(cancelName(row.name, typeOf(row), row.repeatRule)) {
                    update { if (r == null) Api.disableRule(row.repeatRule!!.id) else cancelReserve(r, typeOf(row)) }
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

    /** 予約できなかった番組を予約し直す。チューナーが空くかはEPGStationが判断するので、断られた場合は次の変更で再び試す。workerで呼ぶ */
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
        worker.post { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
    }

    // ----表示----

    private fun buildViews() {
        remainingText = label(HEADER_TEXT_SP)
        val note = if (mode != Mode.CONFLICT) null else label(17f).apply {
            // 予約できなかった番組は一覧に無いので、番組を文で示す
            val target = if (targetId == 0) TextUtils.concat("${formatReservePeriod(conflictStart, conflictEnd)}の「", programName(intent.getStringExtra(EXTRA_NAME).orEmpty()), "」") else "選択中の予約"
            text = TextUtils.concat(target, "と時間帯が重なる予約を表示しています。\n「重複」が付いた予約は、一部またはすべてが録画できません。重複を解消するには、いずれかの予約を取り消してください。")
            linePitch(22)
            setPadding(dp(8), 0, 0, dp(8))
        }
        // 予約重複確認は上の文に番組名が入ると5行になる場合がある
        val pageSize = if (mode == Mode.CONFLICT) 6 else 8
        list = PagedList(this, pageSize, "予約がありません", ::buildRow, ::drawFocus, ::bindRow, note)
        val keys = if (mode == Mode.LIST) keyGuide(
            Key.OK to "決定", Key.REWIND to "前ページ", Key.FAST_FORWARD to "次ページ",
            Key.MENU to "サブメニュー", Key.BACK to "戻る",
        ) else keyGuide(Key.OK to "決定", Key.REWIND to "前ページ", Key.BACK to "戻る", Key.FAST_FORWARD to "次ページ")
        countText = label(16f).apply {
            gravity = Gravity.END
            linePitch(18)
        }
        titleText = screenTitle(mode.title)
        val title = FrameLayout(this).apply {
            addView(titleText, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.START or Gravity.TOP))
            if (mode == Mode.LIST) addView(LinearLayout(this@ReserveListActivity).apply {
                addView(label(16f).apply {
                    text = "予約登録数\nおまかせ予約"
                    linePitch(18)
                })
                addView(countText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(16) })
            }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL or Gravity.TOP))
        }
        // 2行の件数の1行目を画面名にそろえ、2行目は下に出す
        setContentView(screen(header(title, remainingText).apply { gravity = Gravity.TOP }, list.view, keys))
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
        fun mark() = label(16f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            linePitch(17)
            layoutParams = LinearLayout.LayoutParams(dp(MARK_WIDTH), dp(36)).apply { leftMargin = dp(6) }
        }
        val dateTime = twoLines(150)
        val channel = twoLines(72)
        val name = label(17f).apply {
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 2
            linePitch(19)
            ellipsize = TextUtils.TruncateAt.END
        }
        val repeatMark = mark()
        val statusMark = mark()
        val methodMark = mark()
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
        val auto = list.rows.count { typeOf(it) == ReserveType.AUTO && !isTimeSpecified(it) }
        countText.text = "${list.rows.size - auto}\n$auto"
        if (mode == Mode.WEEKLY) rules[targetId]?.let { titleText.text = "${mode.title}　${it.keyword}" }
        list.render()
    }

    private fun drawFocus(rowViews: List<RowViews>, values: FloatArray) =
        rowViews.forEachIndexed { i, views -> views.root.setBackgroundColor(blendColor(ROW_COLOR, CURSOR_COLOR, values[i])) }

    private fun bindRow(views: RowViews, row: Row) {
        views.bar.setBackgroundColor(if (mode == Mode.CONFLICT && row.reserve?.id == targetId) MARK_BLUE else 0xFF3C4044.toInt())
        views.dateTime.text = TextUtils.concat(formatDateColored(row.startAt, "M月d日(E)"), "\n${formatTime(row.startAt)}～${formatTime(row.endAt)}")
        views.channel.text = "地上D\n${channels[row.channelId]?.number.orEmpty()}"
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
            row.isConflict -> setMark(views.statusMark, "重複", MARK_RED)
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
        view.textScaleX = 1f
        val widest = text.lines().maxOf { view.paint.measureText(it) }
        view.textScaleX = minOf(1f, (dp(MARK_WIDTH) - dp(4)) / widest.coerceAtLeast(1f))
    }

    companion object {
        private const val TAG = "ReserveList"
        private const val DAY = 24 * HOUR
        private const val EXTRA_MODE = "mode"
        private const val EXTRA_ID = "id"
        private const val EXTRA_START = "start"
        private const val EXTRA_END = "end"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_PROGRAM_ID = "program_id"
        private const val MARK_WIDTH = 40

        private fun screenIntent(context: Context, mode: Mode, id: Int) =
            Intent(context, ReserveListActivity::class.java).putExtra(EXTRA_MODE, mode.name).putExtra(EXTRA_ID, id)

        private fun conflictIntent(context: Context, startAt: Long, endAt: Long, reserveId: Int) =
            screenIntent(context, Mode.CONFLICT, reserveId).putExtra(EXTRA_START, startAt).putExtra(EXTRA_END, endAt)

        /** [r]と時間帯が重なる予約を並べる */
        fun conflictIntent(context: Context, r: Reserve) = conflictIntent(context, r.startAt, r.endAt, r.id)

        /** 断られた予約と時間帯が重なる予約を並べる */
        fun conflictIntent(context: Context, e: RefusedReserveException) =
            conflictIntent(context, e.startAt, e.endAt, 0).putExtra(EXTRA_NAME, e.name).putExtra(EXTRA_PROGRAM_ID, e.programId)
    }
}
