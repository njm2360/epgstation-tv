package com.njm2360.epgstationtv.reserve

import android.content.Context
import android.text.TextUtils
import com.njm2360.epgstationtv.data.*
import com.njm2360.epgstationtv.ui.*

/** 番組の予約で、毎週予約設定を変えられる。[r]と[rule]は[changeAction]と同じ */
private fun canChange(r: Reserve?, rule: Rule?) =
    if (rule != null) rule.repeatHour != null else r!!.ruleId == null && r.programId != null && weeklyKeyword(r.name).isNotEmpty()

/** 予約の「修正」で開く画面。[r]は予約が0件の毎週予約ではnull、[rule]はルールの予約だけ。アプリで修正できない予約の場合はnull */
fun Context.changeAction(r: Reserve?, rule: Rule?, worker: Worker, run: (() -> Unit) -> Unit): (() -> Unit)? = when {
    canChange(r, rule) -> ({ showReserveChange(r, rule, worker, run) })
    r != null && (rule?.isTimeSlot ?: (r.ruleId == null && r.programId == null)) -> ({ showTimeReserve(timeSlot(r, rule), r, rule, worker, run) })
    else -> null
}

/** [run]は選んだ操作を実行して画面を読み直す */
fun Context.showReserveEdit(r: Reserve, rule: Rule?, worker: Worker, run: (() -> Unit) -> Unit) {
    val type = ReserveType.of(r, rule)
    if (r.isRecordingAt(System.currentTimeMillis())) return showMenu("予約修正", listOf(stopItem(r, run)), message = reserveSummary(r, type), horizontal = false)
    if (type == ReserveType.AUTO) return showMenu(
        "予約修正", listOf(skipItem(r, run)),
        message = TextUtils.concat(reserveSummary(r, type), "\n条件の変更と停止は、EPGStationのWeb画面で行ってください。"), horizontal = false,
    )
    val items = mutableListOf<Pair<String, () -> Unit>>("予約を取り消す" to { confirmCancel(cancelName(r.name, type, rule)) { run { cancelReserve(r, type) } } })
    if (canChange(r, rule)) {
        val day = dayBit(r.startAt)
        val weeks = listOf(
            ReserveType.SINGLE to 0, ReserveType.WEEKLY to day, ReserveType.MON_FRI to WEEK_MON_FRI,
            ReserveType.MON_SAT to WEEK_MON_SAT, ReserveType.EVERYDAY to WEEK_EVERYDAY,
        )
        // 番組の曜日を含まない毎週予約では、選んだ番組が録画されない
        weeks.filter { (to, week) -> to != type && (week == 0 || week and day != 0) }.forEach { (to, week) -> items += "${to.phrase}に修正する" to { run { changeReserve(r, rule, week) } } }
    }
    changeAction(r, rule, worker, run)?.let { items += "詳細設定する" to it }
    showMenu("予約修正", items, message = TextUtils.concat(reserveSummary(r, type), "\n予約を取り消すか修正方法を選んでください。"), horizontal = false, gapAfter = 0)
}

/** 録画中の予約に、取り消しと予約実行切・修正の代わりに出す項目。録画中に予約を変えると録画が途中で分かれる */
fun Context.stopItem(r: Reserve, run: (() -> Unit) -> Unit) = "録画を停止" to { confirmStop(r, run) }

/** 録画を止めて、録画した分を残す。ルールの予約は予約実行切になり、1回だけの予約は消える */
fun Context.confirmStop(r: Reserve, run: (() -> Unit) -> Unit) = showMenu(
    "録画停止", listOf("はい" to { run { Api.deleteReserve(r.id) } }, "いいえ" to {}),
    message = TextUtils.concat("録画を停止しますか？\n", programName(r.name)),
)

/** ルールの予約を1回だけ止めるか、元に戻す */
fun skipItem(r: Reserve, run: (() -> Unit) -> Unit) =
    if (r.isSkip) "予約実行入" to { run { Api.unskipReserve(r.id) } }
    else "予約実行切" to { run { Api.deleteReserve(r.id) } }

