package com.njm2360.epgstationtv

import android.content.Context
import android.text.TextUtils
import java.util.Calendar
import kotlin.math.absoluteValue

// EPGStationのルールの曜日（timesのweek）。日〜土が0x01〜0x40
const val WEEK_MON_FRI = 0x3E
const val WEEK_MON_SAT = 0x7E
const val WEEK_EVERYDAY = 0x7F

/** [mark]は予約一覧の繰り返しマーク、[phrase]は予約修正の文言 */
enum class ReserveType(val mark: String, val phrase: String) {
    SINGLE("", "1回のみの予約"),
    EVERYDAY("毎日", "毎日予約"),
    MON_FRI("月～金", "月～金の予約"),
    MON_SAT("月～土", "月～土の予約"),
    WEEKLY("毎週", "毎週予約"),
    DAYS("曜日\n指定", "曜日指定の予約"),
    AUTO("", "おまかせ予約");

    /** 毎週予約（毎日・月～金・月～土・曜日指定を含む） */
    val isRepeat get() = this != SINGLE && this != AUTO

    companion object {
        fun of(rule: Rule) = when {
            rule.repeatHour == null && !rule.isTimeSlot -> AUTO
            rule.week == WEEK_EVERYDAY -> EVERYDAY
            rule.week == WEEK_MON_FRI -> MON_FRI
            rule.week == WEEK_MON_SAT -> MON_SAT
            Integer.bitCount(rule.week) == 1 -> WEEKLY
            else -> DAYS
        }

        /** [rule]は予約と取得の間に削除されているとnull */
        fun of(r: Reserve, rule: Rule?) = if (r.ruleId == null) SINGLE else rule?.let { of(it) } ?: WEEKLY
    }
}

/** チューナーが空いていないため断られた予約。[programId]は予約重複確認で予約し直す番組で、0は予約し直さない */
class RefusedReserveException(val name: String, val startAt: Long, val endAt: Long, val programId: Long = 0) : Exception("reserve refused: $name")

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

/** [week]の0は1回だけの予約。別スレッドで呼ぶ */
private fun changeReserve(r: Reserve?, rule: Rule?, week: Int) {
    when {
        rule == null -> addRepeatRule(r!!.channelId, r.name, r.startAt, r.endAt, week)
        week == 0 -> try {
            replaceRule(rule) { r?.programId?.let { Api.addReserve(it) } }
        } catch (e: ReserveConflictException) {
            throw RefusedReserveException(r!!.name, r.startAt, r.endAt)
        }
        else -> {
            val before = ruleReserveIds(rule.id)
            Api.setRuleTimes(rule.id, repeatTimes(week, rule.repeatHour!!))
            settleRule(rule.id, before)
        }
    }
}

