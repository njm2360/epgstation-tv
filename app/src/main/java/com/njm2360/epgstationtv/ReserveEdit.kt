package com.njm2360.epgstationtv

import android.content.Context
import android.text.TextUtils
import android.widget.Toast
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

    /** 設定変更で毎週予約設定を変えられる。[rule]は予約のルール */
    fun canChange(rule: Rule?) = this == SINGLE || isRepeat && rule != null

    companion object {
        fun of(rule: Rule) = when {
            rule.repeatHour == null -> AUTO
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

/** [run]は選んだ操作を実行して画面を読み直す */
fun Context.showReserveEdit(r: Reserve, rule: Rule?, run: (() -> Unit) -> Unit) {
    val type = ReserveType.of(r, rule)
    if (type == ReserveType.AUTO) return showMenu(
        "予約修正", listOf(skipItem(r, run)),
        message = TextUtils.concat(reserveSummary(r, type), "\n条件の変更と停止は、EPGStationのWeb画面で行ってください。"), horizontal = false,
    )
    val items = mutableListOf<Pair<String, () -> Unit>>("予約を取り消す" to { confirmCancel(cancelName(r.name, type, rule)) { run { cancelReserve(r, type) } } })
    if (type.canChange(rule)) items += "詳細設定する" to { showReserveChange(r, rule, run) }
    showMenu("予約修正", items, message = reserveSummary(r, type), horizontal = false)
}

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

/** [r]は予約が0件の毎週予約ではnull、[rule]は手動の予約ではnull。無効化・取り消しの後の操作が失敗すると予約が残らない */
fun Context.showReserveChange(r: Reserve?, rule: Rule?, run: (() -> Unit) -> Unit) {
    if (rule == null && weeklyKeyword(r!!.name).isEmpty()) return Toast.makeText(this, "この番組は毎週予約できません", Toast.LENGTH_LONG).show()
    val before = rule?.week ?: 0
    // 予約が0件の毎週予約は番組が無いので、ルールの最初の曜日を「毎週同じ曜日」にする
    val sameDay = r?.let { dayBit(it.startAt) } ?: WEEK_ROWS.first { before and it.second != 0 }.second
    showReserveSettings("設定変更", "修正を反映する", before, sameDay) { week ->
        if (week != before) run {
            when {
                rule == null -> {
                    Api.deleteReserve(r!!.id)
                    addRepeatRule(r.channelId, r.name, r.startAt, r.endAt, week)
                }
                week == 0 -> {
                    // EPGStationは有効なルールの予約がある番組へのPOST /reservesを拒否する。先にルールを無効にする
                    Api.disableRule(rule.id)
                    r?.programId?.let { Api.addReserve(it) }
                }
                else -> Api.setRuleTimes(rule.id, repeatTimes(week, rule.repeatHour!!))
            }
        }
    }
}

/** [week]の0は1回だけの予約。[sameDay]は「毎週同じ曜日」のビット。[apply]は先頭のボタンで曜日を受け取る */
fun Context.showReserveSettings(title: String, button: String, week: Int, sameDay: Int, apply: (Int) -> Unit) {
    var current = week
    var refresh = {}
    refresh = showSettings(title, button, listOf(SettingRow("毎週予約設定", { weekLabel(current, sameDay) }))) { index ->
        if (index == 0) apply(current) else showWeekSetting(current, sameDay) {
            current = it
            refresh()
        }
        index == 0
    }
}

/** 決定で[done]に曜日を渡す */
private fun Context.showWeekSetting(week: Int, sameDay: Int, done: (Int) -> Unit) {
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
private fun weekLabel(week: Int, sameDay: Int) = when (week) {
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
    val ruleId = Api.addRule(channelId, weeklyKeyword(name), repeatTimes(week, startHour), minSeconds)
    // EPGStationはPOST /rulesの応答後にルールの予約を作る。重複を知らせるため予約ができるまで待つ
    for (i in 1..RULE_WAIT_TRIES) {
        val reserves = Api.reserves()
        val added = reserves.filter { it.ruleId == ruleId }
        if (added.isNotEmpty()) {
            // EPGStationは1回だけの予約とルールの予約が同じ番組にあると二重に録画する
            val programIds = added.filter { !it.isConflict }.map { it.programId }.toSet()
            reserves.filter { it.ruleId == null && it.programId != null && it.programId in programIds }.forEach { Api.deleteReserve(it.id) }
            break
        }
        Thread.sleep(RULE_WAIT_MS)
    }
}

/** 長時間の特番から登録しても通常の回を除かない長さ */
private const val MAX_MIN_DURATION_MS = 10 * 60 * 1000L

// 実測ではPOST /rulesの応答から0.3秒以内に予約ができた。予約が0件のルールは3秒で打ち切る
private const val RULE_WAIT_TRIES = 10
private const val RULE_WAIT_MS = 300L

private val BRACKETED = Regex("\\[[^\\]]*\\]")
private val LEADING_MARKS = Regex("^(<[^>]*>|【[^】]*】|\\([^)]*\\)|[#\\s　「『(▼▽])+")
private val KEYWORD_END = Regex("[\\s　#(「」『』【\\[▼▽]+")

/** 同じ時間帯の別番組にも付くので、次の語も条件に入れる語 */
private val GENRE_WORDS = setOf("アニメ", "TVアニメ", "テレビアニメ", "映画", "ドラマ", "特撮")

/** []と、先頭の<>・【】・()・記号を除き、最初の区切り文字の手前まで。例「[終]<水ドラ★イレブン>小麦とバターと復讐と #12[字]」→「小麦とバターと復讐と」。空白で区切った語は、EPGStationがすべて含む番組を探す。作れない場合は空 */
fun weeklyKeyword(name: String): String {
    val words = name.replace(BRACKETED, " ").replace(LEADING_MARKS, "").split(KEYWORD_END).filter { it.isNotEmpty() }
    return words.take(if (words.firstOrNull() in GENRE_WORDS) 2 else 1).joinToString(" ")
}