/** 予約の取り消しはどの画面でも確認してから[cancel]する */
fun Context.confirmCancel(name: String, cancel: () -> Unit) =
    showMenu("予約取り消し", listOf("はい" to cancel, "いいえ" to {}), message = TextUtils.concat("予約を取り消しますか？\n", programName(name)))

/** 毎週予約の取り消しは以後の回をすべて取り消すので、回の番組名ではなく検索語を出す */
fun cancelName(name: String, type: ReserveType, rule: Rule?) =
    if (type.isRepeat && rule != null) "${type.phrase}「${rule.keyword}」" else name

/** 予約修正の見出しの文 */
fun reserveSummary(r: Reserve, type: ReserveType): CharSequence =
    TextUtils.concat("${formatReservePeriod(r.startAt, r.endAt)}の${type.phrase}です。\n", programName(r.name))

/** [canChange]の予約で呼ぶ */
private fun Context.showReserveChange(r: Reserve?, rule: Rule?, worker: Worker, run: (() -> Unit) -> Unit) {
    val before = rule?.week ?: 0
    // 予約が0件の毎週予約は番組が無いので、ルールの最初の曜日を「毎週同じ曜日」にする
    val sameDay = r?.let { dayBit(it.startAt) } ?: WEEK_ROWS.first { before and it.second != 0 }.second
    val timeReserve = r?.let { { showTimeReserve(timeSlot(it, rule), it, rule, worker, run) } }
    showReserveSettings("修正を反映する", before, sameDay, timeReserve) { week ->
        if (week != before) run { changeReserve(r, rule, week) }
    }
}

/** [week]の0は1回だけの予約。[sameDay]は「毎週同じ曜日」のビット。[timeReserve]は時間指定予約の画面を開く。元にする番組が無い場合はnull。[apply]は先頭のボタンで曜日を受け取る */
fun Context.showReserveSettings(button: String, week: Int, sameDay: Int, timeReserve: (() -> Unit)?, apply: (Int) -> Unit) {
    var current = week
    var refresh = {}
    val rows = listOfNotNull(SettingRow("毎週予約設定", { weekLabel(current, sameDay) }), timeReserve?.let { SettingRow("時間指定予約へ", { "" }) })
    val note = timeReserve?.let { "●番組の時間変更に追従して録画されます。\n　追従したくない場合は「時間指定予約へ」を選んでください。" }
    refresh = showSettings("詳細設定", button, rows, note = note) { index ->
        when (index) {
            0 -> apply(current)
            1 -> showWeekSetting(current, sameDay) {
                current = it
                refresh()
            }
            else -> timeReserve!!()
        }
        index != 1
    }
}

/** 決定で[done]に曜日を渡す */
fun Context.showWeekSetting(week: Int, sameDay: Int, done: (Int) -> Unit) {
    var current = week
    val cycle = listOf(0, sameDay, WEEK_MON_FRI, WEEK_MON_SAT, WEEK_EVERYDAY)
    val first = SettingRow("毎週予約", { "◀　${weekLabel(current, sameDay)}　▶" }) { delta ->
        // 曜日指定からは「しない」の位置から切り替える
        current = cycle[Math.floorMod(cycle.indexOf(current).coerceAtLeast(0) + delta, cycle.size)]
    }
    val days = WEEK_ROWS.map { (name, bit) ->
        SettingRow(name, { if (current and bit != 0) "する" else "しない" }, listOf("する", "しない")) { delta ->
            current = if (delta < 0) current or bit else current and bit.inv()
        }
    }
    showSettings("毎週予約設定", null, listOf(first) + days) {
        done(current)
        true
    }
}

/** 月〜日の名前と曜日ビット */
private val WEEK_ROWS = "月火水木金土日".mapIndexed { i, c -> c.toString() to (1 shl (i + 1) % 7) }

/** [sameDay]と一致する1日だけの曜日は「毎週(月)」の形 */
fun weekLabel(week: Int, sameDay: Int) = when (week) {
    0 -> "しない"
    sameDay -> "毎週(${WEEK_ROWS.first { it.second == sameDay }.first})"
    WEEK_MON_FRI -> "毎週(月)～(金)"
    WEEK_MON_SAT -> "毎週(月)～(土)"
    WEEK_EVERYDAY -> "毎日"
    else -> "曜日指定"
}