/** ルールを無効にして1回だけの予約を[add]する。EPGStationは有効なルールの予約がある番組へのPOST /reservesを拒否するので、ルールを先に無効にする */
fun replaceRule(rule: Rule, add: () -> Unit) {
    Api.disableRule(rule.id)
    try {
        add()
    } catch (e: Exception) {
        // 無効にして空いたチューナーをほかのルールの重複していた予約が使うと、[add]は断られる。画面を閉じて中断した場合もルールを戻せるように、割り込みを解除する
        Thread.interrupted()
        Api.enableRule(rule.id)
        settleRule(rule.id, emptySet())
        throw e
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

/** 予約修正の「予約を取り消す」 */
fun cancelReserve(r: Reserve, type: ReserveType) = if (type.isRepeat) Api.disableRule(r.ruleId!!) else Api.deleteReserve(r.id)

/** 暦の曜日なので、月曜深夜1時の番組は火曜になる */
fun dayBit(ms: Long) = 1 shl (Calendar.getInstance().apply { timeInMillis = ms }.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY)

/** 毎週予約が追従する開始時刻の変更の幅 */
private const val FOLLOW_HOURS = 3

/** [hour]時台に始まる番組の毎週予約の時間帯。EPGStationの時間帯は曜日をまたがないので、0時をまたぐ分は隣の曜日の条件に分ける。Web画面は先頭の条件だけを読み書きするので、[week]の条件を先頭にする */
fun repeatTimes(week: Int, hour: Int): List<RuleTime> =
    (hour - FOLLOW_HOURS..hour + FOLLOW_HOURS).groupBy { Math.floorDiv(it, 24) }.entries.sortedBy { it.key.absoluteValue }
        .map { (day, hours) -> RuleTime(shiftWeek(week, day), Math.floorMod(hours.first(), 24), hours.size) }

/** [week]の各曜日を[days]日後にずらす */
private fun shiftWeek(week: Int, days: Int): Int {
    val shift = Math.floorMod(days, 7)
    return (week shl shift or (week shr 7 - shift)) and WEEK_EVERYDAY
}

/** [repeatTimes]の逆。[repeatTimes]の形でない場合はnull。Web画面で保存すると先頭の条件だけになるので、先頭だけの形も受け付ける */
fun repeatHour(times: List<RuleTime>): Int? {
    val first = times.firstOrNull() ?: return null
    val isCutAtMidnight = first.start == 0 && first.range <= FOLLOW_HOURS * 2
    val hour = if (isCutAtMidnight) first.range - 1 - FOLLOW_HOURS else first.start + FOLLOW_HOURS
    if (hour !in 0..23 || first.week == 0) return null
    val expected = repeatTimes(first.week, hour)
    return hour.takeIf { times == expected || times == expected.take(1) }
}

/** 放送局・曜日・時間帯・番組名のキーワードで作る。[name]は[weeklyKeyword]が空にならない番組名。別スレッドで呼ぶ */
fun addRepeatRule(channelId: Long, name: String, startAt: Long, endAt: Long, week: Int) {
    val startHour = Calendar.getInstance().apply { timeInMillis = startAt }.get(Calendar.HOUR_OF_DAY)
    // 時間帯が広いので、番組名が同じ数分の番組宣伝を長さで除く
    val minSeconds = minOf((endAt - startAt) / 2, MAX_MIN_DURATION_MS) / 1000
    settleRule(Api.addRule(channelId, weeklyKeyword(name), repeatTimes(week, startHour), minSeconds), emptySet())
}

fun ruleReserveIds(ruleId: Int) = Api.reserves().filter { it.ruleId == ruleId }.map { it.id }.toSet()

/**
 * ルールの予約が揃うまで待ち、同じ番組の1回だけの予約を消す。[before]はルールを変える前の予約のID。別スレッドで呼ぶ。
 * EPGStationはルールを変える要求の応答後にルールの予約を作り直す。1回だけの予約とルールの予約が同じ番組にあると二重に録画する
 */
fun settleRule(ruleId: Int, before: Set<Int>) {
    for (i in 1..RULE_WAIT_TRIES) {
        val reserves = Api.reserves()
        val added = reserves.filter { it.ruleId == ruleId }
        if (added.map { it.id }.toSet() != before) {
            val programIds = added.filter { !it.isConflict && !it.isSkip }.map { it.programId }.toSet()
            reserves.filter { it.ruleId == null && it.programId != null && it.programId in programIds }.forEach { Api.deleteReserve(it.id) }
            break
        }
        Thread.sleep(RULE_WAIT_MS)
    }
}

/** 長時間の特番から登録しても通常の回を除かない長さ */
private const val MAX_MIN_DURATION_MS = 10 * 60 * 1000L

// 実測ではPOST /rulesの応答から0.3秒以内に予約ができた。予約が変わらないルールは3秒で打ち切る
private const val RULE_WAIT_TRIES = 10
private const val RULE_WAIT_MS = 300L

private val BRACKETED = Regex("\\[[^\\]]*\\]")
private val LEADING_MARKS = Regex("^(<[^>]*>|【[^】]*】|\\([^)]*\\)|[#\\s　「『(▼▽])+")

/** 記号の後には回ごとに変わる見出しが続く。「★」「!」などは番組名の一部の場合もあるので、4文字以上の語の後だけで区切る */
private val KEYWORD_END = Regex("(?:[\\s　#(「」『』【\\[▼▽]|(?<=[^\\s　#(「」『』【\\[▼▽!?！？★☆◆…]{4})[!?！？★☆◆…])+")

/** 同じ時間帯の別番組にも付くので、次の語も条件に入れる語。英字は大文字 */
private val COMMON_WORDS = setOf("アニメ", "TVアニメ", "テレビアニメ", "映画", "ドラマ", "特撮", "ニュース", "NEWS", "THE")

/** []と、先頭の<>・【】・()・記号を除き、最初の区切り文字の手前まで。例「[終]<水ドラ★イレブン>小麦とバターと復讐と #12[字]」→「小麦とバターと復讐と」、「ヒルナンデス!冬の横浜中華街で…」→「ヒルナンデス」。空白で区切った語は、EPGStationがすべて含む番組を探す。作れない場合は空 */
fun weeklyKeyword(name: String): String {
    val words = name.replace(BRACKETED, " ").replace(LEADING_MARKS, "").split(KEYWORD_END).filter { it.isNotEmpty() }
    return words.take(if (words.firstOrNull()?.uppercase() in COMMON_WORDS) 2 else 1).joinToString(" ")
}
